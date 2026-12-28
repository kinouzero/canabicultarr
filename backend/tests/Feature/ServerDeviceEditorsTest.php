<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\BluetoothLink;
use App\Models\DeviceCommand;
use App\Models\HomeAssistantLink;
use App\Models\HomebridgeLink;
use App\Models\MeasurementType;
use App\Models\MqttMeasurementSource;
use App\Models\PermissionRole;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\User;
use App\Services\AssetCommandHistory;
use App\Services\BluetoothDevices;
use App\Services\BluetoothOperations;
use App\Services\BluetoothRadio;
use App\Services\HomeAssistantClient;
use App\Services\HomebridgeClient;
use App\Services\HttpSourceAdministration;
use App\Services\MqttConfiguration;
use App\Services\NativeDeviceSessions;
use App\Services\SensorAdministration;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Process;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Facades\Redis;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerDeviceEditorsTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private Asset $asset;

    private User $actor;

    private Site $site;

    protected function setUp(): void
    {
        parent::setUp();
        Http::preventStrayRequests();
        Process::preventStrayProcesses();
        config(['database.redis.client' => 'mock']);
        Redis::shouldReceive('hget')->andReturn(null);
        $this->site = Site::create(['name' => 'North']);
        $this->asset = $this->placeAsset(Asset::create(['name' => 'Indoor light', 'category' => 'light']), ['site_id' => $this->site->id]);
        $this->actor = $this->connect(['assets.manage', 'sensors.manage', 'integrations.manage']);
    }

    private function connect(array $grants, ?Site $site = null): User
    {
        $actor = User::factory()->create(['permission_grants' => $grants,
            'location_access' => $site ? [['type' => 'site', 'id' => $site->id]] : null]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function channel(string $key): Sensor
    {
        $type = MeasurementType::firstOrCreate(['code' => 'example'], ['name' => 'Air temperature', 'unit' => '°C']);

        return app(SensorAdministration::class)->save($this->actor, [
            'name' => $key, 'device_id' => $this->asset->id, 'channel_key' => $key, 'measurement_type_id' => $type->id,
        ]);
    }

    private function link(string $screen, string $id, string $to): string
    {
        return collect($this->panel($screen, $id)->assertOk()->json('data.rows'))->sole('screen', $to)['id'];
    }

    public function test_create_and_update_channel_preserves_measurement_type_and_rejects_stale_forms(): void
    {
        $initial = $this->channel('first');
        $this->connect(['sensors.manage'], $this->site);
        $id = $this->link('serverDevice', $this->asset->id, 'serverChooseChannelType');
        $this->panel('serverChooseChannelType', $id, search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $create = $this->panel('serverChooseChannelType', $id, search: 'AIR')
            ->assertOk()->assertJsonPath('data.rows.0.screen', 'serverAddChannel')->json('data.rows.0.id');
        $fields = $this->panel('serverAddChannel', $create)->assertOk()->json('data.values');
        $fields = [...$fields, 'name' => 'Probe', 'channel_key' => 'OUTSIDE', 'expected_interval_seconds' => '600'];
        $this->panel('serverAddChannel', $create, $fields)->assertUnprocessable();
        $fields['confirm'] = 'true';
        $this->panel('serverAddChannel', $create, [...$fields, 'channel_key' => 'bad key'])->assertUnprocessable();
        $this->panel('serverAddChannel', $create, $fields)->assertOk()->assertJsonPath('data.saved', true);
        $sensor = Sensor::where('channel_key', 'outside')->sole();
        $this->assertSame($initial->measurement_type_id, $sensor->measurement_type_id);
        $edit = $this->link('serverChannel', $sensor->id, 'serverEditChannel');
        $values = $this->panel('serverEditChannel', $edit)->assertOk()->assertJsonPath('data.values.expected_interval_seconds', '600')->json('data.values');
        $values = [...$values, 'description' => 'A note', 'is_enabled' => 'false', 'confirm' => 'true'];
        $this->panel('serverEditChannel', $edit, [...$values, 'channel_key' => 'changed'])->assertUnprocessable();
        $this->panel('serverEditChannel', $edit, [...$values, 'expected_interval_seconds' => '86401'])->assertUnprocessable();
        $this->panel('serverEditChannel', $edit, $values)->assertOk();
        $this->panel('serverEditChannel', $edit, $values)->assertConflict();
        $this->assertFalse($sensor->refresh()->is_enabled);
        $this->assertSame('A note', $sensor->description);
        $this->connect([]);
        $this->panel('serverEditChannel', $edit, $values)->assertForbidden();
        $this->connect(['sensors.manage'], Site::create(['name' => 'Other']));
        $this->panel('serverAddChannel', $create, $fields)->assertNotFound();
        $this->panel('serverEditChannel', $edit)->assertNotFound();
    }

    public function test_maintenance_dates_repeat_completion_permissions_and_historical_scope(): void
    {
        $this->travelTo(now()->startOfDay()->addHours(12));
        $id = $this->link('serverDevice', $this->asset->id, 'serverEquipmentTasks');
        $this->assertSame($id, $this->link('serverEquipmentTasks', $id, 'serverPlanTask'));
        $fields = $this->panel('serverPlanTask', $id)->assertOk()->json('data.values');
        $plan = [...$fields, 'title' => 'Check wiring', 'repeat_days' => '7', 'confirm' => 'true'];
        $this->panel('serverPlanTask', $id, [...$plan, 'repeat_days' => '0'])->assertUnprocessable();
        $this->panel('serverPlanTask', $id, $plan)->assertOk();
        $this->panel('serverEquipmentDue', '')->assertOk()->assertJsonFragment(['screen' => 'serverEquipmentTasks', 'id' => $id]);
        $target = $this->link('serverEquipmentTasks', $id, 'serverPostponeTask');
        $next = $this->panel('serverPostponeTask', $target)->assertOk()->json('data.values');
        $confirm = ['confirm' => 'true'];
        $this->panel('serverPostponeTask', $target, $confirm + ['due_on' => $fields['due_on']])->assertUnprocessable();
        $this->panel('serverPostponeTask', $target, $confirm + $next)->assertOk();
        $this->panel('serverEquipmentDue', '')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverCompleteTask', $target, $confirm)->assertConflict();
        $complete = $this->link('serverEquipmentTasks', $id, 'serverCompleteTask');
        $this->panel('serverCompleteTask', $complete, $confirm)->assertOk();
        $this->assertDatabaseHas('asset_maintenance', ['version' => 3, 'due_on' => now()->addWeek()->toDateString()]);
        $cancel = $this->link('serverEquipmentTasks', $id, 'serverCancelTask');
        $this->panel('serverCancelTask', $cancel, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverCancelTask', $cancel, $confirm)->assertOk();
        $this->panel('serverEquipmentLog', $id)->assertOk()->assertJsonCount(4, 'data.rows');
        $this->connect([], $this->site);
        $this->panel('serverEquipmentTasks', $id)->assertOk()->assertJsonMissing(['screen' => 'serverPlanTask']);
        $this->panel('serverPlanTask', $id, $plan)->assertForbidden();
        $other = Site::create(['name' => 'Other']);
        $this->placeAsset($this->asset, ['site_id' => $other->id]);
        $this->panel('serverEquipmentLog', $id)->assertNotFound();
        $this->connect(['assets.manage'], $other);
        $this->panel('serverEquipmentLog', $id)->assertOk()->assertJsonCount(0, 'data.rows');
    }

    public function test_scheduled_command_history_shows_observed_state_without_leaking_controls_or_actuating(): void
    {
        $asset = $this->asset;
        $asset->update(['power_control' => ['mode' => 'auto', 'on_at' => '11:00', 'off_at' => '21:00',
            'timezone' => 'UTC', 'entity' => 'private-target', 'provider' => 'home_assistant']]);
        DeviceCommand::create(['id' => (string) Str::uuid(), 'asset_id' => $asset->id, 'actor_uuid' => $this->actor->uuid,
            'control' => $asset->power_control, 'schedule_key' => str_repeat('a', 64), 'status' => 'failed', 'diagnostic' => 'mismatch',
            'is_on' => true, 'observed_on' => false, 'created_at' => now(), 'asset_context_id' => AssetCommandHistory::contextId($asset->id)]);
        $history = $this->link('serverSchedule', $asset->id, 'serverCommandHistory');
        $this->panel('serverCommandHistory', $history)->assertOk()->assertDontSee('private-target')
            ->assertJsonPath('data.rows.0.badge', 'serverOn')->assertJsonPath('data.rows.0.label', 'serverCommandScheduled')
            ->assertJsonPath('data.rows.1.badge', 'serverOff')->assertJsonPath('data.rows.1.label', 'serverResultMismatch')
            ->assertJsonPath('data.rows.1.warning', true);
        $this->panel('serverCommandHistory', $history, ['confirm' => 'true'])->assertUnprocessable();
        $this->assertDatabaseCount('device_commands', 1);
        Http::assertNothingSent();
    }

    public function test_each_source_can_be_paused_and_resumed_without_changing_channels_or_disclosing_credentials(): void
    {
        config(['mqtt.host' => 'broker.example.test', 'mqtt.port' => 1883, 'mqtt.enabled' => true]);
        $this->panel('serverIntegrations', '')->assertOk()->assertJsonFragment(['screen' => 'serverBluetooth'])
            ->assertJsonFragment(['id' => 'mqtt', 'screen' => 'serverSources'])->assertDontSee('broker.example.test');
        $attrs = ['instance_key' => hash('sha256', 'instance'), 'entity_id' => 'private-target'];
        [$http, $token] = app(HttpSourceAdministration::class)->apply($this->actor, ['sensor_id' => $this->channel('web')->id, 'expires_days' => 30]);
        $providers = [
            'http' => $http,
            'home_assistant' => HomeAssistantLink::create([...$attrs, 'sensor_id' => $this->channel('probe')->id]),
            'homebridge' => HomebridgeLink::create([...$attrs, 'sensor_id' => $this->channel('bridge')->id]),
            'mqtt' => MqttMeasurementSource::create(['instance_key' => app(MqttConfiguration::class)->instanceKey(),
                'sensor_id' => $this->channel('mqtt')->id, 'topic' => 'private-topic']),
        ];
        $this->connect(['integrations.manage'], $this->site);
        $pause = ['is_enabled' => 'false', 'confirm' => 'true'];
        foreach ($providers as $kind => $source) {
            $id = $this->link('serverChannel', $source->sensor_id, 'serverSource');
            $this->assertSame($kind.':'.$source->id, $id);
            $edit = $this->link('serverSource', $id, 'serverEditSource');
            $this->panel('serverEditSource', $edit)->assertOk()->assertJsonPath('data.values.confirm', 'false')
                ->assertDontSee('private-')->assertDontSee($token)->assertDontSee($http->token_hash);
            $this->panel('serverEditSource', $edit, $pause)->assertOk();
            $this->panel('serverEditSource', $edit, $pause)->assertConflict();
            $this->assertFalse($source->refresh()->is_enabled);
            $this->assertTrue($source->sensor->is_enabled);
            $resume = $this->link('serverSource', $id, 'serverEditSource');
            $this->panel('serverEditSource', $resume, ['is_enabled' => 'true', 'confirm' => 'true'])->assertOk();
            $this->assertTrue($source->refresh()->is_enabled);
        }
        $this->assertSame(hash('sha256', $token), $http->refresh()->token_hash);
        $this->panel('serverEditSource', $resume, $pause + ['topic' => 'other'])->assertUnprocessable();
        $this->connect(['integrations.manage'], Site::create(['name' => 'Other']));
        $this->panel('serverEditSource', $resume, $pause)->assertNotFound();
        $this->connect([]);
        $this->panel('serverEditSource', $resume, $pause)->assertForbidden();
        Http::assertNothingSent();
    }

    public function test_import_requires_an_owned_preview_and_refreshes_the_remote_inventory_before_saving(): void
    {
        Queue::fake();
        foreach (['home_assistant' => [HomeAssistantClient::class, 'sensor.private_temperature', HomeAssistantLink::class],
            'homebridge' => [HomebridgeClient::class, str_repeat('a', 64).':42', HomebridgeLink::class]] as $kind => [$class, $entity, $link]) {
            $client = $this->partialMock($class);
            $client->shouldReceive('configured')->andReturn(true);
            $client->shouldReceive('instanceKey')->andReturn(hash('sha256', $kind));
            $client->shouldReceive('inventory')->twice()->andReturn([
                'states' => [['entity_id' => $entity, 'attributes' => ['friendly_name' => 'Temperature', 'unit_of_measurement' => '°C'], 'state' => '18']],
                'devices' => [$entity => ['device_id' => 'fixtureABC', 'name' => 'Main probe', 'category' => 'sensor']],
            ]);
            $this->assertSame($kind, $this->link('serverSources', $kind, 'serverDiscoverRemote'));
            $id = $this->panel('serverDiscoverRemote', $kind, search: 'temp')->assertOk()->assertDontSee($entity)
                ->assertJsonPath('data.rows.0.screen', 'serverImportRemote')->json('data.rows.0.id');
            $this->panel('serverImportRemote', $id)->assertOk()->assertDontSee($entity)->assertJsonFragment(['name' => 'Temperature']);
            $this->panel('serverImportRemote', $id, ['confirm' => 'false'])->assertUnprocessable();
            $this->panel('serverImportRemote', $id, ['confirm' => 'true'])->assertOk();
            $this->panel('serverImportRemote', $id, ['confirm' => 'true'])->assertConflict();
            $source = $link::sole();
            $this->assertSame($entity, $source->entity_id);
            $version = $this->link('serverSource', $kind.':'.$source->id, 'serverCollectSource');
            $this->panel('serverCollectSource', $version, ['confirm' => 'true'])->assertOk();
            $this->panel('serverRemoveSource', $version, ['confirm' => 'true'])->assertOk();
            $this->assertSoftDeleted($source);
            $this->assertModelExists($source->sensor);
        }
        $this->connect(['integrations.manage'], $this->site);
        $this->panel('serverDiscoverRemote', 'home_assistant')->assertForbidden();
        $this->panel('serverImportRemote', $id, ['confirm' => 'true'])->assertForbidden();
        Http::assertNothingSent();
    }

    public function test_mqtt_and_http_source_actions_use_manual_channels_without_returning_secrets(): void
    {
        config(['mqtt.host' => 'broker.example.test', 'mqtt.port' => 1883, 'mqtt.enabled' => true]);
        $sensor = $this->channel('probe');
        $this->assertSame($sensor->id, $this->link('serverChannel', $sensor->id, 'serverLinkHttp'));
        $this->panel('serverLinkHttp', $sensor->id, ['confirm' => 'true'])->assertUnprocessable();
        $id = $this->link('serverChannel', $sensor->id, 'serverLinkMqtt');
        $this->panel('serverLinkMqtt', $id, ['topic' => 'test/#', 'confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverLinkMqtt', $id, ['topic' => 'test/private', 'confirm' => 'true'])->assertOk()->assertDontSee('test/private');
        $source = MqttMeasurementSource::sole();
        $this->assertSame('test/private', $source->topic);
        $this->panel('serverChannel', $sensor->id)->assertOk()->assertJsonMissing(['screen' => 'serverLinkHttp']);
        $remove = $this->link('serverSource', 'mqtt:'.$source->id, 'serverRemoveSource');
        $this->panel('serverRemoveSource', $remove, ['confirm' => 'true'])->assertOk();
        [$http, $token] = app(HttpSourceAdministration::class)->apply($this->actor, ['sensor_id' => $this->channel('web')->id, 'expires_days' => 30]);
        $revoke = $this->link('serverSource', 'http:'.$http->id, 'serverRevokeHttp');
        $this->panel('serverRevokeHttp', $revoke)->assertOk()->assertDontSee($token)->assertDontSee($http->token_hash);
        $this->panel('serverRevokeHttp', $revoke, ['confirm' => 'true'])->assertOk();
        $this->assertNull($http->fresh()->token_hash);
        $this->panel('serverRevokeHttp', $revoke, ['confirm' => 'true'])->assertConflict();
    }

    public function test_browser_links_require_independent_access_and_select_the_exact_public_id(): void
    {
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $role = PermissionRole::create(['name' => 'Additional profile', 'permissions' => []]);
        app(HttpSourceAdministration::class)->apply($this->actor, ['sensor_id' => $this->channel('first')->id, 'expires_days' => 30]);
        [$source] = app(HttpSourceAdministration::class)->apply($this->actor, ['sensor_id' => $this->channel('second')->id, 'expires_days' => 30]);
        $this->withoutToken();
        foreach (['users' => $this->actor->uuid, 'permission-roles' => $role->id, 'integrations/http/sources' => $source->id] as $resource => $id) {
            $uri = '/api/v1/'.$resource.'?per_page=1&record_id=';
            $this->actingAs(User::factory()->create())->getJson($uri.$id)->assertForbidden();
            $this->actingAs($admin)->getJson($uri.'not-an-id')->assertUnprocessable();
            $this->getJson($uri.$id)->assertOk()->assertJsonCount(1, 'data')->assertJsonPath('data.0.id', $id);
            $this->getJson($uri.Str::uuid())->assertOk()->assertJsonCount(0, 'data');
        }
        $scoped = User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => []]);
        $this->actingAs($scoped)->getJson($uri.$source->id)->assertOk()->assertJsonCount(0, 'data');
    }

    public function test_bluetooth_operations_are_confirmed_and_return_only_opaque_candidates(): void
    {
        config(['bluetooth.enabled' => true]);
        Queue::fake();
        $radio = $this->partialMock(BluetoothRadio::class);
        $address = 'AA:BB:CC:DD:EE:02';
        $radio->shouldReceive('perform')->once()->with('discover')->andReturn([['address' => $address, 'name' => 'Probe', 'rssi' => -56]]);
        $radio->shouldReceive('perform')->twice()->with('read', $address)->andReturn(['observed_at' => now()->toISOString(), 'readings' => [['kind' => 'battery', 'value' => '84']]]);
        $scan = $this->link('serverBluetooth', '', 'serverScanBluetooth');
        $this->panel('serverScanBluetooth', $scan, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverScanBluetooth', $scan, ['confirm' => 'true'])->assertOk();
        $discovery = $this->link('serverBluetooth', '', 'serverBluetoothResult');
        $this->panel('serverBluetoothResult', $discovery)->assertOk()->assertJsonFragment(['badge' => 'serverWaiting']);
        app(BluetoothOperations::class)->execute($discovery);
        $pair = $this->panel('serverBluetoothResult', $discovery)->assertOk()->assertDontSee($address)
            ->assertJsonPath('data.rows.1.name', 'Probe')->json('data.rows.1.id');
        $this->panel('serverPairBluetooth', $pair)->assertOk()->assertDontSee($address);
        $this->panel('serverPairBluetooth', $pair, ['confirm' => 'true'])->assertOk();
        $result = $this->link('serverBluetooth', '', 'serverBluetoothResult');
        app(BluetoothOperations::class)->execute($result);
        $device = $this->link('serverBluetoothResult', $result, 'serverBluetoothDevice');
        $read = $this->link('serverBluetoothDevice', $device, 'serverReadBluetooth');
        $this->panel('serverReadBluetooth', $read, ['confirm' => 'true'])->assertOk();
        app(BluetoothOperations::class)->execute($this->link('serverBluetooth', '', 'serverBluetoothResult'));
        $remove = $this->link('serverBluetoothDevice', $device, 'serverUnpairBluetooth');
        $this->panel('serverUnpairBluetooth', $remove, ['confirm' => 'true'])->assertOk();
        $this->panel('serverBluetoothDevice', $device)->assertNotFound();
        $this->connect(['integrations.manage']);
        $this->panel('serverBluetoothResult', $discovery)->assertNotFound();
        Process::assertNothingRan();
    }

    public function test_bluetooth_only_for_global_integration_managers_no_radio_or_address_disclosure(): void
    {
        $device = app(BluetoothDevices::class)->register($this->actor, [
            'name' => 'Desk probe', 'address' => '00:11:22:33:44:55', 'kinds' => ['temperature'],
        ]);
        $this->panel('serverBluetooth', '', search: 'Desk')->assertOk()
            ->assertJsonFragment(['id' => $device['id'], 'screen' => 'serverBluetoothDevice'])->assertDontSee('00:11:22:33:44:55');
        $this->panel('serverBluetooth', '', search: 'Absent')->assertOk()->assertJsonCount(0, 'data.rows');
        $id = $this->link('serverBluetoothDevice', $device['id'], 'serverEditSource');
        $this->panel('serverEditSource', $id)->assertOk()->assertDontSee('00:11:22:33:44:55');
        $input = ['confirm' => 'true', 'is_enabled' => 'false'];
        $this->panel('serverEditSource', $id, $input)->assertOk();
        $this->assertFalse(BluetoothLink::sole()->is_enabled);
        $this->connect(['integrations.manage'], $this->site);
        $this->panel('serverIntegrations', '')->assertOk()->assertJsonMissing(['screen' => 'serverBluetooth']);
        $this->panel('serverBluetooth', '')->assertForbidden();
        $this->panel('serverBluetoothDevice', $device['id'])->assertForbidden();
        $this->panel('serverEditSource', $id, $input)->assertForbidden();
        Http::assertNothingSent();
    }
}
