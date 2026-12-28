<?php

namespace App\Services;

use App\Models\Document;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Strain;
use App\Models\User;
use Illuminate\Support\Facades\DB;

final class MobilePlantCatalog
{
    private const LIMIT = 100;

    private const PAGE = 50;

    public function read(User $actor, array $siteIds, bool $checkOnly, LocationOptions $locationOptions, bool $native = false, int $page = 1): array
    {
        $offset = ($page - 1) * self::LIMIT;
        $query = Plant::query()->where('phase', '!=', 'archived')
            ->where(function ($query) use ($siteIds) {
                $query->whereIn('site_id', $siteIds)
                    ->orWhereHas('room', fn ($room) => $room->whereIn('site_id', $siteIds))
                    ->orWhereHas('zone.room', fn ($room) => $room->whereIn('site_id', $siteIds));
            })
            ->orderBy('id')->offset($offset)->limit(self::LIMIT + 1);
        $columns = ['id', 'site_id', 'room_id', 'zone_id'];

        if (! $checkOnly) {
            $columns = [...$columns, 'name', 'strain_id', 'phase', 'version', 'phase_started_at', 'phase_due_at', 'duration_snapshot', 'is_mother'];
            $strain = $native ? 'strain:id,name,classification,is_triploid,is_f1,seed_type' : 'strain:id,name';
            if ($native) {
                // Keep the event access scope and never download private snapshots or comments here.
                $query->with(['events' => fn ($events) => $events
                    ->select(['id', 'plant_id', 'kind', 'occurred_at'])
                    ->orderByDesc('occurred_at')->orderByDesc('recorded_at')->orderByDesc('plant_version')->limit(3)]);
            }
            $query->with([$strain, 'site:id,name', 'room:id,site_id,name', 'room.site:id,name',
                'zone:id,room_id,name', 'zone.room:id,site_id,name', 'zone.room.site:id,name']);
        }

        $records = $query->get($columns);
        $plants = $records->take(self::LIMIT);
        // Names and phases may go stale without affecting the user's access.
        $scope = $plants->map(fn (Plant $plant) => $plant->only(['id', 'site_id', 'room_id', 'zone_id']))->all();
        $canCreate = $actor->can('create', Plant::class);
        [$locations, $moreLocations, $codes] = $canCreate || $native
            ? $locationOptions->offlineChoices($actor, $siteIds, self::LIMIT, $offset)
            : [[], false, []];
        $includeStrains = $native ? $siteIds !== [] && $actor->can('viewAny', Strain::class) : $locations !== [];
        $fields = ['id', 'name'];
        if ($native && ! $checkOnly) {
            $fields = [...$fields, 'classification', 'is_triploid', 'is_f1', 'seed_type', 'thc', 'cbd', 'theoretical_yield', 'lineage'];
        }
        $choices = $includeStrains ? Strain::query()->where('is_archived', false)->orderBy('name_key')->orderBy('id')
            ->offset($offset)->limit(self::LIMIT + 1)->get($fields) : collect();
        $strains = $choices->take(self::LIMIT)->map(fn (Strain $strain) => $strain->only(['id', 'name']))->all();
        $canUpload = $actor->can('create', Document::class);
        $canConsume = $actor->can('create', InventoryItem::class);
        $version = hash('sha256', json_encode([$canCreate, $scope, $locations, $strains, $canUpload, $canConsume, $actor->inventory_location_access], JSON_THROW_ON_ERROR));
        if ($checkOnly) {
            return ['version' => $version];
        }

        $stages = array_column(LifecycleDefinition::stages(), null, 'id');
        app(LocationAccess::class)->prepare($actor, $plants);
        $recipes = $canCreate && $canConsume ? app(MobileWateringRecipes::class)->read($plants, $stages, app(FertilizerSchedule::class)) : [];

        $now = now('UTC')->toImmutable();
        $wateringDue = $native && $canCreate && $plants->isNotEmpty()
            ? app(PlantWateringSelection::class)->due(Plant::whereKey($plants->modelKeys()), $now)->pluck('id')->flip()
            : collect();
        $showFertilizer = $wateringDue->isNotEmpty() && LifecycleDefinition::settings()->watering_default_mode === 'alternate';
        if ($showFertilizer) {
            $plants->only($wateringDue->keys()->all())->load('recentWaterings');
        }
        $morePlants = $records->count() > self::LIMIT;
        $more = $morePlants || $moreLocations || $choices->count() > self::LIMIT;

        return [
            'version' => $version,
            'truncated' => $morePlants,
            ...($native ? [
                'nextPage' => $more ? $page + 1 : null,
                'directory' => [
                    'locations' => array_map(fn ($entry) => [...$entry, 'code' => $codes[$entry['id']]], $locations),
                    'strains' => $choices->take(self::LIMIT)->map(fn (Strain $strain) => [
                        ...$strain->only(['id', 'name', 'thc', 'cbd', 'lineage']),
                        ...self::traits($strain),
                        'yieldPerM2' => $strain->theoretical_yield,
                    ])->all(),
                ],
            ] : []),
            'creation' => ['locations' => $canCreate ? $locations : [], 'strains' => $canCreate ? $strains : []],
            'plants' => $plants->map(function (Plant $plant) use ($stages, $actor, $recipes, $canUpload, $native, $now, $wateringDue, $showFertilizer) {
                $location = $plant->locationDetails();
                $canUpdate = $actor->can('update', $plant);
                $canWater = $canUpdate && PlantWatering::available($plant, $now);
                $needsWater = $canWater && $wateringDue->has($plant->id);

                return [
                    'id' => $plant->id,
                    'name' => $plant->displayName(),
                    'strain' => $plant->strain->name,
                    'phase' => $plant->phase,
                    'phaseName' => $stages[$plant->phase]['name'] ?? null,
                    'version' => $plant->version,
                    ...($native ? [
                        'locationId' => $location['id'] ?? null,
                        'strainId' => $plant->strain_id,
                        'canCopy' => $canUpdate && $location !== null,
                        'wateringDue' => $needsWater,
                        'nextWithProducts' => $needsWater && $showFertilizer ? PlantWatering::schedule($plant)['nextWithProducts'] : null,
                        'summary' => [
                            ...self::traits($plant->strain),
                            'mother' => $plant->is_mother,
                            'startedAt' => $plant->phase_started_at?->getTimestampMs(),
                            'dueAt' => $plant->phase_due_at?->getTimestampMs(),
                            'nextAction' => self::scheduledAction($plant, $stages),
                            'recent' => $plant->events->map(fn (PlantEvent $event) => [
                                'kind' => $event->kind,
                                'at' => $event->occurred_at->getTimestampMs(),
                            ])->all(),
                        ],
                    ] : []),
                    'canPhotograph' => $canUpdate && $canUpload && $location !== null,
                    'canMaintain' => ($stages[$plant->phase]['maintenance'] ?? false) && $canUpdate,
                    'waterLiters' => $stages[$plant->phase]['water_liters'] ?? null,
                    'wateringRecipe' => $canWater ? ($recipes[$plant->id] ?? null) : null,
                    'canWater' => $canWater,
                    'location' => array_values(array_filter([
                        $location['site']['name'] ?? null, $location['room']['name'] ?? null, $location['zone']['name'] ?? null,
                    ])),
                ];
            })->all(),
        ];
    }

