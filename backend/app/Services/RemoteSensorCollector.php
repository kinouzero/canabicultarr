<?php

namespace App\Services;

use App\Enums\AssetCategory;
use App\Enums\AssetStatus;
use App\Exceptions\MeasurementException;
use App\Models\Asset;
use App\Models\AssetContext;
use App\Models\HomeAssistantLink;
use App\Models\Measurement;
use App\Models\RemoteSensorLink;
use App\Models\Sensor;
use App\Models\User;
use App\Rules\ZonedTimestamp;
use Carbon\CarbonImmutable;
use Illuminate\Auth\Access\AuthorizationException;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;

class RemoteSensorCollector
{
    public function __construct(private RemoteSensorClient $client) {}

    private function afterAssignment(HomeAssistantLink $link, array $state): array
    {
        $time = $state['last_reported'] ?? $state['last_updated'] ?? null;
        (new ZonedTimestamp)->validate('time', $time, fn () => throw new MeasurementException('measurements.errors.invalidTime'));
        $context = AssetContext::where('asset_id', $link->sensor->asset_id)
            ->where('effective_at', '>', CarbonImmutable::parse($time)->utc()->format('Y-m-d H:i:s.u'))
            ->orderByDesc('effective_at')->orderByDesc('id')->first();
        if (! $context || (empty(AssetContexts::snapshot($context->snapshot)['locations']) && empty($context->snapshot['plants']))) {
            return $state;
        }
        if (Measurement::usable()->where('sensor_id', $link->sensor_id)->where('asset_context_id', $context->id)
            ->where('observed_at', '>=', $context->effective_at->format('Y-m-d H:i:s.u'))->exists()
            || ! Cache::add("ha:assignment-report:{$link->id}:{$link->version}:{$context->id}", true, 300)) {
            return $state;
        }
        $source = $link->sensor->device->homeAssistantDevices()->where('instance_key', $link->instance_key)->value('source_key');
        if ($source) {
            try {
                return $this->client->assignmentReport($link->entity_id, $source, $context->effective_at) ?? $state;
            } catch (MeasurementException $error) {
                // Keep the original reading and its original placement when a refresh is not supported.
                Log::notice('ha.assignment_refresh_failed', ['link_uuid' => $link->id, 'code' => $error->errorCode]);
            }
        }

        return $state;
    }

    private function recoverValveControl(Asset $asset, HomeAssistantLink $link): void
    {
        // Old collectors rejected open/closed. Never rebind a previously working or explicitly configured pump.
        if ($asset->pump_control !== null || $asset->category !== AssetCategory::Pump || $asset->status !== AssetStatus::Active
            || $link->control_entity !== null || $link->getOriginal('last_success_at') !== null || $link->last_error !== 'measurements.errors.invalidValue') {
            return;
        }
        if (! $asset->homeAssistantDevices()->where('instance_key', $link->instance_key)->exists()
            || HomeAssistantLink::whereRelation('sensor', 'asset_id', $asset->id)->where('entity_id', 'like', 'valve.%')->whereKeyNot($link->id)->exists()) {
            return;
        }

        $asset->update(['pump_control' => PumpControl::defaultHomeAssistantControl($link->instance_key, $link->entity_id)]);
    }

