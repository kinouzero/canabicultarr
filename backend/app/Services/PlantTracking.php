<?php

namespace App\Services;

use App\Enums\AssetStatus;
use App\Exceptions\PlantException;
use App\Models\Asset;
use App\Models\Document;
use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Models\Zone;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Collection;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use Illuminate\Validation\ValidationException;
use Ramsey\Uuid\Uuid;

class PlantTracking
{
    public const SORT_COLUMNS = ['name' => 'name_key', 'created' => 'created_at', 'started' => 'started_at', 'due' => 'phase_due_at'];

    public function __construct(private PlantChanges $changes, private PlantActions $actions) {}

    public function relations(): array
    {
        return [...Plant::locationRelations(), 'strain', 'devices', 'photoDocument', 'recentWaterings', 'sourcePlant:id,name,strain_id', 'sourcePlant.strain:id,name'];
    }

    public function search(array $criteria)
    {
        $query = Plant::with($this->relations())->withCount('cuttings');
        $status = $criteria['status'] ?? 'active';
        if ($status === 'active') {
            $query->whereNotIn('phase', Plant::INACTIVE_PHASES);
        } elseif ($status !== 'all') {
            $query->where('phase', $status);
        }
        foreach (['phase', 'strain_id'] as $key) {
            if (filled($criteria[$key] ?? null)) {
                $query->where($key, $criteria[$key]);
            }
        }
        $traits = StrainCatalog::traitFilters($criteria);
        if ($traits !== []) {
            $query->whereRelation('strain', $traits);
        }
        if (filled($criteria['location_id'] ?? null)) {
            $query->where($criteria['location_type'].'_id', $criteria['location_id']);
        }
        if (filled($criteria['site_id'] ?? null)) {
            $id = $criteria['site_id'];
            $query->where(fn ($q) => $q->where('site_id', $id)->orWhereHas('room', fn ($r) => $r->where('site_id', $id))->orWhereHas('zone.room', fn ($r) => $r->where('site_id', $id)));
        }
        if (filled($criteria['search'] ?? null)) {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower(trim($criteria['search']))).'%';
            $reference = preg_match('/^#([0-9a-f-]{1,36})$/i', trim($criteria['search']), $match) ? '%'.Str::lower($match[1]).'%' : $pattern;
            $query->where(function ($names) use ($pattern, $reference) {
                $names->whereRaw("plants.name_key LIKE ? ESCAPE '!'", [$pattern])
                    ->orWhereRaw("LOWER(CAST(plants.id AS VARCHAR)) LIKE ? ESCAPE '!'", [$reference])
                    ->orWhereHas('strain', fn ($strain) => $strain->whereRaw("strains.name_key LIKE ? ESCAPE '!'", [$pattern])
                        ->orWhere(fn ($fallback) => $fallback->whereNull('plants.name')->whereRaw("(strains.name_key || ' · #' || SUBSTR(CAST(plants.id AS VARCHAR), 1, 8)) LIKE ? ESCAPE '!'", [$pattern])));
            });
        }

