<?php

namespace App\Services\Native;

use App\Http\Requests\SaveLifecycleSettingsRequest;
use App\Models\LifecycleSetting;
use App\Models\User;
use App\Services\LifecycleDefinition;
use App\Services\LifecycleRelocation;
use App\Services\LocationAccess;
use App\Services\LocationOptions;
use App\Services\PlantChanges;
use App\Services\StrainCatalog;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerStageSettings
{
    public const SCREENS = [
        ...ServerStageProducts::READ, ...ServerStageProducts::WRITE,
        'serverStageSummary', 'serverStageOptions', 'serverStagePlaces', 'serverStageDestination',
        'serverTransitionTargets', 'serverEditTransition', 'serverRemoveTransition', 'serverInsertStage', 'serverRemoveStage',
    ];

    public function __construct(private StrainCatalog $catalog, private LocationAccess $access, private LocationOptions $locations) {}

    public static function links(User $actor): array
    {
        return [];
    }

    private function authorize(User $actor): void
    {
        Gate::forUser($actor)->authorize('lifecycle.manage');
        $this->access->assertGlobal($actor);
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        $this->authorize($actor);
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        abort_if(! in_array($screen, ['serverStagePlaces', 'serverPeriodPicker'], true) && ($page !== 1 || $search !== ''), 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->panel($actor, $screen, $id, $page, $search, null));
        }
        abort_if(($values['confirm'] ?? null) !== 'true' ||
            in_array($screen, [...ServerStageProducts::READ, 'serverStageSummary', 'serverStagePlaces', 'serverTransitionTargets'], true), 422);

        return DB::transaction(function () use ($actor, $screen, $id, $values) {
            $current = app(PlantChanges::class)->lockActor($actor);
            $this->access->clear();
            $this->authorize($current);

            return $this->access->run($current, fn () => $this->panel($current, $screen, $id, 1, '', $values));
        });
    }

    private function panel(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        $settings = $values === null ? $this->catalog->settings() : LifecycleSetting::lockForUpdate()->findOrFail(1);
        $parts = explode(':', $id);
        $key = array_shift($parts);
        $stages = $settings->stages;
        $index = array_search($key, array_column($stages, 'id'), true);
        abort_if($index === false, 404);
        $stage = $stages[$index];

        // A parent is reloaded with its original navigation ID after a child has changed the version.
        // Only read-only menus may refresh their links this way. Every editor requires that exact version.
        if ($screen === 'serverStageSummary') {
            abort_unless(count($parts) === 1 && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[0]), 422);

            return $this->summary($settings, $stage);
        }
        abort_if($key === 'archived', 422);
        if (in_array($screen, ServerStageProducts::READ, true)) {
            return app(ServerStageProducts::class)->read($actor, $screen, $parts, $page, $search, $settings, $stage);
        }
        if ($screen === 'serverStagePlaces') {
            abort_if($parts !== [], 422);

            return $this->places($actor, $settings, $stage, $page, $search);
        }
        if ($screen === 'serverTransitionTargets') {
            abort_unless(count($parts) === 1, 422);

            return $this->targets($settings, $stage, $parts[0]);
        }
        abort_unless(array_shift($parts) === (string) $settings->version, 409);
        if (in_array($screen, ['serverInsertStage', 'serverRemoveStage'], true)) {
            return $this->changeStages($actor, $settings, $index, $screen, $parts, $values);
        }
        if (in_array($screen, ServerStageProducts::WRITE, true)) {
            $form = app(ServerStageProducts::class)->edit($actor, $screen, $parts, $stage, $values);
            if ($values === null) {
                return $form;
            }
            $stages[$index] = $stage;

            return $this->persist($actor, $settings, $stages);
        }
        $rows = [self::stageLabel($stage)];
        $fields = ['confirm' => 'false'];
        if ($screen === 'serverStageOptions') {
            abort_if($parts !== [] || $key === 'planned', 422);
            $fields += ['name' => $stage['name'] ?? '', 'icon' => $stage['icon'],
                'water_liters' => (string) ($stage['water_liters'] ?? '')];
            foreach (['watering', 'maintenance', 'flush'] as $option) {
                $fields[$option] = $stage[$option] ? 'true' : 'false';
            }
            if (! empty($stage['fertilizer_periods'])) {
                $rows[] = ['label' => 'serverStageRecipeHint'];
            }
        } elseif ($screen === 'serverStageDestination') {
            if ($parts === ['none']) {
                $rows[] = ['label' => 'serverNoDestination'];
                $stage['target_location'] = null;
            } else {
                abort_unless(count($parts) === 2 && in_array($parts[0], ['site', 'room', 'zone'], true) && Str::isUuid($parts[1]), 422);
                $place = $this->locations->find(...$parts);
                $stage['target_location'] = ['type' => $place->kind, 'id' => $place->id];
                abort_unless($this->access->allows($actor, $stage['target_location']), 403);
                $rows[] = $this->placeLabel($place);
                if ($values !== null) {
                    // Destinations must still exist even if relocation is currently switched off.
                    app(LifecycleRelocation::class)->validate($actor, [$stage]);
                }
            }
        } else {
            $edit = $screen === 'serverEditTransition';
            abort_unless(count($parts) === ($edit ? 2 : 1), 422);
            $adding = $parts[0] === '-';
            abort_if($adding && ! $edit, 422);
            $action = $this->action($stage, $parts[0]);
            $rows[] = $adding ? ['label' => 'serverAddTransition'] : $this->actionLabel($action);
            if ($edit) {
                $target = LifecycleDefinition::stage($parts[1], $settings) ?? abort(404);
                $rows[] = self::stageLabel($target);
                $fields += ['name' => $action['name'] ?? '', 'icon' => $action['icon'] ?? 'arrow',
                    'requires_harvest_weight' => ! empty($action['requires_harvest_weight']) ? 'true' : 'false'];
            } else {
                abort_if(count($stage['actions']) < 2, 422);
                $rows[] = ['label' => 'serverRemoveTransitionHint', 'warning' => true];
            }
        }

        if ($values === null) {
            return ['rows' => $rows, 'values' => $fields];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        if ($screen === 'serverStageOptions') {
            $stage['name'] = $this->name($values, in_array($key, array_column(LifecycleDefinition::defaults(), 'id'), true));
            $stage['icon'] = $values['icon'];
            foreach (['watering', 'maintenance', 'flush'] as $option) {
                $stage[$option] = $this->flag($values[$option]);
            }
            $liters = str_replace(',', '.', trim($values['water_liters']));
            $stage['water_liters'] = $stage['watering'] && $liters !== '' ? $liters : null;
        } elseif ($screen === 'serverEditTransition') {
            $position = $adding ? count($stage['actions']) : array_search($action['id'], array_column($stage['actions'], 'id'), true);
            $canResetName = ! $adding && ServerPlantCare::actionLabel(['id' => $action['id']]) !== 'serverRecordStage';
            $stage['actions'][$position] = [
                ...$action, 'id' => $action['id'] ?? 'a_'.bin2hex(random_bytes(12)),
                'target' => $target['id'], 'icon' => $values['icon'], 'name' => $this->name($values, $canResetName),
                'requires_harvest_weight' => $this->flag($values['requires_harvest_weight']),
            ];
        } elseif ($screen === 'serverRemoveTransition') {
            $stage['actions'] = array_values(array_filter($stage['actions'], fn ($item) => $item['id'] !== $action['id']));
        }
        $stages[$index] = $stage;

        return $this->persist($actor, $settings, $stages);
    }

    public static function removable(array $stage): bool
    {
        return ! in_array($stage['id'], array_column(LifecycleDefinition::defaults(), 'id'), true)
            && count($stage['actions']) === 1 && $stage['actions'][0]['target'] !== $stage['id'];
    }

    private function changeStages(User $actor, LifecycleSetting $settings, int $index, string $screen, array $parts, ?array $values): array
    {
        $stages = $settings->stages;
        $durations = $settings->durations;
        $stage = $stages[$index];
        $insert = $screen === 'serverInsertStage';
        $fields = ['confirm' => 'false'];
        $rows = [self::stageLabel($stage)];
        if ($insert) {
            abort_if(count($parts) !== 1 || $parts[0] === '-' || count($stages) >= 32, 422);
            $action = $this->action($stage, $parts[0]);
            $fields += ['name' => '', 'icon' => 'leaf', 'days' => '', 'action' => ''];
            $rows[] = $this->actionLabel($action);
            $rows[] = ['label' => 'serverInsertStageHint'];
        } else {
            abort_if($parts !== [] || ! self::removable($stage), 422);
            $action = $stage['actions'][0];
            $rows[] = ['label' => 'serverRemoveStageHint', 'warning' => true];
        }
        $rows[] = self::stageLabel(collect($stages)->firstWhere('id', $action['target']));
        if ($values === null) {
            return ['rows' => $rows, 'values' => $fields];
        }
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        if ($insert) {
            $id = 's_'.bin2hex(random_bytes(10));
            $position = array_search($action['id'], array_column($stage['actions'], 'id'), true);
            $stages[$index]['actions'][$position]['target'] = $id;
            $new = [
                'id' => $id, 'name' => $this->name($values, false), 'icon' => $values['icon'],
                'watering' => false, 'maintenance' => false, 'flush' => false,
                'actions' => [[
                    'id' => 'a_'.bin2hex(random_bytes(12)), 'target' => $action['target'], 'icon' => $values['icon'],
                    'name' => $this->name(['name' => $values['action']], false), 'requires_harvest_weight' => false,
                ]],
            ];
            array_splice($stages, $index + 1, 0, [$new]);
            if (trim($values['days']) !== '') {
                $durations[$id] = $values['days'];
            }
        } else {
            unset($durations[$stage['id']]);
            array_splice($stages, $index, 1);
            foreach ($stages as $i => $source) {
                foreach ($source['actions'] as $j => $edge) {
                    if ($edge['target'] === $stage['id']) {
                        $stages[$i]['actions'][$j]['target'] = $action['target'];
                    }
                }
            }
        }

        return $this->persist($actor, $settings, $stages, $durations);
    }

    private function persist(User $actor, LifecycleSetting $settings, array $stages, ?array $durations = null): array
    {
        $data = Validator::make(['stages' => $stages, 'durations' => $durations ?? $settings->durations, 'version' => $settings->version],
            (new SaveLifecycleSettingsRequest)->rules())->validate();
        $this->catalog->saveSettings($actor, $data);

        return ['saved' => true];
    }

    private function name(array $values, bool $optional): ?string
    {
        $name = trim($values['name']);
        abort_if(! $optional && $name === '', 422);

        return $name === '' ? null : $name;
    }

    private function flag(string $value): bool
    {
        abort_unless(in_array($value, ['true', 'false'], true), 422);

        return $value === 'true';
    }

    public static function stageLabel(array $stage): array
    {
        if (filled($stage['name'])) {
            return ['name' => $stage['name']];
        }

        return in_array($stage['id'], array_column(LifecycleDefinition::defaults(), 'id'), true)
            ? ['label' => $stage['id']] : ['name' => $stage['id']];
    }

    private function actionLabel(array $action): array
    {
        return filled($action['name']) ? ['name' => $action['name']] : ['label' => ServerPlantCare::actionLabel($action)];
    }

    private function summary(LifecycleSetting $settings, array $stage): array
    {
        $key = $stage['id'];
        $id = $key.':'.$settings->version;
        $rows = [self::stageLabel($stage)];
        if (! in_array($key, ['planned', 'archived'], true)) {
            $rows[] = isset($settings->durations[$key]) ? [
                'screen' => 'serverStage', 'label' => 'stageDuration', 'id' => $id,
                'detail' => (string) $settings->durations[$key],
            ] : ['label' => 'serverIndefiniteStage'];
            $rows[] = ['screen' => 'serverStageOptions', 'id' => $id];
            if ($stage['watering']) {
                $rows[] = ['screen' => 'serverStagePeriods', 'id' => $key, 'detail' => (string) count($stage['fertilizer_periods'] ?? [])];
            }
            foreach (['watering', 'maintenance', 'flush'] as $option) {
                $rows[] = ['label' => $option === 'flush' ? 'serverFlush' : $option,
                    'badge' => $stage[$option] ? 'serverEnabled' : 'serverDisabled'];
            }
        }
        if ($key === 'archived') {
            return ['rows' => $rows];
        }
        $place = $stage['target_location'] ?? null;
        $current = $place ? $this->locations->search(['search' => $place['type'].':'.$place['id'], 'page' => 1])->first() : null;
        $rows[] = ['screen' => 'serverStagePlaces', 'id' => $key, ...($current
            ? ['detail' => $this->placeLabel($current)['name']]
            : ['badge' => $place ? 'serverMissing' : 'serverNoDestination'])];
        $rows[] = ['label' => 'serverAutomaticRelocation', 'badge' => $settings->automatic_relocation ? 'serverEnabled' : 'serverDisabled'];
        foreach ($stage['actions'] as $action) {
            $target = self::stageLabel(LifecycleDefinition::stage($action['target'], $settings));
            $rows[] = ['screen' => 'serverTransitionTargets', 'id' => $key.':'.$action['id'],
                ...$this->actionLabel($action), 'detail' => $target['name'] ?? '', 'badge' => $target['label'] ?? ''];
            if (count($stage['actions']) > 1) {
                $rows[] = ['screen' => 'serverRemoveTransition', 'id' => $id.':'.$action['id'], 'label' => 'serverRemoveTransition',
                    'name' => $action['name'] ?? '', 'badge' => ServerPlantCare::actionLabel($action), 'warning' => true];
            }
        }
        if (count($stage['actions']) < 12) {
            $rows[] = ['screen' => 'serverTransitionTargets', 'id' => $key.':-', 'label' => 'serverAddTransition'];
        }

        return ['rows' => $rows];
    }

    private function action(array $stage, string $key): array
    {
        if ($key === '-') {
            abort_if(count($stage['actions']) >= 12, 409);

            return [];
        }

        return collect($stage['actions'])->firstWhere('id', $key) ?? abort(404);
    }

    private function targets(LifecycleSetting $settings, array $stage, string $key): array
    {
        // A successful last addition reloads the picker, which can no longer offer another target.
        if ($key === '-' && count($stage['actions']) >= 12) {
            return $this->summary($settings, $stage);
        }
        $action = $this->action($stage, $key);
        $rows = [self::stageLabel($stage), ['label' => 'serverTransitionHint']];
        if ($action) {
            $rows[] = $this->actionLabel($action);
            if (count($settings->stages) < 32) {
                $rows[] = ['screen' => 'serverInsertStage', 'id' => $stage['id'].':'.$settings->version.':'.$key];
            }
        }
        foreach ($settings->stages as $target) {
            $rows[] = ['screen' => 'serverEditTransition', 'id' => implode(':', [
                $stage['id'], $settings->version, $key, $target['id'],
            ]), ...self::stageLabel($target), ...(($action['target'] ?? null) === $target['id'] ? ['badge' => 'serverCurrentTarget'] : [])];
        }

        return ['rows' => $rows];
    }

    private function places(User $actor, LifecycleSetting $settings, array $stage, int $page, string $search): array
    {
        $prefix = $stage['id'].':'.$settings->version.':';
        $rows = [];
        if ($page === 1 && $search === '' && ! empty($stage['target_location'])) {
            $rows[] = ['screen' => 'serverStageDestination', 'id' => $prefix.'none', 'label' => 'serverNoDestination'];
        }
        $places = $this->locations->search(['search' => $search, 'page' => $page, 'per_page' => 20]);
        $this->access->prepare($actor, $places);
        foreach ($places as $place) {
            if ($this->access->allows($actor, ['type' => $place->kind, 'id' => $place->id])) {
                $rows[] = ['screen' => 'serverStageDestination', 'id' => $prefix.$place->kind.':'.$place->id,
                    ...$this->placeLabel($place),
                    ...(($stage['target_location']['id'] ?? null) === $place->id ? ['badge' => 'serverCurrentTarget'] : [])];
            }
        }

        return ['rows' => $rows, 'hasNext' => $places->hasMorePages(), 'searchable' => true];
    }

    private function placeLabel(object $place): array
    {
        return ['label' => 'server'.ucfirst($place->kind),
            'name' => implode(' › ', array_filter([$place->site_name, $place->room_name, $place->zone_name], filled(...)))];
    }
}