    private static function scheduledAction(Plant $plant, array $stages): ?array
    {
        if (! $plant->phase_due_at || $plant->is_mother || $plant->phase === 'planned') {
            return null;
        }
        $action = LifecycleDefinition::nextAction($plant->phase);
        if (! $action) {
            return null;
        }

        // Only describe the transition. Inventory and location settings stay on the server.
        return [
            'id' => $action['id'],
            'name' => $action['name'],
            'target' => $action['target'],
            'targetName' => $stages[$action['target']]['name'] ?? null,
            'requiresHarvestWeight' => $action['requires_harvest_weight'] ?? false,
        ];
    }

    private static function traits(Strain $strain): array
    {
        return [
            'classification' => $strain->classification,
            'triploid' => $strain->is_triploid,
            'f1' => $strain->is_f1,
            'seedType' => $strain->seed_type,
        ];
    }

    public function history(User $actor, string $plantId, array $siteIds, int $version, int $after): array
    {
        // The same plant lock protects edits and event corrections. Each page must describe the same version.
        return DB::transaction(function () use ($actor, $plantId, $siteIds, $version, $after) {
            $plant = Plant::with([...Plant::locationRelations(), 'strain:id,name'])->sharedLock()->findOrFail($plantId);
            $site = $plant->locationDetails()['site'] ?? null;
            abort_unless($site && in_array($site['id'], $siteIds, true) && $actor->can('update', $plant), 403);
            abort_if($plant->phase === 'archived' || $plant->version !== $version || $after >= $version, 409);

            $events = $plant->events()->with('latestRevision')
                ->where('plant_version', '>', $after)->orderBy('plant_version')->limit(self::PAGE + 1)
                ->get(['id', 'plant_version', 'kind', 'from_phase', 'to_phase', 'snapshot', 'comment', 'occurred_at', 'recorded_at']);

            return [
                'plant' => [
                    'id' => $plant->id, 'version' => $plant->version, 'name' => $plant->name,
                    'phase' => $plant->phase, 'createdAt' => $plant->created_at->getTimestampMs(),
                    'strain' => $plant->strain->name, 'siteId' => $site['id'], 'site' => $site['name'],
                ],
                ...($after === 0 ? app(MobileOfflineFiles::class)->forPlant($actor, $plant) : []),
                'events' => $events->take(self::PAGE)->map(self::event(...))->values()->all(),
                'hasMore' => $events->count() > self::PAGE,
            ];
        });
    }

    private static function event(PlantEvent $event): array
    {
        // Do not export the raw snapshot, actor, previous location, stock links or private attachments.
        $values = $event->currentValues();
        $watering = $values['watering'];
        $snapshot = $event->snapshot;
        $changedStage = $event->from_phase !== $event->to_phase;
        // A web snapshot can carry an earlier weight. Imported stages only store their own measurement.
        $weighed = $event->kind === 'imported'
            ? ($snapshot['origin'] ?? null) === 'native' && $changedStage && $event->from_phase !== null
            : ($snapshot['lifecycle_action']['requires_harvest_weight'] ?? $event->kind === 'start_maturation');

        return [
            'id' => $event->id, 'version' => $event->plant_version,
            'occurredAt' => $event->occurred_at->getTimestampMs(), 'recordedAt' => $event->recorded_at->getTimestampMs(),
            'comment' => $values['comment'] ?? '',
            'action' => [
                'kind' => $event->kind, 'name' => $snapshot['lifecycle_action']['name'] ?? null,
                'phase' => $event->to_phase, 'changedStage' => $changedStage,
                'maintenance' => $values['maintenance']['type'] ?? null,
                'liters' => isset($watering['water_liters']) ? (string) $watering['water_liters'] : null,
                'withFertilizer' => $watering['with_products'] ?? null,
                'weightGrams' => $weighed ? $snapshot['harvest_weight_grams'] ?? null : null,
            ],
        ];
    }
}
