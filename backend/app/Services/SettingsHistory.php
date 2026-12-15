<?php

namespace App\Services;

use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;

final class SettingsHistory
{
    // Called inside the settings transaction. Never accept settings payloads or snapshots here.
    public static function record(string $group, User $actor, int $version): void
    {
        DB::table('settings_history')->insert([
            'setting_group' => $group,
            'actor_id' => $actor->id,
            'changed_at' => CarbonImmutable::now('UTC')->format('Y-m-d H:i:s.u'),
            'version' => $version,
        ]);
    }

    public static function recent(): array
    {
        return DB::table('settings_history as history')
            ->leftJoin('users', 'users.id', '=', 'history.actor_id')
            ->orderByDesc('history.changed_at')->orderByDesc('history.id')
            ->limit(10)
            ->get(['history.setting_group', 'users.name', 'history.changed_at', 'history.version'])
            ->map(fn ($row) => [
                'group' => $row->setting_group,
                'actor' => $row->name,
                'changedAt' => CarbonImmutable::parse($row->changed_at, 'UTC')->toISOString(),
                'version' => (int) $row->version,
            ])->all();
    }
}
