<?php

namespace App\Services\Native;

use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\User;
use App\Services\Inventory;
use Illuminate\Support\Str;

final class ServerStageProducts
{
    public const READ = ['serverStagePeriods', 'serverPeriodProducts', 'serverPeriodPicker'];

    public const WRITE = ['serverNewPeriod', 'serverEditPeriod', 'serverRemovePeriod', 'serverPeriodDose', 'serverRemoveDose'];

    public function read(User $actor, string $screen, array $parts, int $page, string $search, LifecycleSetting $settings, array $stage): array
    {
        abort_unless($stage['watering'] && $actor->can('viewAny', InventoryItem::class), 403);
        $key = $stage['id'];
        $version = $settings->version;
        $periods = $stage['fertilizer_periods'] ?? [];
        $rows = [ServerStageSettings::stageLabel($stage)];
        if ($screen === 'serverStagePeriods') {
            abort_if($parts !== [], 422);
            if (count($periods) < 20) {
                $rows[] = ['screen' => 'serverPeriodPicker', 'id' => "$key:-", 'label' => 'serverNewPeriod'];
            }
            foreach ($periods as $period) {
                $rows[] = ['screen' => 'serverPeriodProducts', 'id' => "$key:".$period['id'], ...$this->heading($period)];
            }

            return compact('rows');
        }
        abort_unless(count($parts) === 1, 422);
        $periodId = $parts[0];
        $period = $periodId === '-' ? null : collect($periods)->firstWhere('id', $periodId);
        if (! $period) {
            if ($screen === 'serverPeriodProducts' && Str::isUuid($periodId)) {
                // A delete reloads this menu using the previous period ID.
                return $this->read($actor, 'serverStagePeriods', [], 1, '', $settings, $stage);
            }
            abort_unless($periodId === '-' && $screen === 'serverPeriodPicker' && count($periods) < 20, 409);
        } else {
            $rows[] = $this->heading($period);
        }
        $linked = array_column($period['products'] ?? [], 'inventory_item_id');
        $id = "$key:$version:$periodId";
        if ($screen === 'serverPeriodPicker') {
            $items = app(Inventory::class)->search(['type' => 'fertilizer', 'per_page' => 20, 'page' => $page, 'search' => $search]);
            foreach ($items as $item) {
                $rows[] = ['screen' => $period ? 'serverPeriodDose' : 'serverNewPeriod', 'id' => "$id:$item->id",
                    'name' => $item->name, 'detail' => $item->unit, 'badge' => in_array($item->id, $linked, true) ? 'serverSelected' : ''];
            }

            return ['rows' => $rows, 'hasNext' => $items->hasMorePages(), 'searchable' => true];
        }

        $rows[] = ['screen' => 'serverEditPeriod', 'id' => $id];
        if (count($linked) < 20) {
            $rows[] = ['screen' => 'serverPeriodPicker', 'id' => "$key:$periodId"];
        }
        $items = InventoryItem::whereKey($linked)->get()->keyBy('id');
        foreach ($period['products'] as $product) {
            $item = $items->get($product['inventory_item_id']) ?? abort(409);
            $rows[] = ['screen' => 'serverPeriodDose', 'id' => "$id:$item->id", 'name' => $item->name,
                'detail' => $product['dose_per_liter'].' '.$item->unit.'/L'];
            if (count($linked) > 1) {
                $rows[] = ['screen' => 'serverRemoveDose', 'id' => "$id:$item->id", 'name' => $item->name, 'warning' => true];
            }
        }
        $rows[] = ['screen' => 'serverRemovePeriod', 'id' => $id, 'warning' => true];

        return compact('rows');
    }

    private function heading(array $period): array
    {
        return ['label' => 'serverPeriod'.ucfirst($period['unit']), 'name' => $period['name'] ?? '',
            'detail' => $period['start'].' – '.($period['end'] ?? '…')];
    }

    public function edit(User $actor, string $screen, array $parts, array &$stage, ?array $values): array
    {
        abort_unless($stage['watering'] && $actor->can('viewAny', InventoryItem::class), 403);
        $adding = $screen === 'serverNewPeriod';
        $dose = $adding || in_array($screen, ['serverPeriodDose', 'serverRemoveDose'], true);
        abort_unless(count($parts) === ($dose ? 2 : 1) && ($adding === ($parts[0] === '-')), 422);
        $periods = $stage['fertilizer_periods'] ?? [];
        $index = $adding ? count($periods) : array_search($parts[0], array_column($periods, 'id'), true);
        abort_if($index === false || $index >= 20, 409);
        $period = $periods[$index] ?? ['id' => (string) Str::uuid(), 'unit' => 'days', 'start' => 0, 'products' => []];
        $fields = ['confirm' => 'false'];
        $rows = [ServerStageSettings::stageLabel($stage)];
        if (! $adding) {
            $rows[] = $this->heading($period);
        }
        if ($adding || $screen === 'serverEditPeriod') {
            $fields += ['name' => $period['name'] ?? '', 'unit' => $period['unit'],
                'start' => (string) $period['start'], 'end' => (string) ($period['end'] ?? '')];
        }
        if ($dose) {
            abort_unless(Str::isUuid($parts[1]), 422);
            $item = InventoryItem::where('type', 'fertilizer')->whereKey($parts[1])->firstOrFail();
            $rows[] = ['name' => $item->name, 'detail' => $item->unit.'/L'];
            $position = array_search($item->id, array_column($period['products'], 'inventory_item_id'), true);
            if ($screen === 'serverRemoveDose') {
                abort_if($position === false || count($period['products']) === 1, 422);
            } else {
                abort_if($item->is_archived, 409);
                $position = $position === false ? count($period['products']) : $position;
                $fields['dose'] = (string) ($period['products'][$position]['dose_per_liter'] ?? $item->default_dose_per_liter ?? '');
            }
        }
        if ($values === null) {
            return ['rows' => $rows, 'values' => $fields];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        if (isset($fields['start'])) {
            $period['name'] = trim($values['name']) === '' ? null : trim($values['name']);
            $period['unit'] = $values['unit'];
            $period['start'] = $values['start'];
            $period['end'] = $values['end'] === '' ? null : $values['end'];
        }
        if (isset($fields['dose'])) {
            $period['products'][$position] = ['inventory_item_id' => $item->id, 'dose_per_liter' => str_replace(',', '.', $values['dose'])];
        } elseif ($screen === 'serverRemoveDose') {
            array_splice($period['products'], $position, 1);
        }
        if ($screen === 'serverRemovePeriod') {
            array_splice($periods, $index, 1);
        } else {
            $periods[$index] = $period;
        }
        $stage['fertilizer_periods'] = $periods;

        return [];
    }
}
