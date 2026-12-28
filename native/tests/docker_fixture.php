<?php

use App\Models\Asset;
use App\Models\Document;
use App\Models\HomeAssistantLink;
use App\Models\InventoryItem;
use App\Models\InventoryMovement;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\Plant;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\AlertEvaluator;
use App\Services\AssetContexts;
use App\Services\AssetLocations;
use App\Services\EventJournal;
use App\Services\Inventory;
use App\Services\MonitoringAlerts;
use App\Services\PlantTracking;
use App\Services\SensorAdministration;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Contracts\Console\Kernel;
use Illuminate\Support\Str;

require 'vendor/autoload.php';
$app = require 'bootstrap/app.php';
$app->make(Kernel::class)->bootstrap();

if (! $app->environment('testing') || config('database.default') !== 'pgsql'
    || config('database.connections.pgsql.host') !== '127.0.0.1'
    || config('database.connections.pgsql.database') !== 'native_acceptance') {
    throw new RuntimeException('An isolated acceptance database is required.');
}

if ($argv[1] === 'seed-stock') {
    // Check offline replay before the two additional workspace movements.
    if (InventoryItem::where('name', 'Sample')->sole()->total_units !== 105000 || InventoryMovement::count() !== 3) {
        throw new RuntimeException('Unexpected balance or duplicate movement after offline replay.');
    }
    StorageLocation::create(['name' => 'Warehouse']);
    app(EventJournal::class)->save(User::where('email', 'native@example.test')->sole(), [
        'title' => 'Room check', 'body' => 'Inspect the door', 'category' => 'incident',
        'severity' => 'critical', 'occurred_at' => now()->toISOString(),
        'subject' => ['type' => 'site', 'id' => Site::where('name', 'Remote')->sole()->id],
    ]);
    // Add a zero-balance item after the one-item offline replay scenario.
    InventoryItem::create(['name' => 'Seed packet', 'type' => 'seeds', 'unit' => 'piece', 'decimal_places' => 0]);

    exit;
}

$withPhoto = ($argv[2] ?? null) === 'photo';
if ($argv[1] === 'check') {
    if (InventoryItem::count() !== ($withPhoto ? 2 : 1)
        || InventoryItem::where('name', 'Sample')->sole()->total_units !== ($withPhoto ? 104000 : 105000)
        || InventoryMovement::count() !== ($withPhoto ? 5 : 3)) {
        throw new RuntimeException('Unexpected balance or duplicate movement.');
    }

    if ($withPhoto) {
        $plant = Plant::sole();
        $event = $plant->events()->where('kind', 'maintained')->sole();
        $document = Document::where('title', 'Revised attachment')->sole();
        $strain = Strain::where('name', 'Alternative')->sole();
        if (Document::count() !== 3 || $strain->photos()->count() !== 2
            || ! $plant->photo_document_id || $plant->photoDocument->zone_id === null
            || $plant->strain->photos()->count() !== 1
            || ! $strain->photos()->whereKey($document->id)->exists() || $strain->seed_inventory_item_id !== null
            || InventoryItem::where('type', 'seeds')->sole()->total_units !== 0) {
            throw new RuntimeException('Unexpected strain link or stock change.');
        }
        if (! $event->documents()->sole()->is($document) || $document->site_id !== $plant->site_id) {
            throw new RuntimeException('Unexpected maintenance attachment.');
        }
    }

    exit;
}

if ($argv[1] !== 'seed' || User::exists()) {
    throw new RuntimeException('An empty database is required.');
}

