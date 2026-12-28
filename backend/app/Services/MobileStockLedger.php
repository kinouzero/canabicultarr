<?php

namespace App\Services;

use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Models\StorageLocation;
use App\Models\User;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;

final class MobileStockLedger
{
    public const LIMIT = 500;

    public function read(string $id, int $version): array
    {
        return DB::transaction(function () use ($id, $version) {
            [$item, $balance] = $this->lockedBalance($id, $version, false);

            return $this->project($item, $balance);
        });
    }

    public function append(User $actor, string $id, int $version, array $movements): array
    {
        return DB::transaction(function () use ($actor, $id, $version, $movements) {
            [$item, $balance] = $this->lockedBalance($id, $version, true);
            $ledger = $this->project($item, $balance);
            abort_if(count($movements) > $ledger['remaining'], 422);
            app(Inventory::class)->appendHistory($actor, $item, $balance, $movements);

            return ['balanceId' => $balance->id, 'version' => $item->version, 'units' => $balance->quantity_units];
        });
    }

    /** Runs inside the paired device transaction, including all movement writes. */
    public function importItem(User $actor, array $input): array
    {
        $locations = app(InventoryLocations::class);
        $locations->assertGlobal($actor);
        $first = $input['create_location'] ?? false;
        if ($first) {
            abort_if(isset($input['location_id']), 422);
            // Serialize the first location with other imports and the web storage editor.
            if (! $input['preview'] && DB::getDriverName() === 'pgsql') {
                DB::statement('LOCK TABLE storage_locations IN SHARE ROW EXCLUSIVE MODE');
            }
            abort_if(StorageLocation::withoutGlobalScopes()->exists(), 409);
            $location = new StorageLocation(['name' => $input['location_name']]);
        } else {
            abort_unless(isset($input['location_id']), 422);
            $location = $locations->resolve($actor, $input['location_id']);
            abort_if($location->is_archived || $location->name !== $input['location_name'], 409);
        }
        $places = $input['decimal_places'];
        abort_if($input['unit'] === 'piece' && $places !== 0, 422);
        $step = 10 ** (3 - $places);
        foreach ($input['movements'] as $line) {
            abort_if($line['delta'] % $step !== 0, 422);
        }

        // The first line of search_text is the Unicode-lowercased item name on both SQLite and PostgreSQL.
        $key = Str::lower($input['name'])."\n";
        if (! $input['preview'] && DB::getDriverName() === 'pgsql') {
            // Different destinations can import the same name concurrently. Only serialize matching imports.
            DB::select('SELECT pg_advisory_xact_lock(hashtextextended(?, 0))', ['mobile-stock/'.$key]);
        }
        $exists = InventoryBalance::withoutGlobalScopes()->whereKey($input['source_id'])->exists()
            || InventoryItem::query()->whereRaw('substr(search_text, 1, ?) = ?', [mb_strlen($key), $key])->exists();
        if ($input['preview']) {
            return ['available' => ! $exists];
        }
        abort_if($exists, 409);

        if ($first) {
            $location->save();
            DB::afterCommit(fn () => Log::notice('inventory.location_saved', ['location_uuid' => $location->id, 'actor_uuid' => $actor->uuid]));
        }
        $inventory = app(Inventory::class);
        $item = $inventory->save($actor, ['name' => $input['name'], 'unit' => $input['unit'], 'decimal_places' => $places]);
        $balance = new InventoryBalance(['inventory_item_id' => $item->id, 'storage_location_id' => $location->id, 'quantity_units' => 0]);
        // A retry or another device restoring the same archive must never create a second balance.
        $balance->id = $input['source_id'];
        try {
            $balance->save();
        } catch (UniqueConstraintViolationException) {
            abort(409);
        }
        $inventory->appendHistory($actor, $item, $balance, $input['movements']);

        return [
            'balanceId' => $balance->id, 'itemId' => $item->id, 'locationId' => $location->id,
            'version' => $item->version, 'units' => $balance->quantity_units,
        ];
    }

    private function lockedBalance(string $id, int $version, bool $write): array
    {
        $itemId = InventoryBalance::query()->whereKey($id)->firstOrFail()->inventory_item_id;
        // Inventory writes lock the item before changing either balance.
        $item = InventoryItem::query()->whereKey($itemId)->where('is_archived', false)->lock($write)->firstOrFail();
        abort_unless($item->version === $version, 409);
        $balance = InventoryBalance::query()->whereKey($id)->where('inventory_item_id', $itemId)
            ->whereHas('storageLocation', fn ($query) => $query->where('is_archived', false))->firstOrFail();

        return [$item, $balance];
    }

    private function project(InventoryItem $item, InventoryBalance $balance): array
    {
        $query = InventoryMovement::query()->where('inventory_item_id', $item->id)
            ->where(fn ($query) => $query->where('source_balance_id', $balance->id)->orWhere('destination_balance_id', $balance->id));
        $rows = (clone $query)->orderBy('version')->limit(self::LIMIT + 1)->get([
            'id', 'request_id', 'source_balance_id', 'source_before', 'source_after', 'destination_before', 'destination_after', 'recorded_at',
        ]);
        abort_if($rows->count() > self::LIMIT, 422);
        // Hidden transfers can cancel each other out. Never export a partial ledger, even if its sum matches.
        if (app(InventoryLocations::class)->restricted()) {
            abort_if($query->withoutGlobalScopes()->whereNotIn('id', $rows->modelKeys())->exists(), 422);
        }

        $units = 0;
        $movements = [];
        foreach ($rows as $row) {
            $side = $row->source_balance_id === $balance->id ? 'source' : 'destination';
            $after = $row->{$side.'_after'};
            abort_unless($row->{$side.'_before'} === $units && $after !== null && $after >= 0, 422);
            if ($after !== $units) {
                $movements[] = [
                    'delta' => $after - $units, 'time' => $row->recorded_at->getTimestampMs(),
                    'origin' => hash('sha256', $balance->id.'/'.$row->request_id),
                ];
            }
            $units = $after;
        }
        abort_unless($units === $balance->quantity_units, 422);

        return ['balanceId' => $balance->id, 'version' => $item->version, 'units' => $units, 'movements' => $movements, 'remaining' => self::LIMIT - $rows->count()];
    }
}
