<?php

namespace Tests\Feature;

use App\Exceptions\ReportException;
use App\Models\MeasurementType;
use App\Models\Sensor;
use App\Services\Native\PreviousReadingPeriod;
use Carbon\CarbonImmutable;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

final class PreviousReadingPeriodTest extends TestCase
{
    private function report(string $from, int $days, array $values): array
    {
        $start = CarbonImmutable::parse($from);
        $sensor = new Sensor;
        $sensor->id = 'sensor';
        $type = new MeasurementType(['unit' => '°C']);
        $type->id = 'temperature';
        $sensor->setRelation('measurementType', $type);
        $buckets = [];
        foreach ($values as $hour => $value) {
            [$mean, $count] = is_array($value) ? $value : [$value, $value === null ? 0 : 1];
            $buckets[] = [
                'startAt' => ($hour ? $start->startOfHour()->addHours($hour) : $start)->toISOString(),
                'count' => $count, 'mean' => $mean === null ? null : (string) $mean,
            ];
        }

        return [
            'sensor' => $sensor, 'buckets' => $buckets,
            'window' => [
                'from' => $start->toISOString(), 'to' => $start->addDays($days)->toISOString(),
                'asOf' => '2026-12-01T10:20:30.654321Z', 'groupBy' => 'hour',
            ],
        ];
    }

    public function test_shared_endpoint_and_snapshot_preserve_microseconds_and_large_values(): void
    {
        $current = $this->report('2026-02-01T23:44:55.123456Z', 1, ['123456789012345.000000001', 0, null, 2]);
        $result = (new PreviousReadingPeriod)->compare($current, 1, 'UTC', function (array $criteria) {
            self::assertSame([
                'date_from' => '2026-01-31T23:44:55.123456Z',
                'date_to' => '2026-02-01T23:44:55.123455Z',
                'group_by' => 'hour',
                'as_of' => '2026-12-01T10:20:30.654321Z',
            ], $criteria);

            return $this->report($criteria['date_from'], 1, ['123456789012345.000000000', 0, 7, null]);
        });

        self::assertSame('2026-01-31T23:44:55.123456Z', $result['from']);
        self::assertSame('2026-02-01T23:44:55.123455Z', $result['to']);
        self::assertSame(['123456789012345.000000001', '0.000000000', null, '2.000000000'], $result['current']);
        self::assertSame(['123456789012345.000000000', '0.000000000', '7.000000000', null], $result['previous']);
        self::assertSame(2, $result['matched']);
        self::assertSame('0.000000001', $result['delta']);
    }

    public function test_local_clock_skips_the_missing_spring_hour_without_shifting_later_matches(): void
    {
        $current = $this->report('2026-03-29T23:00:00Z', 1, [7, 9, 0, null]);
        $result = (new PreviousReadingPeriod)->compare($current, 1, 'Europe/Paris',
            fn ($criteria) => $this->report($criteria['date_from'], 1, [2, 6, 8]));

        self::assertSame('2026-03-29T00:00:00.000000Z', $result['from']);
        self::assertSame('2026-03-29T22:59:59.999999Z', $result['to']);
        self::assertSame(['2.000000000', null, '6.000000000', '8.000000000'], $result['previous']);
        self::assertSame(2, $result['matched']);
        self::assertSame('-0.500000000', $result['delta']);
    }

    public function test_repeated_autumn_hour_keeps_two_positions_but_only_one_match(): void
    {
        $current = $this->report('2026-10-24T23:00:00Z', 1, [1, 2, 3, 4]);
        $result = (new PreviousReadingPeriod)->compare($current, 1, 'Europe/Paris',
            fn ($criteria) => $this->report($criteria['date_from'], 1, [5, 6, 7]));

        self::assertSame('2026-10-23T23:00:00.000000Z', $result['from']);
        self::assertSame('2026-10-24T22:00:00.000000Z', $result['to']);
        self::assertSame(['5.000000000', '6.000000000', null, '7.000000000'], $result['previous']);
        self::assertSame(3, $result['matched']);
        self::assertSame('-3.666666667', $result['delta']);
    }

