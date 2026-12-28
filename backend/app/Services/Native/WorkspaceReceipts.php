<?php

namespace App\Services\Native;

use App\Models\User;
use App\Services\LocationAccess;
use App\Services\NativeDeviceSessions;
use Closure;
use Illuminate\Support\Facades\DB;

final class WorkspaceReceipts
{
    // Only atomic record changes. Never replay commands, credentials or external I/O.
    public const SCREENS = [
        'serverEditPlant', 'serverPlantDuration', 'serverChangePot', 'serverChangeStrain', 'serverMovePlant', 'serverPlantBatch',
        'serverMoveBatch', 'serverCareBatch', 'serverActionBatch', 'serverWaterBatch', 'serverTakeCuttings',
        'serverMarkMother', 'serverEndMother', 'serverDeletePlant', 'serverCorrectEvent',
        'serverAttachEventFile', 'serverMaintainPlant', 'serverRecordStage', 'serverWeighPlant',
        'serverWaterPlant', 'serverFertilizePlant', 'serverEditPlantChannel', 'serverHidePlantChannels',
        'serverResetPlantChannels', 'serverAttachPlantDevice', 'serverDetachPlantDevice', 'serverAddStrain',
        'serverEditStrain', 'serverStrainDuration', 'serverArchiveStrain', 'serverRestoreStrain',
        'serverStrainBatch', 'serverLinkSeedStock', 'serverUnlinkSeedStock', 'serverLifecycle', 'serverStage',
        'serverStageOptions', 'serverStageDestination', 'serverEditTransition', 'serverRemoveTransition',
        'serverInsertStage', 'serverRemoveStage', 'serverNewPeriod', 'serverEditPeriod', 'serverRemovePeriod',
        'serverPeriodDose', 'serverRemoveDose', 'serverAddItem', 'serverEditItem', 'serverReceiveStock',
        'serverIssueStock', 'serverTransferStock', 'serverCountStock', 'serverAddFolder', 'serverRenameFolder',
        'serverMoveFolder', 'serverDeleteFolder', 'serverEditFile', 'serverMoveFile', 'serverArchiveFile',
        'serverRestoreFile', 'serverAddSite', 'serverEditSite', 'serverAddRoom', 'serverEditRoom',
        'serverAddZone', 'serverEditZone', 'serverDeleteLocation', 'serverAddTemplate', 'serverEditTemplate',
        'serverAddCare', 'serverEditCare', 'serverRemoveCare', 'serverAddStorage', 'serverEditStorage',
        'serverAddMeasurement', 'serverEditMeasurement', 'serverAddEvent', 'serverEditEvent', 'serverPlanTask',
        'serverCompleteTask', 'serverPostponeTask', 'serverCancelTask', 'serverSnooze', 'serverAddReminder',
        'serverEditReminder', 'serverCompleteReminder', 'serverRemoveReminder',
    ];

    public function write(User $actor, string $device, string $operation, string $screen, string $id, array $values, ?int $occurredAt, Closure $save): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 422);
        $key = ['user_id' => $actor->id, 'operation_id' => strtolower($operation)];
        ksort($values, SORT_STRING);
        $digest = hash('sha256', json_encode([$device, $screen, $id, $values, $occurredAt], JSON_THROW_ON_ERROR));

        return DB::transaction(function () use ($actor, $device, $key, $digest, $save) {
            // Serialize retries with the original operation and with device revocation.
            $current = User::whereKey($actor->id)->lockForUpdate()->first();
            abort_unless(NativeDeviceSessions::current($current, $actor->session_version)
                && DB::table('mobile_devices')->where('id', $device)->where('user_id', $actor->id)
                    ->where('session_version', $actor->session_version)->whereNotNull('native_token_digest')
                    ->whereNotNull('paired_at')->where('expires_at', '>', now())->lockForUpdate()->first(['id']), 401);

            $previous = DB::table('native_workspace_receipts')->where($key)->value('payload_digest');
            if ($previous !== null) {
                abort_unless(hash_equals($previous, $digest), 409);

                // A delete may have removed the target. Never return any of its protected data.
                return ['saved' => true];
            }

            $result = app(LocationAccess::class)->run($current, fn () => $save($current));
            abort_unless(($result['saved'] ?? false) === true, 422);
            DB::table('native_workspace_receipts')->insert($key + ['payload_digest' => $digest]);

            return ['saved' => true];
        }, 3);
    }
}
