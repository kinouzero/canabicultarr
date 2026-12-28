<?php

namespace App\Services\Native;

use App\Enums\AssetCategory;
use App\Enums\AssetStatus;
use App\Enums\MeasurementQuality;
use App\Http\Requests\SaveAlertRuleRequest;
use App\Models\AlertEpisode;
use App\Models\AlertRule;
use App\Models\Asset;
use App\Models\AssetLocation;
use App\Models\HttpMeasurementSource;
use App\Models\Measurement;
use App\Models\MqttMeasurementSource;
use App\Models\Plant;
use App\Models\Sensor;
use App\Models\User;
use App\Services\AssetAdministration;
use App\Services\AssetScheduleOverview;
use App\Services\CollectionSorting;
use App\Services\LatestMeasurements;
use App\Services\LocationAccess;
use App\Services\MeasurementHealth;
use App\Services\MonitoringAlerts;
use App\Services\MqttConfiguration;
use App\Services\SensorAdministration;
use App\Services\SourceDiagnostics;
use App\Services\SourceInterruptions;
use App\Services\UiPreferences;
use Carbon\CarbonImmutable;
use Illuminate\Contracts\Pagination\Paginator;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;
use RedisException;

final class ServerMonitoring
{
    public const SCREENS = [
        'serverMonitoring', 'serverHardware', 'serverDevice', 'serverChannels', 'serverChannel',
        'serverFavorites', 'serverPinChannel', 'serverUnpinChannel',
        'serverReadings', 'serverAlerts', 'serverAlert', 'serverAcknowledge', 'serverRules', 'serverRule',
        'serverChooseRuleChannel', 'serverNewRule', 'serverAddThreshold', 'serverAddMissing',
        'serverEditThreshold', 'serverEditMissing', 'serverAutomation', 'serverSchedule',
        'serverDiagnostics', 'serverSources', 'serverSource',
    ];

