<?php

use App\Services\AssetPowerControl;
use App\Services\BackupIntegrity;
use App\Services\InstanceBackup;
use App\Services\PumpControl;
use App\Services\SiteArchive;
use App\Services\SourceDiagnostics;
use Illuminate\Foundation\Inspiring;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Schedule;

Artisan::command('inspire', function () {
    $this->comment(Inspiring::quote());
})->purpose('Display an inspiring quote');

Schedule::command('measurements:collect-homebridge')->everyMinute()->withoutOverlapping(10)->runInBackground();
Schedule::command('measurements:collect')->everyMinute()->withoutOverlapping(10)->runInBackground();
Schedule::command('measurements:events ha')->everyMinute()->withoutOverlapping(2)->runInBackground();
Schedule::command('measurements:events hb')->everyMinute()->withoutOverlapping(2)->runInBackground();
Schedule::command('alerts:evaluate')->everyMinute()->withoutOverlapping(5)->runInBackground();

Schedule::command('notifications:dispatch')->everyMinute()->withoutOverlapping(5)->runInBackground();

Artisan::command('pumps:stop-due', function () {
    app(PumpControl::class)->stopDue();
})->purpose('Stop pumps whose timers have elapsed');

Schedule::command('measurements:retain')->dailyAt('03:00')->timezone('UTC')->withoutOverlapping(5)->runInBackground();

Schedule::command('reports:cleanup-exports')->everyMinute()->withoutOverlapping(2)->runInBackground();

Artisan::command('devices:schedule', function () {
    app(AssetPowerControl::class)->enqueueDue();
})->purpose('Queue current hardware power schedule events');
Schedule::command('devices:schedule')->everyMinute()->withoutOverlapping(2)->runInBackground();

if (config('backup.enabled')) {
    if (InstanceBackup::scheduleIsValid()) {
        $backup = Schedule::command('backup:create')->timezone(config('backup.timezone'))->runInBackground();
        if (config('backup.frequency') === 'weekly') {
            $backup->weeklyOn((int) config('backup.day'), config('backup.time'));
        } else {
            $backup->dailyAt(config('backup.time'));
        }
    } else {
        Log::warning('backup.schedule_invalid');
    }
}

Artisan::command('backup:verify', function (BackupIntegrity $integrity) {
    if (! $integrity->verify()) {
        $this->error('Encrypted backup integrity check failed.');

        return 1;
    }
    $this->info('Fingerprint check completed. No restore was performed.');
});

if (! getenv('CANABICULTARR_DESKTOP_DATA_DIR')) {
    Schedule::command('backup:verify')->dailyAt('04:35')->timezone('UTC')->when(fn () => config('backup.enabled') || DB::table('backup_checks')->exists())->withoutOverlapping(120)->runInBackground();
}

Artisan::command('integrations:monitor', function (SourceDiagnostics $sources) {
    $sources->monitor();
});
Schedule::command('integrations:monitor')->everyFiveMinutes()->withoutOverlapping(10)->runInBackground();
Schedule::call(fn () => SiteArchive::cleanup())->everyFiveMinutes();
