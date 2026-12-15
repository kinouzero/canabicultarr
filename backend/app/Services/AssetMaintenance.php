<?php

namespace App\Services;

use App\Models\Asset;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Database\Query\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Str;

class AssetMaintenance
{
    public function today(): string
    {
        return CarbonImmutable::now(config('app.display_timezone') ?: 'UTC')->toDateString();
    }

    public function tasks(User $actor): Builder
    {
        $query = DB::table('asset_maintenance')->whereIn('asset_id', Asset::select('assets.id'));
        app(LocationAccess::class)->commandHistory($query, $actor);

        return $query;
    }

    public function due(User $actor): Builder
    {
        return $this->tasks($actor)->where('due_on', '<=', $this->today());
    }

    public function record(User $actor, Asset $asset, array $data): void
    {
        DB::transaction(function () use ($actor, $asset, $data) {
            $user = app(PlantChanges::class)->lockActor($actor);
            app(LocationAccess::class)->clear();
            $current = Asset::whereKey($asset->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($user)->authorize('update', $current);
            $action = $data['action'];
            if ($action === 'plan') {
                $id = Str::uuid()->toString();
                $version = 1;
                $date = $data['due_on'];
                $title = trim($data['title']);
                abort_if($this->tasks($user)->where('asset_id', $current->id)->where('title', $title)->whereNotNull('due_on')->exists(), 409);
                DB::table('asset_maintenance')->insert(['id' => $id, 'asset_id' => $current->id, 'title' => $title, 'asset_context_id' => AssetCommandHistory::contextId($current->id), 'due_on' => $date, 'repeat_days' => $data['repeat_days'] ?? null]);
            } else {
                $id = $data['id'];
                $task = $this->tasks($user)->where('asset_id', $current->id)->where('id', $id)->lockForUpdate()->first();
                abort_unless($task, 404);
                abort_unless($task->due_on && $task->version === (int) $data['version'], 409);
                $date = match ($action) {
                    'postpone' => $data['due_on'],
                    'complete' => $task->repeat_days ? CarbonImmutable::parse($this->today())->addDays($task->repeat_days)->toDateString() : null,
                    default => null,
                };
                if ($action === 'postpone') {
                    abort_if($date <= $task->due_on || $date <= $this->today(), 422);
                }
                $version = $task->version + 1;
                DB::table('asset_maintenance')->where('id', $id)->update(['version' => $version, 'due_on' => $date]);
            }
            DB::table('maintenance_log')->insert(['task_id' => $id, 'version' => $version, 'actor_uuid' => $user->uuid, 'at' => now(), 'action' => $action, 'due_on' => $date]);
        });
    }
}
