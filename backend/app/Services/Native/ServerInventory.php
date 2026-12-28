<?php

namespace App\Services\Native;

use App\Http\Requests\SaveInventoryItemRequest;
use App\Http\Requests\StockMovementRequest;
use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\Inventory;
use App\Services\InventoryAnalysis;
use App\Services\InventoryLocations;
use App\Services\LocationAccess;
use App\Services\SensorAdministration;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerInventory
{
    private const MOVES = [
        'receipt' => 'serverReceiveStock', 'issue' => 'serverIssueStock',
        'transfer' => 'serverTransferStock', 'count' => 'serverCountStock',
    ];

    private const PERIODS = [7 => 'serverStockWeek', 30 => 'serverStockMonth', 90 => 'serverStockQuarter'];

    private const SEARCHABLE = ['serverItems', 'serverLowStock', 'serverChooseStockLocation'];

    private const LISTS = [...self::SEARCHABLE, 'serverInventoryAnalysis', 'serverStockBalances', 'serverStockMovements'];

    public const SCREENS = [
        'serverInventory', 'serverItem', 'serverAddItem', 'serverEditItem', 'serverStockMovement',
        ...self::LISTS, ...self::MOVES,
    ];

    public function __construct(private Inventory $inventory, private InventoryLocations $locations, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', InventoryItem::class) ? [['screen' => 'serverInventory']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', InventoryItem::class), 403);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 160, 422);
        abort_if($page !== 1 && ! in_array($screen, self::LISTS, true), 422);
        abort_if($search !== '' && ! in_array($screen, self::SEARCHABLE, true), 422);
        abort_if($id !== '' && in_array($screen, ['serverInventory', 'serverItems', 'serverLowStock', 'serverAddItem'], true), 422);
        if ($values !== null) {
            abort_unless(in_array($screen, ['serverAddItem', 'serverEditItem', ...self::MOVES], true)
                && ! array_filter($values, fn ($v) => ! is_string($v)), 422);
            $values = array_map('trim', $values);
        }
        $criteria = ['page' => $page, 'per_page' => 20, 'search' => trim($search)];

        return $this->access->run($actor, fn () => match ($screen) {
            'serverInventory' => ['rows' => [
                ['screen' => 'serverItems'],
                ...($this->locations->restricted($actor) ? [] : [['screen' => 'serverLowStock']]),
                ['screen' => 'serverInventoryAnalysis', 'id' => '30'],
                ['screen' => 'serverStorage'],
            ]],
            'serverInventoryAnalysis' => $this->analysis($id, $page),
            'serverItems', 'serverLowStock' => $this->items($actor, $criteria, $screen === 'serverLowStock'),
            'serverItem' => $this->details($actor, $this->item($actor, $id)),
            'serverAddItem', 'serverEditItem' => $this->edit($actor, $id, $screen === 'serverEditItem', $values),
            'serverStockBalances' => $this->balances($actor, $this->item($actor, $id), $criteria),
            'serverStockMovements' => $this->history($this->item($actor, $id), $criteria),
            'serverStockMovement' => $this->movement($actor, $id),
            'serverChooseStockLocation' => $this->choose($actor, $id, $criteria),
            default => $this->record($actor, $screen, $id, $values),
        });
    }

    private function item(User $actor, string $id, bool $edit = false): InventoryItem
    {
        abort_unless(Str::isUuid($id), 422);
        $item = InventoryItem::withSum('balances', 'quantity_units')->findOrFail($id);
        abort_unless($actor->can($edit ? 'update' : 'view', $item), 403);

        return $item;
    }

    private function versioned(User $actor, array $parts, bool $checkVersion = true): InventoryItem
    {
        abort_unless(preg_match('/^[1-9][0-9]{0,9}$/D', $parts[1]) && (int) $parts[1] <= 2147483647, 422);
        $item = $this->item($actor, $parts[0], edit: true);
        abort_if($checkVersion && $item->version !== (int) $parts[1], 409);

        return $item;
    }

    private static function amount(int|string $value, string $unit, int $decimals = 0): string
    {
        $quantity = is_int($value) ? StockQuantity::format($value) : $value;
        [$whole, $fraction] = array_pad(explode('.', $quantity, 2), 2, '');
        // Preserve exact stock even when its display precision is lower than a recorded movement.
        $fraction = str_pad(rtrim($fraction, '0'), $decimals, '0');
        $suffix = match ($unit) {
            'piece' => '', 'l' => ' L', 'ml' => ' mL', default => ' '.$unit,
        };

        return $whole.($fraction !== '' ? '.'.$fraction : '').$suffix;
    }

    private function quantity(InventoryItem $item): string
    {
        $units = $this->locations->restricted() ? (int) $item->balances_sum_quantity_units : $item->total_units;

        return self::amount($units, $item->unit, $item->decimal_places);
    }

    private function low(InventoryItem $item): bool
    {
        return ! $this->locations->restricted() && ! $item->is_archived && $item->threshold_units !== null
            && $item->total_units <= $item->threshold_units;
    }

    private function items(User $actor, array $criteria, bool $low): array
    {
        if ($low) {
            $this->locations->assertGlobal($actor);
        }
        $items = $this->inventory->search($criteria + ['state' => $low ? 'active' : 'all', 'low_stock' => $low]);
        $rows = [];
        if ($criteria['page'] === 1 && ! $low && ! $this->locations->restricted() && $actor->can('create', InventoryItem::class)) {
            $rows[] = ['screen' => 'serverAddItem'];
        }
        foreach ($items as $item) {
            $warning = $this->low($item);
            $rows[] = ['screen' => 'serverItem', 'id' => $item->id, 'name' => $item->name,
                'label' => 'serverType'.ucfirst($item->type),
                'detail' => implode(' · ', array_filter([$item->sku, $this->quantity($item)], filled(...))),
                'badge' => $item->is_archived ? 'serverArchived' : ($warning ? 'serverLowStock' : ''), 'warning' => $warning];
        }

        return ['rows' => $rows, 'hasNext' => $items->hasMorePages(), 'searchable' => true];
    }

    private function details(User $actor, InventoryItem $item): array
    {
        $restricted = $this->locations->restricted($actor);
        $rows = [
            ['label' => 'serverItemType', 'badge' => 'serverType'.ucfirst($item->type)],
            ['label' => 'serverStockUnit', 'badge' => 'serverUnit'.ucfirst($item->unit)],
            ['label' => 'serverStockQuantity', 'detail' => $this->quantity($item), 'warning' => $this->low($item),
                'badge' => $item->is_archived ? 'serverArchived' : ($restricted ? 'serverStockRestricted' : '')],
        ];
        if (! $restricted && $item->threshold_units !== null) {
            $rows[] = ['label' => 'serverStockThreshold', 'detail' => self::amount($item->threshold_units, $item->unit),
                'badge' => $this->low($item) ? 'serverLowStock' : '', 'warning' => $this->low($item)];
        }
        foreach (['sku' => 'serverSku', 'default_dose_per_liter' => 'serverStockDose', 'capacity_liters' => 'serverStockCapacity', 'description' => 'serverDescription'] as $key => $label) {
            if (filled($item->$key)) {
                $rows[] = ['label' => $label, 'detail' => (string) $item->$key];
            }
        }
        if ($item->type === 'seeds' && (! $restricted || $item->balances_sum_quantity_units !== null)) {
            $strain = Strain::where('seed_inventory_item_id', $item->id)->first(['id', 'name']);
            if ($strain && $actor->can('view', $strain)) {
                $rows[] = ['screen' => 'serverStrain', 'id' => $strain->id, 'name' => $strain->name];
            }
        }
        $rows[] = ['screen' => 'serverStockBalances', 'id' => $item->id];
        $rows[] = ['screen' => 'serverStockMovements', 'id' => $item->id];
        if ($actor->can('update', $item)) {
            $key = $item->id.':'.$item->version;
            if (! $restricted) {
                $rows[] = ['screen' => 'serverEditItem', 'id' => $key];
            }
            if (! $item->is_archived) {
                $places = StorageLocation::where('is_archived', false)->limit(2)->get(['id'])->count();
                if (! $places && ! $restricted) {
                    $rows[] = ['screen' => 'serverAddStorage'];
                }
                foreach (self::MOVES as $kind => $label) {
                    if ($places < ($kind === 'transfer' ? 2 : 1)
                        || (in_array($kind, ['issue', 'transfer'], true) && ! $item->balances_sum_quantity_units)) {
                        continue;
                    }
                    $rows[] = ['screen' => 'serverChooseStockLocation', 'label' => $label, 'id' => $key.':'.$kind];
                }
            }
        }

        return ['subject' => $item->name, 'rows' => $rows];
    }

    private function edit(User $actor, string $id, bool $editing, ?array $values): array
    {
        $this->locations->assertGlobal($actor);
        abort_unless($actor->can('create', InventoryItem::class), 403);
        $parts = explode(':', $id);
        abort_if($editing && count($parts) !== 2, 422);
        $item = $editing ? $this->versioned($actor, $parts) : new InventoryItem;
        $fields = [
            'name' => $item->name ?? '', 'sku' => $item->sku ?? '', 'type' => $item->type,
            'unit' => $item->unit ?? 'piece', 'decimal_places' => (string) ($item->decimal_places ?? 0),
            'threshold' => $item->threshold_units === null ? '' : StockQuantity::format($item->threshold_units),
            'default_dose_per_liter' => $item->default_dose_per_liter ?? '', 'capacity_liters' => $item->capacity_liters ?? '',
            'description' => $item->description ?? '',
        ];
        if ($editing) {
            $fields['is_archived'] = $item->is_archived ? 'true' : 'false';
        }
        if ($values === null) {
            return ['subject' => $fields['name'], 'values' => $fields, 'rows' => $item->unit_locked ? [['label' => 'serverStockUnitLocked']] : []];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        foreach (['sku', 'description', 'threshold', 'default_dose_per_liter', 'capacity_liters'] as $key) {
            if ($values[$key] === '') {
                $values[$key] = null;
            } elseif ($key !== 'sku' && $key !== 'description') {
                $values[$key] = str_replace(',', '.', $values[$key]);
            }
        }
        // Native editors send the complete form, so use the web create rules for all common fields.
        $data = Validator::make($values, (new SaveInventoryItemRequest)->rules())->validate();
        if ($editing) {
            abort_unless(in_array($values['is_archived'], ['true', 'false'], true), 422);
            $data += ['version' => $item->version, 'is_archived' => $values['is_archived'] === 'true'];
        }
        $this->inventory->save($actor, $data, $editing ? $item : null);

        return ['saved' => true];
    }

    private function balances(User $actor, InventoryItem $item, array $criteria): array
    {
        $balances = $this->inventory->balances($item, $criteria);
        $canCount = ! $item->is_archived && $actor->can('update', $item);
        $rows = [];
        foreach ($balances as $balance) {
            $row = ['name' => $balance->storageLocation->name,
                'detail' => self::amount($balance->quantity_units, $item->unit, $item->decimal_places),
                'badge' => $balance->storageLocation->is_archived ? 'serverArchived' : ''];
            if ($canCount && ! $balance->storageLocation->is_archived) {
                $row += ['screen' => 'serverCountStock', 'id' => $item->id.':'.$item->version.':'.$balance->storage_location_id.':'.Str::uuid()];
            }
            $rows[] = $row;
        }

        return ['subject' => $item->name, 'rows' => $rows, 'hasNext' => $balances->hasMorePages()];
    }

    private function history(InventoryItem $item, array $criteria): array
    {
        $movements = $this->inventory->movements($item, $criteria);
        $rows = [];
        foreach ($movements as $movement) {
            $rows[] = ['screen' => 'serverStockMovement', 'id' => $movement->id, 'label' => self::MOVES[$movement->kind],
                'name' => self::amount($movement->quantity_units, $movement->unit, $item->decimal_places),
                'at' => $movement->recorded_at->getTimestampMs(),
                'detail' => implode(' → ', array_filter([$movement->source_snapshot['name'] ?? null,
                    $movement->destination_snapshot['name'] ?? null], filled(...)))];
        }

        return ['subject' => $item->name, 'rows' => $rows, 'hasNext' => $movements->hasMorePages()];
    }

    private function movement(User $actor, string $id): array
    {
        abort_unless(Str::isUuid($id), 422);
        $movement = InventoryMovement::with('actor:id,name')->findOrFail($id);
        $item = $this->item($actor, $movement->inventory_item_id);
        $rows = [
            ['label' => self::MOVES[$movement->kind], 'detail' => self::amount($movement->quantity_units, $movement->unit),
                'at' => $movement->recorded_at->getTimestampMs()],
        ];
        foreach (['source' => 'serverStockFrom', 'destination' => 'serverStockTo'] as $side => $label) {
            if ($place = $movement->getAttribute($side.'_snapshot')) {
                $rows[] = ['label' => $label, 'name' => $place['name'],
                    'detail' => self::amount($movement->getAttribute($side.'_before'), $movement->unit).' → '
                        .self::amount($movement->getAttribute($side.'_after'), $movement->unit)];
            }
        }
        if (! $this->locations->restricted()) {
            $rows[] = ['label' => 'serverStockTotalAfter', 'detail' => self::amount($movement->total_after, $movement->unit)];
        }
        if (filled($movement->reason)) {
            $rows[] = ['label' => 'serverStockReason', 'detail' => $movement->reason];
        }
        if ($movement->actor) {
            $rows[] = ['label' => 'serverStockActor', 'name' => $movement->actor->name];
        }
        $rows[] = ['screen' => 'serverItem', 'id' => $item->id, 'name' => $item->name];

        return ['subject' => $movement->item_name, 'rows' => $rows];
    }

    private function places(InventoryItem $item): Builder
    {
        $stock = InventoryBalance::select('quantity_units')->where('inventory_item_id', $item->id)
            ->whereColumn('storage_location_id', 'storage_locations.id');

        return StorageLocation::where('is_archived', false)->select('id', 'name')->selectSub($stock, 'balance_units');
    }

    private function choose(User $actor, string $id, array $criteria): array
    {
        $parts = explode(':', $id);
        abort_unless(in_array(count($parts), [3, 4], true) && isset(self::MOVES[$parts[2]]), 422);
        $kind = $parts[2];
        $from = $parts[3] ?? null;
        abort_if($from !== null && ($kind !== 'transfer' || ! Str::isUuid($from)), 422);
        $item = $this->versioned($actor, $parts);
        abort_if($item->is_archived, 409);
        $query = $this->places($item);
        $origin = $from === null && in_array($kind, ['issue', 'transfer'], true);
        if ($origin) {
            $query->whereIn('id', InventoryBalance::select('storage_location_id')
                ->where('inventory_item_id', $item->id)->where('quantity_units', '>', 0));
        }
        $key = $item->id.':'.$item->version;
        $rows = [];
        if ($criteria['page'] === 1) {
            $rows[] = ['label' => self::MOVES[$kind], 'badge' => $origin ? 'serverStockFrom' : 'serverStockTo'];
        }
        if ($from !== null) {
            $source = (clone $query)->findOrFail($from);
            abort_unless($source->balance_units > 0, 409);
            $query->whereKeyNot($source->id);
            $key .= ':'.$source->id;
            if ($criteria['page'] === 1) {
                $rows[] = ['label' => 'serverStockFrom', 'name' => $source->name, 'detail' => self::amount((int) $source->balance_units, $item->unit)];
            }
        }
        if ($pattern = SensorAdministration::searchPattern($criteria['search'])) {
            $query->whereRaw("LOWER(name) LIKE ? ESCAPE '!'", [$pattern]);
        }
        $places = $query->orderBy('name')->orderBy('id')->simplePaginate(20, ['*'], 'page', $criteria['page']);
        $next = $kind === 'transfer' && $origin;
        foreach ($places as $place) {
            $rows[] = ['screen' => $next ? 'serverChooseStockLocation' : self::MOVES[$kind],
                'id' => $next ? $id.':'.$place->id : $key.':'.$place->id.':'.Str::uuid(),
                'name' => $place->name, 'detail' => self::amount((int) $place->balance_units, $item->unit, $item->decimal_places)];
        }

        return ['subject' => $item->name, 'rows' => $rows, 'hasNext' => $places->hasMorePages(), 'searchable' => true];
    }

    private function record(User $actor, string $screen, string $id, ?array $values): array
    {
        $kind = array_search($screen, self::MOVES, true);
        $parts = explode(':', $id);
        abort_unless(count($parts) === ($kind === 'transfer' ? 5 : 4), 422);
        foreach (array_slice($parts, 2) as $uuid) {
            abort_unless(Str::isUuid($uuid), 422);
        }
        abort_if($kind === 'transfer' && strcasecmp($parts[2], $parts[3]) === 0, 422);
        // Inventory::record checks the request identity before version conflicts to allow exact retries.
        $item = $this->versioned($actor, $parts, checkVersion: $values === null);
        $places = match ($kind) {
            'issue' => ['source' => $parts[2]],
            'transfer' => ['source' => $parts[2], 'destination' => $parts[3]],
            default => ['destination' => $parts[2]],
        };
        if ($values === null) {
            abort_if($item->is_archived, 409);
            $entries = $this->places($item)->whereKey(array_values($places))->get()->keyBy('id');
            $rows = [['label' => 'serverStockUnit', 'badge' => 'serverUnit'.ucfirst($item->unit)]];
            foreach ($places as $side => $uuid) {
                $place = $entries->get($uuid) ?? abort(404);
                $rows[] = ['label' => $side === 'source' ? 'serverStockFrom' : 'serverStockTo', 'name' => $place->name,
                    'detail' => self::amount((int) $place->balance_units, $item->unit, $item->decimal_places)];
            }
            if ($kind === 'count') {
                $rows[] = ['label' => 'serverStockCountHelp'];
            }

            return ['subject' => $item->name, 'rows' => $rows, 'values' => ['quantity' => '', 'reason' => '']];
        }
        abort_unless(count($values) === 2 && isset($values['quantity'], $values['reason']), 422);
        $data = ['quantity' => str_replace(',', '.', $values['quantity']), 'reason' => $values['reason'],
            'kind' => $kind, 'version' => (int) $parts[1], 'request_id' => end($parts)];
        foreach ($places as $key => $uuid) {
            $data[$key] = ['id' => $uuid];
        }
        $request = StockMovementRequest::create('/', 'POST', $data);
        $this->inventory->record($actor, $item, Validator::make($data, $request->rules())->validate());

        return ['saved' => true];
    }

    private function analysis(string $id, int $page): array
    {
        abort_unless(isset(self::PERIODS[$id]), 422);
        $report = app(InventoryAnalysis::class)->read((int) $id);
        $rows = [['label' => self::PERIODS[$id], 'at' => CarbonImmutable::parse($report['asOf'])->getTimestampMs()]];
        foreach (self::PERIODS as $days => $label) {
            if ($days !== (int) $id) {
                $rows[] = ['screen' => 'serverInventoryAnalysis', 'id' => (string) $days, 'label' => $label];
            }
        }
        $rows[] = $report['restricted'] ? ['label' => 'serverStockRestricted']
            : ['screen' => 'serverLowStock', 'detail' => (string) $report['lowStockTotal'], 'warning' => $report['lowStockTotal'] > 0];

        // InventoryAnalysis ranks at most ten items per unit. Keep each item's measures on one page.
        $items = $report['consumption'];
        foreach ($items->forPage($page, 10) as $item) {
            $rows[] = ['screen' => 'serverItem', 'id' => $item['id'], 'label' => 'serverStockConsumed',
                'name' => $item['name'], 'detail' => self::amount($item['quantity'], $item['unit'])];
            if ($item['dailyAverage'] !== null) {
                $rows[] = ['label' => 'serverStockDaily', 'detail' => self::amount($item['dailyAverage'], $item['unit'])];
                $rows[] = ['label' => 'serverStockDaysLeft', 'detail' => (string) $item['remainingDays']];
            }
        }

        return ['rows' => $rows, 'hasNext' => $page * 10 < $items->count()];
    }
}
