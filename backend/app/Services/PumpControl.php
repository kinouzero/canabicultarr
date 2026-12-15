<?php

namespace App\Services;

use App\Enums\AssetCategory;
use App\Enums\AssetStatus;
use App\Exceptions\AssetException;
use App\Exceptions\MeasurementException;
use App\Models\Asset;
use App\Models\DeviceCommand;
use App\Models\HomeAssistantLink;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\PumpActivation;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use Throwable;

class PumpControl
{
    public static function defaultHomeAssistantControl(string $instanceKey, string $entity): array
    {
        return ['provider' => 'home_assistant', 'instance_key' => $instanceKey, 'entity' => $entity, 'mode' => 'auto', 'seconds' => null];
    }

    public function singleImportedSwitch(Asset $asset): ?array
    {
        $client = app(HomeAssistantClient::class);
        if (! $client->configured() || ! $asset->homeAssistantDevices()->where('instance_key', $client->instanceKey())->exists()) {
            return null;
        }

        // Check the whole device, even when only some of its channels were imported.
        try {
            $targets = $this->targets('home_assistant', $asset);
        } catch (MeasurementException) {
            return null;
        }
        if (count($targets) !== 1 || $targets[0]['disabled'] || ! str_starts_with($targets[0]['id'], 'switch.')) {
            return null;
        }
        $entity = $targets[0]['id'];
        $linked = HomeAssistantLink::where('instance_key', $client->instanceKey())
            ->where('entity_id', $entity)->where('control_entity', $entity)->where('is_enabled', true)
            ->whereHas('sensor', fn ($query) => $query->where('asset_id', $asset->id)->where('is_enabled', true))->exists();

        return $linked ? self::defaultHomeAssistantControl($client->instanceKey(), $entity) : null;
    }

    public static function validTarget(?string $provider, mixed $entity): bool
    {
        return is_string($entity) && match ($provider) {
            'home_assistant' => preg_match('/^(switch|input_boolean|button|input_button|script|valve)\.[a-z0-9_]+$/D', $entity) === 1,
            'homebridge' => preg_match('/^[a-f0-9]{64}:(On|Active)$/D', $entity) === 1,
            default => false,
        };
    }

    public function targets(string $provider, ?Asset $asset = null): array
    {
        return app(DeviceControlClient::class)->targets($provider, true, $asset);
    }

    private function client(string $provider): HomeAssistantClient|HomebridgeClient
    {
        return match ($provider) {
            'home_assistant' => app(HomeAssistantClient::class), 'homebridge' => app(HomebridgeClient::class), default => throw new AssetException('assets.pump.invalid', 422)
        };
    }

    private function authorize(User $actor, Asset $asset): void
    {
        Gate::forUser($actor)->authorize('update', $asset);
        if ($asset->category !== AssetCategory::Pump || $asset->status !== AssetStatus::Active || ! self::validTarget($asset->pump_control['provider'] ?? null, $asset->pump_control['entity'] ?? null)) {
            throw new AssetException('assets.pump.unavailable', 422);
        }
    }

    private function canStop(array $control): bool
    {
        return self::validTarget($control['provider'] ?? null, $control['entity'] ?? null)
            && ! preg_match('/^(button|input_button)\./', $control['entity']);
    }

    private function candidates(Asset $asset, bool $linked): Builder
    {
        $plants = PlantWatering::eligible(Plant::query(), now('UTC')->toImmutable());
        if ($linked) {
            return $plants->whereHas('devices', fn ($query) => $query->where('assets.id', $asset->id));
        }

        $locations = $asset->locations()->get(['site_id', 'room_id', 'zone_id']);
        $sites = $locations->pluck('site_id')->filter();
        $rooms = $locations->pluck('room_id')->filter();

        return $plants->where(fn ($query) => $query
            ->whereIn('site_id', $sites)->orWhereIn('room_id', $rooms)->orWhereIn('zone_id', $locations->pluck('zone_id')->filter())
            ->orWhereHas('room', fn ($room) => $room->whereIn('site_id', $sites))
            ->orWhereHas('zone', fn ($zone) => $zone->whereIn('room_id', $rooms)->orWhereHas('room', fn ($room) => $room->whereIn('site_id', $sites))));
    }

