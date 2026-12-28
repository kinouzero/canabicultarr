<?php

namespace App\Services;

use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Database\Query\Builder as QueryBuilder;
use Illuminate\Support\Facades\DB;

class CulturePlanning
{
    private function location(Builder $plants, array $filters): Builder
    {
        if (! ($id = $filters['location_id'] ?? null)) {
            return $plants;
        }

        return $plants->where(function ($query) use ($filters, $id) {
            match ($filters['location_kind']) {
                'site' => $query->where('site_id', $id)->orWhereHas('room', fn ($room) => $room->where('site_id', $id))
                    ->orWhereHas('zone.room', fn ($room) => $room->where('site_id', $id)),
                'room' => $query->where('room_id', $id)->orWhereHas('zone', fn ($zone) => $zone->where('room_id', $id)),
                'zone' => $query->where('zone_id', $id),
            };
        });
    }

    private function range(array $filters): ?array
    {
        if (! isset($filters['from'])) {
            return null;
        }
        $first = CarbonImmutable::parse($filters['from'], config('app.display_timezone') ?? $filters['timezone'] ?? 'UTC')->startOfDay();

        return [$first, $first->addDays((int) $filters['range_days'])->startOfDay()];
    }

    private function tasks(array $filters, CarbonImmutable $now, ?array $range): QueryBuilder
    {
        $plants = $this->location(Plant::query(), $filters);
        $active = (clone $plants)->whereNotIn('phase', ['planned', 'archived']);
        $kind = $filters['kind'] ?? 'all';
        $pgsql = DB::getDriverName() === 'pgsql';
        $eventId = $pgsql ? 'CAST(NULL AS UUID)' : 'NULL';
        $due = (clone $active)->whereNotNull('phase_due_at')
            ->selectRaw("plants.id, phase_due_at AS due_at, 'lifecycle' AS kind, $eventId AS event_id");
        if ($range) {
            $due->where('phase_due_at', '>=', $range[0]->utc())->where('phase_due_at', '<', $range[1]->utc());
        } else {
            $due->where('phase_due_at', '<=', $now->addDays((int) ($filters['days'] ?? 7)));
        }

        $completed = isset($filters['completed']) ? (bool) $filters['completed'] : null;
        $tasks = [];
        if ($completed !== true && in_array($kind, ['all', 'lifecycle'], true)) {
            $tasks[] = $due->toBase();
        }
        if ($completed !== true && in_array($kind, ['all', 'watering'], true) && (! $range || ($now >= $range[0] && $now < $range[1]))) {
            $dateCast = $pgsql ? 'CAST(? AS TIMESTAMPTZ)' : '?';
            $tasks[] = DB::query()->fromSub(app(PlantWateringSelection::class)->due($active, $now), 'needs_water')
                ->selectRaw("id, $dateCast AS due_at, 'watering' AS kind, $eventId AS event_id", [$now->format('Y-m-d H:i:s')]);
        }
        if ($range && $completed !== false) {
            $events = PlantEvent::query()
                ->whereNotIn('kind', ['created', 'updated', 'imported', 'trello_comment', 'container_changed'])
                ->where('occurred_at', '>=', $range[0]->utc())->where('occurred_at', '<', $range[1]->utc())
                ->where('occurred_at', '<=', $now->format('Y-m-d H:i:s.u'))
                ->selectRaw("plant_id AS id, occurred_at AS due_at, CASE WHEN kind = 'watered' THEN 'watering' WHEN kind = 'maintained' THEN 'maintenance' ELSE 'lifecycle' END AS kind, plant_events.id AS event_id");
            if (isset($filters['location_id'])) {
                $locationPath = 'snapshot->location->'.$filters['location_kind'].'->id';
                $events->where($locationPath, $filters['location_id']);
            }
            match ($kind) {
                'watering' => $events->where('kind', 'watered'),
                'maintenance' => $events->where('kind', 'maintained'),
                'lifecycle' => $events->whereNotIn('kind', ['watered', 'maintained']),
                default => null,
            };
            $tasks[] = $events->toBase();
        }

        $combined = array_shift($tasks) ?? $due->whereRaw('1 = 0')->toBase();
        foreach ($tasks as $task) {
            $combined->unionAll($task);
        }

        return DB::query()->fromSub($combined, 'tasks');
    }

