<?php

namespace Tests\Feature;

use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\PlantEvent;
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

final class ServerPlantBatchesTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private const WATER = ['comment' => 'Checked', 'confirm' => 'true', 'with_products' => 'false', 'water_liters' => '0,75'];

    private const ACTION = ['comment' => 'Checked', 'confirm' => 'true'];

    private function connect(?array $locations = null, array $grants = ['plants.manage']): User
    {
        $user = User::factory()->create(['permission_grants' => $grants, 'location_access' => $locations]);
        $this->withToken(app(NativeDeviceSessions::class)->login($user, 'Test client')['token']);

        return $user;
    }

    private function plants(User $actor, Site $site, int $count = 2): array
    {
        $plants = app(PlantTracking::class)->createBatch($actor, [
            'request_id' => (string) Str::uuid(), 'name' => 'Fictional', 'planned' => true, 'batch_size' => $count,
            'strain_id' => Strain::firstOrCreate(['name' => 'Trial'])->id, 'location' => ['type' => 'site', 'id' => $site->id],
        ]);
        Plant::whereKey(array_column($plants, 'id'))->update(['phase' => 'growth', 'started_at' => now()->subDays(10),
            'phase_started_at' => now()->subDays(8), 'phase_due_at' => now()->addDays(13)]);

        return Plant::whereKey(array_column($plants, 'id'))->orderBy('name_key')->get()->all();
    }

    private function waterLink(): string
    {
        $rows = $this->panel('serverPlants', '')->assertOk()->assertJsonFragment(['screen' => 'serverChooseBatchAction'])->json('data.rows');

        return collect($rows)->sole('screen', 'serverWaterBatch')['id'];
    }

    private function actionLink(): string
    {
        $rows = $this->panel('serverChooseBatchAction', '', search: 'repot_flowering')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverActionBatch', 'label' => 'plantEvent_repot_flowering', 'badge' => 'flowering'])->json('data.rows');

        return $rows[0]['id'];
    }

    public function test_transition_is_scoped_confirmed_atomic_and_cannot_replay_or_issue_stock(): void
    {
        Http::preventStrayRequests();
        $actor = $this->connect();
        [$a, $b, $mother, $weigh, $planned] = $this->plants($actor, Site::create(['name' => 'Shared']), 5);
        $mother->update(['is_mother' => true]);
        $weigh->update(['phase' => 'curing']);
        $planned->update(['phase' => 'planned', 'started_at' => null]);
        $this->panel('serverChooseBatchAction', '')->assertOk()->assertJsonCount(1, 'data.rows');
        $id = $this->actionLink();
        $fields = $this->panel('serverActionBatch', $id)->assertOk()->assertJsonCount(2, 'data.subjects')
            ->assertJsonPath('data.values.confirm', 'false')->assertJsonFragment(['label' => 'serverActionBatchHint'])->json('data.values');
        $fields['plant_'.$a->id.'_1'] = $fields['plant_'.$b->id.'_1'] = 'true';
        $this->panel('serverActionBatch', $id, $fields)->assertUnprocessable();
        $fields = [...$fields, ...self::ACTION];
        $this->panel('serverActionBatch', $id, [...$fields, 'harvest_weight_grams' => '2'])->assertUnprocessable();
        $this->panel('serverActionBatch', $id, [...$fields, 'plant_'.$mother->id.'_1' => 'true'])->assertConflict();
        foreach (['sow' => $planned, 'start_maturation' => $weigh] as $action => $plant) {
            $key = Str::beforeLast($id, ':').':'.$action;
            $this->panel('serverActionBatch', $key, [...self::ACTION, 'plant_'.$plant->id.'_1' => 'true'])->assertConflict();
        }
        $this->assertDatabaseMissing('plant_events', ['kind' => 'repot_flowering']);
        $this->panel('serverActionBatch', $id, $fields)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverActionBatch', $id, $fields)->assertConflict();
        $this->assertSame(2, PlantEvent::where('kind', 'repot_flowering')->where('comment', 'Checked')->count());
        $this->assertSame('flowering', $a->fresh()->phase);
        $this->assertSame('flowering', $b->fresh()->phase);
        $this->assertSame('growth', $mother->fresh()->phase);
        $this->panel('serverChooseBatchAction', '', search: 'repot_flowering')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->assertDatabaseCount('inventory_movements', 0);
        Http::assertNothingSent();
    }

    public function test_manual_watering_validates_each_plant_its_deadline_and_flush_before_recording_anything(): void
    {
        Http::preventStrayRequests();
        [$a, $b, $due] = $this->plants($this->connect(), Site::create(['name' => 'Shared']), 3);
        $b->update(['phase' => 'flowering', 'phase_due_at' => now()->addDay(), 'duration_snapshot' => ['durations' => ['flush' => 7]]]);
        $due->update(['phase' => 'flowering', 'phase_due_at' => now()->subMinute()]);
        $id = $this->waterLink();
        $this->panel('serverWaterBatch', $id)->assertOk()->assertJsonCount(2, 'data.subjects')
            ->assertJsonPath('data.values.with_products', 'false')->assertJsonPath('data.values.confirm', 'false');
        $fields = [...self::WATER, 'plant_'.$a->id.'_1' => 'true', 'plant_'.$b->id.'_1' => 'true'];
        $this->panel('serverWaterBatch', $id, self::WATER)->assertUnprocessable();
        foreach (['water_liters' => '-1', 'with_products' => 'yes', 'confirm' => 'false', 'fertilizers' => 'forged'] as $key => $value) {
            $this->panel('serverWaterBatch', $id, [...$fields, $key => $value])->assertUnprocessable();
        }
        $this->panel('serverWaterBatch', $id, [...$fields, 'with_products' => 'true'])->assertConflict();
        $this->panel('serverWaterBatch', $id, [...$fields, 'plant_'.$due->id.'_1' => 'true'])->assertConflict();
        $this->assertDatabaseMissing('plant_events', ['kind' => 'watered']);
        $this->panel('serverWaterBatch', $id, $fields)->assertOk();
        $this->panel('serverWaterBatch', $id, $fields)->assertConflict();
        $events = PlantEvent::where('kind', 'watered')->get();
        $this->assertCount(2, $events);
        $this->assertCount(2, $events->pluck('request_id')->unique());
        foreach ($events as $event) {
            $this->assertSame('0.75', $event->snapshot['watering']['water_liters']);
            $this->assertFalse($event->snapshot['watering']['with_products']);
            $this->assertNull($event->snapshot['watering']['pump']);
        }
        $this->panel('serverWaterBatch', $this->waterLink(), [...self::WATER, 'water_liters' => '', 'with_products' => 'true',
            'plant_'.$a->id.'_2' => 'true'])->assertOk();
        $this->assertTrue($a->events()->where('plant_version', 3)->sole()->snapshot['watering']['with_products']);
        $this->assertDatabaseCount('pump_activations', 0);
        $this->assertDatabaseCount('inventory_movements', 0);
        Http::assertNothingSent();
    }

    public function test_batch_rejects_stale_plant_cycle_and_out_of_scope_selections_as_a_whole(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'Shared']);
        [$a, $b] = $this->plants($actor, $site);
        [$other] = $this->plants($actor, Site::create(['name' => 'Other']), 1);
        $this->connect([['type' => 'site', 'id' => $site->id]]);
        $action = $this->actionLink();
        $watering = $this->waterLink();
        $b->update(['version' => 2]);
        $forms = [
            ['serverActionBatch', $action, self::ACTION],
            ['serverWaterBatch', $watering, self::WATER],
        ];
        foreach ($forms as [$screen, $id, $fields]) {
            $this->panel($screen, $id)->assertOk()->assertJsonCount(2, 'data.subjects')->assertDontSee($other->id);
            $fields['plant_'.$a->id.'_1'] = 'true';
            $this->panel($screen, $id, [...$fields, 'plant_'.$other->id.'_1' => 'true'])->assertNotFound();
            $this->panel($screen, $id, [...$fields, 'plant_'.$b->id.'_1' => 'true'])->assertConflict();
        }
        LifecycleSetting::whereKey(1)->increment('version');
        foreach ($forms as [$screen, $id, $fields]) {
            $this->panel($screen, $id, [...$fields, 'plant_'.$a->id.'_1' => 'true'])->assertConflict();
        }
        $this->assertSame(1, $a->fresh()->version);
        $this->connect(grants: []);
        $this->panel('serverChooseBatchAction', '')->assertForbidden();
        $this->panel('serverWaterBatch', $watering, [...self::WATER, 'plant_'.$a->id.'_1' => 'true'])->assertForbidden();
    }

    public function test_dashboard_batches_preserve_the_source_tree_even_when_the_operator_can_access_other_sites(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'North']);
        $room = $site->rooms()->create(['name' => 'Greenhouse']);
        $zone = $room->zones()->create(['name' => 'Shelf']);
        $target = Site::create(['name' => 'Depot']);
        [$direct, $descendant, $other] = $this->plants($actor, $site, 3);
        $direct->update(['site_id' => null, 'room_id' => $room->id]);
        $descendant->update(['site_id' => null, 'zone_id' => $zone->id]);
        $key = 'room:'.$room->id;
        $this->panel('serverDashboardGroup', $key)->assertOk()->assertJsonFragment(['screen' => 'serverPlants', 'id' => $key]);
        $menu = collect($this->panel('serverPlants', $key)->assertOk()->assertJsonPath('data.subject', $room->name)->json('data.rows'))
            ->pluck('id', 'screen');
        foreach (['serverChooseBatchAction', 'serverMovePlace', 'serverChooseStrain', 'serverPlantList'] as $entry) {
            $this->assertSame($key, $menu[$entry]);
        }
        $this->panel('serverPlantList', $key)->assertOk()->assertJsonCount(2, 'data.rows');
        $action = $this->panel('serverChooseBatchAction', $key)->assertOk()->assertJsonCount(1, 'data.rows')->json('data.rows.0.id');
        $move = $this->panel('serverMovePlace', $key, search: 'Depot')->assertOk()->assertJsonCount(1, 'data.rows')->json('data.rows.0.id');
        $this->assertSame($key.':site:'.$target->id, $move);
        $selection = ['plant_'.$direct->id.'_1' => 'true', 'plant_'.$descendant->id.'_1' => 'true'];
        foreach ([
            ['serverMoveBatch', $move, []],
            ['serverWaterBatch', $menu['serverWaterBatch'], self::WATER],
            ['serverCareBatch', $menu['serverCareBatch'], ['careType' => 'Inspection', 'comment' => '']],
            ['serverActionBatch', $action, self::ACTION],
        ] as [$screen, $id, $fields]) {
            $this->assertStringStartsWith($key.':', $id);
            $subjects = $this->panel($screen, $id)->assertOk()->assertJsonCount(2, 'data.subjects')->json('data.subjects');
            $this->assertSame([], array_diff_key($selection, $subjects));
            $this->panel($screen, $id, search: '#'.$other->id)->assertOk()->assertJsonMissingPath('data.values');
            $this->panel($screen, $id, [...$fields, ...$selection, 'plant_'.$other->id.'_1' => 'true'])->assertNotFound();
        }
        $this->panel('serverMoveBatch', $move, $selection)->assertOk();
        $this->assertSame($target->id, $direct->fresh()->site_id);
        $this->assertSame($target->id, $descendant->fresh()->site_id);
        $this->assertSame($site->id, $other->fresh()->site_id);
        $this->panel('serverChooseBatchAction', $key)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverWaterBatch', $menu['serverWaterBatch'], [...self::WATER, 'plant_'.$direct->id.'_2' => 'true'])->assertNotFound();

        $create = $this->panel('serverChooseStrain', $key)->assertOk()->assertJsonPath('data.rows.0.screen', 'serverPlantBatch')
            ->json('data.rows.0.id');
        $this->panel('serverPlantBatch', $create, ['amount' => '2', 'prefix' => 'New'])->assertOk();
        $this->assertSame(2, Plant::where('room_id', $room->id)->where('phase', 'planned')->count());
    }

    public function test_navigation_ancestors_only_offer_batches_within_authorized_descendants(): void
    {
        $actor = $this->connect();
        $site = Site::create(['name' => 'North']);
        $room = $site->rooms()->create(['name' => 'Greenhouse']);
        $zone = $room->zones()->create(['name' => 'Allowed']);
        $other = $room->zones()->create(['name' => 'Hidden']);
        [$a, $b] = $this->plants($actor, $site);
        $a->update(['site_id' => null, 'zone_id' => $zone->id]);
        $b->update(['site_id' => null, 'zone_id' => $other->id]);
        $this->connect([['type' => 'zone', 'id' => $zone->id]]);
        $scope = 'site:'.$site->id;
        $menu = $this->panel('serverPlants', $scope)->assertOk()->assertJsonMissing(['screen' => 'serverChooseStrain'])->json('data.rows');
        $this->panel('serverChooseStrain', $scope)->assertNotFound();
        $this->panel('serverPlants', 'zone:'.$other->id)->assertNotFound();
        $id = collect($menu)->sole('screen', 'serverWaterBatch')['id'];
        $this->panel('serverWaterBatch', $id)->assertOk()->assertJsonCount(1, 'data.subjects')->assertDontSee($b->id);
        $this->panel('serverWaterBatch', $id, [...self::WATER, 'plant_'.$a->id.'_1' => 'true'])->assertOk();
        $this->assertSame(2, $a->fresh()->version);
        $this->assertSame(1, $b->fresh()->version);
    }

    public function test_selection_pages_leave_space_for_shared_fields_and_search_only_eligible_plants(): void
    {
        $this->plants($this->connect(), Site::create(['name' => 'Shared']), 20);
        foreach ([['serverActionBatch', $this->actionLink(), 18], ['serverWaterBatch', $this->waterLink(), 16]] as [$screen, $id, $limit]) {
            $first = $this->panel($screen, $id)->assertOk()->assertJsonCount(20, 'data.values')
                ->assertJsonCount($limit, 'data.subjects')->assertJsonPath('data.hasNext', true)->json('data.subjects');
            $last = $this->panel($screen, $id, page: 2)->assertOk()->assertJsonCount(20 - $limit, 'data.subjects')
                ->assertJsonPath('data.hasNext', false)->json('data.subjects');
            $this->assertSame([], array_intersect_key($first, $last));
            $this->panel($screen, $id, search: 'Fictional 14')->assertOk()->assertJsonCount(1, 'data.subjects');
            $this->panel($screen, $id, search: '%')->assertOk()->assertJsonMissingPath('data.values');
        }
    }
}
