<?php

namespace App\Http\Controllers;

use App\Models\User;
use App\Services\Native\ServerAccount;
use App\Services\Native\ServerAdministration;
use App\Services\Native\ServerBluetoothActions;
use App\Services\Native\ServerCatalogs;
use App\Services\Native\ServerChannelEditor;
use App\Services\Native\ServerDashboard;
use App\Services\Native\ServerDeviceCare;
use App\Services\Native\ServerDeviceLocations;
use App\Services\Native\ServerFiles;
use App\Services\Native\ServerHardware;
use App\Services\Native\ServerIntegrations;
use App\Services\Native\ServerInventory;
use App\Services\Native\ServerLocationChannels;
use App\Services\Native\ServerLocations;
use App\Services\Native\ServerMonitoring;
use App\Services\Native\ServerPlantCare;
use App\Services\Native\ServerPlantChannels;
use App\Services\Native\ServerPlantDevices;
use App\Services\Native\ServerPlantHistory;
use App\Services\Native\ServerPlantPots;
use App\Services\Native\ServerPlantRecords;
use App\Services\Native\ServerPlants;
use App\Services\Native\ServerReadingReport;
use App\Services\Native\ServerRecordPhotos;
use App\Services\Native\ServerReminders;
use App\Services\Native\ServerSourceActions;
use App\Services\Native\ServerStageSettings;
use App\Services\Native\ServerStrains;
use App\Services\Native\ServerStrainStock;
use App\Services\Native\WorkspaceReceipts;
use Carbon\CarbonImmutable;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Routing\Middleware\ThrottleRequests;
use Illuminate\Support\Facades\Validator;

final class NativeWorkspaceController
{
    private const MODULES = [
        ServerAccount::class, ServerMonitoring::class, ServerCatalogs::class, ServerAdministration::class,
        ServerSourceActions::class, ServerBluetoothActions::class,
        ServerIntegrations::class, ServerDeviceCare::class, ServerChannelEditor::class, ServerStageSettings::class,
        ServerPlants::class, ServerStrains::class, ServerStrainStock::class, ServerRecordPhotos::class,
        ServerLocations::class, ServerFiles::class, ServerReadingReport::class,
        ServerDeviceLocations::class, ServerPlantDevices::class, ServerPlantChannels::class, ServerLocationChannels::class,
        ServerDashboard::class, ServerHardware::class, ServerInventory::class, ServerPlantCare::class, ServerPlantHistory::class, ServerPlantRecords::class,
        ServerPlantPots::class, ServerReminders::class,
    ];

    public function uploadRecordPhoto(Request $request, ServerRecordPhotos $photos): JsonResponse
    {
        abort_if($request->query->count() || $request->isJson() || $request->request->keys() !== ['id']
            || $request->files->keys() !== ['file'], 422);
        $input = $request->validate([
            'id' => ['required', 'string', 'max:160'],
            'file' => ['bail', 'required', 'file', 'max:2048'],
        ]);
        $photos->upload($request->user(), $request->attributes->get('native_device_id'), $input['id'], $input['file']);

        return response()->json(['data' => ['saved' => true]]);
    }