    public function read(array $filters, User $actor): array
    {
        $now = CarbonImmutable::now('UTC')->startOfSecond();
        $range = $this->range($filters);
        $tasks = $this->tasks($filters, $now, $range);
        // Group the same filtered rows once instead of running a separate pagination count.
        $cells = $range && ($filters['include_calendar'] ?? false) ? $this->groupDays(clone $tasks, $range) : null;
        $total = $cells === null ? null : array_sum(array_column($cells, 'count'));
        $page = $tasks->orderBy('due_at')->orderBy('id')->orderBy('kind')->orderBy('event_id')
            ->paginate(CollectionPagination::size($filters), total: $total);
        $items = $page->getCollection();
        $pending = $items->whereNull('event_id');
        $records = Plant::whereKey($items->pluck('id')->unique())
            ->get(['id', 'name', 'strain_id', 'phase', 'site_id', 'room_id', 'zone_id', 'phase_due_at', 'phase_started_at', 'duration_snapshot'])
            ->keyBy('id');
        $records->whereNull('name')->load('strain:id,name');
        $records->only($pending->pluck('id')->all())->load(Plant::locationRelations());
        $showFertilizer = LifecycleDefinition::settings()->watering_default_mode === 'alternate';
        if ($showFertilizer) {
            $records->only($pending->where('kind', 'watering')->pluck('id')->all())->load('recentWaterings');
        }
        $events = PlantEvent::with('latestRevision')->whereKey($items->pluck('event_id')->filter())
            ->get(['id', 'kind', 'to_phase', 'snapshot'])->keyBy('id');

        $rows = $items->map(function ($row) use ($actor, $records, $events, $showFertilizer) {
            $plant = $records->get($row->id);
            $event = $events->get($row->event_id);
            if (! $plant || ($row->event_id && ! $event)) {
                return null;
            }
            $action = $event ? ($event->snapshot['lifecycle_action'] ?? null)
                : ($row->kind === 'lifecycle' ? LifecycleDefinition::nextAction($plant->phase) : null);

            $withProducts = null;
            if ($showFertilizer && $row->kind === 'watering') {
                $withProducts = $event ? ($event->currentValues()['watering']['with_products'] ?? null)
                    : PlantWatering::schedule($plant)['nextWithProducts'];
            }

            return [
                'id' => $plant->id, 'name' => $event->snapshot['name'] ?? $plant->displayName(), 'phase' => $plant->phase,
                'eventStage' => $event ? ['id' => $event->to_phase, 'name' => $event->snapshot['lifecycle_stage']['name'] ?? null] : null,
                'kind' => $row->kind, 'dueAt' => CarbonImmutable::parse($row->due_at, 'UTC')->toISOString(),
                'location' => $event ? ($event->snapshot['location'] ?? null) : $plant->locationDetails(),
                'eventId' => $event?->id, 'eventKind' => $event?->kind, 'withProducts' => $withProducts,
                'canManage' => ! $event && $actor->can('update', $plant),
                'action' => $action ? ['id' => $action['id'], 'name' => $action['name'], 'icon' => $action['icon']] : null,
            ];
        })->filter()->values();

        return ['data' => $rows, 'asOf' => $now->toISOString(), ...($cells === null ? [] : ['calendar' => $cells]), 'meta' => [
            'current_page' => $page->currentPage(), 'last_page' => $page->lastPage(),
            'per_page' => $page->perPage(), 'total' => $page->total(),
        ]];
    }

    public function calendar(array $filters): array
    {
        $now = CarbonImmutable::now('UTC')->startOfSecond();
        $range = $this->range($filters);

        return $this->groupDays($this->tasks($filters, $now, $range), $range);
    }

    private function groupDays(QueryBuilder $tasks, array $range): array
    {
        CalendarDays::select($tasks, 'due_at', ...$range);
        $tasks->selectRaw('kind, CASE WHEN event_id IS NULL THEN 0 ELSE 1 END AS completed');

        return DB::query()->fromSub($tasks, 'calendar_tasks')
            ->selectRaw('day, kind, completed, COUNT(*) AS count')
            ->groupBy('day', 'kind', 'completed')->orderBy('day')->orderBy('completed')->orderBy('kind')
            ->get()->map(fn ($row) => [
                'day' => $row->day, 'kind' => $row->kind, 'completed' => (bool) $row->completed, 'count' => (int) $row->count,
            ])->all();
    }
}
