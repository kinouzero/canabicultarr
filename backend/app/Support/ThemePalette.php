<?php

namespace App\Support;

class ThemePalette
{
    public const KEYS = ['canvas', 'surface', 'subtle', 'border', 'text', 'muted', 'accent', 'accentText', 'focus', 'success', 'warning', 'danger', 'info', 'overlay', 'actionWater', 'actionPlant', 'actionHarvest', 'actionMaintenance', 'actionEdit', 'actionMedia', 'actionLink', 'shadow', 'photoOverlay', 'photoText'];

    public static function resolve(?array $theme): array
    {
        return array_replace_recursive(self::defaults(), $theme ?? []);
    }

    public static function defaults(): array
    {
        return self::preset('botanical');
    }

    public static function preset(string $name): ?array
    {
        static $presets;
        $presets ??= json_decode(file_get_contents(resource_path('theme-presets.json')), true, 8, JSON_THROW_ON_ERROR);

        return isset($presets[$name]) ? ['preset' => $name, ...$presets[$name]] : null;
    }
}
