<?php

namespace App\Services;

use App\Enums\DelegatedPermission;
use App\Exceptions\InventoryException;
use App\Models\InventoryBalance;
use App\Models\InventoryMovement;
use App\Models\StorageLocation;
use App\Models\User;
use Illuminate\Auth\Access\AuthorizationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Validation\ValidationException;

class InventoryLocations
{
    public function restricted(?User $actor = null): bool
    {
        $actor ??= app(LocationAccess::class)->actor();

        return $actor && ! $actor->isAdministrator() && $actor->inventory_location_access !== null;
    }

    public function allows(User $actor, string $id): bool
    {
        return $actor->is_active && (! $this->restricted($actor) || in_array($id, $actor->inventory_location_access, true));
    }

    public function assertGlobal(User $actor): void
    {
        if (! $actor->is_active || $this->restricted($actor)) {
            throw new AuthorizationException;
        }
    }

    public function resolve(User $actor, string $id): StorageLocation
    {
        $location = StorageLocation::withoutGlobalScopes()->whereKey($id)->lockForUpdate()->firstOrFail();
        if (! $this->allows($actor, $location->id)) {
            abort(404);
        }

        return $location;
    }

    // Storage locations have no version column. Timestamps alone miss same-second changes.
    public static function revision(StorageLocation $location): string
    {
        return hash('sha256', json_encode([
            $location->name, $location->description, $location->is_archived, $location->getRawOriginal('updated_at'),
        ], JSON_THROW_ON_ERROR));
    }

    public function save(User $user, array $data, ?StorageLocation $target = null, ?string $revision = null): StorageLocation
    {
        return DB::transaction(function () use ($user, $data, $target, $revision) {
            $actor = User::whereKey($user->id)->lockForUpdate()->firstOrFail();
            if ($actor->session_version !== $user->session_version || ! $actor->hasOperationalPermission(DelegatedPermission::Inventory)) {
                abort(403);
            }
            $this->assertGlobal($actor);
            $location = $target ? StorageLocation::whereKey($target->id)->lockForUpdate()->firstOrFail() : new StorageLocation;
            if ($revision !== null && $revision !== self::revision($location)) {
                throw new InventoryException('inventory.errors.conflict');
            }
            $location->fill($data);
            $location->name = trim($location->name);
            if ($location->name === '') {
                throw ValidationException::withMessages(['name' => 'inventory.validation.nameInvalid']);
            }
            if ($location->is_archived && InventoryBalance::withoutGlobalScopes()->where('storage_location_id', $location->id)->where('quantity_units', '>', 0)->exists()) {
                throw new InventoryException('inventory.errors.stockRemaining');
            }
            $location->save();
            Log::notice('inventory.location_saved', ['location_uuid' => $location->id, 'actor_uuid' => $actor->uuid]);

            return $location;
        });
    }

    public function normalize(?array $ids): ?array
    {
        if ($ids === null) {
            return null;
        }
        $ids = array_values(array_unique(array_map('strtolower', $ids)));
        if (StorageLocation::withoutGlobalScopes()->whereKey($ids)->count() !== count($ids)) {
            throw ValidationException::withMessages(['inventory_location_access' => 'storageLocations.invalid']);
        }
        sort($ids);

        return $ids;
    }

    public function describe(User $actor): ?array
    {
        return ! $this->restricted($actor) ? null : StorageLocation::withoutGlobalScopes()->whereKey($actor->inventory_location_access)->orderBy('name')->get(['id', 'name'])->toArray();
    }

    public function scope($query, ?User $actor = null): void
    {
        $actor ??= app(LocationAccess::class)->actor();
        if (! $this->restricted($actor)) {
            return;
        }
        $model = $query->getModel();
        $ids = $actor->inventory_location_access;
        if ($model instanceof StorageLocation) {
            $query->whereIn('storage_locations.id', $ids);
        } elseif ($model instanceof InventoryBalance) {
            $query->whereIn('inventory_balances.storage_location_id', $ids);
        } elseif ($model instanceof InventoryMovement) {
            $query->where(fn ($q) => $q->whereNotNull('source_balance_id')->orWhereNotNull('destination_balance_id'));
            $balances = InventoryBalance::withoutGlobalScopes()->select('id')->whereIn('storage_location_id', $ids);
            foreach (['source', 'destination'] as $side) {
                $query->where(fn ($q) => $q->whereNull($side.'_balance_id')->orWhereIn($side.'_balance_id', $balances));
            }
        }
    }
}
