<?php

namespace Tests\Feature;

use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\Inventory;
use App\Services\NativeDeviceSessions;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerInventoryTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private function connect(array $attributes = []): User
    {
        Http::preventStrayRequests();
        $actor = User::factory()->create($attributes + ['permission_grants' => ['inventory.manage']]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function target(string $screen, string $id, string $next, string $search = '', ?string $label = null): string
    {
        $rows = $this->panel($screen, $id, search: $search)->assertOk()->json('data.rows');
        $row = collect($rows)->first(fn ($row) => ($row['screen'] ?? null) === $next && ($label === null || ($row['label'] ?? null) === $label));
        $this->assertNotNull($row, "Missing $next in $screen.");

        return $row['id'];
    }

    public function test_catalog_setup_search_thresholds_and_stale_edits(): void
    {
        $this->connect();
        $this->panel('serverHome', '')->assertOk()->assertJsonFragment(['screen' => 'serverInventory']);
        $this->panel('serverInventory', '')->assertOk()->assertJsonFragment(['screen' => 'serverStorage'])
            ->assertJsonFragment(['screen' => 'serverInventoryAnalysis', 'id' => '30']);
        $this->panel('serverItems', '')->assertOk()->assertJsonFragment(['screen' => 'serverAddItem']);
        $values = $this->panel('serverAddItem', '')->assertOk()->json('data.values');
        $values = ['name' => 'Nutrients', 'sku' => 'C_5%', 'type' => 'fertilizer', 'unit' => 'ml', 'decimal_places' => '2',
            'default_dose_per_liter' => '3,25', 'threshold' => '1,5'] + $values;

        $this->panel('serverAddItem', '', ['type' => 'seeds'] + $values)->assertUnprocessable();
        $this->panel('serverAddItem', '', ['capacity_liters' => '1'] + $values)->assertUnprocessable();
        $this->panel('serverAddItem', '', ['total_units' => '120'] + $values)->assertUnprocessable();
        $this->panel('serverAddItem', '', $values)->assertOk()->assertJsonPath('data.saved', true);
        $item = InventoryItem::sole();
        $this->assertSame(1500, $item->threshold_units);
        $this->assertSame('3.250', $item->default_dose_per_liter);
        $this->panel('serverAddItem', '', $values)->assertConflict();
        InventoryItem::create(['name' => 'Cx5', 'unit' => 'g']);
        $this->panel('serverItems', '', search: 'c_5%')->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonFragment(['name' => 'Nutrients', 'warning' => true, 'detail' => 'C_5% · 0.00 mL']);
        $this->panel('serverLowStock', '')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['screen' => 'serverItem', 'id' => $item->id]);
        $edit = $this->target('serverItem', $item->id, 'serverEditItem');
        $form = $this->panel('serverEditItem', $edit)->assertOk()->assertJsonPath('data.values.threshold', '1.500')->json('data.values');
        $this->panel('serverEditItem', $edit, ['threshold' => '', 'is_archived' => 'true'] + $form)->assertOk();
        $this->panel('serverEditItem', $edit, $form)->assertConflict();
        $this->assertNull($item->refresh()->threshold_units);
        $this->assertTrue($item->is_archived);
        $this->panel('serverLowStock', '')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonMissing(['screen' => 'serverChooseStockLocation']);
    }

    public function test_movement_picker_preserves_retry_identity_and_history_and_allows_counting_to_zero(): void
    {
        $this->connect();
        $item = InventoryItem::create(['name' => 'Bulk', 'unit' => 'kg', 'decimal_places' => 2]);
        $from = StorageLocation::create(['name' => 'Bin_5%']);
        $to = StorageLocation::create(['name' => 'BinX5']);
        StorageLocation::create(['name' => 'Back room', 'is_archived' => true]);
        $picker = $this->target('serverItem', $item->id, 'serverChooseStockLocation', label: 'serverReceiveStock');
        $this->panel('serverChooseStockLocation', $picker, search: 'bin_5%')->assertOk()->assertJsonCount(2, 'data.rows');
        $receipt = $this->target('serverChooseStockLocation', $picker, 'serverReceiveStock', 'bin_5%');
        $this->panel('serverReceiveStock', $receipt)->assertOk()->assertJsonPath('data.values.quantity', '')
            ->assertJsonFragment(['label' => 'serverStockTo', 'name' => $from->name]);
        $deposit = ['quantity' => '10,25', 'reason' => ''];
        $this->panel('serverReceiveStock', $receipt, $deposit)->assertOk();
        $this->panel('serverReceiveStock', $receipt, $deposit)->assertOk();
        $this->panel('serverReceiveStock', $receipt, ['quantity' => '11'] + $deposit)->assertConflict();
        $this->panel('serverReceiveStock', Str::beforeLast($receipt, ':').':'.Str::uuid(), $deposit)->assertConflict();
        $this->assertSame(10250, $item->refresh()->total_units);
        $this->assertSame(1, InventoryMovement::count());
        $this->panel('serverChooseStockLocation', $picker)->assertConflict();
        $picker = $this->target('serverItem', $item->id, 'serverChooseStockLocation', label: 'serverTransferStock');
        $destination = $this->target('serverChooseStockLocation', $picker, 'serverChooseStockLocation');
        $this->panel('serverChooseStockLocation', $destination)->assertOk()->assertJsonCount(3, 'data.rows')
            ->assertJsonMissing(['name' => 'Back room']);
        $transfer = $this->target('serverChooseStockLocation', $destination, 'serverTransferStock');
        $this->panel('serverTransferStock', $transfer)->assertOk()->assertJsonFragment(['label' => 'serverStockTo', 'name' => $to->name]);
        $this->panel('serverTransferStock', str_replace($to->id, $from->id, $transfer))->assertUnprocessable();
        $this->panel('serverTransferStock', $transfer, ['quantity' => '11', 'reason' => ''])->assertConflict();
        $this->panel('serverTransferStock', $transfer, ['quantity' => '3.125', 'reason' => 'Restock'])->assertOk();
        $this->assertSame(10250, $item->refresh()->total_units);
        $this->panel('serverStockBalances', $item->id)->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonFragment(['name' => $to->name, 'detail' => '3.125 kg']);
        $movement = $this->target('serverStockMovements', $item->id, 'serverStockMovement');
        $this->panel('serverStockMovement', $movement)->assertOk()->assertJsonFragment(['label' => 'serverStockReason', 'detail' => 'Restock'])
            ->assertJsonFragment(['name' => $from->name, 'detail' => '10.25 kg → 7.125 kg'])
            ->assertJsonFragment(['label' => 'serverStockTotalAfter', 'detail' => '10.25 kg']);

        $picker = $this->target('serverItem', $item->id, 'serverChooseStockLocation', label: 'serverIssueStock');
        $issue = $this->target('serverChooseStockLocation', $picker, 'serverIssueStock', $from->name);
        $this->panel('serverIssueStock', $issue, ['quantity' => '0', 'reason' => ''])->assertUnprocessable();
        $this->panel('serverIssueStock', $issue, ['quantity' => '1.25', 'reason' => ''])->assertOk();
        $picker = $this->target('serverItem', $item->id, 'serverChooseStockLocation', label: 'serverCountStock');
        $count = $this->target('serverChooseStockLocation', $picker, 'serverCountStock', $to->name);
        $this->panel('serverCountStock', $count, ['quantity' => '0', 'reason' => ''])->assertOk();
        $this->assertSame(5875, $item->refresh()->total_units);
    }

    public function test_item_navigation_respects_storage_visibility_and_supports_the_first_count(): void
    {
        $this->connect();
        $item = InventoryItem::create(['name' => 'Seed packet', 'type' => 'seeds', 'unit' => 'piece', 'decimal_places' => 0]);
        $strain = Strain::create(['name' => 'Sample', 'seed_inventory_item_id' => $item->id]);
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonFragment(['screen' => 'serverAddStorage'])
            ->assertJsonFragment(['screen' => 'serverStrain', 'id' => $strain->id]);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonFragment(['screen' => 'serverItem', 'id' => $item->id]);
        $this->panel('serverAddStorage', '', ['name' => 'Fridge', 'description' => '', 'is_archived' => 'false'])->assertOk();
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonMissing(['screen' => 'serverAddStorage']);
        $count = $this->target('serverChooseStockLocation', $item->id.':1:count', 'serverCountStock');
        $this->panel('serverCountStock', $count, ['quantity' => '4.5', 'reason' => ''])->assertUnprocessable();
        $this->panel('serverCountStock', $count, ['quantity' => '5', 'reason' => ''])->assertOk();
        $recount = $this->target('serverStockBalances', $item->id, 'serverCountStock');
        $this->panel('serverCountStock', $recount)->assertOk()->assertJsonFragment(['name' => 'Fridge', 'detail' => '5']);
        $this->connect(['inventory_location_access' => []]);
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonMissing(['screen' => 'serverStrain'])
            ->assertJsonMissing(['screen' => 'serverAddStorage']);
        $this->panel('serverStrain', $strain->id)->assertOk()->assertJsonMissing(['screen' => 'serverItem']);
        $this->panel('serverCountStock', $recount, ['quantity' => '4', 'reason' => ''])->assertNotFound();
        $this->assertSame(5000, $item->refresh()->total_units);
    }

    public function test_limited_storage_access_filters_balances_history_analysis_and_writes(): void
    {
        $manager = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $inventory = app(Inventory::class);
        $item = $inventory->save($manager, ['name' => 'Pots', 'unit' => 'piece', 'type' => 'container', 'capacity_liters' => '2', 'threshold' => '50']);
        $open = StorageLocation::create(['name' => 'Visible']);
        $closed = StorageLocation::create(['name' => 'Confidential']);
        $record = fn ($kind, $amount, $source, $destination) => $inventory->record($manager, $item, [
            'kind' => $kind, 'quantity' => $amount, 'source' => $source ? ['id' => $source->id] : null,
            'destination' => $destination ? ['id' => $destination->id] : null, 'request_id' => (string) Str::uuid(), 'version' => $item->refresh()->version,
        ]);
        $deposit = $record('receipt', '18', null, $open);
        $record('receipt', '20', null, $closed);
        $transfer = $record('transfer', '1', $open, $closed);
        $record('issue', '9', $closed, null);
        $old = $record('issue', '3', $open, null);
        $old->update(['recorded_at' => now()->subDay()]);
        $record('issue', '1', $open, null);
        $this->connect(['inventory_location_access' => [$open->id]]);
        $this->panel('serverInventory', '')->assertOk()->assertJsonMissing(['screen' => 'serverLowStock']);
        $this->panel('serverLowStock', '')->assertForbidden();
        $this->panel('serverAddItem', '')->assertForbidden();
        $key = $item->id.':'.$item->refresh()->version;
        $this->panel('serverEditItem', $key)->assertForbidden();
        $this->panel('serverItems', '')->assertOk()->assertJsonFragment(['detail' => '13'])->assertJsonMissing(['screen' => 'serverAddItem']);
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonMissing(['label' => 'serverStockThreshold'])
            ->assertJsonMissing(['label' => 'serverTransferStock'])->assertJsonMissing(['screen' => 'serverEditItem']);
        $this->panel('serverStockBalances', $item->id)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonMissing(['name' => $closed->name]);
        $this->panel('serverStockMovements', $item->id)->assertOk()->assertJsonCount(3, 'data.rows');
        $this->panel('serverStockMovement', $transfer->id)->assertNotFound();
        $this->panel('serverStockMovement', $deposit->id)->assertOk()->assertJsonMissing(['label' => 'serverStockTotalAfter']);
        $this->panel('serverChooseStockLocation', $key.':receipt')->assertOk()->assertJsonMissing(['name' => $closed->name]);
        $illegal = $key.':'.$closed->id.':'.Str::uuid();
        $this->panel('serverReceiveStock', $illegal)->assertNotFound();
        $this->panel('serverReceiveStock', $illegal, ['quantity' => '2', 'reason' => ''])->assertNotFound();
        $this->panel('serverInventoryAnalysis', '30')->assertOk()->assertJsonMissing(['screen' => 'serverLowStock'])
            ->assertJsonFragment(['label' => 'serverStockConsumed', 'detail' => '4'])->assertJsonFragment(['label' => 'serverStockDaysLeft', 'detail' => '97']);
        $this->panel('serverInventoryAnalysis', '31')->assertUnprocessable();
        $this->panel('serverIssueStock', $key.':'.$open->id.':'.Str::uuid(), ['quantity' => '2', 'reason' => ''])->assertOk();
    }

    public function test_read_only_actor_cannot_use_forged_action_ids(): void
    {
        $this->connect(['permission_grants' => []]);
        $item = InventoryItem::create(['name' => 'Seeds', 'type' => 'seeds', 'unit' => 'piece']);
        $place = StorageLocation::create(['name' => 'Fridge']);
        $this->panel('serverItem', $item->id)->assertOk()->assertJsonMissing(['screen' => 'serverEditItem'])
            ->assertJsonMissing(['screen' => 'serverChooseStockLocation']);
        $this->panel('serverAddItem', '')->assertForbidden();
        $this->panel('serverChooseStockLocation', $item->id.':1:receipt')->assertForbidden();
        $this->panel('serverCountStock', $item->id.':1:'.$place->id.':'.Str::uuid(), ['quantity' => '3', 'reason' => ''])->assertForbidden();
        $this->assertSame(0, InventoryMovement::count());
    }
}
