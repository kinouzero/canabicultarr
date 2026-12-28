<?php

namespace App\Services\Native;

use App\Enums\MeasurementNature;
use App\Exceptions\ReportException;
use App\Models\Sensor;
use App\Models\User;
use App\Rules\ZonedTimestamp;
use App\Services\LocationAccess;
use App\Services\MeasurementReportExports;
use App\Services\NativeDeviceSessions;
use App\Services\SensorReporting;
use Carbon\CarbonImmutable;
use Closure;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerReadingReport
{
    public const REPORTS = ['serverTrendDay', 'serverTrendWeek', 'serverTrendMonth'];

    public const COMPARISONS = ['serverCompareDay', 'serverCompareWeek', 'serverCompareMonth'];

    private const PREVIOUS = ['serverPreviousDay', 'serverPreviousWeek', 'serverPreviousMonth'];

    public const SCREENS = [...self::REPORTS, ...self::COMPARISONS, ...self::PREVIOUS, 'serverCompareChannels'];

    public function __construct(
        private readonly Request $request,
        private readonly LocationAccess $access,
        private readonly MeasurementReportExports $exports,
    ) {}

    public static function links(User $actor, ?Sensor $sensor = null): array
    {
        if (! $sensor || $sensor->measurementType->nature === MeasurementNature::Binary->value) {
            return [];
        }

        return array_map(fn (string $screen) => ['screen' => $screen, 'id' => $sensor->id], [...self::REPORTS, 'serverCompareChannels']);
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless($values === null, 422);
        if ($screen === 'serverCompareChannels' || in_array($screen, self::COMPARISONS, true)) {
            $picker = $screen === 'serverCompareChannels';
            $ids = explode(':', $id);
            $count = count($ids);
            abort_unless($picker ? $count <= 2 : ($count >= 2 && $count <= 3), 422);
            abort_if(! $picker && ($page !== 1 || $search !== ''), 422);

            return $this->renderSelection($actor, $ids, function (array $channels) use ($actor, $picker, $screen, $search, $page) {
                $comparison = app(ReadingComparison::class);

                return $picker ? $comparison->choices($channels, $page, $search)
                    : $comparison->channels($actor, $channels, $screen);
            });
        }
        abort_unless($page === 1 && $search === '', 422);
        if (in_array($screen, self::PREVIOUS, true)) {
            [$channel, $cutoff] = explode(':', $id, 2) + [1 => ''];
            Validator::make(['time' => $cutoff], ['time' => ['bail', 'required', 'regex:/\.\d{6}Z$/D', new ZonedTimestamp]])->validate();
            $end = CarbonImmutable::parse($cutoff);
            abort_if($end->isFuture(), 422);

            return $this->render($actor, $channel, fn (Sensor $sensor) => app(ReadingComparison::class)
                ->previous($actor, $sensor, self::criteria(str_replace('Previous', 'Trend', $screen), $end)));
        }

        return $this->render($actor, $id, function (Sensor $sensor) use ($actor, $screen) {
            $end = CarbonImmutable::now('UTC');
            $report = app(SensorReporting::class)->report($actor, $sensor, self::criteria($screen, $end));
            $previous = ['screen' => str_replace('Trend', 'Previous', $screen), 'id' => $sensor->id.':'.$end->toISOString()];

            return [
                'subject' => $report['sensor']->name,
                'rows' => $this->rows($report, $previous),
                ...$report['statistics']['count'] ? ['reportAsOf' => $end->toISOString()] : [],
            ];
        });
    }

    public function render(User $actor, string $id, Closure $render): array|string
    {
        return $this->renderSelection($actor, [$id], fn (array $channels) => $render($channels[0]));
    }

    private function renderSelection(User $actor, array $ids, Closure $render): array|string
    {
        abort_unless(array_all($ids, fn ($id) => Str::isUuid($id)) && count($ids) === count(array_unique($ids)), 422);
        $channels = $this->access->run($actor, fn () => Sensor::with(['measurementType', 'device'])->findOrFail($ids)->keyBy('id'));
        $ordered = array_map(fn ($id) => $channels->get($id) ?? abort(404), $ids);
        foreach ($ordered as $sensor) {
            abort_unless($actor->can('view', $sensor), 403);
            abort_if($sensor->measurementType->nature === MeasurementNature::Binary->value
                || $sensor->measurement_type_id !== $ordered[0]->measurement_type_id, 422);
        }
        $fingerprint = $this->exports->fingerprint($actor);

        try {
            $result = $this->access->run($actor, fn () => $render($ordered));
        } catch (ReportException $error) {
            if (in_array($error->errorCode, ['reports.errors.tooManyReadings', 'reports.errors.exportTooLarge', 'reportExports.errors.tooLarge'], true)) {
                throw new ReportException($error->errorCode, 413);
            }
            throw $error;
        }

        // The user, assignment or native session may have changed during rendering.
        $current = $actor->fresh();
        abort_unless(NativeDeviceSessions::current($current, $actor->session_version)
            && DB::table('mobile_devices')->where('id', $this->request->attributes->get('native_device_id'))
                ->where('user_id', $actor->id)->where('session_version', $actor->session_version)
                ->whereNotNull('native_token_digest')->whereNotNull('paired_at')->where('expires_at', '>', now())->exists(), 401);
        $this->access->clear();
        abort_unless(hash_equals($fingerprint, $this->exports->fingerprint($current)), 403);
        $fresh = $this->access->run($current, fn () => Sensor::with('measurementType')->whereKey($ids)->get()->keyBy('id'));
        foreach ($ordered as $original) {
            $channel = $fresh->get($original->id);
            abort_unless($channel && $current->can('view', $channel), 403);
            abort_if($channel->measurement_type_id !== $original->measurement_type_id
                || $channel->measurementType->unit !== $original->measurementType->unit, 409);
        }

        return $result;
    }

    public static function criteria(string $screen, CarbonImmutable $end): array
    {
        $days = match ($screen) {
            'serverTrendDay' => 1,
            'serverTrendWeek' => 7,
            'serverTrendMonth' => 30,
            default => abort(422),
        };

        return [
            'date_from' => $end->subDays($days)->toISOString(),
            'date_to' => $end->toISOString(),
            'as_of' => $end->toISOString(),
            'group_by' => $days === 1 ? 'hour' : 'day',
        ];
    }

    public static function heights(array $values, string $minimum, string $maximum): array
    {
        // Keep decimal precision until after subtraction, even for large, closely spaced readings.
        $range = bcsub($maximum, $minimum, 9);
        $constant = bccomp($range, '0', 9) === 0;

        return array_map(static fn (?string $value) => $value === null ? null
            : ($constant ? 0.5 : (float) bcdiv(bcsub($value, $minimum, 9), $range, 9)), $values);
    }

    private function rows(array $report, array $previous): array
    {
        $stats = $report['statistics'];
        if (! $stats['count']) {
            return [['label' => 'serverNoSamples'], $previous];
        }

        $unit = $report['sensor']->measurementType->unit;
        $format = static fn (string $value) => ServerMonitoring::quantity($value, $unit);
        $heights = self::heights(array_column($report['buckets'], 'mean'), $stats['minimum'], $stats['maximum']);
        $details = [];
        foreach ($report['buckets'] as $bucket) {
            if ($bucket['mean'] === null) {
                continue;
            }
            $details[] = [
                'label' => 'serverBucketMean', 'detail' => $format($bucket['mean']),
                'at' => CarbonImmutable::parse($bucket['startAt'])->getTimestampMs(),
            ];
        }

        return [
            ['label' => $report['window']['groupBy'] === 'hour' ? 'serverHourlyTrend' : 'serverDailyTrend',
                'detail' => $format($stats['minimum']).' – '.$format($stats['maximum']), 'readingTrend' => $heights],
            ['label' => 'serverSampleCount', 'detail' => (string) $stats['count']],
            ['label' => 'serverOverallMean', 'detail' => $format($stats['mean'])],
            ['label' => 'minimum', 'detail' => $format($stats['minimum'])],
            ['label' => 'maximum', 'detail' => $format($stats['maximum'])],
            ['label' => 'latestReading', 'detail' => $format($stats['last']['value']),
                'at' => CarbonImmutable::parse($stats['last']['observedAt'])->getTimestampMs()],
            $previous,
            ...array_reverse($details),
        ];
    }
}
