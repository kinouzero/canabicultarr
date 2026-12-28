<?php

namespace App\Services\Native;

use App\Enums\AssetCategory;
use App\Enums\DelegatedPermission;
use App\Http\Requests\SaveAssetRequest;
use App\Models\Asset;
use App\Models\User;
use App\Services\AssetAdministration;
use App\Services\DeviceControlClient;
use App\Services\HomeAssistantClient;
use App\Services\HomebridgeClient;
use App\Services\LocationAccess;
use App\Services\LocationOptions;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerHardware
{
    public const SCREENS = [
        'serverChooseDevicePlace', 'serverAddDevice', 'serverEditDevice',
        'serverChooseControl', 'serverPowerSettings', 'serverPumpSettings', 'serverDisconnectControl',
    ];

    private const PROVIDERS = [
        'home_assistant' => [HomeAssistantClient::class, 'serverHomeAssistant'],
        'homebridge' => [HomebridgeClient::class, 'serverHomebridge'],
    ];

    private const FIELDS = [
        'name' => '', 'category' => 'other', 'status' => 'active', 'asset_tag' => '',
        'manufacturer' => '', 'model' => '', 'serial_number' => '', 'description' => '',
    ];

    public function __construct(
        private AssetAdministration $assets,
        private LocationAccess $access,
        private DeviceControlClient $control,
        private ServerLocations $locations,
        private LocationOptions $options,
    ) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function creation(User $actor): array
    {
        if (! $actor->can('create', Asset::class)) {
            return [];
        }

        $rows = [['screen' => 'serverChooseDevicePlace']];
        if (! $this->access->restricted($actor)) {
            $rows[] = ['screen' => 'serverAddDevice'];
        }

        return $rows;
    }

    public function actions(User $actor, Asset $device): array
    {
        if (! $actor->can('update', $device)) {
            return [];
        }
        $id = $device->id.':'.$this->revision($device);
        $rows = [['screen' => 'serverEditDevice', 'id' => $id]];
        $pump = $device->category === AssetCategory::Pump;
        if (! $pump && ! $device->category->supportsPowerControl()) {
            return $rows;
        }
        $control = $pump ? $device->pump_control : $device->power_control;
        if ($control) {
            $rows[] = ['screen' => $pump ? 'serverPumpSettings' : 'serverPowerSettings', 'id' => $id,
                'badge' => self::PROVIDERS[$control['provider']][1] ?? ''];
            $rows[] = ['screen' => 'serverDisconnectControl', 'id' => $id, 'warning' => true];
        }
        foreach (self::PROVIDERS as $provider => [$class, $label]) {
            if (app($class)->configured() && $this->canChoose($actor, $device, $provider)
                && $this->control->matchesConnection($device, $provider)) {
                $rows[] = ['screen' => 'serverChooseControl', 'badge' => $label, 'id' => $id.':'.$provider];
            }
        }

        return $rows;
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('create', Asset::class), 403);
        if (in_array($screen, ['serverChooseDevicePlace', 'serverChooseControl'], true)) {
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);

            return $this->access->run($actor, fn () => $screen === 'serverChooseDevicePlace'
                ? $this->places($actor, $id, $page, trim($search))
                : $this->controls($actor, $id, $page, trim($search)));
        }
        abort_if($page !== 1 || $search !== '' || ($values !== null && ($values['confirm'] ?? null) !== 'true'), 422);

        return $this->access->run($actor, fn () => $this->editor($actor, $screen, $id, $values));
    }

    private function places(User $actor, string $id, int $page, string $search): array
    {
        abort_if($id !== '', 422);
        $options = $this->options->search(['page' => $page, 'per_page' => 20, 'search' => $search]);
        $this->access->prepare($actor, $options);
        $rows = [];
        foreach ($options as $place) {
            if ($this->access->allows($actor, ['type' => $place->kind, 'id' => $place->id])) {
                $rows[] = ['screen' => 'serverAddDevice', 'label' => 'server'.ucfirst($place->kind),
                    'name' => implode(' › ', array_filter([$place->site_name, $place->room_name, $place->zone_name], filled(...))),
                    'id' => $place->kind.':'.$place->id];
            }
        }

        return ['rows' => $rows, 'hasNext' => $options->hasMorePages(), 'searchable' => true];
    }

    private function revision(Asset $device): string
    {
        $fields = Arr::only($device->getRawOriginal(), [...array_keys(self::FIELDS), 'power_control', 'pump_control', 'updated_at']);
        $places = $device->locations()->orderBy('id')->pluck('id');
        $sources = [];
        if ($device->category === AssetCategory::Pump || $device->category->supportsPowerControl()) {
            // An unlinked device must not silently expand a pending selection to the whole provider.
            foreach ([$device->homeAssistantDevices(), $device->homebridgeDevices()] as $relation) {
                $sources[] = $relation->orderBy('id')->get(['id', 'instance_key', 'source_key']);
            }
        }

        return substr(hash('sha256', json_encode([$device->id, $fields, $places, $sources], JSON_THROW_ON_ERROR)), 0, 16);
    }

    private function device(User $actor, string $id, bool $lock = false): Asset
    {
        [$uuid, $revision] = array_pad(explode(':', $id, 3), 2, '');
        abort_unless(Str::isUuid($uuid) && preg_match('/^[a-f0-9]{16}$/D', $revision), 422);
        $device = Asset::query()->when($lock, fn ($query) => $query->lockForUpdate())->findOrFail($uuid);
        abort_unless($actor->can('update', $device), 403);
        abort_unless(hash_equals($this->revision($device), $revision), 409);

        return $device;
    }

    private function canChoose(User $actor, Asset $device, string $provider): bool
    {
        if ($actor->hasOperationalPermission(DelegatedPermission::HomeAssistant) && ! $this->access->restricted($actor)) {
            return true;
        }

        // A pump editor without global integration access may only choose outputs of the linked device.
        return $device->category === AssetCategory::Pump && ($provider === 'home_assistant'
            ? $device->homeAssistantDevices()->exists()
            : $device->homebridgeDevices()->exists());
    }

    private function targets(User $actor, Asset $device, string $provider): iterable
    {
        abort_unless(isset(self::PROVIDERS[$provider]), 422);
        abort_unless($this->canChoose($actor, $device, $provider), 403);
        $client = app(self::PROVIDERS[$provider][0]);
        abort_unless($client->configured() && $this->control->matchesConnection($device, $provider), 409);
        $instance = $client->instanceKey();
        foreach ($this->control->targets($provider, $device->category === AssetCategory::Pump, $device) as $target) {
            if ($target['disabled'] || ! is_string($target['name'])) {
                continue;
            }
            $hash = substr(hash('sha256', json_encode([$device->id, $provider, $instance, $target['id'], $target['name']], JSON_THROW_ON_ERROR)), 0, 32);
            $name = trim($target['name']);
            if ($name === '' || $name === $target['id'] || preg_match('/^[a-f0-9]{64}/', $name)) {
                $name = '#'.substr($hash, 0, 8);
            }
            yield $hash => ['name' => mb_substr($name, 0, 160), 'entity' => $target['id']];
        }
    }

    private function controls(User $actor, string $id, int $page, string $search): array
    {
        abort_unless(substr_count($id, ':') === 2, 422);
        $device = $this->device($actor, $id);
        $pump = $device->category === AssetCategory::Pump;
        abort_unless($pump || $device->category->supportsPowerControl(), 422);
        $rows = [];
        $skip = ($page - 1) * 20;
        foreach ($this->targets($actor, $device, Str::afterLast($id, ':')) as $hash => $target) {
            if ($search !== '' && ! Str::contains($target['name'], $search, ignoreCase: true)) {
                continue;
            }
            if ($skip-- > 0) {
                continue;
            }
            $rows[] = ['screen' => $pump ? 'serverPumpSettings' : 'serverPowerSettings',
                'id' => $id.':'.$hash, 'name' => $target['name']];
            if (count($rows) > 20) {
                break;
            }
        }
        if (! $rows && $page === 1 && $search === '') {
            $rows[] = ['label' => 'serverNoControlTargets'];
        }

        return ['subject' => $device->name, 'rows' => array_slice($rows, 0, 20), 'hasNext' => count($rows) > 20, 'searchable' => true];
    }

    private function editor(User $actor, string $screen, string $id, ?array $values): array
    {
        if ($screen === 'serverAddDevice') {
            if ($id === '') {
                $this->access->assertGlobal($actor);
            } else {
                $place = $this->locations->resolve($id);
                abort_unless($this->access->record($actor, $place), 404);
            }
            if ($values === null) {
                return ['subject' => $place->name ?? '', 'values' => [...self::FIELDS, 'confirm' => 'false']];
            }
            $data = $this->submitted(self::FIELDS, $values);
            if (isset($place)) {
                $data['locations'] = [['type' => $place->kind(), 'id' => $place->id]];
            }
            $this->assets->save($actor, $this->validated($data));

            return ['saved' => true];
        }

        $device = $this->device($actor, $id);
        $selected = substr_count($id, ':') === 3;
        abort_unless(substr_count($id, ':') === 1 || ($selected && in_array($screen, ['serverPowerSettings', 'serverPumpSettings'], true)), 422);
        if ($screen === 'serverEditDevice') {
            if ($values === null) {
                $fields = array_map(fn ($value) => (string) $value, Arr::only($device->getRawOriginal(), array_keys(self::FIELDS)));

                return ['subject' => $device->name, 'values' => [...self::FIELDS, ...$fields, 'confirm' => 'false']];
            }
            $data = $this->submitted(self::FIELDS, $values);
        } else {
            $data = $this->settings($actor, $device, $screen, $id, $values);
            if ($values === null) {
                return $data;
            }
        }

        // Provider discovery is completed before taking the same locks as the web editor.
        $data = $this->validated($data);

        return DB::transaction(function () use ($actor, $id, $data, $selected) {
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            abort_unless($current->is_active && $current->session_version === $actor->session_version, 403);
            $this->access->clear();

            return $this->access->run($current, function () use ($current, $id, $data, $selected) {
                $device = $this->device($current, $id, lock: true);
                if ($selected) {
                    abort_unless($this->canChoose($current, $device, explode(':', $id)[2]), 403);
                }
                $this->assets->save($current, $data, $device);

                return ['saved' => true];
            });
        });
    }

    private function settings(User $actor, Asset $device, string $screen, string $id, ?array $values): array
    {
        $pump = $device->category === AssetCategory::Pump;
        abort_unless($pump || $device->category->supportsPowerControl(), 422);
        $field = $pump ? 'pump_control' : 'power_control';
        $current = $device->$field;
        if ($screen === 'serverDisconnectControl') {
            abort_unless($current, 409);
            if ($values === null) {
                return ['subject' => $device->name, 'values' => ['confirm' => 'false']];
            }
            $this->submitted([], $values);

            return [$field => null];
        }

        abort_unless($screen === ($pump ? 'serverPumpSettings' : 'serverPowerSettings'), 422);
        $subject = $device->name;
        if (substr_count($id, ':') === 3) {
            [, , $provider, $key] = explode(':', $id);
            abort_unless(preg_match('/^[a-f0-9]{32}$/D', $key), 422);
            $target = Arr::first($this->targets($actor, $device, $provider), fn ($target, $hash) => $hash === $key);
            abort_unless($target, 409);
            $subject .= ' · '.$target['name'];
            $control = ['provider' => $provider, 'entity' => $target['entity']];
        } else {
            abort_unless($current && isset(self::PROVIDERS[$current['provider']]), 409);
            $control = Arr::only($current, ['provider', 'entity']);
            if ($values !== null) {
                $client = app(self::PROVIDERS[$current['provider']][0]);
                abort_unless($client->configured() && ($current['instance_key'] ?? null) === $client->instanceKey(), 409);
            }
        }

        $fields = $pump ? ['mode' => $current['mode'] ?? 'auto', 'seconds' => (string) ($current['seconds'] ?? '')]
            : ['mode' => $current['mode'] ?? 'manual', 'on_at' => $current['on_at'] ?? '', 'off_at' => $current['off_at'] ?? '',
                'timezone' => $current['timezone'] ?? config('app.display_timezone') ?? 'UTC'];
        if ($values === null) {
            return ['subject' => $subject, 'values' => [...$fields, 'confirm' => 'false']];
        }
        $settings = $this->submitted($fields, $values);
        if ($pump && $settings['mode'] !== 'timer') {
            $settings['seconds'] = null;
        } elseif (! $pump && $settings['mode'] !== 'auto') {
            $settings = Arr::only($settings, ['mode']);
        }

        return [$field => [...$control, ...$settings]];
    }

    private function submitted(array $fields, array $values): array
    {
        unset($values['confirm']);
        abort_if(array_diff_key($fields, $values) || array_diff_key($values, $fields), 422);

        return array_map(fn ($value) => trim($value) === '' ? null : trim($value), $values);
    }

    private function validated(array $data): array
    {
        $request = SaveAssetRequest::create('/', 'PATCH', $data);
        $rules = $request->rules();
        if (! array_key_exists('name', $data)) {
            unset($rules['name']);
        }

        $validated = Validator::make($data, $rules)->validate();
        if (isset($validated['pump_control']['seconds'])) {
            $validated['pump_control']['seconds'] = (int) $validated['pump_control']['seconds'];
        }

        return $validated;
    }
}
