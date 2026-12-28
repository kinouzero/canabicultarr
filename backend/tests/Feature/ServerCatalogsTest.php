<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\EventType;
use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\MeasurementType;
use App\Models\PlantMaintenanceType;
use App\Models\Sensor;
use App\Models\StorageLocation;
use App\Models\User;
use App\Services\EventTypes;
use App\Services\NativeDeviceSessions;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerCatalogsTest extends TestCase
{
    use RefreshDatabase;

    private function connect(?User $actor = null): User
    {
        $actor ??= User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    public function test_template_form_preserves_placeholders_and_rejects_stale_and_unauthorized_edits(): void
    {
        $this->connect();
        $this->panel('serverCatalogs')->assertOk()->assertJsonFragment(['screen' => 'serverTemplates']);
        $this->panel('serverEditTemplate', 'missing')->assertUnprocessable();
        $this->panel('serverEditTemplate', Str::uuid().':1')->assertNotFound();
        $this->panel('serverAddTemplate')->assertOk()->assertJsonPath('data.values.is_archived', 'false');
        $draft = ['name' => 'Check', 'body' => "Observation\n{{ plant.name }}", 'is_archived' => 'false'];
        $this->panel('serverAddTemplate', values: [...$draft, 'body' => ' '])->assertUnprocessable();
        $this->panel('serverAddTemplate', values: [...$draft, 'is_archived' => 'invalid'])->assertUnprocessable();
        $this->panel('serverAddTemplate', values: $draft)->assertOk()->assertJsonPath('data.saved', true);
        $id = $this->panel('serverTemplates', search: 'CHECK')->assertOk()
            ->assertJsonPath('data.rows.1.screen', 'serverEditTemplate')->json('data.rows.1.id');
        $this->panel('serverEditTemplate', $id)->assertOk()->assertJsonPath('data.values', $draft);
        $this->panel('serverEditTemplate', $id, [...$draft, 'is_archived' => 'true'])->assertOk();
        $this->panel('serverEditTemplate', $id, $draft)->assertConflict();
        $this->panel('serverEditTemplate', $id)->assertConflict();
        $this->panel('serverTemplates')->assertOk()->assertJsonPath('data.rows.1.badge', 'serverArchived');

        $this->connect(User::factory()->create());
        $this->panel('serverTemplates')->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonMissingPath('data.rows.0.screen');
        $this->panel('serverAddTemplate', values: $draft)->assertForbidden();
        $this->panel('serverEditTemplate', $id)->assertForbidden();
    }

    public function test_custom_care_types_respect_permissions_pagination_and_literal_search(): void
    {
        $this->connect(User::factory()->create());
        $this->panel('serverCatalogs')->assertOk()->assertJsonMissing(['screen' => 'serverCareTypes']);
        $this->panel('serverCareTypes')->assertForbidden();
        $this->panel('serverAddCare', values: ['name' => 'Denied'])->assertForbidden();

        $this->connect(User::factory()->create(['permission_grants' => ['plants.manage']]));
        $this->panel('serverAddCare', values: ['name' => 'Topping'])->assertUnprocessable();
        $this->panel('serverAddCare', values: ['name' => 'Été   100%'])->assertOk();
        $this->panel('serverAddCare', values: ['name' => 'été 100%'])->assertUnprocessable();
        foreach (range(1, 20) as $index) {
            PlantMaintenanceType::create(['name' => "B$index", 'name_key' => "b$index"]);
        }
        $this->panel('serverCareTypes')->assertOk()->assertJsonPath('data.hasNext', true);
        $this->panel('serverCareTypes', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.hasNext', false);
        $id = $this->panel('serverCareTypes', search: 'été 100%')->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonPath('data.rows.1.name', 'Été 100%')->json('data.rows.1.id');
        $this->panel('serverEditCare', $id)->assertOk()->assertJsonPath('data.values.name', 'Été 100%');
        $this->panel('serverEditCare', $id, ['name' => 'Changed', 'version' => '9'])->assertUnprocessable();
        $this->panel('serverEditCare', $id, ['name' => 'Changed'])->assertOk();
        $this->panel('serverEditCare', $id, ['name' => 'Stale'])->assertConflict();
        $this->assertDatabaseHas('plant_maintenance_types', ['name' => 'Changed']);
    }

    public function test_only_confirmed_current_custom_care_types_can_be_removed(): void
    {
        $manager = $this->connect();
        $this->panel('serverAddCare', values: ['name' => 'Cleanup'])->assertOk();
        $this->panel('serverCareTypes')->assertOk()->assertJsonFragment(['screen' => 'serverCleanCare']);
        $id = $this->panel('serverCleanCare', search: 'clean')->assertOk()
            ->assertJsonPath('data.rows.0.screen', 'serverRemoveCare')->json('data.rows.0.id');
        $this->panel('serverRemoveCare', $id)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverRemoveCare', $id, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverEditCare', $id, ['name' => 'Renamed'])->assertOk();
        $this->panel('serverRemoveCare', $id, ['confirm' => 'true'])->assertConflict();
        $id = $this->panel('serverCleanCare')->assertOk()->json('data.rows.0.id');

        $this->connect(User::factory()->create());
        $this->panel('serverCleanCare')->assertForbidden();
        $this->panel('serverRemoveCare', $id, ['confirm' => 'true'])->assertForbidden();
        $this->connect($manager);
        $this->panel('serverRemoveCare', $id, ['confirm' => 'true'])->assertOk();
        $this->panel('serverCleanCare')->assertOk()->assertJsonCount(0, 'data.rows');
    }

    public function test_storage_checks_scope_stock_and_same_second_edits_from_the_web(): void
    {
        $this->freezeTime();
        $admin = $this->connect();
        $draft = ['name' => 'Room', 'description' => 'Visible', 'is_archived' => 'false'];
        $this->panel('serverAddStorage', values: $draft)->assertOk();
        $location = StorageLocation::sole();
        $id = $this->panel('serverStorage', search: 'room')->assertOk()->json('data.rows.1.id');
        $this->panel('serverEditStorage', $id)->assertOk()->assertJsonPath('data.values', $draft);
        $this->actingAs($admin)->patchJson('/api/v1/inventory/locations/'.$location->id,
            ['name' => 'Room', 'description' => 'Web edit'])->assertOk();
        $this->panel('serverEditStorage', $id, $draft)->assertConflict();
        $this->assertSame('Web edit', $location->fresh()->description);
        $id = $this->panel('serverStorage')->assertOk()->json('data.rows.1.id');
        $this->panel('serverEditStorage', $id, [...$draft, 'description' => ''])->assertOk();
        $this->assertNull($location->fresh()->description);
        $item = InventoryItem::create(['name' => 'Supply', 'unit' => 'ml']);
        InventoryBalance::create(['storage_location_id' => $location->id, 'inventory_item_id' => $item->id, 'quantity_units' => 1]);
        $id = $this->panel('serverStorage')->assertOk()->json('data.rows.1.id');
        $this->panel('serverEditStorage', $id, [...$draft, 'is_archived' => 'true'])->assertConflict();
        $this->assertFalse($location->fresh()->is_archived);

        StorageLocation::create(['name' => 'Restricted']);
        $this->connect(User::factory()->create(['permission_grants' => ['inventory.manage'], 'inventory_location_access' => [$location->id]]));
        $this->panel('serverStorage')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', 'Room')->assertJsonMissingPath('data.rows.0.screen');
        $this->panel('serverEditStorage', $id, $draft)->assertForbidden();
        $this->panel('serverAddStorage')->assertForbidden();
    }

    public function test_restricted_sensor_operators_can_search_types_but_cannot_manage_them(): void
    {
        $admin = $this->connect();
        MeasurementType::create(['name' => 'Pressure', 'code' => 'air_pressure', 'unit' => 'hPa']);
        app(EventTypes::class)->save($admin, ['name' => 'Inspection', 'contexts' => ['room'], 'icon' => 'eye']);
        $this->connect(User::factory()->create(['permission_grants' => ['sensors.manage'], 'location_access' => []]));
        $this->panel('serverAddMeasurement')->assertForbidden();
        $this->panel('serverEditMeasurement', 'restricted')->assertForbidden();
        $this->panel('serverAddEvent', values: ['name' => 'Denied'])->assertForbidden();
        $this->panel('serverEditEvent', 'restricted')->assertForbidden();
        $this->panel('serverMeasurementTypes', search: 'air_')->assertOk()
            ->assertJsonPath('data.rows.0.detail', 'air_pressure · hPa')->assertJsonMissingPath('data.rows.0.screen');
        $this->panel('serverEventTypes', search: 'SPECTION')->assertOk()
            ->assertJsonPath('data.rows.0.name', 'Inspection')->assertJsonMissingPath('data.rows.0.screen');
        $this->panel('serverEventTypes', values: ['name' => 'Invalid'])->assertUnprocessable();
        $this->panel('serverMeasurementTypes', values: ['name' => 'Invalid'])->assertUnprocessable();
    }

    public function test_measurements_validate_nature_and_keep_in_use_channels_compatible(): void
    {
        $this->freezeTime();
        $this->connect(User::factory()->create(['permission_grants' => ['sensors.manage']]));
        $values = $this->panel('serverAddMeasurement')->assertOk()->assertJsonPath('data.values.decimal_places', '2')
            ->assertJsonPath('data.values.nature', 'other')->json('data.values');
        $draft = [...$values, 'name' => 'Humidity', 'code' => ' HUMIDITY ', 'nature' => 'substrate_moisture', 'unit' => '%'];
        $this->panel('serverAddMeasurement', values: [...$draft, 'unit' => 'L'])->assertUnprocessable();
        $this->panel('serverAddMeasurement', values: [...$draft, 'decimal_places' => '7'])->assertUnprocessable();
        $this->panel('serverAddMeasurement', values: [...$draft, 'nature' => 'unknown'])->assertUnprocessable();
        $this->panel('serverAddMeasurement', values: $draft)->assertOk()->assertJsonPath('data.saved', true);
        $type = MeasurementType::where('code', 'humidity')->sole();
        $id = $this->panel('serverMeasurementTypes', search: $type->id)->assertOk()
            ->assertJsonPath('data.rows.0.screen', 'serverAddMeasurement')
            ->assertJsonPath('data.rows.1.screen', 'serverEditMeasurement')->json('data.rows.1.id');
        $sensor = new Sensor(['name' => 'Sensor', 'channel_key' => 'moisture']);
        $sensor->device()->associate(Asset::create(['name' => 'Probe']));
        $sensor->measurementType()->associate($type);
        $sensor->save();
        $edited = $this->panel('serverEditMeasurement', $id)->assertOk()
            ->assertJsonPath('data.rows.0.label', 'serverMeasurementInUse')
            ->assertJsonPath('data.values.code', 'humidity')->json('data.values');
        foreach (['code' => 'other_code', 'unit' => '', 'decimal_places' => '4'] as $key => $value) {
            $this->panel('serverEditMeasurement', $id, [...$edited, $key => $value])->assertConflict()
                ->assertJsonPath('error.code', 'measurementTypes.errors.inUse');
        }
        $this->panel('serverEditMeasurement', $id, [...$edited, 'name' => 'Updated'])->assertOk();
        $this->panel('serverEditMeasurement', $id, $edited)->assertConflict();
        $this->assertSame('Updated', $type->fresh()->name);
        $this->assertSame('%', $type->fresh()->unit);
    }

    public function test_custom_event_types_edit_contexts_and_archive_without_editing_system_types(): void
    {
        $this->connect();
        $rows = $this->panel('serverEventTypes')->assertOk()->assertJsonPath('data.rows.0.screen', 'serverAddEvent')
            ->json('data.rows');
        $system = array_values(array_filter($rows, fn ($row) => ($row['badge'] ?? '') === 'serverSystem'));
        $this->assertCount(4, $system);
        $this->assertSame([], array_column($system, 'screen'));
        $this->panel('serverEditEvent', 'note', ['name' => 'Rejected'])->assertUnprocessable();

        $draft = $this->panel('serverAddEvent')->assertOk()->assertJsonPath('data.values.icon', 'journal')->json('data.values');
        $draft['name'] = 'Inspection';
        foreach (EventTypes::CONTEXTS as $context) {
            $draft['context_'.$context] = 'false';
        }
        $this->panel('serverAddEvent', values: $draft)->assertUnprocessable();
        $draft['context_room'] = 'true';
        $draft['context_sensor'] = 'true';
        $this->panel('serverAddEvent', values: [...$draft, 'icon' => 'external'])->assertUnprocessable();
        $this->panel('serverAddEvent', values: [...$draft, 'context_asset' => 'maybe'])->assertUnprocessable();
        $this->panel('serverAddEvent', values: $draft)->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame(['room', 'sensor'], EventType::sole()->contexts);
        $id = $this->panel('serverEventTypes', search: 'Inspection')->assertOk()
            ->assertJsonPath('data.rows.1.screen', 'serverEditEvent')->json('data.rows.1.id');
        $this->panel('serverEditEvent', $id)->assertOk()->assertJsonPath('data.values', $draft);
        $this->panel('serverEditEvent', $id, [...$draft, 'icon' => 'eye', 'context_room' => 'false', 'is_archived' => 'true'])->assertOk();
        $this->panel('serverEditEvent', $id, $draft)->assertConflict();
        $this->assertTrue(EventType::sole()->is_archived);
        $this->assertSame(['sensor'], EventType::sole()->contexts);
    }
}
