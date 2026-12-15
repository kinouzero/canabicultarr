<?php

namespace App\Services;

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Queue;
use Throwable;

class InstanceStatus
{
    public function summary(): array
    {
        $desktop = (bool) getenv('CANABICULTARR_DESKTOP_DATA_DIR');
        $driver = config('queue.connections.'.config('queue.default').'.driver');
        $remote = config('documents.disk') === 'documents_s3';

        return [
            'desktop' => $desktop,
            'database' => DB::connection()->getDriverName(),
            'storage' => [
                'driver' => $remote ? 's3' : 'local',
                'freeBytes' => $remote ? null : $this->check('disk', function () {
                    $path = config('filesystems.disks.documents.root');

                    return is_dir($path) && is_readable($path) ? disk_free_space($path) : null;
                }),
            ],
            'queue' => [
                'synchronous' => $driver === 'sync',
                'size' => in_array($driver, ['database', 'redis'], true)
                    ? $this->check('queue', fn () => Queue::size()) : null,
                'failed' => in_array(config('queue.failed.driver'), ['database', 'database-uuids'], true)
                    ? $this->check('failed', fn () => DB::connection(config('queue.failed.database'))->table(config('queue.failed.table'))->count()) : null,
            ],
            // Configuration only. Refreshing this page must never trigger a remote probe.
            'configured' => [
                'homeAssistant' => app(HomeAssistantClient::class)->configured(),
                'homebridge' => app(HomebridgeClient::class)->configured(),
                'mqtt' => app(MqttConfiguration::class)->ready(),
                'oidc' => app(OidcClient::class)->enabled(),
            ],
            'backups' => $desktop ? null : [
                'enabled' => (bool) config('backup.enabled'),
                'recipient' => InstanceBackup::recipientConfigured(),
                'frequency' => InstanceBackup::scheduleIsValid() ? config('backup.frequency') : null,
                'integrity' => $this->check('integrity', fn () => BackupIntegrity::summary()),
                'archives' => $this->check('archives', fn () => InstanceBackup::archiveSummary()),
            ],
            'changes' => SettingsHistory::recent(),
        ];
    }

    private function check(string $component, callable $probe): mixed
    {
        try {
            return $probe();
        } catch (Throwable $exception) {
            Log::warning('instance_status.unavailable', ['component' => $component, 'error' => $exception::class]);

            return null;
        }
    }
}
