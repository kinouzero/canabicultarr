<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\MeasurementType;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use App\Services\SensorAdministration;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerPlantDevicesTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private User $manager;

    private Site $site;

    protected function setUp(): void
    {
        parent::setUp();
        Http::preventStrayRequests();
        $this->manager = User::factory()->create(['permission_grants' => ['plants.manage', 'sensors.manage']]);
        $this->site = Site::create(['name' => 'Visible']);
    }

    private function connect(?User $actor = null): void
    {
        $this->withToken(app(NativeDeviceSessions::class)->login($actor ?? $this->manager, 'Test client')['token']);
    }

    private function plants(array $devices, int $count = 1, ?Site $site = null): array
    {
        return app(PlantTracking::class)->createBatch($this->manager, [
            'request_id' => (string) Str::uuid(), 'name' => 'Trial', 'planned' => true, 'batch_size' => $count,
            'strain_id' => Strain::firstOrCreate(['name' => 'Sample'])->id, 'device_ids' => $devices,
            'location' => ['type' => 'site', 'id' => ($site ?? $this->site)->id],
        ]);
    }

    public function test_confirmed_changes_preserve_other_links_and_trim_only_removed_channels(): void
    {
        $probe = Asset::create(['name' => 'Probe', 'category' => 'sensor']);
        $spare = Asset::create(['name' => 'Probe 2', 'category' => 'sensor']);
        $type = MeasurementType::create(['name' => 'Air temperature', 'code' => 'air_temp', 'unit' => '°C']);
        $channels = [];
        foreach ([$probe, $spare] as $device) {
            $channels[] = app(SensorAdministration::class)->save($this->manager, [
                'device_id' => $device->id, 'name' => $device->name, 'channel_key' => 'temp', 'measurement_type_id' => $type->id,
            ])->id;
        }
        $lamp = Asset::create(['name' => 'Lamp', 'category' => 'light', 'asset_tag' => 'Shelf_10%', 'status' => 'maintenance']);
        [$plant, $other] = $this->plants([$probe->id, $spare->id], 2);
        $plant->update(['summary_sensor_ids' => $channels]);
        $this->connect();

        $this->panel('serverPlant', $plant->id)->assertOk()
            ->assertJsonFragment(['screen' => 'serverPlantDevices', 'id' => $plant->id])
            ->assertJsonFragment(['screen' => 'serverPlantChannels', 'id' => $plant->id]);
        $this->panel('serverPlantDevices', $plant->id)->assertOk()
            ->assertJsonFragment(['screen' => 'serverChoosePlantDevice'])
            ->assertJsonFragment(['screen' => 'serverPlantChannels'])
            ->assertJsonFragment(['screen' => 'serverDevice', 'id' => $probe->id]);
        $attach = $plant->id.':1:'.$lamp->id;
        $this->panel('serverChoosePlantDevice', $plant->id, search: 'sHeLf_10%')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverAttachPlantDevice', 'id' => $attach, 'name' => $lamp->name, 'badge' => 'maintenance']);
        $this->panel('serverAttachPlantDevice', $attach)->assertOk()
            ->assertJsonPath('data.subject', $plant->displayName().' · Lamp')->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'true', 'device_ids' => ''])->assertUnprocessable();
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame($channels, $plant->refresh()->summary_sensor_ids);
        $this->assertSame(2, $plant->version);
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverAttachPlantDevice', $plant->id.':2:'.$lamp->id, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverChoosePlantDevice', $plant->id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverDevice', $lamp->id)->assertOk()->assertJsonFragment(['screen' => 'serverDevicePlants', 'id' => $lamp->id]);
        $this->panel('serverDevicePlants', $lamp->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverPlant', 'id' => $plant->id]);

        $detach = $plant->id.':2:'.$probe->id;
        $this->panel('serverPlantDevices', $plant->id)->assertOk()->assertJsonFragment(['screen' => 'serverDetachPlantDevice', 'id' => $detach]);
        $this->panel('serverDetachPlantDevice', $detach)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverDetachPlantDevice', $detach, ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame([$channels[1]], $plant->refresh()->summary_sensor_ids);
        $this->assertSame(3, $plant->version);
        $this->assertEqualsCanonicalizing([$spare->id, $lamp->id], $plant->devices()->pluck('assets.id')->all());
        $this->assertTrue($other->devices()->whereKey($probe->id)->exists());
        $this->assertSame(2, $plant->events()->where('kind', 'updated')->count());
        Http::assertNothingSent();
    }

    public function test_hidden_assignments_block_changes_even_when_access_changes_after_preview(): void
    {
        $hiddenSite = Site::create(['name' => 'Secret']);
        $visible = Asset::create(['name' => 'Visible lamp']);
        $shared = Asset::create(['name' => 'Shared probe']);
        $candidate = $this->placeAsset(Asset::create(['name' => 'Candidate']), ['site_id' => $this->site->id]);
        $hidden = $this->placeAsset(Asset::create(['name' => 'Private']), ['site_id' => $hiddenSite->id]);
        [$plant] = $this->plants([$visible->id, $shared->id]);
        [$outside] = $this->plants([$hidden->id], site: $hiddenSite);
        $this->connect(User::factory()->create(['permission_grants' => ['plants.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $attach = $plant->id.':1:'.$candidate->id;
        $detach = $plant->id.':1:'.$visible->id;

        $this->panel('serverPlantDevices', $outside->id)->assertNotFound();
        $this->panel('serverDevicePlants', $hidden->id)->assertNotFound();
        $this->panel('serverChoosePlantDevice', $plant->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['id' => $attach])->assertJsonMissing(['name' => $hidden->name]);
        $this->panel('serverAttachPlantDevice', $plant->id.':1:'.$hidden->id, ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverAttachPlantDevice', $attach)->assertOk();
        $this->panel('serverDetachPlantDevice', $detach)->assertOk();
        $this->placeAsset($shared, ['site_id' => $hiddenSite->id]);
        $this->panel('serverPlantDevices', $plant->id)->assertOk()
            ->assertJsonFragment(['name' => $visible->name])->assertJsonMissing(['name' => $shared->name])
            ->assertJsonMissing(['screen' => 'serverDetachPlantDevice'])->assertJsonMissing(['screen' => 'serverChoosePlantDevice']);
        $this->panel('serverChoosePlantDevice', $plant->id)->assertForbidden();
        $this->panel('serverDevicePlants', $shared->id)->assertNotFound();
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'true'])->assertForbidden();
        $this->panel('serverDetachPlantDevice', $detach, ['confirm' => 'true'])->assertForbidden();
        $this->assertDatabaseHas('plant_device', ['plant_id' => $plant->id, 'asset_id' => $shared->id]);
        $this->assertDatabaseHas('plant_device', ['plant_id' => $plant->id, 'asset_id' => $visible->id]);
        $this->assertSame(1, $plant->fresh()->version);

        $this->placeAsset($shared, ['site_id' => $this->site->id]);
        $this->panel('serverAttachPlantDevice', $attach, ['confirm' => 'true'])->assertOk();
        $this->assertEqualsCanonicalizing([$visible->id, $shared->id, $candidate->id], $plant->devices()->pluck('assets.id')->all());
    }

    public function test_read_only_plant_viewers_can_open_equipment_and_its_plants_without_editing(): void
    {
        $device = Asset::create(['name' => 'Light']);
        [$plant] = $this->plants([$device->id]);
        $this->connect(User::factory()->create(['permission_grants' => []]));
        $key = $plant->id.':1:'.$device->id;
        $this->panel('serverPlantDevices', $plant->id)->assertOk()
            ->assertJsonFragment(['screen' => 'serverDevice', 'id' => $device->id])
            ->assertJsonMissing(['screen' => 'serverDetachPlantDevice'])->assertJsonMissing(['screen' => 'serverChoosePlantDevice']);
        $this->panel('serverDevicePlants', $device->id)->assertOk()->assertJsonFragment(['screen' => 'serverPlant', 'id' => $plant->id]);
        $this->panel('serverChoosePlantDevice', $plant->id)->assertForbidden();
        $this->panel('serverAttachPlantDevice', $key)->assertForbidden();
        $this->panel('serverDetachPlantDevice', $key, ['confirm' => 'true'])->assertForbidden();
    }

    public function test_retired_devices_archived_plants_and_invalid_requests_are_rejected(): void
    {
        $device = Asset::create(['name' => 'Old', 'status' => 'retired']);
        [$plant] = $this->plants([]);
        $this->connect();
        $key = $plant->id.':1:'.$device->id;
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverPlantChannels']);
        $this->panel('serverChoosePlantDevice', $plant->id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverAttachPlantDevice', $key, ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverDetachPlantDevice', $key, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverPlantDevices', $plant->id, ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverAttachPlantDevice', $key.':other')->assertUnprocessable();
        $this->panel('serverAttachPlantDevice', $plant->id.':01:'.$device->id)->assertUnprocessable();
        $this->panel('serverAttachPlantDevice', $key, page: 2)->assertUnprocessable();
        $device->update(['status' => 'active']);
        $plant->update(['phase' => 'archived']);
        $this->panel('serverPlantDevices', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverChoosePlantDevice']);
        $this->panel('serverAttachPlantDevice', $key, ['confirm' => 'true'])->assertConflict();
        $this->assertSame(1, $plant->fresh()->version);
    }

    public function test_equipment_picker_and_reverse_plant_list_are_paged_and_search_is_literal(): void
    {
        $assets = [];
        for ($i = 1; $i <= 21; $i++) {
            $assets[] = Asset::create(['name' => sprintf('Light %02d', $i)]);
        }
        $all = array_column($assets, 'id');
        [$linked] = $this->plants($all);
        [$other] = $this->plants([$all[0]], 20);
        [$empty] = $this->plants([]);
        $this->connect();
        $this->panel('serverChoosePlantDevice', $empty->id)->assertOk()->assertJsonPath('data.hasNext', true);
        $this->panel('serverChoosePlantDevice', $empty->id, page: 2)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', 'Light 21');
        $this->panel('serverChoosePlantDevice', $empty->id, search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverPlantDevices', $linked->id)->assertOk()->assertJsonCount(40, 'data.rows')->assertJsonPath('data.hasNext', true);
        $this->panel('serverPlantDevices', $linked->id, page: 2)->assertOk()->assertJsonCount(4, 'data.rows')->assertJsonPath('data.hasNext', false);
        $this->panel('serverDetachPlantDevice', $linked->id.':1:'.$all[20], ['confirm' => 'true'])->assertOk();
        $this->assertEqualsCanonicalizing(array_slice($all, 0, 20), $linked->devices()->pluck('assets.id')->all());
        $this->panel('serverDevicePlants', $all[0])->assertOk()->assertJsonPath('data.hasNext', true);
        $this->panel('serverDevicePlants', $all[0], page: 2)->assertOk()->assertJsonCount(1, 'data.rows');
        $this->panel('serverDevicePlants', $all[0], search: '#'.$other->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['id' => $other->id]);
    }

    public function test_full_assignment_list_cannot_exceed_the_plant_edit_limit(): void
    {
        $ids = [];
        for ($i = 1; $i <= 100; $i++) {
            $ids[] = Asset::create(['name' => 'Device '.$i])->id;
        }
        [$plant] = $this->plants($ids);
        $extra = Asset::create(['name' => 'Another device']);
        $this->connect();
        $this->panel('serverPlantDevices', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverChoosePlantDevice'])
            ->assertJsonFragment(['screen' => 'serverDetachPlantDevice']);
        $this->panel('serverAttachPlantDevice', $plant->id.':1:'.$extra->id, ['confirm' => 'true'])->assertUnprocessable();
        $this->assertEqualsCanonicalizing($ids, $plant->devices()->pluck('assets.id')->all());
    }
}
