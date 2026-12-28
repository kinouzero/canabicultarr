<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\Location;
use App\Models\MeasurementType;
use App\Models\Plant;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\EventJournal;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use App\Services\UiPreferences;
use Carbon\CarbonImmutable;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerDashboardTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private function connect(?Location $location = null): User
    {
        $actor = User::factory()->create([
            'permission_grants' => $location ? [] : ['plants.manage'],
            'location_access' => $location ? [['type' => $location->kind(), 'id' => $location->id]] : null,
        ]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function plant(User $manager, Location $place, string $name, bool $planned = false): Plant
    {
        return app(PlantTracking::class)->create($manager, [
            'name' => $name, 'planned' => $planned, 'request_id' => (string) Str::uuid(),
            'strain_id' => Strain::firstOrCreate(['name' => 'Trial'])->id,
            'location' => ['type' => $place->kind(), 'id' => $place->id],
        ]);
    }

    public function test_card_shortcuts_follow_record_permissions_and_the_current_stage(): void
    {
        $manager = $this->connect();
        $site = Site::create(['name' => 'Greenhouse']);
        $plant = $this->plant($manager, $site, 'Luna');
        $plant->strain->update(['classification' => 'hybrid', 'is_f1' => true, 'seed_type' => 'regular']);
        $plant->update(['phase' => 'growth', 'phase_started_at' => now()->subDays(9), 'phase_due_at' => now()->addDay()]);
        $key = 'site:'.$site->id;
        $card = collect($this->panel('serverDashboardGroup', $key)->assertOk()->json('data.rows'))
            ->sole('screen', 'serverPlant')['card'];
        $this->assertSame('Trial', $card['strain']);
        $this->assertSame('Greenhouse', $card['location']);
        $this->assertSame(['trait_hybrid', 'trait_f1', 'trait_regular'], $card['traits']);
        $this->assertSame(9, $card['day']);
        $links = collect($card['links'])->pluck('id', 'screen');
        $this->assertTrue($links->has(['serverPlantActions', 'serverMaintainPlant', 'serverEditPlant', 'serverDeletePlant']));
        $this->panel('serverWaterPlant', $links['serverWaterPlant'])->assertOk();
        $plant->update(['phase' => 'flowering', 'phase_due_at' => now()->subDay()]);
        $card = $this->panel('serverPlantList', $key)->assertOk()->json('data.rows.0.card');
        $this->assertNull($card['wateringDue']);
        $this->assertNotContains('serverWaterPlant', array_column($card['links'], 'screen'));

        $this->connect($site);
        $read = $this->panel('serverPlant', $plant->id)->assertOk()->json('data.rows.0.card');
        $this->assertSame(['serverStrain', 'serverLocation'], array_column($read['links'], 'screen'));
        $this->panel('serverEditPlant', $links['serverEditPlant'])->assertForbidden();
        $this->panel('serverStrains', '')->assertOk()->assertJsonPath('data.rows.0.card.links', []);
    }

    public function test_gallery_opens_only_the_matching_direct_plants_after_ten_cards(): void
    {
        $manager = $this->connect();
        $site = Site::create(['name' => 'West']);
        $room = $site->rooms()->create(['name' => 'Inside']);
        $key = 'site:'.$site->id;
        $otherPlace = $this->plant($manager, $room, 'Other room');
        $waiting = $this->plant($manager, $site, 'Awaiting', true);
        for ($i = 1; $i <= 10; $i++) {
            $this->plant($manager, $site, 'Card '.$i);
        }
        $this->panel('serverDashboardGroup', $key)->assertOk()->assertJsonMissing(['label' => 'serverViewAll']);
        $last = $this->plant($manager, $site, 'Last');
        $rows = collect($this->panel('serverDashboardGroup', $key)->assertOk()->json('data.rows'));
        $this->assertCount(10, $rows->where('screen', 'serverPlant'));
        $all = $rows->sole('label', 'serverViewAll');
        $this->panel($all['screen'], $all['id'])->assertOk()->assertJsonFragment(['id' => $last->id])
            ->assertJsonMissing(['id' => $otherPlace->id])->assertJsonMissing(['id' => $waiting->id]);
    }

    public function test_dashboard_follows_scoped_groups_status_filters_and_visible_tiles_only(): void
    {
        $manager = $this->connect();
        $site = Site::create(['name' => 'West']);
        $room = $site->rooms()->create(['name' => 'Room']);
        $zone = $room->zones()->create(['name' => 'Bench']);
        $other = $room->zones()->create(['name' => 'Private']);
        $active = $this->plant($manager, $zone, 'Active one');
        $active->update(['phase_due_at' => now()->subDay()]);
        $planned = $this->plant($manager, $zone, 'Planned one', true);
        $this->plant($manager, $zone, 'Maturing')->update(['phase' => 'maturation', 'phase_due_at' => null]);
        $this->plant($manager, $other, 'Not visible');
        $this->plant($manager, $room, 'Parent only');

        $key = 'zone:'.$zone->id;
        $this->panel('serverDashboardGroup', $key)->assertOk()->assertJsonFragment(['screen' => 'serverPlants']);
        $this->panel('serverDashboardPlants', 'active')->assertOk()->assertJsonFragment(['id' => $active->id]);
        $this->panel('serverDashboardPlants', $key.':archived')->assertUnprocessable();
        $this->panel('serverDashboard', $key)->assertUnprocessable();
        $this->connect($zone);
        $this->panel('serverHome', '')->assertOk()->assertJsonFragment(['screen' => 'serverDashboard']);
        $this->panel('serverDashboard', '', search: 'west')->assertOk()->assertJsonFragment(['id' => 'site:'.$site->id]);
        $this->panel('serverDashboardGroup', 'site:'.$site->id)->assertOk()->assertJsonFragment(['id' => 'room:'.$room->id])
            ->assertJsonFragment(['label' => 'serverDashboardActive', 'name' => '1'])
            ->assertJsonMissing(['screen' => 'serverLocationChannels']);
        $this->panel('serverDashboardGroup', 'room:'.$room->id)->assertOk()->assertJsonFragment(['id' => $key])
            ->assertJsonMissing(['name' => 'Private'])->assertJsonMissing(['screen' => 'serverPlant']);
        $this->panel('serverDashboardGroup', 'zone:'.$other->id)->assertNotFound();

        $device = $this->placeAsset(Asset::create(['name' => 'Station']), ['zone_id' => $zone->id]);
        $type = MeasurementType::create(['code' => 'ambient', 'name' => 'Temperature', 'unit' => '°C']);
        $sensors = collect(['A', 'B', 'C'])->map(fn ($name) => $device->sensors()->forceCreate([
            'name' => $name, 'channel_key' => 'temp_'.$name, 'measurement_type_id' => $type->id,
        ]));
        config(['database.redis.client' => 'predis']);
        $display = [];
        $this->mock(UiPreferences::class)->shouldReceive('snapshot')->andReturnUsing(function ($user, $keys) use ($key, $sensors, &$display) {
            $snapshot = array_fill_keys($keys, '');
            if (isset($snapshot['layout:dashboard:status'])) {
                return $display + $snapshot;
            }
            $snapshot['culture:dashboard-tiles:dashboard:'.$key.':'.$sensors[1]->id] = 'false';
            $snapshot['culture:dashboard-tile-order:dashboard:'.$key.':'.$sensors[2]->id] = '0';

            return $snapshot;
        });
        $panel = $this->panel('serverDashboardGroup', $key)->assertOk()->assertJsonMissing(['screen' => 'serverPlants'])
            ->assertJsonFragment(['screen' => 'serverLocationChannels', 'id' => $key])
            ->assertJsonFragment(['screen' => 'serverPlantList', 'id' => $key])
            ->assertJsonFragment(['screen' => 'serverPlant', 'id' => $active->id])->assertJsonMissing(['id' => $planned->id]);
        $rows = collect($panel->json('data.rows'));
        $this->assertSame([$sensors[2]->id, $sensors[0]->id], $rows->where('screen', 'serverChannel')->pluck('id')->all());
        $display = ['layout:dashboard:status' => '"planned"', 'layout:dashboard:channels' => 'false'];
        $this->panel('serverDashboardGroup', $key)->assertOk()
            ->assertJsonFragment(['label' => 'serverDashboardDirectPlanned'])->assertJsonFragment(['id' => $planned->id])
            ->assertJsonMissing(['id' => $active->id])->assertJsonMissing(['screen' => 'serverChannel'])
            ->assertJsonFragment(['screen' => 'serverLocationChannels', 'id' => $key])
            ->assertJsonFragment(['label' => 'serverDashboardActive', 'name' => '1']);
        $display = ['layout:dashboard:due' => 'true'];
        $this->panel('serverDashboardGroup', $key)->assertOk()
            ->assertJsonFragment(['label' => 'serverDashboardDirectDue'])->assertJsonFragment(['id' => $active->id])
            ->assertJsonFragment(['label' => 'serverDashboardDue', 'badge' => 'serverCurrentFilter'])
            ->assertJsonMissing(['id' => $planned->id])->assertJsonFragment(['label' => 'serverDashboardPlanned', 'name' => '1']);
        foreach (['active' => $active, 'planned' => $planned, 'due' => $active] as $status => $plant) {
            $row = $rows->sole('id', $key.':'.$status);
            $this->assertSame('1', $row['name']);
            $this->panel($row['screen'], $row['id'], search: 'one')->assertOk()->assertJsonFragment(['id' => $plant->id])
                ->assertJsonCount(2, 'data.rows');
        }
    }

    public function test_paginating_a_busy_site_reaches_each_room_and_plant_once(): void
    {
        $manager = $this->connect();
        $site = Site::create(['name' => 'West']);
        $key = 'site:'.$site->id;
        $rooms = $plants = [];
        for ($i = 1; $i <= 21; $i++) {
            $room = $site->rooms()->create(['name' => 'Room '.$i]);
            $rooms[] = 'room:'.$room->id;
            $plants[] = $this->plant($manager, $room, 'Plant '.$i)->id;
        }

        $collect = function ($screen, $id, $target, $pages) {
            $all = [];
            for ($page = 1; $page <= $pages; $page++) {
                $rows = $this->panel($screen, $id, page: $page)->assertOk()
                    ->assertJsonPath('data.hasNext', $page < $pages)->json('data.rows');
                $this->assertLessThanOrEqual(40, count($rows));
                array_push($all, ...collect($rows)->where('screen', $target)->pluck('id')->all());
            }

            return $all;
        };
        $this->assertEqualsCanonicalizing($rooms, $collect('serverDashboardGroup', $key, 'serverDashboardGroup', 3));
        $this->assertEqualsCanonicalizing($rooms, $collect('serverOverviewWeek', $key, 'serverDashboardGroup', 2));
        $this->assertEqualsCanonicalizing($plants, $collect('serverDashboardPlants', $key.':active', 'serverPlant', 2));
    }

    public function test_planning_opens_local_calendar_days_and_overdue_tasks_with_scoped_history(): void
    {
        config(['app.display_timezone' => 'Europe/Paris']);
        $this->travelTo(CarbonImmutable::parse('2026-10-25 16:00 UTC'));
        $manager = $this->connect();
        $site = Site::create(['name' => 'Site']);
        $other = Site::create(['name' => 'Hidden']);
        $key = 'site:'.$site->id;
        $plant = $this->plant($manager, $site, 'Current');
        $plant->update(['phase_due_at' => now()->subHour()]);
        $plant->events()->create(['kind' => 'watered', 'plant_version' => 2, 'to_phase' => 'growth',
            'occurred_at' => '2026-10-24 22:30 UTC', 'recorded_at' => now(),
            'snapshot' => ['location' => $plant->locationDetails(), 'name' => 'Historical', 'watering' => ['with_products' => true]], 'fields' => []]);
        $hidden = $this->plant($manager, $other, 'Hidden plant');
        $hidden->update(['phase_due_at' => now()->subHour()]);
        $this->connect($site);
        $month = $this->panel('serverPlanningMonth', $key)->assertOk()
            ->assertJsonFragment(['id' => $key.':2026-11-01', 'label' => 'serverNextPeriod'])->json('data.rows');
        $this->assertCount(31, collect($month)->where('screen', 'serverPlanningDay'));
        $week = $this->panel('serverPlanningWeek', $key.':2026-10-25')->assertOk()->json('data.rows');
        $this->assertCount(7, collect($week)->where('screen', 'serverPlanningDay'));
        $day = collect($week)->where('screen', 'serverPlanningDay')->sole('name', '2026-10-25');
        $this->assertSame('1 / 2', $day['detail']);
        $this->panel($day['screen'], $day['id'])->assertOk()
            ->assertJsonFragment(['badge' => 'serverCompleted', 'label' => 'serverWaterFertilized', 'name' => 'Historical'])
            ->assertJsonFragment(['id' => $plant->id, 'badge' => 'serverOverdue', 'label' => 'plantEvent_plant'])
            ->assertJsonMissing(['id' => $hidden->id]);
        $this->panel('serverPlanningUpcoming', '')->assertOk()
            ->assertJsonFragment(['screen' => 'serverPlant', 'id' => $plant->id, 'warning' => true])
            ->assertJsonMissing(['name' => 'Historical'])->assertJsonMissing(['name' => 'Hidden plant']);
        $this->panel('serverPlanningWeek', 'site:'.$other->id)->assertNotFound();
        $this->panel('serverPlanningDay', $key.':2026-02-29')->assertUnprocessable();
        $this->panel('serverPlanningMonth', $key, page: 2)->assertUnprocessable();
    }

    public function test_week_navigation_crosses_months_and_skips_no_time_during_dst(): void
    {
        config(['app.display_timezone' => 'America/New_York']);
        $this->travelTo(CarbonImmutable::parse('2026-11-02 04:30 UTC'));
        $manager = $this->connect();
        $site = Site::create(['name' => 'Site']);
        $plant = $this->plant($manager, $site, 'Current');
        $plant->update(['phase' => 'growth', 'started_at' => now()->subDays(10), 'phase_due_at' => now()->addHour()]);
        $week = $this->panel('serverPlanningWeek', '')->assertOk()->json('data.rows');
        $this->assertSame('2026-11-01', collect($week)->sole('badge', 'serverToday')['id']);
        $next = collect($week)->sole('label', 'serverNextPeriod');
        $this->assertSame('2026-11-02', $next['id']);
        $this->panel($next['screen'], $next['id'])->assertOk()
            ->assertJsonFragment(['id' => '2026-11-02', 'detail' => '0 / 1']);
        $this->panel('serverPlanningDay', '2026-11-01')->assertOk()
            ->assertJsonFragment(['id' => $plant->id, 'badge' => 'serverDue', 'warning' => true])
            ->assertJsonMissing(['label' => 'plantEvent_repot_flowering']);
        $this->panel('serverPlanningDay', '2026-11-02')->assertOk()
            ->assertJsonFragment(['id' => $plant->id, 'label' => 'plantEvent_repot_flowering', 'badge' => 'serverUpcoming']);
        $this->panel('serverPlanningMonth', '2024-02-29')->assertOk()
            ->assertJsonFragment(['id' => '2024-02-29', 'screen' => 'serverPlanningDay'])
            ->assertJsonFragment(['id' => '2024-03-01', 'label' => 'serverNextPeriod']);
        $this->panel('serverPlanningDay', ':2026-11-02')->assertUnprocessable();
        $this->panel('serverPlanningUpcoming', '2026-11-02')->assertUnprocessable();
    }

    public function test_overview_keeps_scope_when_switching_period_and_daily_tasks_are_paginated(): void
    {
        $this->travelTo(CarbonImmutable::parse('2026-12-12 15:00 UTC'));
        $manager = $this->connect();
        $site = Site::create(['name' => 'Site']);
        $other = Site::create(['name' => 'Hidden']);
        $plant = $this->plant($manager, $site, 'Current');
        $this->plant($manager, $other, 'Private');
        foreach (range(1, 21) as $index) {
            $plant->events()->create(['kind' => 'maintained', 'plant_version' => $index + 1, 'to_phase' => 'growth',
                'occurred_at' => now()->subDays(10)->subMinutes($index), 'recorded_at' => now(),
                'snapshot' => ['location' => $plant->locationDetails(), 'name' => 'History '.$index], 'fields' => []]);
        }
        $this->connect($site);
        $key = 'site:'.$site->id;
        $this->panel('serverOverviewWeek', $key)->assertOk()
            ->assertJsonFragment(['screen' => 'serverOverviewMonth', 'id' => $key])
            ->assertJsonFragment(['label' => 'serverMaintenanceCount', 'name' => '0']);
        $this->panel('serverOverviewMonth', '')->assertOk()
            ->assertJsonFragment(['label' => 'serverMaintenanceCount', 'name' => '21'])
            ->assertJsonFragment(['label' => 'serverPlantTotal', 'name' => '1'])
            ->assertJsonFragment(['screen' => 'serverDashboardGroup', 'id' => $key])
            ->assertJsonFragment(['label' => 'sowing', 'name' => '1'])
            ->assertJsonMissing(['name' => 'Private']);
        $this->panel('serverPlanningDay', $key.':2026-12-02')->assertOk()->assertJsonPath('data.hasNext', true)
            ->assertJsonFragment(['name' => 'History 21'])->assertJsonMissing(['name' => 'History 1']);
        $this->panel('serverPlanningDay', $key.':2026-12-02', page: 2)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonCount(1, 'data.rows')->assertJsonFragment(['name' => 'History 1']);
        $this->panel('serverOverviewWeek', 'site:'.$other->id)->assertNotFound();
        $this->panel('serverOverviewWeek', 'room:'.$site->id)->assertUnprocessable();
    }

    public function test_journal_filters_compose_with_search_without_granting_write_or_other_location_access(): void
    {
        $manager = $this->connect();
        $site = Site::create(['name' => 'West']);
        $other = Site::create(['name' => 'Private']);
        $entry = fn ($place, $severity, $days) => app(EventJournal::class)->save($manager, [
            'title' => 'Filter change', 'body' => 'Notes #123', 'category' => 'incident',
            'severity' => $severity, 'occurred_at' => now()->subDays($days)->toISOString(),
            'subject' => ['type' => 'site', 'id' => $place->id],
        ]);
        $visible = $entry($site, 'critical', 1);
        $entry($site, 'critical', 8);
        $entry($site, 'info', 1);
        $hidden = $entry($other, 'critical', 1);
        $this->connect($site);
        $id = 'site:'.$site->id;
        foreach (['serverCritical', 'serverIncident', 'serverTrendWeek'] as $label) {
            $rows = $this->panel('serverJournalFilters', $id)->assertOk()->json('data.rows');
            $id = collect($rows)->sole('label', $label)['id'];
        }
        $page = $this->panel('serverJournal', $id, search: 'notes #123')->assertOk()->assertJsonPath('data.searchable', true);
        $this->assertSame([$visible->id], collect($page->json('data.rows'))->where('screen', 'serverJournalEvent')->pluck('id')->all());
        $this->panel('serverJournalEvent', $visible->id)->assertOk()->assertJsonFragment(['detail' => 'Notes #123'])
            ->assertJsonFragment(['name' => $manager->name, 'label' => 'serverAuthor']);
        $this->panel('serverJournal', '', search: 'no match')->assertOk()->assertJsonCount(1, 'data.rows');
        $this->panel('serverJournalEvent', $hidden->id)->assertNotFound();
        $this->panel('serverJournal', 'site:'.$other->id)->assertNotFound();
        $this->panel('serverJournal', 'all.incident.unsupported.7')->assertUnprocessable();
        $this->panel('serverJournal', '.incident.info.7')->assertUnprocessable();
        $this->panel('serverJournal', 'all.note.info.365')->assertUnprocessable();
        $this->panel('serverJournalEvent', $visible->id, ['body' => 'Forbidden'])->assertUnprocessable();
        $this->assertSame('Notes #123', $visible->fresh()->body);
    }
}
