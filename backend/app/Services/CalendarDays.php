<?php

namespace App\Services;

use Carbon\CarbonImmutable;
use Illuminate\Database\Query\Builder;

final class CalendarDays
{
    // Use local midnights rather than fixed 24-hour intervals, including on SQLite without tzdata.
    public static function select(Builder $query, string $column, CarbonImmutable $day, CarbonImmutable $end): void
    {
        $timestamp = $query->getGrammar()->wrap($column);
        $cases = [];
        $bindings = [];
        while ($day < $end) {
            $next = $day->addDay()->startOfDay();
            $cases[] = "WHEN $timestamp < ? THEN ?";
            array_push($bindings, $next->utc()->format('Y-m-d H:i:s'), $day->toDateString());
            $day = $next;
        }
        $query->selectRaw('CASE '.implode(' ', $cases).' END AS day', $bindings);
    }
}
