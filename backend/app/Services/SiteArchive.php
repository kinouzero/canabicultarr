<?php

namespace App\Services;

use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use Illuminate\Auth\Access\AuthorizationException;
use Illuminate\Database\Query\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\File;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use RuntimeException;
use ZipArchive;

class SiteArchive
{
    private int $remaining = 268435456;

    public static function directory(string $id): string
    {
        if (! Str::isUuid($id)) {
            throw new RuntimeException('Invalid site export identifier.');
        }

        return storage_path('app/private/site-exports/'.$id);
    }

    public static function authorize(User $actor, Site $site, ?string $scope = null): string
    {
        Gate::forUser($actor)->authorize('update', $site);
        $fingerprint = app(MeasurementReportExports::class)->fingerprint($actor);
        if (! $actor->is_active || ($scope !== null && ! hash_equals($scope, $fingerprint))) {
            throw new AuthorizationException;
        }

        return $fingerprint;
    }

    public static function cleanup(): void
    {
        foreach (DB::table('site_exports')->where('expires_at', '<=', now())->limit(25)->get() as $row) {
            $dir = self::directory($row->id);
            if (! is_dir($dir) || File::deleteDirectory($dir)) {
                DB::table('site_exports')->where('id', $row->id)->delete();
            }
        }
    }

    private function reserve(int $bytes): void
    {
        if ($bytes < 0 || ($this->remaining -= $bytes) < 0) {
            throw new RuntimeException('Site archive exceeds the size limit.');
        }
    }

    public function write(Site $site, string $id): void
    {
        $base = self::directory($id);
        $stage = $base.'/stage';
        File::ensureDirectoryExists($stage.'/files', 0700);
        $zip = new ZipArchive;
        if ($zip->open($base.'/site.zip', ZipArchive::CREATE | ZipArchive::EXCL) !== true) {
            throw new RuntimeException('Archive unavailable.');
        }
        try {
            $records = new LocationRecords($site);
            $sets = [
                'site' => [$site->newQuery()->whereKey($site->id), ['id', 'name']],
                'rooms' => [$site->rooms(), ['id', 'name', 'code']],
                'zones' => [$site->zones()->getQuery(), ['zones.id', 'zones.room_id', 'zones.name', 'zones.code']],
                'strains' => [Strain::whereIn('id', $records->plants()->select('plants.strain_id')), ['id', 'name']],
                'plants' => [$records->plants(), ['id', 'name', 'strain_id', 'site_id', 'room_id', 'zone_id', 'started_at', 'phase', 'phase_started_at', 'phase_due_at', 'harvest_weight_grams']],
                'actions' => [$records->actions()->whereIn('plant_id', $records->plants()->select('plants.id')), ['id', 'plant_id', 'occurred_at', 'kind', 'from_phase', 'to_phase']],
                'journal' => [$records->journal(), ['id', 'title', 'category', 'severity', 'occurred_at']],
                'measurements' => [$records->readings(), ['id', 'sensor_id', 'observed_at', 'value', 'unit', 'quality']],
                'documents' => [$records->documents(), ['id', 'title', 'original_name', 'size_bytes', 'media_type', 'sha256', 'disk', 'path']],
            ];
            $counts = [];
            foreach ($sets as $name => [$query,$fields]) {
                $file = $stage.'/'.$name.'.jsonl';
                $out = fopen($file, 'xb');
                $counts[$name] = 0;
                try {
                    $rows = $query->select($fields)->toBase();
                    $stream = $name === 'measurements' ? $this->measurements($rows) : $rows->lazyById(500, $fields[0], 'id');
                    foreach ($stream as $row) {
                        if (++$counts[$name] > ($name === 'documents' ? 1000 : 250000)) {
                            throw new RuntimeException('Too many records.');
                        }
                        if ($name === 'documents') {
                            $this->attach($row, $stage, $zip);
                        }
                        $line = json_encode($row, JSON_THROW_ON_ERROR | JSON_UNESCAPED_UNICODE)."\n";
                        $this->reserve(strlen($line));
                        if (fwrite($out, $line) !== strlen($line)) {
                            throw new RuntimeException('Cannot write site data.');
                        }
                    }
                } finally {
                    fclose($out);
                }
                if (! $zip->addFile($file, $name.'.jsonl')) {
                    throw new RuntimeException('Cannot append site data.');
                }
            }
            if (! $zip->addFromString('manifest.json', json_encode(['version' => 1, 'siteId' => $site->id, 'generatedAt' => now()->toISOString(), 'timezone' => 'UTC', 'counts' => $counts], JSON_THROW_ON_ERROR))) {
                throw new RuntimeException('Cannot create manifest.');
            }
            if (! $zip->close()) {
                throw new RuntimeException('Cannot finalize archive.');
            }
        } finally {
            unset($zip);
            File::deleteDirectory($stage);
        }
    }

    private function measurements(Builder $rows): \Generator
    {
        // Observations use a composite time-series key. Advance without rescanning earlier pages.
        $rows->orderBy('observed_at')->orderBy('id')->limit(500);
        $last = null;
        do {
            $batch = (clone $rows)->when($last, fn ($q) => $q->whereRaw('(observed_at, id) > (?, ?)', [$last->observed_at, $last->id]))->get();
            yield from $batch;
            $last = $batch->last();
        } while ($batch->count() === 500);
    }

    private function attach(object $row, string $stage, ZipArchive $zip): void
    {
        if (! str_starts_with($row->path, $row->id.'/') || ! in_array($row->disk, ['documents', 'documents_s3'], true) || ! preg_match('/^[a-f0-9-]{36}\/original\.[a-z0-9]+$/D', $row->path)) {
            throw new RuntimeException('Invalid storage reference.');
        }
        $this->reserve($row->size_bytes);
        $file = 'files/'.$row->id;
        $input = Storage::disk($row->disk)->readStream($row->path);
        if (! is_resource($input)) {
            throw new RuntimeException('Missing document.');
        }
        try {
            $output = fopen($stage.'/'.$file, 'xb');
            try {
                if (stream_copy_to_stream($input, $output, $row->size_bytes + 1) !== (int) $row->size_bytes) {
                    throw new RuntimeException('Incorrect document size.');
                }
            } finally {
                fclose($output);
            }
        } finally {
            fclose($input);
        }
        if (! hash_equals($row->sha256, hash_file('sha256', $stage.'/'.$file)) || ! $zip->addFile($stage.'/'.$file, $file)) {
            throw new RuntimeException('Document integrity check failed.');
        }
        unset($row->disk,$row->path);
        $row->file = $file;
    }
}
