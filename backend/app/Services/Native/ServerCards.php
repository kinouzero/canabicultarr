<?php

namespace App\Services\Native;

use App\Http\Resources\PlantResource;
use App\Models\Document;
use App\Models\Plant;
use App\Models\Strain;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\DocumentThumbnail;
use App\Services\InventoryLocations;
use App\Services\LifecycleDefinition;
use App\Services\PlantWatering;
use App\Services\PlantWateringNeeds;
use Carbon\CarbonImmutable;
use Illuminate\Support\Collection;
use Illuminate\Support\Str;

final class ServerCards
{
    /** Resolve accessible cover images once for the current page, including inherited photos. */
    public static function covers(User $actor, Collection $records): array
    {
        if ($records->isEmpty() || ! $actor->can('viewAny', Document::class)) {
            return [];
        }
        $strains = $records->map(fn ($record) => $record instanceof Strain ? $record->id : $record->strain_id);
        $cover = Document::select('documents.id')->join('strain_photos', 'strain_photos.document_id', '=', 'documents.id')
            ->whereColumn('strain_photos.strain_id', 'strains.id')->where('documents.format', 'image')
            ->whereIn('documents.media_type', ['image/jpeg', 'image/png', 'image/webp'])
            ->where('documents.is_archived', false)->latest('documents.created_at')->orderByDesc('documents.id')->limit(1);
        $inherited = Strain::whereKey($strains->unique()->values()->all())->select('strains.id')
            ->addSelect(['cover' => $cover])->get()->pluck('cover', 'id');
        $ids = $records->whereInstanceOf(Plant::class)->pluck('photo_document_id')->concat($inherited)
            ->filter()->unique()->values()->all();
        $images = app(DocumentThumbnail::class)->inlineJpegs($actor, $ids);
        $result = [];
        foreach ($records as $record) {
            $strain = $record instanceof Strain ? $record->id : $record->strain_id;
            $result[$record->id] = $images[$record->photo_document_id ?? ''] ?? $images[$inherited[$strain] ?? ''] ?? null;
        }

        return $result;
    }

    private static function traits(Strain $strain): array
    {
        return array_values(array_filter([
            in_array($strain->classification, ['sativa', 'indica', 'hybrid'], true) ? 'trait_'.$strain->classification : null,
            $strain->is_triploid ? 'trait_triploid' : null,
            $strain->is_f1 ? 'trait_f1' : null,
            in_array($strain->seed_type, Strain::SEED_TYPES, true) ? 'trait_'.$strain->seed_type : null,
        ]));
    }

    public static function plant(User $actor, Plant $plant): array
    {
        $strain = $plant->strain;
        $phase = PlantResource::phaseData($plant);
        $need = app(PlantWateringNeeds::class)->state($plant);
        $watering = PlantWatering::available($plant, CarbonImmutable::now('UTC')) ? PlantWatering::schedule($plant) : null;
        $links = [];
        if ($actor->can('view', $strain)) {
            $links[] = ['screen' => 'serverStrain', 'id' => $strain->id];
        }
        $place = $plant->zone ?? $plant->room ?? $plant->site;
        if ($place && $actor->can('view', $place)) {
            $links[] = ['screen' => 'serverLocation', 'id' => $place->kind().':'.$place->id];
        }
        if ($plant->has_channels ?? false) {
            $links[] = ['screen' => 'serverPlantChannels', 'id' => $plant->id];
        }
        $key = $plant->id.':'.$plant->version;
        if ($plant->phase !== 'archived' && $actor->can('update', $plant)) {
            if ($watering) {
                $links[] = ServerPlantCare::waterLink($plant, (bool) $watering['nextWithProducts']);
            }
            if (in_array($plant->phase, LifecycleDefinition::allowing('maintenance'), true)) {
                $links[] = ['screen' => 'serverMaintainPlant', 'id' => $key.':'.Str::uuid()];
            }
            if ($watering || $phase['availableActions']) {
                $links[] = ['screen' => 'serverPlantActions', 'id' => $plant->id];
            }
            $links[] = ['screen' => 'serverEditPlant', 'id' => $key];
        }
        if ($actor->can('delete', $plant)) {
            $links[] = ['screen' => 'serverDeletePlant', 'id' => $key];
        }

        return [
            'traits' => self::traits($strain), 'links' => $links,
            'strain' => $strain->name, 'location' => ServerPlants::location($plant),
            'stageName' => $phase['stageDefinition']['name'] ?? null, 'day' => $phase['day'],
            'since' => $plant->phase_started_at?->getTimestampMs(), 'due' => $plant->phase_due_at?->getTimestampMs(),
            'wateringDue' => $watering ? $need['needed'] : null,
            'lastWatering' => $watering ? $plant->recentWaterings->first()?->occurred_at?->getTimestampMs() : null,
        ];
    }

    public static function strain(User $actor, Strain $strain): array
    {
        $links = [];
        $stock = $strain->seedInventoryItem;
        $units = $stock && $actor->can('view', $stock)
            ? (app(InventoryLocations::class)->restricted($actor) ? $stock->balances_sum_quantity_units : $stock->total_units)
            : null;
        if (! $strain->is_archived && (! $strain->seed_inventory_item_id || $units > 0) && $actor->can('create', Plant::class)) {
            $links[] = ['screen' => 'serverChoosePlace', 'id' => $strain->id];
        }
        if ($actor->can('update', $strain)) {
            $key = $strain->id.':'.$strain->version;
            $links[] = ['screen' => 'serverEditStrain', 'id' => $key];
            $links[] = ['screen' => $strain->is_archived ? 'serverRestoreStrain' : 'serverArchiveStrain', 'id' => $key];
        }

        return [
            'traits' => self::traits($strain), 'links' => $links,
            'seedStock' => $units === null ? null : rtrim(rtrim(StockQuantity::format((int) $units), '0'), '.'),
            'yield' => $strain->theoretical_yield, 'thc' => $strain->thc, 'cbd' => $strain->cbd,
        ];
    }
}