    public function __invoke(Request $request): JsonResponse
    {
        abort_unless($request->isJson() && ! $request->query->count(), 422);
        abort_if(strlen($request->getContent()) > 65536, 413);
        $input = $request->json()->all();
        abort_if(array_diff(array_keys($input), ['screen', 'id', 'page', 'search', 'save', 'values', 'operationId', 'occurredAt']), 422);
        Validator::make($input, [
            'screen' => ['required', 'string', 'max:64'],
            'id' => ['nullable', 'string', 'max:165', 'regex:/^[a-zA-Z0-9._:-]+$/D'],
            'page' => ['sometimes', 'integer', 'min:1', 'max:10000'],
            'search' => ['nullable', 'string', 'max:160'],
            'save' => ['sometimes', 'boolean:strict'],
            'operationId' => ['sometimes', 'required', 'uuid'],
            'occurredAt' => ['sometimes', 'required', 'integer:strict', 'between:946684800000,253402300799999'],
            'values' => ['sometimes', 'array', match ($input['screen'] ?? '') {
                'serverStrainBatch' => 'max:111',
                'serverMaintainPlant', 'serverRecordStage', 'serverWeighPlant', 'serverWaterPlant', 'serverFertilizePlant' => 'max:22',
                default => 'max:20',
            }],
            'values.*' => ['nullable', 'string', 'max:12000'],
        ])->validate();

        $actor = $request->user();
        $id = $input['id'] ?? '';
        $page = (int) ($input['page'] ?? 1);
        $search = $input['search'] ?? '';
        $save = $input['save'] ?? false;
        $fields = $input['values'] ?? [];
        $operation = $input['operationId'] ?? null;
        $occurredAt = $input['occurredAt'] ?? null;
        abort_if(($operation !== null && ! $save) || ($occurredAt !== null && $operation === null), 422);
        abort_if($save ? (! $fields || $page !== 1 || $search !== '') : $fields !== [], 422);
        // Laravel converts blank text fields to null. A missing key remains distinguishable.
        $values = $save ? array_map(static fn ($value) => $value ?? '', $fields) : null;

        if ($input['screen'] === 'serverHome') {
            abort_if($save || $id !== '' || $search !== '' || $page !== 1, 422);
            $rows = [];
            foreach (self::MODULES as $module) {
                array_push($rows, ...$module::links($actor));
            }

            return response()->json(['data' => ['rows' => $rows]]);
        }

        foreach (self::MODULES as $module) {
            if (in_array($input['screen'], $module::SCREENS, true)) {
                $screen = $input['screen'];
                $time = $occurredAt !== null && in_array($module, [ServerPlantCare::class, ServerPlants::class, ServerPlantRecords::class], true)
                    ? [CarbonImmutable::createFromTimestampMsUTC($occurredAt)->toISOString()] : [];
                $handle = fn (User $user) => app($module)->handle($user, $screen, $id, $page, $search, $values, ...$time);
                $respond = fn () => response()->json(['data' => $operation === null ? $handle($actor)
                    : app(WorkspaceReceipts::class)->write($actor, $request->attributes->get('native_device_id'), $operation, $screen, $id, $values, $occurredAt, $handle)]);
                // Share the web quotas across all devices, in addition to the workspace limit.
                $quota = match (true) {
                    $module === ServerStageSettings::class,
                    in_array($screen, ['serverStage', 'serverLifecycle'], true) => $save ? 'lifecycle-write:' : 'lifecycle-read:',
                    $save && $module === ServerLocations::class => 'locations-write:',
                    $save && $module === ServerFiles::class => 'documents-write:',
                    $save && in_array($module, [ServerStrains::class, ServerStrainStock::class], true) => 'strains-write:',
                    $save && $screen === 'serverSnooze' => 'notifications-inbox-snooze:',
                    $save && in_array($screen, ['serverAddTemplate', 'serverEditTemplate'], true) => 'comment-templates-write:',
                    $save && in_array($screen, ['serverAddCare', 'serverEditCare', 'serverRemoveCare'], true) => 'plants-write:',
                    $save && in_array($screen, ['serverAddMeasurement', 'serverEditMeasurement'], true) => 'sensors-write:',
                    $save && in_array($screen, ['serverAddEvent', 'serverEditEvent'], true) => 'event-types-write:',
                    $save && $screen === 'serverCheckConnection' => 'connection-check:',
                    $save && in_array($screen, ['serverCollectionSettings', 'serverMqttSettings'], true) => 'connection-settings:',
                    $screen === 'serverPreviewRetention' => 'retention-preview:',
                    in_array($screen, ['serverData', 'serverBackups', 'serverInstanceStatus'], true) => 'instance-status:',
                    $screen === 'serverRetention' => 'retention-read:',
                    $screen === 'serverCommandHistory' => 'asset-history:',
                    $screen === 'serverEquipmentDue' => 'maintenance-due:',
                    $module === ServerDeviceCare::class => $save ? 'maintenance-write:' : 'maintenance-read:',
                    $save && $module === ServerChannelEditor::class => 'sensors-write:',
                    $screen === 'serverDiscoverRemote' => $id === 'home_assistant' ? 'ha-discover:' : 'hb-discover:',
                    $screen === 'serverBluetoothResult' => 'ble-operation:',
                    $save && $screen === 'serverScanBluetooth' => 'ble-discover:',
                    $save && $screen === 'serverPairBluetooth' => 'ble-pair:',
                    $save && $screen === 'serverReadBluetooth' => 'ble-read:',
                    $save && $screen === 'serverUnpairBluetooth' => 'ble-unpair:',
                    $save && $screen === 'serverImportRemote' => str_starts_with($id, 'home_assistant:') ? 'ha-import:' : 'hb-import:',
                    $save && $screen === 'serverCollectSource' => str_starts_with($id, 'home_assistant:') ? 'ha-collect:' : 'hb-collect:',
                    $save && $screen === 'serverLinkMqtt' => 'mqtt-write:',
                    $save && in_array($screen, ['serverEditSource', 'serverRemoveSource', 'serverRevokeHttp'], true) => match (explode(':', $id, 2)[0]) {
                        'home_assistant' => 'ha-write:',
                        'homebridge' => 'hb-write:',
                        'http' => 'http-sources-write:',
                        'mqtt' => 'mqtt-write:',
                        'bluetooth' => 'ble-toggle:',
                        default => abort(422),
                    },
                    $save && $screen === 'serverEditAccount' => 'account-profile-write:',
                    $screen === 'serverInstance', str_starts_with($screen, 'serverTheme') => $save ? 'instance-settings-write:' : 'instance-settings-read:',
                    $save && ($module === ServerLocationChannels::class || $screen === 'serverDisplayPreferences') => 'ui-preferences-write:',
                    in_array($screen, ['serverAccount', 'serverDisplayPreferences'], true) => 'ui-preferences-read:',
                    $save && $screen === 'serverSetCover' => str_starts_with($id, 'plant:') ? 'plants-write:' : 'locations-write:',
                    $save && in_array($module, [ServerDeviceLocations::class, ServerHardware::class], true) => 'assets-write:',
                    $screen === 'serverChooseControl',
                    ! $save && in_array($screen, ['serverPowerSettings', 'serverPumpSettings'], true) && substr_count($id, ':') === 3 => 'power-read:',
                    $save && in_array($screen, ['serverAddStorage', 'serverEditStorage'], true) => 'inventory-location-write:',
                    $save && in_array($screen, ['serverAddItem', 'serverEditItem'], true) => 'inventory-write:',
                    $save && $module === ServerInventory::class => 'inventory-move:',
                    $screen === 'serverInventoryAnalysis' => 'inventory-analysis:',
                    str_starts_with($screen, 'serverPlanning') => 'culture-planning:',
                    str_starts_with($screen, 'serverOverview') => 'dashboard-read:',
                    in_array($screen, ['serverDashboardGroup', 'serverDashboardPlants'], true) => 'plant-dashboard:',
                    $save && in_array($module, [ServerPlantDevices::class, ServerPlantChannels::class, ServerPlantCare::class, ServerPlants::class, ServerPlantRecords::class], true) => 'plants-write:',
                    in_array($module, [ServerPlantHistory::class, ServerPlantPots::class], true) => $save ? 'plants-write:' : 'plants-read:',
                    $module === ServerReminders::class => $save ? 'reminders-write:' : 'reminders-read:',
                    $screen === 'serverAbout' => 'application-info:',
                    $module === ServerReadingReport::class => 'sensor-report:',
                    $save && in_array($screen, ['serverAddThreshold', 'serverAddMissing', 'serverEditThreshold', 'serverEditMissing'], true) => 'alert-rules-write:',
                    default => null,
                };

                $limit = match ($quota) {
                    'ble-discover:', 'retention-preview:' => 6,
                    'ble-operation:' => 180,
                    'ble-read:' => 60,
                    'ha-import:', 'hb-import:', 'ha-collect:', 'hb-collect:', 'ble-pair:',
                    'application-info:', 'account-profile-write:' => 10,
                    'connection-check:' => 12,
                    'connection-settings:', 'instance-status:' => 20,
                    'ui-preferences-write:' => 120,
                    'asset-history:', 'maintenance-due:', 'maintenance-read:', 'retention-read:',
                    'ui-preferences-read:', 'lifecycle-read:',
                    'instance-settings-read:', 'inventory-analysis:', 'culture-planning:', 'plant-dashboard:', 'plants-read:', 'reminders-read:' => 60,
                    default => 30,
                };

                return $quota ? app(ThrottleRequests::class)->handle($request, $respond, $limit, 1, $quota) : $respond();
            }
        }
        abort(422);
    }
}
