<?php

namespace Tests\Feature;

use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Services\Inventory;
use App\Services\InventoryAnalysis;
use App\Services\LocationAccess;
use App\Services\PlantTracking;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Tests\TestCase;

class PlantInventoryTest extends TestCase
{
    use RefreshDatabase;

    private User $admin;

    private Site $site;

    private StorageLocation $storage;

    private Plant $plant;

    protected function setUp(): void
    {
        parent::setUp();
        // Exercise watering on an explicitly configured stage; sowing is disabled by default.
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        $stages[1]['watering'] = true;
        $settings->update(['stages' => $stages]);
        $this->admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->storage = StorageLocation::create(['name' => 'Care supplies']);
        $this->site = Site::create(['name' => 'Synthetic stock site']);
        $this->actingAs($this->admin);
        $this->plant = app(PlantTracking::class)->create($this->admin, ['name' => 'Synthetic plant', 'strain_id' => Strain::create(['name' => 'Synthetic strain'])->id, 'request_id' => (string) Str::uuid(), 'location' => ['type' => 'site', 'id' => $this->site->id]]);
    }

    private function item(string $type, string $quantity = '100', string $unit = 'ml', ?string $capacity = null, ?StorageLocation $storage = null): InventoryItem
    {
        $item = InventoryItem::create(['name' => 'Synthetic '.$type, 'type' => $type, 'unit' => $unit, 'capacity_liters' => $capacity]);
        app(Inventory::class)->record($this->admin, $item, ['kind' => 'receipt', 'quantity' => $quantity, 'version' => 1, 'request_id' => (string) Str::uuid(), 'reason' => 'Synthetic opening stock', 'destination' => ['id' => ($storage ?? $this->storage)->id]]);

        return $item->fresh();
    }

