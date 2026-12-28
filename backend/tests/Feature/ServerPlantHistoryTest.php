<?php

namespace Tests\Feature;

use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\DocumentLibrary;
use App\Services\Inventory;
use App\Services\NativeDeviceSessions;
use App\Services\PlantEventCorrections;
use App\Services\PlantTracking;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerPlantHistoryTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private function connect(?Site $site, array $grants = []): User
    {
        Http::preventStrayRequests();
        $user = User::factory()->create(['permission_grants' => $grants, 'location_access' => $site ? [['type' => 'site', 'id' => $site->id]] : null]);
        $this->withToken(app(NativeDeviceSessions::class)->login($user, 'Test client')['token']);

        return $user;
    }

    private function plant(Site $site): Plant
    {
        return Plant::create([
            'name' => 'Sample', 'creation_key' => (string) Str::uuid(), 'creation_hash' => str_repeat('b', 64),
            'strain_id' => Strain::firstOrCreate(['name' => 'Example'])->id, 'site_id' => $site->id, 'phase' => 'growth',
            'started_at' => now()->subDays(5), 'phase_started_at' => now()->subDays(5),
            'phase_due_at' => now()->subDays(3), 'duration_snapshot' => [],
        ]);
    }

    private function event(Plant $plant, string $kind, array $snapshot = [], string $comment = 'Note'): PlantEvent
    {
        $plant->increment('version');

        return $plant->events()->create([
            'plant_version' => $plant->version, 'kind' => $kind, 'from_phase' => 'growth', 'to_phase' => 'growth',
            'occurred_at' => now()->startOfHour(), 'recorded_at' => now()->startOfHour(),
            'snapshot' => $snapshot + ['location' => $plant->locationDetails()], 'fields' => [], 'comment' => $comment,
        ]);
    }

    public function test_history_uses_the_corrected_values_and_event_order_even_for_readers(): void
    {
        $site = Site::create(['name' => 'East']);
        $plant = $this->plant($site);
        $manager = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $this->connect($site);
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonFragment(['screen' => 'serverPlantHistory', 'id' => $plant->id]);
        $id = $this->panel('serverDue', '')->assertOk()->json('data.rows.0.id');
        $this->panel('serverSnooze', $id)->assertOk()->assertJsonFragment(['screen' => 'serverPlant', 'id' => $plant->id]);
        $this->panel('serverDue', '')->assertOk()->assertJsonCount(1, 'data.rows');
        $this->panel('serverPlantHistory', $plant->id)->assertOk()->assertJsonCount(0, 'data.rows');
        for ($i = 1; $i <= 10; $i++) {
            $this->event($plant, 'commented', comment: "Entry $i");
        }
        $entry = $this->event($plant, 'maintained', ['maintenance' => ['type' => 'Private previous type']], 'Private previous text');
        app(PlantEventCorrections::class)->correct($manager, $plant, $entry->id, [
            'version' => $plant->version, 'type' => 'Inspect', 'comment' => 'Corrected text', 'reason' => 'Private reason',
        ]);
        $detail = $plant->id.':'.$entry->id;
        $this->panel('serverPlantHistory', $plant->id)->assertOk()->assertJsonCount(10, 'data.rows')
            ->assertJsonPath('data.hasNext', true)->assertJsonPath('data.rows.0.id', $detail)
            ->assertJsonPath('data.rows.0.name', 'Inspect')->assertJsonPath('data.rows.0.badge', 'serverHistoryCorrected')
            ->assertJsonPath('data.rows.1.detail', 'Entry 10')->assertDontSee('Private');
        $this->panel('serverPlantHistory', $plant->id, page: 2)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.hasNext', false)->assertJsonPath('data.rows.0.detail', 'Entry 1');
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertJsonFragment(['label' => 'plantEvent_maintained', 'name' => 'Inspect'])
            ->assertJsonFragment(['label' => 'serverComment', 'detail' => 'Corrected text'])->assertDontSee('Private');
        $this->panel('serverPlantHistory', $detail, page: 2)->assertUnprocessable();
        $this->panel('serverPlantHistory', $detail, ['comment' => 'Overwrite'])->assertUnprocessable();
        $this->panel('serverPlantHistory', $plant->id.':bad-id')->assertUnprocessable();
        $entry->delete();
        $this->panel('serverPlantHistory', $detail)->assertNotFound();
    }

    public function test_custom_actions_show_the_recorded_stage_and_quantities_without_stock_references(): void
    {
        $site = Site::create(['name' => 'East']);
        $plant = $this->plant($site);
        $movement = (string) Str::uuid();
        $custom = $this->event($plant, 'custom_action', [
            'lifecycle_action' => ['name' => 'Change pot'],
            'lifecycle_stage' => ['name' => 'Spring'],
            'container' => ['current' => ['name' => 'Pot', 'capacityLiters' => '3']],
            'substrates' => [['name' => 'Soil', 'unit' => 'l', 'quantity' => '2', 'movementId' => $movement]],
        ]);
        $watering = $this->event($plant, 'watered', ['watering' => [
            'with_products' => true, 'water_liters' => '2',
            'fertilizers' => [['name' => 'Feed', 'unit' => 'ml', 'quantity' => '3', 'dosePerLiter' => '1.5', 'movementId' => $movement]],
        ]]);
        $this->connect($site);
        $this->panel('serverPlantHistory', $plant->id.':'.$custom->id)->assertOk()
            ->assertJsonFragment(['label' => 'serverLifecycle', 'name' => 'Change pot', 'at' => $custom->occurred_at->getTimestampMs()])
            ->assertJsonFragment(['label' => 'currentStage', 'name' => 'Spring'])
            ->assertJsonFragment(['label' => 'serverTypeContainer', 'name' => 'Pot', 'detail' => '3 L'])
            ->assertJsonFragment(['label' => 'serverTypeSubstrate', 'name' => 'Soil', 'detail' => '2 l'])->assertDontSee($movement);
        $this->panel('serverPlantHistory', $plant->id.':'.$watering->id)->assertOk()
            ->assertJsonFragment(['label' => 'serverWaterFertilized', 'name' => '2 L'])
            ->assertJsonFragment(['label' => 'serverTypeFertilizer', 'name' => 'Feed', 'detail' => '3 ml · 1.5 ml/L'])->assertDontSee($movement);
    }

    public function test_current_plant_historical_location_and_attachment_permissions_are_independent(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $owner = User::factory()->create();
        $site = Site::create(['name' => 'East']);
        $outside = Site::create(['name' => 'West']);
        $plant = $this->plant($site);
        $other = $this->plant($site);
        $outsideLocation = $this->plant($outside)->locationDetails();
        $hidden = $this->event($plant, 'commented', ['location' => $outsideLocation], 'Private note');
        $moved = $this->event($plant, 'updated', ['previous_location' => $outsideLocation], 'Private move');
        $file = fn (Site $place) => app(DocumentLibrary::class)->upload($owner, [
            'title' => 'File '.$place->name, 'subject' => ['type' => 'site', 'id' => $place->id],
        ], UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
        $open = $file($site);
        $closed = $file($outside);
        $event = $this->event($plant, 'watered', [
            'harvest_weight_grams' => '123.45',
            'watering' => ['with_products' => false, 'water_liters' => '1.5', 'fertilizers' => [['name' => 'Private prior recipe']]],
        ]);
        $event->documents()->attach([$open->id, $closed->id]);
        $this->connect($site);
        $this->panel('serverPlantHistory', $plant->id)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['label' => 'serverWaterPlain', 'name' => '1.5 L'])->assertDontSee('Private');
        $this->panel('serverPlantHistory', $plant->id.':'.$hidden->id)->assertNotFound();
        $this->panel('serverPlantHistory', $plant->id.':'.$moved->id)->assertNotFound();
        $this->panel('serverPlantHistory', $other->id.':'.$event->id)->assertNotFound();
        $detail = $plant->id.':'.$event->id;
        $this->panel('serverPlantHistory', $detail)->assertOk()
            ->assertJsonFragment(['screen' => 'serverFile', 'id' => $open->id, 'name' => $open->title])
            ->assertJsonMissing(['label' => 'harvestWeightGrams'])->assertDontSee('Private')
            ->assertDontSee($closed->id)->assertDontSee($closed->title);
        $this->panel('serverFile', $open->id)->assertOk();
        $this->connect($outside);
        $this->panel('serverPlantHistory', $plant->id)->assertNotFound();
        $this->panel('serverPlantHistory', $detail)->assertNotFound();
    }

    public function test_corrections_require_current_editor_rights_confirmation_and_the_latest_plant_version(): void
    {
        $site = Site::create(['name' => 'East']);
        $plant = $this->plant($site);
        $entry = $this->event($plant, 'maintained', ['maintenance' => ['type' => 'Inspect']]);
        $detail = $plant->id.':'.$entry->id;
        $id = $detail.':'.$plant->version;
        $this->connect($site);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertDontSee('serverCorrectEvent')->assertDontSee('serverEventFiles');
        $this->panel('serverCorrectEvent', $id)->assertForbidden();
        $this->panel('serverEventFiles', $id)->assertForbidden();
        $this->connect($site, ['plants.manage']);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertJsonFragment(['screen' => 'serverCorrectEvent', 'id' => $id]);
        $fields = $this->panel('serverCorrectEvent', $id)->assertOk()->assertJsonPath('data.values.type', 'Inspect')
            ->assertJsonPath('data.values.comment', 'Note')->assertJsonPath('data.values.confirm', 'false')->json('data.values');
        $fix = [...$fields, 'comment' => '', 'reason' => 'Wrong task', 'type' => 'Check   labels', 'confirm' => 'true'];
        foreach (['confirm' => 'false', 'reason' => ' ', 'type' => '', 'remove' => 'true', 'water_liters' => '3'] as $name => $bad) {
            $this->panel('serverCorrectEvent', $id, [...$fix, $name => $bad])->assertUnprocessable();
        }
        $this->panel('serverCorrectEvent', $id, $fix)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverCorrectEvent', $id, $fix)->assertConflict();
        $this->assertSame('Inspect', $entry->fresh()->snapshot['maintenance']['type']);
        $this->assertSame('Wrong task', $entry->revisions()->sole()->reason);
        $this->assertNull($entry->fresh()->currentValues()['comment']);
        $this->event($plant->refresh(), 'commented');
        $updated = $detail.':'.$plant->version;
        $this->panel('serverPlantHistory', $detail)->assertOk()
            ->assertJsonFragment(['screen' => 'serverCorrectEvent', 'id' => $updated])->assertDontSee('Wrong task');
        $this->panel('serverCorrectEvent', $updated)->assertOk()->assertJsonPath('data.values.type', 'Check labels');
        $plant->update(['phase' => 'archived']);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertDontSee('serverCorrectEvent')->assertDontSee('serverEventFiles');
        $this->panel('serverCorrectEvent', $updated, $fix)->assertConflict();
    }

    public function test_watering_corrections_reconcile_the_original_stock_and_roll_back_on_failure(): void
    {
        $site = Site::create(['name' => 'East']);
        $plant = $this->plant($site);
        $admin = $this->connect(null, ['plants.manage', 'inventory.manage']);
        $item = InventoryItem::create(['name' => 'Feed', 'type' => 'fertilizer', 'unit' => 'ml']);
        app(Inventory::class)->record($admin, $item, [
            'kind' => 'receipt', 'version' => 1, 'quantity' => '10', 'request_id' => (string) Str::uuid(),
            'destination' => ['id' => StorageLocation::create(['name' => 'Shop'])->id],
        ]);
        app(PlantTracking::class)->water($admin, $plant, [
            'version' => $plant->version, 'request_id' => (string) Str::uuid(), 'with_products' => true, 'water_liters' => '2',
            'fertilizers' => [['inventory_item_id' => $item->id, 'balance_id' => $item->balances()->sole()->id, 'unit' => 'ml', 'dose_per_liter' => '3']],
        ]);
        $event = $plant->events()->where('kind', 'watered')->sole();
        $detail = $plant->id.':'.$event->id;
        $id = $detail.':'.$plant->refresh()->version;
        $fields = $this->panel('serverCorrectEvent', $id)->assertOk()->assertJsonPath('data.values.with_products', 'true')
            ->assertJsonPath('data.values.water_liters', '2')->json('data.values');
        $fix = [...$fields, 'reason' => 'Actual volume', 'water_liters' => '1.5', 'confirm' => 'true'];
        $this->panel('serverCorrectEvent', $id, [...$fix, 'with_products' => 'yes'])->assertUnprocessable();
        $this->panel('serverCorrectEvent', $id, [...$fix, 'water_liters' => '50'])->assertConflict();
        $this->assertSame(4000, $item->fresh()->total_units);
        $this->assertSame(0, $event->revisions()->count());
        $this->panel('serverCorrectEvent', $id, $fix)->assertOk();
        $this->assertSame(5500, $item->fresh()->total_units);
        $this->assertSame('4.500', $event->fresh()->currentValues()['watering']['fertilizers'][0]['quantity']);
        $id = $detail.':'.$plant->refresh()->version;
        $this->panel('serverCorrectEvent', $id, [...$fix, 'with_products' => 'false'])->assertOk();
        $this->assertSame(10000, $item->fresh()->total_units);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertDontSee('Feed');
        $id = $detail.':'.$plant->refresh()->version;
        $this->panel('serverCorrectEvent', $id)->assertOk()->assertJsonPath('data.values.with_products', 'false')
            ->assertJsonFragment(['label' => 'serverTypeFertilizer', 'name' => 'Feed', 'detail' => '3.000 ml/L']);
        $this->connect($site, ['plants.manage']);
        $text = $this->panel('serverCorrectEvent', $id)->assertOk()->assertDontSee('Feed')
            ->assertDontSee('with_products')->assertDontSee('water_liters')->json('data.values');
        $this->panel('serverCorrectEvent', $id, $fix)->assertUnprocessable();
        $this->panel('serverCorrectEvent', $id, [...$text, 'reason' => 'Note', 'comment' => 'Checked', 'confirm' => 'true'])->assertOk();
        $this->assertSame(10000, $item->fresh()->total_units);
        $this->assertDatabaseCount('plant_stock_adjustments', 2);
    }

    public function test_file_selection_checks_both_scopes_versions_and_total_attachment_limit(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $library = app(DocumentLibrary::class);
        $owner = User::factory()->create();
        $site = Site::create(['name' => 'East']);
        $outside = Site::create(['name' => 'West']);
        $plant = $this->plant($site);
        $private = $this->event($plant, 'commented', ['location' => $this->plant($outside)->locationDetails()]);
        $event = $this->event($plant, 'commented');
        $detail = $plant->id.':'.$event->id;
        $key = $detail.':'.$plant->version;
        $file = fn (Site $place, string $title) => $library->upload($owner, [
            'title' => $title, 'subject' => ['type' => 'site', 'id' => $place->id],
        ], UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
        $hidden = $file($outside, 'Private file');
        $archived = $library->update($owner, $file($site, 'Archived file'), ['is_archived' => true, 'version' => 1]);
        $others = collect(range(1, 20))->map(fn ($n) => $file($site, "File $n"));
        $chosen = $file($site, 'Report 10%');
        $id = $key.':'.$chosen->id.':'.$chosen->version;
        $confirm = ['confirm' => 'true'];
        $this->connect($site, ['plants.manage']);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertJsonFragment(['screen' => 'serverEventFiles', 'id' => $key]);
        $this->panel('serverEventFiles', $key)->assertOk()->assertJsonPath('data.hasNext', true)->assertJsonCount(20, 'data.rows')
            ->assertDontSee('Private')->assertDontSee('Archived');
        $this->panel('serverEventFiles', $key, page: 2)->assertOk()->assertJsonPath('data.hasNext', false)->assertJsonCount(1, 'data.rows');
        $this->panel('serverEventFiles', $key, search: '%')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverAttachEventFile', 'id' => $id, 'name' => $chosen->title])->assertDontSee('Private');
        $this->panel('serverAttachEventFile', $id)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverAttachEventFile', $id, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverAttachEventFile', $id.':1', $confirm)->assertUnprocessable();
        $this->panel('serverAttachEventFile', $key.':'.$hidden->id.':1', $confirm)->assertNotFound();
        $this->panel('serverAttachEventFile', $key.':'.$archived->id.':'.$archived->version, $confirm)->assertConflict();
        $this->panel('serverAttachEventFile', str_replace($event->id, $private->id, $id), $confirm)->assertNotFound();
        $chosen = $library->update($owner, $chosen, ['version' => 1, 'title' => 'New 10%']);
        $this->panel('serverAttachEventFile', $id, $confirm)->assertConflict();
        $this->assertDatabaseCount('plant_event_documents', 0);
        $id = $key.':'.$chosen->id.':'.$chosen->version;
        $this->panel('serverAttachEventFile', $id, $confirm)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverAttachEventFile', $id, $confirm)->assertConflict();
        $this->panel('serverCorrectEvent', $key)->assertConflict();
        $this->assertSame($chosen->id, $event->documents()->sole()->id);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertJsonFragment(['screen' => 'serverFile', 'id' => $chosen->id]);
        $key = $detail.':'.$plant->refresh()->version;
        $this->panel('serverEventFiles', $key, search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverAttachEventFile', $key.':'.$chosen->id.':'.$chosen->version, $confirm)->assertConflict();
        $event->documents()->attach([$hidden->id, ...$others->take(8)->pluck('id')]);
        $this->panel('serverPlantHistory', $detail)->assertOk()->assertDontSee('serverEventFiles')->assertDontSee('Private');
        $this->panel('serverAttachEventFile', $key.':'.$others->last()->id.':1', $confirm)->assertConflict();
        $this->assertDatabaseCount('plant_event_documents', 10);
    }
}
