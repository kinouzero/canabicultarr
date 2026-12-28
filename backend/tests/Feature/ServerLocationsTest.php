<?php

namespace Tests\Feature;

use App\Models\Site;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerLocationsTest extends TestCase
{
    use RefreshDatabase;

    private function connect(array $attributes = []): void
    {
        $actor = User::factory()->create(['permission_grants' => ['locations.manage'], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = ''): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function link(string $screen, string $id, string $target): string
    {
        $rows = $this->panel($screen, $id)->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $target)['id'];
    }

    public function test_removal_requires_permission_confirmation_and_current_location(): void
    {
        $site = Site::create(['name' => 'Garden']);
        $target = 'site:'.$site->id;
        $this->connect();
        $key = $this->link('serverLocation', $target, 'serverDeleteLocation');
        $this->panel('serverDeleteLocation', $key)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverDeleteLocation', $key, ['confirm' => 'false'])->assertUnprocessable();
        $site->update(['name' => 'Revised']);
        $this->panel('serverDeleteLocation', $key, ['confirm' => 'true'])->assertConflict();
        $key = $this->link('serverLocation', $target, 'serverDeleteLocation');
        $this->connect(['permission_grants' => []]);
        $this->panel('serverDeleteLocation', $key, ['confirm' => 'true'])->assertForbidden();
        $this->assertModelExists($site);
        $this->connect();
        $this->panel('serverDeleteLocation', $key, ['confirm' => 'true'])->assertOk();
        $this->assertModelMissing($site);
    }

    public function test_create_navigate_and_edit_scoped_hierarchy_with_default_codes_and_stale_edits(): void
    {
        $this->connect();
        $values = ['name' => 'Garden', 'description' => '', 'watering_alert_days' => '5'];
        $this->panel('serverAddSite', '', $values)->assertOk();
        $site = $this->link('serverLocations', '', 'serverLocation');
        $roomParent = $this->link('serverLocation', $site, 'serverRooms');
        $roomInput = ['name' => 'North', 'description' => '', 'code' => '', 'watering_alert_days' => ''];
        $this->panel('serverAddRoom', $this->link('serverRooms', $roomParent, 'serverAddRoom'), $roomInput)->assertOk();
        $room = $this->link('serverRooms', $site, 'serverLocation');
        $zoneParent = $this->link('serverLocation', $room, 'serverZones');
        $this->panel('serverAddZone', $this->link('serverZones', $zoneParent, 'serverAddZone'),
            ['name' => 'Table', 'code' => 'b-1', 'description' => '', 'watering_alert_days' => ''])->assertOk();
        $this->assertMatchesRegularExpression('/^R-[A-Z0-9]{12}$/', Site::sole()->rooms()->sole()->code);
        $this->panel('serverZones', $room, search: 'b-1')->assertOk()->assertJsonFragment(['detail' => 'B-1']);
        $this->panel('serverZones', $room, search: '%')->assertJsonMissing(['name' => 'Table']);
        $siteRow = collect($this->panel('serverLocations')->assertOk()->json('data.rows'))->sole('screen', 'serverLocation');
        $this->assertSame(1, $siteRow['card']['roomCount']);
        $this->assertSame(1, $siteRow['card']['zoneCount']);
        $zone = $this->link('serverZones', $room, 'serverLocation');
        $edit = $this->link('serverLocation', $zone, 'serverEditZone');
        $fields = $this->panel('serverEditZone', $edit)->assertOk()->json('data.values');
        $this->panel('serverEditZone', $edit, ['room_id' => $room, ...$fields])->assertStatus(422);
        $this->panel('serverEditZone', $edit, [...$fields, 'watering_alert_days' => '0'])->assertStatus(422);
        $this->panel('serverEditZone', $edit, [...$fields, 'description' => 'Revised'])->assertOk();
        $this->panel('serverEditZone', $edit, $fields)->assertStatus(409);
        $this->panel('serverLocation', $zone)->assertOk()->assertJsonFragment(['detail' => 'Revised']);
        $this->panel('serverAddZone', $site, $fields)->assertStatus(422);
        $this->panel('serverEditRoom', $edit)->assertStatus(422);
    }

    public function test_ancestor_navigation_does_not_disclose_notes_or_expand_a_zone_grant(): void
    {
        $site = Site::create(['name' => 'Garden', 'description' => 'Private site info']);
        $room = $site->rooms()->create(['name' => 'South', 'description' => 'Private room info']);
        $zone = $room->zones()->create(['name' => 'Table']);
        $other = $room->zones()->create(['name' => 'Outside']);
        $this->connect(['location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $this->panel('serverLocations')->assertOk()->assertJsonMissingPath('data.rows.0.card');
        $siteId = $this->link('serverLocations', '', 'serverLocation');
        $this->panel('serverLocation', $siteId)->assertOk()->assertJsonCount(1, 'data.rows')->assertDontSee('Private site info');
        $roomId = $this->link('serverRooms', $siteId, 'serverLocation');
        $this->panel('serverLocation', $roomId)->assertOk()->assertJsonCount(1, 'data.rows')->assertDontSee('Private room info');
        $this->panel('serverZones', $roomId)->assertOk()->assertJsonCount(1, 'data.rows')->assertDontSee('Outside');
        $this->panel('serverLocation', 'zone:'.$other->id)->assertNotFound();
        $this->panel('serverAddSite')->assertForbidden();
        $this->panel('serverAddZone', $roomId, ['name' => 'Not allowed', 'code' => '', 'description' => '', 'watering_alert_days' => ''])->assertForbidden();
        $this->assertNotEmpty($this->link('serverLocation', 'zone:'.$zone->id, 'serverEditZone'));
        $this->assertSame('zone:'.$zone->id, $this->link('serverLocation', 'zone:'.$zone->id, 'serverPlantList'));
    }

    public function test_readers_can_browse_without_access_to_editors(): void
    {
        $site = Site::create(['name' => 'Remote', 'description' => 'Readable']);
        $this->connect(['permission_grants' => []]);
        $this->panel('serverLocation', 'site:'.$site->id)->assertOk()->assertJsonFragment(['detail' => 'Readable'])->assertDontSee('serverEditSite');
        $this->panel('serverAddRoom', 'site:'.$site->id)->assertForbidden();
        $this->panel('serverLocations', '', ['name' => 'Not allowed'])->assertStatus(422);
    }
}
