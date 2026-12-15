<?php

namespace App\Services;

use App\Exceptions\PlantException;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\User;
use App\Rules\StockQuantity;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use Illuminate\Validation\ValidationException;

class PlantEventCorrections
{
    public function __construct(private PlantChanges $changes, private Inventory $inventory) {}

    public function correct(User $actor, Plant $target, string $eventId, array $data): void
    {
        DB::transaction(function () use ($actor, $target, $eventId, $data) {
            $current = $this->changes->lockActor($actor);
            $plant = Plant::whereKey($target->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($current)->authorize('update', $plant);
            $this->changes->assertVersion($plant, $data['version']);
            $event = $plant->events()->whereKey($eventId)->firstOrFail();
            if ($plant->phase === 'archived') {
                throw new PlantException('plants.errors.actionUnavailable');
            }

            $previous = $event->currentValues();
            $previous['occurred_at'] = $event->occurred_at->toISOString();
            if ($data['remove'] ?? false) {
                if (array_diff_key($data, array_flip(['version', 'reason', 'remove']))) {
                    throw ValidationException::withMessages(['remove' => 'plants.validation.invalid']);
                }
                // Keep the original request, attachments and stock movements for audit and retries.
                $corrected = [...$previous, 'removed' => true];
                $event->delete();
            } else {
                $corrected = $this->apply($event, $previous, $data);
                if (isset($data['occurred_at'])) {
                    $time = $this->changes->eventTime($data['occurred_at'])->startOfSecond();
                    $corrected['occurred_at'] = $time->toISOString();
                    $event->update(['occurred_at' => $time]);
                }
            }
            if ($previous === $corrected) {
                throw ValidationException::withMessages(['reason' => 'plants.correction.unchanged']);
            }
            if (isset($data['type']) && $previous['maintenance']['type'] !== $corrected['maintenance']['type']) {
                app(PlantMaintenanceTypes::class)->remember($corrected['maintenance']['type']);
            }
            $plant->version++;
            $plant->save();
            $revision = $event->revisions()->create([
                'plant_version' => $plant->version, 'actor_uuid' => $current->uuid, 'reason' => $data['reason'],
                'previous' => $previous, 'corrected' => $corrected, 'recorded_at' => now(),
            ]);
            $watering = $event->kind === 'watered';
            $before = $watering ? $previous['watering']['fertilizers'] ?? [] : $previous['substrates'];
            $after = $watering ? $corrected['watering']['fertilizers'] ?? [] : $corrected['substrates'];
            foreach ($after as $index => $product) {
                $delta = StockQuantity::toUnits($product['quantity']) - StockQuantity::toUnits($before[$index]['quantity']);
                if ($delta !== 0) {
                    $this->adjust($current, $product, $delta, $revision->id, $watering ? 'fertilizer' : 'substrate');
                }
            }
        });
        Log::notice(($data['remove'] ?? false) ? 'plant.event_removed' : 'plant.event_corrected', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $target->id, 'event_uuid' => $eventId]);
    }

    private function apply(PlantEvent $event, array $values, array $data): array
    {
        $watering = $event->kind === 'watered';
        if ((! $watering && (array_key_exists('water_liters', $data) || isset($data['with_products'])))
            || (isset($data['type']) && $event->kind !== 'maintained')) {
            throw new PlantException('plants.errors.actionUnavailable', 422);
        }
        if (array_key_exists('comment', $data)) {
            $values['comment'] = $data['comment'];
        }
        if (isset($data['type'])) {
            $values['maintenance']['type'] = $data['type'];
        }
        if (! array_key_exists('water_liters', $data) && ! isset($data['with_products']) && empty($data['amounts'])) {
            return $values;
        }
        if ($watering) {
            if (isset($data['with_products'])) {
                $values['watering']['with_products'] = (bool) $data['with_products'];
            }
            if (array_key_exists('water_liters', $data)
                && StockQuantity::toUnits($data['water_liters'] ?? '0') !== StockQuantity::toUnits($values['watering']['water_liters'] ?? '0')) {
                $values['watering']['water_liters'] = $data['water_liters'];
            }
        }

        // Recipes may have changed. Reconcile only the products linked to this original action.
        $rows = $watering ? $values['watering']['fertilizers'] ?? [] : $values['substrates'];
        $amounts = array_column($data['amounts'] ?? [], 'value', 'movement_id');
        if (($watering && ! $values['watering']['with_products'] && $amounts)
            || array_diff(array_keys($amounts), array_column($rows, 'movementId'))) {
            throw new PlantException('plants.stock.invalidProduct', 422);
        }
        foreach ($rows as $index => $row) {
            if (! isset($row['movementId'], $row['inventoryItemId'], $row['unit'], $row['quantity']) || ($watering && ! isset($row['dosePerLiter']))) {
                throw new PlantException('plants.stock.invalidProduct', 422);
            }
            $input = $amounts[$row['movementId']] ?? null;
            if ($watering) {
                $liters = $values['watering']['water_liters'] ?? null;
                if ($values['watering']['with_products'] && ! $liters) {
                    throw new PlantException('plants.stock.invalidUsage', 422);
                }
                $dose = $input ?? $row['dosePerLiter'];
                $rows[$index]['dosePerLiter'] = StockQuantity::format(StockQuantity::toUnits($dose));
                $quantity = $values['watering']['with_products'] ? PlantInventory::dosedUnits($dose, $liters) : 0;
            } else {
                $quantity = StockQuantity::toUnits($input ?? $row['quantity']);
            }
            $rows[$index]['quantity'] = StockQuantity::format($quantity);
        }
        if ($watering && $rows) {
            $values['watering']['fertilizers'] = $rows;
        } elseif (! $watering) {
            $values['substrates'] = $rows;
        }

        return $values;
    }

    private function adjust(User $actor, array $product, int $delta, int $revisionId, string $type): void
    {
        $item = InventoryItem::whereKey($product['inventoryItemId'])->lockForUpdate()->firstOrFail();
        Gate::forUser($actor)->authorize('update', $item);
        $issue = $item->movements()->whereKey($product['movementId'])->where('kind', 'issue')->first();
        $balance = $issue ? $item->balances()->whereKey($issue->source_balance_id)->first() : null;
        if (! $balance) {
            throw new PlantException('plants.correction.stockUnavailable', 422);
        }
        if ($item->type !== $type || $issue->unit !== $product['unit'] || $item->unit !== $product['unit']) {
            throw new PlantException('plants.stock.invalidProduct', 422);
        }
        // A later physical count is authoritative for this balance.
        if ($item->movements()->where('kind', 'count')->where('destination_balance_id', $balance->id)
            ->where('version', '>', $issue->version)->exists()) {
            throw new PlantException('plants.correction.recounted');
        }
        $movement = $this->inventory->record($actor, $item, [
            'kind' => $delta > 0 ? 'issue' : 'receipt', 'version' => $item->version,
            'quantity' => StockQuantity::format(abs($delta)), 'request_id' => (string) Str::uuid(),
            'reason' => 'Correction #'.$revisionId.' · '.$issue->id,
            ($delta > 0 ? 'source' : 'destination') => ['id' => $balance->storage_location_id],
        ]);
        DB::table('plant_stock_adjustments')->insert([
            'revision_id' => $revisionId, 'movement_id' => $movement->id, 'original_id' => $issue->id, 'delta_units' => $delta,
        ]);
    }
}
