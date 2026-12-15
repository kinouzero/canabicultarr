<?php

namespace App\Services;

use App\Models\Plant;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\DB;

class PlantInboxActions
{
    private const PAGE_SIZE = 20;

    public function __construct(
        private LocationAccess $access,
        private PlantDashboardSummary $dashboard,
        private PlantWateringNeeds $watering,
    ) {}

    private function pending(CarbonImmutable $now): Builder
    {
        $query = Plant::whereNotIn('phase', ['planned', 'archived']);
        $this->dashboard->filterDue($query, $now);

        return $query;
    }

    public function snooze(User $actor, string $plantId, int $version): void
    {
        $this->access->run($actor, function () use ($actor, $plantId, $version) {
            $now = CarbonImmutable::now('UTC');
            $plant = $this->pending($now)->whereKey($plantId)->where('version', $version)->firstOrFail();
            DB::table('plant_reminder_snoozes')->where('user_id', $actor->id)->where('until', '<=', $now)->delete();
            DB::table('plant_reminder_snoozes')->upsert([
                'user_id' => $actor->id, 'plant_id' => $plant->id,
                'plant_version' => $plant->version, 'until' => $now->addHour(),
            ], ['user_id', 'plant_id'], ['plant_version', 'until']);
        });
    }

    public function feed(User $actor, CarbonImmutable $now, int $page, bool $summary, ?string $group): array
    {
        return $this->access->run($actor, function () use ($actor, $now, $page, $summary, $group) {
            $query = $this->pending($now)->whereNotExists(fn ($snoozes) => $snoozes
                ->selectRaw('1')->from('plant_reminder_snoozes')
                ->where('user_id', $actor->id)->where('until', '>', $now)
                ->whereColumn('plant_id', 'plants.id')->whereColumn('plant_version', 'plants.version'));
            $total = $query->count();
            $lastPage = max(1, (int) ceil($total / self::PAGE_SIZE));
            $page = min($page, $lastPage);
            $result = ['total' => $total, 'page' => $page, 'offset' => ($page - 1) * self::PAGE_SIZE, 'lastPage' => $lastPage, 'items' => []];
            if ($summary || $total === 0) {
                return $result;
            }

            if ($group === 'location') {
                $query->orderBy('site_id')->orderBy('room_id')->orderBy('zone_id');
            } elseif ($group === 'urgency') {
                // A moisture reminder has no reliable start time. Only rank overdue stage dates.
                $query->orderByRaw('CASE WHEN phase_due_at <= ? THEN phase_due_at END ASC NULLS LAST', [$now->startOfSecond()]);
            }
            $plants = $query->with(['strain:id,name', ...Plant::locationRelations()])
                ->orderBy('name_key')->orderBy('id')->forPage($page, self::PAGE_SIZE)->get();
            $this->access->prepare($actor, $plants);
            $this->watering->prepare($plants);
            $asOf = $now->startOfSecond();
            $result['items'] = $plants->map(function (Plant $plant) use ($actor, $asOf) {
                $dueAt = $plant->phase_due_at?->lessThanOrEqualTo($asOf) ? $plant->phase_due_at : null;
                $action = $dueAt ? LifecycleDefinition::nextAction($plant->phase) : null;
                $watering = $this->watering->state($plant);

                return [
                    'id' => $plant->id,
                    'name' => $plant->displayName(),
                    'version' => $plant->version,
                    'canManage' => $actor->can('update', $plant),
                    'location' => $plant->locationDetails(),
                    'wateringDue' => $watering['needed'],
                    'wateringReason' => match ($watering['reason']) {
                        'moisture' => ['type' => 'moisture', 'threshold' => $watering['moistureThreshold'], ...$watering['measurement']],
                        'elapsed' => ['type' => 'elapsed', 'days' => $watering['alertDays'], 'dueAt' => $watering['timerDueAt']],
                        default => null,
                    },
                    'lifecycle' => $dueAt ? ['dueAt' => $dueAt->toISOString(), 'action' => $action ? [
                        'id' => $action['id'], 'name' => $action['name'], 'icon' => $action['icon'],
                    ] : null] : null,
                ];
            })->all();

            return $result;
        });
    }
}