    public function collect(RemoteSensorLink $target, ?User $actor = null, ?array $eventState = null, ?CarbonImmutable $receivedAt = null): array
    {
        if ($actor) {
            $current = $actor->fresh();
            if (! $current || ! $current->is_active || $current->session_version !== $actor->session_version) {
                throw new AuthenticationException;
            }
            Gate::forUser($current)->authorize('integrations.manage');
            if (! app(LocationAccess::class)->record($current, $target)) {
                throw new AuthorizationException;
            }
        }
        $expectedVersion = $target->version;
        $target = $this->client->linkModel()::with('sensor.device', 'sensor.measurementType')->find($target->id);
        if (! $target || $target->version !== $expectedVersion || ! $target->is_enabled || ! $target->sensor->is_enabled || $target->sensor->device->status === AssetStatus::Retired) {
            return ['outcome' => 'skipped', 'code' => 'measurements.errors.disabled'];
        }
        $sample = null;
        $error = null;
        $controlEntity = null;
        try {
            if ($target->instance_key !== $this->client->instanceKey()) {
                throw new MeasurementException('measurements.errors.instanceChanged');
            }
            $state = $eventState === null ? $this->client->state($target->entity_id) : $this->client->normalizeState($eventState);
            if ($eventState === null && $target instanceof HomeAssistantLink && $this->client instanceof HomeAssistantClient
                && is_numeric($state['state'] ?? null) && ! ($state['attributes']['restored'] ?? false)) {
                $state = $this->afterAssignment($target, $state);
            }
            $controlEntity = $this->client->controlEntity($state);
            $value = MeasurementValue::normalize($state['state'] ?? null);
            $unit = $state['attributes']['unit_of_measurement'] ?? null;
            if ($unit !== $target->sensor->measurementType->unit) {
                throw new MeasurementException('measurements.errors.unitMismatch');
            }
            $time = $state['last_reported'] ?? $state['last_updated'] ?? null;
            $invalid = false;
            (new ZonedTimestamp)->validate('time', $time, function () use (&$invalid) {
                $invalid = true;
            });
            if ($invalid) {
                throw new MeasurementException('measurements.errors.invalidTime');
            }
            $observed = CarbonImmutable::parse($time)->utc();
            if ($observed->year < 2000 || $observed->greaterThan(now()->addMinutes(5))) {
                throw new MeasurementException('measurements.errors.invalidTime');
            }
            $quality = MeasurementQuality::normalize($state['attributes']['canabicultarr_quality'] ?? null, $value, $target->sensor->measurementType);
            if (($state['attributes']['restored'] ?? false) === true && in_array($quality, \App\Enums\MeasurementQuality::USABLE, true)) {
                $quality = 'suspect';
            }
            $sample = ['quality' => $quality, 'value' => $value, 'unit' => $unit, 'observed_at' => $observed->format('Y-m-d H:i:s.u')];
        } catch (MeasurementException $exception) {
            $error = $exception->errorCode;
        }

        return DB::transaction(function () use ($target, $actor, $sample, $error, $eventState, $receivedAt, $controlEntity) {
            if ($actor) {
                $current = User::whereKey($actor->id)->lockForUpdate()->first();
                if (! $current || ! $current->is_active || $current->session_version !== $actor->session_version) {
                    throw new AuthenticationException;
                }
                Gate::forUser($current)->authorize('integrations.manage');
            }
            $asset = Asset::whereKey($target->sensor->asset_id)->lockForUpdate()->firstOrFail();
            if ($actor) {
                app(LocationAccess::class)->assertRecord($current, $asset);
            }
            $sensor = Sensor::with('measurementType')->whereKey($target->sensor_id)->lockForUpdate()->firstOrFail();
            $link = $this->client->linkModel()::whereKey($target->id)->lockForUpdate()->first();
            if (! $link || $link->version !== $target->version || ! $link->is_enabled || ! $sensor->is_enabled || $asset->status === AssetStatus::Retired) {
                return ['outcome' => 'skipped', 'code' => 'measurements.errors.disabled'];
            }
            $outcome = 'failed';
            if ($eventState === null) {
                $link->last_attempt_at = now();
            }
            if ($sample !== null) {
                $existing = Measurement::where('sensor_id', $sensor->id)->where('observed_at', $sample['observed_at'])->first();
                if ($existing && ($existing->quality !== $sample['quality'] || $existing->value !== $sample['value'] || $existing->unit !== $sample['unit'])) {
                    $error = 'measurements.errors.sampleConflict';
                } else {
                    $outcome = $existing ? 'duplicate' : 'stored';
                    if (! $existing) {
                        Measurement::create([...$sample, 'sensor_id' => $sensor->id, $this->client->sourceColumn() => $link->id, ...app(MeasurementProvenance::class)->attributes($asset, $sensor, $sample['observed_at'], $link, ($this->client->sourceColumn() === 'homebridge_link_id' ? 'homebridge' : 'home_assistant')), 'received_at' => $receivedAt ?? now()]);
                    }
                    if ($eventState === null) {
                        $link->last_success_at = now();
                    }
                }
            }
            if ($eventState === null || $sample !== null) {
                SourceInterruptions::observe($link instanceof HomeAssistantLink ? 'home_assistant' : 'homebridge', $link->id, $sensor, $error);
            }
            if ($eventState === null) {
                if ($link instanceof HomeAssistantLink && $error === null && $controlEntity === $link->entity_id && str_starts_with($controlEntity, 'valve.')) {
                    $this->recoverValveControl($asset, $link);
                }
                $link->control_entity = $controlEntity;
                $link->last_error = $error;
                $link->save();
            }
            Log::info('measurement.collection', ['link_uuid' => $link->id, 'sensor_uuid' => $sensor->id, 'outcome' => $outcome, 'code' => $error]);

            return ['outcome' => $outcome, 'code' => $error];
        });
    }
}
