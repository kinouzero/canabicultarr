<?php

namespace App\Services;

use App\Models\Plant;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;

class PlantWatering
{
    private static function leadsToHarvest(string $phase): bool
    {
        return (LifecycleDefinition::nextAction($phase)['id'] ?? null) === 'harvest';
    }

    public static function available(Plant $plant, CarbonImmutable $now): bool
    {
        return (LifecycleDefinition::stage($plant->phase)['watering'] ?? false)
            && (! $plant->phase_due_at || $plant->phase_due_at->gt($now) || ! self::leadsToHarvest($plant->phase));
    }

    public static function eligible(Builder $plants, CarbonImmutable $now): Builder
    {
        $phases = LifecycleDefinition::allowing('watering');
        $harvest = array_filter($phases, self::leadsToHarvest(...));

        return $plants->whereIn('plants.phase', $phases)
            ->where(fn ($query) => $query->whereNotIn('plants.phase', $harvest)
                ->orWhereNull('plants.phase_due_at')->orWhere('plants.phase_due_at', '>', $now->utc()->format('Y-m-d H:i:s.u')));
    }

    public static function flushStart(Plant $plant): ?CarbonImmutable
    {
        $days = $plant->duration_snapshot['durations']['flush'] ?? 0;
        if (! (LifecycleDefinition::stage($plant->phase)['flush'] ?? false) || ! $plant->phase_started_at || ! $plant->phase_due_at || $days <= 0) {
            return null;
        }

        return $plant->phase_due_at->subDays($days)->max($plant->phase_started_at);
    }

    public static function duringFlush(Plant $plant, CarbonImmutable $time): bool
    {
        $start = self::flushStart($plant);

        return $start !== null && $time->greaterThanOrEqualTo($start);
    }

    public static function schedule(Plant $plant): array
    {
        $latest = $plant->recentWaterings->first();
        $now = CarbonImmutable::now('UTC');
        $available = self::available($plant, $now);
        $flush = self::duringFlush($plant, $now);
        $last = $latest ? ['occurredAt' => $latest->occurred_at->toISOString(), 'withProducts' => $latest->currentValues()['watering']['with_products']] : null;

        $mode = LifecycleDefinition::settings()->watering_default_mode;
        $status = match (true) {
            ! $available => 'unavailable',
            $flush => 'flush',
            $mode === 'alternate' && $last === null => 'choose',
            default => $mode,
        };

        return [
            'status' => $status,
            'showFertilizerHint' => $mode === 'alternate',
            'last' => $last,
            'nextWithProducts' => match ($status) {
                'water', 'flush' => false,
                'fertilizer' => true,
                'alternate' => ! $last['withProducts'],
                default => null,
            },
            'flushStartsAt' => self::flushStart($plant)?->toISOString(),
            'flushDays' => $plant->duration_snapshot['durations']['flush'] ?? 0,
        ];
    }

    public static function state(Plant $plant): array
    {
        return [...self::schedule($plant), 'need' => app(PlantWateringNeeds::class)->state($plant)];
    }
}