    public function context(User $actor, Asset $asset, array $criteria = []): array
    {
        $status = $this->status($actor, $asset);
        $linked = DB::table('plant_device')->where('asset_id', $asset->id)->exists();
        $query = $this->candidates($asset, $linked)->with(['strain', ...Plant::locationRelations()]);
        if (! empty($criteria['search'])) {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], mb_strtolower($criteria['search'])).'%';
            $query->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern]);
        }
        if (! empty($criteria['plant_id'])) {
            $query->whereKey($criteria['plant_id']);
        }
        $page = $query->orderBy('name_key')->orderBy('id')->paginate(50, ['*'], 'page', $criteria['page'] ?? 1);
        $plants = $page->getCollection()->filter(fn ($plant) => Gate::forUser($actor)->allows('update', $plant));
        $latest = PumpActivation::select('id')->where('asset_id', $asset->id)->where('actor_uuid', $actor->uuid)->where('status', 'confirmed')->whereColumn('plant_id', 'plants.id')
            ->whereNotExists(fn ($q) => $q->selectRaw('1')->from('plant_events')->whereColumn('plant_events.request_id', 'pump_activations.id')->whereColumn('plant_events.plant_id', 'pump_activations.plant_id')->where('plant_events.kind', 'watered'))
            ->orderByDesc('created_at')->orderByDesc('id')->limit(1);
        $ids = Plant::whereKey($plants->pluck('id'))->select('id')->selectSub($latest, 'activation_id')->get()->pluck('activation_id')->filter();
        $pending = PumpActivation::whereKey($ids)->get()->keyBy('plant_id');

        return [...$status, 'directlyAssigned' => $linked, 'plantsMeta' => ['current_page' => $page->currentPage(), 'last_page' => $page->lastPage(), 'total' => $page->total(), 'per_page' => 50], 'plants' => $plants->map(fn ($plant) => ['id' => $plant->id, 'name' => $plant->displayName(), 'activation' => isset($pending[$plant->id]) ? $this->result($pending[$plant->id]) : null])->values()->all()];
    }

    public function status(User $actor, Asset $asset): array
    {
        $this->authorize($actor, $asset);
        $running = PumpActivation::where('asset_id', $asset->id)->whereNull('stopped_at')->where('control->mode', '!=', 'auto')->latest('created_at')->first();

        $stoppable = $running ?? PumpActivation::where('asset_id', $asset->id)->where('control->mode', 'auto')->latest('created_at')->orderByDesc('id')->first();
        if ($stoppable && ($stoppable->stopped_at || ! $this->canStop($stoppable->control)
            || (! $running && Arr::only($stoppable->control, ['provider', 'entity', 'instance_key']) != Arr::only($asset->pump_control, ['provider', 'entity', 'instance_key'])))) {
            $stoppable = null;
        }

        $standalone = $asset->pump_control['provider'] === 'home_assistant';

        return ['canRunWithoutPlant' => $standalone, 'canStopDirectly' => $standalone && $this->canStop($asset->pump_control),
            'stoppable' => $stoppable ? Arr::except($this->result($stoppable), ['plantId', 'occurredAt']) : null, 'mode' => $asset->pump_control['mode'], 'seconds' => $asset->pump_control['seconds'] ?? null, 'running' => $running ? Arr::except($this->result($running), ['plantId', 'occurredAt']) : null];
    }

    private function result(PumpActivation $activation): array
    {
        return ['id' => $activation->id, 'plantId' => $activation->plant_id, 'occurredAt' => $activation->confirmed_at?->toISOString(), 'mode' => $activation->control['mode'], 'stopDueAt' => $activation->stop_due_at?->toISOString(), 'stoppedAt' => $activation->stopped_at?->toISOString(), 'stopStatus' => $activation->stop_status];
    }

    public function activate(User $actor, Asset $target, ?string $plantId, string $requestId): array
    {
        return $this->withPumpLock($target->id, function () use ($actor, $target, $plantId, $requestId) {
            [$activation, $fresh] = DB::transaction(function () use ($actor, $target, $plantId, $requestId) {
                $actor = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
                $asset = Asset::whereKey($target->id)->lockForUpdate()->firstOrFail();
                $this->authorize($actor, $asset);
                if (! app(DeviceControlClient::class)->matchesPump($asset, starting: true)) {
                    throw new AssetException('assets.power.connectionMismatch', 422);
                }
                if ($plantId !== null) {
                    $plant = Plant::whereKey($plantId)->lockForUpdate()->firstOrFail();
                    Gate::forUser($actor)->authorize('update', $plant);
                    $linked = DB::table('plant_device')->where('asset_id', $asset->id)->exists();
                    if (! $this->candidates($asset, $linked)->whereKey($plantId)->exists()) {
                        throw new AssetException('assets.pump.plantUnavailable', 422);
                    }
                } elseif ($asset->pump_control['provider'] !== 'home_assistant') {
                    throw new AssetException('assets.pump.plantUnavailable', 422);
                }
                $existing = PumpActivation::find($requestId);
                if (! $existing && $plantId !== null && PlantEvent::where('plant_id', $plantId)->where('request_id', $requestId)->exists()) {
                    throw new AssetException('assets.pump.conflict');
                }
                if ($existing) {
                    if ($existing->asset_id !== $asset->id || $existing->plant_id !== $plantId || $existing->actor_uuid !== $actor->uuid) {
                        throw new AssetException('assets.pump.conflict');
                    }
                    if ($existing->status !== 'confirmed') {
                        throw new AssetException('assets.pump.uncertain');
                    }

                    return [$existing, false];
                }
                $context = $this->status($actor, $asset);
                if ($context['running']) {
                    throw new AssetException('assets.pump.running');
                }

                // Persist before network I/O: an ambiguous response must never trigger an automatic second command.
                return [PumpActivation::create(['id' => $requestId, 'asset_context_id' => AssetCommandHistory::contextId($asset->id), 'asset_id' => $asset->id, 'plant_id' => $plantId, 'actor_uuid' => $actor->uuid, 'status' => 'pending', 'control' => [...$asset->pump_control, 'name' => $asset->name], 'created_at' => now(), 'stop_due_at' => ($asset->pump_control['mode'] ?? 'auto') === 'timer' ? now()->addSeconds($asset->pump_control['seconds']) : null]), true];
            });
            if (! $fresh) {
                return $this->result($activation);
            }
            try {
                $outcome = $this->command($activation->control, true);
            } catch (Throwable $exception) {
                $activation->update(['status' => 'uncertain', ...AssetCommandHistory::failure($exception)]);
                Log::warning('pump.activation_uncertain', ['activation_uuid' => $activation->id, 'asset_uuid' => $activation->asset_id]);
                throw new AssetException('assets.pump.uncertain', 502);
            }
            $activation->update([...$outcome, 'status' => 'confirmed', 'confirmed_at' => now(), 'stop_due_at' => $activation->control['mode'] === 'timer' ? now()->addSeconds($activation->control['seconds']) : null]);
            Log::notice('pump.activated', ['activation_uuid' => $activation->id, 'asset_uuid' => $activation->asset_id, 'actor_uuid' => $actor->uuid, 'plant_uuid' => $plantId]);

            return $this->result($activation);
        });
    }

    private function withPumpLock(string $assetId, callable $work): mixed
    {
        $lock = Cache::lock('pump-command:'.$assetId, 45);
        if (! $lock->get()) {
            throw new AssetException('assets.pump.busy');
        }
        try {
            return $work();
        } finally {
            $lock->release();
        }
    }

    private function command(array $control, bool $on): array
    {
        $client = app(DeviceControlClient::class);
        if ($this->canStop($control) && (! $on || $control['mode'] !== 'auto')) {
            return AssetCommandHistory::verified($on, $client->setState($control, $on));
        }

        // A self-stopping pump may complete its cycle before a read can observe it running.
        return $client->command($control, $on)
            ? ['observed_on' => null, 'diagnostic' => 'submitted']
            : AssetCommandHistory::verified($on, false);
    }

    private function issueStop(string $assetId, array $control, string $actorUuid, bool $timer = false): void
    {
        $started = CarbonImmutable::now('UTC');
        try {
            $outcome = $this->command($control, false);
        } catch (Throwable $failure) {
            $outcome = AssetCommandHistory::failure($failure);
            throw $failure;
        } finally {
            // A history write must never delay an emergency stop or trigger another physical attempt.
            try {
                $confirmed = $outcome['observed_on'] === false && $outcome['diagnostic'] !== 'mismatch';
                DeviceCommand::create([
                    'id' => (string) Str::uuid(), 'asset_id' => $assetId, 'actor_uuid' => $actorUuid,
                    'asset_context_id' => AssetCommandHistory::contextId($assetId, $started),
                    'control' => [], 'is_on' => false, 'origin' => $timer ? 'timer' : 'stop',
                    'status' => $confirmed ? 'confirmed' : 'uncertain', 'created_at' => $started,
                    'confirmed_at' => $confirmed ? now() : null, ...$outcome,
                ]);
            } catch (Throwable) {
                Log::warning('pump.stop_history_unavailable', ['asset_uuid' => $assetId]);
            }
        }
    }

    public function stopDirect(User $actor, Asset $target): void
    {
        $this->withPumpLock($target->id, function () use ($actor, $target) {
            $asset = $target->fresh();
            $context = $this->status($actor, $asset);
            if (! $context['canStopDirectly']) {
                throw new AssetException('assets.pump.notStoppable', 422);
            }
            if ($context['stoppable']) {
                $this->stopActivation(PumpActivation::findOrFail($context['stoppable']['id']), $actor);

                return;
            }
            if (! app(DeviceControlClient::class)->matchesPump($asset, starting: true)) {
                throw new AssetException('assets.power.connectionMismatch', 422);
            }

            // Equipment started outside the app has no local activation or watering to complete.
            try {
                $this->issueStop($asset->id, $asset->pump_control, $actor->uuid);
            } catch (Throwable) {
                throw new AssetException('assets.pump.stopFailed', 502);
            }
            Log::notice('pump.stopped_externally_started', ['asset_uuid' => $asset->id, 'actor_uuid' => $actor->uuid]);
        });
    }

    public function stop(PumpActivation $target, ?User $actor = null): array
    {
        // The scheduler must stop an already-started pump even if the initiating user's rights changed.
        if ($actor) {
            Gate::forUser($actor)->authorize('update', Asset::findOrFail($target->asset_id));
        }

        return $this->withPumpLock($target->asset_id, fn () => $this->stopActivation($target->fresh(), $actor));
    }

    private function stopActivation(PumpActivation $activation, ?User $actor): array
    {
        if ($activation->stopped_at) {
            return $this->result($activation);
        }
        if (! $this->canStop($activation->control)) {
            throw new AssetException('assets.pump.notStoppable', 422);
        }
        try {
            $this->issueStop($activation->asset_id, $activation->control, $actor?->uuid ?? $activation->actor_uuid, $actor === null);
        } catch (Throwable) {
            $activation->update(['stop_status' => 'failed', 'stop_due_at' => $activation->control['mode'] === 'timer' ? now()->addSeconds(30) : null]);
            Log::warning('pump.stop_failed', ['activation_uuid' => $activation->id, 'asset_uuid' => $activation->asset_id]);
            throw new AssetException('assets.pump.stopFailed', 502);
        }
        $activation->update(['stopped_at' => now(), 'stop_status' => 'confirmed', 'stop_due_at' => null]);
        Log::notice('pump.stopped', ['activation_uuid' => $activation->id, 'asset_uuid' => $activation->asset_id]);

        return $this->result($activation);
    }

    public function stopDue(): void
    {
        PumpActivation::whereNull('stopped_at')->where('stop_due_at', '<=', now())->orderBy('stop_due_at')->limit(20)->get()->each(function ($activation) {
            try {
                $this->stop($activation);
            } catch (AssetException) { /* Persistent due times allow the next scheduler tick to retry an idempotent stop. */
            }
        });
    }

    public function watering(User $actor, Plant $plant, string $requestId): ?array
    {
        $activation = PumpActivation::find($requestId);
        if (! $activation) {
            return null;
        }
        if ($activation->plant_id !== $plant->id || $activation->actor_uuid !== $actor->uuid || $activation->status !== 'confirmed') {
            throw new AssetException('assets.pump.conflict');
        }

        return ['activationId' => $activation->id, 'assetId' => $activation->asset_id, 'name' => $activation->control['name'], 'occurredAt' => $activation->confirmed_at->toISOString()];
    }
}