$password = Str::random(40);
$user = new User(['name' => 'Acceptance', 'email' => 'native@example.test', 'password' => $password]);
$user->permission_role_ids = [AccessProfileSeeder::defaultProfile('administrator')->id];
$user->email_verified_at = now();
$user->save();
$site = Site::create(['name' => 'Remote']);
if ($withPhoto) {
    $site->rooms()->create(['name' => 'Room'])->zones()->create(['name' => 'Zone']);
    Strain::create(['name' => 'Alternative', 'is_f1' => true]);
    $tracking = app(PlantTracking::class);
    $plant = $tracking->create($user, [
        'strain_id' => Strain::create(['name' => 'Sample'])->id,
        'location' => ['type' => 'site', 'id' => $site->id],
        'request_id' => (string) Str::uuid(),
    ]);
    $tracking->action($user, $plant, [
        'action' => 'plant', 'version' => $plant->version, 'request_id' => (string) Str::uuid(),
    ]);
    $plant->refresh()->forceFill(['phase_due_at' => now()->subMinute()])->save();
}

if ($withPhoto || ($argv[2] ?? null) === 'monitoring') {
    // Keep monitoring local to the isolated database. No integration credentials or controller are needed.
    $asset = Asset::create(['name' => 'Sample device', 'category' => 'light']);
    $asset->forceFill(['power_control' => [
        'mode' => 'auto', 'on_at' => '12:00', 'off_at' => '18:00', 'timezone' => 'UTC',
        'entity' => 'light.test', 'provider' => 'home_assistant',
    ]])->save();
    app(AssetLocations::class)->replace($asset, [['site_id' => $site->id, 'room_id' => null, 'zone_id' => null]]);
    app(AssetContexts::class)->capture($asset->id);
    $type = MeasurementType::create(['name' => 'Sample type', 'code' => 'example', 'unit' => '°C']);
    $sensor = app(SensorAdministration::class)->save($user, [
        'device_id' => $asset->id, 'name' => 'Example channel', 'channel_key' => 'test',
        'measurement_type_id' => $type->id,
    ]);
    $reference = app(SensorAdministration::class)->save($user, [
        'device_id' => $asset->id, 'name' => 'Reference channel', 'channel_key' => 'reference',
        'measurement_type_id' => $type->id,
    ]);
    $rule = app(MonitoringAlerts::class)->save($user, [
        'name' => 'Threshold', 'kind' => 'threshold', 'sensor_id' => $sensor->id,
        'severity' => 'critical', 'maximum' => '20', 'max_age_seconds' => 300,
    ]);
    app(MonitoringAlerts::class)->save($user, [
        'name' => 'Missing sample', 'kind' => 'missing', 'sensor_id' => $sensor->id,
        'severity' => 'warning', 'delay_seconds' => 600,
    ]);
    // Match the same UTC time slot in the three previous periods. Only one reading is in the last day.
    $instant = now('UTC');
    foreach ([$sensor, $reference] as $channel) {
        $link = HomeAssistantLink::create(['sensor_id' => $channel->id, 'instance_key' => hash('sha256', 'fixture'),
            'entity_id' => 'sensor.'.$channel->channel_key]);
        $samples = $channel->is($sensor) ? [0 => '26', 1 => '24', 7 => '22', 30 => '20'] : [0 => '18'];
        foreach ($samples as $days => $value) {
            $time = $instant->copy()->subDays($days);
            Measurement::create([
                'sensor_id' => $channel->id, 'home_assistant_link_id' => $link->id, 'quality' => 'good',
                'value' => $value, 'unit' => '°C', 'observed_at' => $time, 'received_at' => $time,
                'location_snapshot' => ['type' => 'site', 'site' => ['id' => $site->id]],
            ]);
        }
    }
    app(AlertEvaluator::class)->evaluate($rule);
}
$storage = StorageLocation::create(['name' => 'Shelf']);
$item = InventoryItem::create(['name' => 'Sample', 'unit' => 'g', 'decimal_places' => 3]);
app(Inventory::class)->record($user, $item, [
    'kind' => 'receipt',
    'quantity' => '100',
    'version' => 1,
    'request_id' => (string) Str::uuid(),
    'destination' => ['id' => $storage->id],
]);

echo json_encode(['email' => $user->email, 'password' => $password], JSON_THROW_ON_ERROR);
