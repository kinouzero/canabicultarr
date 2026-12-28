<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\AssetContext;
use App\Models\HomeAssistantLink;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerPlantChannelsTest extends TestCase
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

    private function channels(Asset $device, int $count = 2): array
    {
        $type = MeasurementType::firstOrCreate(['code' => 'air_temp'], ['name' => 'Temperature', 'unit' => '°C']);
        $ids = [];
        for ($i = 1; $i <= $count; $i++) {
            $ids[] = $device->sensors()->forceCreate([
                'name' => sprintf('Channel %03d', $i), 'channel_key' => 'temp_'.$i, 'measurement_type_id' => $type->id,
                'is_enabled' => $i !== 2,
            ])->id;
        }

        return $ids;
    }

    public function test_card_exposes_a_channel_preview_only_when_assigned_channels_exist(): void
    {
        $device = Asset::create(['name' => 'Probe', 'category' => 'sensor']);
        [$plant] = $this->plants([$device->id]);
        $this->connect();
        $links = fn () => collect($this->panel('serverPlantList', '')->assertOk()->json('data.rows.0.card.links'));
        $this->assertFalse($links()->contains('screen', 'serverPlantChannels'));
        $this->channels($device, 1);
        $this->assertSame($plant->id, $links()->sole('screen', 'serverPlantChannels')['id']);
    }

    public function test_reorder_hide_and_reset_change_only_this_plant_and_reject_stale_forms(): void
    {
        $probe = Asset::create(['name' => 'Probe', 'category' => 'sensor']);
        [$first, $second] = $this->channels($probe);
        [$plant, $other] = $this->plants([$probe->id], 2);
        $this->connect();
        $channels = fn () => collect($this->panel('serverPlantChannels', $plant->id)->assertOk()->json('data.rows'))
            ->where('screen', 'serverChannel')->pluck('id')->all();
        $this->assertSame([$first, $second], $channels());
        $choose = $this->panel('serverChoosePlantChannel', $plant->id, search: '002')->assertOk()->assertJsonCount(1, 'data.rows');
        $edit = $choose->json('data.rows.0.id');
        $this->panel('serverEditPlantChannel', $edit)->assertOk()->assertJsonPath('data.values', ['visible' => 'true', 'position' => '2']);
        $this->panel('serverEditPlantChannel', $edit, ['visible' => 'true', 'position' => '1'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame([$second, $first], $channels());
        $this->panel('serverEditPlantChannel', $edit, ['visible' => 'false', 'position' => '2'])->assertConflict();
        $this->panel('serverEditPlantChannel', $plant->id.':2:'.$first, ['visible' => 'false', 'position' => '2'])->assertOk();
        $this->assertSame([$second], $channels());
        $this->panel('serverChoosePlantChannel', $plant->id)->assertOk()->assertJsonFragment(['badge' => 'serverChannelHidden']);
        $this->panel('serverHidePlantChannels', $plant->id.':3')->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverHidePlantChannels', $plant->id.':3', ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverHidePlantChannels', $plant->id.':3', ['confirm' => 'true'])->assertOk();
        $this->assertSame([], $channels());
        $this->assertSame([], $plant->refresh()->summary_sensor_ids);
        $this->panel('serverResetPlantChannels', $plant->id.':4', ['confirm' => 'true'])->assertOk();
        $this->assertSame([$first, $second], $channels());
        $this->assertNull($plant->refresh()->summary_sensor_ids);
        $this->assertNull($other->refresh()->summary_sensor_ids);
        $this->assertSame(1, $other->version);
        $this->assertDatabaseHas('sensors', ['id' => $first, 'is_enabled' => true]);
        $this->assertDatabaseHas('sensors', ['id' => $second, 'is_enabled' => false]);
    }

    public function test_summary_only_attributes_measurements_recorded_while_the_plant_was_linked(): void
    {
        $device = Asset::create(['name' => 'Probe', 'category' => 'sensor']);
        [$id] = $this->channels($device, 1);
        $link = HomeAssistantLink::create(['sensor_id' => $id,
            'instance_key' => hash('sha256', 'instance'), 'entity_id' => 'sensor.example']);
        [$original] = $this->plants([$device->id]);
        $context = AssetContext::where('asset_id', $device->id)->orderByDesc('id')->firstOrFail();
        Measurement::create(['sensor_id' => $id, 'home_assistant_link_id' => $link->id, 'quality' => 'good',
            'asset_context_id' => $context->id, 'value' => '21.7', 'unit' => '°C', 'observed_at' => now(), 'received_at' => now()]);
        [$later] = $this->plants([$device->id]);
        $this->connect();
        $this->panel('serverPlantChannels', $original->id)->assertOk()->assertJsonFragment(['detail' => '21.7 °C']);
        $this->panel('serverPlantChannels', $later->id)->assertOk()->assertJsonMissing(['detail' => '21.7 °C'])
            ->assertJsonFragment(['badge' => 'waitingForValue']);
    }

    public function test_edit_requires_access_to_the_entire_assignment_and_a_linked_channel(): void
    {
        $probe = $this->placeAsset(Asset::create(['name' => 'Probe']), ['site_id' => $this->site->id]);
        $spare = $this->placeAsset(Asset::create(['name' => 'Other']), ['site_id' => $this->site->id]);
        [$id] = $this->channels($probe);
        [$unrelated] = $this->channels($spare);
        [$plant] = $this->plants([$probe->id]);
        $this->connect(User::factory()->create(['permission_grants' => []]));
        $this->panel('serverPlantChannels', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverChoosePlantChannel']);
        $this->panel('serverChoosePlantChannel', $plant->id)->assertForbidden();
        $this->panel('serverHidePlantChannels', $plant->id.':1', ['confirm' => 'true'])->assertForbidden();
        $this->connect(User::factory()->create(['permission_grants' => ['plants.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $this->panel('serverEditPlantChannel', $plant->id.':1:'.$unrelated, ['visible' => 'true', 'position' => '1'])->assertNotFound();
        $edit = $plant->id.':1:'.$id;
        $this->panel('serverEditPlantChannel', $edit)->assertOk();
        foreach (['0', '-1', '101', '1.2'] as $value) {
            $this->panel('serverEditPlantChannel', $edit, ['visible' => 'true', 'position' => $value])->assertUnprocessable();
        }
        $this->placeAsset($probe, ['site_id' => Site::create(['name' => 'Private'])->id]);
        $this->panel('serverPlantChannels', $plant->id)->assertOk()->assertJsonMissing(['id' => $id])
            ->assertJsonFragment(['label' => 'serverPartialAssignment']);
        $this->panel('serverEditPlantChannel', $edit, ['visible' => 'false', 'position' => '1'])->assertForbidden();
        $this->assertSame(1, $plant->refresh()->version);
    }

    public function test_hidden_equipment_does_not_push_visible_channels_onto_a_later_page(): void
    {
        $shared = $this->placeAsset(Asset::create(['name' => 'Visible']), ['site_id' => $this->site->id]);
        $moved = $this->placeAsset(Asset::create(['name' => 'Moved']), ['site_id' => $this->site->id]);
        [$visible] = $this->channels($shared, 1);
        $hidden = $this->channels($moved, 20);
        [$plant] = $this->plants([$shared->id, $moved->id]);
        $plant->update(['summary_sensor_ids' => [...$hidden, $visible]]);
        $this->placeAsset($moved, ['site_id' => Site::create(['name' => 'Private'])->id]);
        $this->connect(User::factory()->create(['permission_grants' => [],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $this->panel('serverPlantChannels', $plant->id)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.id', $visible);
    }

    public function test_default_pages_beyond_one_hundred_remain_readable_without_truncating_the_selection(): void
    {
        $probe = Asset::create(['name' => 'Probe']);
        $ids = $this->channels($probe, 101);
        [$plant] = $this->plants([$probe->id]);
        $this->connect();
        $this->panel('serverPlantChannels', $plant->id)->assertOk()->assertJsonPath('data.hasNext', true)
            ->assertJsonFragment(['label' => 'serverChannelLimit'])->assertJsonMissing(['screen' => 'serverChoosePlantChannel']);
        $this->panel('serverPlantChannels', $plant->id, page: 6)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $ids[100])->assertJsonPath('data.hasNext', false);
        $show = ['visible' => 'true', 'position' => '100'];
        $this->panel('serverEditPlantChannel', $plant->id.':1:'.$ids[100], $show)->assertUnprocessable();
        $this->panel('serverHidePlantChannels', $plant->id.':1', ['confirm' => 'true'])->assertOk();
        $this->panel('serverEditPlantChannel', $plant->id.':2:'.$ids[100], $show)->assertOk();
        $this->assertSame([$ids[100]], $plant->refresh()->summary_sensor_ids);
    }
}
