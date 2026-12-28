<?php

namespace App\Services\Native;

use App\Http\Requests\ChangePlantContainerRequest;
use App\Models\InventoryBalance;
use App\Models\Plant;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\LocationAccess;
use App\Services\PlantActions;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerPlantPots
{
    public const SCREENS = ['serverPlantPots', 'serverChangePot'];

    public function __construct(private ServerPlants $plants, private LocationAccess $access, private PlantActions $actions) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        $parts = explode(':', $id);
        $picker = $screen === 'serverPlantPots';
        $remove = ($parts[2] ?? '') === 'return';
        abort_unless(count($parts) === ($picker ? 2 : ($remove ? 4 : 5)) && preg_match('/^[1-9]\d{0,9}$/D', $parts[1]), 422);
        if ($picker) {
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        } else {
            abort_unless($page === 1 && $search === '' && Str::isUuid(end($parts))
                && ($remove || (Str::isUuid($parts[2]) && Str::isUuid($parts[3]))), 422);
        }

        return $this->access->run($actor, function () use ($actor, $parts, $picker, $remove, $page, $search, $values) {
            $plant = $this->plants->plant($actor, $parts[0], editing: true);
            abort_unless($actor->can('changeContainer', $plant), 403);
            if ($values !== null) {
                // Let the action check its receipt before the plant version or the remaining balance.
                abort_if(($values['confirm'] ?? '') !== 'true' || array_diff_key($values, ['confirm' => true, 'previous' => true])
                    || ($remove && isset($values['previous'])), 422);
                $selection = $remove ? ['remove' => true, 'previous' => 'recover'] : [
                    'inventory_item_id' => $parts[2], 'balance_id' => $parts[3], 'previous' => $values['previous'] ?? null,
                ];
                $data = ['version' => (int) $parts[1], 'request_id' => end($parts), 'container' => $selection];
                $validated = Validator::make($data, (new ChangePlantContainerRequest)->merge($data)->rules())->validate();
                $this->actions->changeContainer($actor, $plant, $validated);

                return ['saved' => true];
            }
            abort_unless($plant->version === (int) $parts[1], 409);
            if ($picker) {
                return $this->listing($plant, $page, trim($search));
            }
            $rows = [];
            $fields = ['confirm' => 'false'];
            if ($current = $plant->container_snapshot) {
                $rows[] = ['label' => $remove ? 'serverReturnPot' : 'serverPreviousPot', 'name' => $current['name'],
                    'detail' => $current['capacityLiters'].' L'];
                if (! $remove) {
                    $fields['previous'] = '';
                }
            }
            if (! $remove) {
                $rows[] = $this->option($this->available()->where('inventory_item_id', $parts[2])->whereKey($parts[3])->firstOrFail());
            } else {
                abort_unless($current, 409);
            }

            return ['subject' => $plant->displayName(), 'rows' => $rows, 'values' => $fields];
        });
    }

    private function available(): Builder
    {
        return InventoryBalance::query()
            ->join('inventory_items as item', 'item.id', '=', 'inventory_balances.inventory_item_id')
            ->join('storage_locations as source', 'source.id', '=', 'inventory_balances.storage_location_id')
            ->select(['inventory_balances.*', 'item.name as pot_name', 'item.capacity_liters', 'source.name as source_name'])
            ->where('item.type', 'container')->where('item.unit', 'piece')->where('item.capacity_liters', '>', 0)
            ->where('item.is_archived', false)->where('source.is_archived', false)
            ->where('quantity_units', '>=', StockQuantity::toUnits('1'));
    }

    private function option(InventoryBalance $balance): array
    {
        return ['label' => 'serverTakePot', 'name' => $balance->pot_name,
            'detail' => $balance->capacity_liters.' L · '.$balance->source_name.' · ×'.intdiv($balance->quantity_units, 1000)];
    }

    private function listing(Plant $plant, int $page, string $search): array
    {
        $query = $this->available();
        if ($search !== '') {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search)).'%';
            $query->whereRaw("(item.search_text LIKE ? ESCAPE '!' OR LOWER(source.name) LIKE ? ESCAPE '!')", [$pattern, $pattern]);
        }
        $balances = $query->orderBy('item.name')->orderBy('source.name')->orderBy('inventory_balances.id')
            ->simplePaginate(20, ['*'], 'page', $page);
        $rows = [];
        $key = $plant->id.':'.$plant->version.':';
        if ($page === 1 && $search === '' && $plant->container_snapshot) {
            $rows[] = ['screen' => 'serverChangePot', 'id' => $key.'return:'.Str::uuid(), 'label' => 'serverReturnPot',
                'name' => $plant->container_snapshot['name']];
        }
        foreach ($balances as $balance) {
            $rows[] = ['screen' => 'serverChangePot', 'id' => $key.$balance->inventory_item_id.':'.$balance->id.':'.Str::uuid()]
                + $this->option($balance);
        }
        if ($page === 1 && $balances->isEmpty()) {
            $rows[] = ['label' => 'serverStockMissing', 'warning' => true];
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'hasNext' => $balances->hasMorePages(), 'searchable' => true];
    }
}
