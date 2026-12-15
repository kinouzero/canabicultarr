<?php

namespace App\Services;

use App\Models\Sensor;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;

class SourceInterruptions
{
    // Called with the sensor locked by ingestion. Retain categories only, never provider text.
    public static function observe(string $kind, string $source, Sensor $sensor, ?string $error, bool $poll = false): void
    {
        $query = DB::table('source_interruptions')->where('provider', $kind)->where('source_id', $source)->whereNull('ended_at');
        $existing = $query->first();
        if (! $error) {
            if ($existing) {
                $query->update(['ended_at' => now()]);
            }

            return;
        }
        if ($existing) {
            if (! $poll) {
                $query->increment('failures');
            }

            return;
        }
        $category = match ($error) {
            'mqtt.errors.invalidSample','measurements.errors.invalidSample' => 'invalid',
            'mqtt.errors.sampleConflict','measurements.errors.sampleConflict' => 'conflict',
            'silent' => 'silent',
            'credential_invalid' => 'credentials',
            default => 'unavailable',
        };
        DB::table('source_interruptions')->insert(['source_id' => $source, 'provider' => $kind, 'sensor_id' => $sensor->id,
            'asset_context_id' => AssetCommandHistory::contextId($sensor->asset_id), 'reason' => $category, 'started_at' => now()]);
    }

    public function history(User $actor, string $kind, string $source, int $page)
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        $query = DB::table('source_interruptions')->whereIn('sensor_id', Sensor::select('sensors.id'))->where('provider', $kind)->where('source_id', $source);
        app(LocationAccess::class)->commandHistory($query, $actor);

        return $query->orderByDesc('id')->paginate(12, ['id', 'reason', 'failures', 'started_at', 'ended_at'], 'page', $page)
            ->through(fn ($row) => ['id' => $row->id, 'reason' => $row->reason, 'failures' => $row->failures,
                'start' => CarbonImmutable::parse($row->started_at)->toISOString(), 'end' => $row->ended_at ? CarbonImmutable::parse($row->ended_at)->toISOString() : null]);
    }
}
