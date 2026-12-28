<?php

namespace Tests\Feature;

use App\Models\CommentTemplate;
use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\DocumentLibrary;
use App\Services\Inventory;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerPlantCareTest extends TestCase
{
    use NativePanels, RefreshDatabase;

    private Plant $plant;

    private User $actor;

    protected function setUp(): void
    {
        parent::setUp();
        $this->actor = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($this->actor, 'Test client')['token']);
        $this->plant = app(PlantTracking::class)->create($this->actor, [
            'name' => 'Sample', 'strain_id' => Strain::create(['name' => 'Sample strain'])->id,
            'request_id' => (string) Str::uuid(), 'location' => ['type' => 'site', 'id' => Site::create(['name' => 'Sample site'])->id],
        ]);
    }

    private function form(string $screen): array
    {
        $menu = $this->panel('serverPlantActions', $this->plant->id)->assertOk()->json('data.rows');
        $id = collect($menu)->firstWhere('screen', $screen)['id'];
        $values = $this->panel($screen, $id)->assertOk()->json('data.values');
        $this->assertSame('false', $values['confirm']);

        return [$id, $values];
    }

    private function stock(string $type, string $unit): InventoryItem
    {
        $item = InventoryItem::create(['name' => 'Item '.$type, 'type' => $type, 'unit' => $unit, 'capacity_liters' => $type === 'container' ? '1' : null]);
        app(Inventory::class)->record($this->actor, $item, [
            'kind' => 'receipt', 'quantity' => '8', 'version' => 1, 'request_id' => (string) Str::uuid(),
            'reason' => 'Opening stock', 'destination' => ['id' => StorageLocation::firstOrCreate(['name' => 'Stock'])->id],
        ]);

        return $item;
    }

    public function test_confirmed_transition_is_idempotent_and_stale_or_unauthorized_forms_cannot_change_a_plant(): void
    {
        $this->panel('serverPlant', $this->plant->id)->assertOk()->assertJsonFragment(['screen' => 'serverPlantActions']);
        [$key, $values] = $this->form('serverRecordStage');
        $this->panel('serverRecordStage', $key, $values)->assertUnprocessable();
        $values = ['confirm' => 'true', 'comment' => 'Note'];
        $this->panel('serverRecordStage', $key, $values + ['phase' => 'archived'])->assertUnprocessable();
        $this->panel('serverRecordStage', $key, $values)->assertOk();
        $this->panel('serverRecordStage', $key, $values)->assertOk();
        $this->assertSame('germination', $this->plant->refresh()->phase);
        $this->assertSame(1, PlantEvent::where('plant_id', $this->plant->id)->where('kind', 'plant')->count());
        $this->panel('serverRecordStage', $key, ['comment' => 'Changed', 'confirm' => 'true'])->assertConflict();
        [$next] = $this->form('serverRecordStage');
        LifecycleSetting::whereKey(1)->increment('version');
        $this->panel('serverRecordStage', $next, $values)->assertConflict();
        $reader = User::factory()->create(['permission_grants' => ['plants.view']]);
        $this->withToken(app(NativeDeviceSessions::class)->login($reader, 'Read only')['token']);
        $this->panel('serverPlantActions', $this->plant->id)->assertForbidden();
        $this->panel('serverRecordStage', $next, $values)->assertForbidden();
        $this->assertSame('germination', $this->plant->refresh()->phase);
    }

    public function test_a_template_beyond_the_short_list_can_be_searched_and_preselected_for_an_action(): void
    {
        $this->plant->update(['phase' => 'growth']);
        for ($i = 0; $i < 51; $i++) {
            CommentTemplate::create(['name' => 'Other '.$i, 'body' => 'Sample']);
        }
        $template = CommentTemplate::create(['name' => 'Zebra', 'body' => 'Hello {{plant.name}}']);
        $this->panel('serverPlant', $this->plant->id)->assertOk()->assertJsonFragment(['screen' => 'serverTemplatePicker']);
        $menu = $this->panel('serverTemplatePicker', $this->plant->id, search: 'zebra')
            ->assertOk()->assertJsonCount(1, 'data.rows')->json('data.rows.0.id');
        $rows = $this->panel('serverPlantActions', $menu)->assertOk()->json('data.rows');
        $id = collect($rows)->firstWhere('screen', 'serverMaintainPlant')['id'];
        $form = $this->panel('serverMaintainPlant', $id)->assertOk()->json('data');
        $this->assertSame('Zebra', $form['subjects'][$form['values']['template']]);
        $template->update(['is_archived' => true]);
        $this->panel('serverMaintainPlant', $id)->assertNotFound();
    }

    public function test_stage_choices_expand_only_the_template_once_even_when_retried_after_a_date_and_stage_change(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents', 'app.display_timezone' => 'Europe/Paris']);
        $this->travelTo(now('UTC')->addDay()->setTime(23, 30));
        $date = now('Europe/Paris')->format('d/m/Y H:i');
        $file = app(DocumentLibrary::class)->upload($this->actor, [
            'title' => 'Report', 'subject' => ['type' => 'site', 'id' => $this->plant->site_id],
        ], UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
        $template = CommentTemplate::create(['name' => 'Stage',
            'body' => '{{plant.name}} / {{plant.strain.name}} / {{plant.location.site.name}} / {{action.fromPhase}} > {{action.toPhase}} / {{action.attachments.0.title}} / {{action.attachments.length}} / {{date.now}}',
        ]);
        [$id, $values] = $this->form('serverRecordStage');
        $this->assertSame('', $values['template']);
        $this->assertSame('', $values['attachment']);
        $options = $this->panel('serverRecordStage', $id)->assertOk()->assertDontSee('Private text')->assertDontSee('action.fromPhase')->json('data.subjects');
        $values = ['confirm' => 'true', 'comment' => 'Free {{plant.name}}',
            'template' => array_search('Stage', $options, true), 'attachment' => array_search('Report', $options, true)];
        $this->assertStringStartsWith('tpl:'.$template->id.':', $values['template']);
        $this->assertStringStartsWith('file:'.$file->id.':', $values['attachment']);
        $this->panel('serverRecordStage', $id, $values)->assertOk();
        $this->travel(2)->days();
        $template->update(['is_archived' => true]);
        $this->panel('serverRecordStage', $id, $values)->assertOk();
        $this->panel('serverRecordStage', $id, ['comment' => 'Changed'] + $values)->assertConflict();
        $this->panel('serverRecordStage', $id, ['template' => ''] + $values)->assertConflict();
        $event = PlantEvent::where('plant_id', $this->plant->id)->where('kind', 'plant')->sole();
        $this->assertSame("Free {{plant.name}}\nSample / Sample strain / Sample site / sowing > germination / Report / 1 / ".$date, $event->comment);
        $this->assertSame($file->id, $event->documents()->sole()->id);
    }

    public function test_choices_are_active_scoped_versioned_and_never_accept_raw_document_ids_or_an_internal_fingerprint(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $library = app(DocumentLibrary::class);
        $upload = fn (string $site, string $title) => $library->upload($this->actor, [
            'title' => $title, 'subject' => ['type' => 'site', 'id' => $site],
        ], UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
        $chosen = $upload($this->plant->site_id, 'Report');
        $hidden = $upload(Site::create(['name' => 'Outside'])->id, 'Private file');
        $template = CommentTemplate::create(['name' => 'Current', 'body' => '{{plant.name}}']);
        CommentTemplate::create(['name' => 'Archived', 'body' => 'Old', 'is_archived' => true]);
        $manager = User::factory()->create(['permission_grants' => ['plants.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->plant->site_id]]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($manager, 'Limited')['token']);
        [$id] = $this->form('serverRecordStage');
        $options = $this->panel('serverRecordStage', $id)->assertOk()->assertDontSee('Private file')
            ->assertDontSee('Archived')->json('data.subjects');
        $this->assertCount(2, $options);
        $values = ['confirm' => 'true', 'comment' => ''];
        $file = array_search('Report', $options, true);
        $this->panel('serverRecordStage', $id, $values + ['attachment' => str_replace($chosen->id, $hidden->id, $file)])->assertNotFound();
        foreach (['document_ids' => $chosen->id, 'comment_input' => 'override', 'template' => $file, 'attachment' => $chosen->id] as $field => $value) {
            $this->panel('serverRecordStage', $id, $values + [$field => $value])->assertUnprocessable();
        }
        $library->update($this->actor, $chosen, ['version' => 1, 'title' => 'Renamed']);
        $this->panel('serverRecordStage', $id, $values + ['attachment' => $file])->assertConflict();
        $template->increment('version');
        $this->panel('serverRecordStage', $id, $values + ['template' => array_search('Current', $options, true)])->assertConflict();
        $this->assertSame('sowing', $this->plant->refresh()->phase);
        $this->assertDatabaseCount('plant_event_documents', 0);
    }

    public function test_maintenance_comments_validate_expansion_without_exposing_model_attributes_or_reparsing_user_text(): void
    {
        $this->plant->update(['phase' => 'growth']);
        CommentTemplate::create(['name' => 'Care', 'body' => '{{action.maintenance.type}} / {{action.comment}}']);
        CommentTemplate::create(['name' => 'Invalid', 'body' => '{{plant.creation_hash}}']);
        $rows = $this->panel('serverPlant', $this->plant->id)->assertOk()->json('data.rows');
        $key = collect($rows)->firstWhere('screen', 'serverMaintainPlant')['id'];
        $form = $this->panel('serverMaintainPlant', $key)->assertOk()->json('data');
        $this->assertArrayNotHasKey('attachment', $form['values']);
        $values = ['careType' => 'Inspection', 'comment' => 'Raw {{plant.name}}',
            'template' => array_search('Care', $form['subjects'], true)];
        $this->panel('serverMaintainPlant', $key, ['template' => array_search('Invalid', $form['subjects'], true)] + $values)->assertUnprocessable();
        $this->panel('serverMaintainPlant', $key, ['comment' => str_repeat('a', 1000)] + $values)->assertUnprocessable();
        $this->panel('serverMaintainPlant', $key, $values)->assertOk();
        $this->panel('serverMaintainPlant', $key, $values)->assertOk();
        $event = PlantEvent::where('plant_id', $this->plant->id)->where('kind', 'maintained')->sole();
        $this->assertSame("Raw {{plant.name}}\nInspection / Raw {{plant.name}}", $event->comment);
    }

    public function test_cuttings_keep_their_source_without_double_creation_and_removal_requires_consent(): void
    {
        $this->plant->update(['phase' => 'growth']);
        $source = $this->plant->id;
        $links = fn () => collect($this->panel('serverPlant', $source)->assertOk()->json('data.rows'))->keyBy('screen');
        $mother = $links()['serverMarkMother']['id'];
        $this->panel('serverMarkMother', $mother, ['confirm' => 'true'])->assertOk();
        $this->assertTrue($this->plant->refresh()->is_mother);
        $this->assertNull($this->plant->phase_due_at);
        $this->panel('serverMarkMother', $mother, ['confirm' => 'true'])->assertConflict();
        $key = $links()['serverTakeCuttings']['id'];
        $this->panel('serverTakeCuttings', $key)->assertOk()->assertJsonPath('data.values.amount', '1');
        $data = ['confirm' => 'true', 'prefix' => 'Clone', 'amount' => '2'];
        $this->panel('serverTakeCuttings', $key, ['amount' => '21'] + $data)->assertUnprocessable();
        $this->panel('serverTakeCuttings', $key, $data)->assertOk();
        $this->panel('serverTakeCuttings', $key, $data)->assertOk();
        $this->assertSame(2, Plant::where('source_plant_id', $source)->where('phase', 'cutting')->count());
        $children = $this->panel('serverCuttings', $links()['serverCuttings']['id'])->assertOk()->json('data.rows');
        $this->assertCount(2, $children);
        $child = $children[0]['id'];
        $rows = collect($this->panel('serverPlant', $child)->assertOk()->json('data.rows'));
        $this->assertSame($source, $rows->firstWhere('screen', 'serverPlant')['id']);
        $delete = $rows->firstWhere('screen', 'serverDeletePlant')['id'];
        $this->panel('serverDeletePlant', $delete)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverDeletePlant', $delete, ['confirm' => 'false'])->assertUnprocessable();
        $this->assertTrue(Plant::whereKey($child)->exists());
        $this->panel('serverDeletePlant', $delete, ['confirm' => 'true'])->assertOk();
        $this->assertFalse(Plant::whereKey($child)->exists());
        $this->panel('serverEndMother', $links()['serverEndMother']['id'], ['confirm' => 'true'])->assertOk();
        $this->assertFalse($this->plant->refresh()->is_mother);
        $this->assertNotNull($this->plant->phase_due_at);
    }

    public function test_individual_weight_is_required_and_custom_decimal_input_is_preserved(): void
    {
        $this->plant->update(['phase' => 'curing']);
        CommentTemplate::create(['name' => 'Weight', 'body' => '{{action.harvestWeightGrams}} g']);
        [$key, $values] = $this->form('serverWeighPlant');
        $values['template'] = array_key_first($this->panel('serverWeighPlant', $key)->assertOk()->json('data.subjects'));
        $values['confirm'] = 'true';
        $this->panel('serverWeighPlant', $key, $values)->assertUnprocessable();
        $values['harvest_weight_grams'] = '12,25';
        $this->panel('serverWeighPlant', $key, $values)->assertOk();
        $this->assertSame('maturation', $this->plant->refresh()->phase);
        $this->assertSame('12.25', $this->plant->harvest_weight_grams);
        $this->assertSame('12.25 g', $this->plant->events()->where('to_phase', 'maturation')->sole()->comment);
    }

    public function test_watering_form_rechecks_harvest_window_and_uses_each_selected_balance_only_once(): void
    {
        $item = $this->stock('fertilizer', 'ml');
        $setting = LifecycleSetting::findOrFail(1);
        $stages = $setting->stages;
        $stages[2]['water_liters'] = '2';
        $stages[2]['fertilizer_periods'] = [[
            'id' => (string) Str::uuid(), 'name' => null, 'unit' => 'days', 'start' => 0, 'end' => null,
            'products' => [['inventory_item_id' => $item->id, 'dose_per_liter' => '1']],
        ]];
        $setting->update(['stages' => $stages]);
        $this->plant->update(['phase' => 'germination']);
        CommentTemplate::create(['name' => 'Usage', 'body' => '{{action.withProducts}} / {{action.inventory.waterLiters}} / {{action.inventory.products}} / {{action.inventory.products.0.quantity}}']);
        [$key, $values] = $this->form('serverFertilizePlant');
        $values['template'] = array_search('Usage', $this->panel('serverFertilizePlant', $key)->assertOk()->json('data.subjects'), true);
        $this->assertSame('2', $values['water_liters']);
        $qty = 'qty:'.$item->id.':'.$item->balances()->sole()->id.':ml';
        $this->assertSame('1', $values[$qty]);
        $values['confirm'] = 'true';
        $values[$qty] = '10';
        $this->panel('serverFertilizePlant', $key, $values)->assertUnprocessable()->assertJsonPath('errors.stock.0', 'plants.stock.insufficientStock');
        $this->assertSame(8000, $item->balances()->sole()->quantity_units);
        $values[$qty] = '1,5';
        $this->panel('serverWaterPlant', $key, $values)->assertUnprocessable();
        $this->panel('serverFertilizePlant', $key, $values)->assertOk();
        $this->panel('serverFertilizePlant', $key, $values)->assertOk();
        $this->assertSame(5000, $item->balances()->sole()->quantity_units);
        $this->assertSame('true / 2 / Item fertilizer / 3.000', $this->plant->events()->where('kind', 'watered')->sole()->comment);
        $this->plant->refresh()->update(['phase' => 'flowering', 'phase_due_at' => now()->addDay()]);
        $this->panel('serverPlantActions', $this->plant->id)->assertOk()->assertJsonMissing(['screen' => 'serverFertilizePlant']);
        [$key, $values] = $this->form('serverWaterPlant');
        $values['confirm'] = 'true';
        $this->plant->update(['phase_due_at' => now()->subSecond()]);
        $this->panel('serverWaterPlant', $key, $values)->assertConflict();
    }

    public function test_pot_picker_is_independent_from_transitions_and_requires_confirmed_inventory_access(): void
    {
        $pot = $this->stock('container', 'piece');
        $this->stock('substrate', 'l');
        $key = fn () => $this->panel('serverPlant', $this->plant->id)->assertOk()->json('data.potPicker');
        $original = $this->plant->refresh()->only('phase', 'phase_started_at', 'phase_due_at');
        $initial = $key();
        $pick = $this->panel('serverPlantPots', $initial, search: 'stock')->assertOk()->assertJsonCount(1, 'data.rows')->json('data.rows.0');
        $this->assertSame($pot->name, $pick['name']);
        $this->panel('serverChangePot', $pick['id'])->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverChangePot', $pick['id'], ['confirm' => 'false'])->assertUnprocessable();
        $confirmed = ['confirm' => 'true'];
        $this->panel('serverChangePot', $pick['id'], $confirmed + ['stage' => 'flowering'])->assertUnprocessable();
        $this->panel('serverChangePot', $pick['id'], $confirmed)->assertOk();
        $this->panel('serverChangePot', $pick['id'], $confirmed)->assertOk();
        $this->assertSame(7000, $pot->balances()->sole()->quantity_units);
        $this->panel('serverPlantPots', $initial)->assertConflict();
        $options = $this->panel('serverPlantPots', $key())->assertOk()->json('data.rows');
        $replace = collect($options)->firstWhere('label', 'serverTakePot')['id'];
        $this->panel('serverChangePot', $replace)->assertOk()->assertJsonPath('data.values.previous', '');
        $this->panel('serverChangePot', $replace, $confirmed)->assertUnprocessable();
        $this->panel('serverChangePot', $replace, $confirmed + ['previous' => 'discard'])->assertOk();
        $this->assertSame(6000, $pot->balances()->sole()->quantity_units);
        $options = $this->panel('serverPlantPots', $key())->assertOk()->json('data.rows');
        $remove = collect($options)->firstWhere('label', 'serverReturnPot')['id'];
        $this->panel('serverChangePot', $remove, $confirmed)->assertOk();
        $this->assertSame(7000, $pot->balances()->sole()->quantity_units);
        $this->assertNull($this->plant->refresh()->container_snapshot);
        $this->assertEquals($original, $this->plant->only('phase', 'phase_started_at', 'phase_due_at'));
        $this->assertSame(3, $this->plant->events()->where('kind', 'container_changed')->count());
        $return = $this->plant->events()->where('kind', 'container_changed')
            ->get()->sole(fn ($event) => $event->snapshot['container']['current'] === null);
        $this->panel('serverPlantHistory', $this->plant->id.':'.$return->id)->assertOk()
            ->assertJsonFragment(['label' => 'serverPreviousPot', 'name' => $pot->name, 'badge' => 'serverRecoverPot']);

        $restricted = User::factory()->create(['permission_grants' => ['plants.manage', 'inventory.manage'], 'inventory_location_access' => []]);
        $this->withToken(app(NativeDeviceSessions::class)->login($restricted, 'Restricted stock')['token']);
        $this->panel('serverPlantPots', $key())->assertOk()->assertDontSee($pot->name);
        $editor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $this->withToken(app(NativeDeviceSessions::class)->login($editor, 'Plant editor')['token']);
        $this->assertNull($key());
        $this->panel('serverPlantPots', $initial)->assertForbidden();
        $this->panel('serverChangePot', $pick['id'], $confirmed)->assertForbidden();
    }

    public function test_transition_can_apply_a_pot_and_substrate_in_the_same_transaction(): void
    {
        $pot = $this->stock('container', 'piece');
        $soil = $this->stock('substrate', 'l');
        $setting = LifecycleSetting::findOrFail(1);
        $stages = $setting->stages;
        $stages[1]['actions'][0]['container_inventory_item_id'] = $pot->id;
        $stages[1]['actions'][0]['substrates'] = [['inventory_item_id' => $soil->id, 'quantity' => '1']];
        $setting->update(['stages' => $stages]);
        CommentTemplate::create(['name' => 'Repot', 'body' => '{{action.inventory.container.name}} / {{action.inventory.products.0.name}}']);
        [$key, $values] = $this->form('serverRecordStage');
        $values['template'] = array_search('Repot', $this->panel('serverRecordStage', $key)->assertOk()->json('data.subjects'), true);
        $values['pot:'.$pot->id.':'.$pot->balances()->sole()->id.':piece'] = 'true';
        $values['confirm'] = 'true';
        $this->panel('serverRecordStage', $key, $values)->assertOk();
        $this->assertSame(7000, $soil->balances()->sole()->quantity_units);
        $this->assertSame(7000, $pot->balances()->sole()->quantity_units);
        $this->assertSame($pot->id, $this->plant->refresh()->container_snapshot['inventoryItemId']);
        $this->assertSame('Item container / Item substrate', $this->plant->events()->where('kind', 'plant')->sole()->comment);
    }
}
