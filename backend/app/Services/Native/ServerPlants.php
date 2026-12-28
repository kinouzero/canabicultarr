<?php

namespace App\Services\Native;

use App\Http\Requests\RecordPlantActionRequest;
use App\Http\Requests\RecordPlantMaintenanceRequest;
use App\Http\Requests\RecordPlantWateringRequest;
use App\Http\Requests\SavePlantRequest;
use App\Models\Asset;
use App\Models\CommentTemplate;
use App\Models\LifecycleSetting;
use App\Models\Location;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Models\Zone;
use App\Services\InventoryLocations;
use App\Services\LifecycleDefinition;
use App\Services\LocationAccess;
use App\Services\LocationOptions;
use App\Services\LocationRecords;
use App\Services\PlantActions;
use App\Services\PlantChanges;
use App\Services\PlantTracking;
use App\Services\PlantWatering;
use App\Services\PlantWateringNeeds;
use App\Services\StrainCatalog;
use Carbon\CarbonImmutable;
use Illuminate\Contracts\Pagination\Paginator;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;
use Ramsey\Uuid\Uuid;

final class ServerPlants
{
    private const READ_SCREENS = ['serverPlantList', 'serverPlant', 'serverPlantDurations'];

    private const EDITORS = ['serverEditPlant', 'serverPlantDuration', 'serverChangeStrain', 'serverMovePlant'];

    private const BATCHES = ['serverMoveBatch', 'serverCareBatch', 'serverActionBatch', 'serverWaterBatch'];

    public const SCREENS = [
        ...self::READ_SCREENS, ...self::EDITORS, 'serverPlantPlaces', 'serverPlantStrains',
        'serverPlants', 'serverChooseStrain', 'serverChoosePlace', 'serverPlantBatch',
        'serverMovePlace', 'serverChooseBatchAction', ...self::BATCHES,
    ];

    private const SELECT_LIMIT = 20;

    public function __construct(private LocationAccess $access, private LocationOptions $locations, private PlantTracking $tracking) {}

    public static function links(User $actor): array
    {
        if (! $actor->can('viewAny', Plant::class)) {
            return [];
        }

        return [['screen' => $actor->can('create', Plant::class) ? 'serverPlants' : 'serverPlantList']];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values, ?string $occurredAt = null): array
    {
        $reading = in_array($screen, self::READ_SCREENS, true);
        abort_unless($actor->can($reading ? 'viewAny' : 'create', Plant::class), 403);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        abort_if($values !== null && ! in_array($screen, [...self::EDITORS, 'serverPlantBatch', ...self::BATCHES], true), 422);
        if ($values !== null || in_array($screen, [...self::EDITORS, 'serverPlants', 'serverPlant', 'serverPlantDurations', 'serverPlantBatch'], true)) {
            abort_if($page !== 1 || $search !== '', 422);
        }

        $criteria = ['page' => $page, 'per_page' => 30, 'search' => trim($search)];

        return $this->access->run($actor, fn () => match ($screen) {
            'serverPlants' => $this->menu($actor, $this->scope($actor, $id)),
            'serverPlantList' => $this->listing($actor, $id, $criteria),
            'serverPlant' => $this->details($actor, $this->plant($actor, $id)),
            'serverPlantDurations' => $this->durations($actor, $this->plant($actor, $id)),
            'serverPlantStrains' => $this->strains($actor, $criteria, $this->plant($actor, $id, editing: true)),
            'serverChooseStrain' => $this->strains($actor, $criteria, place: $this->scope($actor, $id)),
            'serverChoosePlace', 'serverMovePlace', 'serverPlantPlaces' => $this->places($actor, $screen, $id, $criteria),
            'serverPlantBatch' => $this->create($actor, $id, $values),
            'serverChooseBatchAction' => $this->batchActions($criteria, $this->scope($actor, $id)),
            'serverActionBatch', 'serverWaterBatch', 'serverMoveBatch', 'serverCareBatch' => $this->batch($actor, $screen, $id, $criteria, $values, $occurredAt),
            default => $this->editor($actor, $screen, $id, $values),
        });
    }

    private function scope(User $actor, string $key): ?Location
    {
        if ($key === '') {
            return null;
        }
        $place = app(ServerLocations::class)->resolve($key);
        abort_unless($actor->can('view', $place), 403);

        return $place;
    }

    private static function scopedId(?Location $place, string $id = ''): string
    {
        return $place ? $place->kind().':'.$place->id.($id === '' ? '' : ':'.$id) : $id;
    }

