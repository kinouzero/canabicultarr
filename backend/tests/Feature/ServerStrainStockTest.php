<?php

namespace Tests\Feature;

use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerStrainStockTest extends TestCase
{
    use RefreshDatabase;

    private function connect(array $attributes = []): void
    {
        $actor = User::factory()->create(['permission_grants' => ['strains.manage'], ...$attributes]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);
    }

    private function panel(string $screen, string $id, ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function seeds(string $name, array $attributes = []): InventoryItem
    {
        return InventoryItem::create(['name' => $name, 'type' => 'seeds', 'unit' => 'piece', ...$attributes]);
    }

    public function test_both_links_require_confirmation_and_leave_the_catalog_item_and_quantities_intact(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'Trial']);
        $stock = $this->seeds('Seeds', ['sku' => 'S1']);
        $rows = $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverUnlinkSeedStock'])->json('data.rows');
        $picker = collect($rows)->firstWhere('screen', 'serverSeedStocks')['id'];
        $id = $this->panel('serverSeedStocks', $picker)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.detail', '0')->assertJsonPath('data.rows.0.screen', 'serverLinkSeedStock')->json('data.rows.0.id');
        $this->panel('serverLinkSeedStock', $id)->assertOk()->assertJsonPath('data.values.confirm', 'false')
            ->assertJsonPath('data.subject', 'Trial · Seeds · S1');
        $this->panel('serverLinkSeedStock', $id, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverLinkSeedStock', $id, ['confirm' => 'true', 'quantity' => '1'])->assertUnprocessable();
        $this->assertNull($strain->fresh()->seed_inventory_item_id);
        $this->panel('serverLinkSeedStock', $id, ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame($stock->id, $strain->fresh()->seed_inventory_item_id);
        $this->panel('serverLinkSeedStock', $id, ['confirm' => 'true'])->assertConflict();

        $rows = $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverSeedStocks'])->json('data.rows');
        $unlink = collect($rows)->firstWhere('screen', 'serverUnlinkSeedStock')['id'];
        $this->panel('serverUnlinkSeedStock', $unlink)->assertOk()->assertJsonPath('data.values.confirm', 'false')
            ->assertJsonPath('data.subject', 'Trial · Seeds · S1');
        $this->panel('serverUnlinkSeedStock', $unlink, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverUnlinkSeedStock', $unlink, ['confirm' => 'true'])->assertOk();
        $this->assertNull($strain->fresh()->seed_inventory_item_id);
        $this->assertSame(3, $strain->fresh()->version);
        $this->assertSame(1, $stock->fresh()->version);
        $this->assertDatabaseCount('inventory_movements', 0);
    }

    public function test_search_is_literal_and_pagination_filters_archived_invalid_and_already_linked_items(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'Trial']);
        $picker = $strain->id.':1';
        foreach (range(1, 21) as $index) {
            $this->seeds(sprintf('Entry %%_ %02d', $index));
        }
        $this->seeds('Entry 10');
        $taken = $this->seeds('Entry %_ taken');
        Strain::create(['name' => 'Other', 'seed_inventory_item_id' => $taken->id]);
        foreach (['is_archived' => true, 'unit' => 'ml', 'type' => 'other'] as $field => $value) {
            $invalid = $this->seeds('Entry %_ '.$field, [$field => $value]);
            $this->panel('serverLinkSeedStock', $picker.':'.$invalid->id.':1', ['confirm' => 'true'])->assertUnprocessable();
        }
        $this->panel('serverSeedStocks', $picker, search: 'ENTRY %_')->assertOk()->assertJsonCount(20, 'data.rows')
            ->assertJsonPath('data.hasNext', true)->assertJsonPath('data.searchable', true);
        $this->panel('serverSeedStocks', $picker, search: 'ENTRY %_', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.hasNext', false);
        $this->panel('serverLinkSeedStock', $picker.':'.$taken->id.':1', ['confirm' => 'true'])->assertConflict();
        $this->panel('serverSeedStocks', $picker, ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverSeedStocks', $strain->id)->assertUnprocessable();
        $this->assertNull($strain->fresh()->seed_inventory_item_id);
    }

    public function test_readers_and_restricted_managers_cannot_disclose_or_change_hidden_seed_links(): void
    {
        $strain = Strain::create(['name' => 'Trial']);
        $visible = StorageLocation::create(['name' => 'Visible']);
        $hidden = StorageLocation::create(['name' => 'Hidden']);
        $stock = $this->seeds('Shared');
        $stock->total_units = 11000;
        $stock->save();
        $private = $this->seeds('Private');
        foreach ([[$stock, $visible, 3000], [$stock, $hidden, 8000], [$private, $hidden, 5000]] as [$item, $place, $quantity]) {
            InventoryBalance::create(['inventory_item_id' => $item->id, 'storage_location_id' => $place->id, 'quantity_units' => $quantity]);
        }
        $picker = $strain->id.':1';
        $link = $picker.':'.$stock->id.':1';
        $this->connect(['permission_grants' => ['inventory.manage']]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverSeedStocks']);
        $this->panel('serverSeedStocks', $picker)->assertForbidden();
        $this->panel('serverLinkSeedStock', $link, ['confirm' => 'true'])->assertForbidden();

        $this->connect(['inventory_location_access' => []]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverSeedStocks']);
        $this->panel('serverSeedStocks', $picker)->assertForbidden();

        $this->connect(['inventory_location_access' => [$visible->id]]);
        $this->panel('serverSeedStocks', $picker)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $link)->assertJsonPath('data.rows.0.detail', '3');
        $this->panel('serverLinkSeedStock', $picker.':'.$private->id.':1', ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverLinkSeedStock', $link, ['confirm' => 'true'])->assertOk();
        $unlink = $strain->id.':2:'.$stock->id.':1';
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonFragment(['screen' => 'serverUnlinkSeedStock', 'id' => $unlink]);
        $this->panel('serverUnlinkSeedStock', $unlink)->assertOk();

        $this->connect(['inventory_location_access' => [StorageLocation::create(['name' => 'Elsewhere'])->id]]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverUnlinkSeedStock'])
            ->assertJsonMissing(['label' => 'stockForStrain']);
        $this->panel('serverUnlinkSeedStock', $unlink, ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverUnlinkSeedStock', $strain->id.':2:'.$private->id.':1')->assertNotFound();
        $this->assertSame($stock->id, $strain->fresh()->seed_inventory_item_id);
        $this->assertSame(11000, $stock->fresh()->total_units);
        $this->assertDatabaseCount('inventory_movements', 0);
    }

    public function test_confirming_an_outdated_choice_cannot_overwrite_a_link_or_use_a_changed_stock(): void
    {
        $this->connect();
        $strain = Strain::create(['name' => 'Trial']);
        $stock = $this->seeds('First');
        $other = $this->seeds('Other');
        $id = $strain->id.':1:'.$stock->id.':1';
        $this->panel('serverLinkSeedStock', $id)->assertOk();
        $stock->increment('version');
        $this->panel('serverLinkSeedStock', $id, ['confirm' => 'true'])->assertConflict();
        $strain->update(['seed_inventory_item_id' => $other->id]);
        $this->panel('serverLinkSeedStock', $strain->id.':1:'.$stock->id.':2', ['confirm' => 'true'])->assertConflict();
        $this->panel('serverUnlinkSeedStock', $strain->id.':1:'.$stock->id.':2', ['confirm' => 'true'])->assertConflict();
        $other->increment('version', 1, ['is_archived' => true]);
        $this->panel('serverUnlinkSeedStock', $strain->id.':1:'.$other->id.':1', ['confirm' => 'true'])->assertConflict();
        $this->assertSame($other->id, $strain->fresh()->seed_inventory_item_id);
        $this->panel('serverUnlinkSeedStock', $strain->id.':1:'.$other->id.':2', ['confirm' => 'true'])->assertOk();
        $this->assertNull($strain->fresh()->seed_inventory_item_id);
    }
}
