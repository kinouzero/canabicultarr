<?php

namespace Tests\Feature;

use App\Services\ConnectionConfiguration;
use App\Services\PumpControl;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\Log;
use PDOException;
use PHPUnit\Framework\Attributes\DataProvider;
use Tests\TestCase;

class PumpTimerWorkerTest extends TestCase
{
    private function unavailable(string $state): QueryException
    {
        $error = new PDOException('Test database failure');
        $error->errorInfo = [$state];

        return new QueryException('pgsql', 'select 1', [], $error);
    }

    public function test_worker_checks_due_stops_again_after_postgres_recovers(): void
    {
        Log::spy();
        $this->mock(ConnectionConfiguration::class)->shouldReceive('apply')->atLeast()->twice();
        $pumps = $this->mock(PumpControl::class);
        $pumps->shouldReceive('stopDue')->once()->ordered()->andThrow($this->unavailable('08006'));
        $pumps->shouldReceive('stopDue')->atLeast()->once()->ordered();

        $this->artisan('pumps:work', ['--max-seconds' => 2])->assertSuccessful();

        Log::shouldHaveReceived('warning')->with('pump.timers.database_unavailable')->once();
        Log::shouldHaveReceived('notice')->with('pump.timers.database_recovered')->once();
    }

    public static function immediateFailures(): array
    {
        return [
            'one-shot check' => ['08006', true],
            'missing table' => ['42P01', false],
        ];
    }

    #[DataProvider('immediateFailures')]
    public function test_worker_does_not_hide_unrecoverable_or_one_shot_errors(string $state, bool $once): void
    {
        $this->mock(ConnectionConfiguration::class)->shouldReceive('apply')->once();
        $this->mock(PumpControl::class)->shouldReceive('stopDue')->once()->andThrow($this->unavailable($state));

        $this->expectException(QueryException::class);
        $this->artisan('pumps:work', ['--once' => $once, '--max-seconds' => 2])->run();
    }
}
