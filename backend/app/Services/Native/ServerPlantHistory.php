<?php

namespace App\Services\Native;

use App\Http\Requests\CorrectPlantEventRequest;
use App\Models\Document;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\User;
use App\Services\LocationAccess;
use App\Services\PlantActions;
use App\Services\PlantChanges;
use App\Services\PlantEventCorrections;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerPlantHistory
{
    public const SCREENS = ['serverPlantHistory', 'serverCorrectEvent', 'serverEventFiles', 'serverAttachEventFile'];

    public function __construct(private ServerPlants $plants, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true) && $page >= 1 && $page <= 10000 && mb_strlen($search) <= 160, 422);
        if ($screen !== 'serverPlantHistory') {
            return $this->action($actor, $screen, $id, $page, $search, $values);
        }
        abort_if($values !== null || $search !== '', 422);
        [$plantId, $eventId] = array_pad(explode(':', $id, 2), 2, null);
        abort_if($eventId !== null && ($page !== 1 || ! Str::isUuid($eventId)), 422);

        return $this->access->run($actor, function () use ($actor, $plantId, $eventId, $page) {
            $plant = $this->plants->plant($actor, $plantId);
            // Keep the historical location scope, including on direct links to corrected events.
            $events = $plant->events()->with('latestRevision');
            $subject = $plant->displayName();
            if ($eventId !== null) {
                $event = $events->findOrFail($eventId);

                return ['subject' => $subject, 'rows' => $this->details($actor, $plant, $event)];
            }
            $history = $events->orderByDesc('occurred_at')->orderByDesc('recorded_at')
                ->orderByDesc('plant_version')->orderByDesc('id')->simplePaginate(10, ['*'], 'page', $page);
            $rows = [];
            foreach ($history as $event) {
                $values = $event->currentValues();
                $rows[] = ['screen' => 'serverPlantHistory', 'id' => $plant->id.':'.$event->id,
                    ...self::header($event, $values), 'detail' => Str::limit((string) ($values['comment'] ?? ''), 160)];
            }

            return ['subject' => $subject, 'rows' => $rows, 'hasNext' => $history->hasMorePages()];
        });
    }

    private static function header(PlantEvent $event, array $values): array
    {
        $watering = $values['watering'] ?? null;
        $label = match ($event->kind) {
            'container_changed' => 'serverTypeContainer',
            'created', 'updated', 'maintained', 'commented', 'imported' => 'plantEvent_'.$event->kind,
            'watered' => match ($watering['with_products'] ?? null) {
                true => 'serverWaterFertilized', false => 'serverWaterPlain', default => 'plantEvent_watered',
            },
            default => ServerPlantCare::actionLabel(['id' => $event->kind, 'name' => $event->snapshot['lifecycle_action']['name'] ?? null]),
        };
        $name = match ($event->kind) {
            'container_changed' => $event->snapshot['container']['current']['name'] ?? $event->snapshot['container']['previous']['name'] ?? '',
            'maintained' => $values['maintenance']['type'] ?? '',
            'watered' => isset($watering['water_liters']) ? $watering['water_liters'].' L' : '',
            default => $event->snapshot['lifecycle_action']['name'] ?? '',
        };

        return ['label' => $label === 'serverRecordStage' ? 'serverLifecycle' : $label, 'name' => $name,
            'at' => $event->occurred_at->getTimestampMs(), 'badge' => $event->latestRevision ? 'serverHistoryCorrected' : ''];
    }

    private function details(User $actor, Plant $plant, PlantEvent $event): array
    {
        $values = $event->currentValues();
        $rows = [self::header($event, $values)];
        if (filled($values['comment'] ?? null)) {
            $rows[] = ['label' => 'serverComment', 'detail' => $values['comment']];
        }
        $stage = ServerPlants::stage(['id' => $event->to_phase, 'name' => $event->snapshot['lifecycle_stage']['name'] ?? null]);
        $rows[] = ['label' => 'currentStage', 'name' => $stage['name'] ?? '', 'badge' => $stage['label'] ?? ''];

        // An event snapshot can retain an earlier harvest weight. Show it only for the weighing action.
        $weighed = $event->kind === 'imported'
            ? ($event->snapshot['origin'] ?? null) === 'native' && $event->from_phase !== null && $event->from_phase !== $event->to_phase
            : ($event->snapshot['lifecycle_action']['requires_harvest_weight'] ?? $event->kind === 'start_maturation');
        if ($weighed && isset($event->snapshot['harvest_weight_grams'])) {
            $rows[] = ['label' => 'harvestWeightGrams', 'detail' => (string) $event->snapshot['harvest_weight_grams']];
        }
        if ($previous = $event->snapshot['container']['previous'] ?? null) {
            $rows[] = ['label' => 'serverPreviousPot', 'name' => $previous['name'],
                'badge' => $event->snapshot['container']['previousDisposition'] === 'recover' ? 'serverRecoverPot' : 'serverDiscardPot'];
        }
        if ($container = $event->snapshot['container']['current'] ?? null) {
            $rows[] = ['label' => 'serverTypeContainer', 'name' => $container['name'],
                'detail' => isset($container['capacityLiters']) ? $container['capacityLiters'].' L' : ''];
        }
        // Corrections keep the original fertilizer recipe even when switching to plain water.
        $watering = $values['watering'] ?? null;
        $products = match (true) {
            $watering === null => $values['substrates'] ?? [],
            $watering['with_products'] ?? false => $watering['fertilizers'] ?? [],
            default => [],
        };
        foreach ($products as $product) {
            $unit = $product['unit'] === 'piece' ? '' : ' '.$product['unit'];
            $rows[] = ['label' => $watering ? 'serverTypeFertilizer' : 'serverTypeSubstrate', 'name' => $product['name'],
                'detail' => $product['quantity'].$unit.(isset($product['dosePerLiter']) ? ' · '.$product['dosePerLiter'].$unit.'/L' : '')];
        }
        if ($plant->phase !== 'archived' && $actor->can('update', $plant)) {
            $id = $plant->id.':'.$event->id.':'.$plant->version;
            $rows[] = ['screen' => 'serverCorrectEvent', 'id' => $id];
            if ($actor->can('viewAny', Document::class) && $event->documents()->newPivotQuery()->count() < 10) {
                $rows[] = ['screen' => 'serverEventFiles', 'id' => $id];
            }
        }
        $documents = $event->documents()->get();
        $this->access->prepare($actor, $documents);
        foreach ($documents as $file) {
            if ($actor->can('view', $file)) {
                $rows[] = ['label' => 'serverHistoryFiles', 'screen' => 'serverFile', 'id' => $file->id, 'name' => $file->title];
            }
        }

        return $rows;
    }

    private function action(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        $parts = explode(':', $id);
        $attach = $screen === 'serverAttachEventFile';
        abort_unless(count($parts) === ($attach ? 5 : 3) && Str::isUuid($parts[1]) && preg_match('/^[1-9]\d{0,9}$/D', $parts[2])
            && (! $attach || (Str::isUuid($parts[3]) && preg_match('/^[1-9]\d{0,9}$/D', $parts[4]))), 422);
        abort_if($screen === 'serverEventFiles' ? $values !== null : ($page !== 1 || $search !== ''), 422);

        $apply = function (User $current) use ($screen, $id, $page, $search, $values, $parts) {
            $plant = $this->plants->plant($current, $parts[0], editing: true, lock: $values !== null);
            app(PlantChanges::class)->assertVersion($plant, (int) $parts[2]);
            $event = $plant->events()->with('latestRevision')->findOrFail($parts[1]);
            if ($screen === 'serverCorrectEvent') {
                return $this->correction($current, $plant, $event, $values);
            }
            abort_unless($current->can('viewAny', Document::class), 403);
            // Include links outside the current account's scope in the ten-file limit.
            $links = $event->documents()->newPivotQuery()->limit(10)->pluck('document_id')->all();
            abort_if(count($links) >= 10, 409);
            if ($screen === 'serverEventFiles') {
                return $this->files($current, $plant, $id, $links, $page, trim($search));
            }

            return $this->attach($current, $plant, $event, $parts[3], (int) $parts[4], $links, $values);
        };
        if ($values === null) {
            return $this->access->run($actor, fn () => $apply($actor));
        }

        return DB::transaction(function () use ($actor, $apply) {
            $current = app(PlantChanges::class)->lockActor($actor);

            return $this->access->run($current, fn () => $apply($current));
        });
    }

    private function attach(User $actor, Plant $plant, PlantEvent $event, string $fileId, int $version, array $links, ?array $values): array
    {
        $file = Document::when($values !== null, fn ($query) => $query->lockForUpdate())->findOrFail($fileId);
        abort_unless($actor->can('view', $file), 403);
        abort_if($file->is_archived || $file->version !== $version || in_array($file->id, $links, true), 409);
        if ($values === null) {
            return ['subject' => $file->title.' → '.$plant->displayName(), 'rows' => [self::header($event, $event->currentValues())],
                'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        $ids = app(PlantActions::class)->attachments($actor, ['document_ids' => [$file->id]]);
        $event->documents()->attach($ids);
        $plant->increment('version');
        DB::afterCommit(fn () => Log::notice('plant.event_file_attached', [
            'actor_uuid' => $actor->uuid, 'event_uuid' => $event->id, 'document_uuid' => $file->id,
        ]));

        return ['saved' => true];
    }

    private function correction(User $actor, Plant $plant, PlantEvent $event, ?array $values): array
    {
        $record = $event->currentValues();
        $fields = ['comment' => $record['comment'] ?? '', 'reason' => '', 'confirm' => 'false'];
        if ($event->kind === 'maintained' && filled($record['maintenance']['type'] ?? null)) {
            $fields['type'] = $record['maintenance']['type'];
        }
        $water = $record['watering'] ?? null;
        if ($event->kind === 'watered' && isset($water['with_products'])
            && (empty($water['fertilizers']) || $actor->can('create', InventoryItem::class))) {
            $fields['water_liters'] = (string) ($water['water_liters'] ?? '');
            $fields['with_products'] = $water['with_products'] ? 'true' : 'false';
        }
        if ($values === null) {
            $rows = [self::header($event, $record)];
            if (isset($fields['with_products'])) {
                // Show the original doses before the user decides to restore a recipe.
                foreach ($water['fertilizers'] ?? [] as $product) {
                    if (isset($product['name'], $product['dosePerLiter'], $product['unit'])) {
                        $rows[] = ['label' => 'serverTypeFertilizer', 'name' => $product['name'],
                            'detail' => $product['dosePerLiter'].' '.$product['unit'].'/L'];
                    }
                }
            }

            return ['subject' => $plant->displayName(), 'rows' => $rows, 'values' => $fields];
        }
        abort_unless(($values['confirm'] ?? '') === 'true' && count($fields) === count($values) && ! array_diff_key($values, $fields), 422);
        $data = ['version' => $plant->version, 'reason' => trim($values['reason'])];
        if ($values['comment'] !== $fields['comment']) {
            $data['comment'] = blank($values['comment']) ? null : $values['comment'];
        }
        if (isset($values['type']) && $values['type'] !== $fields['type']) {
            $data['type'] = Str::squish($values['type']);
        }
        // A text-only correction must not recalculate quantities from the original recipe.
        if (isset($values['water_liters']) && $values['water_liters'] !== $fields['water_liters']) {
            $data['water_liters'] = $values['water_liters'] === '' ? null : $values['water_liters'];
        }
        if (isset($values['with_products']) && $values['with_products'] !== $fields['with_products']) {
            abort_unless(in_array($values['with_products'], ['true', 'false'], true), 422);
            $data['with_products'] = $values['with_products'] === 'true';
        }
        $validated = Validator::make($data, (new CorrectPlantEventRequest)->rules())->validate();
        app(PlantEventCorrections::class)->correct($actor, $plant, $event->id, $validated);

        return ['saved' => true];
    }

    private function files(User $actor, Plant $plant, string $id, array $links, int $page, string $search): array
    {
        $query = Document::where('is_archived', false)->whereNotIn('id', $links);
        if ($search !== '') {
            $term = str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search));
            $query->whereRaw("LOWER(title) LIKE ? ESCAPE '!'", ["%$term%"]);
        }
        $files = $query->orderByRaw('LOWER(title)')->orderBy('id')->simplePaginate(20, ['*'], 'page', $page);
        $this->access->prepare($actor, $files->getCollection());
        $rows = [];
        foreach ($files as $file) {
            if ($actor->can('view', $file)) {
                $rows[] = ['screen' => 'serverAttachEventFile', 'id' => $id.':'.$file->id.':'.$file->version,
                    'name' => $file->title, 'detail' => $file->original_name, 'at' => $file->created_at->getTimestampMs()];
            }
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'hasNext' => $files->hasMorePages(), 'searchable' => true];
    }
}
