<?php

namespace Tests\Feature;

use App\Exceptions\ReportException;
use App\Models\Asset;
use App\Models\HomeAssistantLink;
use App\Models\Measurement;
use App\Models\MeasurementReportExport;
use App\Models\MeasurementType;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\User;
use App\Services\MeasurementReportPdf;
use App\Services\NativeDeviceSessions;
use App\Services\SensorReporting;
use Carbon\CarbonImmutable;
use Illuminate\Foundation\Testing\DatabaseMigrations;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Queue;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class NativeReadingExportTest extends TestCase
{
    use DatabaseMigrations;

    private const API = 'https://localhost/api/v1/native/reading-exports';

    private const WORKSPACE = 'https://localhost/api/v1/native/workspace';

    private User $reader;

    private Sensor $sensor;

    private Site $site;

    private HomeAssistantLink $link;

    protected function setUp(): void
    {
        parent::setUp();
        $this->travelTo(CarbonImmutable::parse('2026-10-25T02:30:15.123456Z'));
        Http::preventStrayRequests();
        Queue::fake();
        $this->site = Site::create(['name' => 'Garden']);
        $this->reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $device = $this->placeAsset(Asset::create(['name' => 'Station']), ['site_id' => $this->site->id]);
        $type = MeasurementType::create(['name' => 'Temperature', 'code' => 'export_test', 'unit' => '°C']);
        $this->sensor = new Sensor(['name' => 'Temperature', 'channel_key' => 'temperature']);
        $this->sensor->device()->associate($device);
        $this->sensor->measurementType()->associate($type);
        $this->sensor->save();
        $this->link = HomeAssistantLink::create(['sensor_id' => $this->sensor->id,
            'instance_key' => hash('sha256', 'fictional-instance'), 'entity_id' => 'sensor.private_name']);
    }

    private function connect(?User $actor = null): void
    {
        $this->withToken(app(NativeDeviceSessions::class)->login($actor ?? $this->reader, 'Phone')['token']);
    }

    private function sample(CarbonImmutable $observed, string $value, ?Site $site = null, ?CarbonImmutable $received = null): Measurement
    {
        $site ??= $this->site;

        return Measurement::create([
            'sensor_id' => $this->sensor->id, 'home_assistant_link_id' => $this->link->id, 'value' => $value,
            'unit' => '°C', 'observed_at' => $observed, 'received_at' => $received ?? $observed,
            'location_snapshot' => ['type' => 'site', 'site' => ['id' => $site->id, 'name' => $site->name]],
        ]);
    }

    private function fields(array $changes = []): array
    {
        return [
            'screen' => 'serverTrendDay', 'id' => $this->sensor->id, 'reportAsOf' => now('UTC')->toISOString(),
            'exportFormat' => 'csv', 'locale' => 'en', ...$changes,
        ];
    }

    private function content(TestResponse $response): string
    {
        $encoded = $response->assertOk()->assertHeader('Cache-Control', 'no-store, private')
            ->assertHeader('X-Content-Type-Options', 'nosniff')->json('data.content');
        $response->assertExactJson(['data' => ['content' => $encoded]]);
        $file = base64_decode($encoded, true);
        $this->assertNotFalse($file);
        $this->assertSame(base64_encode($file), $encoded);

        return $file;
    }

    public function test_csv_pins_the_visible_window_and_excludes_late_readings_and_other_location_history(): void
    {
        $this->connect();
        $end = CarbonImmutable::now('UTC');
        $this->sensor->update(['name' => '=probe']);
        $old = $this->sample($end->subDays(9), '10');
        $weekly = $this->sample($end->subDays(5), '12');
        $first = $this->sample($end->subDay(), '-1.000000001');
        $this->sample($end->subHour(), '99', Site::create(['name' => 'Outside']));
        $last = $this->sample($end, '10.5');
        $asOf = $this->postJson(self::WORKSPACE, [
            'screen' => 'serverTrendDay', 'id' => $this->sensor->id,
        ])->assertOk()->json('data.reportAsOf');
        $this->assertSame($end->toISOString(), $asOf);
        $this->travel(1)->minute();
        $this->sample($end->subMinute(), '42', received: $end->addMicrosecond());
        $this->sample($end->addSecond(), '51');
        foreach ([
            'serverTrendDay' => [$first, $last],
            'serverTrendWeek' => [$weekly, $first, $last],
            'serverTrendMonth' => [$old, $weekly, $first, $last],
        ] as $screen => $included) {
            $csv = $this->content($this->postJson(self::API, $this->fields(['screen' => $screen, 'reportAsOf' => $asOf])));
            $this->assertStringStartsWith("\xEF\xBB\xBFmeasurement_id,sensor_id,sensor_name,device_name,observed_at_utc,", $csv);
            $this->assertStringContainsString("'=probe", $csv);
            $this->assertStringContainsString('-1.000000001,°C', $csv);
            $this->assertStringNotContainsString('Outside', $csv);
            $this->assertStringNotContainsString('private_name', $csv);
            $rows = array_slice(explode("\r\n", $csv), 1, -1);
            $this->assertSame(array_column($included, 'id'), array_map(fn ($row) => explode(',', $row, 2)[0], $rows));
        }
        Queue::assertNothingPushed();
        Http::assertNothingSent();
    }

    public function test_pdf_is_rendered_in_memory_without_creating_a_job_or_persisting_an_export(): void
    {
        $this->connect();
        config(['app.display_timezone' => 'Europe/Paris']);
        $this->sample(CarbonImmutable::now()->subMinute(), '10.5');
        $pdf = $this->content($this->postJson(self::API, $this->fields(['exportFormat' => 'pdf', 'locale' => 'fr'])));
        $this->assertStringStartsWith('%PDF-', $pdf);
        $this->assertStringContainsString('%%EOF', $pdf);
        $this->assertStringNotContainsString('/JavaScript', $pdf);
        $this->assertStringNotContainsString('private_name', $pdf);
        $this->assertDatabaseCount('measurement_report_exports', 0);
        Queue::assertNothingPushed();
        Http::assertNothingSent();
    }

    public function test_exports_require_a_secure_device_and_visibility_of_a_numeric_channel(): void
    {
        $this->postJson(self::API, $this->fields())->assertUnauthorized();
        $this->connect(User::factory()->create(['location_access' => []]));
        $this->postJson(self::API, $this->fields())->assertNotFound();
        $this->postJson(self::API, $this->fields(['exportFormat' => 'pdf']))->assertNotFound();
        $this->connect();
        $this->postJson(str_replace('https:', 'http:', self::API), $this->fields())->assertForbidden();
        $this->sensor->measurementType->update(['nature' => 'binary']);
        $this->postJson(self::API, $this->fields())->assertUnprocessable();
        $this->postJson(self::API, $this->fields(['exportFormat' => 'pdf']))->assertUnprocessable();
    }

    public function test_previous_period_screens_cannot_be_exported_even_with_a_valid_channel_and_cutoff(): void
    {
        $this->connect();
        $this->sample(CarbonImmutable::now()->subMinute(), '10');
        foreach (['serverPreviousDay', 'serverPreviousWeek', 'serverPreviousMonth'] as $screen) {
            foreach (['csv', 'pdf'] as $format) {
                $this->postJson(self::API, $this->fields(['screen' => $screen, 'exportFormat' => $format]))
                    ->assertUnprocessable()->assertJsonMissingPath('data.content');
            }
        }
        Queue::assertNothingPushed();
    }

    public function test_only_the_expected_json_and_canonical_non_future_timestamp_are_accepted(): void
    {
        $this->connect();
        $this->postJson(self::API.'?page=2', $this->fields())->assertUnprocessable();
        $this->post(self::API, $this->fields(), ['Accept' => 'application/json'])->assertUnprocessable();
        foreach ([
            ['screen' => 'serverReadings'], ['locale' => 'de'], ['exportFormat' => 'html'], ['date_from' => '2025-01-01'],
            ['reportAsOf' => '2026-02-31T12:00:00.000000Z'], ['reportAsOf' => '2026-09-10T12:00:00.000000+00:00'],
            ['reportAsOf' => '2026-09-10T12:00:00Z'], ['reportAsOf' => now()->addMicrosecond()->toISOString()],
        ] as $invalid) {
            $this->postJson(self::API, $this->fields($invalid))->assertUnprocessable();
        }
    }

    public function test_file_limit_is_applied_before_encoding_and_an_oversized_csv_stream_is_closed(): void
    {
        $this->connect();
        $stream = fopen('php://temp', 'w+b');
        $this->mock(SensorReporting::class)->shouldReceive('export')->once()->andReturn(['size' => 2097153, 'stream' => $stream]);
        $this->postJson(self::API, $this->fields())->assertStatus(413)->assertJsonMissingPath('data.content');
        $this->assertFalse(is_resource($stream));
        $this->app->forgetInstance(SensorReporting::class);
        $this->mock(MeasurementReportPdf::class)->shouldReceive('render')->once()->andReturn(str_repeat('x', 2097153));
        $this->postJson(self::API, $this->fields(['exportFormat' => 'pdf']))->assertStatus(413)->assertJsonMissingPath('data.content');
    }

    public function test_revoking_the_device_during_pdf_rendering_prevents_delivery(): void
    {
        $this->connect();
        $this->mock(MeasurementReportPdf::class)->shouldReceive('render')->once()->andReturnUsing(function (array $report, MeasurementReportExport $export) {
            $this->assertSame('en', $export->locale);
            $this->assertFalse($export->exists);
            DB::table('mobile_devices')->where('user_id', $this->reader->id)->delete();

            return '%PDF-1.7';
        });
        $this->postJson(self::API, $this->fields(['exportFormat' => 'pdf']))->assertUnauthorized()->assertJsonMissingPath('data.content');
    }

    public function test_moving_a_device_out_of_scope_during_aggregation_withholds_the_trend(): void
    {
        $this->connect();
        $this->sample(CarbonImmutable::now()->subMinute(), '10.5');
        $outside = Site::create(['name' => 'Outside']);
        $reports = app(SensorReporting::class);
        $this->mock(SensorReporting::class)->shouldReceive('report')->once()->andReturnUsing(
            function (User $actor, Sensor $sensor, array $criteria) use ($reports, $outside) {
                $report = $reports->report($actor, $sensor, $criteria);
                // Simulate a change from another request, leaving this request's access cache intact.
                DB::table('asset_locations')->where('asset_id', $sensor->asset_id)->update(['site_id' => $outside->id]);

                return $report;
            }
        );
        $this->postJson(self::WORKSPACE, ['screen' => 'serverTrendDay', 'id' => $this->sensor->id])
            ->assertForbidden()->assertJsonMissingPath('data');
    }

    public function test_trend_and_pdf_distinguish_aggregation_limits_from_inconsistent_units(): void
    {
        $this->connect();
        $panel = ['screen' => 'serverTrendDay', 'id' => $this->sensor->id];
        $pdf = $this->fields(['exportFormat' => 'pdf']);
        $this->mock(SensorReporting::class)->shouldReceive('report')->twice()
            ->andThrow(new ReportException('reports.errors.tooManyReadings'));
        $this->postJson(self::WORKSPACE, $panel)->assertStatus(413);
        $this->postJson(self::API, $pdf)->assertStatus(413);

        $this->app->forgetInstance(SensorReporting::class);
        $this->sample(CarbonImmutable::now()->subMinute(), '10.5')->update(['unit' => '°F']);
        $this->postJson(self::WORKSPACE, $panel)->assertConflict()->assertJsonPath('error.code', 'reports.errors.unitMismatch');
        $this->postJson(self::API, $pdf)->assertConflict()->assertJsonPath('error.code', 'reports.errors.unitMismatch');
    }

    public function test_csv_pdf_and_web_exports_share_the_ten_request_limit(): void
    {
        $this->connect();
        for ($i = 1; $i <= 9; $i++) {
            $this->postJson(self::API, $this->fields(['screen' => 'serverReadings']))->assertUnprocessable();
        }
        $this->actingAs($this->reader)->get('/api/v1/reports/sensors/'.$this->sensor->id.'/export')->assertOk();
        $this->postJson(self::API, $this->fields())->assertStatus(429);
        $this->postJson(self::API, $this->fields(['exportFormat' => 'pdf']))->assertStatus(429);
    }
}
