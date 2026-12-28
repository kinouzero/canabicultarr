<?php

namespace App\Services\Native;

use App\Models\Sensor;
use App\Models\User;
use App\Services\CollectionSorting;
use App\Services\SensorAdministration;
use App\Services\SensorReporting;
use Carbon\CarbonImmutable;

final class ReadingComparison
{
    public function __construct(private readonly SensorReporting $reporting) {}

    /** @param list<Sensor> $channels */
    public function choices(array $channels, int $page, string $search): array
    {
        $ids = array_column($channels, 'id');
        $query = app(SensorAdministration::class)->query([
            'measurement_type_id' => $channels[0]->measurement_type_id,
            'search' => $search,
        ])->whereKeyNot($ids);
        $options = CollectionSorting::apply($query, null, SensorAdministration::SORT_COLUMNS)
            ->simplePaginate(20, ['*'], 'page', $page);
        $rows = array_map(fn (Sensor $candidate) => [
            'screen' => 'serverCompareDay',
            'id' => implode(':', [...$ids, $candidate->id]),
            'name' => $candidate->name.' · '.$candidate->device->name,
        ], $options->items());

        return [
            'subject' => implode(' · ', array_column($channels, 'name')),
            'rows' => ! $rows && $page === 1 && $search === '' ? [['label' => 'serverNoMatchingChannels']] : $rows,
            'searchable' => true,
            'hasNext' => $options->hasMorePages(),
        ];
    }

    /** @param list<Sensor> $channels */
    public function channels(User $actor, array $channels, string $screen): array
    {
        $criteria = ServerReadingReport::criteria(str_replace('Compare', 'Trend', $screen), CarbonImmutable::now('UTC'));
        $id = implode(':', array_column($channels, 'id'));
        $unit = $channels[0]->measurementType->unit;
        $rows = [];
        $series = [];
        foreach ($channels as $sensor) {
            $report = $this->reporting->report($actor, $sensor, $criteria);
            $series[] = array_column($report['buckets'], 'mean');
            $mean = $report['statistics']['mean'];
            $rows[] = [
                'name' => $sensor->name,
                'label' => $mean === null ? 'serverNoSamples' : 'serverOverallMean',
                'detail' => $sensor->device->name.($mean === null ? '' : ' · '.ServerMonitoring::quantity($mean, $unit)),
            ];
        }
        $rows = $this->charts($rows, $series, $unit);
        $rows[] = ['label' => 'serverPeriodStart', 'at' => CarbonImmutable::parse($criteria['date_from'])->getTimestampMs()];
        $rows[] = ['label' => 'serverPeriodEnd', 'at' => CarbonImmutable::parse($criteria['date_to'])->getTimestampMs()];
        foreach (ServerReadingReport::COMPARISONS as $target) {
            if ($target !== $screen) {
                $rows[] = ['screen' => $target, 'id' => $id];
            }
        }
        if (count($channels) === 2) {
            $rows[] = ['screen' => 'serverCompareChannels', 'label' => 'serverThirdChannel', 'id' => $id];
        }

        // All reports use the same cutoff and bucket boundaries. Keep values in selection order.
        foreach (array_reverse($report['buckets'], true) as $index => $bucket) {
            $values = array_column($series, $index);
            if (array_any($values, fn ($value) => $value !== null)) {
                $rows[] = [
                    'label' => 'serverBucketMean',
                    'detail' => implode(' · ', array_map(fn ($value) => $value === null ? '—' : ServerMonitoring::quantity($value, $unit), $values)),
                    'at' => CarbonImmutable::parse($bucket['startAt'])->getTimestampMs(),
                ];
            }
        }

        return ['subject' => implode(' · ', array_column($channels, 'name')), 'rows' => $rows];
    }

    public function previous(User $actor, Sensor $sensor, array $criteria): array
    {
        $from = CarbonImmutable::parse($criteria['date_from']);
        $to = CarbonImmutable::parse($criteria['date_to']);
        $timezone = config('app.display_timezone') ?: 'UTC';
        $unit = $sensor->measurementType->unit;
        $fetch = fn (array $filters) => $this->reporting->report($actor, $sensor, $filters);
        $current = $fetch([...$criteria, 'group_by' => 'hour']);
        $result = app(PreviousReadingPeriod::class)->compare($current, (int) $from->diffInDays($to), $timezone, $fetch);
        $range = static fn (CarbonImmutable $start, CarbonImmutable $end) => $start->setTimezone($timezone)->format('Y-m-d H:i')
            .' – '.$end->setTimezone($timezone)->format('Y-m-d H:i');
        $rows = $this->charts([
            ['label' => 'serverCurrentPeriod', 'detail' => $range($from, $to)],
            ['label' => 'serverPreviousPeriod', 'detail' => $range(CarbonImmutable::parse($result['from']), CarbonImmutable::parse($result['to']))],
        ], [$result['current'], $result['previous']], $unit);
        $rows[] = ['label' => 'serverPairedIntervals', 'detail' => (string) $result['matched']];
        $rows[] = $result['delta'] === null ? ['label' => 'serverNoMatchingIntervals']
            : ['label' => 'serverMeanDelta', 'detail' => ServerMonitoring::quantity($result['delta'], $unit)];

        return ['subject' => $sensor->name.' · '.$timezone, 'rows' => $rows];
    }

    /** Use the plotted means for the shared range. Missing intervals never change the scale. */
    private function charts(array $rows, array $series, ?string $unit): array
    {
        $minimum = $maximum = null;
        foreach ($series as $values) {
            foreach ($values as $value) {
                if ($value !== null) {
                    if ($minimum === null || bccomp($value, $minimum, 9) < 0) {
                        $minimum = $value;
                    }
                    if ($maximum === null || bccomp($value, $maximum, 9) > 0) {
                        $maximum = $value;
                    }
                }
            }
        }
        if ($minimum === null) {
            return $rows;
        }
        foreach ($series as $index => $values) {
            if (array_any($values, fn ($value) => $value !== null)) {
                $rows[$index]['readingTrend'] = ServerReadingReport::heights($values, $minimum, $maximum);
            }
        }
        $rows[] = ['label' => 'serverSharedScale', 'detail' => ServerMonitoring::quantity($minimum, $unit).' – '.ServerMonitoring::quantity($maximum, $unit)];

        return $rows;
    }
}