    private function usage(InventoryItem $item, string $quantity, bool $watering = true): array
    {
        return ['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->firstOrFail()->id, 'unit' => $item->unit, $watering ? 'dose_per_liter' : 'quantity' => $quantity];
    }

    private function watering(array $extra = []): array
    {
        return ['version' => $this->plant->fresh()->version, 'request_id' => (string) Str::uuid(), 'with_products' => true, ...$extra];
    }

    private function action(string $id, array $extra = [])
    {
        return $this->postJson('/api/v1/plants/'.$this->plant->id.'/actions', ['action' => $id, 'version' => $this->plant->fresh()->version, 'request_id' => (string) Str::uuid(), ...$extra]);
    }

    public function test_stage_recipes_default_volume_and_action_products_are_validated_and_loaded(): void
    {
        $fertilizer = $this->item('fertilizer');
        $substrate = $this->item('substrate', '100', 'l');
        $pot = $this->item('container', '3', 'piece', '5');
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        $stages[1]['water_liters'] = '1.5';
        $stages[1]['fertilizer_periods'] = [['id' => (string) Str::uuid(), 'name' => null, 'unit' => 'days', 'start' => 0, 'end' => null, 'products' => [['inventory_item_id' => $fertilizer->id, 'dose_per_liter' => '2.5']]]];
        $stages[1]['actions'][0]['substrates'] = [['inventory_item_id' => $substrate->id, 'quantity' => '5']];
        $stages[1]['actions'][0]['container_inventory_item_id'] = $pot->id;
        $this->patchJson('/api/v1/lifecycle-settings', ['version' => $settings->version, 'durations' => $settings->durations, 'stages' => $stages])->assertOk();
        $this->getJson('/api/v1/plants/'.$this->plant->id.'/consumables')->assertOk()->assertJsonPath('data.waterLiters', '1.5')->assertJsonPath('data.products.0.quantity', '2.5')->assertJsonPath('data.products.0.balances.0.quantity', '100.000');
        $this->getJson('/api/v1/plants/'.$this->plant->id.'/consumables?action=plant')->assertOk()->assertJsonPath('data.products.0.id', $substrate->id)->assertJsonPath('data.container.capacityLiters', '5.000');
        $stages[1]['fertilizer_periods'][0]['products'][0]['inventory_item_id'] = $substrate->id;
        $this->patchJson('/api/v1/lifecycle-settings', ['version' => $settings->fresh()->version, 'durations' => $settings->durations, 'stages' => $stages])->assertUnprocessable();
        $stages[1]['fertilizer_periods'][0]['products'][0]['inventory_item_id'] = $fertilizer->id;
        $stages[1]['fertilizer_periods'][0]['products'][] = $stages[1]['fertilizer_periods'][0]['products'][0];
        $this->patchJson('/api/v1/lifecycle-settings', ['version' => $settings->fresh()->version, 'durations' => $settings->durations, 'stages' => $stages])->assertUnprocessable();
    }

    public function test_revising_an_action_keeps_the_original_and_reconciles_only_the_difference(): void
    {
        $item = $this->item('fertilizer');
        $base = '/api/v1/plants/'.$this->plant->id;
        $payload = $this->watering(['comment' => 'Original', 'water_liters' => '2', 'fertilizers' => [$this->usage($item, '3')]]);
        $this->postJson($base.'/waterings', $payload)->assertOk();
        $event = $this->plant->events()->where('kind', 'watered')->sole();
        $url = $base.'/events/'.$event->id.'/revisions';
        $data = ['version' => $this->plant->fresh()->version, 'water_liters' => '1.5', 'reason' => 'Wrong volume', 'comment' => 'Corrected'];
        $this->postJson($url, ['reason' => 'No change', 'version' => $data['version'], 'water_liters' => '2.000'])->assertUnprocessable();
        $this->postJson($url, $data)->assertNoContent();
        $this->postJson($url, $data)->assertConflict();
        $this->assertSame(95500, $item->fresh()->total_units);
        $this->assertSame(95500, $item->balances()->sole()->quantity_units);
        $this->assertSame('Original', $event->fresh()->comment);
        $this->getJson($base.'/events')->assertOk()->assertJsonPath('data.0.comment', 'Corrected')
            ->assertJsonPath('data.0.occurredAt', $event->occurred_at->toISOString())
            ->assertJsonPath('data.0.watering.fertilizers.0.quantity', '4.500');
        $this->getJson($url)->assertOk()->assertJsonPath('data.0.reason', 'Wrong volume')
            ->assertJsonPath('data.0.previous.watering.water_liters', '2')->assertJsonPath('data.0.corrected.watering.water_liters', '1.5');
        $this->assertSame('4.500', app(InventoryAnalysis::class)->read(30)['consumption'][0]['quantity']);

        $data['version']++;
        $this->postJson($url, [...$data, 'with_products' => false])->assertNoContent();
        $this->assertSame(100000, $item->fresh()->total_units);
        $this->assertCount(0, app(InventoryAnalysis::class)->read(30)['consumption']);
        $this->getJson($base.'/events')->assertJsonPath('data.0.watering.withProducts', false)
            ->assertJsonCount(0, 'data.0.watering.fertilizers')->assertJsonCount(0, 'data.0.snapshot.watering.fertilizers')
            ->assertJsonPath('data.0.watering.restorableFertilizers.0.dosePerLiter', '3.000');
        $data['version']++;
        $this->postJson($url, [...$data, 'with_products' => true])->assertNoContent();
        $this->assertSame(95500, $item->fresh()->total_units);
        $this->assertSame('4.500', app(InventoryAnalysis::class)->read(30)['consumption'][0]['quantity']);
        $this->postJson($base.'/waterings', $payload)->assertOk();
        $this->assertSame(95500, $item->fresh()->total_units);
    }

    public function test_editors_without_inventory_rights_can_only_correct_unrelated_fields(): void
    {
        $item = $this->item('fertilizer');
        $base = '/api/v1/plants/'.$this->plant->id;
        $this->postJson($base.'/waterings', $this->watering(['water_liters' => '1', 'fertilizers' => [$this->usage($item, '2')]]))->assertOk();
        $event = $this->plant->events()->where('kind', 'watered')->sole();
        $url = $base.'/events/'.$event->id.'/revisions';
        $editor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $this->actingAs($editor)->getJson($base)->assertOk()->assertJsonPath('data.canConsume', false);
        $data = ['reason' => 'Entry error', 'version' => $this->plant->fresh()->version];
        $this->postJson($url, [...$data, 'water_liters' => '2'])->assertForbidden();
        $this->postJson($url, [...$data, 'comment' => 'Fixed'])->assertNoContent();
        $this->assertSame(98000, $item->fresh()->total_units);
        $this->plant->update(['phase' => 'archived']);
        $this->getJson($base)->assertOk()->assertJsonPath('data.canManage', false)->assertJsonPath('data.canReviewCorrections', true);
        $this->getJson($url)->assertOk()->assertJsonPath('data.0.corrected.comment', 'Fixed');
        $this->postJson($url, ['reason' => 'Archived', 'version' => $this->plant->fresh()->version, 'comment' => 'Too late'])->assertConflict();
        $this->assertDatabaseCount('plant_event_revisions', 1);
    }

    public function test_later_physical_count_prevents_overwriting_stock_but_allows_a_note(): void
    {
        $item = $this->item('fertilizer');
        $base = '/api/v1/plants/'.$this->plant->id;
        $this->postJson($base.'/waterings', $this->watering(['water_liters' => '2', 'fertilizers' => [$this->usage($item, '3')]]))->assertOk();
        $event = $this->plant->events()->where('kind', 'watered')->sole();
        $url = $base.'/events/'.$event->id.'/revisions';
        app(Inventory::class)->record($this->admin, $item, [
            'kind' => 'count', 'quantity' => '90', 'version' => $item->fresh()->version,
            'request_id' => (string) Str::uuid(), 'reason' => 'Physical count', 'destination' => ['id' => $this->storage->id],
        ]);
        $data = ['reason' => 'Entry error', 'version' => $this->plant->fresh()->version];
        $this->postJson($url, [...$data, 'water_liters' => '1'])->assertConflict()->assertJsonPath('error.code', 'plants.correction.recounted');
        $this->postJson($url, [...$data, 'comment' => 'Fixed'])->assertNoContent();
        $this->assertSame(90000, $item->fresh()->total_units);
        $this->assertDatabaseCount('plant_event_revisions', 1);
    }

    public function test_invalid_or_unauthorized_revisions_cannot_partially_change_stock_or_history(): void
    {
        $items = collect([$this->item('fertilizer'), $this->item('fertilizer')])->sortBy('id')->values();
        $base = '/api/v1/plants/'.$this->plant->id;
        $payload = $this->watering(['water_liters' => '1', 'fertilizers' => [$this->usage($items[0], '1'), $this->usage($items[1], '2')]]);
        $this->postJson($base.'/waterings', $payload)->assertOk();
        $event = $this->plant->events()->where('kind', 'watered')->sole();
        $url = $base.'/events/'.$event->id.'/revisions';
        $data = ['version' => $this->plant->fresh()->version, 'water_liters' => '60', 'reason' => 'Fix amount'];
        $this->postJson($url, [...$data, 'reason' => ' '])->assertUnprocessable();
        $this->postJson($url, [...$data, 'amounts' => [['movement_id' => (string) Str::uuid(), 'value' => '1']]])->assertUnprocessable();
        $this->postJson($url, $data)->assertConflict();
        $this->assertSame(99000, $items[0]->fresh()->total_units);
        $this->assertSame(98000, $items[1]->fresh()->total_units);
        $this->assertSame($data['version'], $this->plant->fresh()->version);
        $this->actingAs(User::factory()->create())->getJson($url)->assertForbidden();
        $this->postJson($url, $data)->assertForbidden();
        $this->assertDatabaseCount('plant_event_revisions', 0);
        $this->assertDatabaseCount('plant_stock_adjustments', 0);
    }

    public function test_watering_uses_exact_doses_records_history_and_retries_without_double_consumption(): void
    {
        $item = $this->item('fertilizer');
        $payload = $this->watering(['water_liters' => '1.5', 'fertilizers' => [$this->usage($item, '2.333')]]);
        $url = '/api/v1/plants/'.$this->plant->id.'/waterings';
        $this->postJson($url, $payload)->assertOk();
        $this->assertSame(96500, $item->fresh()->total_units);
        $this->postJson($url, $payload)->assertOk();
        $this->assertSame(96500, $item->fresh()->total_units);
        $this->assertSame(1, PlantEvent::where('kind', 'watered')->count());
        $this->getJson('/api/v1/plants/'.$this->plant->id.'/events')->assertOk()->assertJsonPath('data.0.watering.waterLiters', '1.5')->assertJsonPath('data.0.watering.fertilizers.0.quantity', '3.500');
        $payload['water_liters'] = '2';
        $this->postJson($url, $payload)->assertConflict();
    }

    public function test_offline_recipe_uses_allowed_balances_and_retries_without_double_consumption(): void
    {
        $product = $this->item('fertilizer', '4');
        $other = $this->item('fertilizer', '10');
        $private = StorageLocation::create(['name' => 'Private shelf']);
        app(Inventory::class)->record($this->admin, $product, [
            'kind' => 'receipt', 'quantity' => '20', 'version' => $product->version, 'request_id' => (string) Str::uuid(),
            'reason' => 'Fixture stock', 'destination' => ['id' => $private->id],
        ]);
        $usage = [...$this->usage($product, '2.500'), 'balance_id' => $product->balances()->where('storage_location_id', $this->storage->id)->firstOrFail()->id];
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        $stages[1]['water_liters'] = '1.000';
        $stages[1]['fertilizer_periods'] = [[
            'id' => (string) Str::uuid(), 'name' => null, 'unit' => 'days', 'start' => 0, 'end' => null,
            'products' => [['inventory_item_id' => $product->id, 'dose_per_liter' => '2.000']],
        ]];
        $settings->update(['stages' => $stages]);
        $competingPlant = app(PlantTracking::class)->create($this->admin, [
            'name' => 'Competing plant', 'strain_id' => $this->plant->strain_id, 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $this->site->id],
        ]);
        $grower = User::factory()->create([
            'permission_role_ids' => [AccessProfileSeeder::defaultProfile('cultivation_manager')->id],
            'inventory_location_access' => [$this->storage->id],
        ]);
        $this->actingAs($grower);
        $base = 'https://localhost/api/v1/account/mobile-devices';
        $code = $this->postJson($base.'/pairing')->assertCreated()->json('data.code');
        $device = $this->postJson($base.'/redeem', ['code' => $code, 'label' => 'Phone'])->assertCreated()->json('data.id');
        $version = $this->getJson($base.'/offline-sites')->assertOk()->json('data.version');
        $catalog = $this->getJson($base.'/offline-plants?version='.$version)->assertOk()
            ->assertJsonCount(2, 'data.plants');
        $savedPlants = collect($catalog->json('data.plants'))->keyBy('id');
        $this->assertSame('1.000', $savedPlants[$this->plant->id]['waterLiters']);
        foreach ($savedPlants as $savedPlant) {
            $recipe = $savedPlant['wateringRecipe']['products'][0];
            $this->assertSame('2.000', $recipe['dose']);
            $this->assertCount(1, $recipe['balances']);
            $this->assertSame($usage['balance_id'], $recipe['balances'][0]['id']);
        }
        $this->assertStringNotContainsString($private->name, $catalog->getContent());
        $url = $base.'/offline-watering/'.$this->plant->id;
        $input = $this->watering([
            'water_liters' => '1.500', 'fertilizers' => [$usage], 'occurred_at' => now()->toISOString(),
            'account_id' => $grower->uuid, 'device_id' => $device,
        ]);
        $competingDraft = [
            ...$input, 'request_id' => (string) Str::uuid(), 'version' => $savedPlants[$competingPlant->id]['version'],
        ];
        $this->postJson($url, [...$input, 'fertilizers' => [$this->usage($other, '1')]])->assertConflict()
            ->assertJsonPath('error.code', 'offlinePlants.recipeChanged');
        $this->postJson($url, $input)->assertOk();
        $this->postJson($url, $input)->assertOk();
        $this->assertSame(20250, $product->fresh()->total_units);
        $this->assertSame(1, $this->plant->events()->where('kind', 'watered')->count());
        $this->postJson($base.'/offline-watering/'.$competingPlant->id, $competingDraft)
            ->assertUnprocessable()->assertJsonPath('errors.stock.0', 'plants.stock.insufficientStock');
        $this->assertSame(20250, $product->fresh()->total_units);
        $this->assertSame(250, $product->balances()->findOrFail($usage['balance_id'])->quantity_units);
        $this->assertSame($competingDraft['version'], $competingPlant->fresh()->version);
        $this->assertFalse($competingPlant->events()->where('kind', 'watered')->exists());

        $flowering = array_search('flowering', array_column($stages, 'id'), true);
        $stages[$flowering]['fertilizer_periods'] = $stages[1]['fertilizer_periods'];
        $settings->update(['stages' => $stages]);
        $this->plant->fresh()->forceFill([
            'phase' => 'flowering', 'phase_started_at' => now()->subWeek(), 'phase_due_at' => now()->addDay(),
            'duration_snapshot' => ['durations' => ['flush' => 2]],
        ])->save();
        $updatedPlants = $this->getJson($base.'/offline-plants?version='.$version)->assertOk()->json('data.plants');
        $updatedPlant = collect($updatedPlants)->firstWhere('id', $this->plant->id);
        $this->assertSame('flowering', $updatedPlant['phase']);
        $this->assertNull($updatedPlant['wateringRecipe']);
        $afterPhaseChange = [...$input, 'request_id' => (string) Str::uuid(), 'version' => $this->plant->fresh()->version];
        $this->postJson($url, $afterPhaseChange)->assertConflict()->assertJsonPath('error.code', 'offlinePlants.recipeChanged');
        $this->assertSame(20250, $product->fresh()->total_units);
    }

