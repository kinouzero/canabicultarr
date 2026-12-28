<?php

namespace App\Services\Native;

use App\Models\EventEntry;
use App\Models\Location;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Site;
use App\Models\User;
use App\Models\Zone;
use App\Services\LocationAccess;
use App\Services\LocationAdministration;
use App\Services\LocationRecords;
use App\Services\PlantDashboardSummary;
use Illuminate\Database\Eloquent\Builder;

final class ServerDashboard
{
    public const SCREENS = [
        'serverDashboard', 'serverDashboardGroup', 'serverDashboardPlants',
        'serverPlanningUpcoming', 'serverPlanningDay', 'serverPlanningWeek', 'serverPlanningMonth',
        'serverOverviewWeek', 'serverOverviewMonth',
        'serverJournal', 'serverJournalFilters', 'serverJournalEvent',
    ];

    public function __construct(
        private LocationAccess $access,
        private ServerLocations $locations,
        private LocationAdministration $places,
        private ServerPlants $plants,
        private PlantDashboardSummary $summary,
    ) {}

    private static function allowed(User $actor): bool
    {
        return $actor->can('dashboard.view') && $actor->can('viewAny', Plant::class) && $actor->can('viewAny', Site::class);
    }

    public static function links(User $actor): array
    {
        $rows = [];
        if (self::allowed($actor)) {
            $rows[] = ['screen' => 'serverDashboard'];
        }
        if ($actor->can('viewAny', EventEntry::class)) {
            $rows[] = ['screen' => 'serverJournal'];
        }

        return $rows;
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_if($values !== null || $id !== strtolower($id) || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        abort_if($search !== '' && ! in_array($screen, ['serverDashboard', 'serverDashboardPlants', 'serverJournal'], true), 422);
        abort_if($page > 1 && in_array($screen, ['serverPlanningWeek', 'serverPlanningMonth', 'serverJournalFilters', 'serverJournalEvent'], true), 422);
        $criteria = ['page' => $page, 'per_page' => 20, 'search' => trim($search)];

        return $this->access->run($actor, function () use ($actor, $screen, $id, $criteria) {
            if (str_starts_with($screen, 'serverJournal')) {
                abort_unless($actor->can('viewAny', EventEntry::class), 403);

                return app(ServerDashboardJournal::class)->read($actor, $screen, $id, $criteria);
            }
            abort_unless(self::allowed($actor), 403);

            return match ($screen) {
                'serverDashboard' => $this->sites($id, $criteria),
                'serverDashboardGroup' => $this->group($actor, $this->locations->resolve($id), $criteria['page']),
                'serverDashboardPlants' => $this->filtered($actor, $id, $criteria),
                'serverOverviewWeek', 'serverOverviewMonth' => app(ServerDashboardOverview::class)->read($actor,
                    $id === '' ? null : $this->locations->resolve($id, 'site'), $screen === 'serverOverviewWeek' ? 7 : 30, $criteria['page']),
                default => app(ServerDashboardPlanning::class)->read($actor, $screen, $id, $criteria['page']),
            };
        });
    }

    private function sites(string $id, array $criteria): array
    {
        abort_if($id !== '', 422);
        $rows = $criteria['page'] === 1 ? [['screen' => 'serverPlanningWeek'], ['screen' => 'serverOverviewWeek']] : [];
        $sites = $this->places->search(Site::query(), $criteria);

        return ['rows' => [...$rows, ...self::groups($sites)], 'hasNext' => $sites->hasMorePages(), 'searchable' => true];
    }

    private static function groups(iterable $places): array
    {
        $rows = [];
        foreach ($places as $place) {
            $rows[] = ['screen' => 'serverDashboardGroup', 'id' => $place->kind().':'.$place->id,
                'label' => 'server'.ucfirst($place->kind()), 'name' => $place->name, 'detail' => $place->code ?? ''];
        }

        return $rows;
    }

    public static function counts(string $id, array $counts, ?string $selected = null): array
    {
        $rows = [];
        foreach (['active', 'planned', 'due'] as $status) {
            $rows[] = ['label' => 'serverDashboard'.ucfirst($status), 'name' => (string) $counts[$status],
                'badge' => $status === $selected ? 'serverCurrentFilter' : '',
                'warning' => $status === 'due' && $counts[$status] > 0,
                'screen' => 'serverDashboardPlants', 'id' => ($id === '' ? '' : $id.':').$status];
        }

        return $rows;
    }

    private function group(User $actor, Location $place, int $page): array
    {
        abort_unless($actor->can('view', $place), 403);
        $key = $place->kind().':'.$place->id;
        $children = match (true) {
            $place instanceof Site => Room::where('site_id', $place->id),
            $place instanceof Room => Zone::where('room_id', $place->id),
            default => null,
        };
        abort_if(! $children && $page !== 1, 422);
        $groups = $children ? $this->places->search($children, ['page' => $page, 'per_page' => 10]) : null;
        $rows = [];
        $showDirect = $page === 1 && $this->access->record($actor, $place);
        $display = $showDirect ? ServerAccount::dashboardPreferences($actor) : null;
        if ($page === 1) {
            $summary = $this->summary->apply(self::records($place), true, false);
            $rows = [
                ...self::counts($key, ['active' => $summary['plants'], ...$summary], $display['status'] ?? null),
                ['label' => 'serverStrains', 'name' => (string) $summary['strains']],
                ['screen' => 'serverPlantList', 'id' => $key],
                ['screen' => 'serverPlanningWeek', 'id' => $key],
            ];
            if ($place instanceof Site) {
                $rows[] = ['screen' => 'serverOverviewWeek', 'id' => $key];
            }
            if ($actor->can('viewAny', EventEntry::class)) {
                $rows[] = ['screen' => 'serverJournal', 'id' => $key];
            }
            if ($actor->can('create', Plant::class)) {
                $rows[] = ['screen' => 'serverPlants', 'label' => 'serverDashboardBatch', 'id' => $key];
            }
            if ($showDirect) {
                $rows[] = ['screen' => 'serverLocation', 'id' => $key];
                $links = ServerLocationChannels::links($actor, $place);
                array_push($rows, ...$links);
                if ($links && $display['channels'] === 'true') {
                    $channels = app(ServerLocationChannels::class)->handle($actor, 'serverLocationChannels', $key, 1, '', null);
                    $readings = collect($channels['rows'])->where('screen', 'serverChannel')->take(5);
                    array_push($rows, ...$readings->values()->all());
                }
            }
        }
        array_push($rows, ...self::groups($groups ?? []));
        if ($showDirect) {
            // Descendant cards live in their own group. The counters above cover the entire subtree.
            $direct = Plant::where($place->kind().'_id', $place->id)->where('phase', '!=', 'archived');
            $this->selectStatus($direct, $display['status']);
            $preview = $this->plants->plantRows($actor, $direct, ['search' => '', 'page' => 1], $place->name, gallery: true);
            if ($preview['rows']) {
                $rows[] = ['label' => match ($display['status']) {
                    'planned' => 'serverDashboardDirectPlanned',
                    'due' => 'serverDashboardDirectDue',
                    default => 'serverDashboardDirect',
                }];
                array_push($rows, ...$preview['rows']);
                if ($preview['hasNext']) {
                    $rows[] = ['screen' => 'serverDashboardPlants', 'id' => $key.':direct:'.$display['status'], 'label' => 'serverViewAll'];
                }
            }
        }

        return ['subject' => $place->name, 'rows' => $rows, 'hasNext' => $groups?->hasMorePages() ?? false];
    }

    private static function records(?Location $place): Builder
    {
        return (new LocationRecords($place))->plants()->where('phase', '!=', 'archived');
    }

    private function selectStatus(Builder $query, string $status): void
    {
        match ($status) {
            'active' => $query->whereNotIn('phase', Plant::INACTIVE_PHASES),
            'planned' => $query->where('phase', 'planned'),
            'due' => $this->summary->filterDue($query, now()->toImmutable()),
            default => abort(422),
        };
    }

    private function filtered(User $actor, string $id, array $criteria): array
    {
        $parts = explode(':', $id);
        $status = array_pop($parts);
        $direct = count($parts) === 3 && end($parts) === 'direct';
        if ($direct) {
            array_pop($parts);
        }
        $place = $parts ? $this->locations->resolve(implode(':', $parts)) : null;
        abort_if($place && ! $actor->can('view', $place), 403);
        abort_if($direct && ! $this->access->record($actor, $place), 403);
        $query = $direct ? Plant::where($place->kind().'_id', $place->id)->where('phase', '!=', 'archived') : self::records($place);
        $this->selectStatus($query, $status);
        $list = $this->plants->plantRows($actor, $query, $criteria, $place->name ?? '');
        array_unshift($list['rows'], ['label' => 'serverDashboard'.ucfirst($status)]);

        return $list;
    }
}
