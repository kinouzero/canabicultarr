<?php

namespace App\Services;

use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Rules\StockQuantity;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

class InventoryAnalysis
{
    public function read(int $days): array
    {
        $now = CarbonImmutable::now('UTC');
        $restricted = app(InventoryLocations::class)->restricted();
        // Attribute each adjustment to the original issue day, including refunds.
        $adjustments = DB::table('plant_stock_adjustments')->selectRaw('original_id, SUM(delta_units) AS delta')->groupBy('original_id');
        $issues = InventoryMovement::query()->where('kind', 'issue')
            ->leftJoinSub($adjustments, 'adjustments', 'adjustments.original_id', '=', 'inventory_movements.id')
            ->whereNotExists(fn ($q) => $q->selectRaw('1')->from('plant_stock_adjustments')->whereColumn('movement_id', 'inventory_movements.id'))
            ->whereRaw('quantity_units + COALESCE(adjustments.delta, 0) > 0')
            ->whereBetween('recorded_at', [$now->subDays($days)->format('Y-m-d H:i:s.u'), $now->format('Y-m-d H:i:s.u')]);
        $totals = (clone $issues)->selectRaw('inventory_item_id, inventory_movements.unit, SUM(quantity_units + COALESCE(adjustments.delta, 0)) AS consumed, COUNT(DISTINCT DATE(recorded_at)) AS consumption_days')
            ->groupBy('inventory_item_id', 'inventory_movements.unit');
        $ranked = DB::query()->fromSub($totals->toBase(), 'consumption')
            ->join('inventory_items', 'inventory_items.id', '=', 'consumption.inventory_item_id')
            ->select('inventory_items.id', 'inventory_items.name', 'consumption.unit', 'consumption.consumed', 'consumption.consumption_days', 'inventory_items.is_archived')
            ->selectSub($restricted
                ? InventoryBalance::selectRaw('COALESCE(SUM(quantity_units), 0)')->whereColumn('inventory_item_id', 'inventory_items.id')
                : InventoryItem::select('total_units')->whereColumn('id', 'consumption.inventory_item_id'), 'balance_units')
            ->selectRaw('ROW_NUMBER() OVER (PARTITION BY consumption.unit ORDER BY consumption.consumed DESC, inventory_items.id) AS rank_by_unit');
        $consumption = DB::query()->fromSub($ranked, 'ranked')->where('rank_by_unit', '<=', 10)
            ->orderBy('unit')->orderBy('rank_by_unit')->get()->map(function ($row) use ($days) {
                $hasHistory = $row->consumption_days >= 2 && ! $row->is_archived;

                return [
                    'id' => $row->id, 'name' => $row->name, 'unit' => $row->unit,
                    'quantity' => bcdiv((string) $row->consumed, '1000', 3),
                    'dailyAverage' => $hasHistory ? bcdiv((string) $row->consumed, (string) ($days * 1000), 6) : null,
                    'remainingDays' => $hasHistory ? (int) bcdiv(bcmul((string) $row->balance_units, (string) $days), (string) $row->consumed) : null,
                ];
            });
        $lowStock = InventoryItem::where('is_archived', false)->whereNotNull('threshold_units')
            ->whereColumn('total_units', '<=', 'threshold_units');

        return [
            'days' => $days, 'asOf' => $now->toISOString(), 'restricted' => $restricted,
            'consumption' => $consumption,
            'lowStockTotal' => $restricted ? null : (clone $lowStock)->count(),
            'lowStock' => $restricted ? [] : $lowStock->orderBy('name')->orderBy('id')->limit(10)->get()->map(fn (InventoryItem $item) => [
                'id' => $item->id, 'name' => $item->name, 'unit' => $item->unit,
                'quantity' => StockQuantity::format($item->total_units), 'threshold' => StockQuantity::format($item->threshold_units),
            ]),
        ];
    }
}
