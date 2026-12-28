<?php

namespace App\Console\Commands;

use App\Services\ConnectionConfiguration;
use App\Services\PumpControl;
use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use PDOException;

class RunPumpTimers extends Command
{
    protected $signature = 'pumps:work {--once : Process due stops once} {--max-seconds=3600 : Restart after this lifetime}';

    protected $description = 'Process durable pump stop timers without repeated application bootstraps';

    public function handle(PumpControl $pumps, ConnectionConfiguration $connections): int
    {
        $seconds = filter_var($this->option('max-seconds'), FILTER_VALIDATE_INT, ['options' => ['min_range' => 1, 'max_range' => 86400]]);
        if ($seconds === false) {
            return self::INVALID;
        }
        $once = $this->option('once');
        $unavailable = false;
        $stop = false;
        if (function_exists('pcntl_async_signals')) {
            pcntl_async_signals(true);
            foreach ([SIGTERM, SIGINT] as $signal) {
                pcntl_signal($signal, function () use (&$stop) {
                    $stop = true;
                });
            }
        }
        $end = hrtime(true) + $seconds * 1_000_000_000;
        do {
            $tick = hrtime(true);
            try {
                $connections->apply();
                $pumps->stopDue();
                if ($unavailable) {
                    Log::notice('pump.timers.database_recovered');
                    $unavailable = false;
                }
            } catch (PDOException $error) {
                $state = (string) ($error->errorInfo[0] ?? $error->getCode());
                // Retry connection failures, capacity limits, and PostgreSQL shutdown or startup.
                if ($once || ! in_array($state, ['08000', '08001', '08003', '08006', '53300', '57P01', '57P02', '57P03'], true)) {
                    throw $error;
                }
                DB::disconnect();
                if (! $unavailable) {
                    Log::warning('pump.timers.database_unavailable');
                    $unavailable = true;
                }
            }
            if ($once || $stop || hrtime(true) >= $end) {
                break;
            }
            $sleep = min(1_000_000_000 - (hrtime(true) - $tick), $end - hrtime(true));
            if ($sleep > 0) {
                usleep((int) ($sleep / 1000));
            }
        } while (! $stop && hrtime(true) < $end);

        return $unavailable && ! $stop ? self::FAILURE : self::SUCCESS;
    }
}
