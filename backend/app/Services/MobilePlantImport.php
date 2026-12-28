<?php

namespace App\Services;

use App\Models\Document;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Strain;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class MobilePlantImport
{
    public const LIMIT = 500;

    public function __construct(private PlantChanges $changes, private PlantTracking $tracking) {}

    /** Runs inside the paired device transaction. Preview receives no journal content. */
    public function import(User $actor, array $sites, array $input, array $staged = []): array
    {
        $location = $input['location'];
        $choice = app(LocationOptions::class)->offlineDestination($actor, $sites, $location);
        abort_unless($choice['name'] === $location['name'], 409);
        $settings = LifecycleSetting::whereKey(1)->sharedLock()->firstOrFail();
        $strain = Strain::whereKey($input['strain']['id'])->sharedLock()->firstOrFail();
        abort_if($strain->is_archived || $strain->name !== $input['strain']['name'], 409);
        $phases = $input['phases'];
        abort_if($phases[0] !== 'planned' || in_array('archived', $phases, true)
            || array_diff($phases, array_column($settings->stages, 'id')), 422);

        $id = $input['source_id'];
        $name = Plant::normalizeName($input['name'] ?? null);
        $column = $choice['type'].'_id';
        $photos = $input['files'] ?? [];
        $selection = [$actor->uuid, $id, $name, $choice, $strain->id, $strain->version, $settings->version, $phases];
        if ($photos) {
            abort_unless($actor->can('create', Document::class), 403);
            $selection[] = $photos;
        }
        $stamp = $this->changes->hash($selection);
        if (! $input['preview']) {
            abort_unless(hash_equals($stamp, $input['stamp'] ?? ''), 409);
            if (DB::getDriverName() === 'pgsql' && $name !== null) {
                DB::select('SELECT pg_advisory_xact_lock(hashtextextended(?, 0))', ['mobile-plant/'.$choice['id'].'/'.Str::lower($name)]);
            }
        }
        $existing = Plant::whereKey($id)->lockForUpdate()->first();
        $matching = $existing && $existing->creation_key === $id && $existing->name === $name
            && $existing->strain_id === $strain->id && $choice['id'] === $existing->$column && $actor->can('update', $existing);
        $conflict = $existing ? ! $matching : DB::table('deleted_plant_creations')->where('creation_key', $id)->exists()
            || ($name !== null && Plant::where($column, $choice['id'])->where('name_key', Str::lower($name))->exists());

        if (! $existing && ! $conflict && count($phases) === 1) {
            $this->tracking->assertPlannedStock($actor, $strain);
        }
        if ($input['preview']) {
            abort_if($input['events'] !== [], 422);

            return ['conflict' => $conflict, 'stamp' => $stamp, 'version' => $matching ? $existing->version : null, 'files' => count($photos)];
        }

        abort_if($conflict, 409);
        $events = $this->validateEvents($input['events'], $phases);
        $notes = array_column(array_filter($events, fn ($event) => isset($event['comment'])), 'id');
        abort_if(array_column($photos, 'eventId') !== array_keys($staged) || array_diff(array_keys($staged), $notes), 422);
        $hash = $this->changes->hash([$stamp, $events]);
        if ($existing) {
            abort_unless(hash_equals($existing->creation_hash, $hash) && $existing->version === count($events), 409);
        } else {
            try {
                $plant = new Plant(['creation_key' => $id, 'creation_hash' => $hash, 'name' => $name, $column => $choice['id'],
                    'strain_id' => $strain->id, 'duration_snapshot' => [
                        'durations' => array_replace($settings->durations, $strain->duration_overrides ?? []),
                        'settings_version' => $settings->version, 'strain_version' => $strain->version,
                    ]]);
                $plant->id = $id;
                $plant->is_cutting = ($phases[1] ?? null) === 'cutting';
                $plant->setRelation('strain', $strain);
                $this->store($actor, $plant, $settings, $events);
                if ($staged) {
                    app(DocumentLibrary::class)->attachPlantPhotos($actor, ['type' => $choice['type'], 'id' => $choice['id']], $staged);
                }
            } catch (UniqueConstraintViolationException) {
                abort(409);
            }
        }

        return ['id' => $id, 'version' => count($events)];
    }

    private function validateEvents(array $events, array $phases): array
    {
        abort_unless($events && array_column($events, 'stage') === $phases, 422);
        $date = ['required', 'integer:strict', 'between:946684800000,'.now()->getTimestampMs()];
        $rules = [
            'id' => ['required', 'uuid', 'lowercase'],
            'occurredAt' => $date, 'recordedAt' => $date,
            'stage' => ['sometimes', 'required', 'string', 'max:24'],
            'weightGrams' => ['bail', 'sometimes', 'required', 'string', 'regex:/\A(?:0|[1-9][0-9]{0,9})\.[0-9]{2}\z/', 'not_in:0.00'],
            'comment' => ['sometimes', 'required', 'string', 'max:2000', 'not_regex:/\x00/'],
        ];
        $seen = [];
        $lastStage = null;
        $lastDate = 0;
        $validator = Validator::make([], $rules);
        foreach ($events as $index => $row) {
            $weighted = $index > 0 && isset($row['stage'], $row['weightGrams']);
            abort_unless(is_array($row) && count($row) === ($weighted ? 5 : 4), 422);
            $row = $validator->setData($row)->validate();
            abort_if(isset($seen[$row['id']]) || $row['occurredAt'] > $row['recordedAt']
                || $row['occurredAt'] < $lastDate || ($index === 0 && ($row['stage'] ?? null) !== 'planned'), 422);
            if (isset($row['stage'])) {
                abort_if($lastStage === $row['stage'] || ($index && $row['stage'] === 'planned'), 422);
                $lastStage = $row['stage'];
            } else {
                abort_unless(isset($row['comment']), 422);
            }
            $seen[$row['id']] = true;
            $lastDate = $row['occurredAt'];
            $events[$index] = $row;
        }

        return $events;
    }

    private function store(User $actor, Plant $plant, LifecycleSetting $settings, array $events): void
    {
        $plant->setDateFormat('Y-m-d H:i:s.u');
        $plant->created_at = CarbonImmutable::createFromTimestampMsUTC($events[0]['recordedAt']);
        $plant->loadMissing(Plant::locationRelations());
        $location = $plant->locationDetails();
        $stages = array_column($settings->stages, null, 'id');
        $rows = [];
        $phase = null;
        // Restore the observed history without replaying inventory movements or automatic relocations.
        foreach ($events as $index => $event) {
            $time = CarbonImmutable::createFromTimestampMsUTC($event['occurredAt']);
            $from = $phase;
            if (isset($event['stage'])) {
                $phase = $event['stage'];
                if ($phase !== 'planned') {
                    $plant->started_at ??= $time;
                    $this->changes->startPhase($plant, $phase, $time);
                    if (isset($event['weightGrams'])) {
                        $plant->harvest_weight_grams = $event['weightGrams'];
                    }
                } else {
                    $plant->phase = $phase;
                }
            }
            $rows[] = [
                'id' => $event['id'], 'plant_id' => $plant->id, 'plant_version' => $index + 1,
                'actor_uuid' => $actor->uuid, 'kind' => 'imported', 'from_phase' => $from, 'to_phase' => $phase,
                'occurred_at' => $time->format('Y-m-d H:i:s.u'),
                'recorded_at' => CarbonImmutable::createFromTimestampMsUTC($event['recordedAt'])->format('Y-m-d H:i:s.u'),
                'comment' => $event['comment'] ?? null, 'fields' => '[]',
                'snapshot' => json_encode(['name' => $plant->displayName(), 'strain_id' => $plant->strain_id,
                    'location' => $location, 'lifecycle_stage' => $stages[$phase], 'origin' => 'native', 'is_cutting' => $plant->is_cutting,
                    ...(isset($event['weightGrams']) ? ['harvest_weight_grams' => $event['weightGrams']] : []),
                ], JSON_THROW_ON_ERROR),
            ];
        }
        $plant->version = count($events);
        $plant->save();
        foreach (array_chunk($rows, 50) as $page) {
            PlantEvent::query()->insert($page);
        }
        DB::afterCommit(fn () => Log::notice('plant.imported', ['actor_uuid' => $actor->uuid, 'plant_uuid' => $plant->id, 'events' => count($events)]));
    }
}
