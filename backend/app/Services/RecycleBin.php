<?php

namespace App\Services;

use App\Models\DocumentFolder;
use App\Models\Plant;
use App\Models\PlantMaintenanceType;
use App\Models\User;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use Illuminate\Validation\ValidationException;

class RecycleBin
{
    public static function keep(DocumentFolder|PlantMaintenanceType $record, User $actor): void
    {
        DB::table('recycle_entries')->insert([
            'id' => Str::uuid()->toString(), 'kind' => $record instanceof DocumentFolder ? 'folder' : 'maintenance',
            'record_id' => $record->id, 'name' => $record->name, 'parent_id' => $record->parent_id ?? null,
            'owner_id' => $record->created_by ?? null, 'version' => $record->version, 'removed_by' => $actor->uuid, 'removed_at' => now(),
        ]);
    }

    public function visible(User $actor)
    {
        return DB::table('recycle_entries')->where(function ($query) use ($actor) {
            $query->where(function ($folders) use ($actor) {
                $folders->where('kind', 'folder');
                if (! $actor->isAdministrator()) {
                    $folders->where('owner_id', $actor->id);
                }
            });
            if ($actor->can('create', Plant::class)) {
                $query->orWhere('kind', 'maintenance');
            }
        });
    }

    public function restore(User $actor, string $id): void
    {
        try {
            DB::transaction(function () use ($actor, $id) {
                $current = app(PlantChanges::class)->lockActor($actor);
                $row = $this->visible($current)->where('id', $id)->lockForUpdate()->first();
                abort_unless($row, 404);
                if ($row->kind === 'folder') {
                    Gate::forUser($current)->authorize('create', DocumentFolder::class);
                    if ($row->parent_id && ! DocumentFolder::whereKey($row->parent_id)->lockForUpdate()->first()) {
                        throw ValidationException::withMessages(['record' => 'recycle.parent']);
                    }
                    $record = new DocumentFolder;
                    $record->parent_id = $row->parent_id;
                    $record->created_by = User::whereKey($row->owner_id)->value('id');
                } else {
                    Gate::forUser($current)->authorize('create', Plant::class);
                    $record = new PlantMaintenanceType;
                    $record->name_key = Str::lower($row->name);
                }
                $record->id = $row->record_id;
                $record->version = $row->version + 1;
                $record->name = $row->name;
                $record->save();
                DB::table('recycle_entries')->where('id', $id)->delete();
                Log::notice('recycle.restored', ['uuid' => $record->id, 'kind' => $row->kind, 'actor_uuid' => $current->uuid]);
            });
        } catch (UniqueConstraintViolationException) {
            throw ValidationException::withMessages(['record' => 'recycle.conflict']);
        }
    }
}
