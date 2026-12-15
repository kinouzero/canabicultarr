<?php

namespace App\Http\Resources;

use Illuminate\Http\Request;
use Illuminate\Http\Resources\Json\JsonResource;
use Illuminate\Support\Facades\Gate;

class PlantEventResource extends JsonResource
{
    public function toArray(Request $request): array
    {
        $values = $this->resource->currentValues();
        $watering = $values['watering'];

        $restorable = [];
        if ($watering && ! $watering['with_products']) {
            $restorable = $watering['fertilizers'] ?? [];
            $values['watering']['fertilizers'] = [];
        }

        return [
            'id' => $this->id,
            'kind' => $this->kind,
            'revision' => $this->resource->latestRevision?->plant_version,
            'fromPhase' => $this->from_phase,
            'toPhase' => $this->to_phase,
            'comment' => $values['comment'],
            'container' => $this->snapshot['container'] ?? null,
            'substrates' => $values['substrates'],
            'harvestWeightGrams' => $this->snapshot['harvest_weight_grams'] ?? null,
            'attachments' => $this->documents
                ->filter(fn ($document) => Gate::forUser($request->user())->allows('view', $document))
                ->map(fn ($document) => [
                    'id' => $document->id, 'title' => $document->title, 'originalName' => $document->original_name,
                    'mediaType' => $document->media_type, 'sizeBytes' => $document->size_bytes,
                ])->values(),
            'maintenance' => $values['maintenance'],
            'watering' => $this->kind === 'watered' ? [
                'pump' => $watering['pump'] ?? null,
                'withProducts' => $watering['with_products'],
                'duringFlush' => $watering['during_flush'] ?? null,
                'waterLiters' => $watering['water_liters'] ?? null,
                'fertilizers' => $values['watering']['fertilizers'] ?? [],
                ...($restorable ? ['restorableFertilizers' => $restorable] : []),
            ] : null,
            'actorId' => $this->actor_uuid,
            'occurredAt' => $this->occurred_at->toISOString(),
            'recordedAt' => $this->recorded_at->toISOString(),
            'snapshot' => array_replace($this->snapshot, array_intersect_key($values, $this->snapshot)),
            'fields' => $this->fields,
        ];
    }
}
