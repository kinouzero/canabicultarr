<?php

namespace App\Services\Native;

use App\Exceptions\ReportException;
use Closure;
use DateInvalidTimeZoneException;
use DateTimeImmutable;
use DateTimeZone;

final class PreviousReadingPeriod
{
    private const UTC = 'Y-m-d\TH:i:s.u\Z';

    /**
     * @param  Closure(array): array  $fetch
     * @return array{current: list<?string>, previous: list<?string>, delta: ?string, matched: int, from: string, to: string}
     */
    public function compare(array $current, int $days, string $timezone, Closure $fetch): array
    {
        $window = $current['window'];
        $start = self::instant($window['from']);
        $end = self::instant($window['to']);
        if (! in_array($days, [1, 7, 30], true) || $start >= $end || $end > $start->modify('+31 days')
            || $end > self::instant($window['asOf'])) {
            throw new ReportException('reports.validation.rangeInvalid');
        }

        try {
            $zone = new DateTimeZone($timezone);
        } catch (DateInvalidTimeZoneException) {
            throw new ReportException('reports.validation.rangeInvalid');
        }
        $from = self::previous($start, $zone, $days);
        $to = self::previous($end, $zone, $days);
        // SensorReporting includes both endpoints. Keep the shared instant only in the current report.
        if ($to >= $start) {
            $to = $start->modify('-1 microsecond');
        }
        if ($from >= $to || $to > $from->modify('+31 days')) {
            throw new ReportException('reports.validation.rangeInvalid');
        }

        $daily = $days > 1;
        $slots = self::slots($current, $zone, $daily, 0);
        if (count($slots) > ($daily ? 32 : 25)) {
            throw new ReportException('reports.validation.rangeInvalid');
        }
        $previous = $fetch([
            'date_from' => $from->format(self::UTC),
            'date_to' => $to->format(self::UTC),
            'group_by' => 'hour',
            'as_of' => $window['asOf'],
        ]);
        $sensor = $current['sensor'];
        $baseline = $previous['sensor'];
        if ($sensor->id !== $baseline->id || $sensor->measurementType->id !== $baseline->measurementType->id
            || $sensor->measurementType->unit !== $baseline->measurementType->unit) {
            throw new ReportException('reports.errors.unitMismatch', 409);
        }

        $prior = self::slots($previous, $zone, $daily, $days);
        $aligned = [];
        $sum = '0';
        $matched = 0;
        foreach ($slots as $key => $value) {
            $match = $prior[$key] ?? null;
            $aligned[] = $match;
            if ($value !== null && $match !== null) {
                $sum = bcadd($sum, bcsub($value, $match, 9), 9);
                $matched++;
            }
        }

        return [
            'current' => array_values($slots), 'previous' => $aligned,
            'delta' => self::mean($sum, $matched), 'matched' => $matched,
            'from' => $from->format(self::UTC), 'to' => $to->format(self::UTC),
        ];
    }

    private static function instant(string $value): DateTimeImmutable
    {
        $at = DateTimeImmutable::createFromFormat(str_contains($value, '.') ? '!Y-m-d\TH:i:s.uP' : '!Y-m-d\TH:i:sP', $value);
        if (! $at || DateTimeImmutable::getLastErrors() || $at->getOffset() !== 0) {
            throw new ReportException('reports.validation.rangeInvalid');
        }

        return $at;
    }

    private static function previous(DateTimeImmutable $at, DateTimeZone $zone, int $days): DateTimeImmutable
    {
        // Subtract calendar days on a neutral clock before resolving the target wall time.
        $clock = $at->modify($zone->getOffset($at).' seconds')->modify("-{$days} days")->format('Y-m-d H:i:s.u');
        $local = new DateTimeImmutable($clock, $zone);
        if ($local->format('Y-m-d H:i:s.u') !== $clock) {
            throw new ReportException('reports.validation.rangeInvalid');
        }

        return $local->setTimezone(new DateTimeZone('UTC'));
    }

    /** @return array<string, ?string> */
    private static function slots(array $report, DateTimeZone $zone, bool $daily, int $shift): array
    {
        if ($report['window']['groupBy'] !== 'hour' || count($report['buckets']) > 745) {
            throw new ReportException('reports.validation.rangeInvalid');
        }

        $slots = [];
        foreach ($report['buckets'] as $bucket) {
            $at = self::instant($bucket['startAt']);
            $key = gmdate($daily ? 'Y-m-d' : 'Y-m-d H', $at->getTimestamp() + $zone->getOffset($at) + $shift * 86400);
            // The second occurrence of a repeated local hour must never reuse the first match.
            if (! $daily && isset($slots[$key])) {
                $key .= '#2';
            }
            $slots[$key] ??= ['sum' => '0', 'count' => 0];
            if ($bucket['count'] > 0 && $bucket['mean'] !== null) {
                $weighted = bcmul($bucket['mean'], (string) $bucket['count'], 9);
                $slots[$key]['sum'] = bcadd($slots[$key]['sum'], $weighted, 9);
                $slots[$key]['count'] += $bucket['count'];
            }
        }

        return array_map(static fn ($slot) => self::mean($slot['sum'], $slot['count']), $slots);
    }

    private static function mean(string $sum, int $count): ?string
    {
        return $count ? bcround(bcdiv($sum, (string) $count, 10), 9) : null;
    }
}