    private function menu(User $actor, ?Location $place): array
    {
        $key = self::scopedId($place);
        $rows = [['screen' => 'serverPlantList', 'id' => $key]];
        if (! $place || $this->access->record($actor, $place)) {
            $rows[] = ['screen' => 'serverChooseStrain', 'label' => 'serverPlantBatch', 'id' => $key];
        }
        $rows[] = ['screen' => 'serverMovePlace', 'label' => 'serverMoveBatch', 'id' => $key];
        $rows[] = ['screen' => 'serverCareBatch', 'id' => self::scopedId($place, (string) Str::uuid())];
        $rows[] = ['screen' => 'serverWaterBatch', 'id' => self::scopedId($place, Str::uuid().':'.LifecycleDefinition::settings()->version)];
        $rows[] = ['screen' => 'serverChooseBatchAction', 'label' => 'serverActionBatch', 'id' => $key];

        return ['subject' => $place->name ?? '', 'rows' => $rows];
    }

    public function plant(User $actor, string $id, bool $editing = false, bool $lock = false): Plant
    {
        abort_unless(Str::isUuid($id), 422);
        $plant = Plant::with(['strain', ...Plant::locationRelations()])
            ->when($lock, fn ($query) => $query->lockForUpdate())->findOrFail($id);
        abort_unless($actor->can($editing ? 'update' : 'view', $plant), 403);
        abort_if($editing && $plant->phase === 'archived', 409);

        return $plant;
    }

    public static function location(Plant $plant): string
    {
        $place = $plant->locationDetails();

        return implode(' › ', array_filter([$place['site']['name'] ?? null, $place['room']['name'] ?? null,
            $place['zone']['name'] ?? null], filled(...)));
    }

    public static function stage(array|string $stage): array
    {
        if (is_string($stage)) {
            $stage = LifecycleDefinition::stage($stage) ?? ['id' => $stage, 'name' => null];
        }
        if (filled($stage['name'])) {
            return ['name' => $stage['name']];
        }

        static $defaultIds;
        $defaultIds ??= array_column(LifecycleDefinition::defaults(), 'id');

        return in_array($stage['id'], $defaultIds, true)
            ? ['label' => $stage['id']] : ['name' => $stage['id']];
    }

    private static function caption(Plant $plant): string
    {
        return $plant->name !== null ? $plant->name.' · #'.substr($plant->id, 0, 8) : $plant->displayName();
    }

    private function listing(User $actor, string $id, array $criteria): array
    {
        $query = Plant::query();
        if ($id !== '') {
            [$kind, $uuid] = array_pad(explode(':', $id, 2), 2, '');
            $model = match ($kind) {
                'strain' => Strain::class,
                'site' => Site::class,
                'room' => Room::class,
                'zone' => Zone::class,
                default => abort(422),
            };
            abort_unless(Str::isUuid($uuid), 422);
            $parent = $model::findOrFail($uuid);
            abort_unless($actor->can('view', $parent), 403);
            // Ancestors may be visible only for navigation. Keep the plant access scope on every branch.
            $query = $parent instanceof Strain
                ? $query->whereBelongsTo($parent)
                : (new LocationRecords($parent))->plants();
        }

        return $this->plantRows($actor, $query, $criteria, $parent->name ?? '');
    }

    public function plantRows(User $actor, Builder $query, array $criteria, string $subject, bool $gallery = false): array
    {
        if ($actor->can('viewAny', Asset::class) && $actor->can('viewAny', Sensor::class)) {
            $query->withExists(['devices as has_channels' => fn ($devices) => $devices->has('sensors')]);
        }
        $plants = $this->search($actor, $criteria, $query, $gallery ? 10 : self::SELECT_LIMIT, cards: true);
        $records = $plants->getCollection()->filter(fn (Plant $plant) => $actor->can('view', $plant));
        app(PlantWateringNeeds::class)->prepare($records);
        $thumbnails = ServerCards::covers($actor, $records);
        $counts = array_count_values($plants->getCollection()->map(self::caption(...))->all());
        $rows = [];
        foreach ($records as $plant) {
            $stage = self::stage($plant->phase);
            $caption = self::caption($plant);
            $thumbnail = $thumbnails[$plant->id] ?? null;
            $rows[] = ['screen' => 'serverPlant', 'id' => $plant->id, 'name' => $caption,
                'card' => ServerCards::plant($actor, $plant),
                ...$thumbnail ? ['thumbnail' => $thumbnail] : [],
                'badge' => $stage['label'] ?? '', 'detail' => implode(' · ', array_filter([
                    $stage['name'] ?? null, $plant->name ? $plant->strain->name : null, self::location($plant),
                    $counts[$caption] > 1 ? substr($plant->id, -8) : null,
                ], filled(...)))];
        }

        return ['subject' => $subject, 'rows' => $rows, 'hasNext' => $plants->hasMorePages(), 'searchable' => true];
    }

