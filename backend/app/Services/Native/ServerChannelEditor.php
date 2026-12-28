<?php

namespace App\Services\Native;

use App\Enums\AssetStatus;
use App\Http\Requests\SaveSensorRequest;
use App\Models\Asset;
use App\Models\MeasurementType;
use App\Models\Sensor;
use App\Models\User;
use App\Services\LocationAccess;
use App\Services\PlantChanges;
use App\Services\SensorAdministration;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerChannelEditor
{
    public const SCREENS = ['serverChooseChannelType', 'serverAddChannel', 'serverEditChannel'];

    public function __construct(private LocationAccess $access, private SensorAdministration $sensors) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public static function editId(Sensor $sensor): string
    {
        return $sensor->id.':'.self::revision($sensor);
    }

    private static function revision(Sensor|Asset $model, ?MeasurementType $type = null): string
    {
        return substr(hash('sha256', json_encode([$model->getRawOriginal(), $type?->getRawOriginal()], JSON_THROW_ON_ERROR)), 0, 16);
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('create', Sensor::class);
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        if ($screen === 'serverChooseChannelType') {
            abort_if(! Str::isUuid($id) || $values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);

            return $this->access->run($actor, fn () => $this->types($actor, $id, $page, $search));
        }
        abort_if($page !== 1 || $search !== '', 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->editor($actor, $screen, $id, null));
        }
        abort_unless(($values['confirm'] ?? null) === 'true' && in_array($values['is_enabled'] ?? null, ['true', 'false'], true), 422);

        return DB::transaction(function () use ($actor, $screen, $id, $values) {
            $current = app(PlantChanges::class)->lockActor($actor);
            $this->access->clear();
            Gate::forUser($current)->authorize('create', Sensor::class);

            return $this->access->run($current, fn () => $this->editor($current, $screen, $id, $values));
        });
    }

    private function types(User $actor, string $id, int $page, string $search): array
    {
        $device = Asset::findOrFail($id);
        Gate::forUser($actor)->authorize('view', $device);
        Gate::forUser($actor)->authorize('viewAny', MeasurementType::class);
        abort_if($device->status === AssetStatus::Retired, 409);
        $types = MeasurementType::query();
        if ($pattern = SensorAdministration::searchPattern($search)) {
            $types->where(fn ($query) => $query->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern])
                ->orWhereRaw("code LIKE ? ESCAPE '!'", [$pattern]));
        }
        $list = $types->orderBy('name_key')->orderBy('id')->simplePaginate(20, ['*'], 'page', $page);
        $rows = [];
        foreach ($list as $type) {
            $rows[] = ['screen' => 'serverAddChannel', 'name' => $type->name, 'detail' => $type->unit ?? '',
                'id' => $id.':'.$type->id.':'.self::revision($device, $type)];
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $list->hasMorePages(), 'searchable' => true];
    }

    private function editor(User $actor, string $screen, string $id, ?array $values): array
    {
        $add = $screen === 'serverAddChannel';
        $parts = explode(':', $id);
        $version = array_pop($parts);
        abort_unless(count($parts) === ($add ? 2 : 1) && Str::isUuid($parts[0]) &&
            (! $add || Str::isUuid($parts[1])) && preg_match('/^[a-f0-9]{16}$/D', $version), 422);
        $sensor = null;
        if ($add) {
            $device = Asset::when($values !== null, fn ($query) => $query->lockForUpdate())->findOrFail($parts[0]);
            Gate::forUser($actor)->authorize('view', $device);
            Gate::forUser($actor)->authorize('viewAny', MeasurementType::class);
            $type = MeasurementType::when($values !== null, fn ($query) => $query->lockForUpdate())->findOrFail($parts[1]);
            abort_if($device->status === AssetStatus::Retired || ! hash_equals(self::revision($device, $type), $version), 409);
        } else {
            $sensor = Sensor::when($values !== null, fn ($query) => $query->lockForUpdate())->findOrFail($parts[0]);
            Gate::forUser($actor)->authorize('update', $sensor);
            abort_unless(hash_equals(self::revision($sensor), $version), 409);
            $device = $sensor->device;
            $type = $sensor->measurementType;
        }
        $fields = [
            'name' => $sensor?->name ?? '',
            ...($add ? ['channel_key' => ''] : []),
            'description' => $sensor?->description ?? '',
            'expected_interval_seconds' => (string) $sensor?->expected_interval_seconds,
            'is_enabled' => $sensor?->is_enabled === false ? 'false' : 'true',
            'confirm' => 'false',
        ];
        if ($values === null) {
            return ['subject' => $device->name, 'rows' => [
                ['label' => 'measurementKind', 'name' => $type->name, 'detail' => $type->unit ?? ''],
                ...($add ? [['label' => 'serverChannelKeyHint']] : []),
            ], 'values' => $fields];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        unset($values['confirm']);
        $data = array_map(fn ($value) => trim($value) === '' ? null : trim($value), $values);
        $data['is_enabled'] = $values['is_enabled'] === 'true';
        if ($add) {
            $data['channel_key'] = Str::lower((string) $data['channel_key']);
            $data['device_id'] = $device->id;
            $data['measurement_type_id'] = $type->id;
        }
        $rules = Arr::only((new SaveSensorRequest)->rules(), array_keys($data));
        $this->sensors->save($actor, Validator::make($data, $rules)->validate(), $sensor);

        return ['saved' => true];
    }
}
