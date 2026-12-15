<?php

namespace App\Services;

use App\Exceptions\BackupException;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;

class BackupIntegrity
{
    public static function remember(string $name, string $path): void
    {
        $digest = self::digest($path);
        if (! $digest || ! preg_match(InstanceBackup::ARCHIVE, $name)) {
            throw new BackupException('Unable to fingerprint the encrypted archive.');
        }
        DB::table('backup_checks')->insert(['archive' => $name, 'sha256' => $digest]);
    }

    private static function digest(string $file): ?string
    {
        clearstatcache(true, $file);
        if (is_link($file) || ! is_file($file) || ! is_readable($file) || ! filesize($file)) {
            return null;
        }

        return hash_file('sha256', $file) ?: null;
    }

    public function verify(): bool
    {
        if (! DB::table('backup_checks')->exists()) {
            return true;
        }
        $path = rtrim((string) config('backup.path'), '/');
        if (! str_starts_with($path, '/') || ! is_dir($path)) {
            DB::table('backup_checks')->update(['intact' => false, 'checked_at' => now()]);
            Log::error('backup.directory_unavailable');

            return false;
        }
        if (is_link($path.'/.backup.lock')) {
            throw new BackupException('Invalid lock.');
        }
        $lock = fopen($path.'/.backup.lock', 'c');
        if (! $lock) {
            throw new BackupException('Backup directory unavailable.');
        }
        try {
            if (! flock($lock, LOCK_EX | LOCK_NB)) {
                throw new BackupException('Backup directory busy.');
            }
            $failed = 0;
            foreach (DB::table('backup_checks')->lazyById(50, 'archive') as $row) {
                $actual = preg_match(InstanceBackup::ARCHIVE, $row->archive) ? self::digest($path.'/'.$row->archive) : null;
                $intact = $actual && hash_equals($row->sha256, $actual);
                DB::table('backup_checks')->where('archive', $row->archive)->update(['checked_at' => now(), 'intact' => $intact]);
                if (! $intact) {
                    $failed++;
                }
            }
            if ($failed) {
                Log::error('backup.integrity_failed', ['count' => $failed]);
            }

            return $failed === 0;
        } finally {
            fclose($lock);
        }
    }

    public static function summary(): array
    {
        $result = DB::table('backup_checks')->selectRaw('MAX(checked_at) AS latest, COUNT(CASE WHEN intact THEN 1 END) AS verified, COUNT(CASE WHEN NOT intact THEN 1 END) AS failed')->first();

        return ['at' => $result->latest ? CarbonImmutable::parse($result->latest)->toISOString() : null, 'verified' => (int) $result->verified, 'failed' => (int) $result->failed];
    }
}
