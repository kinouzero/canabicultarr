<?php

namespace App\Http\Resources;

use App\Enums\AssetCategory;
use App\Enums\AssetStatus;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\User;
use App\Services\LifecycleDefinition;
use App\Services\PlantMeasurements;
use App\Services\PlantWatering;
use App\Services\RecordPhotoGallery;
use Illuminate\Http\Request;

class PlantResource extends LocationAwareResource
{
    public function toArray(Request $request): array
    {
        $source = $this->sourcePlant;
        $canEdit = $request->user()->can('update', $this->resource);

        return [
            ...self::phaseData($this->resource),
            'sourcePlant' => $source ? ['id' => $source->id, 'name' => $source->displayName()] : null,
            'cuttingsCount' => $this->cuttings_count ?? $this->cuttings()->count(),
            'container' => $this->container_snapshot, 'id' => $this->id, 'name' => $this->resource->displayName(), 'givenName' => $this->name, 'notes' => $this->notes,
            'strain' => StrainResource::summary($this->strain),
            'harvestWeightGrams' => $this->harvest_weight_grams,
            'startedAt' => $this->started_at?->toISOString(),
            'durationSnapshot' => $this->duration_snapshot,
            'location' => $this->resource->locationDetails(),
            'watering' => PlantWatering::state($this->resource),
            'measurements' => app(PlantMeasurements::class)->state($this->resource),
            'summarySensorIds' => app(PlantMeasurements::class)->summaryIds($this->resource),
            'photoUrl' => self::photoUrl($this->resource, $request->user()),
            'hasOwnPhoto' => app(RecordPhotoGallery::class)->primaryPhoto($this->resource, $request->user()) !== null,
            'devices' => $this->devices->map(fn ($asset) => ['id' => $asset->id, 'name' => $asset->name, 'status' => $asset->status->value, 'category' => $asset->category->value, 'canActivate' => $asset->category === AssetCategory::Pump && $asset->status === AssetStatus::Active && $asset->pump_control !== null && $request->user()->can('update', $asset)])->values()->all(),
            'version' => $this->version, 'canDelete' => $request->user()->can('delete', $this->resource), 'canManage' => $this->phase !== 'archived' && $canEdit,
            'canReviewCorrections' => $canEdit,
            'canConsume' => $canEdit && $request->user()->can('create', InventoryItem::class),
            'canChangeContainer' => $request->user()->can('changeContainer', $this->resource),
        ];
    }

    public static function photoUrl(Plant $plant, User $user): ?string
    {
        $gallery = app(RecordPhotoGallery::class);
        if ($gallery->primaryPhoto($plant, $user)) {
            return '/api/v1/plants/'.$plant->id.'/photo?version='.$plant->version;
        }
        $photo = $gallery->inheritedCover($plant);

        return $photo ? '/api/v1/documents/'.$photo->id.'/preview?version='.$photo->version : null;
    }

    public static function phaseData(Plant $plant): array
    {
        $zone = config('app.display_timezone') ?? 'UTC';
        $start = $plant->phase_started_at?->toImmutable()->setTimezone($zone)->startOfDay();
        $day = $start ? max(1, (int) $start->diffInDays(now($zone)->startOfDay(), false)) : null;
        $stage = LifecycleDefinition::stageForPlant($plant);
        $actions = $stage['actions'] ?? [];
        $action = $plant->is_mother ? null : (LifecycleDefinition::nextAction($plant->phase)['id'] ?? null);

        return [
            'isMother' => $plant->is_mother, 'isCutting' => $plant->is_cutting,
            'phase' => $plant->phase, 'availableActions' => $actions, 'stageDefinition' => $stage,
            'phaseStartedAt' => $plant->phase_started_at?->toISOString(), 'phaseDueAt' => $plant->phase_due_at?->toISOString(),
            'day' => $day, 'week' => $day !== null && $plant->phase_due_at ? intdiv($day - 1, 7) + 1 : null,
            'isOverdue' => $plant->phase_due_at !== null && $plant->phase_due_at->isPast(),
            'nextAction' => $action,
        ];
    }
}
