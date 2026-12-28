<?php

namespace Tests\Feature;

use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\LifecycleSetting;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerStrainsTest extends TestCase
{
    use RefreshDatabase;

    private function connect(array $attributes = []): void
    {
        $actor = User::factory()->create(['permission_grants' => ['strains.manage'], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function link(string $screen, Strain $strain, string $target, string $field = 'screen'): string
    {
        $rows = $this->panel($screen, $strain->id)->assertOk()->json('data.rows');

        return collect($rows)->firstWhere($field, $target)['id'];
    }

    public function test_readers_can_browse_and_search_but_only_see_permitted_seed_balances(): void
    {
        $stock = InventoryItem::create(['name' => 'Seeds', 'type' => 'seeds', 'unit' => 'piece']);
        $stock->total_units = 12000;
        $stock->save();
        $visible = StorageLocation::create(['name' => 'Shelf']);
        $private = StorageLocation::create(['name' => 'Restricted']);
        foreach ([[$visible, 3000], [$private, 9000]] as [$place, $quantity]) {
            InventoryBalance::create(['inventory_item_id' => $stock->id, 'storage_location_id' => $place->id, 'quantity_units' => $quantity]);
        }
        $strain = Strain::create(['name' => 'Reference 100%', 'seed_inventory_item_id' => $stock->id, 'is_archived' => true]);
        foreach (range(1, 20) as $index) {
            Strain::create(['name' => 'Reference 100'.$index]);
        }
        $this->connect(['permission_grants' => ['plants.manage'], 'inventory_location_access' => [$visible->id]]);
        $this->panel('serverHome')->assertOk()->assertJsonFragment(['screen' => 'serverStrains']);
        $this->panel('serverStrains')->assertOk()->assertJsonCount(20, 'data.rows')->assertJsonPath('data.hasNext', true)
            ->assertJsonMissing(['screen' => 'serverAddStrain']);
        $this->panel('serverStrains', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.hasNext', false);
        $this->panel('serverStrains', search: 'REFERENCE 100%')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $strain->id)->assertJsonPath('data.rows.0.badge', 'serverArchived');
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonFragment(['label' => 'stockForStrain', 'name' => 'Seeds', 'detail' => '3'])
            ->assertJsonMissing(['screen' => 'serverEditStrain'])->assertJsonMissing(['screen' => 'serverRestoreStrain']);
        $this->panel('serverStrainDurations', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverStrainDuration']);
        $this->panel('serverAddStrain')->assertForbidden();
        $this->panel('serverEditStrain', $strain->id.':1')->assertForbidden();
        $this->panel('serverRestoreStrain', $strain->id.':1', ['confirm' => 'true'])->assertForbidden();
        $this->panel('serverStrainDuration', $strain->id.':1:1:growth', ['days' => '28'])->assertForbidden();
        $this->connect(['inventory_location_access' => []]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['label' => 'stockForStrain']);
    }

    public function test_read_only_detail_counts_only_accessible_plants_and_preserves_optional_values(): void
    {
        $manager = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $visible = Site::create(['name' => 'Visible']);
        $private = Site::create(['name' => 'Private']);
        $strain = Strain::create([
            'name' => 'Reference', 'classification' => 'Unclassified', 'seed_type' => 'regular',
            'cbd' => '0', 'theoretical_yield' => 0, 'notes' => "One\nTwo",
        ]);
        $other = Strain::create(['name' => 'Other']);
        foreach ([[$visible, $strain], [$private, $strain], [$visible, $other]] as [$site, $record]) {
            app(PlantTracking::class)->createBatch($manager, [
                'request_id' => (string) Str::uuid(), 'planned' => true, 'batch_size' => 1,
                'strain_id' => $record->id, 'location' => ['type' => 'site', 'id' => $site->id],
            ]);
        }

        $this->connect(['permission_grants' => [], 'location_access' => [['type' => 'site', 'id' => $visible->id]]]);
        $rows = $this->panel('serverStrain', $strain->id)->assertOk()
            ->assertJsonFragment(['screen' => 'serverPlantList', 'id' => 'strain:'.$strain->id, 'detail' => '1'])
            ->assertJsonFragment(['label' => 'classification', 'detail' => 'Unclassified'])
            ->assertJsonFragment(['label' => 'seedType', 'badge' => 'trait_regular'])
            ->assertJsonFragment(['label' => 'trait_f1', 'badge' => 'no'])
            ->assertJsonFragment(['label' => 'theoreticalYield', 'detail' => '0.00'])
            ->assertJsonFragment(['label' => 'cbd', 'detail' => '0'])
            ->assertJsonFragment(['label' => 'notes', 'detail' => "One\nTwo"])
            ->assertJsonMissing(['screen' => 'serverEditStrain'])->json('data.rows');
        $link = collect($rows)->firstWhere('screen', 'serverPlantList');
        $this->panel($link['screen'], $link['id'])->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.subject', $strain->name)->assertJsonPath('data.rows.0.detail', $visible->name);

        $this->connect(['permission_grants' => [], 'location_access' => []]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverPlantList']);
    }

    public function test_create_and_edit_validate_traits_without_overwriting_other_data(): void
    {
        $this->connect();
        $this->panel('serverStrains')->assertOk()->assertJsonPath('data.rows.0.screen', 'serverAddStrain');
        $fields = $this->panel('serverAddStrain')->assertOk()->assertJsonPath('data.values.is_f1', 'false')
            ->assertJsonPath('data.values.is_triploid', 'false')->assertJsonPath('data.values.seed_type', '')->json('data.values');
        $this->assertCount(13, $fields);
        $this->assertTrue(array_all($fields, fn ($value) => is_string($value)));
        $draft = [...$fields,
            'name' => 'Test strain', 'classification' => 'hybrid', 'is_triploid' => 'true', 'seed_type' => 'regular',
            'thc' => 'Range', 'cbd' => 'Unknown', 'theoretical_yield' => '102,50', 'lineage' => 'A × B',
            'aroma' => 'Fruit', 'reported_effects' => 'Description', 'source_url' => 'https://example.test/entry', 'notes' => "One\nTwo",
        ];
        foreach (['name' => '', 'seed_type' => 'invalid', 'is_f1' => '1', 'classification' => 'other',
            'theoretical_yield' => '1.234', 'source_url' => 'file:///path', 'is_archived' => 'true'] as $key => $value) {
            $this->panel('serverAddStrain', values: [...$draft, $key => $value])->assertUnprocessable();
        }
        $this->panel('serverAddStrain', values: $draft)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverAddStrain', values: $draft)->assertUnprocessable();
        $strain = Strain::sole();
        $strain->update(['genetics' => 'Source description', 'duration_overrides' => ['growth' => 28]]);
        $id = $this->link('serverStrain', $strain, 'serverEditStrain');
        $draft['theoretical_yield'] = '102.50';
        $this->panel('serverEditStrain', $id)->assertOk()->assertJsonPath('data.values', $draft);
        $this->panel('serverEditStrain', $id, ['name' => 'Missing other fields'])->assertUnprocessable();
        $this->panel('serverEditStrain', $id, [...$draft, 'is_f1' => 'true', 'notes' => '', 'seed_type' => 'auto'])->assertOk();
        $this->panel('serverEditStrain', $id, $draft)->assertConflict();
        $strain->refresh();
        $this->assertTrue($strain->is_f1 && $strain->is_triploid);
        $this->assertNull($strain->notes);
        $this->assertSame('Source description', $strain->genetics);
        $this->assertSame(['growth' => 28], $strain->duration_overrides);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonFragment(['label' => 'seedType', 'badge' => 'trait_auto']);
    }

    public function test_batch_search_paginates_and_accepts_up_to_one_hundred_selections_only_for_managers(): void
    {
        $this->connect();
        foreach (range(1, 101) as $index) {
            Strain::create(['name' => sprintf('Series %% %03d', $index)]);
        }
        Strain::create(['name' => 'Series other']);
        $this->panel('serverStrains')->assertOk()->assertJsonFragment(['screen' => 'serverStrainBatch']);
        $this->panel('serverStrains', page: 2)->assertOk()->assertJsonMissing(['screen' => 'serverStrainBatch']);
        $data = $this->panel('serverStrainBatch', search: 'SERIES %')->assertOk()
            ->assertJsonPath('data.searchable', true)->assertJsonPath('data.hasNext', true)
            ->assertJsonPath('data.rows.0.label', 'serverStrainSelectionPage')
            ->assertJsonCount(100, 'data.subjects')->assertJsonCount(111, 'data.values')->json('data');
        $this->assertSame(array_fill_keys(array_keys($data['subjects']), 'false'), array_intersect_key($data['values'], $data['subjects']));
        $this->assertSame(['' => 11], array_count_values(array_diff_key($data['values'], $data['subjects'])));
        $last = $this->panel('serverStrainBatch', search: 'Series %', page: 2)->assertOk()
            ->assertJsonPath('data.hasNext', false)->assertJsonCount(1, 'data.subjects')->json('data.subjects');
        $this->assertSame(['Series % 101'], array_values($last));
        $this->panel('serverStrainBatch', search: 'Unknown')->assertOk()->assertJsonMissingPath('data.values');
        $values = [...$data['values'], ...array_fill_keys(array_keys($data['subjects']), 'true'), 'is_f1' => 'true'];
        $this->panel('serverStrainBatch', values: [...$values, array_key_first($last) => 'true'])->assertUnprocessable();
        $this->panel('serverStrainBatch', values: $values)->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame(100, Strain::where('is_f1', true)->where('version', 2)->count());

        $this->connect(['permission_grants' => []]);
        $this->panel('serverStrains')->assertOk()->assertJsonMissing(['screen' => 'serverStrainBatch']);
        $this->panel('serverStrainBatch')->assertForbidden();
        $this->panel('serverStrainBatch', values: $values)->assertForbidden();
    }

    public function test_batch_changes_only_selected_traits_and_rejects_stale_or_missing_records_atomically(): void
    {
        $this->connect();
        $first = Strain::create(['name' => 'First', 'is_archived' => true, 'classification' => 'hybrid',
            'seed_type' => 'auto', 'is_f1' => true, 'lineage' => 'Parents', 'notes' => 'Keep']);
        $second = Strain::create(['name' => 'Second', 'is_triploid' => true, 'cbd' => '0', 'theoretical_yield' => '12.50']);
        $other = Strain::create(['name' => 'Other']);
        $values = $this->panel('serverStrainBatch')->assertOk()->json('data.values');
        $draft = [...$values, 'strain_'.$first->id.'_1' => 'true', 'strain_'.$second->id.'_1' => 'true',
            'classification' => 'clear', 'seed_type' => 'clear', 'is_f1' => 'false', 'is_triploid' => 'true',
            'cbd' => ' 0 ', 'theoretical_yield' => '12,50', 'lineage' => '  '];
        $this->panel('serverStrainBatch', values: [...$draft, 'strain_'.Str::uuid().'_1' => 'true'])->assertConflict();
        $this->assertSame(1, $first->fresh()->version);
        $this->panel('serverStrainBatch', values: $draft)->assertOk();
        $first->refresh();
        $this->assertSame(2, $first->version);
        $this->assertTrue($first->is_archived && $first->is_triploid && ! $first->is_f1);
        $this->assertNull($first->classification);
        $this->assertNull($first->seed_type);
        $this->assertSame('Parents', $first->lineage);
        $this->assertSame('Keep', $first->notes);
        $this->assertSame('12.50', $first->theoretical_yield);
        $this->assertSame('0', $first->cbd);
        $this->assertSame(1, $second->fresh()->version);
        $this->assertFalse($other->fresh()->is_triploid);
        $this->panel('serverStrainBatch', values: [...$draft, 'aroma' => 'New'])->assertConflict();
        $this->assertNull($second->fresh()->aroma);
    }

    public function test_batch_rejects_invalid_selections_incomplete_forms_and_unexpected_changes(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'First']);
        $key = 'strain_'.$strain->id.'_1';
        $values = $this->panel('serverStrainBatch')->assertOk()->json('data.values');
        $this->panel('serverStrainBatch', $strain->id)->assertUnprocessable();
        $this->panel('serverStrainBatch', values: [...$values, 'cbd' => '0'])->assertUnprocessable();
        $this->panel('serverStrainBatch', values: [...$values, $key => 'true', 'lineage' => '   '])->assertUnprocessable();
        $draft = [...$values, $key => 'true', 'classification' => 'indica'];
        $this->panel('serverStrainBatch', values: array_diff_key($draft, ['aroma' => true]))->assertUnprocessable();
        foreach ([$key => '1', 'strain_'.$strain->id.'_2' => 'false', 'strain_invalid_1' => 'true', 'notes' => 'Extra',
            'classification' => 'invalid', 'seed_type' => 'invalid', 'is_triploid' => '1', 'is_f1' => 'clear',
            'theoretical_yield' => '1.234', 'source_url' => 'file:///path'] as $field => $value) {
            $this->panel('serverStrainBatch', values: [...$draft, $field => $value])->assertUnprocessable();
        }
        $this->assertSame(1, $strain->fresh()->version);
    }

    public function test_archive_and_restore_require_an_explicit_confirmation_and_the_current_version(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'Trial']);
        $this->panel('serverStrain', (string) Str::uuid())->assertNotFound();
        $id = $this->link('serverStrain', $strain, 'serverArchiveStrain');
        $this->panel('serverArchiveStrain', $id)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverArchiveStrain', $id, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverRestoreStrain', $id, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverArchiveStrain', $id, ['confirm' => 'true'])->assertOk();
        $this->assertTrue($strain->fresh()->is_archived);
        $this->panel('serverRestoreStrain', $id, ['confirm' => 'true'])->assertConflict();
        $restore = $this->link('serverStrain', $strain, 'serverRestoreStrain');
        $this->panel('serverRestoreStrain', $restore, ['confirm' => 'true'])->assertOk();
        $this->assertFalse($strain->fresh()->is_archived);
    }

    public function test_one_stage_can_override_and_reinherit_without_changing_other_durations(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'Trial', 'duration_overrides' => ['growth' => 28]]);
        $settings = LifecycleSetting::findOrFail(1);
        $stages = $settings->stages;
        array_splice($stages, 2, 0, [[...$stages[1], 'id' => 'custom', 'name' => 'Custom stage']]);
        $settings->update(['stages' => $stages]);
        $this->panel('serverStrainDurations', $strain->id)->assertOk()
            ->assertJsonPath('data.rows.1.name', 'Custom stage')->assertJsonPath('data.rows.1.badge', 'serverUnlimited');
        $custom = $this->link('serverStrainDurations', $strain, 'Custom stage', 'name');
        $stale = $this->link('serverStrainDurations', $strain, 'flushDays', 'label');
        $this->panel('serverStrainDuration', $custom, ['days' => '0'])->assertUnprocessable();
        $this->panel('serverStrainDuration', $custom, ['days' => '15'])->assertOk();
        $this->panel('serverStrainDuration', $stale, ['days' => '0'])->assertConflict();
        $flush = $this->link('serverStrainDurations', $strain, 'flushDays', 'label');
        $this->panel('serverStrainDuration', $flush)->assertOk()->assertJsonPath('data.values.days', '');
        $this->panel('serverStrainDuration', $flush, ['days' => '0'])->assertOk();
        $this->assertSame(['custom' => 15, 'growth' => 28, 'flush' => 0], $strain->fresh()->duration_overrides);
        $growth = $this->link('serverStrainDurations', $strain, 'growth', 'label');
        $this->panel('serverStrainDuration', $growth)->assertOk()->assertJsonPath('data.values.days', '28');
        $this->panel('serverStrainDuration', $growth, ['days' => ''])->assertOk();
        $this->assertSame(['custom' => 15, 'flush' => 0], $strain->fresh()->duration_overrides);
        $this->panel('serverStrainDurations', $strain->id)->assertOk()
            ->assertJsonFragment(['label' => 'growth', 'detail' => '21', 'badge' => 'inheritedDays']);
        $id = $this->link('serverStrainDurations', $strain, 'growth', 'label');
        $settings->increment('version');
        $this->panel('serverStrainDuration', $id, ['days' => '14'])->assertConflict();
        $this->assertSame(['custom' => 15, 'flush' => 0], $strain->fresh()->duration_overrides);
    }
}