    public function test_insufficient_stock_rolls_back_all_products_watering_and_version(): void
    {
        $one = $this->item('fertilizer', '10');
        $two = $this->item('fertilizer', '1');
        $version = $this->plant->version;
        $this->postJson('/api/v1/plants/'.$this->plant->id.'/waterings', $this->watering(['water_liters' => '2', 'fertilizers' => [$this->usage($one, '2'), $this->usage($two, '2')]]))->assertUnprocessable();
        $this->assertSame(10000, $one->fresh()->total_units);
        $this->assertSame(1000, $two->fresh()->total_units);
        $this->assertSame($version, $this->plant->fresh()->version);
        $this->assertDatabaseCount('inventory_movements', 2);
        $this->assertSame(0, PlantEvent::where('kind', 'watered')->count());
    }

    public function test_wrong_type_unit_source_duplicate_and_without_fertilizer_cannot_deduct(): void
    {
        $item = $this->item('fertilizer');
        $other = $this->item('substrate');
        $usage = $this->usage($item, '2');
        $url = '/api/v1/plants/'.$this->plant->id.'/waterings';
        foreach ([['with_products' => false], ['water_liters' => null], ['fertilizers' => [$usage, $usage]], ['fertilizers' => [$this->usage($other, '1')]], ['fertilizers' => [[...$usage, 'unit' => 'g']]], ['fertilizers' => [[...$usage, 'balance_id' => $other->balances()->first()->id]]]] as $invalid) {
            $this->postJson($url, $this->watering(['water_liters' => '1', 'fertilizers' => [$usage], ...$invalid]))->assertUnprocessable();
        }
        $this->assertSame(100000, $item->fresh()->total_units);
    }

