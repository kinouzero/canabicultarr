<?php

namespace App\Services;

use App\Models\LifecycleSetting;
use App\Models\Plant;
use Illuminate\Validation\ValidationException;

class LifecycleDefinition
{
    public const ICONS = ['seed', 'sprout', 'leaf', 'flower', 'pot', 'scissors', 'harvest', 'hanger', 'rack', 'jar', 'hourglass', 'archive', 'clock', 'water', 'humidity', 'light', 'fan', 'pump', 'sensor', 'box', 'camera', 'journal', 'message', 'bell', 'refresh', 'arrow'];

    public const CUTTING_STAGE = [
        'id' => 'cutting', 'name' => null, 'icon' => 'sprout',
        'watering' => false, 'maintenance' => false, 'flush' => false,
        'actions' => [[
            'id' => 'start_growth', 'name' => null, 'icon' => 'leaf',
            'target' => 'growth', 'requires_harvest_weight' => false,
        ]],
    ];

    public static function defaults(): array
    {
        $phases = ['planned', 'sowing', 'germination', 'growth', 'flowering', 'hanging_drying', 'rack_drying', 'curing', 'maturation', 'archived'];
        $icons = ['clock', 'seed', 'sprout', 'leaf', 'flower', 'hanger', 'rack', 'jar', 'hourglass', 'archive'];
        $actions = ['sow', 'plant', 'repot_growth', 'repot_flowering', 'harvest', 'transfer_to_rack', 'transfer_to_containers', 'start_maturation', 'archive'];
        $actionIcons = ['seed', 'sprout', 'pot', 'pot', 'harvest', 'rack', 'jar', 'hourglass', 'archive'];

        $stages = array_map(fn ($id, $i) => [
            'id' => $id, 'name' => null, 'icon' => $icons[$i],
            'watering' => $i >= 2 && $i <= 4, 'maintenance' => $i >= 2 && $i <= 4,
            'flush' => $id === 'flowering',
            'actions' => $i === 9 ? [] : [[
                'id' => $actions[$i], 'name' => null, 'icon' => $actionIcons[$i],
                'target' => $phases[$i + 1], 'requires_harvest_weight' => $id === 'curing',
            ]],
        ], $phases, array_keys($phases));

        // Cuttings enter on a separate branch. Germination still leads directly to growth.
        array_splice($stages, array_search('growth', $phases, true), 0, [self::CUTTING_STAGE]);

        return $stages;
    }

    public static function stages(): array
    {
        return self::settings()->stages;
    }

    public static function settings(): LifecycleSetting
    {
        $request = request();
        if (! $request->attributes->has('lifecycle.settings')) {
            $request->attributes->set('lifecycle.settings', LifecycleSetting::findOrFail(1));
        }

        return $request->attributes->get('lifecycle.settings');
    }

    public static function ids(): array
    {
        return array_column(self::stages(), 'id');
    }

    public static function stage(string $id, ?LifecycleSetting $settings = null): ?array
    {
        return collect(($settings ?? self::settings())->stages)->firstWhere('id', $id);
    }

    public static function stageForPlant(Plant $plant, ?LifecycleSetting $settings = null): ?array
    {
        $stage = self::stage($plant->phase, $settings);
        if ($stage && $plant->is_mother) {
            $stage['actions'] = array_values(array_filter($stage['actions'], fn ($action) => $action['target'] === $plant->phase));
        }

        return $stage;
    }

    public static function actions(string $phase): array
    {
        return self::stage($phase)['actions'] ?? [];
    }

    public static function nextAction(string $phase): ?array
    {
        return collect(self::actions($phase))->first(fn ($action) => $action['target'] !== $phase);
    }

    public static function action(string $id): ?array
    {
        foreach (self::stages() as $stage) {
            foreach ($stage['actions'] as $action) {
                if ($action['id'] === $id) {
                    return [...$action, 'from' => $stage['id']];
                }
            }
        }

        return null;
    }

    public static function allowing(string $capability): array
    {
        return array_column(array_filter(self::stages(), fn ($stage) => $stage[$capability]), 'id');
    }

    public static function durationKeys(): array
    {
        return [...array_values(array_diff(self::ids(), ['planned', 'archived'])), 'flush'];
    }

    public static function validate(array $stages, array $durations): void
    {
        $ids = array_column($stages, 'id');
        $fail = fn ($key = 'catalog.validation.workflow') => throw ValidationException::withMessages(['stages' => $key]);
        if (in_array('flush', $ids, true) || $ids[0] !== 'planned' || end($ids) !== 'archived' || count($ids) !== count(array_unique($ids))) {
            $fail();
        }
        $removed = array_diff(self::ids(), $ids);
        if (in_array('cutting', $removed, true) && Plant::withoutGlobalScopes()->where('is_mother', true)->exists()) {
            $fail('catalog.validation.stageInUse');
        }
        if ($removed && Plant::withoutGlobalScopes()->whereIn('phase', $removed)->exists()) {
            $fail('catalog.validation.stageInUse');
        }
        if (array_diff(array_keys($durations), [...array_diff($ids, ['planned', 'archived']), 'flush'])) {
            $fail();
        }
        $actions = [];
        $reserved = ['created', 'updated', 'imported', 'trello_comment', 'matured', 'watered', 'maintained', 'container_changed'];
        foreach ($stages as $stage) {
            if (in_array($stage['id'], ['planned', 'archived']) && ($stage['watering'] || $stage['maintenance'] || $stage['flush'])) {
                $fail();
            }
            if ($stage['flush'] && (! $stage['watering'] || ! isset($durations[$stage['id']]))) {
                $fail();
            }
            if ($stage['id'] === 'archived' && $stage['actions']) {
                $fail();
            }
            foreach ($stage['actions'] as $action) {
                if (! in_array($action['target'], $ids, true) || in_array($action['id'], [...$actions, ...$reserved], true)) {
                    $fail();
                }
                $actions[] = $action['id'];
            }
        }
        // Backward and skipping transitions are allowed; every stage must retain a route to archival.
        $canArchive = ['archived'];
        do {
            $previousCount = count($canArchive);
            foreach ($stages as $stage) {
                if (! in_array($stage['id'], $canArchive, true) && array_intersect(array_column($stage['actions'], 'target'), $canArchive)) {
                    $canArchive[] = $stage['id'];
                }
            }
        } while (count($canArchive) > $previousCount);
        if (array_diff($ids, $canArchive)) {
            $fail();
        }
    }
}
