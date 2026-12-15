<?php

namespace Tests\Feature;

use Illuminate\Support\Facades\DB;
use PDO;
use PDOException;
use Tests\TestCase;

class SqliteConcurrencyTest extends TestCase
{
    public function test_a_concurrent_session_write_cannot_interrupt_a_read_then_write_transaction(): void
    {
        $path = tempnam(sys_get_temp_dir(), 'canabicultarr-test-');
        try {
            $db = DB::build(['database' => $path, 'url' => null, 'busy_timeout' => 10] + config('database.connections.sqlite'));
            $db->statement('CREATE TABLE events (id INTEGER)');
            $session = new PDO('sqlite:'.$path);
            $session->exec('PRAGMA busy_timeout = 10');
            $session->exec('CREATE TABLE sessions (id INTEGER)');

            $db->transaction(function () use ($db, $session) {
                $this->assertSame(0, $db->table('events')->count());
                $session->beginTransaction();
                try {
                    $session->exec('INSERT INTO sessions VALUES (1)');
                } catch (PDOException $e) {
                    $this->assertSame(5, $e->errorInfo[1]); // SQLITE_BUSY
                }
                $db->table('events')->insert(['id' => 1]);
            });

            $session->rollBack();
            $session->exec('INSERT INTO sessions VALUES (1)');
            $this->assertSame(1, $db->table('events')->count());
            $this->assertSame(1, $db->table('sessions')->count());
        } finally {
            $session = null;
            if (isset($db)) {
                DB::purge($db->getName());
            }
            unlink($path);
        }
    }
}