    public function test_correcting_substrate_does_not_repeat_the_transition(): void
    {
        $item = $this->item('substrate', '30', 'l');
        $this->action('plant', ['substrates' => [$this->usage($item, '2', false)]])->assertOk();
        $plant = $this->plant->fresh();
        $event = $plant->events()->get()->first(fn ($event) => ! empty($event->snapshot['substrates']));
        $this->postJson('/api/v1/plants/'.$plant->id.'/events/'.$event->id.'/revisions', [
            'version' => $plant->version, 'reason' => 'Wrong container size',
            'amounts' => [['movement_id' => $event->snapshot['substrates'][0]['movementId'], 'value' => '1.75']],
        ])->assertNoContent();
        $this->assertSame(28250, $item->fresh()->total_units);
        $this->assertSame($plant->phase, $plant->fresh()->phase);
        $this->assertSame('1.750', $event->fresh()->currentValues()['substrates'][0]['quantity']);
        $this->assertSame('2.000', $event->fresh()->snapshot['substrates'][0]['quantity']);
    }

    public function test_changing_a_container_keeps_the_stage_and_returns_the_old_pot_to_its_original_location_once(): void
    {
        $small = $this->item('container', '2', 'piece', '1');
        $large = $this->item('container', '2', 'piece', '5', StorageLocation::create(['name' => 'Large pots']));
        $url = '/api/v1/plants/'.$this->plant->id;
        $before = $this->getJson($url)->assertOk()->assertJsonPath('data.canChangeContainer', true)->json('data');
        $first = ['version' => $before['version'], 'request_id' => (string) Str::uuid(), 'container' => [
            'inventory_item_id' => $small->id, 'balance_id' => $small->balances()->sole()->id, 'previous' => null,
        ]];
        $this->postJson($url.'/container', $first)->assertOk()->assertJsonPath('data.container.inventoryItemId', $small->id);
        $replace = ['version' => $first['version'] + 1, 'request_id' => (string) Str::uuid(), 'container' => [
            'inventory_item_id' => $large->id, 'balance_id' => $large->balances()->sole()->id, 'previous' => 'recover',
        ]];
        $this->postJson($url.'/container', $replace)->assertOk()->assertJsonPath('data.container.inventoryItemId', $large->id);
        $this->postJson($url.'/container', $replace)->assertOk()->assertJsonPath('data.version', $replace['version'] + 1);
        $this->postJson($url.'/container', [...$replace, 'request_id' => (string) Str::uuid()])->assertConflict();
        $this->postJson($url.'/container', [...$replace, 'container' => ['remove' => true, 'previous' => 'recover']])->assertConflict();
        $this->assertSame(2000, $small->balances()->sole()->quantity_units);
        $this->assertSame($this->storage->id, $small->balances()->sole()->storage_location_id);
        $this->assertSame(1000, $large->balances()->sole()->quantity_units);
        $this->getJson($url.'/events')->assertOk()->assertJsonPath('data.0.kind', 'container_changed')
            ->assertJsonPath('data.0.fromPhase', $before['phase'])->assertJsonPath('data.0.toPhase', $before['phase'])
            ->assertJsonPath('data.0.container.previous.inventoryItemId', $small->id)
            ->assertJsonPath('data.0.container.current.inventoryItemId', $large->id);
        $this->getJson('/api/v1/culture/planning?kind=lifecycle&completed=1&from='.now()->toDateString().'&range_days=1')
            ->assertOk()->assertJsonCount(0, 'data');
        $this->postJson($url.'/container', ['version' => $replace['version'] + 1, 'request_id' => (string) Str::uuid(),
            'container' => ['remove' => true, 'previous' => 'recover']])->assertOk()->assertJsonPath('data.container', null);
        $this->assertSame(2000, $large->balances()->sole()->quantity_units);
        $after = $this->getJson($url)->assertOk()->json('data');
        foreach (['phase', 'phaseStartedAt', 'phaseDueAt', 'nextAction', 'location', 'durationSnapshot'] as $key) {
            $this->assertSame($before[$key], $after[$key]);
        }
    }

