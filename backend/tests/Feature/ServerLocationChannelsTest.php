<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\MeasurementType;
use App\Models\Site;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\UiPreferences;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Redis;
use PHPUnit\Framework\Attributes\RequiresPhpExtension;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerLocationChannelsTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private const CONFIRM = ['confirm' => 'true'];

    private function connect(array $attributes = []): User
    {
        $actor = User::factory()->create(['permission_grants' => [], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function link(string $screen, string $id, string $target, string $search = ''): string
    {
        $rows = $this->panel($screen, $id, search: $search)->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $target)['id'];
    }

    private function channels(string $kind, string $id, int $count = 2): array
    {
        $device = $this->placeAsset(Asset::create(['name' => 'Station']), [$kind.'_id' => $id]);
        $type = MeasurementType::firstOrCreate(['code' => 'air_temp'], ['name' => 'Temperature', 'unit' => '°C']);
        $ids = [];
        for ($i = 1; $i <= $count; $i++) {
            $ids[] = $device->sensors()->forceCreate([
                'name' => sprintf('Tile %03d', $i), 'channel_key' => 'temp_'.$i, 'measurement_type_id' => $type->id,
            ])->id;
        }
        $device->sensors()->forceCreate(['name' => 'Disabled', 'channel_key' => 'off',
            'measurement_type_id' => $type->id, 'is_enabled' => false]);

        return $ids;
    }

    #[RequiresPhpExtension('redis')]
    public function test_location_order_is_shared_with_the_web_and_isolated_by_user_and_place(): void
    {
        Http::preventStrayRequests();
        $user = $this->connect();
        $site = Site::create(['name' => 'Example']);
        $room = $site->rooms()->create(['name' => 'North']);
        $zone = $room->zones()->create(['name' => 'Tray']);
        $preferences = app(UiPreferences::class);
        $key = $preferences->key($user);
        try {
            foreach ([['site', $site, $site->id.':room:site'], ['room', $room, $site->id.':room:'.$room->id], ['zone', $zone, 'zone:'.$zone->id]] as [$kind, $place, $context]) {
                [$first, $second] = $this->channels($kind, $place->id);
                $id = $kind.':'.$place->id;
                $this->assertSame($id, $this->link('serverLocation', $id, 'serverLocationChannels'));
                $order = fn () => collect($this->panel('serverLocationChannels', $id)->assertOk()->json('data.rows'))
                    ->where('screen', 'serverChannel')->pluck('id')->all();
                $this->assertSame([$first, $second], $order());
                $edit = $this->link('serverChooseLocationChannel', $id, 'serverEditLocationChannel', '002');
                $this->panel('serverEditLocationChannel', $edit)->assertOk()->assertJsonPath('data.values.position', '2');
                $this->panel('serverEditLocationChannel', $edit, ['visible' => 'true', 'position' => '0'])->assertUnprocessable();
                $this->panel('serverEditLocationChannel', $edit, ['visible' => 'true', 'position' => '1'])->assertOk()->assertJsonPath('data.saved', true);
                $this->assertSame([$second, $first], $order());
                $this->assertSame(0, $preferences->read($user)['culture:dashboard-tile-order:dashboard:'.$context.':'.$second]);
                $this->panel('serverEditLocationChannel', $edit, ['visible' => 'false', 'position' => '1'])->assertConflict();

                $hide = $this->link('serverLocationChannels', $id, 'serverHideLocationChannels');
                $this->panel('serverHideLocationChannels', $hide, ['confirm' => 'false'])->assertUnprocessable();
                $this->panel('serverHideLocationChannels', $hide, self::CONFIRM)->assertOk();
                $this->assertSame([], $order());
                $field = 'culture:dashboard-tiles:dashboard:'.$context.':'.$first;
                $this->assertFalse($preferences->read($user)[$field]);
                $reset = $this->link('serverLocationChannels', $id, 'serverResetLocationChannels');
                $preferences->update($user, [['key' => $field, 'value' => true]]);
                $this->panel('serverResetLocationChannels', $reset, self::CONFIRM)->assertConflict();
                $this->assertSame([$first], $order());
                $this->connect();
                $this->assertSame([$first, $second], $order());
                $this->withToken(app(NativeDeviceSessions::class)->login($user, 'Original client')['token']);
                $reset = $this->link('serverLocationChannels', $id, 'serverResetLocationChannels');
                $this->panel('serverResetLocationChannels', $reset, self::CONFIRM)->assertOk();
                $this->assertSame([$first, $second], $order());
            }
        } finally {
            Redis::del($key, $key.':bytes');
        }
        Http::assertNothingSent();
    }

    public function test_a_preference_outage_keeps_location_readings_available_without_offering_edits(): void
    {
        $site = Site::create(['name' => 'Example']);
        [$first, $second] = $this->channels('site', $site->id);
        $this->connect();
        if (extension_loaded('redis')) {
            $this->mock(UiPreferences::class)->shouldReceive('snapshot')->andThrow(new \RedisException('Unavailable'));
        }
        $id = 'site:'.$site->id;
        $this->panel('serverLocationChannels', $id)->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $first)->assertJsonPath('data.rows.1.id', $second);
        $this->panel('serverChooseLocationChannel', $id)->assertStatus(503);
        $this->panel('serverHideLocationChannels', $id.':0123456789abcdef', self::CONFIRM)->assertStatus(503);
    }

    public function test_navigation_only_ancestors_are_not_readable_and_large_lists_stay_paged(): void
    {
        $site = Site::create(['name' => 'Example']);
        $room = $site->rooms()->create(['name' => 'North']);
        $zone = $room->zones()->create(['name' => 'Private']);
        $ids = $this->channels('zone', $zone->id, 101);
        $this->connect(['location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $this->panel('serverLocation', 'room:'.$room->id)->assertOk()->assertJsonMissing(['screen' => 'serverLocationChannels']);
        $this->panel('serverLocationChannels', 'room:'.$room->id)->assertNotFound();
        $this->panel('serverLocationChannels', 'site:'.$site->id)->assertNotFound();
        $key = 'zone:'.$zone->id;
        $this->panel('serverLocationChannels', $key)->assertOk()->assertJsonPath('data.hasNext', true)
            ->assertJsonFragment(['label' => 'serverTileLimit'])->assertJsonMissing(['screen' => 'serverChooseLocationChannel']);
        $this->panel('serverLocationChannels', $key, page: 6)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonFragment(['id' => $ids[100]])->assertJsonMissing(['id' => $ids[0]]);
        $this->panel('serverChooseLocationChannel', $key)->assertUnprocessable();
        $this->panel('serverEditLocationChannel', $key.':invalid:'.$ids[0])->assertUnprocessable();
    }
}
