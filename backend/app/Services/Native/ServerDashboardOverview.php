<?php

namespace App\Services\Native;

use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\CultureOverview;
use Carbon\CarbonImmutable;
use Generator;

final class ServerDashboardOverview
{
    // Reserve room on page one for totals and up to twelve upcoming transitions.
    private const BREAKDOWN_SIZE = 15;

    public function __construct(private CultureOverview $overview) {}

    public function read(User $actor, ?Site $site, int $days, int $page): array
    {
        abort_if($site && ! $actor->can('view', $site), 403);
        $id = $site ? 'site:'.$site->id : '';
        $report = $this->overview->read($actor, ['site_id' => $site?->id, 'days' => $days]);
        $counts = $report['plants'];
        $subject = ($site ? $site->name.' · ' : '').$report['activity'][0]['day'].' – '.$report['activity'][$days - 1]['day'];
        $rows = [];
        if ($page === 1) {
            $rows[] = ['screen' => $days === 7 ? 'serverOverviewMonth' : 'serverOverviewWeek', 'id' => $id];
            $rows[] = ['screen' => 'serverPlantList', 'id' => $id, 'label' => 'serverPlantTotal', 'name' => (string) $counts['total']];
            array_push($rows, ...ServerDashboard::counts($id, $counts));
            foreach (['wateringDue' => 'serverWateringDue', 'lifecycleDue' => 'serverLifecycleDue',
                'harvested' => 'serverHarvested', 'harvestWeightGrams' => 'harvestWeightGrams'] as $key => $label) {
                $rows[] = ['label' => $label, 'name' => (string) $counts[$key]];
            }
            foreach (['waterings' => 'serverWateringCount', 'maintenance' => 'serverMaintenanceCount',
                'transitions' => 'serverTransitionCount'] as $key => $label) {
                $rows[] = ['label' => $label, 'name' => (string) array_sum(array_column($report['activity'], $key))];
            }
            $rows[] = ['screen' => 'serverPlanningUpcoming', 'id' => $id];
            $now = CarbonImmutable::parse($report['generatedAt']);
            foreach ($report['upcoming'] as $task) {
                $date = CarbonImmutable::parse($task['dueAt']);
                $rows[] = ['screen' => 'serverPlant', 'id' => $task['id'], 'name' => $task['name'],
                    'at' => $date->getTimestampMs(), 'label' => 'stageDue', 'warning' => $date <= $now];
            }
        }

        // Slice the report before building the native rows. Never hydrate each group separately.
        $skip = ($page - 1) * self::BREAKDOWN_SIZE;
        $hasNext = false;
        foreach ($this->breakdown($actor, $report) as $index => $row) {
            if ($index >= $skip + self::BREAKDOWN_SIZE) {
                $hasNext = true;
                break;
            }
            if ($index >= $skip) {
                $rows[] = $row;
            }
        }

        return compact('subject', 'rows', 'hasNext');
    }

    private function breakdown(User $actor, array $report): Generator
    {
        foreach ($report['plants']['byPhase'] as $phase => $total) {
            if (! $total) {
                continue;
            }
            $stage = ServerPlants::stage($phase);
            yield isset($stage['label'])
                ? $stage + ['name' => (string) $total]
                : $stage + ['label' => 'serverStage', 'detail' => (string) $total];
        }
        // The aggregate query does not guarantee tie order between requests.
        $groups = collect($report['locations'])->sortBy([['active', 'desc'], ['key', 'asc']]);
        foreach ($groups as $group) {
            if ($location = $group['location']) {
                yield ['screen' => 'serverDashboardGroup', 'id' => $group['key'], 'label' => 'server'.ucfirst($location['type']),
                    'name' => $location[$location['type']]['name'], 'detail' => (string) $group['active'], 'badge' => 'serverDashboardActive'];
            }
        }
        if ($actor->can('viewAny', Strain::class)) {
            foreach ($report['strains'] as $strain) {
                yield ['screen' => 'serverStrain', 'id' => $strain['id'], 'label' => 'strain',
                    'name' => $strain['name'], 'detail' => (string) $strain['active'], 'badge' => 'serverDashboardActive'];
            }
        }
    }
}
