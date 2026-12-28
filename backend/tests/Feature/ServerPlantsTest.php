<?php

namespace Tests\Feature;

use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\Native\ServerPlants;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerPlantsTest extends TestCase
{
    use RefreshDatabase;

    private function connect(array $attributes = []): User
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage'], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function plants(User $actor, Site $site, int $amount = 2): array
    {
        return app(PlantTracking::class)->createBatch($actor, [
            'request_id' => (string) Str::uuid(), 'name' => 'Fictional', 'planned' => true, 'batch_size' => $amount,
            'strain_id' => Strain::firstOrCreate(['name' => 'Trial'])->id, 'location' => ['type' => 'site', 'id' => $site->id],
        ]);
    }

    public function test_list_and_details_include_scoped_read_only_access_without_exposing_other_plants(): void
    {
        $manager = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $site = Site::create(['name' => 'Visible']);
        [$plant] = $this->plants($manager, $site);
        [$other] = $this->plants($manager, Site::create(['name' => 'Restricted']));
        $plant->strain->update(['classification' => 'hybrid', 'is_triploid' => true, 'is_f1' => true, 'seed_type' => 'regular']);
        $plant->update(['notes' => 'Check label']);
        $this->connect(['permission_grants' => [], 'location_access' => [['type' => 'site', 'id' => $site->id]]]);

        $this->panel('serverPlantList', search: 'Trial')->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonMissing(['id' => $other->id]);
        $this->panel('serverPlantList', search: '#'.$plant->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.screen', 'serverPlant');
        $this->panel('serverPlant', $other->id)->assertNotFound();
        $this->panel('serverPlantDurations', $other->id)->assertNotFound();
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonFragment(['detail' => 'Visible'])
            ->assertJsonFragment(['screen' => 'serverStrain', 'id' => $plant->strain_id])
            ->assertJsonFragment(['badge' => 'planned'])->assertJsonFragment(['badge' => 'trait_hybrid'])
            ->assertJsonFragment(['badge' => 'trait_regular'])->assertJsonFragment(['label' => 'trait_f1'])
            ->assertJsonFragment(['label' => 'trait_triploid'])->assertJsonFragment(['detail' => 'Check label'])
            ->assertJsonMissing(['screen' => 'serverEditPlant'])->assertJsonMissing(['screen' => 'serverPlantPlaces']);
        $this->panel('serverPlantDurations', $plant->id)->assertOk()->assertJsonFragment(['label' => 'growth'])
            ->assertJsonMissing(['screen' => 'serverPlantDuration']);
        $this->panel('serverEditPlant', $plant->id.':1', ['name' => 'New', 'notes' => ''])->assertForbidden();
        $this->panel('serverPlant', $plant->id, ['name' => 'New'])->assertUnprocessable();
        $this->assertSame('Check label', $plant->fresh()->notes);
    }

    public function test_parent_lists_follow_descendants_and_plant_locations_link_to_the_exact_place(): void
    {
        $manager = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $site = Site::create(['name' => 'West']);
        $room = $site->rooms()->create(['name' => 'Lab']);
        $zone = $room->zones()->create(['name' => 'Bench']);
        $otherRoom = $site->rooms()->create(['name' => 'Other']);
        [$atSite, $atRoom, $atZone, $sibling] = $this->plants($manager, $site, 4);
        $atRoom->update(['site_id' => null, 'room_id' => $room->id]);
        $atZone->update(['site_id' => null, 'zone_id' => $zone->id]);
        $sibling->update(['site_id' => null, 'room_id' => $otherRoom->id]);
        $this->plants($manager, Site::create(['name' => 'Hidden']));
        $this->connect(['permission_grants' => [], 'location_access' => [['type' => 'site', 'id' => $site->id]]]);

        foreach ([[$site, $atSite, 4], [$room, $atRoom, 2], [$zone, $atZone, 1]] as [$place, $plant, $total]) {
            $id = $place->kind().':'.$place->id;
            $this->panel('serverPlant', $plant->id)->assertOk()
                ->assertJsonFragment(['screen' => 'serverLocation', 'id' => $id]);
            $this->panel('serverPlantList', $id)->assertOk()->assertJsonPath('data.subject', $place->name)
                ->assertJsonCount($total, 'data.rows')->assertJsonFragment(['id' => $atZone->id]);
        }
        $this->panel('serverPlantList', 'room:'.$room->id, search: '#'.$sibling->id)->assertOk()->assertJsonCount(0, 'data.rows');
    }

    public function test_navigation_ancestors_and_strain_filters_cannot_reveal_plants_outside_a_zone_grant(): void
    {
        $manager = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $site = Site::create(['name' => 'West']);
        $room = $site->rooms()->create(['name' => 'Lab']);
        $zone = $room->zones()->create(['name' => 'Bench']);
        $sibling = $room->zones()->create(['name' => 'Restricted']);
        [$atSite, $atRoom, $atZone, $other, $differentStrain] = $this->plants($manager, $site, 5);
        $atRoom->update(['site_id' => null, 'room_id' => $room->id]);
        $atZone->update(['site_id' => null, 'zone_id' => $zone->id]);
        $other->update(['site_id' => null, 'zone_id' => $sibling->id]);
        $differentStrain->update(['site_id' => null, 'zone_id' => $zone->id, 'strain_id' => Strain::create(['name' => 'Second'])->id]);
        $atZone->strain->update(['is_archived' => true]);
        $this->connect(['permission_grants' => [], 'location_access' => [['type' => 'zone', 'id' => $zone->id]]]);

        foreach (['site:'.$site->id, 'room:'.$room->id, 'zone:'.$zone->id] as $id) {
            $this->panel('serverPlantList', $id)->assertOk()->assertJsonCount(2, 'data.rows')
                ->assertJsonFragment(['id' => $atZone->id])->assertJsonFragment(['id' => $differentStrain->id]);
        }
        $id = 'strain:'.$atZone->strain_id;
        $this->panel('serverPlantList', $id)->assertOk()->assertJsonPath('data.subject', 'Trial')
            ->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.id', $atZone->id);
        $this->panel('serverPlantList', $id, search: '#'.$atSite->id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverPlantList', 'zone:'.$sibling->id)->assertNotFound();
        $this->panel('serverPlantList', 'strain:'.Str::uuid())->assertNotFound();
        foreach (['plant:'.$atZone->id, 'site:', 'room:'.$room->id.':extra', $site->id] as $invalid) {
            $this->panel('serverPlantList', $invalid)->assertUnprocessable();
        }
    }

    public function test_individual_duration_change_recalculates_only_that_deadline_and_restores_its_original_snapshot(): void
    {
        $actor = $this->connect();
        [$plant, $other] = $this->plants($actor, Site::create(['name' => 'Room']));
        $days = $plant->duration_snapshot['durations']['growth'];
        $start = now()->startOfSecond();
        $plant->update(['phase' => 'growth', 'phase_started_at' => $start, 'phase_due_at' => $start->copy()->addDays($days)]);
        $plant->strain->update(['duration_overrides' => ['growth' => $days + 5]]);
        $rows = $this->panel('serverPlantDurations', $plant->id)->assertOk()->assertJsonMissing(['label' => 'flush'])->json('data.rows');
        $key = collect($rows)->firstWhere('label', 'growth')['id'];
        $this->panel('serverPlantDuration', $key)->assertOk()->assertJsonPath('data.values.days', (string) $days);
        $values = ['days' => (string) ($days + 2), 'reset' => 'false'];
        foreach (['', '  ', '0', '3651', '1.2'] as $invalid) {
            $this->panel('serverPlantDuration', $key, [...$values, 'days' => $invalid])->assertUnprocessable();
        }
        $this->panel('serverPlantDuration', $plant->id.':1:flush', $values)->assertUnprocessable();
        $this->panel('serverPlantDuration', $key, $values)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverPlantDuration', $key, $values)->assertConflict();
        $this->assertTrue($plant->fresh()->phase_due_at->equalTo($start->copy()->addDays($days + 2)));
        $this->assertSame($days, $other->fresh()->duration_snapshot['durations']['growth']);
        $rows = $this->panel('serverPlantDurations', $plant->id)->assertOk()->json('data.rows');
        $override = collect($rows)->firstWhere('badge', 'serverDurationOverride');
        $this->panel('serverPlantDuration', $override['id'])->assertOk()
            ->assertJsonFragment(['label' => 'serverOriginalDays', 'detail' => (string) $days]);
        $this->panel('serverPlantDuration', $override['id'], [...$values, 'reset' => 'true'])->assertOk();
        $this->assertTrue($plant->fresh()->phase_due_at->equalTo($start->copy()->addDays($days)));
        $this->assertArrayNotHasKey('original_durations', $plant->fresh()->duration_snapshot);
        $this->assertSame($days + 5, $plant->strain->fresh()->duration_overrides['growth']);
    }

    public function test_individual_plant_edits_and_reasoned_strain_corrections_are_versioned_and_keep_history(): void
    {
        $actor = $this->connect();
        [$plant, $cutting] = $this->plants($actor, Site::create(['name' => 'Source']));
        $originalStrain = $plant->strain_id;
        $replacement = Strain::create(['name' => 'Replacement']);
        $retired = Strain::create(['name' => 'Retired', 'is_archived' => true]);
        $key = $plant->id.':1';
        $this->panel('serverEditPlant', $key)->assertOk()->assertJsonPath('data.values.name', $plant->name);
        $edit = ['name' => 'First', 'notes' => 'Recheck later'];
        $this->panel('serverEditPlant', $key, [...$edit, 'phase' => 'archived'])->assertUnprocessable();
        $this->panel('serverEditPlant', $key, [...$edit, 'name' => str_repeat('a', 121)])->assertUnprocessable();
        $this->panel('serverEditPlant', $key, $edit)->assertOk();
        $this->panel('serverEditPlant', $key, $edit)->assertConflict();
        $this->assertSame('Recheck later', $plant->fresh()->notes);

        $choice = $this->panel('serverPlantStrains', $plant->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', 'Replacement')->json('data.rows.0.id');
        $this->panel('serverChangeStrain', $choice, ['reason' => '  '])->assertUnprocessable();
        $this->panel('serverChangeStrain', $plant->id.':2:'.$retired->id, ['reason' => 'Test'])->assertNotFound();
        $this->panel('serverChangeStrain', $choice, ['reason' => 'Corrected identifier'])->assertOk();
        $this->assertSame($replacement->id, $plant->fresh()->strain_id);
        $this->assertSame('Corrected identifier', $plant->events()->where('plant_version', 3)->firstOrFail()->snapshot['strain_change']['reason']);
        $this->panel('serverEditPlant', $plant->id.':3', ['name' => '', 'notes' => ''])->assertOk();
        $this->assertNull($plant->fresh()->name);
        $this->assertNull($plant->fresh()->notes);

        $cutting->update(['strain_id' => $replacement->id, 'is_cutting' => true, 'source_plant_id' => $plant->id]);
        foreach ([$plant->fresh(), $cutting] as $locked) {
            $this->panel('serverPlant', $locked->id)->assertOk()->assertJsonMissing(['screen' => 'serverPlantStrains']);
            $this->panel('serverChangeStrain', $locked->id.':'.$locked->version.':'.$originalStrain,
                ['reason' => 'Not allowed'])->assertUnprocessable();
        }
        $this->assertDatabaseCount('inventory_movements', 0);
    }

    public function test_single_plant_move_requires_confirmation_and_maintenance_respects_the_current_stage(): void
    {
        $source = Site::create(['name' => 'Source']);
        $target = Site::create(['name' => 'Target']);
        $outside = Site::create(['name' => 'Restricted']);
        $actor = $this->connect(['location_access' => [
            ['type' => 'site', 'id' => $source->id], ['type' => 'site', 'id' => $target->id],
        ]]);
        [$plant] = $this->plants($actor, $source);
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverMaintainPlant']);
        $this->panel('serverMaintainPlant', $plant->id.':1:'.Str::uuid())->assertConflict();
        $form = $this->panel('serverPlantPlaces', $plant->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', $target->name)->json('data.rows.0.id');
        $this->panel('serverMovePlant', $form)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverMovePlant', $form, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverMovePlant', $plant->id.':1:site:'.$outside->id, ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverMovePlant', $form, ['confirm' => 'true'])->assertOk();
        $this->assertSame($target->id, $plant->fresh()->site_id);
        $plant->update(['phase' => 'growth', 'phase_started_at' => now()]);
        $rows = $this->panel('serverPlant', $plant->id)->assertOk()->json('data.rows');
        $key = collect($rows)->firstWhere('screen', 'serverMaintainPlant')['id'];
        $care = ['careType' => 'Check label', 'comment' => 'Reviewed'];
        $this->panel('serverMaintainPlant', $key, $care)->assertOk();
        $this->panel('serverMaintainPlant', $key, $care)->assertConflict();
        $this->assertSame(1, $plant->events()->where('kind', 'maintained')->count());
        $plant->update(['phase' => 'archived']);
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverEditPlant']);
        $this->panel('serverEditPlant', $plant->id.':3')->assertConflict();
    }

    public function test_batch_creation_uses_only_permitted_destinations_and_never_issues_or_duplicates_seeds(): void
    {
        $site = Site::create(['name' => 'West']);
        $zone = $site->rooms()->create(['name' => 'Lab'])->zones()->create(['name' => 'Bench']);
        $this->connect(['location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $item = InventoryItem::create(['name' => 'Trial stock', 'type' => 'seeds', 'unit' => 'piece']);
        $strain = Strain::create(['name' => 'Trial', 'seed_inventory_item_id' => $item->id]);
        Strain::create(['name' => 'Retired', 'is_archived' => true]);
        $this->panel('serverHome')->assertOk()->assertJsonFragment(['screen' => 'serverPlants']);
        $this->panel('serverChooseStrain')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonMissingPath('data.rows.0.screen')->assertJsonPath('data.rows.0.warning', true);
        $item->forceFill(['total_units' => 3000])->save();
        $this->panel('serverChooseStrain', search: 'tri')->assertOk()->assertJsonPath('data.rows.0.id', $strain->id);
        $form = $this->panel('serverChoosePlace', $strain->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.name', 'West › Lab › Bench')->json('data.rows.0.id');
        $this->panel('serverPlantBatch', $form)->assertOk()->assertJsonPath('data.values.amount', '1');
        $values = ['amount' => '3', 'prefix' => 'Sample'];
        $this->panel('serverPlantBatch', $strain->id.':site:'.$site->id.':'.Str::uuid(), $values)->assertNotFound();
        $this->panel('serverPlantBatch', $form, [...$values, 'amount' => '21'])->assertUnprocessable();
        $this->panel('serverPlantBatch', $form, [...$values, 'planned' => 'false'])->assertUnprocessable();
        $this->panel('serverPlantBatch', $form, $values)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverPlantBatch', $form, $values)->assertOk();
        $this->panel('serverPlantBatch', $form, [...$values, 'prefix' => 'Replay'])->assertConflict();
        $this->assertDatabaseCount('plants', 3);
        $this->assertSame(['Sample 1', 'Sample 2', 'Sample 3'], Plant::where('phase', 'planned')
            ->whereNull('started_at')->where('zone_id', $zone->id)->orderBy('name')->pluck('name')->all());
        $this->assertSame(3000, $item->fresh()->total_units);
        $this->assertDatabaseCount('inventory_movements', 0);
    }

    public function test_move_is_atomic_on_stale_versions_and_scoped_on_both_ends(): void
    {
        $source = Site::create(['name' => 'Source']);
        $destination = Site::create(['name' => 'Destination']);
        $other = Site::create(['name' => 'Other']);
        $admin = User::factory()->create(['permission_grants' => ['plants.manage']]);
        [$a, $b] = $this->plants($admin, $source);
        [$outside] = $this->plants($admin, $other);
        $this->connect(['location_access' => [
            ['type' => 'site', 'id' => $source->id], ['type' => 'site', 'id' => $destination->id],
        ]]);
        $id = $this->panel('serverMovePlace', search: 'destination')->assertOk()->json('data.rows.0.id');
        $data = $this->panel('serverMoveBatch', $id)->assertOk()->assertJsonCount(2, 'data.subjects')->json('data');
        $this->assertSame(['false', 'false'], array_values($data['values']));
        $this->panel('serverMoveBatch', $id, $data['values'])->assertUnprocessable();
        $values = array_fill_keys(array_keys($data['values']), 'true');
        $this->panel('serverMoveBatch', 'site:'.$other->id, $values)->assertNotFound();
        $this->panel('serverMoveBatch', $id, [...$values, 'plant_'.$outside->id.'_1' => 'true'])->assertNotFound();
        $this->panel('serverMoveBatch', $id, [...$values, 'plant_'.$b->id.'_2' => 'true'])->assertUnprocessable();
        $b->increment('version');
        $this->panel('serverMoveBatch', $id, $values)->assertConflict();
        $this->assertSame($source->id, $a->fresh()->site_id);
        $this->assertDatabaseMissing('plant_events', ['kind' => 'updated']);
        $values = $this->panel('serverMoveBatch', $id)->assertOk()->json('data.values');
        $this->panel('serverMoveBatch', $id, array_fill_keys(array_keys($values), 'true'))->assertOk();
        $this->assertSame(2, Plant::where('site_id', $destination->id)->count());
        $this->panel('serverMoveBatch', $id)->assertOk()->assertJsonMissingPath('data.values');
        $this->assertSame($other->id, $outside->fresh()->site_id);
    }

    public function test_maintenance_checks_every_phase_and_version_and_only_records_the_selected_plants(): void
    {
        $actor = $this->connect();
        [$a, $b, $planned] = $this->plants($actor, Site::create(['name' => 'Lab']), 3);
        Plant::whereKey([$a->id, $b->id])->update(['phase' => 'growth', 'phase_started_at' => now(), 'started_at' => now()]);
        $links = collect($this->panel('serverPlants')->assertOk()->json('data.rows'));
        $id = $links->firstWhere('screen', 'serverCareBatch')['id'];
        $values = $this->panel('serverCareBatch', $id)->assertOk()->assertJsonCount(2, 'data.subjects')->json('data.values');
        $values['plant_'.$a->id.'_1'] = 'true';
        $this->panel('serverCareBatch', $id, $values)->assertUnprocessable();
        $values['careType'] = 'Leaf  check';
        $values['comment'] = 'Checked';
        $this->panel('serverCareBatch', $id, [...$values, 'plant_'.$planned->id.'_1' => 'true'])->assertConflict();
        $this->assertDatabaseMissing('plant_events', ['kind' => 'maintained']);
        $this->panel('serverCareBatch', $id, $values)->assertOk();
        $this->panel('serverCareBatch', $id, $values)->assertConflict();
        $this->assertDatabaseHas('plant_events', ['plant_id' => $a->id, 'kind' => 'maintained', 'comment' => 'Checked']);
        $this->assertDatabaseMissing('plant_events', ['plant_id' => $b->id, 'kind' => 'maintained']);
        $this->assertDatabaseHas('plant_maintenance_types', ['name' => 'Leaf check']);
        $this->assertSame(2, $a->fresh()->version);
    }

    public function test_selection_is_paged_searchable_and_hidden_after_revocation(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'Source']);
        $other = Site::create(['name' => 'Target']);
        $this->plants($actor, $site, 20);
        $this->plants($actor, $site);
        $scope = 'site:'.$site->id;
        $page = $this->panel('serverPlantList', $scope, page: 2)->assertOk()->assertJsonCount(2, 'data.rows');
        $lastId = $page->json('data.rows.1.id');
        $this->panel('serverPlantList', $scope, search: '#'.$lastId)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $lastId)->assertJsonPath('data.hasNext', false);
        $id = 'site:'.$other->id;
        $first = $this->panel('serverMoveBatch', $id)->assertOk()->assertJsonPath('data.hasNext', true)
            ->assertJsonCount(20, 'data.values')->json('data.subjects');
        $second = $this->panel('serverMoveBatch', $id, page: 2)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonCount(2, 'data.values')->json('data.subjects');
        $this->assertSame([], array_intersect_key($first, $second));
        $this->assertCount(count($first), array_unique($first));
        $this->panel('serverMoveBatch', $id, search: 'Fictional 14')->assertOk()->assertJsonCount(1, 'data.values');
        $this->panel('serverMoveBatch', $id, search: '%')->assertOk()->assertJsonMissingPath('data.values');
        // UUIDv7 references created in one batch can share the same first eight characters.
        $reference = '#'.substr(array_key_first($first), 6, 36);
        $this->panel('serverMoveBatch', $id, search: substr($reference, 0, 9))->assertOk()
            ->assertJsonPath('data.values.'.array_key_first($first), 'false');
        $this->panel('serverMoveBatch', $id, search: $reference)->assertOk()->assertJsonCount(1, 'data.values');
        $actor->forceFill(['permission_denials' => ['plants.manage']])->save();
        $this->panel('serverHome')->assertOk()->assertJsonMissing(['screen' => 'serverPlants']);
        $this->panel('serverHome')->assertJsonFragment(['screen' => 'serverPlantList']);
        foreach (array_diff(ServerPlants::SCREENS, ['serverPlantList', 'serverPlant', 'serverPlantDurations']) as $screen) {
            $this->panel($screen)->assertForbidden();
        }
    }
}
