<?php

namespace App\Services;

use App\Exceptions\PlantException;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Auth\AuthenticationException;

class PlantChanges
{
    public function lockActor(User $actor): User
    {
        $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
        if ($current->session_version !== $actor->session_version) {
            throw new AuthenticationException;
        }

        return $current;
    }

    public function eventTime(?string $value): CarbonImmutable
    {
        $time = $value ? CarbonImmutable::parse($value)->utc() : CarbonImmutable::now('UTC');
        if ($time->year < 2000 || $time->isFuture()) {
            throw new PlantException('plants.errors.timeInvalid', 422);
        }

        return $time;
    }

    public function hash(array $data): string
    {
        return hash('sha256', json_encode($data, JSON_THROW_ON_ERROR));
    }

    public function startPhase(Plant $plant, string $phase, CarbonImmutable $time): void
    {
        $snapshot = $plant->duration_snapshot;
        $days = $snapshot['durations'][$phase] ?? $plant->strain->duration_overrides[$phase] ?? LifecycleSetting::findOrFail(1)->durations[$phase] ?? null;
        if ($days !== null && ! array_key_exists($phase, $snapshot['durations'])) {
            $snapshot['durations'][$phase] = $days;
            $plant->duration_snapshot = $snapshot;
        }
        $plant->phase = $phase;
        $plant->phase_started_at = $time;
        $plant->phase_due_at = $plant->is_mother || $days === null ? null : $time->addDays($days);
    }

    public function recordEvent(Plant $plant, string $kind, ?string $from, CarbonImmutable $time, ?User $actor, array $extra = []): void
    {
        $details = [];
        foreach (['seed_movement_id', 'strain_change', 'duration_changes', 'watering', 'maintenance'] as $key) {
            if (isset($extra[$key])) {
                $details[$key] = $extra[$key];
            }
        }
        $event = $plant->events()->create([
            'plant_version' => $plant->version, 'kind' => $kind, 'from_phase' => $from, 'to_phase' => $plant->phase,
            'actor_uuid' => $actor?->uuid, 'occurred_at' => $time, 'recorded_at' => now(),
            'snapshot' => [
                'container' => $extra['container'] ?? null,
                'substrates' => $extra['substrates'] ?? [],
                'lifecycle_action' => LifecycleDefinition::action($kind),
                'lifecycle_stage' => LifecycleDefinition::stage($plant->phase),
                'harvest_weight_grams' => $plant->harvest_weight_grams,
                'name' => $plant->displayName(),
                'notes' => $plant->notes,
                'strain_id' => $plant->strain_id,
                'is_cutting' => $plant->is_cutting,
                'is_mother' => $plant->is_mother,
                'location' => $plant->locationDetails(),
                'previous_location' => $extra['previous_location'] ?? null,
                'automatic_relocation' => $extra['automatic_relocation'] ?? false,
                ...$details,
            ],
            'fields' => $extra['fields'] ?? [], 'request_id' => $extra['request_id'] ?? null,
            'request_hash' => $extra['request_hash'] ?? null, 'comment' => $extra['comment'] ?? null,
        ]);
        if (! empty($extra['document_ids'])) {
            $event->documents()->attach($extra['document_ids']);
        }
    }

    public function assertVersion(Plant $plant, int $version): void
    {
        if ($plant->version !== $version) {
            throw new PlantException('plants.errors.conflict');
        }
    }
}
