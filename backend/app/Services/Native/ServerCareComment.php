<?php

namespace App\Services\Native;

use App\Http\Resources\PlantResource;
use App\Http\Resources\StrainResource;
use App\Models\Document;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\InstanceSettings;
use App\Services\PlantInventory;
use App\Services\PlantTracking;
use Carbon\CarbonImmutable;
use Illuminate\Http\Request;
use IntlDateFormatter;

final class ServerCareComment
{
    public function expand(User $actor, Plant $plant, string $body, array $data, ?array $definition, ?Document $file): string
    {
        $now = isset($data['occurred_at']) ? CarbonImmutable::parse($data['occurred_at']) : CarbonImmutable::now('UTC');
        $iso = $now->format('Y-m-d\TH:i:s.v\Z');
        $kind = $data['action'] ?? (isset($data['type']) ? 'maintained' : 'watered');
        $context = ['action' => [
            'id' => $kind, 'kind' => $kind, 'name' => $definition['name'] ?? $kind,
            'occurredAt' => $iso, 'fromPhase' => $plant->phase, 'toPhase' => $definition['target'] ?? $plant->phase,
            'definition' => $definition, 'comment' => $data['comment'] ?? '',
            'type' => $data['type'] ?? null, 'maintenance' => ['type' => $data['type'] ?? null],
            'withProducts' => $data['with_products'] ?? null, 'choice' => isset($data['with_products']) ? ($data['with_products'] ? 'with' : 'without') : null,
            'harvestWeight' => $data['harvest_weight_grams'] ?? '', 'harvestWeightGrams' => $data['harvest_weight_grams'] ?? null,
            'attachments' => $file ? [['id' => $file->id, 'title' => $file->title, 'originalName' => $file->original_name,
                'mediaType' => $file->media_type, 'sizeBytes' => $file->size_bytes]] : [],
        ]];
        if (str_contains($body, 'action.inventory')) {
            $context['action']['inventory'] = $this->inventory($actor, $data);
        }
        if (str_contains($body, 'date.')) {
            $context['date'] = $this->dates($now, $iso);
        }
        if (str_contains($body, 'plant.')) {
            // Resolve authorized web resources, never arbitrary Eloquent fields or relationships.
            abort_unless($actor->can('view', $plant) && $actor->can('view', $plant->strain), 403);
            $request = Request::create('/')->setUserResolver(fn () => $actor);
            $plant->loadMissing(app(PlantTracking::class)->relations());
            $record = (new PlantResource($plant))->resolve($request);
            $record['strain'] = (new StrainResource($plant->strain))->resolve($request);
            $context['plant'] = json_decode(json_encode($record, JSON_THROW_ON_ERROR), true, flags: JSON_THROW_ON_ERROR);
        }

        // Match the web editor's one-pass expansion. Neither notes nor substitutions are parsed again.
        $text = $data['comment'] === null ? '' : $data['comment']."\n";
        $remaining = 2000 - mb_strlen($text);
        $expanded = preg_replace_callback('/{{\s*([A-Za-z][A-Za-z0-9_.]*)\s*}}/u', function ($match) use ($context, &$remaining) {
            $value = $this->value($context, $match[1]);
            $remaining -= mb_strlen($value);
            abort_if($remaining < 0, 422);

            return $value;
        }, $body);
        abort_if($expanded === null || mb_strlen($text.$expanded) > 2000 || blank($text.$expanded), 422);

        return $text.$expanded;
    }

    private function inventory(User $actor, array $data): array
    {
        $rows = $data['fertilizers'] ?? $data['substrates'] ?? [];
        $pot = $data['container'] ?? null;
        $liters = $data['water_liters'] ?? null;
        $inventory = ['waterLiters' => $liters, 'products' => [], 'container' => null];
        if (! $rows && ! $pot) {
            return $inventory;
        }
        abort_unless($actor->can('create', InventoryItem::class), 403);
        $ids = array_column($rows, 'inventory_item_id');
        if ($pot) {
            $ids[] = $pot['inventory_item_id'];
        }
        $items = InventoryItem::whereIn('id', $ids)->get()->keyBy('id');
        abort_unless($items->count() === count($ids), 409);
        foreach ($rows as $row) {
            $item = $items[$row['inventory_item_id']];
            $usage = ['inventoryItemId' => $item->id, 'name' => $item->name, 'unit' => $item->unit];
            if (isset($row['dose_per_liter'])) {
                abort_if($liters === null, 422);
                $usage['dosePerLiter'] = $row['dose_per_liter'];
                $usage['quantity'] = StockQuantity::format(PlantInventory::dosedUnits($row['dose_per_liter'], $liters));
            } else {
                $usage['quantity'] = $row['quantity'];
            }
            $inventory['products'][] = $usage;
        }
        if ($pot) {
            $item = $items[$pot['inventory_item_id']];
            $inventory['container'] = ['name' => $item->name, 'capacityLiters' => $item->capacity_liters, 'previous' => $pot['previous']];
        }

        return $inventory;
    }

    private function value(array $context, string $path): string
    {
        abort_if(substr_count($path, '.') > 12, 422);
        $value = $context;
        foreach (explode('.', $path) as $key) {
            abort_unless(is_array($value), 422);
            if ($key === 'length' && array_is_list($value)) {
                $value = count($value);

                continue;
            }
            abort_unless(array_key_exists($key, $value) && ! in_array($key, ['__proto__', 'prototype', 'constructor'], true), 422);
            $value = $value[$key];
        }
        if (is_array($value)) {
            abort_unless(array_is_list($value), 422);
            $names = array_map(fn ($entry) => is_array($entry) ? ($entry['name'] ?? '') : $this->scalar($entry), $value);

            return implode(', ', array_filter($names, fn ($name) => $name !== ''));
        }

        return $this->scalar($value);
    }

    private function scalar(mixed $value): string
    {
        return is_bool($value) ? ($value ? 'true' : 'false') : (string) $value;
    }

    private function dates(CarbonImmutable $now, string $iso): array
    {
        $settings = app(InstanceSettings::class)->get();
        $zone = config('app.display_timezone') ?? 'UTC';
        $date = $now->setTimezone($zone);
        $styles = ['localized-short' => IntlDateFormatter::SHORT, 'localized' => IntlDateFormatter::MEDIUM,
            'localized-long' => IntlDateFormatter::LONG, 'localized-full' => IntlDateFormatter::FULL];
        $locale = request()->getPreferredLanguage(['en', 'fr']);
        $day = isset($styles[$settings->date_format])
            ? (new IntlDateFormatter($locale, $styles[$settings->date_format], IntlDateFormatter::NONE, $zone))->format($date)
            : $date->format($settings->date_format);

        return ['today' => $day, 'now' => $day.' '.$date->format($settings->time_format === '12' ? 'h:i A' : 'H:i'), 'iso' => $iso];
    }
}