    public function test_container_changes_require_an_eligible_plant_and_both_permissions(): void
    {
        $pot = $this->item('container', '1', 'piece', '5');
        $url = '/api/v1/plants/'.$this->plant->id;
        $payload = ['version' => $this->plant->version, 'request_id' => (string) Str::uuid(), 'container' => [
            'inventory_item_id' => $pot->id, 'balance_id' => $pot->balances()->sole()->id, 'previous' => null,
        ]];
        foreach ([['plants.manage'], ['inventory.manage']] as $permissions) {
            $this->actingAs(User::factory()->create(['permission_grants' => $permissions]));
            $this->getJson($url)->assertOk()->assertJsonPath('data.canChangeContainer', false);
            $this->postJson($url.'/container', $payload)->assertForbidden();
        }
        $this->actingAs($this->admin);
        foreach (['planned', 'archived'] as $stage) {
            $this->plant->forceFill(['phase' => $stage])->save();
            $this->getJson($url)->assertOk()->assertJsonPath('data.canChangeContainer', false);
            $this->postJson($url.'/container', $payload)->assertForbidden();
        }
        $this->assertSame(1000, $pot->fresh()->total_units);
    }

    public function test_container_change_rejects_empty_requests_and_rolls_back_a_failed_return(): void
    {
        $small = $this->item('container', '1', 'piece', '1');
        $large = $this->item('container', '1', 'piece', '5');
        $this->action('plant', ['container' => ['inventory_item_id' => $small->id, 'balance_id' => $small->balances()->sole()->id, 'previous' => null]])->assertOk();
        $url = '/api/v1/plants/'.$this->plant->id.'/container';
        $input = ['version' => $this->plant->fresh()->version, 'request_id' => (string) Str::uuid()];
        $new = ['inventory_item_id' => $large->id, 'balance_id' => $large->balances()->sole()->id];
        $this->postJson($url, $input)->assertUnprocessable();
        $this->postJson($url, $input + ['container' => $new])->assertUnprocessable();
        $small->update(['is_archived' => true]);
        $this->postJson($url, $input + ['container' => $new + ['previous' => 'recover']])->assertUnprocessable();
        $this->assertSame($input['version'], $this->plant->fresh()->version);
        $this->assertSame($small->id, $this->plant->fresh()->container_snapshot['inventoryItemId']);
        $this->assertSame(1000, $large->fresh()->total_units);
        $this->postJson($url, $input + ['container' => $new + ['previous' => 'discard']])->assertOk();
        $this->assertSame(0, $large->fresh()->total_units);
        $this->assertSame(0, $small->fresh()->total_units);
    }

