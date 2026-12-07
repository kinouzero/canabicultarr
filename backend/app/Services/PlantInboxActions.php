<?php

namespace App\Services;

use App\Models\Plant;
use App\Models\User;
use Carbon\CarbonImmutable;

class PlantInboxActions
{
    private const PAGE_SIZE = 20;

    public function __construct(
        private LocationAccess $access,
        private PlantDashboardSummary $dashboard,
        private PlantWateringSelection $watering,
    ) {}

    public function feed(User $actor, CarbonImmutable $now, int $page, bool $summary): array
    {
        return $this->access->run($actor, function () use ($now, $page, $summary) {
            $query = Plant::whereNotIn('phase', ['planned', 'archived']);
            $this->dashboard->filterDue($query, $now);
            $total = $query->count();
            $lastPage = max(1, (int) ceil($total / self::PAGE_SIZE));
            $page = min($page, $lastPage);
            $result = ['total' => $total, 'page' => $page, 'lastPage' => $lastPage, 'items' => []];
            if ($summary || $total === 0) {
                return $result;
            }

            $plants = $query->with(['strain:id,name', ...Plant::locationRelations()])
                ->orderBy('name_key')->orderBy('id')->forPage($page, self::PAGE_SIZE)->get();
            $wateringIds = $this->watering->due(Plant::whereKey($plants->modelKeys()), $now)->pluck('id')->flip();
            $asOf = $now->startOfSecond();
            $result['items'] = $plants->map(function (Plant $plant) use ($wateringIds, $asOf) {
                $dueAt = $plant->phase_due_at?->lessThanOrEqualTo($asOf) ? $plant->phase_due_at : null;
                $action = $dueAt ? LifecycleDefinition::nextAction($plant->phase) : null;

                return [
                    'id' => $plant->id,
                    'name' => $plant->displayName(),
                    'location' => $plant->locationDetails(),
                    'wateringDue' => $wateringIds->has($plant->id),
                    'lifecycle' => $dueAt ? ['dueAt' => $dueAt->toISOString(), 'action' => $action ? [
                        'id' => $action['id'], 'name' => $action['name'], 'icon' => $action['icon'],
                    ] : null] : null,
                ];
            })->all();

            return $result;
        });
    }
}
