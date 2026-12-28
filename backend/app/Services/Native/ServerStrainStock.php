<?php

namespace App\Services\Native;

use App\Models\InventoryItem;
use App\Models\Strain;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\InventoryLocations;
use App\Services\LocationAccess;
use App\Services\StrainCatalog;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerStrainStock
{
    public const SCREENS = ['serverSeedStocks', 'serverLinkSeedStock', 'serverUnlinkSeedStock'];

    public function __construct(private StrainCatalog $catalog, private LocationAccess $access, private InventoryLocations $locations) {}

    public static function links(User $actor, ?Strain $strain = null): array
    {
        if (! $strain || ! $actor->can('update', $strain) || ! $actor->can('viewAny', InventoryItem::class)) {
            return [];
        }
        $restricted = app(InventoryLocations::class)->restricted($actor);
        if ($restricted && ! $actor->inventory_location_access) {
            return [];
        }
        $id = $strain->id.':'.$strain->version;
        if (! $strain->seed_inventory_item_id) {
            return [['screen' => 'serverSeedStocks', 'id' => $id]];
        }

        $stock = $strain->seedInventoryItem;
        if (! $stock || ! $actor->can('view', $stock) || ($restricted && $stock->balances_sum_quantity_units === null)) {
            return [];
        }

        return [['screen' => 'serverUnlinkSeedStock', 'id' => $id.':'.$stock->id.':'.$stock->version]];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('updateAny', Strain::class) && $actor->can('viewAny', InventoryItem::class), 403);
        $listing = $screen === 'serverSeedStocks';
        $parts = explode(':', $id);
        abort_unless(count($parts) === ($listing ? 2 : 4), 422);
        foreach (array_chunk($parts, 2) as [$uuid, $version]) {
            abort_unless(Str::isUuid($uuid) && preg_match('/^[1-9][0-9]{0,9}$/D', $version), 422);
        }
        if ($listing) {
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        } else {
            abort_if($page !== 1 || $search !== '' || ($values !== null && $values !== ['confirm' => 'true']), 422);
        }
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->panel($actor, $screen, $parts, $page, $search));
        }

        // Match StrainCatalog's lock order. Recheck both revisions and visibility before saving the link.
        return DB::transaction(function () use ($actor, $screen, $parts) {
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            abort_unless($current->session_version === $actor->session_version, 403);

            return $this->access->run($current, fn () => $this->panel($current, $screen, $parts, save: true));
        });
    }

    private function panel(User $actor, string $screen, array $parts, int $page = 1, string $search = '', bool $save = false): array
    {
        $strain = Strain::query()->when($save, fn ($query) => $query->lockForUpdate())->findOrFail($parts[0]);
        abort_unless($actor->can('update', $strain) && $actor->can('viewAny', InventoryItem::class), 403);
        abort_unless((string) $strain->version === $parts[1], 409);

        $stocks = InventoryItem::query();
        if ($this->locations->restricted($actor)) {
            abort_unless($actor->inventory_location_access, 403);
            $stocks->whereHas('balances');
        }
        if ($screen === 'serverSeedStocks') {
            abort_if($strain->seed_inventory_item_id !== null, 409);

            return $this->listing($actor, $strain, $stocks, $page, $search);
        }

        $stock = $stocks->when($save, fn ($query) => $query->lockForUpdate())->findOrFail($parts[2]);
        abort_unless($actor->can('view', $stock), 403);
        $unlink = $screen === 'serverUnlinkSeedStock';
        abort_unless($strain->seed_inventory_item_id === ($unlink ? $stock->id : null), 409);
        abort_unless((string) $stock->version === $parts[3], 409);
        if (! $unlink) {
            abort_unless(! $stock->is_archived && $stock->type === 'seeds' && $stock->unit === 'piece', 422);
            abort_if(Strain::where('seed_inventory_item_id', $stock->id)->exists(), 409);
        }
        if (! $save) {
            return ['subject' => $strain->name.' · '.$this->caption($stock), 'values' => ['confirm' => 'false']];
        }

        $this->catalog->save($actor, ['version' => $strain->version, 'seed_inventory_item_id' => $unlink ? null : $stock->id], $strain);

        return ['saved' => true];
    }

    private function caption(InventoryItem $stock): string
    {
        return $stock->name.' · '.($stock->sku ?? '#'.substr($stock->id, -8));
    }

    private function listing(User $actor, Strain $strain, Builder $stocks, int $page, string $search): array
    {
        $stocks->where('type', 'seeds')->where('unit', 'piece')->where('is_archived', false)
            ->whereNotIn('id', Strain::select('seed_inventory_item_id')->whereNotNull('seed_inventory_item_id'));
        if (filled($search)) {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower(trim($search))).'%';
            $stocks->whereRaw("search_text LIKE ? ESCAPE '!'", [$pattern]);
        }
        $restricted = $this->locations->restricted($actor);
        if ($restricted) {
            $stocks->withSum('balances', 'quantity_units');
        }
        $items = $stocks->orderBy('name')->orderBy('id')->simplePaginate(20, ['*'], 'page', $page);
        $rows = [];
        foreach ($items as $item) {
            if ($actor->can('view', $item)) {
                $units = $restricted ? $item->balances_sum_quantity_units : $item->total_units;
                $rows[] = ['screen' => 'serverLinkSeedStock',
                    'id' => implode(':', [$strain->id, $strain->version, $item->id, $item->version]),
                    'name' => $this->caption($item), 'detail' => rtrim(rtrim(StockQuantity::format((int) $units), '0'), '.')];
            }
        }

        return ['subject' => $strain->name, 'rows' => $rows, 'hasNext' => $items->hasMorePages(), 'searchable' => true];
    }
}
