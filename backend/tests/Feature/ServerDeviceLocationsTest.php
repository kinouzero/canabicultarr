<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\Site;
use App\Models\User;
use App\Services\AssetAdministration;
use App\Services\NativeDeviceSessions;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerDeviceLocationsTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private const CONFIRM = ['confirm' => 'true'];

    private function connect(array $attributes = []): User
    {
        $actor = User::factory()->create(['permission_grants' => ['assets.manage'], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function link(string $screen, string $id, string $target, string $search = ''): string
    {
        $rows = $this->panel($screen, $id, search: $search)->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $target)['id'];
    }

    public function test_confirmed_changes_preserve_other_locations_and_history_without_operating_hardware(): void
    {
        Http::preventStrayRequests();
        $actor = $this->connect();
        $site = Site::create(['name' => 'Garden']);
        $room = $site->rooms()->create(['name' => 'North']);
        $zone = $room->zones()->create(['name' => 'Table 5%']);
        $power = ['mode' => 'manual', 'provider' => 'home_assistant', 'entity' => 'light.private'];
        $device = $this->placeAsset(Asset::create(['name' => 'Lamp', 'category' => 'light']), ['site_id' => $site->id, 'power_control' => $power]);
        $siteKey = 'site:'.$site->id;
        $zoneKey = 'zone:'.$zone->id;

        $list = $this->link('serverLocation', $siteKey, 'serverLocationDevices');
        $this->assertSame($device->id, $this->link('serverLocationDevices', $list, 'serverDevice', 'amp'));
        $this->panel('serverLocationDevices', $list, search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $places = $this->link('serverDevice', $device->id, 'serverDeviceLocations');
        $picker = $this->link('serverDeviceLocations', $places, 'serverChooseDeviceLocation');
        $this->panel('serverChooseDeviceLocation', $picker)->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonFragment(['label' => 'serverRoom', 'name' => 'Garden › North'])
            ->assertJsonFragment(['label' => 'serverZone', 'name' => 'Garden › North › Table 5%']);
        $add = $this->link('serverChooseDeviceLocation', $picker, 'serverAttachLocation', '%');
        $this->panel('serverAttachLocation', $add)->assertOk()->assertJsonPath('data.subject', 'Lamp · Garden › North › Table 5%')
            ->assertJsonPath('data.values', ['confirm' => 'false']);
        $this->panel('serverAttachLocation', $add, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverAttachLocation', $add, [...self::CONFIRM, 'status' => 'retired'])->assertUnprocessable();
        $this->assertDatabaseCount('asset_assignments', 0);
        $this->panel('serverAttachLocation', $add, self::CONFIRM)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverAttachLocation', $add, self::CONFIRM)->assertConflict();
        $this->panel('serverLocationDevices', $zoneKey)->assertOk()->assertJsonFragment(['screen' => 'serverDevice', 'name' => 'Lamp'])
            ->assertDontSee('light.private');
        $this->panel('serverLocationDevices', 'room:'.$room->id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverDeviceLocations', $places)->assertOk()->assertJsonFragment(['label' => 'serverSite', 'id' => $siteKey])
            ->assertJsonFragment(['label' => 'serverZone', 'id' => $zoneKey]);
        $attached = $device->assignments()->sole();
        $this->assertSame($actor->id, $attached->user_id);
        $this->assertNotNull($attached->asset_context_id);
        $this->assertSame([$site->id, $zone->id], array_column($attached->locations_snapshot, 'id'));

        $remove = $this->link('serverDeviceLocations', $places, 'serverDetachLocation', 'table');
        $this->panel('serverDetachLocation', $remove)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverDetachLocation', $remove, ['confirm' => '1'])->assertUnprocessable();
        $this->panel('serverDetachLocation', $remove, self::CONFIRM)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverDetachLocation', $remove, self::CONFIRM)->assertConflict();
        $this->assertSame($siteKey, $this->link('serverDeviceLocations', $places, 'serverLocation'));
        $this->assertDatabaseCount('asset_assignments', 2);
        $this->assertSame($attached->locations_snapshot, $attached->fresh()->locations_snapshot);
        $this->assertSame($power, $device->fresh()->power_control);
        $this->assertDatabaseCount('device_commands', 0);
        Http::assertNothingSent();
    }

    public function test_scoped_search_keeps_the_selected_room_across_pages(): void
    {
        $site = Site::create(['name' => 'Garden']);
        foreach (range(1, 21) as $number) {
            $room = $site->rooms()->create(['name' => sprintf('Room %02d', $number)]);
        }
        $device = $this->placeAsset(Asset::create(['name' => 'Probe']), ['site_id' => $site->id]);
        $this->connect(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $this->panel('serverChooseDeviceLocation', $device->id, search: 'room')->assertOk()
            ->assertJsonPath('data.hasNext', true)->assertJsonCount(20, 'data.rows');
        $last = $this->panel('serverChooseDeviceLocation', $device->id, search: 'room', page: 2)->assertOk()
            ->assertJsonPath('data.hasNext', false)->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', 'Garden › Room 21')->json('data.rows.0.id');
        $this->panel('serverAttachLocation', $last, self::CONFIRM)->assertOk();
        $this->assertSame($device->id, $this->link('serverLocationDevices', 'room:'.$room->id, 'serverDevice'));
        $this->panel('serverChooseDeviceLocation', $device->id, search: 'Room 21')->assertOk()->assertJsonCount(0, 'data.rows');
    }

    public function test_scope_and_current_edit_permission_apply_even_to_copied_links(): void
    {
        $this->connect();
        $site = Site::create(['name' => 'Garden']);
        $room = $site->rooms()->create(['name' => 'North']);
        $zone = $room->zones()->create(['name' => 'Table']);
        $outside = Site::create(['name' => 'Private']);
        $asset = $this->placeAsset(Asset::create(['name' => 'Fan']), ['zone_id' => $zone->id]);
        $other = $this->placeAsset(Asset::create(['name' => 'Private fan']), ['site_id' => $outside->id]);
        $add = $this->link('serverChooseDeviceLocation', $asset->id, 'serverAttachLocation', 'Private');
        $detach = $this->link('serverDeviceLocations', $asset->id, 'serverDetachLocation');

        $this->connect(['permission_grants' => ['locations.manage']]);
        $this->panel('serverDeviceLocations', $asset->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverLocation', 'name' => 'Garden › North › Table']);
        $this->panel('serverChooseDeviceLocation', $asset->id)->assertForbidden();
        $this->panel('serverAttachLocation', $add, self::CONFIRM)->assertForbidden();
        $this->panel('serverDetachLocation', $detach)->assertForbidden();

        $this->connect(['location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $this->panel('serverLocation', 'room:'.$room->id)->assertOk()->assertJsonMissing(['screen' => 'serverLocationDevices']);
        $this->panel('serverLocationDevices', 'site:'.$site->id)->assertNotFound();
        $this->panel('serverLocationDevices', 'room:'.$room->id)->assertNotFound();
        $this->panel('serverLocationDevices', 'zone:'.$zone->id)->assertOk()->assertJsonFragment(['name' => 'Fan']);
        $this->panel('serverDeviceLocations', $other->id)->assertNotFound();
        $this->panel('serverChooseDeviceLocation', $asset->id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverAttachLocation', $add, self::CONFIRM)->assertNotFound();
        $this->panel('serverDeviceLocations', $asset->id)->assertOk()->assertJsonMissing(['screen' => 'serverDetachLocation']);
        $this->panel('serverDetachLocation', $detach, self::CONFIRM)->assertForbidden();
        $this->assertDatabaseCount('asset_assignments', 0);
    }

    public function test_changed_assignments_or_renamed_destinations_invalidate_pending_confirmations(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'Garden']);
        $room = $site->rooms()->create(['name' => 'North']);
        $asset = Asset::create(['name' => 'Lamp']);
        $pending = $this->link('serverChooseDeviceLocation', $asset->id, 'serverAttachLocation', 'North');
        $room->update(['name' => 'South']);
        $this->panel('serverAttachLocation', $pending, self::CONFIRM)->assertConflict();

        $add = $this->link('serverChooseDeviceLocation', $asset->id, 'serverAttachLocation', 'South');
        $this->panel('serverAttachLocation', $add, self::CONFIRM)->assertOk();
        $remove = $this->link('serverDeviceLocations', $asset->id, 'serverDetachLocation');
        app(AssetAdministration::class)->save($actor, ['add_location' => ['type' => 'site', 'id' => $site->id]], $asset);
        $this->panel('serverDetachLocation', $remove)->assertConflict();
        $this->panel('serverDetachLocation', $remove, self::CONFIRM)->assertConflict();
        $this->assertSame(2, $asset->locations()->count());

        $asset->update(['status' => 'retired']);
        $this->panel('serverChooseDeviceLocation', $asset->id)->assertUnprocessable();
        $this->panel('serverDeviceLocations', $asset->id)->assertOk()->assertJsonMissing(['screen' => 'serverChooseDeviceLocation']);
        $this->panel('serverDeviceLocations', $asset->id, self::CONFIRM)->assertUnprocessable();
        $this->panel('serverDetachLocation', $asset->id)->assertUnprocessable();
        $this->panel('serverLocationDevices', 'other:'.$site->id)->assertUnprocessable();
    }
}
