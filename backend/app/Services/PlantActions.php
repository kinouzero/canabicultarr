<?php

namespace App\Services;

use App\Exceptions\PlantException;
use App\Models\Document;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;

class PlantActions
{
    public function __construct(private PlantChanges $changes) {}

    private function record(User $actor, Plant $target, array $data, string $hash, \Closure $apply): Plant
    {
        return DB::transaction(function () use ($actor, $target, $data, $hash, $apply) {
            $current = $this->changes->lockActor($actor);
            $plant = Plant::whereKey($target->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($current)->authorize('update', $plant);

            // A successful retry has the original version. Check its identity before version checks.
            $existing = PlantEvent::withoutGlobalScopes()->where('plant_id', $plant->id)
                ->where('request_id', $data['request_id'])->first();
            if ($existing) {
                if (! hash_equals($existing->request_hash, $hash) || $existing->actor_uuid !== $current->uuid) {
                    throw new PlantException('plants.errors.requestConflict');
                }

                return $plant;
            }
            $apply($current, $plant);

            return $plant;
        });
    }

    private function occurredAt(Plant $plant, array $data): CarbonImmutable
    {
        $time = $this->changes->eventTime($data['occurred_at'] ?? null);
        if (($earliest = $plant->phase_started_at ?? $plant->started_at) && $time->lessThan($earliest)) {
            throw new PlantException('plants.errors.timeInvalid', 422);
        }

        return $time;
    }

    private function requestHash(array $data, array $fields, ?string $weight = null): string
    {
        $ids = $data['document_ids'] ?? [];
        sort($ids);

        // Key order is part of the stored fingerprint, including the optional weight at the end.
        return $this->changes->hash([
            ...$fields,
            // A retry must identify the original template selection, not a new expansion after a stage or date change.
            'comment' => $data['comment_input'] ?? $data['comment'] ?? null,
            'occurred_at' => isset($data['occurred_at']) ? CarbonImmutable::parse($data['occurred_at'])->utc()->toISOString() : null,
            ...($ids ? ['document_ids' => $ids] : []),
            ...($weight === null ? [] : ['harvest_weight_grams' => $weight]),
        ]);
    }

    public function attachments(User $actor, array $data): array
    {
        $ids = $data['document_ids'] ?? [];
        sort($ids);
        if ($ids === []) {
            return [];
        }
        if (count($ids) > 10 || count(array_unique($ids)) !== count($ids)) {
            throw new PlantException('plants.errors.attachmentUnavailable', 422);
        }
        $documents = Document::whereIn('id', $ids)->orderBy('id')->lockForUpdate()->get();
        if ($documents->count() !== count($ids)) {
            throw new PlantException('plants.errors.attachmentUnavailable', 422);
        }
        foreach ($documents as $document) {
            if ($document->is_archived || ! Gate::forUser($actor)->allows('view', $document)) {
                throw new PlantException('plants.errors.attachmentUnavailable', 422);
            }
        }

        return $documents->pluck('id')->all();
    }

    public function action(User $actor, Plant $target, array $data): Plant
    {
        $weight = null;
        if (array_key_exists('harvest_weight_grams', $data)) {
            $value = $data['harvest_weight_grams'] ?? null;
            if (! is_numeric($value) || ! preg_match('/^\d{1,10}(?:\.\d{1,2})?$/D', (string) $value) || (float) $value <= 0) {
                throw new PlantException('plants.validation.harvestWeight', 422);
            }
            $weight = number_format((float) $value, 2, '.', '');
        }
        $substrates = $data['substrates'] ?? [];
        usort($substrates, fn ($a, $b) => strcmp($a['inventory_item_id'], $b['inventory_item_id']));
        $hash = $this->requestHash($data, [
            'container' => $data['container'] ?? null, 'substrates' => $substrates, 'action' => $data['action'],
        ], $weight);
        $plant = $this->record($actor, $target, $data, $hash, function (User $current, Plant $plant) use ($data, $hash, $weight): void {
            $this->changes->assertVersion($plant, $data['version']);
            $data['document_ids'] = $this->attachments($current, $data);
            $definition = LifecycleSetting::whereKey(1)->lockForUpdate()->firstOrFail();
            $stage = LifecycleDefinition::stageForPlant($plant, $definition);
            $action = collect($stage['actions'] ?? [])->firstWhere('id', $data['action']);
            if (! $action) {
                throw new PlantException('plants.errors.actionUnavailable');
            }
            if ((bool) $action['requires_harvest_weight'] !== ($weight !== null)) {
                throw new PlantException('plants.validation.harvestWeight', 422);
            }
            $used = app(PlantInventory::class)->consume($current, $plant, $data, false);
            $container = app(PlantInventory::class)->changeContainer($current, $plant, $data);
            $from = $plant->phase;
            $to = $action['target'];
            $time = $this->occurredAt($plant, $data);
            $starting = $from === 'planned' && $to !== 'planned' && $plant->started_at === null;
            if ($starting) {
                $plant->started_at = $time;
            }
            if ($weight !== null) {
                $plant->harvest_weight_grams = $weight;
            }
            $previousLocation = null;
            if ($from !== $to) {
                $this->changes->startPhase($plant, $to, $time);
                $previousLocation = app(LifecycleRelocation::class)->apply($current, $plant, $definition);
            }
            $plant->version++;
            $plant->save();
            $seeds = $starting ? app(Inventory::class)->issueSowingSeeds($current, [$plant]) : [];
            $this->changes->recordEvent($plant, $data['action'], $from, $time, $current, [
                ...$data,
                'seed_movement_id' => $seeds[$plant->id] ?? null,
                'request_hash' => $hash,
                'substrates' => $used,
                'container' => $container,
                'previous_location' => $previousLocation,
                'automatic_relocation' => $previousLocation !== null,
                'fields' => $previousLocation ? ['location'] : [],
            ]);
        });
        Log::notice('plant.action_recorded', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id, 'action' => $data['action']]);

        return $plant;
    }

