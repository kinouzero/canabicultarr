<?php

namespace App\Services;

use App\Models\InventoryMovement;
use App\Models\Plant;
use App\Rules\StockQuantity;

class PlantArchive
{
    public function read(Plant $plant): array
    {
        $waterings = $liters = $known = $care = $events = 0;
        $consumption = [];
        $stages = [];
        foreach ($plant->events()->with('latestRevision')->orderBy('occurred_at')->orderBy('plant_version')->orderBy('id')->lazy(100)->chunk(100) as $page) {
            $products = [];
            foreach ($page as $event) {
                $events++;
                if ($event->to_phase !== $event->from_phase || ! $stages) {
                    $stages[] = ['phase' => $event->to_phase, 'at' => $event->occurred_at->toISOString(), 'name' => $event->snapshot['lifecycle_stage']['name'] ?? null];
                }
                $values = $event->currentValues();
                if ($event->kind === 'maintained') {
                    $care++;
                }
                if ($event->kind === 'watered') {
                    $waterings++;
                    if (isset($values['watering']['water_liters'])) {
                        $known++;
                        $liters += StockQuantity::toUnits($values['watering']['water_liters']);
                    }
                }
                foreach ([...$values['substrates'], ...($values['watering']['fertilizers'] ?? [])] as $row) {
                    if (isset($row['movementId'],$row['quantity'])) {
                        $products[$row['movementId']] = StockQuantity::toUnits($row['quantity']);
                    }
                }
                foreach ([$event->snapshot['seed_movement_id'] ?? null, $event->snapshot['container']['issueMovementId'] ?? null] as $id) {
                    if ($id) {
                        $products[$id] = null;
                    }
                }
            }
            // Inventory scope is independent of permission to read the plant.
            if (! $products) {
                continue;
            }
            foreach (InventoryMovement::where('kind', 'issue')->whereKey(array_keys($products))->get() as $movement) {
                $quantity = $products[$movement->id] ?? $movement->quantity_units;
                if (! $quantity) {
                    continue;
                }
                $key = $movement->inventory_item_id.':'.$movement->unit;
                $consumption[$key] ??= ['name' => $movement->item_name, 'unit' => $movement->unit, 'quantity' => 0];
                $consumption[$key]['quantity'] += $quantity;
            }
        }
        foreach ($consumption as &$row) {
            $row['quantity'] = StockQuantity::format($row['quantity']);
        }

        return ['stages' => $stages, 'events' => $events, 'waterings' => $waterings, 'maintenance' => $care,
            'knownVolumes' => $known, 'liters' => $known ? StockQuantity::format($liters) : null,
            'weightGrams' => $plant->harvest_weight_grams, 'consumption' => array_values($consumption)];
    }
}