    private const PAGE_SIZE = 20;

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', Asset::class) ? [self::link('serverMonitoring')] : [];
    }

    private static function link(string $screen, string $id = ''): array
    {
        return ['screen' => $screen, 'label' => $screen, 'id' => $id];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('viewAny', Asset::class);
        abort_unless($values === null || in_array($screen, [
            'serverAcknowledge', 'serverEditThreshold', 'serverEditMissing', 'serverAddThreshold', 'serverAddMissing',
            'serverPinChannel', 'serverUnpinChannel',
        ], true), 422);
        $lists = ['serverHardware', 'serverChannels', 'serverFavorites', 'serverChooseRuleChannel', 'serverRules', 'serverAlerts', 'serverAutomation', 'serverSources'];
        abort_unless($page >= 1 && $page <= 10000 && mb_strlen($search) <= 160, 422);
        abort_if($search !== '' && ! in_array($screen, $lists, true), 422);
        abort_if($page > 1 && ! in_array($screen, [...$lists, 'serverDevice', 'serverSchedule', 'serverReadings', 'serverSource'], true), 422);
        if (! in_array($screen, ['serverSource', 'serverSources', 'serverEditThreshold', 'serverEditMissing'], true)) {
            $valid = match ($screen) {
                'serverMonitoring', 'serverHardware', 'serverFavorites', 'serverChooseRuleChannel', 'serverAlerts', 'serverAutomation', 'serverDiagnostics' => $id === '',
                'serverChannels', 'serverRules' => $id === '' || Str::isUuid($id),
                default => Str::isUuid($id),
            };
            abort_unless($valid, 422);
        }

        $filters = ['page' => $page, 'per_page' => self::PAGE_SIZE, 'search' => trim($search)];

        // Native sessions do not rely on the browser guard for location or historical assignment scopes.
        return app(LocationAccess::class)->run($actor, fn () => match ($screen) {
            'serverMonitoring' => $this->menu($actor),
            'serverHardware' => $this->hardwareList($actor, $filters),
            'serverDevice', 'serverSchedule' => $this->device($actor, $id, $screen === 'serverSchedule', $page),
            'serverChannels', 'serverFavorites' => $this->channels($actor, $id, $filters, $screen === 'serverFavorites'),
            'serverPinChannel', 'serverUnpinChannel' => $this->pin($actor, $id, $screen === 'serverPinChannel', $values),
            'serverChannel', 'serverReadings' => $this->channel($actor, $id, $screen === 'serverReadings', $page),
            'serverAlerts' => $this->alerts($actor, $filters),
            'serverAlert', 'serverAcknowledge' => $this->alert($actor, $id, $screen === 'serverAcknowledge', $values),
            'serverRules' => $this->rules($actor, $id, $filters),
            'serverRule' => $this->rule($actor, $id),
            'serverChooseRuleChannel' => $this->ruleChannels($actor, $filters),
            'serverNewRule', 'serverAddThreshold', 'serverAddMissing' => $this->newRule($actor, $screen, $id, $values),
            'serverEditThreshold', 'serverEditMissing' => $this->editRule($actor, $screen, $id, $values),
            'serverAutomation' => $this->automation($filters),
            'serverDiagnostics' => $this->diagnostics($actor),
            'serverSources' => $this->sources($actor, $id, $filters),
            'serverSource' => $this->source($actor, $id, $page),
            default => abort(404),
        });
    }

    private function menu(User $actor): array
    {
        $screens = ['serverHardware', 'serverAutomation', 'serverEquipmentDue'];
        if ($actor->can('viewAny', Sensor::class)) {
            $screens[] = 'serverChannels';
            $screens[] = 'serverFavorites';
        }
        if ($actor->can('viewAny', AlertEpisode::class)) {
            $screens[] = 'serverAlerts';
        }
        if ($actor->can('viewAny', AlertRule::class)) {
            $screens[] = 'serverRules';
        }
        if ($actor->can('integrations.manage')) {
            $screens[] = 'serverDiagnostics';
            $screens[] = 'serverSources';
        }

        return ['rows' => array_map(self::link(...), $screens)];
    }

    private function listing(Paginator $page, callable $row, bool $searchable = true): array
    {
        return ['rows' => array_map($row, $page->items()), 'hasNext' => $page->hasMorePages(), 'searchable' => $searchable];
    }

    private function hardwareList(User $actor, array $filters): array
    {
        $panel = $this->listing(app(AssetAdministration::class)->search($filters),
            fn (Asset $device) => ['screen' => 'serverDevice', 'id' => $device->id, ...self::hardware($device)]);
        if ($filters['page'] === 1 && $filters['search'] === '') {
            $panel['rows'] = [...app(ServerHardware::class)->creation($actor), ...$panel['rows']];
        }

        return $panel;
    }

    public static function hardware(Asset $device): array
    {
        return [
            'name' => $device->name,
            'label' => match ($device->category) {
                AssetCategory::Socket => 'outlet',
                AssetCategory::Other => 'otherDevice',
                default => $device->category->value,
            },
            'badge' => match ($device->status) {
                AssetStatus::Active => 'serverActive',
                AssetStatus::Maintenance => 'maintenance',
                AssetStatus::Retired => 'serverRetired',
            },
        ];
    }

    private function device(User $actor, string $id, bool $schedule, int $page): array
    {
        $device = Asset::findOrFail($id);
        Gate::forUser($actor)->authorize('view', $device);
        $auto = $device->category->supportsPowerControl() && ($device->power_control['mode'] ?? null) === 'auto';
        $rows = [self::hardware($device)];
        if ($schedule) {
            abort_unless($auto, 404);
            $settings = $device->power_control;
            $rows[] = ['label' => 'serverOn', 'detail' => $settings['on_at'].' · '.$settings['timezone']];
            $rows[] = ['label' => 'serverOff', 'detail' => $settings['off_at'].' · '.$settings['timezone']];
        } elseif ($auto) {
            $rows[] = self::link('serverSchedule', $id);
        }
        if ($page === 1 && $actor->can('update', $device)) {
            if ($schedule) {
                $rows[] = self::link('serverDevice', $id);
            } else {
                array_push($rows, ...app(ServerHardware::class)->actions($actor, $device));
            }
        }
        if ($page === 1) {
            if ($device->category === AssetCategory::Pump || $device->category->supportsPowerControl()) {
                $rows[] = self::link('serverCommandHistory', $id);
                if (! $schedule && ($device->power_control || $device->pump_control) && $actor->can('update', $device)) {
                    $rows[] = ['label' => 'serverControlWebHint'];
                }
            }
            if (! $schedule) {
                $rows[] = self::link('serverEquipmentTasks', $id);
                if ($device->status !== AssetStatus::Retired && $actor->can('create', Sensor::class)) {
                    $rows[] = self::link('serverChooseChannelType', $id);
                }
            }
        }
        if ($actor->can('viewAny', Sensor::class)) {
            $rows[] = self::link('serverChannels', $id);
        }
        if (! $schedule) {
            $rows[] = self::link('serverDeviceLocations', $id);
            if ($actor->can('viewAny', Plant::class)) {
                $rows[] = self::link('serverDevicePlants', $id);
            }
        }
        $locations = $device->locations()->with(AssetLocation::locationRelations())->orderBy('id')
            ->simplePaginate(self::PAGE_SIZE, ['*'], 'page', $page);
        foreach ($locations as $location) {
            $place = $location->locationDetails();
            if (! $place) {
                continue;
            }
            $rows[] = ['label' => 'devicePlace', 'detail' => implode(' › ', array_filter([
                $place['site']['name'], $place['room']['name'] ?? null, $place['zone']['name'] ?? null,
            ]))];
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $locations->hasMorePages()];
    }

    private function automation(array $filters): array
    {
        $records = app(AssetScheduleOverview::class)->read($filters);
        $rows = [];
        foreach ($records['data'] as $schedule) {
            $next = $schedule['next'];
            $rows[] = [
                'screen' => 'serverSchedule', 'id' => $schedule['id'], 'name' => $schedule['name'],
                'detail' => $schedule['onAt'].' – '.$schedule['offAt'].' · '.$schedule['timezone'],
                'badge' => $next ? ($next['isOn'] ? 'serverOn' : 'serverOff') : 'disabled',
                ...($next ? ['at' => CarbonImmutable::parse($next['at'])->getTimestampMs()] : []),
            ];
        }

        return ['rows' => $rows, 'hasNext' => $records['meta']['current_page'] < $records['meta']['last_page'], 'searchable' => true];
    }

    private function channels(User $actor, string $id, array $filters, bool $favorites): array
    {
        Gate::forUser($actor)->authorize('viewAny', Sensor::class);
        if ($id !== '') {
            Gate::forUser($actor)->authorize('view', Asset::findOrFail($id));
            $filters['device_id'] = $id;
        }
        $query = app(SensorAdministration::class)->query($filters);
        if ($favorites) {
            $pins = $this->pins($actor) ?? abort(503);
            if (! $pins && $filters['page'] === 1 && $filters['search'] === '') {
                return ['rows' => [['label' => 'serverNoFavorites', 'screen' => 'serverChannels']]];
            }
            $query->whereKey($pins);
        }
        $page = CollectionSorting::apply($query, null, SensorAdministration::SORT_COLUMNS)
            ->simplePaginate(self::PAGE_SIZE, ['*'], 'page', $filters['page']);
        $now = CarbonImmutable::now('UTC');
        $latest = app(LatestMeasurements::class)->forSensors($page->getCollection()->pluck('id'), $now);

        return $this->listing($page, fn (Sensor $sensor) => [
            'screen' => 'serverChannel', 'id' => $sensor->id, 'name' => $sensor->name.' · '.$sensor->device->name,
            ...self::reading($sensor, $latest->get($sensor->id), $now),
        ]);
    }

    private function preferences(): ?UiPreferences
    {
        return config('database.redis.client') === 'phpredis' && ! extension_loaded('redis')
            ? null : app(UiPreferences::class);
    }

    private function pins(User $actor): ?array
    {
        try {
            return $this->preferences()?->pinnedChannels($actor);
        } catch (RedisException) {
            // A preferences outage must not prevent reading a channel.
            return null;
        }
    }

    private function pin(User $actor, string $id, bool $pinned, ?array $values): array
    {
        $sensor = Sensor::with('device')->findOrFail($id);
        Gate::forUser($actor)->authorize('view', $sensor);
        if ($values === null) {
            return ['subject' => $sensor->name.' · '.$sensor->device->name, 'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        try {
            ($this->preferences() ?? abort(503))->setChannelPin($actor, $sensor->id, $pinned);
        } catch (RedisException) {
            abort(503);
        }

        return ['saved' => true];
    }

    public static function reading(Sensor $sensor, ?Measurement $reading, CarbonImmutable $now): array
    {
        $status = MeasurementHealth::status($sensor, $reading, $now);
        $result = ['warning' => in_array($status, ['stale', 'missing'], true)];
        $result['badge'] = match ($status) {
            'disabled' => 'disabled',
            'missing' => 'waitingForValue',
            'stale' => 'serverStale',
            default => 'enabled',
        };
        if ($reading) {
            $result['detail'] = self::quantity($reading->value, $reading->unit);
            $result['at'] = $reading->observed_at->getTimestampMs();
        }

        return $result;
    }

    public static function quantity(string $value, ?string $unit): string
    {
        $number = str_contains($value, '.') ? rtrim(rtrim($value, '0'), '.') : $value;

        return trim($number.' '.$unit);
    }

    private function channel(User $actor, string $id, bool $history, int $page): array
    {
        $sensor = Sensor::with(['device', 'measurementType'])->findOrFail($id);
        Gate::forUser($actor)->authorize('view', $sensor);
        $now = CarbonImmutable::now('UTC');
        if ($history) {
            $readings = Measurement::without('assignmentContext')->where('sensor_id', $id)
                ->where('observed_at', '<=', $now->format('Y-m-d H:i:s.u'))
                ->orderByDesc('observed_at')->orderByDesc('id')
                ->simplePaginate(self::PAGE_SIZE, ['value', 'unit', 'quality', 'observed_at'], 'page', $page);

            return ['subject' => $sensor->name, ...$this->listing($readings, fn (Measurement $reading) => [
                'name' => self::quantity($reading->value, $reading->unit),
                'at' => $reading->observed_at->getTimestampMs(),
                'badge' => 'server'.ucfirst(MeasurementQuality::from($reading->quality)->value),
                'warning' => ! in_array($reading->quality, MeasurementQuality::USABLE, true),
            ], false)];
        }
        $latest = app(LatestMeasurements::class)->forSensors(collect([$id]), $now)->get($id);
        $pins = $this->pins($actor);
        $rows = [
            ['label' => 'measurementKind', 'detail' => $sensor->measurementType->name],
            ['label' => 'latestReading', ...self::reading($sensor, $latest, $now)],
            self::link('serverReadings', $id),
            ...ServerReadingReport::links($actor, $sensor),
            ...$pins === null ? [] : [self::link(in_array($sensor->id, $pins, true) ? 'serverUnpinChannel' : 'serverPinChannel', $sensor->id)],
            [...self::link('serverDevice', $sensor->asset_id), 'name' => $sensor->device->name],
        ];
        if ($actor->can('update', $sensor)) {
            $rows[] = self::link('serverEditChannel', ServerChannelEditor::editId($sensor));
        }
        array_push($rows, ...app(ServerIntegrations::class)->channelLinks($actor, $sensor));
        if ($actor->can('viewAny', AlertRule::class)) {
            $rows[] = self::link('serverRules', $id);
        }

        return ['subject' => $sensor->name, 'rows' => $rows];
    }

    private function rules(User $actor, string $id, array $filters): array
    {
        Gate::forUser($actor)->authorize('viewAny', AlertRule::class);
        if ($id !== '') {
            Gate::forUser($actor)->authorize('view', Sensor::findOrFail($id));
            $filters['sensor_id'] = $id;
        }

        $result = $this->listing(app(MonitoringAlerts::class)->rules($filters), fn (AlertRule $rule) => [
            'name' => $rule->name, 'screen' => 'serverRule', 'id' => $rule->id, 'detail' => $rule->sensor->name,
            'badge' => $rule->is_enabled ? 'enabled' : 'disabled', 'warning' => $rule->last_result === 'alerting',
        ]);
        if ($filters['page'] === 1 && $actor->can('create', AlertRule::class) && $actor->can('viewAny', Sensor::class)) {
            array_unshift($result['rows'], self::link($id === '' ? 'serverChooseRuleChannel' : 'serverNewRule', $id));
        }

        return $result;
    }

    private function ruleChannels(User $actor, array $filters): array
    {
        Gate::forUser($actor)->authorize('create', AlertRule::class);
        Gate::forUser($actor)->authorize('viewAny', Sensor::class);
        abort_if(mb_strlen($filters['search']) > 120, 422);

        return $this->listing(app(SensorAdministration::class)->search($filters), fn (Sensor $sensor) => [
            'screen' => 'serverNewRule', 'id' => $sensor->id, 'name' => $sensor->name,
            'detail' => implode(' · ', array_filter([$sensor->device->name, $sensor->measurementType->unit])),
        ]);
    }

    private function newRule(User $actor, string $screen, string $id, ?array $values): array
    {
        Gate::forUser($actor)->authorize('create', AlertRule::class);
        $sensor = Sensor::with('measurementType', 'device')->findOrFail($id);
        Gate::forUser($actor)->authorize('view', $sensor);
        if ($screen === 'serverNewRule') {
            return ['subject' => $sensor->name.' · '.$sensor->device->name, 'rows' => [
                self::link('serverAddThreshold', $id), self::link('serverAddMissing', $id),
            ]];
        }

        $rule = new AlertRule([
            'name' => '', 'kind' => $screen === 'serverAddThreshold' ? 'threshold' : 'missing',
            'severity' => 'warning', 'max_age_seconds' => 600, 'delay_seconds' => 300,
        ]);
        $rule->sensor()->associate($sensor);

        return $this->ruleForm($actor, $rule, $values);
    }

    private function rule(User $actor, string $id): array
    {
        $rule = AlertRule::with('sensor.measurementType')->findOrFail($id);
        Gate::forUser($actor)->authorize('view', $rule);
        $rows = [[...self::link('serverChannel', $rule->sensor_id), 'name' => $rule->sensor->name,
            'badge' => $rule->is_enabled ? 'enabled' : 'disabled']];
        foreach (['minimum', 'maximum'] as $key) {
            if ($rule->$key !== null) {
                $rows[] = ['label' => $key, 'detail' => self::quantity($rule->$key, $rule->sensor->measurementType->unit)];
            }
        }
        $rows[] = ['label' => 'serverSeverity', 'badge' => 'server'.ucfirst($rule->severity)];
        $rows[] = $rule->kind === 'threshold'
            ? ['label' => 'serverMaxAgeSeconds', 'detail' => (string) $rule->max_age_seconds]
            : ['label' => 'serverDelaySeconds', 'detail' => (string) $rule->delay_seconds];
        if ($actor->can('update', $rule)) {
            $rows[] = self::link($rule->kind === 'threshold' ? 'serverEditThreshold' : 'serverEditMissing', $id.':'.$rule->version);
        }

        return ['subject' => $rule->name, 'rows' => $rows];
    }

    private function editRule(User $actor, string $screen, string $id, ?array $values): array
    {
        $uuid = Str::before($id, ':');
        abort_unless(Str::isUuid($uuid) && str_contains($id, ':'), 422);
        $rule = AlertRule::with('sensor.measurementType')->findOrFail($uuid);
        Gate::forUser($actor)->authorize('update', $rule);
        abort_unless($id === $uuid.':'.$rule->version, 409);
        abort_unless(($rule->kind === 'threshold') === ($screen === 'serverEditThreshold'), 422);

        return $this->ruleForm($actor, $rule, $values);
    }

    private function ruleForm(User $actor, AlertRule $rule, ?array $values): array
    {
        $threshold = $rule->kind === 'threshold';
        $fields = [
            'name' => $rule->name, 'severity' => $rule->severity, 'is_enabled' => $rule->is_enabled ? 'true' : 'false',
            ...($threshold ? [
                'minimum' => $rule->minimum === null ? '' : self::quantity($rule->minimum, null),
                'maximum' => $rule->maximum === null ? '' : self::quantity($rule->maximum, null),
                'max_age_seconds' => (string) $rule->max_age_seconds,
            ] : ['delay_seconds' => (string) $rule->delay_seconds]),
        ];
        if ($values === null) {
            $unit = $threshold ? $rule->sensor->measurementType->unit : null;

            return ['subject' => trim($rule->sensor->name.' '.$unit), 'values' => $fields];
        }

        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values) ||
            ! array_all($values, fn ($value) => is_string($value)) || ! in_array($values['is_enabled'], ['true', 'false'], true), 422);
        $values['is_enabled'] = $values['is_enabled'] === 'true';
        if ($threshold) {
            foreach (['minimum', 'maximum'] as $key) {
                $values[$key] = blank($values[$key]) ? null : str_replace(',', '.', trim($values[$key]));
            }
        }

        // Only the chosen route can provide the channel and rule kind.
        $request = new SaveAlertRuleRequest(['kind' => $rule->kind]);
        $values += ['sensor_id' => $rule->sensor_id, 'kind' => $rule->kind];
        $data = Validator::make($values, $request->rules(), $request->messages())->validate();
        if ($rule->exists) {
            $data['version'] = $rule->version;
        }
        app(MonitoringAlerts::class)->save($actor, $data, $rule->exists ? $rule : null);

        return ['saved' => true];
    }

    private function alerts(User $actor, array $filters): array
    {
        Gate::forUser($actor)->authorize('viewAny', AlertEpisode::class);
        $query = AlertEpisode::query();
        if ($pattern = SensorAdministration::searchPattern($filters['search'])) {
            $name = $query->getQuery()->getGrammar()->wrap('rule_snapshot->name');
            $query->whereRaw("LOWER($name) LIKE ? ESCAPE '!'", [$pattern]);
        }
        $page = $query->orderByRaw('CASE WHEN resolved_at IS NULL THEN 0 ELSE 1 END')
            ->orderByDesc('opened_at')->orderByDesc('id')->simplePaginate(self::PAGE_SIZE, ['*'], 'page', $filters['page']);

        return $this->listing($page, fn (AlertEpisode $episode) => [
            'screen' => 'serverAlert', 'id' => $episode->id, 'name' => $episode->rule_snapshot['name'],
            'detail' => $episode->rule_snapshot['sensor']['name'] ?? '', 'at' => $episode->opened_at->getTimestampMs(),
            'badge' => $episode->resolved_at ? 'serverResolved' : ($episode->acknowledged_at ? 'serverAcknowledged' : 'serverOpen'),
            'warning' => ! $episode->resolved_at && ! $episode->acknowledged_at,
        ]);
    }

    private function alert(User $actor, string $id, bool $confirm, ?array $values): array
    {
        $episode = AlertEpisode::findOrFail($id);
        Gate::forUser($actor)->authorize($confirm ? 'acknowledge' : 'view', $episode);
        if ($values !== null) {
            abort_unless($values === ['confirm' => 'true'], 422);
            app(MonitoringAlerts::class)->acknowledge($actor, $episode);

            return ['saved' => true];
        }

        $snapshot = $episode->rule_snapshot;
        $reason = match ($episode->reason) {
            'above_maximum' => 'aboveThreshold', 'below_minimum' => 'belowThreshold',
            'overdue_reading' => 'serverStale', default => 'serverMissing',
        };
        $rows = [[
            'label' => $reason, 'name' => $snapshot['sensor']['name'] ?? '', 'at' => $episode->opened_at->getTimestampMs(),
            'badge' => match ($episode->severity) {
                'critical' => 'serverCritical', 'warning' => 'serverWarning', default => 'serverInfo',
            },
        ]];
        if ($observation = $episode->last_observation) {
            $rows[] = ['label' => 'latestReading', 'detail' => self::quantity($observation['value'], $observation['unit'] ?? null),
                'at' => CarbonImmutable::parse($observation['observedAt'])->getTimestampMs()];
        }
        if ($episode->resolved_at) {
            $rows[] = ['label' => 'serverResolved', 'at' => $episode->resolved_at->getTimestampMs()];
        }
        if ($episode->acknowledged_at) {
            $rows[] = ['label' => 'serverAcknowledged', 'at' => $episode->acknowledged_at->getTimestampMs()];
        } elseif (! $confirm && $actor->can('acknowledge', $episode)) {
            $rows[] = self::link('serverAcknowledge', $id);
        }

        return ['subject' => $snapshot['name'], 'rows' => $rows, ...($confirm ? ['values' => ['confirm' => 'false']] : [])];
    }

    private function diagnostics(User $actor): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        $summary = app(SourceDiagnostics::class)->read($actor, ['per_page' => 1])['summary'];
        $rows = [
            [...self::link('serverSources'), 'detail' => (string) $summary['total']],
            ['screen' => 'serverSources', 'id' => 'issues', 'label' => 'serverIssues', 'detail' => (string) $summary['issues'],
                'warning' => $summary['issues'] > 0],
        ];
        foreach (ServerIntegrations::PROVIDERS as $kind => [, $name]) {
            $rows[] = [
                'screen' => 'serverSources', 'id' => $kind, 'name' => $name,
                'detail' => (string) $summary[Str::camel($kind)],
            ];
        }
        foreach ($summary['readings'] as $freshness => $count) {
            $rows[] = ['label' => 'server'.ucfirst($freshness), 'detail' => (string) $count];
        }

        return ['rows' => $rows];
    }

    private function sources(User $actor, string $id, array $filters): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        if ($id === 'issues') {
            $filters['issues_only'] = true;
        } elseif ($id !== '') {
            abort_unless(isset(ServerIntegrations::PROVIDERS[$id]), 422);
            $filters['kind'] = $id;
        }
        $records = app(SourceDiagnostics::class)->read($actor, $filters);
        $rows = [];
        if ($filters['page'] === 1 && $filters['search'] === '' && ! app(LocationAccess::class)->restricted($actor)) {
            if (in_array($id, ['home_assistant', 'homebridge'], true)) {
                $rows[] = self::link('serverDiscoverRemote', $id);
            } elseif (in_array($id, ['mqtt', 'http'], true) && $actor->can('viewAny', Sensor::class)) {
                $rows[] = ['screen' => 'serverChannels', 'label' => 'serverFindFreeChannel'];
            }
        }
        foreach ($records['data'] as $source) {
            $enabled = $source['state'] === 'enabled';
            $rows[] = [
                'screen' => 'serverSource', 'id' => $source['kind'].':'.$source['id'],
                'name' => $source['sensorName'], 'detail' => ServerIntegrations::PROVIDERS[$source['kind']][1].' · '.$source['deviceName'],
                'badge' => match ($source['state']) {
                    'enabled' => 'server'.ucfirst($source['freshness']),
                    'credential_invalid' => 'serverCredentialInvalid',
                    'source_unavailable' => 'serverFailed',
                    'paused' => 'serverPaused',
                    'device_retired' => 'serverRetired',
                    default => 'disabled',
                },
                ...($source['lastObservedAt'] ? ['at' => CarbonImmutable::parse($source['lastObservedAt'])->getTimestampMs()] : []),
                'warning' => $enabled ? $source['lastError'] !== null || $source['hasUnknownError'] || in_array($source['freshness'], ['stale', 'missing'], true)
                    : in_array($source['state'], ['sensor_disabled', 'credential_invalid', 'source_unavailable'], true),
            ];
        }

        return [
            'subject' => ServerIntegrations::PROVIDERS[$id][1] ?? '', 'rows' => $rows,
            'hasNext' => $records['meta']['current_page'] < $records['meta']['last_page'], 'searchable' => true,
        ];
    }

    private function failureLabel(string $code): string
    {
        return match ($code) {
            'invalid', 'mqtt.errors.invalidSample', 'measurements.errors.invalidValue', 'measurements.errors.invalidTime',
            'measurements.errors.unitMismatch', 'measurements.errors.invalidResponse' => 'serverInvalidSample',
            'conflict', 'mqtt.errors.sampleConflict', 'measurements.errors.sampleConflict', 'measurements.errors.conflict' => 'serverConflict',
            'credentials', 'measurements.errors.accessDenied' => 'serverCredentialInvalid',
            'silent' => 'serverReadingsMissing',
            'measurements.errors.entityMissing' => 'serverMissing',
            'measurements.errors.deviceRetired' => 'serverRetired',
            'measurements.errors.disabled' => 'disabled',
            'unavailable', 'mqtt.errors.failed', 'measurements.errors.providerUnavailable' => 'serverFailed',
            default => 'serverUnknown',
        };
    }

    private function source(User $actor, string $id, int $page): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        [$kind, $uuid] = array_pad(explode(':', $id, 2), 2, '');
        abort_unless(isset(ServerIntegrations::PROVIDERS[$kind]) && Str::isUuid($uuid), 422);
        [$model, $provider] = ServerIntegrations::PROVIDERS[$kind];
        $source = $model::with('sensor.device')->findOrFail($uuid);
        $sensor = $source->sensor;
        Gate::forUser($actor)->authorize('view', $sensor);
        $now = CarbonImmutable::now('UTC');
        $latest = app(LatestMeasurements::class)->forSensors(collect([$sensor->id]), $now)->get($sensor->id);
        $status = match (true) {
            ! $source->is_enabled => 'serverPaused',
            ! $sensor->is_enabled => 'disabled',
            $sensor->device->status === AssetStatus::Retired => 'serverRetired',
            $source instanceof HttpMeasurementSource && ! $source->credentialCurrent() => 'serverCredentialInvalid',
            $source instanceof MqttMeasurementSource && (! app(MqttConfiguration::class)->ready()
                || $source->instance_key !== app(MqttConfiguration::class)->instanceKey()) => 'serverFailed',
            default => 'enabled',
        };
        $rows = [
            [...self::link('serverChannel', $sensor->id), 'name' => $sensor->name, 'badge' => $status],
            ['label' => 'latestReading', 'badge' => 'server'.ucfirst(MeasurementHealth::status($sensor, $latest, $now)),
                ...($latest ? ['at' => $latest->observed_at->getTimestampMs()] : [])],
        ];
        foreach (['last_attempt_at' => 'serverLastAttempt', 'last_success_at' => 'serverLastSuccess', 'last_received_at' => 'serverLastReceived'] as $column => $label) {
            if (isset($source->$column)) {
                $rows[] = ['label' => $label, 'at' => $source->$column->getTimestampMs()];
            }
        }
        if (filled($source->last_error ?? null)) {
            $rows[] = ['label' => 'serverLastError', 'badge' => $this->failureLabel($source->last_error), 'warning' => true];
        }
        if ($page === 1) {
            if ($source instanceof HttpMeasurementSource && $source->expires_at) {
                $rows[] = ['label' => 'serverSourceExpires', 'at' => $source->expires_at->getTimestampMs()];
            }
            $versioned = $id.':'.$source->version;
            $rows[] = self::link('serverEditSource', $versioned);
            if ($status === 'enabled' && in_array($kind, ['home_assistant', 'homebridge'], true)) {
                $rows[] = self::link('serverCollectSource', $versioned);
            }
            if ($kind === 'http') {
                $rows[] = ['label' => 'serverRotateHttpHint'];
                if ($source->token_hash) {
                    $rows[] = [...self::link('serverRevokeHttp', $versioned), 'warning' => true];
                }
            }
            $rows[] = [...self::link('serverRemoveSource', $versioned), 'warning' => true];
        }
        $history = app(SourceInterruptions::class)->history($actor, $kind, $uuid, $page);
        foreach ($history as $incident) {
            $rows[] = [
                'label' => 'serverOutage', 'at' => CarbonImmutable::parse($incident['start'])->getTimestampMs(),
                'badge' => $this->failureLabel($incident['reason']), 'warning' => ! $incident['end'],
                'detail' => '×'.$incident['failures'],
            ];
            if ($incident['end']) {
                $rows[] = ['label' => 'serverResolved', 'at' => CarbonImmutable::parse($incident['end'])->getTimestampMs()];
            }
        }

        return ['subject' => $provider.' · '.$sensor->name, 'rows' => $rows, 'hasNext' => $history->hasMorePages()];
    }
}
