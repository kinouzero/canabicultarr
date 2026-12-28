<?php

namespace App\Services\Native;

use App\Models\User;
use App\Services\InstanceStatus;
use App\Services\MeasurementRetention;
use Carbon\CarbonImmutable;

final class ServerDataPanels
{
    public function show(User $actor, string $screen): array
    {
        if ($screen === 'serverRetention') {
            return ['rows' => $this->retention(app(MeasurementRetention::class)->show($actor))];
        }
        $status = app(InstanceStatus::class)->summary();

        return ['rows' => match ($screen) {
            'serverBackups' => $this->backups($status['backups']),
            'serverInstanceStatus' => $this->health($status),
            'serverData' => $this->overview($status, app(MeasurementRetention::class)->show($actor)['policy']),
        }];
    }

    private function overview(array $status, array $policy): array
    {
        $rows = [
            ['screen' => 'serverInstanceStatus', 'label' => 'serverInstanceStatus'],
            ['screen' => 'serverConnection', 'id' => 'storage', 'label' => 'serverS3', 'detail' => $status['storage']['driver']],
            ['screen' => 'serverRetention', 'label' => 'serverRetention',
                'badge' => $policy['days'] === null ? 'serverDisabled' : 'serverEnabled', 'detail' => (string) $policy['days']],
        ];
        $backup = $status['backups'];
        $rows[] = ['screen' => 'serverBackups', 'label' => 'serverBackups',
            ...($backup ? ['badge' => $backup['enabled'] ? 'serverEnabled' : 'serverDisabled'] : []),
            'warning' => ($backup && $backup['enabled'] && (! $backup['recipient'] || ! $backup['frequency']))
                || ($backup['integrity']['failed'] ?? 0) > 0];

        return $rows;
    }

    private function health(array $status): array
    {
        $queue = $status['queue'];
        $rows = [['label' => 'serverAboutDatabase', 'detail' => $status['database']]];
        if ($status['storage']['driver'] === 'local') {
            $bytes = $status['storage']['freeBytes'];
            $rows[] = $this->count('serverStorageFree', is_numeric($bytes) ? (int) floor($bytes / 1048576) : null);
        }
        $rows[] = $queue['synchronous'] ? ['label' => 'serverQueue', 'badge' => 'serverQueueSync']
            : $this->count('serverQueue', $queue['size']);
        $rows[] = $this->count('serverQueueFailed', $queue['failed'], $queue['failed'] > 0);
        $rows[] = ['screen' => 'serverConnections', 'label' => 'serverConnections'];

        if ($status['changes']) {
            $rows[] = ['label' => 'serverRecentChanges'];
            foreach ($status['changes'] as $change) {
                // Even a global settings administrator need not have access to user identities.
                $label = match ($change['group']) {
                    'instance' => 'serverInstance',
                    'connections' => 'serverConnections',
                    'lifecycle' => 'serverLifecycle',
                    'notifications' => 'serverNotifications',
                    default => 'serverSettings',
                };
                $rows[] = ['label' => $label, 'detail' => '#'.$change['version'], 'at' => CarbonImmutable::parse($change['changedAt'])->getTimestampMs()];
            }
        }

        return $rows;
    }

    private function backups(?array $backup): array
    {
        if ($backup === null) {
            return [['label' => 'serverBackupDesktop']];
        }

        $schedule = ! $backup['enabled'] ? 'serverDisabled' : match ($backup['frequency']) {
            'daily' => 'serverBackupDaily',
            'weekly' => 'serverBackupWeekly',
            default => 'serverInvalid',
        };
        $archives = $backup['archives'];
        $integrity = $backup['integrity'];

        return [
            ['label' => 'serverBackupSchedule', 'badge' => $schedule, 'warning' => $schedule === 'serverInvalid'],
            ['label' => 'serverBackupRecipient', 'badge' => $backup['recipient'] ? 'serverSet' : 'serverUnset',
                'warning' => $backup['enabled'] && ! $backup['recipient']],
            $this->count('serverBackupArchives', $archives['count'] ?? null, $backup['enabled'] && ! $archives, $archives['latestAt'] ?? null),
            $this->count('serverBackupVerified', $integrity['verified'] ?? null, false, $integrity['at'] ?? null),
            $this->count('serverBackupFailed', $integrity['failed'] ?? null, ($integrity['failed'] ?? 0) > 0),
            $this->count('serverBackupUnchecked', $archives['unchecked'] ?? null, ($archives['unchecked'] ?? 0) > 0),
            ['label' => 'serverBackupHint'],
        ];
    }

    public function preview(User $actor, string $id): array
    {
        abort_unless(preg_match('/^([1-9][0-9]{0,4}):([1-9][0-9]{0,9})$/D', $id, $parts) && (int) $parts[1] <= 36500, 422);
        // Keep the approval token out of the paired session. Approval needs a fresh browser preview.
        $result = app(MeasurementRetention::class)->preview($actor, ['mode' => 'manual', 'version' => $parts[2], 'days' => $parts[1]]);

        return ['rows' => [
            $this->count('serverRetentionDays', $result['days']),
            ['label' => 'serverRetentionCutoff', 'at' => CarbonImmutable::parse($result['cutoffAt'])->getTimestampMs()],
            ['label' => 'serverRetentionCount', 'detail' => $result['count'].($result['countIsExact'] ? '' : '+')],
            ['label' => 'serverPreviewHint'],
        ]];
    }

    private function retention(array $retention): array
    {
        $policy = $retention['policy'];
        $rows = [$policy['days'] === null ? ['label' => 'serverRetentionDays', 'badge' => 'serverDisabled']
            : $this->count('serverRetentionDays', $policy['days'], false, $policy['approvedAt'])];
        foreach (array_unique([$policy['days'] ?? 30, 30, 90, 365]) as $days) {
            $rows[] = ['screen' => 'serverPreviewRetention', 'id' => $days.':'.$policy['version'], 'detail' => (string) $days];
        }
        foreach ($retention['runs'] as $run) {
            $badge = match ($run['status']) {
                'queued' => 'serverWaiting',
                'running' => 'serverRetentionRunning',
                'completed' => 'serverCompleted',
                'failed' => 'serverFailed',
                'cancelled' => 'serverCancelled',
                default => 'serverUnknown',
            };
            $rows[] = ['label' => $run['mode'] === 'policy' ? 'serverRetentionPolicy' : 'serverRetentionOnce',
                'at' => CarbonImmutable::parse($run['completedAt'] ?? $run['createdAt'])->getTimestampMs(),
                'badge' => $badge, 'warning' => $badge === 'serverFailed'];
            $rows[] = $this->count('serverRetentionRemoved', $run['deletedCount']);
            if ($run['invalidOnly']) {
                $rows[] = ['label' => 'serverRetentionInvalid'];
            }
        }
        $rows[] = ['label' => 'serverRetentionHint'];

        return $rows;
    }

    private function count(string $label, ?int $value, bool $warning = false, ?string $date = null): array
    {
        return ['label' => $label, ...($value === null ? ['badge' => 'serverUnknown'] : ['detail' => (string) $value]),
            ...($date ? ['at' => CarbonImmutable::parse($date)->getTimestampMs()] : []), 'warning' => $warning];
    }
}
