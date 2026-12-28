<?php

namespace App\Services\Native;

use App\Models\User;
use App\Services\CulturePlanning;
use Carbon\CarbonImmutable;
use Carbon\CarbonInterface;

final class ServerDashboardPlanning
{
    public function __construct(private CulturePlanning $planning, private ServerLocations $locations, private ServerReminders $reminders) {}

    public function read(User $actor, string $screen, string $id, int $page): array
    {
        $today = CarbonImmutable::today(config('app.display_timezone') ?? 'UTC');
        $day = $today;
        if (preg_match('/(?:^|:)(\d{4}-\d{2}-\d{2})$/D', $id, $match)) {
            abort_if($screen === 'serverPlanningUpcoming' || str_starts_with($id, ':'), 422);
            $id = substr($id, 0, -strlen($match[0]));
            [$year, $month, $date] = array_map('intval', explode('-', $match[1]));
            abort_unless(checkdate($month, $date, $year), 422);
            $day = $today->setDate($year, $month, $date)->startOfDay();
            abort_if($day->toDateString() !== $match[1], 422);
        }
        $place = $id !== '' ? $this->locations->resolve($id) : null;
        abort_if($place && ! $actor->can('view', $place), 403);
        $criteria = $place ? ['location_kind' => $place->kind(), 'location_id' => $place->id] : [];
        $prefix = $place ? $id.':' : '';
        $rows = [];
        $subject = $place->name ?? '';
        if ($screen === 'serverPlanningUpcoming') {
            if ($page === 1) {
                $rows[] = ['screen' => 'serverPlanningWeek', 'id' => $id];
            }

            $personal = $this->reminders->planning($actor, $place, null, $today->addDays(7)->toDateString(), $page);

            return $this->tasks($actor, $criteria + ['days' => 7], $page, $subject, $rows, $personal);
        }

        $start = match ($screen) {
            'serverPlanningWeek' => $day->startOfWeek(CarbonInterface::MONDAY),
            'serverPlanningMonth' => $day->startOfMonth(),
            default => $day,
        };
        $days = match ($screen) {
            'serverPlanningWeek' => 7,
            'serverPlanningMonth' => $start->daysInMonth,
            default => 1,
        };
        $criteria += ['from' => $start->toDateString(), 'range_days' => $days];
        $end = $start->addDays($days - 1);
        // Keep both SQL boundaries and all four-digit day links representable.
        abort_if($start->utc()->year < 1 || $end->year > 9999, 422);
        $subject = ($subject !== '' ? $subject.' · ' : '').$start->toDateString();
        if ($days > 1) {
            $subject .= ' – '.$end->toDateString();
        }
        if ($page === 1) {
            $previous = $days > 7 ? $start->subMonth() : $start->subDays($days);
            foreach (['serverPreviousPeriod' => $previous, 'serverNextPeriod' => $end->addDay()] as $label => $target) {
                if ($target->year >= 1 && $target->year <= 9999) {
                    $rows[] = ['screen' => $screen, 'id' => $prefix.$target->toDateString(), 'label' => $label];
                }
            }
            if (! $day->isSameDay($today)) {
                $rows[] = ['screen' => 'serverPlanningDay', 'id' => $id, 'label' => 'serverToday'];
            }
            foreach (['serverPlanningWeek', 'serverPlanningMonth'] as $other) {
                if ($screen !== $other) {
                    $rows[] = ['screen' => $other, 'id' => $prefix.$day->toDateString()];
                }
            }
            $rows[] = ['screen' => 'serverPlanningUpcoming', 'id' => $id];
        }
        if ($days === 1) {
            $personal = $this->reminders->planning($actor, $place, $criteria['from'], $end->toDateString(), $page);

            return $this->tasks($actor, $criteria, $page, $subject, $rows, $personal);
        }

        $counts = $this->reminders->counts($actor, $place, $criteria['from'], $end->toDateString());
        $cells = collect($this->planning->calendar($criteria))->groupBy('day');
        for ($cursor = $start; $cursor <= $end; $cursor = $cursor->addDay()->startOfDay()) {
            $date = $cursor->toDateString();
            $events = $cells->get($date, collect());
            $total = $events->sum('count') + (int) ($counts[$date]->total ?? 0);
            $done = $events->where('completed', true)->sum('count') + (int) ($counts[$date]->done ?? 0);
            $rows[] = ['screen' => 'serverPlanningDay', 'id' => $prefix.$date, 'name' => $date,
                'label' => $total ? 'serverDayProgress' : 'serverNoTasks',
                'detail' => $total ? $done.' / '.$total : '',
                'badge' => $cursor->isSameDay($today) ? 'serverToday' : '',
                'warning' => $cursor < $today && $done < $total];
        }

        return compact('subject', 'rows');
    }

    private function tasks(User $actor, array $criteria, int $page, string $subject, array $rows, array $personal): array
    {
        $result = $this->planning->read($criteria + ['page' => $page, 'per_page' => 20], $actor);
        $now = CarbonImmutable::parse($result['asOf']);
        foreach ($result['data'] as $task) {
            $due = CarbonImmutable::parse($task['dueAt']);
            $done = $task['eventId'] !== null;
            $pending = ! $done && $due <= $now;
            $badge = match (true) {
                $done => 'serverCompleted',
                $due < $now => 'serverOverdue',
                $pending => 'serverDue',
                default => 'serverUpcoming',
            };
            $location = $task['location'];
            $label = match ($task['kind']) {
                'watering' => match ($task['withProducts']) {
                    true => 'serverWaterFertilized',
                    false => 'serverWaterPlain',
                    default => 'watering',
                },
                'maintenance' => 'maintenance',
                default => $task['action'] ? ServerPlantCare::actionLabel($task['action']) : 'serverLifecycle',
            };
            $rows[] = ['screen' => 'serverPlant', 'id' => $task['id'], 'label' => $label, 'name' => $task['name'],
                'detail' => implode(' · ', array_filter([$task['action']['name'] ?? $task['eventStage']['name'] ?? null,
                    $location['site']['name'] ?? null, $location['room']['name'] ?? null, $location['zone']['name'] ?? null], filled(...))),
                'at' => $due->getTimestampMs(), 'badge' => $badge, 'warning' => $pending];
        }
        array_push($rows, ...$personal['rows']);
        if ($page === 1 && ! $result['meta']['total'] && ! $personal['rows']) {
            $rows[] = ['label' => 'serverNoTasks'];
        }

        return ['rows' => $rows, 'subject' => $subject, 'hasNext' => $personal['hasNext'] || $result['meta']['current_page'] < $result['meta']['last_page']];
    }
}