        return CollectionSorting::apply($query, $criteria['sort'] ?? null, self::SORT_COLUMNS)->paginate(CollectionPagination::size($criteria), ['*'], 'page', $criteria['page'] ?? 1);
    }

    private function locate(User $actor, Plant $plant, array $reference): void
    {
        $model = match ($reference['type']) {
            'site' => Site::class, 'room' => Room::class, 'zone' => Zone::class
        };
        $location = $model::whereKey($reference['id'])->firstOrFail();
        app(LocationAccess::class)->assertLocation($actor, ['type' => $reference['type'], 'id' => $location->id]);
        $plant->forceFill(['site_id' => null, 'room_id' => null, 'zone_id' => null, $reference['type'].'_id' => $location->id]);
        $plant->unsetRelation('site')->unsetRelation('room')->unsetRelation('zone');
    }

    private function devices(User $actor, array $ids): array
    {
        sort($ids);
        $devices = Asset::whereIn('id', $ids)->orderBy('id')->lockForUpdate()->get();
        if ($devices->count() !== count($ids)) {
            throw new PlantException('plants.errors.deviceUnavailable', 422);
        }
        foreach ($devices as $device) {
            if ($device->status === AssetStatus::Retired || ! app(LocationAccess::class)->record($actor, $device)) {
                throw new PlantException('plants.errors.deviceUnavailable', 422);
            }
        }

        return $devices->pluck('id')->all();
    }

    private function summarySensors(?array $ids, array $deviceIds, bool $trim = false): ?array
    {
        if ($ids === null) {
            return null;
        }
        $visible = Sensor::whereIn('asset_id', $deviceIds)->whereIn('id', $ids)->pluck('id')->all();
        if (! $trim && count($visible) !== count($ids)) {
            throw new PlantException('plants.errors.channelUnavailable', 422);
        }

        return array_values(array_intersect($ids, $visible));
    }

    public function create(User $actor, array $data): Plant
    {
        return $this->createBatch($actor, $data)[0];
    }

    /** @return list<Plant> */
    public function createBatch(User $actor, array $data): array
    {
        $ids = $data['device_ids'] ?? [];
        sort($ids);
        $input = [
            'actor' => $actor->uuid,
            'name' => Plant::normalizeName($data['name'] ?? null),
            'notes' => $data['notes'] ?? null,
            'strain' => $data['strain_id'],
            'location' => ['type' => $data['location']['type'], 'id' => $data['location']['id']],
            'devices' => $ids,
            'started_at' => isset($data['started_at']) ? CarbonImmutable::parse($data['started_at'])->utc()->toISOString() : null,
        ];
        if (isset($data['source_plant_id'])) {
            $input['source_plant_id'] = $data['source_plant_id'];
            $input['is_mother'] = (bool) ($data['is_mother'] ?? false);
        }
        if ($data['planned'] ?? false) {
            $input['planned'] = true;
        }
        if (isset($data['batch_size'])) {
            $input['batch_size'] = (int) $data['batch_size'];
        }
        if ($data['use_selected_location'] ?? false) {
            $input['use_selected_location'] = true;
        }
        $input['summary_sensor_ids'] = $data['summary_sensor_ids'] ?? null;
        $requests = [];
        for ($position = 1; $position <= ($input['batch_size'] ?? 1); $position++) {
            $name = $input['name'];
            if (isset($input['batch_size']) && $name !== null) {
                $suffix = ' '.$position;
                $name = mb_substr($name, 0, 120 - strlen($suffix)).$suffix;
            }
            $key = $position === 1 ? strtolower($data['request_id']) : Uuid::uuid5($data['request_id'], "plant:$position")->toString();
            $requests[$key] = ['name' => $name, 'creation_key' => $key, 'creation_hash' => $this->changes->hash([...$input, 'name' => $name])];
        }

        try {
            $plants = DB::transaction(function () use ($actor, $input, $requests) {
                $current = $this->changes->lockActor($actor);
                Gate::forUser($current)->authorize('create', Plant::class);
                $keys = array_keys($requests);
                $existing = Plant::whereIn('creation_key', $keys)->orderBy('creation_key')->lockForUpdate()->get()->keyBy('creation_key');
                if ($existing->isNotEmpty()) {
                    $ordered = [];
                    foreach ($requests as $key => $request) {
                        $plant = $existing->get($key);
                        if (! $plant || ! hash_equals($plant->creation_hash, $request['creation_hash'])) {
                            throw new PlantException('plants.errors.requestConflict');
                        }
                        $ordered[] = $plant;
                    }

                    return $ordered;
                }
                if (DB::table('deleted_plant_creations')->whereIn('creation_key', $keys)->exists()) {
                    throw new PlantException('plants.errors.requestConflict');
                }

                return $this->insertPlants($current, $input, $requests);
            });
        } catch (UniqueConstraintViolationException) {
            throw new PlantException('plants.errors.requestConflict');
        }

        return (new Collection($plants))->loadMissing($this->relations())->all();
    }

    public function assertPlannedStock(User $current, Strain $strain): void
    {
        if ($strain->seed_inventory_item_id) {
            $stock = InventoryItem::whereKey($strain->seed_inventory_item_id)->lockForUpdate()->first();
            $quantity = $stock?->total_units ?? 0;
            if ($stock && app(InventoryLocations::class)->restricted($current)) {
                $balances = InventoryBalance::withoutGlobalScopes()->where('inventory_item_id', $stock->id);
                app(InventoryLocations::class)->scope($balances, $current);
                $quantity = (int) $balances->sum('quantity_units');
            }
            if ($quantity <= 0) {
                throw new PlantException('plants.errors.seedStockEmpty', 422);
            }
        }
    }

    private function insertPlants(User $current, array $input, array $requests): array
    {
        $time = $this->changes->eventTime($input['started_at']);
        $source = null;
        if (isset($input['source_plant_id'])) {
            $source = Plant::whereKey($input['source_plant_id'])->lockForUpdate()->first();
            if (! $source || ! $current->can('update', $source) || $source->phase !== 'growth'
                || $source->strain_id !== $input['strain'] || ($input['planned'] ?? false)) {
                throw new PlantException('plants.errors.sourceUnavailable', 422);
            }
            if (($earliest = $source->phase_started_at ?? $source->started_at) && $time->lessThan($earliest)) {
                throw new PlantException('plants.errors.timeInvalid', 422);
            }
        }
        $settings = LifecycleSetting::whereKey(1)->lockForUpdate()->firstOrFail();
        $strain = Strain::whereKey($input['strain'])->lockForUpdate()->first();
        if (! $strain || $strain->is_archived) {
            throw new PlantException('plants.errors.strainUnavailable', 422);
        }
        $planned = $input['planned'] ?? false;
        if ($planned) {
            $this->assertPlannedStock($current, $strain);
        }
        $prototype = new Plant(['notes' => $input['notes'], 'strain_id' => $strain->id, 'started_at' => $planned ? null : $time,
            'duration_snapshot' => ['durations' => array_replace($settings->durations, $strain->duration_overrides ?? []), 'settings_version' => $settings->version, 'strain_version' => $strain->version]]);
        $prototype->setRelation('strain', $strain);
        $this->locate($current, $prototype, $input['location']);
        $deviceIds = $input['devices'] ? $this->devices($current, $input['devices']) : [];
        $prototype->summary_sensor_ids = $this->summarySensors($input['summary_sensor_ids'], $deviceIds);
        if ($source) {
            if (! LifecycleDefinition::stage('cutting', $settings) || ! LifecycleDefinition::stage('growth', $settings)) {
                throw new PlantException('plants.errors.sourceUnavailable', 422);
            }
            if ($input['is_mother']) {
                throw new PlantException('plants.errors.motherGrowthOnly', 422);
            }
            $prototype->is_cutting = true;
            $prototype->source_plant_id = $source->id;
            $this->changes->startPhase($prototype, 'cutting', $time);
        } elseif ($planned) {
            $prototype->phase = 'planned';
        } else {
            $first = collect($settings->stages)->first(fn ($stage) => ! in_array($stage['id'], ['planned', 'cutting', 'archived'], true));
            if (! $first) {
                throw new PlantException('plants.errors.actionUnavailable', 422);
            }
            $this->changes->startPhase($prototype, $first['id'], $time);
        }
        $previousLocation = ($input['use_selected_location'] ?? false) ? null : app(LifecycleRelocation::class)->apply($current, $prototype, $settings);
        $prototype->loadMissing(Plant::locationRelations());
        $plants = [];
        foreach ($requests as $request) {
            $plant = clone $prototype;
            $plant->fill($request)->save();
            $plants[] = $plant;
        }
        $seeds = $planned || $source ? [] : app(Inventory::class)->issueSowingSeeds($current, $plants);
        foreach ($plants as $plant) {
            if ($deviceIds) {
                $plant->devices()->attach($deviceIds);
            }
            $this->changes->recordEvent($plant, 'created', null, $time, $current, [
                'seed_movement_id' => $seeds[$plant->id] ?? null,
                'previous_location' => $previousLocation,
                'automatic_relocation' => $previousLocation !== null,
            ]);
            DB::afterCommit(fn () => Log::notice('plant.created', ['actor_uuid' => $current->uuid, 'plant_uuid' => $plant->id]));
        }

        return $plants;
    }

    public function delete(User $actor, Plant $target, int $version): void
    {
        DB::transaction(function () use ($actor, $target, $version) {
            $current = $this->changes->lockActor($actor);
            $plant = Plant::whereKey($target->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($current)->authorize('delete', $plant);
            $this->changes->assertVersion($plant, $version);
            app(AssetContexts::class)->lockForPlant($plant);
            $events = DB::table('plant_events')->where('plant_id', $plant->id)->select('id');
            DB::table('plant_event_documents')->whereIn('plant_event_id', $events)->delete();
            DB::table('plant_events')->where('plant_id', $plant->id)->delete();
            $plant->devices()->detach();
            DB::table('deleted_plant_creations')->insert(['creation_key' => $plant->creation_key]);
            $plant->delete();
        });
        Log::notice('plant.deleted', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $target->id]);
    }

    private function adjustDurations(Plant $plant, array $overrides): array
    {
        $snapshot = $plant->duration_snapshot;
        $changes = [];
        foreach ($overrides as $phase => $value) {
            $current = $snapshot['durations'][$phase] ?? null;
            if ($current === null) {
                throw ValidationException::withMessages(['duration_overrides' => 'plants.validation.invalid']);
            }
            $original = $snapshot['original_durations'][$phase] ?? $current;
            $days = $value === null ? $original : (int) $value;
            if ($current === $days) {
                continue;
            }
            if ($days === $original) {
                unset($snapshot['original_durations'][$phase]);
            } else {
                $snapshot['original_durations'][$phase] = $original;
            }
            $snapshot['durations'][$phase] = $days;
            $changes[$phase] = ['from' => $current, 'to' => $days];
            if (! $plant->is_mother && $plant->phase === $phase && $plant->phase_started_at) {
                $plant->phase_due_at = $plant->phase_started_at->addDays($days);
            }
        }
        if ($changes) {
            if (empty($snapshot['original_durations'])) {
                unset($snapshot['original_durations']);
            }
            $plant->duration_snapshot = $snapshot;
        }

        return $changes;
    }

    public function update(User $actor, Plant $target, array $data): Plant
    {
        [$plant, $fields] = DB::transaction(function () use ($actor, $target, $data) {
            $current = $this->changes->lockActor($actor);
            $plant = Plant::whereKey($target->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($current)->authorize('update', $plant);
            $this->changes->assertVersion($plant, $data['version']);
            if ($plant->phase === 'archived') {
                throw new PlantException('plants.errors.archived');
            }
            $before = $plant->locationDetails();
            $strainChange = null;
            if (isset($data['strain_id']) && $data['strain_id'] !== $plant->strain_id) {
                // A source and its cuttings must stay consistent even across access boundaries.
                if ($plant->is_cutting || $plant->cuttings()->withoutGlobalScopes()->exists()) {
                    throw new PlantException('plants.errors.strainLocked', 422);
                }
                $reason = $data['strain_change_reason'] ?? null;
                if (! is_string($reason) || ! preg_match('/[^\s\p{Z}]/u', $reason) || mb_strlen($reason) > 2000) {
                    throw ValidationException::withMessages(['strain_change_reason' => 'plants.validation.strainChangeReason']);
                }
                $replacement = Strain::whereKey($data['strain_id'])->lockForUpdate()->first();
                if (! $replacement || $replacement->is_archived) {
                    throw new PlantException('plants.errors.strainUnavailable', 422);
                }
                $strainChange = [
                    'previous' => ['id' => $plant->strain_id, 'name' => $plant->strain->name],
                    'current' => ['id' => $replacement->id, 'name' => $replacement->name],
                    'reason' => preg_replace('/^[\s\p{Z}]+|[\s\p{Z}]+$/u', '', $reason),
                ];
                $plant->strain_id = $replacement->id;
                $plant->setRelation('strain', $replacement);
            }
            foreach (['name', 'notes'] as $field) {
                if (array_key_exists($field, $data)) {
                    $plant->$field = $field === 'name' ? Plant::normalizeName($data[$field] ?? null) : $data[$field];
                }
            }
            if (isset($data['location'])) {
                $this->locate($current, $plant, $data['location']);
            }
            if (array_key_exists('photo_document_id', $data)) {
                $document = $data['photo_document_id'] ? Document::whereKey($data['photo_document_id'])->lockForUpdate()->first() : null;
                if ($data['photo_document_id'] && (! $document || $document->format !== 'image' || $document->is_archived || ! Gate::forUser($current)->allows('view', $document))) {
                    throw new PlantException('plants.errors.photoUnavailable', 422);
                }
                if ($plant->photo_document_id) {
                    $plant->photos()->syncWithoutDetaching([$plant->photo_document_id]);
                }
                if ($document) {
                    $plant->photos()->syncWithoutDetaching([$document->id]);
                }
                $plant->photo_document_id = $document?->id;
            }
            $fields = array_values(array_intersect(array_keys($plant->getDirty()), ['name', 'notes', 'strain_id', 'site_id', 'room_id', 'zone_id', 'photo_document_id']));
            $durationChanges = $this->adjustDurations($plant, $data['duration_overrides'] ?? []);
            if ($durationChanges) {
                $fields[] = 'durations';
            }
            if (isset($data['is_mother']) && (bool) $data['is_mother'] !== $plant->is_mother) {
                if ($plant->phase !== 'growth' || ($data['is_mother'] && ! LifecycleDefinition::stage('cutting'))) {
                    throw new PlantException('plants.errors.motherGrowthOnly', 422);
                }
                $plant->is_mother = $data['is_mother'];
                if ($plant->is_mother) {
                    $plant->phase_due_at = null;
                } else {
                    $this->changes->startPhase($plant, 'growth', CarbonImmutable::now('UTC'));
                }
                $fields[] = 'is_mother';
            }
            app(AssetContexts::class)->lockForPlant($plant, $data['device_ids'] ?? []);
            if (array_key_exists('device_ids', $data)) {
                $ids = $this->devices($current, $data['device_ids']);
                $oldIds = $plant->devices()->withoutGlobalScopes()->orderBy('assets.id')->pluck('assets.id')->all();
                $visibleQuery = Asset::withoutGlobalScopes()->whereKey($oldIds);
                app(LocationAccess::class)->asset($visibleQuery, 'assets', $current);
                $visible = $visibleQuery->pluck('id')->all();
                // The editor cannot remove a shared association it was not allowed to see.
                $ids = array_values(array_unique([...$ids, ...array_diff($oldIds, $visible)]));
                sort($ids);
                if ($ids !== $oldIds) {
                    $plant->devices()->sync($ids);
                    $fields[] = 'devices';
                }
            }
            if (array_key_exists('summary_sensor_ids', $data) || in_array('devices', $fields, true)) {
                $deviceIds = $plant->devices()->pluck('assets.id')->all();
                $explicit = array_key_exists('summary_sensor_ids', $data);
                $plant->summary_sensor_ids = $this->summarySensors($explicit ? $data['summary_sensor_ids'] : $plant->summary_sensor_ids, $deviceIds, ! $explicit);
                if ($plant->isDirty('summary_sensor_ids')) {
                    $fields[] = 'summary_sensor_ids';
                }
            }
            if ($fields !== []) {
                $plant->version++;
                $plant->save();
                $this->changes->recordEvent($plant, 'updated', $plant->phase, CarbonImmutable::now('UTC'), $current, [
                    'fields' => $fields,
                    'previous_location' => $before,
                    'strain_change' => $strainChange,
                    'duration_changes' => $durationChanges ?: null,
                ]);
            }

            return [$plant, $fields];
        });
        Log::notice('plant.updated', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id, 'fields' => $fields]);

        return $plant->load($this->relations());
    }

    public function action(User $actor, Plant $target, array $data): Plant
    {
        return $this->actions->action($actor, $target, $data)->load($this->relations());
    }

    public function changeContainer(User $actor, Plant $target, array $data): Plant
    {
        return $this->actions->changeContainer($actor, $target, $data)->load($this->relations());
    }

    public function water(User $actor, Plant $target, array $data, bool $offline = false): Plant
    {
        return $this->actions->water($actor, $target, $data, $offline)->load($this->relations());
    }

    public function maintenanceTypes(): array
    {
        return app(PlantMaintenanceTypes::class)->records()->pluck('name')->all();
    }

    public function maintain(User $actor, Plant $target, array $data): Plant
    {
        return $this->actions->maintain($actor, $target, $data)->load($this->relations());
    }
}