    public function changeContainer(User $actor, Plant $target, array $data): Plant
    {
        $selection = $data['container'];
        ksort($selection);
        $hash = $this->changes->hash(['action' => 'container_changed', 'container' => $selection]);
        $plant = $this->record($actor, $target, $data, $hash, function (User $current, Plant $plant) use ($data, $hash): void {
            Gate::forUser($current)->authorize('changeContainer', $plant);
            $this->changes->assertVersion($plant, $data['version']);
            $container = app(PlantInventory::class)->changeContainer($current, $plant, $data);
            $plant->version++;
            $plant->save();
            $this->changes->recordEvent($plant, 'container_changed', $plant->phase, CarbonImmutable::now('UTC'), $current, [
                'container' => $container, 'request_id' => $data['request_id'], 'request_hash' => $hash,
                'fields' => ['container'],
            ]);
        });
        Log::notice('plant.container_changed', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id]);

        return $plant;
    }

    public function water(User $actor, Plant $target, array $data, bool $offline = false): Plant
    {
        $fertilizers = $data['fertilizers'] ?? [];
        usort($fertilizers, fn ($a, $b) => strcmp($a['inventory_item_id'], $b['inventory_item_id']));
        $hash = $this->requestHash($data, [
            'water_liters' => $data['water_liters'] ?? null, 'fertilizers' => $fertilizers,
            'action' => 'watered', 'with_products' => (bool) $data['with_products'],
        ]);
        $plant = $this->record($actor, $target, $data, $hash, function (User $current, Plant $plant) use ($data, $hash, $offline): void {
            $pump = $offline ? null : app(PumpControl::class)->watering($current, $plant, $data['request_id']);
            $this->changes->assertVersion($plant, $data['version']);
            $data['document_ids'] = $this->attachments($current, $data);
            if (! in_array($plant->phase, LifecycleDefinition::allowing('watering'), true)) {
                throw new PlantException('plants.errors.wateringUnavailable');
            }
            $time = $this->occurredAt($plant, $data);
            if ($offline && $data['with_products']) {
                $scheduled = array_column(app(FertilizerSchedule::class)->forPlant($plant, $time)['products'], 'inventory_item_id');
                $selected = array_column($data['fertilizers'], 'inventory_item_id');
                if (PlantWatering::duringFlush($plant, $time) || array_diff($selected, $scheduled) !== []) {
                    throw new PlantException('offlinePlants.recipeChanged');
                }
            }
            $plant->version++;
            $plant->save();
            $used = app(PlantInventory::class)->consume($current, $plant, $data);
            $this->changes->recordEvent($plant, 'watered', $plant->phase, $time, $current, [
                ...$data,
                'request_hash' => $hash,
                'watering' => [
                    'pump' => $pump,
                    'with_products' => (bool) $data['with_products'],
                    'during_flush' => PlantWatering::duringFlush($plant, $time),
                    'water_liters' => $data['water_liters'] ?? null,
                    'fertilizers' => $used,
                ],
            ]);
        });
        Log::notice('plant.watering_recorded', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id]);

        return $plant;
    }

    public function maintain(User $actor, Plant $target, array $data): Plant
    {
        $hash = $this->requestHash($data, ['action' => 'maintained', 'type' => $data['type']]);
        $plant = $this->record($actor, $target, $data, $hash, function (User $current, Plant $plant) use ($data, $hash): void {
            $this->changes->assertVersion($plant, $data['version']);
            if (! in_array($plant->phase, LifecycleDefinition::allowing('maintenance'), true)) {
                throw new PlantException('plants.errors.maintenanceUnavailable');
            }
            $data['document_ids'] = $this->attachments($current, $data);
            $time = $this->occurredAt($plant, $data);
            $plant->version++;
            $plant->save();
            app(PlantMaintenanceTypes::class)->remember($data['type']);
            $this->changes->recordEvent($plant, 'maintained', $plant->phase, $time, $current, [
                ...$data,
                'request_hash' => $hash,
                'maintenance' => ['type' => $data['type']],
            ]);
        });
        Log::notice('plant.maintenance_recorded', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id]);

        return $plant;
    }
}
