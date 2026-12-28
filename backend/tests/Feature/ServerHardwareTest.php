<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\HomeAssistantDevice;
use App\Models\HomebridgeDevice;
use App\Models\Site;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerHardwareTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private const POWER = ['mode' => 'auto', 'on_at' => '07:30', 'off_at' => '21:00', 'timezone' => 'Europe/Paris', 'confirm' => 'true'];

    protected function setUp(): void
    {
        parent::setUp();
        Http::preventStrayRequests();
        config(['home_assistant.url' => 'https://control.example.test', 'home_assistant.token' => 'fixture', 'homebridge.url' => '']);
    }

    private function connect(array $grants = ['assets.manage', 'integrations.manage'], ?array $locations = null): User
    {
        $user = User::factory()->create(['permission_grants' => $grants, 'location_access' => $locations]);
        $this->withToken(app(NativeDeviceSessions::class)->login($user, 'Test client')['token']);

        return $user;
    }

    private function link(string $screen, string $id, string $target, string $search = ''): string
    {
        $rows = $this->panel($screen, $id, search: $search)->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $target)['id'];
    }

    public function test_create_and_edit_hardware_with_assignment_and_revision_checks(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'Garden']);
        $room = $site->rooms()->create(['name' => 'Room 30%']);
        $this->panel('serverHardware', '')->assertOk()->assertJsonFragment(['screen' => 'serverAddDevice'])
            ->assertJsonFragment(['screen' => 'serverChooseDevicePlace']);
        $location = $this->link('serverChooseDevicePlace', '', 'serverAddDevice', '%');
        $this->assertSame('room:'.$room->id, $location);
        $fields = $this->panel('serverAddDevice', $location)->assertOk()->assertJsonPath('data.subject', 'Room 30%')
            ->assertJsonPath('data.values.confirm', 'false')->json('data.values');
        $fields = [...$fields, 'name' => 'West lamp', 'category' => 'light', 'asset_tag' => 'B-10', 'description' => 'New'];
        $this->panel('serverAddDevice', $location, $fields)->assertUnprocessable();
        $fields['confirm'] = 'true';
        $this->panel('serverAddDevice', $location, [...$fields, 'power_control' => 'manual'])->assertUnprocessable();
        $this->panel('serverAddDevice', $location, [...$fields, 'category' => 'unknown'])->assertUnprocessable();
        $this->assertDatabaseCount('assets', 0);
        $this->panel('serverAddDevice', $location, $fields)->assertOk()->assertJsonPath('data.saved', true);
        $device = Asset::sole();
        $this->assertSame($room->id, $device->locations()->sole()->room_id);
        $this->assertSame($actor->id, $device->assignments()->sole()->user_id);
        $edit = $this->link('serverDevice', $device->id, 'serverEditDevice');
        $this->panel('serverEditDevice', $edit)->assertOk()->assertJsonPath('data.values', [...$fields, 'confirm' => 'false']);
        $this->panel('serverEditDevice', $edit, [...$fields, 'name' => 'East lamp', 'description' => ''])->assertOk();
        $this->panel('serverEditDevice', $edit, $fields)->assertConflict();
        $this->assertSame('East lamp', $device->fresh()->name);
        $this->assertNull($device->fresh()->description);
        $this->assertSame($room->id, $device->locations()->sole()->room_id);
        $this->assertDatabaseCount('asset_assignments', 1);
        Http::assertNothingSent();
    }

    public function test_scoped_editors_and_readers_cannot_enter_hidden_or_global_editors(): void
    {
        $site = Site::create(['name' => 'Garden']);
        $other = Site::create(['name' => 'Private']);
        $lamp = $this->placeAsset(Asset::create(['category' => 'light', 'name' => 'Lamp']), ['site_id' => $site->id]);
        $this->connect();
        $edit = $this->link('serverDevice', $lamp->id, 'serverEditDevice');
        $picker = $this->link('serverDevice', $lamp->id, 'serverChooseControl');
        $this->connect(['assets.manage', 'integrations.manage'], [['type' => 'site', 'id' => $site->id]]);
        $this->panel('serverHardware', '')->assertOk()->assertJsonMissing(['screen' => 'serverAddDevice']);
        $this->panel('serverChooseDevicePlace', '')->assertOk()->assertJsonCount(1, 'data.rows')->assertDontSee('Private');
        $this->panel('serverAddDevice', '')->assertForbidden();
        $this->panel('serverAddDevice', 'site:'.$other->id)->assertNotFound();
        $this->panel('serverChooseControl', $picker)->assertForbidden();
        $this->panel('serverEditDevice', $edit)->assertOk();
        $this->connect(['assets.manage'], []);
        $this->panel('serverEditDevice', $edit)->assertNotFound();
        $this->connect([]);
        $this->panel('serverDevice', $lamp->id)->assertOk()->assertJsonMissing(['screen' => 'serverEditDevice']);
        $this->panel('serverAddDevice', 'site:'.$site->id)->assertForbidden();
        $this->panel('serverEditDevice', $edit)->assertForbidden();
        Http::assertNothingSent();
    }

    public function test_control_configuration_is_confirmed_and_revalidated_without_sending_commands(): void
    {
        $actor = $this->connect();
        $device = Asset::create(['name' => 'Fan', 'category' => 'fan']);
        Http::fake(['*/api/states' => fn () => Http::response([
            ['entity_id' => 'fan.private_target', 'attributes' => ['friendly_name' => 'Air 50%'], 'state' => 'off'],
            ['entity_id' => 'fan.disabled', 'attributes' => ['friendly_name' => 'Unavailable'], 'state' => 'unavailable'],
            ['entity_id' => 'sensor.ignored', 'state' => '22'],
        ])]);
        $picker = $this->link('serverDevice', $device->id, 'serverChooseControl');
        $this->panel('serverChooseControl', $picker)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertDontSee('private_target')->assertDontSee('control.example.test')->assertDontSee('Unavailable');
        $target = $this->link('serverChooseControl', $picker, 'serverPowerSettings', '%');
        $this->panel('serverPowerSettings', $target)->assertOk()->assertJsonPath('data.subject', 'Fan · Air 50%')
            ->assertJsonPath('data.values.mode', 'manual')->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverPumpSettings', $target)->assertUnprocessable();
        $this->panel('serverPowerSettings', $target, [...self::POWER, 'confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverPowerSettings', $target, [...self::POWER, 'entity' => 'light.other'])->assertUnprocessable();
        $this->panel('serverPowerSettings', $target, [...self::POWER, 'on_at' => '21:00'])->assertUnprocessable();
        $this->panel('serverPowerSettings', $target, [...self::POWER, 'timezone' => 'Nowhere'])->assertUnprocessable();
        $this->assertNull($device->fresh()->power_control);
        $this->panel('serverPowerSettings', $target, self::POWER)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverPowerSettings', $target, self::POWER)->assertConflict();
        $settings = $device->fresh()->power_control;
        $this->assertSame('fan.private_target', $settings['entity']);
        $this->assertSame($actor->uuid, $settings['owner_uuid']);
        $this->assertSame('Europe/Paris', $settings['timezone']);
        $this->assertSame($device->id, $this->link('serverSchedule', $device->id, 'serverDevice'));
        $edit = $this->link('serverDevice', $device->id, 'serverPowerSettings');
        $this->panel('serverPowerSettings', $edit)->assertOk()->assertJsonPath('data.values', [...self::POWER, 'confirm' => 'false'])
            ->assertDontSee('private_target')->assertDontSee($actor->uuid);
        $this->connect(['assets.manage']);
        $this->panel('serverPowerSettings', $edit, [...self::POWER, 'mode' => 'manual'])->assertOk();
        $this->assertSame('manual', $device->fresh()->power_control['mode']);
        $this->assertArrayNotHasKey('on_at', $device->fresh()->power_control);
        $remove = $this->link('serverDevice', $device->id, 'serverDisconnectControl');
        $this->panel('serverDisconnectControl', $remove, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverDisconnectControl', $remove, ['confirm' => 'true'])->assertOk();
        $this->assertNull($device->fresh()->power_control);
        $this->assertDatabaseCount('device_commands', 0);
        Http::assertNotSent(fn ($request) => $request->method() !== 'GET');
    }

    public function test_only_current_targets_of_the_imported_pump_are_available_to_its_editor(): void
    {
        $this->connect(['assets.manage']);
        $device = Asset::create(['name' => 'Line A', 'category' => 'pump']);
        $this->panel('serverDevice', $device->id)->assertOk()->assertJsonMissing(['screen' => 'serverChooseControl']);
        HomeAssistantDevice::create(['asset_id' => $device->id, 'source_key' => 'device:fixture',
            'instance_key' => hash('sha256', config('home_assistant.url'))]);
        Http::fake([
            '*/api/states' => fn () => Http::response([
                ['entity_id' => 'switch.fixture', 'state' => 'off', 'attributes' => ['friendly_name' => 'Pump A']],
                ['entity_id' => 'switch.other', 'state' => 'on', 'attributes' => ['friendly_name' => 'Private']],
            ]),
            '*/api/template' => fn () => Http::response([
                ['entity_id' => 'switch.fixture', 'device_id' => 'fixture'],
                ['entity_id' => 'switch.other', 'device_id' => 'other'],
            ]),
        ]);
        $picker = $this->link('serverDevice', $device->id, 'serverChooseControl');
        $this->panel('serverChooseControl', $picker)->assertOk()->assertDontSee('Private')->assertJsonCount(1, 'data.rows');
        $target = $this->link('serverChooseControl', $picker, 'serverPumpSettings');
        $this->panel('serverPumpSettings', $target)->assertOk()->assertJsonPath('data.values.mode', 'auto');
        $settings = ['mode' => 'timer', 'seconds' => '60', 'confirm' => 'true'];
        $this->panel('serverPumpSettings', $target, [...$settings, 'seconds' => '0'])->assertUnprocessable();
        $this->panel('serverPumpSettings', $target, $settings)->assertOk();
        $this->assertSame('switch.fixture', $device->fresh()->pump_control['entity']);
        $edit = $this->link('serverDevice', $device->id, 'serverPumpSettings');
        $this->panel('serverPumpSettings', $edit)->assertOk()->assertJsonPath('data.values.seconds', '60');
        config(['home_assistant.url' => 'https://other.example.test']);
        $this->panel('serverPumpSettings', $edit, [...$settings, 'seconds' => '90'])->assertConflict();
        $this->assertSame(60, $device->fresh()->pump_control['seconds']);
        Http::assertNotSent(fn ($request) => ! str_ends_with($request->url(), '/api/states') && ! str_ends_with($request->url(), '/api/template'));
        $this->assertDatabaseCount('pump_activations', 0);
    }

    public function test_homebridge_target_must_remain_writable_and_linked_to_the_same_device(): void
    {
        $this->connect();
        config(['homebridge.url' => 'https://bridge.example.test', 'homebridge.username' => 'fixture', 'homebridge.password' => 'demo-password']);
        $device = Asset::create(['name' => 'Lamp', 'category' => 'socket']);
        $link = HomebridgeDevice::create(['asset_id' => $device->id, 'source_key' => 'device:'.hash('sha256', 'bridge:2'),
            'instance_key' => hash('sha256', config('homebridge.url'))]);
        $service = ['uniqueId' => str_repeat('b', 64), 'serviceName' => 'Outlet', 'instance' => ['username' => 'bridge'], 'aid' => 2,
            'serviceCharacteristics' => [['type' => 'On', 'canWrite' => true]]];
        Http::fake([
            '*/api/auth/login' => Http::response(['access_token' => 'demo-access-token', 'expires_in' => 300]),
            '*/api/accessories' => Http::sequence()->push([$service])->push([[
                ...$service, 'serviceCharacteristics' => [['type' => 'On', 'canWrite' => false]],
            ]])->push([$service]),
        ]);
        $picker = $this->link('serverDevice', $device->id, 'serverChooseControl');
        $this->assertStringEndsWith(':homebridge', $picker);
        $target = $this->panel('serverChooseControl', $picker)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertDontSee('demo-access-token')->assertDontSee($service['uniqueId'])->json('data.rows.0.id');
        $this->panel('serverPowerSettings', $target, self::POWER)->assertConflict();
        $this->assertNull($device->fresh()->power_control);
        $this->panel('serverPowerSettings', $target)->assertOk();
        $link->delete();
        $this->panel('serverPowerSettings', $target, self::POWER)->assertConflict();
        $this->assertNull($device->fresh()->power_control);
        Http::assertSentCount(4);
        $this->assertDatabaseCount('device_commands', 0);
    }
}
