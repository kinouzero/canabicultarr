<?php

namespace App\Services;

use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Site;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\Gate;

class CultureOverview
{
    private function authorize(User $actor): void
    {
        $current = User::find($actor->id);
        if (! $current || ! $current->is_active || $current->session_version !== $actor->session_version) {
            throw new AuthenticationException;
        }
        Gate::forUser($current)->authorize('dashboard.view');
    }

    public function read(User $actor, array $filters): array
    {
        $this->authorize($actor);

        return app(LocationAccess::class)->run($actor, function () use ($actor, $filters) {
            $now = CarbonImmutable::now('UTC');
            $days = $filters['days'] ?? 7;
            $query = Plant::query();
            if (! empty($filters['site_id'])) {
                $site = Site::findOrFail($filters['site_id']);
                $query->where(fn ($q) => $q->where('site_id', $site->id)->orWhereHas('room', fn ($r) => $r->where('site_id', $site->id))->orWhereHas('zone.room', fn ($r) => $r->where('site_id', $site->id)));
            }
            $counts = ['total' => 0, 'active' => 0, 'planned' => 0, 'archived' => 0, 'wateringDue' => 0, 'lifecycleDue' => 0, 'due' => 0, 'harvested' => 0, 'harvestWeightGrams' => '0.00'];
            $phases = array_fill_keys(LifecycleDefinition::ids(), 0);
            $locations = [];
            $watering = app(PlantWateringSelection::class)->due($query, $now);
            $groups = (clone $query)->leftJoinSub($watering, 'watering', 'watering.id', '=', 'plants.id')
                ->select('phase', 'site_id', 'room_id', 'zone_id')
                ->selectRaw('COUNT(*) AS plant_count, COUNT(watering.id) AS watering_due')
                ->selectRaw('COUNT(CASE WHEN phase_due_at <= ? THEN 1 END) AS lifecycle_due', [$now])
                ->selectRaw('COUNT(CASE WHEN phase_due_at <= ? OR watering.id IS NOT NULL THEN 1 END) AS due', [$now])
                ->groupBy('phase', 'site_id', 'room_id', 'zone_id')
                ->with(Plant::locationRelations())->get();
            foreach ($groups as $group) {
                $size = (int) $group->plant_count;
                $counts['total'] += $size;
                $phases[$group->phase] = ($phases[$group->phase] ?? 0) + $size;
                if ($group->phase !== 'planned' && in_array($group->phase, Plant::INACTIVE_PHASES, true)) {
                    continue;
                }
                $location = $group->locationDetails();
                $key = $location ? $location['type'].':'.$location['id'] : 'unassigned';
                $locations[$key] ??= ['key' => $key, 'location' => $location, 'active' => 0, 'planned' => 0, 'due' => 0];
                if ($group->phase === 'planned') {
                    $locations[$key]['planned'] += $size;

                    continue;
                }
                $locations[$key]['active'] += $size;
                $locations[$key]['due'] += (int) $group->due;
                $counts['active'] += $size;
                $counts['wateringDue'] += (int) $group->watering_due;
                $counts['lifecycleDue'] += (int) $group->lifecycle_due;
                $counts['due'] += (int) $group->due;
            }

            $counts['planned'] = $phases['planned'];
            $counts['archived'] = $phases['archived'];

            // Sum hundredths as integers so SQLite's floating-point SUM cannot lose a cent.
            $strains = (clone $query)->select('strain_id')->with('strain:id,name')
                ->selectRaw('COUNT(CASE WHEN phase NOT IN (?, ?, ?) THEN 1 END) AS active', Plant::INACTIVE_PHASES)
                ->selectRaw('COUNT(harvest_weight_grams) AS harvested, SUM(CAST(ROUND(harvest_weight_grams * 100) AS BIGINT)) AS hundredths')
                ->groupBy('strain_id')->orderByDesc('active')->orderBy('strain_id')->get()
                ->map(function ($group) use (&$counts) {
                    $weight = bcdiv((string) ($group->hundredths ?? 0), '100', 2);
                    $counts['harvested'] += (int) $group->harvested;
                    $counts['harvestWeightGrams'] = bcadd($counts['harvestWeightGrams'], $weight, 2);

                    return ['id' => $group->strain_id, 'name' => $group->strain->name, 'active' => (int) $group->active,
                        'harvestWeightGrams' => $weight, 'harvested' => (int) $group->harvested];
                });

            $upcoming = (clone $query)->whereNotIn('phase', ['planned', 'archived'])
                ->where('phase_due_at', '<=', $now->addDays(7))->orderBy('phase_due_at')->orderBy('id')->limit(12)
                ->with([...Plant::locationRelations(), 'strain:id,name'])
                ->get(['id', 'name', 'strain_id', 'site_id', 'room_id', 'zone_id', 'phase', 'phase_due_at'])
                ->map(fn (Plant $plant) => ['id' => $plant->id, 'name' => $plant->displayName(), 'phase' => $plant->phase,
                    'dueAt' => $plant->phase_due_at->toISOString(), 'location' => $plant->locationDetails()]);

            $activity = $this->activity(clone $query, $now, $days, $filters['timezone'] ?? config('app.display_timezone') ?? 'UTC');
            $this->authorize($actor);

            return ['generatedAt' => $now->toISOString(), 'days' => $days, 'plants' => [...$counts, 'byPhase' => $phases],
                'locations' => collect($locations)->sortByDesc('active')->values()->all(),
                'strains' => $strains->all(), 'upcoming' => $upcoming->all(), 'activity' => $activity];
        });
    }

    private function activity(Builder $query, CarbonImmutable $now, int $days, string $timezone): array
    {
        $today = $now->setTimezone($timezone)->startOfDay();
        $from = $today->subDays($days - 1)->startOfDay();
        $events = PlantEvent::whereIn('plant_id', $query->select('plants.id'))
            ->whereBetween('occurred_at', [$from->utc(), $now])->whereNotIn('kind', ['created', 'updated', 'container_changed'])->toBase();
        CalendarDays::select($events, 'occurred_at', $from, $today->addDay()->startOfDay());
        $events = $events
            ->selectRaw('COUNT(CASE WHEN kind = ? THEN 1 END) AS waterings', ['watered'])
            ->selectRaw('COUNT(CASE WHEN kind = ? THEN 1 END) AS maintenance', ['maintained'])
            ->selectRaw('COUNT(CASE WHEN kind NOT IN (?, ?) THEN 1 END) AS transitions', ['watered', 'maintained'])
            ->groupBy('day')->get()->keyBy('day');
        $activity = [];
        for ($cursor = $from; $cursor <= $today; $cursor = $cursor->addDay()->startOfDay()) {
            $key = $cursor->toDateString();
            $row = $events->get($key);
            $activity[] = ['day' => $key, 'waterings' => (int) ($row->waterings ?? 0),
                'maintenance' => (int) ($row->maintenance ?? 0), 'transitions' => (int) ($row->transitions ?? 0)];
        }

        return $activity;
    }
}