    private function canChangeStrain(Plant $plant): bool
    {
        return ! $plant->is_cutting && ! $plant->cuttings()->exists();
    }

    private function details(User $actor, Plant $plant): array
    {
        $strain = $plant->strain;
        $place = $plant->zone ?? $plant->room ?? $plant->site;
        $stage = self::stage($plant->phase);
        $rows = [
            ['label' => 'currentStage', 'name' => $stage['name'] ?? '', 'badge' => $stage['label'] ?? ''],
            ['label' => 'plantLocation', 'detail' => self::location($plant)] + ($place && $actor->can('view', $place)
                ? ['screen' => 'serverLocation', 'id' => $place->kind().':'.$place->id] : []),
            ['label' => 'strain', 'name' => $strain->name] + ($actor->can('view', $strain) ? ['screen' => 'serverStrain', 'id' => $strain->id] : []),
        ];
        if ($plant->is_mother) {
            $rows[] = ['label' => 'plantMother'];
        }
        if ($plant->phase_started_at) {
            $rows[] = ['label' => 'stageSince', 'at' => $plant->phase_started_at->getTimestampMs()];
        }
        if ($plant->phase_due_at) {
            $rows[] = ['label' => 'stageDue', 'at' => $plant->phase_due_at->getTimestampMs(), 'warning' => $plant->phase_due_at->isPast()];
        }
        if ($plant->phase !== 'archived' && $actor->can('update', $plant)) {
            $key = $plant->id.':'.$plant->version;
            if ((LifecycleDefinition::stageForPlant($plant)['actions'] ?? []) || PlantWatering::available($plant, CarbonImmutable::now('UTC'))) {
                $rows[] = ['screen' => 'serverPlantActions', 'id' => $plant->id];
            }
            if (CommentTemplate::where('is_archived', false)->exists()) {
                $rows[] = ['screen' => 'serverTemplatePicker', 'id' => $plant->id];
            }
            $rows[] = ['screen' => 'serverEditPlant', 'id' => $key];
            $rows[] = ['screen' => 'serverPlantPlaces', 'id' => $plant->id];
            if (in_array($plant->phase, LifecycleDefinition::allowing('maintenance'), true)) {
                $rows[] = ['screen' => 'serverMaintainPlant', 'id' => $key.':'.Str::uuid()];
            }
            if ($this->canChangeStrain($plant)) {
                $rows[] = ['screen' => 'serverPlantStrains', 'id' => $plant->id];
            }
        }
        $rows[] = ['screen' => 'serverPlantHistory', 'id' => $plant->id];
        $rows[] = ['screen' => 'serverPlantDurations', 'id' => $plant->id];
        if ($actor->can('viewAny', Asset::class)) {
            $rows[] = ['screen' => 'serverPlantDevices', 'id' => $plant->id];
            if ($actor->can('viewAny', Sensor::class) && $plant->devices()->exists()) {
                $rows[] = ['screen' => 'serverPlantChannels', 'id' => $plant->id];
            }
        }
        $rows[] = ['screen' => 'serverPlantReminders', 'id' => $plant->id];
        array_push($rows, ...ServerRecordPhotos::links($actor, $plant), ...ServerPlantRecords::forPlant($actor, $plant));
        if (in_array($strain->classification, ['sativa', 'indica', 'hybrid'], true)) {
            $rows[] = ['label' => 'classification', 'badge' => 'trait_'.$strain->classification];
        }
        if (in_array($strain->seed_type, Strain::SEED_TYPES, true)) {
            $rows[] = ['label' => 'seedType', 'badge' => 'trait_'.$strain->seed_type];
        }
        foreach (['triploid', 'f1'] as $trait) {
            if ($strain->getAttribute('is_'.$trait)) {
                $rows[] = ['label' => 'trait_'.$trait];
            }
        }
        if ($plant->harvest_weight_grams !== null) {
            $rows[] = ['label' => 'harvestWeightGrams', 'detail' => $plant->harvest_weight_grams];
        }
        if (filled($plant->notes)) {
            $rows[] = ['label' => 'notes', 'detail' => $plant->notes];
        }

        $rows[0]['card'] = ServerCards::plant($actor, $plant);
        if ($thumbnail = ServerCards::covers($actor, collect([$plant]))[$plant->id] ?? null) {
            $rows[0]['thumbnail'] = $thumbnail;
        }

        if ($current = $plant->container_snapshot) {
            $rows[] = ['label' => 'serverTypeContainer', 'name' => $current['name'], 'detail' => $current['capacityLiters'].' L'];
        }

        // Older clients reject unknown navigation rows but ignore optional response fields.
        return ['subject' => $plant->displayName(), 'rows' => $rows]
            + ($actor->can('changeContainer', $plant) ? ['potPicker' => $plant->id.':'.$plant->version] : []);
    }

