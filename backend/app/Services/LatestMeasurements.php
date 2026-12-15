<?php

namespace App\Services;

use App\Enums\MeasurementQuality;
use App\Models\Measurement;
use App\Models\Sensor;
use Carbon\CarbonImmutable;
use Illuminate\Support\Collection;
use Illuminate\Support\Facades\DB;

class LatestMeasurements
{
    public function forSensors(Collection $ids, CarbonImmutable $now, bool $withTrend = false): Collection
    {
        if ($ids->isEmpty()) {
            return collect();
        }
        // Probe the (sensor_id, observed_at) index once per visible sensor instead
        // of grouping its entire history. Both queries retain location scopes.
        $latestIds = Sensor::whereKey($ids->unique()->values())->select('sensors.id')
            ->selectSub(Measurement::usable()->select('measurements.id')->whereColumn('sensor_id', 'sensors.id')
                ->where('observed_at', '<=', $now->format('Y-m-d H:i:s.u'))
                ->orderByDesc('observed_at')->limit(1), 'latest_id')
            ->get()->pluck('latest_id')->filter();

        $query = Measurement::whereIn('id', $latestIds);
        if ($withTrend) {
            // Limit each indexed probe before aggregation. Keep the latest reading's exact
            // assignment revision and unit, including when a device has been moved today.
            $recent = DB::table('measurements as sample')->select('sample.value', 'sample.observed_at')
                ->whereColumn('sample.sensor_id', 'measurements.sensor_id')
                ->whereColumn('sample.asset_context_id', 'measurements.asset_context_id')
                ->whereRaw('sample.unit IS NOT DISTINCT FROM measurements.unit')
                ->whereIn('sample.quality', MeasurementQuality::USABLE)
                ->where('sample.observed_at', '>=', $now->subDay()->format('Y-m-d H:i:s.u'))
                ->whereColumn('sample.observed_at', '<=', 'measurements.observed_at')
                ->orderByDesc('sample.observed_at')->limit(12);
            app(LocationAccess::class)->measurement($recent, 'sample');
            $aggregate = DB::getDriverName() === 'pgsql' ? 'json_agg(value ORDER BY observed_at DESC)' : 'json_group_array(value)';
            $query->select('measurements.*')->selectSub(DB::query()->fromSub($recent, 'points')->selectRaw($aggregate), 'trend')
                ->withCasts(['trend' => 'array']);
        }

        return $query->get()->keyBy('sensor_id');
    }

    public static function trend(?Measurement $reading, string $nature): ?array
    {
        $values = $reading?->trend ?? [];

        return $nature !== 'binary' && count($values) > 1 ? array_reverse(array_map('floatval', $values)) : null;
    }
}