    public function test_days_are_weighted_by_reading_count_then_matched_equally_across_local_midnight(): void
    {
        foreach ([7, 30] as $days) {
            $current = $this->report('2026-02-02T12:00:00Z', $days, [[0, 3], 8, null, 7, 10]);
            $result = (new PreviousReadingPeriod)->compare($current, $days, 'Asia/Tokyo',
                fn ($criteria) => $this->report($criteria['date_from'], $days, [1, null, null, [4, 3], 6]));

            self::assertSame(['2.000000000', '8.500000000'], $result['current']);
            self::assertSame(['1.000000000', '4.500000000'], $result['previous']);
            self::assertSame(2, $result['matched']);
            self::assertSame('2.500000000', $result['delta']);
        }
    }

    public function test_full_month_keeps_missing_dates_and_returns_no_delta_without_a_pair(): void
    {
        $current = $this->report('2026-05-01T00:00:00Z', 30, [8, ...array_fill(0, 720, null)]);
        $result = (new PreviousReadingPeriod)->compare($current, 30, 'America/New_York',
            fn ($criteria) => $this->report($criteria['date_from'], 30, [null, 24 => 5]));

        self::assertCount(31, $result['current']);
        self::assertCount(31, $result['previous']);
        self::assertNull($result['previous'][0]);
        self::assertSame('5.000000000', $result['previous'][1]);
        self::assertSame(0, $result['matched']);
        self::assertNull($result['delta']);
    }

    public static function mismatches(): array
    {
        return [['sensor'], ['type'], ['unit']];
    }

    #[DataProvider('mismatches')]
    public function test_only_the_same_channel_type_and_unit_can_be_compared(string $mismatch): void
    {
        $current = $this->report('2026-01-02T00:00:00Z', 1, [1]);
        $previous = $this->report('2026-01-01T00:00:00Z', 1, [2]);
        match ($mismatch) {
            'sensor' => $previous['sensor']->id = 'other',
            'type' => $previous['sensor']->measurementType->id = 'other',
            'unit' => $previous['sensor']->measurementType->unit = '°F',
        };

        try {
            (new PreviousReadingPeriod)->compare($current, 1, 'UTC', fn () => $previous);
            self::fail('An incompatible reading series was accepted.');
        } catch (ReportException $e) {
            self::assertSame('reports.errors.unitMismatch', $e->errorCode);
            self::assertSame(409, $e->status);
        }
    }

    public static function invalidWindows(): array
    {
        return [
            'skipped local hour' => ['2026-03-30T00:00:00.000000Z', 'Europe/Paris', 1, 'hour'],
            'invalid date' => ['2026-02-30T00:00:00.000000Z', 'UTC', 1, 'hour'],
            'invalid zone' => ['2026-03-30T00:00:00.000000Z', 'Invalid/Zone', 1, 'hour'],
            'unsupported range' => ['2026-03-30T00:00:00.000000Z', 'UTC', 8, 'hour'],
            'non-hourly data' => ['2026-03-30T00:00:00.000000Z', 'UTC', 1, 'day'],
        ];
    }

    #[DataProvider('invalidWindows')]
    public function test_invalid_parameters_do_not_fetch_the_previous_report(string $from, string $timezone, int $days, string $group): void
    {
        $current = $this->report('2026-03-30T00:00:00Z', 1, [1]);
        $current['window']['from'] = $from;
        $current['window']['groupBy'] = $group;
        $this->expectException(ReportException::class);
        $this->expectExceptionMessage('reports.validation.rangeInvalid');
        (new PreviousReadingPeriod)->compare($current, $days, $timezone, fn () => self::fail('Unexpected report fetch.'));
    }
}
