<?php

namespace App\Services\Native;

use App\Http\Requests\RecordPlantActionRequest;
use App\Http\Requests\RecordPlantWateringRequest;
use App\Models\CommentTemplate;
use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\User;
use App\Services\FertilizerSchedule;
use App\Services\LifecycleDefinition;
use App\Services\LocationAccess;
use App\Services\PlantActions;
use App\Services\PlantChanges;
use App\Services\PlantInventory;
use App\Services\PlantWatering;
use Carbon\CarbonImmutable;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerPlantCare
{
    private const WATER = ['serverWaterPlant', 'serverFertilizePlant'];

    public const SCREENS = [
        'serverTemplatePicker', 'serverPlantActions', 'serverMaintainPlant', 'serverRecordStage', 'serverWeighPlant', ...self::WATER,
    ];

    public function __construct(
        private ServerPlants $plants, private LocationAccess $access, private PlantActions $actions,
        private ServerCareSelections $selections,
    ) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values, ?string $occurredAt = null): array
    {
        if ($screen === 'serverTemplatePicker') {
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);

            return $this->access->run($actor, fn () => $this->selections->templates(
                $this->plants->plant($actor, $id, editing: true), $page, $search
            ));
        }
        abort_if($page !== 1 || $search !== '' || ! in_array($screen, self::SCREENS, true), 422);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $values, $occurredAt) {
            if ($screen === 'serverPlantActions') {
                abort_if($values !== null, 422);

                $parts = explode(':', $id);
                $plant = $this->plants->plant($actor, $parts[0], editing: true);
                $menu = $this->menu($plant);
                if (count($parts) === 1) {
                    return $menu;
                }
                abort_unless(count($parts) === 2 && Str::isUuid($parts[1]), 422);
                $template = CommentTemplate::where('is_archived', false)->findOrFail($parts[1]);
                if (in_array($plant->phase, LifecycleDefinition::allowing('maintenance'), true)) {
                    $menu['rows'][] = ['screen' => 'serverMaintainPlant', 'id' => $plant->id.':'.$plant->version.':'.Str::uuid()];
                }
                foreach ($menu['rows'] as $i => $row) {
                    $menu['rows'][$i]['id'] .= ':'.$template->id;
                }
                array_unshift($menu['rows'], ['name' => $template->name, 'detail' => $template->body]);

                return $menu;
            }
            $parts = explode(':', $id);
            $maintenance = $screen === 'serverMaintainPlant';
            $expected = $maintenance ? 3 : 5;
            $preferred = count($parts) === $expected + 1 ? array_pop($parts) : null;
            abort_unless(count($parts) === $expected && ($preferred === null || Str::isUuid($preferred)), 422);
            [$uuid, $version, $settingsVersion, $action, $request] = $maintenance
                ? [$parts[0], $parts[1], null, 'maintained', $parts[2]] : $parts;
            $watering = in_array($screen, self::WATER, true);
            abort_unless(Str::isUuid($uuid) && Str::isUuid($request)
                && preg_match('/^[1-9]\d{0,9}$/D', $version) && ($maintenance || preg_match('/^[1-9]\d{0,9}$/D', $settingsVersion))
                && preg_match('/^[a-z][a-z0-9_]{0,31}$/D', $action) && $watering === ($action === 'watered'), 422);
            if ($values === null) {
                $plant = $this->plants->plant($actor, $uuid, editing: true);
                abort_unless($plant->version === (int) $version && ($maintenance || LifecycleDefinition::settings()->version === (int) $settingsVersion), 409);

                return $this->form($actor, $plant, $screen, $action, $preferred);
            }
            $data = $this->validated($screen, Arr::except($values, ['template', 'attachment']), (int) $version, $request, $action);
            $data = $this->selections->bind($data, $values);
            $data['occurred_at'] = $occurredAt;

            return DB::transaction(function () use ($actor, $uuid, $data, $settingsVersion, $watering, $maintenance) {
                $current = app(PlantChanges::class)->lockActor($actor);
                $plant = $this->plants->plant($current, $uuid, lock: true);
                abort_unless($current->can('update', $plant), 403);
                // PlantActions checks the original request fingerprint before a stale version
                // can be replayed. A retry must not depend on the new stage's recipe.
                if ($plant->version === $data['version']) {
                    $settings = LifecycleSetting::lockForUpdate()->findOrFail(1);
                    abort_if($plant->phase === 'archived' || (! $maintenance && $settings->version !== (int) $settingsVersion), 409);
                    request()->attributes->set('lifecycle.settings', $settings);
                    $definition = $maintenance ? null : $this->assertAvailable($plant, $data, $watering);
                    $data = $this->access->run($current, fn () => $this->selections->resolve($current, $plant, $data, $definition));
                } elseif ($maintenance && ! isset($data['comment_input'])) {
                    abort(409);
                }
                if ($maintenance) {
                    $this->actions->maintain($current, $plant, $data);
                } elseif ($watering) {
                    $this->actions->water($current, $plant, $data);
                } else {
                    $this->actions->action($current, $plant, $data);
                }

                return ['saved' => true];
            });
        });
    }

    public static function transition(array $action): array
    {
        $target = ServerPlants::stage($action['target']);
        $row = ['badge' => $target['label'] ?? '', 'detail' => $target['name'] ?? ''];
        $label = self::actionLabel($action);

        return $row + ['label' => $label, 'name' => $label === 'serverRecordStage' ? (($action['name'] ?? null) ?: $action['id']) : ''];
    }

    public static function actionLabel(array $action): string
    {
        static $known;
        $known ??= array_column(array_merge(...array_column(LifecycleDefinition::defaults(), 'actions')), 'id');

        return blank($action['name'] ?? null) && in_array($action['id'], $known, true)
            ? 'plantEvent_'.$action['id'] : 'serverRecordStage';
    }

    public static function waterLink(Plant $plant, bool $fertilized): array
    {
        return [
            'screen' => $fertilized ? 'serverFertilizePlant' : 'serverWaterPlant',
            'id' => $plant->id.':'.$plant->version.':'.LifecycleDefinition::settings()->version.':watered:'.Str::uuid(),
        ];
    }

    private function menu(Plant $plant): array
    {
        $key = $plant->id.':'.$plant->version.':'.LifecycleDefinition::settings()->version.':';
        $rows = [];
        $schedule = PlantWatering::schedule($plant);
        if ($schedule['status'] !== 'unavailable') {
            $plain = self::waterLink($plant, false);
            $fertilized = self::waterLink($plant, true);
            if ($schedule['status'] === 'flush') {
                $rows[] = $plain + ['badge' => 'serverFlush'];
            } else {
                $rows = $schedule['nextWithProducts'] ? [$fertilized, $plain] : [$plain, $fertilized];
            }
        }
        foreach (LifecycleDefinition::stageForPlant($plant)['actions'] ?? [] as $action) {
            $rows[] = self::transition($action) + [
                'screen' => $action['requires_harvest_weight'] ? 'serverWeighPlant' : 'serverRecordStage',
                'id' => $key.$action['id'].':'.Str::uuid(),
            ];
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows];
    }

    private function assertAvailable(Plant $plant, array $data, bool $watering): ?array
    {
        if ($watering) {
            $now = isset($data['occurred_at']) ? CarbonImmutable::parse($data['occurred_at']) : CarbonImmutable::now('UTC');
            abort_unless(PlantWatering::available($plant, $now), 409);
            abort_if($data['with_products'] && PlantWatering::duringFlush($plant, $now), 409);
            if (! empty($data['fertilizers'])) {
                $products = app(FertilizerSchedule::class)->forPlant($plant, $now)['products'];
                abort_if(array_diff(array_column($data['fertilizers'], 'inventory_item_id'), array_column($products, 'inventory_item_id')), 409);
            }

            return null;
        }
        $action = collect(LifecycleDefinition::stageForPlant($plant)['actions'] ?? [])->firstWhere('id', $data['action']);
        abort_unless($action && (bool) $action['requires_harvest_weight'] === array_key_exists('harvest_weight_grams', $data), 409);
        abort_if(array_diff(array_column($data['substrates'] ?? [], 'inventory_item_id'), array_column($action['substrates'] ?? [], 'inventory_item_id')), 409);
        if (isset($data['container'])) {
            abort_unless($data['container']['inventory_item_id'] === ($action['container_inventory_item_id'] ?? null), 409);
        }

        return $action;
    }

    private function form(User $actor, Plant $plant, string $screen, string $action, ?string $preferred): array
    {
        [$choices, $subjects] = $this->selections->choices($actor, $plant, $preferred);
        if ($screen === 'serverMaintainPlant') {
            abort_unless(in_array($plant->phase, LifecycleDefinition::allowing('maintenance'), true), 409);

            return ['subject' => $plant->displayName(), 'values' => ['careType' => '', 'comment' => ''] + $choices]
                + ($subjects ? ['subjects' => $subjects] : []);
        }
        $watering = in_array($screen, self::WATER, true);
        $values = ['comment' => '', 'confirm' => 'false'];
        if ($screen === 'serverWeighPlant') {
            $values['harvest_weight_grams'] = '';
        }
        $stageAction = $this->assertAvailable($plant, $values + ['action' => $action, 'with_products' => $screen === 'serverFertilizePlant'], $watering);
        $rows = $stageAction ? [self::transition($stageAction)] : [];
        if ($watering) {
            $values['water_liters'] = (string) (LifecycleDefinition::stage($plant->phase)['water_liters'] ?? '');
        }
        if ($screen !== 'serverWaterPlant' && $actor->can('create', InventoryItem::class)) {
            $initialCount = count($subjects);
            $options = app(PlantInventory::class)->options($actor, $plant, $watering ? null : $action);
            $products = $options['products'];
            if ($options['container']) {
                $products[] = $options['container'];
                if ($options['currentContainer']) {
                    $values['previous'] = 'keep';
                }
            }
            foreach ($products as $product) {
                $pot = ($options['container']['id'] ?? null) === $product['id'];
                if (! $product['available'] || ! $product['balances']) {
                    $rows[] = ['label' => 'serverStockMissing', 'name' => $product['name'] ?? '', 'warning' => true];

                    continue;
                }
                foreach ($product['balances'] as $balance) {
                    if (count($values) >= 20) {
                        $rows[] = ['label' => 'serverMoreStock', 'warning' => true];
                        break 2;
                    }
                    $key = ($pot ? 'pot' : 'qty').':'.$product['id'].':'.$balance['id'].':'.$product['unit'];
                    $subjects[$key] = Str::limit($product['name'].' · '.$balance['location']['name'].' · '.$balance['quantity'].' '.$product['unit'], 250);
                    $values[$key] = $pot ? 'false' : (count($product['balances']) === 1 ? (string) $product['quantity'] : '');
                }
            }
            if (count($subjects) > $initialCount) {
                $rows[] = ['label' => 'serverStockOptional'];
            }
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'values' => $values + $choices] + ($subjects ? ['subjects' => $subjects] : []);
    }

    private function validated(string $screen, array $values, int $version, string $request, string $action): array
    {
        abort_if(count($values) > 20, 422);
        if ($screen === 'serverMaintainPlant') {
            abort_if(array_diff_key($values, ['careType' => true, 'comment' => true]), 422);

            return ['version' => $version, ...$this->plants->maintenance($request, $values)];
        }
        $watering = in_array($screen, self::WATER, true);
        abort_unless(($values['confirm'] ?? null) === 'true' && isset($values['comment']), 422);
        $input = ['comment' => $values['comment'] === '' ? null : $values['comment'], 'version' => $version, 'request_id' => $request];
        unset($values['confirm'], $values['comment']);
        if ($watering) {
            abort_unless(isset($values['water_liters']), 422);
            $input['water_liters'] = $values['water_liters'] === '' ? null : str_replace(',', '.', $values['water_liters']);
            $input['with_products'] = $screen === 'serverFertilizePlant';
            unset($values['water_liters']);
        } else {
            $input['action'] = $action;
            if ($screen === 'serverWeighPlant') {
                abort_unless(isset($values['harvest_weight_grams']), 422);
                $input['harvest_weight_grams'] = str_replace(',', '.', $values['harvest_weight_grams']);
                unset($values['harvest_weight_grams']);
            }
        }
        $previous = $values['previous'] ?? 'keep';
        abort_if($watering && isset($values['previous']), 422);
        unset($values['previous']);
        foreach ($values as $key => $value) {
            abort_unless($screen !== 'serverWaterPlant' && is_string($key)
                && preg_match('/^(qty|pot):([a-f0-9-]{36}):([a-f0-9-]{36}):(piece|g|kg|l|ml|m)$/D', $key, $parts)
                && Str::isUuid($parts[2]) && Str::isUuid($parts[3]), 422);
            [, $type, $item, $balance, $unit] = $parts;
            $pair = ['inventory_item_id' => $item, 'balance_id' => $balance];
            if ($type === 'pot') {
                abort_if($watering || $unit !== 'piece' || ! in_array($value, ['true', 'false'], true), 422);
                if ($value === 'true') {
                    abort_if(isset($input['container']), 422);
                    $input['container'] = $pair + ['previous' => $previous === 'keep' ? null : $previous];
                }
            } elseif ($value !== '') {
                $input[$watering ? 'fertilizers' : 'substrates'][] = $pair + [
                    'unit' => $unit, ($watering ? 'dose_per_liter' : 'quantity') => str_replace(',', '.', $value),
                ];
            }
        }
        abort_if($previous !== 'keep' && ! isset($input['container']), 422);
        $rules = $watering ? (new RecordPlantWateringRequest)->rules() : RecordPlantActionRequest::create('/', 'POST', $input)->rules();

        return Validator::make($input, $rules)->validate();
    }
}
