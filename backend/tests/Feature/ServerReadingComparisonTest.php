<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\HomeAssistantLink;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use Carbon\CarbonImmutable;
use Illuminate\Foundation\Testing\DatabaseMigrations;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerReadingComparisonTest extends TestCase
{
    use DatabaseMigrations;

    private const API = 'https://localhost/api/v1/native';

    private Site $site;

    private Asset $device;

    private MeasurementType $humidity;

    protected function setUp(): void
    {
        parent::setUp();
        $this->travelTo(CarbonImmutable::parse('2026-10-25T02:30:15.123456Z'));
        Http::preventStrayRequests();
        Queue::fake();
        $this->site = Site::create(['name' => 'Garden']);
        $this->device = $this->placeAsset(Asset::create(['name' => 'Station']), ['site_id' => $this->site->id]);
        $this->humidity = $this->type('humidity', 'air_humidity', '%');
        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($reader, 'Phone')['token']);
    }

    private function type(string $name, string $nature, string $unit): MeasurementType
    {
        return MeasurementType::create(['name' => $name, 'code' => 'compare_'.$name, 'unit' => $unit, 'nature' => $nature]);
    }

    private function channel(string $name, ?MeasurementType $type = null, ?Asset $device = null): Sensor
    {
        $sensor = new Sensor(['name' => $name, 'channel_key' => Str::slug($name)]);
        $sensor->device()->associate($device ?? $this->device);
        $sensor->measurementType()->associate($type ?? $this->humidity);
        $sensor->save();

        return $sensor;
    }

    private function sample(Sensor $sensor, int $hoursAgo, string $value, ?Site $site = null): void
    {
        $link = HomeAssistantLink::firstOrCreate(['sensor_id' => $sensor->id], [
            'instance_key' => hash('sha256', 'fictional-instance'), 'entity_id' => 'sensor.'.$sensor->channel_key,
        ]);
        $time = CarbonImmutable::now('UTC')->subHours($hoursAgo);
        Measurement::create([
            'sensor_id' => $sensor->id, 'home_assistant_link_id' => $link->id, 'value' => $value,
            'unit' => $sensor->measurementType->unit, 'observed_at' => $time, 'received_at' => $time,
            'location_snapshot' => ['type' => 'site', 'site' => ['id' => ($site ?? $this->site)->id]],
        ]);
    }

    private function panel(string $screen, string $id, array $options = []): TestResponse
    {
        return $this->postJson(self::API.'/workspace', ['screen' => $screen, 'id' => $id, ...$options]);
    }

    private function trends(TestResponse $response): array
    {
        $rows = $response->assertOk()->assertJsonMissingPath('data.reportAsOf')->json('data.rows');
        $trends = [];
        foreach ($rows as $row) {
            if (isset($row['readingTrend'])) {
                $this->assertNotEmpty($row['detail']);
                $this->assertContains(null, $row['readingTrend']);
                // Keep the bucket indices and distinguish actual zeros from missing observations.
                $trends[$row['name']] = array_map('floatval', array_filter($row['readingTrend'], fn ($v) => $v !== null));
            }
        }

        return $trends;
    }

    public function test_picker_filters_before_paginating_and_preserves_the_order_of_selected_channels(): void
    {
        $first = $this->channel('Reference')->id;
        $this->panel('serverChannel', $first)->assertOk()->assertJsonFragment(['screen' => 'serverCompareChannels', 'id' => $first]);
        $expected = [];
        for ($i = 1; $i <= 21; $i++) {
            $name = sprintf('Probe %02d', $i);
            $expected[$first.':'.$this->channel($name)->id] = $name;
        }
        $rows = $this->panel('serverCompareChannels', $first)->assertOk()
            ->assertJsonPath('data.searchable', true)->assertJsonPath('data.hasNext', true)
            ->assertJsonCount(20, 'data.rows')->json('data.rows');
        $last = $this->panel('serverCompareChannels', $first, ['page' => 2])->assertOk()
            ->assertJsonPath('data.hasNext', false)->assertJsonCount(1, 'data.rows')->json('data.rows.0');
        $this->assertEqualsCanonicalizing(array_keys($expected), array_column([...$rows, $last], 'id'));

        $pair = $rows[0]['id'];
        $name = $expected[$last['id']];
        $third = $this->panel('serverCompareChannels', $pair, ['search' => strtoupper($name)])
            ->assertOk()->assertJsonCount(1, 'data.rows')->json('data.rows.0');
        $this->assertSame('serverCompareDay', $third['screen']);
        $this->assertSame($pair.':'.Str::after($last['id'], ':'), $third['id']);
        $this->assertStringContainsString($name, $third['name']);
        $this->assertStringContainsString('Station', $third['name']);
        $this->panel('serverCompareChannels', $pair)->assertOk()->assertJsonCount(20, 'data.rows')
            ->assertJsonPath('data.hasNext', false);
    }

    public function test_comparison_aligns_trends_on_a_shared_scale_and_filters_history_before_scaling(): void
    {
        $low = $this->channel('Low');
        $high = $this->channel('High');
        $archive = $this->channel('Archive');
        $this->sample($low, 23, '10');
        $this->sample($low, 9, '99', Site::create(['name' => 'Outside']));
        $this->sample($low, 2, '30');
        $this->sample($high, 2, '50');
        $this->sample($archive, 24 * 5, '20');
        $this->sample($archive, 24 * 15, '40');
        $this->sample($archive, 24 * 32, '1');

        $pair = $low->id.':'.$high->id;
        $day = $this->panel('serverCompareDay', $pair)->assertOk();
        foreach (['serverCompareWeek', 'serverCompareMonth', 'serverCompareChannels'] as $screen) {
            $day->assertJsonFragment(['screen' => $screen, 'id' => $pair]);
        }
        $this->assertSame(['Low' => [1 => 0.0, 22 => 0.5], 'High' => [22 => 1.0]], $this->trends($day));

        $three = $pair.':'.$archive->id;
        foreach (['serverCompareWeek' => [0.25], 'serverCompareMonth' => [0.75, 0.25]] as $screen => $expected) {
            $report = $this->panel($screen, $three)->assertOk()
                ->assertJsonFragment(['screen' => 'serverCompareDay', 'id' => $three])
                ->assertJsonMissing(['screen' => 'serverCompareChannels']);
            $trends = $this->trends($report);
            $this->assertCount(3, $trends);
            $this->assertSame($expected, array_values($trends['Archive']));
        }
        $this->postJson(self::API.'/reading-exports', [
            'screen' => 'serverCompareDay', 'id' => $low->id, 'reportAsOf' => now('UTC')->toISOString(),
            'exportFormat' => 'csv', 'locale' => 'en',
        ])->assertUnprocessable();
    }

    public function test_a_constant_range_uses_mid_height_and_channels_without_samples_have_no_bars(): void
    {
        $left = $this->channel('Left');
        $right = $this->channel('Right');
        $empty = $this->channel('Empty');
        $this->sample($left, 4, '15');
        $this->sample($right, 4, '15');
        $response = $this->panel('serverCompareDay', $left->id.':'.$right->id.':'.$empty->id);
        $this->assertSame(['Left' => [20 => 0.5], 'Right' => [20 => 0.5]], $this->trends($response));
    }

    public function test_incompatible_channels_are_excluded_and_direct_requests_cannot_bypass_selection_rules(): void
    {
        $a = $this->channel('A')->id;
        $b = $this->channel('B')->id;
        $battery = $this->channel('Battery', $this->type('battery', 'battery', '%'))->id;
        $ratio = $this->channel('Ratio', $this->type('fraction', 'air_humidity', 'ratio'))->id;
        $binary = $this->type('switch', 'binary', '%');
        $on = $this->channel('Switch', $binary)->id;
        $off = $this->channel('Other switch', $binary)->id;
        $this->panel('serverCompareChannels', $a)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', "$a:$b");
        $this->panel('serverChannel', $on)->assertOk()->assertJsonMissing(['screen' => 'serverCompareChannels']);
        $c = $this->channel('C')->id;
        $d = $this->channel('D')->id;
        foreach ([$on, "$a:$a", "$a:$battery", "$a:$ratio", "$a:$b:$c"] as $id) {
            $this->panel('serverCompareChannels', $id)->assertUnprocessable();
        }
        foreach ([$a, "$a:invalid", "$a:$a", "$a:$b:$a", "$a:$b:$c:$d", "$a:$battery", "$a:$b:$ratio", "$on:$off"] as $id) {
            $this->panel('serverCompareDay', $id)->assertUnprocessable();
        }
    }

    public function test_out_of_scope_channels_are_hidden_from_the_picker_and_forbidden_in_any_position(): void
    {
        $a = $this->channel('A')->id;
        $b = $this->channel('B')->id;
        $other = Site::create(['name' => 'Other']);
        $device = $this->placeAsset(Asset::create(['name' => 'Remote']), ['site_id' => $other->id]);
        $private = $this->channel('Private', device: $device)->id;

        $this->panel('serverCompareChannels', $a)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', "$a:$b");
        foreach ([
            'serverCompareChannels' => [$private, "$a:$private"],
            'serverCompareDay' => ["$private:$a", "$a:$private", "$a:$b:$private"],
        ] as $screen => $selections) {
            foreach ($selections as $id) {
                $response = $this->panel($screen, $id)->assertJsonMissingPath('data');
                $this->assertContains($response->status(), [403, 404]);
            }
        }
    }
}