    public function test_substrate_and_pot_change_with_recovery_or_discard_are_atomic_and_idempotent(): void
    {
        $substrate = $this->item('substrate', '30', 'l');
        $small = $this->item('container', '2', 'piece', '1');
        $large = $this->item('container', '2', 'piece', '5');
        $container = fn ($item, $previous = null) => ['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->first()->id, 'previous' => $previous];
        $this->action('plant', ['substrates' => [$this->usage($substrate, '1', false)], 'container' => $container($small)])->assertOk()->assertJsonPath('data.container.capacityLiters', '1.000');
        $payload = ['action' => 'repot_growth', 'version' => $this->plant->fresh()->version, 'request_id' => (string) Str::uuid(), 'substrates' => [$this->usage($substrate, '5', false)], 'container' => $container($large, 'recover')];
        $url = '/api/v1/plants/'.$this->plant->id.'/actions';
        $this->postJson($url, $payload)->assertOk()->assertJsonPath('data.phase', 'growth')->assertJsonPath('data.container.capacityLiters', '5.000');
        $this->postJson($url, $payload)->assertOk();
        $this->assertSame(24000, $substrate->fresh()->total_units);
        $this->assertSame(2000, $small->fresh()->total_units);
        $this->assertSame(1000, $large->fresh()->total_units);
        $this->getJson('/api/v1/plants/'.$this->plant->id.'/events')->assertOk()->assertJsonPath('data.0.substrates.0.quantity', '5.000')->assertJsonPath('data.0.container.previousDisposition', 'recover');
        $this->action('repot_flowering', ['container' => $container($small, 'discard')])->assertOk();
        $this->assertSame(1000, $large->fresh()->total_units);
        $this->assertSame(1000, $small->fresh()->total_units);
    }

    public function test_return_container_without_issuing_a_replacement(): void
    {
        $item = $this->item('container', '2', 'piece', '3');
        $this->action('plant', ['container' => ['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->first()->id, 'previous' => null]])->assertOk();
        $this->action('repot_growth', ['container' => ['previous' => 'recover', 'remove' => true]])->assertOk()->assertJsonPath('data.container', null);
        $this->assertSame(2000, $item->fresh()->total_units);
        $this->action('repot_flowering', ['container' => ['previous' => 'recover', 'remove' => true]])->assertUnprocessable();
        $this->assertSame(2000, $item->fresh()->total_units);
    }

    public function test_unavailable_stage_destination_rolls_back_substrate_pot_and_event(): void
    {
        $substrate = $this->item('substrate', '10', 'l');
        $pot = $this->item('container', '2', 'piece', '3');
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        $stages[2]['target_location'] = ['type' => 'zone', 'id' => (string) Str::uuid()];
        $settings->update(['automatic_relocation' => true, 'stages' => $stages]);
        $movementCount = InventoryMovement::count();
        $this->action('plant', ['substrates' => [$this->usage($substrate, '3', false)], 'container' => ['inventory_item_id' => $pot->id, 'balance_id' => $pot->balances()->first()->id, 'previous' => null]])
            ->assertUnprocessable()->assertJsonPath('error.code', 'plants.errors.relocationUnavailable');
        $this->assertSame(10000, $substrate->fresh()->total_units);
        $this->assertSame(2000, $pot->fresh()->total_units);
        $this->assertSame($movementCount, InventoryMovement::count());
        $this->assertSame('sowing', $this->plant->fresh()->phase);
        $this->assertSame(1, $this->plant->fresh()->version);
        $this->assertSame(1, $this->plant->events()->count());
    }

    public function test_missing_old_pot_disposition_rolls_back_substrate_and_new_pot(): void
    {
        $item = $this->item('container', '2', 'piece', '3');
        $substrate = $this->item('substrate', '10', 'l');
        $selection = ['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->first()->id, 'previous' => null];
        $this->action('plant', ['container' => $selection])->assertOk();
        $this->action('repot_growth', ['container' => $selection, 'substrates' => [$this->usage($substrate, '3', false)]])->assertUnprocessable();
        $this->assertSame(10000, $substrate->fresh()->total_units);
        $this->assertSame(1000, $item->fresh()->total_units);
        $this->assertSame('germination', $this->plant->fresh()->phase);
    }

    public function test_inventory_permission_and_location_scope_are_enforced(): void
    {
        $item = $this->item('fertilizer');
        $user = User::factory()->create(['inventory_location_access' => [$this->storage->id], 'permission_grants' => ['plants.manage'], 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->actingAs($user)->postJson('/api/v1/plants/'.$this->plant->id.'/waterings', $this->watering(['water_liters' => '1', 'fertilizers' => [$this->usage($item, '2')]]))->assertForbidden();
        $this->assertSame(100000, $item->fresh()->total_units);
        $outside = StorageLocation::create(['name' => 'Synthetic hidden stock']);
        $user->forceFill(['permission_grants' => ['plants.manage', 'inventory.manage']])->save();
        $item->balances()->first()->update(['storage_location_id' => $outside->id]);
        app(LocationAccess::class)->clear();
        $input = ['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->withoutGlobalScopes()->first()->id, 'unit' => 'ml', 'dose_per_liter' => '1'];
        $this->actingAs($user->fresh())->postJson('/api/v1/plants/'.$this->plant->id.'/waterings', $this->watering(['water_liters' => '1', 'fertilizers' => [$input]]))->assertUnprocessable();
        $this->assertSame(100000, $item->fresh()->total_units);
    }

    public function test_family_is_scoped_bounded_and_tolerates_cycles_and_missing_links(): void
    {
        $copy = function ($source, $name) {
            $child = $source->replicate(['creation_key', 'creation_hash', 'request_id', 'created_request_id'])->unsetRelations();
            $child->forceFill(['creation_key' => (string) Str::uuid(), 'creation_hash' => hash('sha256', $name), 'name' => $name, 'is_cutting' => true, 'source_plant_id' => $source->id])->save();

            return $child;
        };
        $child = $copy($this->plant, 'First');
        $other = Site::create(['name' => 'Hidden site']);
        $leaf = $copy($child, 'Second');
        $base = '/api/v1/plants/';
        $url = $base.$this->plant->id.'/lineage';
        $this->getJson($url.'?depth=6')->assertUnprocessable();
        $this->getJson($url.'?depth=1')->assertOk()->assertJsonCount(1, 'data.children');
        $this->getJson($url)->assertOk()->assertJsonCount(2, 'data.children');
        $this->plant->forceFill(['is_cutting' => true, 'source_plant_id' => $leaf->id])->save();
        $this->getJson($url)->assertOk()->assertJsonCount(2, 'data.parents')->assertJsonCount(0, 'data.children');
        $this->plant->forceFill(['is_cutting' => false, 'source_plant_id' => null])->save();
        $leaf->forceFill(['site_id' => $other->id])->save();
        $this->actingAs(User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]))->getJson($url)->assertOk()->assertJsonMissing(['name' => 'Second'])->assertJsonCount(1, 'data.children');
        $this->actingAs($this->admin);
        $child->delete();
        $this->getJson($base.$leaf->id.'/lineage')->assertOk()->assertJsonPath('data.missing', true);
    }

    public function test_archive_sums_only_recorded_water_and_authorized_stock(): void
    {
        $base = '/api/v1/plants/'.$this->plant->id;
        $this->getJson($base.'/archive-summary')->assertNotFound();
        $item = $this->item('fertilizer');
        $this->postJson($base.'/waterings', $this->watering(['water_liters' => '2', 'fertilizers' => [$this->usage($item, '3')]]))->assertOk();
        $this->plant->fresh()->forceFill(['phase' => 'archived'])->save();
        $this->getJson($base.'/archive-summary')->assertOk()->assertJsonPath('data.knownVolumes', 1)->assertJsonPath('data.weightGrams', null)
            ->assertJsonPath('data.consumption.0.unit', 'ml')->assertJsonPath('data.consumption.0.quantity', StockQuantity::format(6000));
        $this->actingAs(User::factory()->create(['inventory_location_access' => []]))->getJson($base.'/archive-summary')->assertOk()->assertJsonCount(0, 'data.consumption');
    }
}
