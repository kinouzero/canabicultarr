<?php

namespace App\Services;

use App\Exceptions\MeasurementException;
use App\Models\HomeAssistantDevice;
use App\Models\HomeAssistantLink;
use App\Rules\ZonedTimestamp;
use Carbon\CarbonImmutable;

class HomeAssistantClient extends RemoteSensorClient
{
    protected function configuration(): string
    {
        return 'home_assistant';
    }

    public function prefix(): string
    {
        return 'ha';
    }

    public function linkModel(): string
    {
        return HomeAssistantLink::class;
    }

    public function deviceModel(): string
    {
        return HomeAssistantDevice::class;
    }

    public function sourceColumn(): string
    {
        return 'home_assistant_link_id';
    }

    public static function validEntity(mixed $id): bool
    {
        return is_string($id) && strlen($id) <= 255 && preg_match('/^(sensor|number|input_number|binary_sensor|switch|input_boolean|light|fan|humidifier|valve)\.[a-z0-9_]+$/D', $id) === 1;
    }

    public function check(): void
    {
        $this->request('');
    }

    public function states(): array
    {
        $states = $this->request('states', limit: 4194304);
        if (! is_array($states) || ! array_is_list($states)) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }

        return array_map(fn ($state) => is_array($state) ? $this->normalizeState($state) : $state, $states);
    }

    public function normalizeState(array $state): array
    {
        $entity = $state['entity_id'] ?? null;
        $domain = is_string($entity) ? explode('.', $entity, 2)[0] : null;
        $state['attributes'] = is_array($state['attributes'] ?? null) ? $state['attributes'] : [];
        unset($state['attributes']['control_entity']);
        if ($domain === 'valve') {
            if (! in_array($state['attributes']['device_class'] ?? null, [null, 'water'], true)) {
                return $state;
            }
            // Home Assistant flags OPEN (1) and CLOSE (2) must both be available.
            $features = $state['attributes']['supported_features'] ?? 0;
            if (self::validEntity($entity) && is_int($features) && ($features & 3) === 3) {
                $state['attributes']['control_entity'] = $entity;
            }
            $state['state'] = match ($state['state'] ?? null) {
                'open' => '1', 'closed' => '0', default => 'unavailable',
            };
        } elseif (DeviceControlClient::validTarget('home_assistant', $entity)) {
            $state['attributes']['control_entity'] = $entity;
        }
        if (in_array($domain, ['binary_sensor', 'switch', 'input_boolean', 'light', 'fan', 'humidifier', 'valve'], true)) {
            if (in_array($state['state'] ?? null, ['on', 'off'], true)) {
                $state['state'] = $state['state'] === 'on' ? '1' : '0';
            }
            $state['attributes']['device_class'] = 'binary';
            $state['attributes']['unit_of_measurement'] = null;
        }

        return $state;
    }

    public function state(string $entity): array
    {
        if (! self::validEntity($entity)) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }
        $state = $this->request('states/'.rawurlencode($entity));
        if (! is_array($state) || ($state['entity_id'] ?? null) !== $entity) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }

        return $this->normalizeState($state);
    }

    public function devices(array $entities): array
    {
        foreach ($entities as $entity) {
            if (! self::validEntity($entity) && ! PumpControl::validTarget('home_assistant', $entity)) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
        }
        // A fixed read-only template queries registry metadata; no actions or state writes.
        $template = '{% set ns = namespace(items=[]) %}{% for e in '.json_encode(array_values($entities), JSON_THROW_ON_ERROR).' %}{% set d = device_id(e) %}{% set ns.items = ns.items + [dict(entity_id=e, device_id=d, name=(device_attr(d, "name_by_user") or device_attr(d, "name")) if d else none, manufacturer=device_attr(d, "manufacturer") if d else none, model=device_attr(d, "model") if d else none)] %}{% endfor %}{{ ns.items | to_json }}';
        $rows = $this->request('template', ['template' => $template]);
        if (! is_array($rows) || ! array_is_list($rows) || count($rows) !== count($entities)) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }
        $result = [];
        foreach ($rows as $row) {
            if (! is_array($row) || ! array_key_exists('device_id', $row) || ! in_array($row['entity_id'] ?? null, $entities, true) || isset($result[$row['entity_id']])) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
            if (($row['device_id'] ?? null) !== null && (! is_string($row['device_id']) || ! preg_match('/^[a-zA-Z0-9_-]{1,128}$/D', $row['device_id']))) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
            $row['category'] = match (explode('.', $row['entity_id'])[0]) {
                'switch', 'input_boolean' => 'socket', 'light' => 'light', 'fan' => 'fan', 'humidifier' => 'humidifier', 'valve' => 'pump', default => 'sensor',
            };
            $result[$row['entity_id']] = $row;
        }

        return $result;
    }

    /** A registry device can have zero enabled entities. Only absence of its ID proves removal. */
    public function registryStatuses(array $ids): array
    {
        foreach ($ids as $id) {
            if (! is_string($id) || ! preg_match('/^[a-zA-Z0-9_-]{1,128}$/D', $id)) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
        }
        $template = '{% set ns = namespace(rows=[]) %}{% for d in '.json_encode(array_values($ids), JSON_THROW_ON_ERROR).' %}'
            .'{% set entities = device_entities(d) %}'
            .'{% set available = expand(entities) | rejectattr("state","in",["unknown","unavailable"]) | list | count %}'
            .'{% set ns.rows = ns.rows + [[d,device_attr(d,"id"),entities|count,available]] %}'
            .'{% endfor %}{{ ns.rows | to_json }}';
        $rows = $this->request('template', ['template' => $template]);
        if (! is_array($rows) || ! array_is_list($rows) || count($rows) !== count($ids)) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }
        $result = [];
        foreach ($rows as $index => $row) {
            if (! is_array($row) || ! array_is_list($row) || count($row) !== 4 || $row[0] !== $ids[$index]
                || ! is_int($row[2]) || $row[2] < 0 || ! is_int($row[3]) || $row[3] < 0) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
            [$id, $registered, $count, $available] = $row;
            $result[$id] = match (true) {
                $registered === null && $count === 0 && $available === 0 => 'missing',
                $registered !== $id => throw new MeasurementException('measurements.errors.invalidResponse'),
                $available === 0 => 'unavailable',
                default => 'present',
            };
        }

        return $result;
    }

    /** Read value and report time together. The REST state can cache an older last_reported. */
    public function assignmentReport(string $entity, string $sourceKey, CarbonImmutable $since): ?array
    {
        if (! self::validEntity($entity)) {
            throw new MeasurementException('measurements.errors.invalidResponse');
        }
        $template = '{% set s = states['.json_encode($entity, JSON_THROW_ON_ERROR).'] %}'
            .'{{ dict(entity_id=s.entity_id,device_id=device_id(s.entity_id),state=s.state,last_reported=s.last_reported.isoformat(),'
            .'attributes=dict(device_class=s.attributes.get("device_class"),supported_features=s.attributes.get("supported_features"),'
            .'unit_of_measurement=s.attributes.get("unit_of_measurement"),restored=s.attributes.get("restored",false),'
            .'canabicultarr_quality=s.attributes.get("canabicultarr_quality","unknown"))) | to_json if s is not none else "null" }}';
        for ($attempt = 0; $attempt < 2; $attempt++) {
            $row = $this->request('template', ['template' => $template]);
            if (! is_array($row) || ($row['entity_id'] ?? null) !== $entity || ! is_string($row['state'] ?? null)
                || ! is_array($row['attributes'] ?? null) || ! array_key_exists('device_id', $row)
                || ($row['device_id'] !== null && ! is_string($row['device_id'])) || ! is_string($row['last_reported'] ?? null)) {
                throw new MeasurementException('measurements.errors.invalidResponse');
            }
            $key = $row['device_id'] === null ? 'entity:'.$entity : 'device:'.$row['device_id'];
            if ($key !== $sourceKey || ($row['attributes']['restored'] ?? false) || in_array($row['state'], ['unknown', 'unavailable'], true)) {
                return null;
            }
            (new ZonedTimestamp)->validate('time', $row['last_reported'], fn () => throw new MeasurementException('measurements.errors.invalidTime'));
            if (CarbonImmutable::parse($row['last_reported'])->greaterThanOrEqualTo($since)) {
                return $this->normalizeState($row);
            }
            if ($attempt === 0) {
                // Request a state refresh only. Never toggle the device or synthesize an observation time.
                $this->request('services/homeassistant/update_entity', ['entity_id' => [$entity]]);
            }
        }

        return null;
    }
}
