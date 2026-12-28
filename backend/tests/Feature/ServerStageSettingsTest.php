<?php

namespace Tests\Feature;

use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\Site;
use App\Models\User;
use App\Services\Native\ServerStageSettings;
use App\Services\NativeDeviceSessions;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerStageSettingsTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private User $actor;

    protected function setUp(): void
    {
        parent::setUp();
        Http::preventStrayRequests();
        $this->actor = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($this->actor, 'Test client')['token']);
    }

    private function link(string $screen, string $id, string $label): string
    {
        return collect($this->panel($screen, $id)->assertOk()->json('data.rows'))->sole('label', $label)['id'];
    }

    public function test_inserting_and_removing_a_custom_stage_preserves_the_original_action(): void
    {
        $this->panel('serverTransitionTargets', 'growth:repot_flowering')->assertOk()->assertJsonFragment(['screen' => 'serverInsertStage']);
        $id = 'growth:1:repot_flowering';
        $before = $this->growth()['actions'];
        $input = ['confirm' => 'true', 'name' => 'Observation', 'icon' => 'leaf', 'days' => '8', 'action' => 'Continue'];
        $this->panel('serverInsertStage', $id, ['days' => '0'] + $input)->assertUnprocessable();
        $this->panel('serverInsertStage', $id, $input)->assertOk();
        $this->panel('serverInsertStage', $id, $input)->assertConflict();
        $custom = $this->growth()['actions'][0]['target'];
        $this->assertSame(8, LifecycleSetting::findOrFail(1)->durations[$custom]);
        $this->panel('serverLifecycle', '')->assertOk()->assertJsonFragment(['screen' => 'serverRemoveStage']);
        $this->panel('serverRemoveStage', 'growth:2', ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverRemoveStage', $custom.':2', ['confirm' => 'true'])->assertOk();
        $this->assertArrayNotHasKey($custom, LifecycleSetting::findOrFail(1)->durations);
        $this->assertSame($before, $this->growth()['actions']);
    }

    public function test_a_full_cycle_keeps_stages_with_their_actions_inside_the_panel_budget(): void
    {
        $this->panel('serverLifecycle', '')->assertOk();
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        while (count($stages) < 32) {
            $id = 'extra_'.count($stages);
            $extra = ['id' => $id, 'name' => $id, 'actions' => [['id' => 'finish_'.$id, 'target' => 'archived']]];
            array_splice($stages, -1, 0, [$extra]);
        }
        $settings->update(['stages' => $stages]);
        $ids = [];
        foreach ([1, 2] as $page) {
            $rows = $this->panel('serverLifecycle', '', page: $page)->assertOk()
                ->assertJsonPath('data.hasNext', $page === 1)->json('data.rows');
            $this->assertLessThanOrEqual(50, count($rows));
            foreach ($rows as $offset => $row) {
                if ($row['screen'] === 'serverStageSummary') {
                    $ids[] = explode(':', $row['id'])[0];
                } elseif ($row['screen'] === 'serverRemoveStage') {
                    $this->assertSame($rows[$offset - 1]['id'], $row['id']);
                }
            }
        }
        $this->assertSame(array_column($stages, 'id'), $ids);
    }

    private function growth(): array
    {
        return collect(LifecycleSetting::findOrFail(1)->stages)->sole('id', 'growth');
    }

    public function test_period_creation_binds_the_first_product_and_all_edits_use_the_current_revision(): void
    {
        $item = InventoryItem::create(['name' => 'Plant food', 'type' => 'fertilizer', 'unit' => 'ml', 'default_dose_per_liter' => '1.5']);
        $second = InventoryItem::create(['name' => 'Other', 'type' => 'fertilizer', 'unit' => 'g']);
        $wrong = InventoryItem::create(['name' => 'Soil', 'type' => 'substrate', 'unit' => 'l']);
        $this->panel('serverStagePeriods', 'growth')->assertOk()->assertJsonFragment(['id' => 'growth:-']);
        $id = 'growth:1:-:'.$item->id;
        $this->panel('serverPeriodPicker', 'growth:-', search: 'food')->assertOk()->assertJsonFragment(['id' => $id])->assertJsonMissing(['name' => 'Soil']);
        $this->panel('serverNewPeriod', 'growth:1:-:'.$wrong->id)->assertNotFound();
        $values = $this->panel('serverNewPeriod', $id)->assertOk()->assertJsonPath('data.values.dose', '1.500')->json('data.values');
        $this->panel('serverNewPeriod', $id, $values)->assertUnprocessable();
        $values = ['confirm' => 'true', 'unit' => 'weeks', 'end' => '2', 'dose' => '1,25'] + $values;
        $this->panel('serverNewPeriod', $id, ['start' => '3'] + $values)->assertUnprocessable();
        $this->panel('serverNewPeriod', $id, $values)->assertOk();
        $this->panel('serverNewPeriod', $id, $values)->assertConflict();
        $period = $this->growth()['fertilizer_periods'][0];
        $this->assertSame(14, $period['end']);
        $this->assertSame('1.25', $period['products'][0]['dose_per_liter']);
        $key = $period['id'];
        $this->panel('serverPeriodProducts', 'growth:'.$key)->assertOk()->assertJsonFragment(['name' => $item->name]);
        $confirm = ['confirm' => 'true'];
        $this->panel('serverRemoveDose', "growth:2:$key:$item->id", $confirm)->assertUnprocessable();
        $this->panel('serverPeriodDose', "growth:2:$key:$second->id", ['dose' => '2'] + $confirm)->assertOk();
        $this->panel('serverRemoveDose', "growth:3:$key:$item->id", $confirm)->assertOk();
        $this->assertSame($second->id, $this->growth()['fertilizer_periods'][0]['products'][0]['inventory_item_id']);
        $this->panel('serverEditPeriod', "growth:4:$key", ['unit' => 'percent', 'start' => '40', 'end' => '', 'name' => 'Late'] + $confirm)->assertOk();
        $this->panel('serverRemovePeriod', "growth:5:$key", $confirm)->assertOk();
        $this->assertSame([], $this->growth()['fertilizer_periods']);
        $this->panel('serverPeriodProducts', 'growth:'.$key)->assertOk()->assertJsonMissing(['name' => 'Other']);
    }

    public function test_stage_options_share_web_validation_and_follow_the_current_version(): void
    {
        $id = $this->link('serverLifecycle', '', 'growth');
        $this->panel('serverStageSummary', $id)->assertOk()->assertJsonFragment(['screen' => 'serverStageOptions', 'id' => $id]);
        $fields = $this->panel('serverStageOptions', $id)->assertOk()->json('data.values');
        $this->panel('serverStageOptions', $id, $fields)->assertUnprocessable();
        $edit = [...$fields, 'icon' => 'sprout', 'water_liters' => '0,75', 'maintenance' => 'false', 'confirm' => 'true'];
        $this->panel('serverStageOptions', $id, [...$edit, 'icon' => 'unknown'])->assertUnprocessable();
        $this->panel('serverStageOptions', $id, [...$edit, 'watering' => 'false', 'flush' => 'true'])->assertUnprocessable();
        $this->panel('serverStageOptions', $id, [...$edit, 'stages' => 'extra'])->assertUnprocessable();
        $this->panel('serverStageOptions', $id, $edit)->assertOk();
        $this->assertSame('0.75', $this->growth()['water_liters']);
        $this->assertFalse($this->growth()['maintenance']);
        $this->panel('serverStageOptions', $id, $edit)->assertConflict();
        $this->panel('serverStageSummary', $id)->assertOk()->assertJsonFragment(['screen' => 'serverStageOptions', 'id' => 'growth:2']);
        $this->panel('serverStageOptions', 'planned:2')->assertUnprocessable();
        $this->panel('serverStagePlaces', 'archived')->assertUnprocessable();
        $this->actor->forceFill(['permission_denials' => ['administration.view']])->save();
        foreach (ServerStageSettings::SCREENS as $screen) {
            $this->panel($screen, $id)->assertForbidden();
        }
    }

    public function test_set_and_clear_a_destination_even_when_automatic_relocation_is_off(): void
    {
        LifecycleSetting::whereKey(1)->update(['automatic_relocation' => false]);
        $site = Site::create(['name' => 'North']);
        $room = $site->rooms()->create(['name' => 'Room']);
        $zone = $room->zones()->create(['name' => 'Alcove']);
        $target = $this->panel('serverStagePlaces', 'growth', search: 'Alcove')->assertOk()
            ->assertJsonPath('data.rows.0.name', 'North › Room › Alcove')->json('data.rows.0.id');
        $this->assertSame('growth:1:zone:'.$zone->id, $target);
        $confirm = ['confirm' => 'true'];
        $this->panel('serverStageDestination', $target)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverStageDestination', $target, $confirm)->assertOk();
        $this->assertSame($zone->id, $this->growth()['target_location']['id']);
        $this->panel('serverStageDestination', $target, $confirm)->assertConflict();
        $clear = $this->link('serverStagePlaces', 'growth', 'serverNoDestination');
        $this->panel('serverStageDestination', $clear, $confirm)->assertOk();
        $this->assertNull($this->growth()['target_location']);
        $this->panel('serverStageDestination', 'growth:3:zone:'.$room->id, $confirm)->assertNotFound();
    }

    public function test_reloading_the_picker_after_reaching_the_action_limit_shows_the_updated_stage(): void
    {
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        $index = array_search('growth', array_column($stages, 'id'), true);
        $action = $stages[$index]['actions'][0];
        for ($i = 1; $i <= 11; $i++) {
            $stages[$index]['actions'][] = [...$action, 'id' => "a_$i", 'name' => "Choice $i"];
        }
        $settings->forceFill(['stages' => $stages])->save();
        $this->panel('serverTransitionTargets', 'growth:-')->assertOk()
            ->assertJsonFragment(['screen' => 'serverStageOptions'])
            ->assertJsonMissing(['screen' => 'serverEditTransition']);
        $this->panel('serverEditTransition', 'growth:1:-:archived')->assertConflict();
    }

    public function test_branching_backwards_preserves_a_route_to_archive_and_never_acts_on_plants(): void
    {
        $entry = $this->link('serverStageSummary', 'growth:1', 'serverAddTransition');
        $new = $this->link('serverTransitionTargets', $entry, 'germination');
        $fields = $this->panel('serverEditTransition', $new)->assertOk()->json('data.values');
        $confirm = ['confirm' => 'true'];
        $this->panel('serverEditTransition', $new, $confirm + $fields)->assertUnprocessable();
        $this->panel('serverEditTransition', $new, ['name' => 'Back'] + $confirm + $fields)->assertOk();
        [$main, $extra] = $this->growth()['actions'];
        $this->assertSame('germination', $extra['target']);
        $this->panel('serverRemoveTransition', 'growth:2:'.$main['id'], $confirm)->assertUnprocessable();
        $edit = $this->link('serverTransitionTargets', 'growth:'.$extra['id'], 'archived');
        $values = $this->panel('serverEditTransition', $edit)->assertOk()->json('data.values');
        $this->panel('serverEditTransition', $edit, ['requires_harvest_weight' => 'true'] + $confirm + $values)->assertOk();
        $this->assertSame('archived', $this->growth()['actions'][1]['target']);
        $this->assertTrue($this->growth()['actions'][1]['requires_harvest_weight']);
        $this->panel('serverRemoveTransition', 'growth:3:'.$extra['id'], $confirm)->assertOk();
        $this->assertSame([$main], $this->growth()['actions']);
        $this->assertDatabaseCount('plant_events', 0);
        Http::assertNothingSent();
    }
}