    private function durations(User $actor, Plant $plant): array
    {
        $editable = $plant->phase !== 'archived' && $actor->can('update', $plant);
        $rows = [['label' => 'stageDuration']];
        foreach (LifecycleDefinition::stages() as $stage) {
            $phase = $stage['id'];
            $days = $plant->duration_snapshot['durations'][$phase] ?? null;
            if ($days === null || in_array($phase, ['planned', 'archived'], true)) {
                continue;
            }
            $row = self::stage($stage) + ['detail' => (string) $days];
            if (isset($plant->duration_snapshot['original_durations'][$phase])) {
                $row['badge'] = 'serverDurationOverride';
            }
            if ($editable) {
                $row += ['screen' => 'serverPlantDuration', 'id' => $plant->id.':'.$plant->version.':'.$phase];
            }
            $rows[] = $row;
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows];
    }

    private function editor(User $actor, string $screen, string $id, ?array $values): array
    {
        abort_unless(in_array($screen, self::EDITORS, true), 404);
        $parts = explode(':', $id);
        $size = match ($screen) {
            'serverEditPlant' => 2,
            'serverMovePlant' => 4,
            default => 3,
        };
        abort_unless(count($parts) === $size && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[1]), 422);
        $plant = $this->plant($actor, $parts[0], editing: true);
        app(PlantChanges::class)->assertVersion($plant, (int) $parts[1]);
        $subject = $plant->displayName();
        $rows = [];
        switch ($screen) {
            case 'serverEditPlant':
                $fields = ['name' => $plant->name ?? '', 'notes' => $plant->notes ?? ''];
                break;
            case 'serverPlantDuration':
                $phase = $parts[2];
                $stage = LifecycleDefinition::stage($phase);
                $days = $plant->duration_snapshot['durations'][$phase] ?? null;
                abort_unless($stage && ! in_array($phase, ['planned', 'archived'], true) && $days !== null, 422);
                $initial = $plant->duration_snapshot['original_durations'][$phase] ?? $days;
                $rows = [self::stage($stage), ['label' => 'serverOriginalDays', 'detail' => (string) $initial]];
                $fields = ['days' => (string) $days, 'reset' => 'false'];
                break;
            case 'serverChangeStrain':
                abort_unless($this->canChangeStrain($plant) && $parts[2] !== $plant->strain_id, 422);
                $strain = $this->strain($actor, $parts[2]);
                $rows[] = ['label' => 'strain', 'detail' => $plant->strain->name.' → '.$strain->name];
                $fields = ['reason' => ''];
                break;
            case 'serverMovePlant':
                [$location, $name] = $this->destination($actor, $parts[2], $parts[3]);
                abort_if($plant->getAttribute($location['type'].'_id') === $location['id'], 422);
                $rows[] = ['label' => 'plantLocation', 'detail' => self::location($plant).' → '.$name];
                $fields = ['confirm' => 'false'];
                break;
        }
        if ($values === null) {
            return ['subject' => $subject, 'rows' => $rows, 'values' => $fields];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values) || array_filter($values, fn ($v) => ! is_string($v)), 422);
        if ($screen === 'serverPlantDuration') {
            abort_unless(in_array($values['reset'], ['false', 'true'], true), 422);
            abort_if($values['reset'] === 'false' && blank($values['days']), 422);
        }
        if ($screen === 'serverMovePlant') {
            abort_unless($values['confirm'] === 'true', 422);
        }
        $input = ['version' => $plant->version] + match ($screen) {
            'serverEditPlant' => ['name' => $values['name'], 'notes' => $values['notes'] === '' ? null : $values['notes']],
            'serverPlantDuration' => ['duration_overrides' => [$phase => $values['reset'] === 'true' ? null : $values['days']]],
            'serverChangeStrain' => ['strain_id' => $strain->id, 'strain_change_reason' => $values['reason']],
            'serverMovePlant' => ['location' => $location],
        };
        $rules = SavePlantRequest::plantRules(editing: true);
        $this->tracking->update($actor, $plant, Validator::make($input, $rules)->validate());

        return ['saved' => true];
    }

    private function strains(User $actor, array $criteria, ?Plant $plant = null, ?Location $place = null): array
    {
        abort_unless($actor->can('viewAny', Strain::class), 403);
        abort_if($place && ! $this->access->record($actor, $place), 404);
        abort_if($plant && ! $this->canChangeStrain($plant), 422);
        $records = app(StrainCatalog::class)->search($criteria);
        $restricted = app(InventoryLocations::class)->restricted($actor);
        $rows = [];
        foreach ($records as $strain) {
            if ($plant) {
                if ($plant->strain_id !== $strain->id) {
                    $rows[] = ['screen' => 'serverChangeStrain', 'id' => $plant->id.':'.$plant->version.':'.$strain->id, 'name' => $strain->name];
                }

                continue;
            }
            $item = $strain->seedInventoryItem;
            $available = ! $strain->seed_inventory_item_id || ($item && ($restricted ? $item->balances_sum_quantity_units : $item->total_units) > 0);
            $rows[] = ['name' => $strain->name] + match (true) {
                ! $available => ['warning' => true, 'badge' => 'serverMissing'],
                $place !== null => ['screen' => 'serverPlantBatch', 'id' => $strain->id.':'.self::scopedId($place).':'.Str::uuid()],
                default => ['screen' => 'serverChoosePlace', 'id' => $strain->id],
            };
        }

        return ['subject' => $plant?->displayName() ?? $place?->name ?? '', 'rows' => $rows, 'hasNext' => $records->hasMorePages(), 'searchable' => true];
    }

    private function strain(User $actor, string $id): Strain
    {
        abort_unless(Str::isUuid($id), 422);
        $strain = Strain::where('is_archived', false)->findOrFail($id);
        abort_unless($actor->can('view', $strain), 403);

        return $strain;
    }

    private function places(User $actor, string $screen, string $id, array $criteria): array
    {
        abort_unless($actor->can('viewAny', Site::class), 403);
        $scope = $screen === 'serverMovePlace' ? $this->scope($actor, $id) : null;
        $strain = $screen === 'serverChoosePlace' ? $this->strain($actor, $id) : null;
        $plant = $screen === 'serverPlantPlaces' ? $this->plant($actor, $id, editing: true) : null;
        $records = $this->locations->search($criteria);
        $this->access->prepare($actor, $records);
        $rows = [];
        foreach ($records as $place) {
            if (! $this->access->allows($actor, ['type' => $place->kind, 'id' => $place->id])) {
                continue;
            }
            $location = $place->kind.':'.$place->id;
            if ($plant && $plant->getAttribute($place->kind.'_id') === $place->id) {
                continue;
            }
            [$target, $key] = match ($screen) {
                // Keep one request identity for the life of a creation form, including network retries.
                'serverChoosePlace' => ['serverPlantBatch', $strain->id.':'.$location.':'.Str::uuid()],
                'serverPlantPlaces' => ['serverMovePlant', $plant->id.':'.$plant->version.':'.$location],
                default => ['serverMoveBatch', self::scopedId($scope, $location)],
            };
            $rows[] = ['screen' => $target, 'id' => $key, 'name' => self::placeName($place)];
        }

        return ['subject' => $plant?->displayName() ?? $strain?->name ?? $scope?->name ?? '', 'rows' => $rows, 'hasNext' => $records->hasMorePages(), 'searchable' => true];
    }

    private static function placeName(object $place): string
    {
        return implode(' › ', array_filter([$place->site_name, $place->room_name, $place->zone_name], filled(...)));
    }

    private function destination(User $actor, string $type, string $id): array
    {
        abort_unless(in_array($type, ['site', 'room', 'zone'], true) && Str::isUuid($id), 422);
        $location = ['type' => $type, 'id' => $id];
        abort_unless($this->access->allows($actor, $location), 404);

        return [$location, self::placeName($this->locations->find($type, $id))];
    }

    private function create(User $actor, string $id, ?array $values): array
    {
        $parts = explode(':', $id);
        abort_unless(count($parts) === 4 && Str::isUuid($parts[3]), 422);
        [$strainId, $type, $placeId, $request] = $parts;
        $strain = $this->strain($actor, $strainId);
        [$location, $name] = $this->destination($actor, $type, $placeId);
        if ($values === null) {
            $this->tracking->assertPlannedStock($actor, $strain);

            return ['subject' => $strain->name.' · '.$name, 'rows' => [['label' => 'planned']],
                'values' => ['amount' => '1', 'prefix' => '']];
        }
        abort_unless(count($values) === 2 && is_string($values['amount'] ?? null) && is_string($values['prefix'] ?? null), 422);
        $input = ['planned' => true, 'request_id' => $request, 'strain_id' => $strain->id,
            'name' => $values['prefix'], 'location' => $location, 'use_selected_location' => true];
        if ($values['amount'] !== '1') {
            $input['batch_size'] = $values['amount'];
        }
        $rules = SavePlantRequest::plantRules(editing: false, planned: true);
        $this->tracking->createBatch($actor, Validator::make($input, $rules)->validate());

        return ['saved' => true];
    }

    private function batchActions(array $criteria, ?Location $scope): array
    {
        $phases = (new LocationRecords($scope))->plants()->whereNotIn('phase', ['planned', 'archived'])->distinct()->get(['phase', 'is_mother'])->groupBy('phase');
        $settings = LifecycleDefinition::settings();
        $rows = [];
        foreach ($settings->stages as $stage) {
            $plants = $phases->get($stage['id']);
            if (! $plants) {
                continue;
            }
            foreach ($stage['actions'] as $action) {
                if ($action['requires_harvest_weight'] || ($action['target'] !== $stage['id'] && ! $plants->contains('is_mother', false))) {
                    continue;
                }
                $row = ServerPlantCare::transition($action);
                $terms = implode(' ', [$action['id'], $action['name'] ?? '', $stage['id'], $stage['name'] ?? '', $action['target'], $row['detail']]);
                if ($criteria['search'] === '' || Str::contains($terms, $criteria['search'], ignoreCase: true)) {
                    $rows[] = $row + ['screen' => 'serverActionBatch', 'id' => self::scopedId($scope, Str::uuid().':'.$settings->version.':'.$action['id'])];
                }
            }
        }
        $offset = ($criteria['page'] - 1) * $criteria['per_page'];

        return ['subject' => $scope?->name ?? '', 'rows' => array_slice($rows, $offset, $criteria['per_page']),
            'hasNext' => count($rows) > $offset + $criteria['per_page'], 'searchable' => true];
    }

    private function activities(User $actor, string $screen, string $id, array $criteria, ?array $values, ?Location $scope, ?string $occurredAt): array
    {
        $watering = $screen === 'serverWaterBatch';
        $parts = explode(':', $id);
        abort_unless(count($parts) === ($watering ? 2 : 3) && Str::isUuid($parts[0])
            && preg_match('/^[1-9]\d{0,9}$/D', $parts[1]), 422);
        [$request, $version] = $parts;
        abort_unless(LifecycleDefinition::settings()->version === (int) $version, 409);
        $query = (new LocationRecords($scope))->plants();
        $fields = ['comment' => '', 'confirm' => 'false'];
        if ($watering) {
            $fields = ['water_liters' => '', 'with_products' => 'false', ...$fields];
            $rows = [['label' => 'serverWaterBatchHint']];
            PlantWatering::eligible($query, CarbonImmutable::now('UTC'));
        } else {
            abort_unless(preg_match('/^[a-z][a-z0-9_]{0,31}$/D', $parts[2]), 422);
            $action = LifecycleDefinition::action($parts[2]);
            abort_unless($action && $action['from'] !== 'planned' && ! $action['requires_harvest_weight'], 409);
            $rows = [ServerPlantCare::transition($action), ['label' => 'serverActionBatchHint']];
            $query->where('phase', $action['from']);
            if ($action['from'] !== $action['target']) {
                $query->where('is_mother', false);
            }
        }
        if ($values === null) {
            return $this->selection($actor, $query, $criteria, $scope?->name ?? '', $fields, $rows);
        }
        abort_if(array_diff_key($fields, $values) || $values['confirm'] !== 'true', 422);
        $versions = $this->selectedVersions(array_diff_key($values, $fields), self::SELECT_LIMIT - count($fields));
        $input = ['comment' => $values['comment'] === '' ? null : $values['comment'], 'request_id' => $request];
        if ($watering) {
            abort_unless(in_array($values['with_products'], ['true', 'false'], true), 422);
            $input['with_products'] = $values['with_products'] === 'true';
            $input['water_liters'] = $values['water_liters'] === '' ? null : str_replace(',', '.', $values['water_liters']);
            $rules = (new RecordPlantWateringRequest)->rules();
        } else {
            $input['action'] = $action['id'];
            $rules = (new RecordPlantActionRequest)->rules();
        }
        $data = Validator::make($input, array_intersect_key($rules, $input))->validate();
        $data['occurred_at'] = $occurredAt;
        $this->apply($actor, $versions, $screen, $data, $scope, (int) $version);

        return ['saved' => true];
    }

    private function batch(User $actor, string $screen, string $id, array $criteria, ?array $values, ?string $occurredAt): array
    {
        // A move's destination already uses kind:uuid. A source prefix always has a suffix.
        $scope = null;
        $parts = explode(':', $id, 3);
        if (count($parts) === 3 && in_array($parts[0], ['site', 'room', 'zone'], true)) {
            $scope = $this->scope($actor, $parts[0].':'.$parts[1]);
            $id = $parts[2];
        }
        if (in_array($screen, ['serverWaterBatch', 'serverActionBatch'], true)) {
            return $this->activities($actor, $screen, $id, $criteria, $values, $scope, $occurredAt);
        }
        $source = (new LocationRecords($scope))->plants();
        if ($screen === 'serverCareBatch') {
            abort_unless(Str::isUuid($id), 422);
            if ($values === null) {
                $query = $source->whereIn('phase', LifecycleDefinition::allowing('maintenance'));

                return $this->selection($actor, $query, $criteria, $scope?->name ?? '', ['careType' => '', 'comment' => '']);
            }
            $data = $this->maintenance($id, $values);
            $data['occurred_at'] = $occurredAt;
            unset($values['careType'], $values['comment']);
            $limit = self::SELECT_LIMIT - 2;
        } else {
            $parts = explode(':', $id);
            abort_unless(count($parts) === 2, 422);
            [$location, $subject] = $this->destination($actor, ...$parts);
            if ($values === null) {
                $column = $location['type'].'_id';
                $query = $source->where('phase', '!=', 'archived')
                    ->where(fn ($query) => $query->whereNull($column)->orWhere($column, '!=', $location['id']));

                return $this->selection($actor, $query, $criteria, $scope ? $scope->name.' → '.$subject : $subject);
            }
            $data = ['location' => $location];
            $limit = self::SELECT_LIMIT;
        }
        $this->apply($actor, $this->selectedVersions($values, $limit), $screen, $data, $scope);

        return ['saved' => true];
    }

    public function maintenance(string $id, array $values): array
    {
        abort_unless(is_string($values['careType'] ?? null) && is_string($values['comment'] ?? null), 422);
        $input = ['type' => trim(preg_replace('/\s+/u', ' ', $values['careType'])),
            'comment' => $values['comment'] === '' ? null : $values['comment'], 'request_id' => $id];
        $rules = (new RecordPlantMaintenanceRequest)->rules();

        return Validator::make($input, array_intersect_key($rules, $input))->validate();
    }

    private function search(User $actor, array $criteria, Builder $query, int $limit = self::SELECT_LIMIT, bool $cards = false): Paginator
    {
        $query->with([$cards ? 'strain:id,name,classification,is_triploid,is_f1,seed_type' : 'strain:id,name', ...Plant::locationRelations()]);
        if ($criteria['search'] !== '') {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($criteria['search'])).'%';
            $reference = preg_match('/^#([a-f0-9-]{1,36})$/iD', $criteria['search'], $parts) ? '%'.Str::lower($parts[1]).'%' : $pattern;
            $query->where(fn ($query) => $query->whereRaw("plants.name_key LIKE ? ESCAPE '!'", [$pattern])
                ->orWhereHas('strain', fn ($query) => $query->whereRaw("strains.name_key LIKE ? ESCAPE '!'", [$pattern]))
                ->orWhereRaw("LOWER(CAST(plants.id AS VARCHAR)) LIKE ? ESCAPE '!'", [$reference]));
        }
        $plants = $query->orderBy('name_key')->orderBy('id')->simplePaginate($limit, ['*'], 'page', $criteria['page']);
        $this->access->prepare($actor, $plants);

        return $plants;
    }

    private function selection(User $actor, Builder $query, array $criteria, string $subject, array $fields = [], array $rows = []): array
    {
        $plants = $this->search($actor, $criteria, $query, self::SELECT_LIMIT - count($fields));
        $subjects = [];
        foreach ($plants as $plant) {
            if (! $actor->can('update', $plant)) {
                continue;
            }
            $place = $plant->locationDetails();
            $name = self::caption($plant);
            $caption = implode(' · ', array_filter([
                $name, $place['zone']['name'] ?? $place['room']['name'] ?? $place['site']['name'] ?? null,
            ], filled(...)));
            $subjects['plant_'.$plant->id.'_'.$plant->version] = Str::limit($caption, 250);
        }
        // UUIDv7 prefixes often collide within a batch. Keep equal captions distinguishable.
        $counts = array_count_values($subjects);
        foreach ($subjects as $key => $caption) {
            if ($counts[$caption] > 1) {
                $subjects[$key] .= ' · '.substr(explode('_', $key)[1], -8);
            }
        }
        $panel = ['subject' => $subject, 'searchable' => true, 'hasNext' => $plants->hasMorePages()];
        if (! $subjects) {
            return $panel;
        }

        return $panel + ['rows' => [...$rows, ['label' => 'serverSelectionPage']], 'subjects' => $subjects,
            'values' => $fields + array_fill_keys(array_keys($subjects), 'false')];
    }

    private function selectedVersions(array $values, int $limit): array
    {
        abort_if(count($values) > $limit, 422);
        $selected = $seen = [];
        foreach ($values as $key => $value) {
            abort_unless(is_string($key) && preg_match('/^plant_([a-f0-9-]{36})_([1-9][0-9]{0,9})$/D', $key, $parts)
                && Str::isUuid($parts[1]) && ! isset($seen[$parts[1]]) && in_array($value, ['true', 'false'], true), 422);
            $seen[$parts[1]] = true;
            if ($value === 'true') {
                $selected[$parts[1]] = (int) $parts[2];
            }
        }
        abort_unless($selected, 422);

        return $selected;
    }

    private function apply(User $actor, array $versions, string $screen, array $data, ?Location $scope, ?int $cycleVersion = null): void
    {
        DB::transaction(function () use ($actor, $versions, $screen, $data, $scope, $cycleVersion) {
            $changes = app(PlantChanges::class);
            $current = $changes->lockActor($actor);
            abort_unless($current->can('create', Plant::class), 403);
            $plants = (new LocationRecords($scope))->plants()->whereKey(array_keys($versions))->orderBy('id')->lockForUpdate()->get();
            abort_unless($plants->count() === count($versions), 404);
            $this->access->prepare($current, $plants);
            if ($cycleVersion !== null) {
                $settings = LifecycleSetting::lockForUpdate()->findOrFail(1);
                abort_unless($settings->version === $cycleVersion, 409);
                request()->attributes->set('lifecycle.settings', $settings);
            }

            // Reject the whole selection before recording any event or registering a new maintenance type.
            $now = isset($data['occurred_at']) ? CarbonImmutable::parse($data['occurred_at']) : CarbonImmutable::now('UTC');
            foreach ($plants as $plant) {
                abort_unless($current->can('update', $plant), 403);
                $changes->assertVersion($plant, $versions[$plant->id]);
                abort_if($plant->phase === 'archived', 409);
                $stage = LifecycleDefinition::stageForPlant($plant);
                abort_unless(match ($screen) {
                    'serverCareBatch' => $stage['maintenance'] ?? false,
                    'serverWaterBatch' => PlantWatering::available($plant, $now)
                        && (! $data['with_products'] || ! PlantWatering::duringFlush($plant, $now)),
                    'serverActionBatch' => $plant->phase !== 'planned' && collect($stage['actions'] ?? [])
                        ->contains(fn ($action) => $action['id'] === $data['action'] && ! $action['requires_harvest_weight']),
                    'serverMoveBatch' => true,
                }, 409);
            }
            $actions = app(PlantActions::class);
            foreach ($plants as $plant) {
                $input = [...$data, 'version' => $plant->version];
                if (isset($data['request_id'])) {
                    $input['request_id'] = Uuid::uuid5($data['request_id'], $plant->id)->toString();
                }
                match ($screen) {
                    'serverMoveBatch' => $this->tracking->update($current, $plant, $input),
                    'serverCareBatch' => $actions->maintain($current, $plant, $input),
                    'serverWaterBatch' => $actions->water($current, $plant, $input),
                    'serverActionBatch' => $actions->action($current, $plant, $input),
                };
            }
        });
    }
}
