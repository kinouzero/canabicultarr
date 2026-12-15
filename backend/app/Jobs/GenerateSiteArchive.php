<?php

namespace App\Jobs;

use App\Models\Site;
use App\Models\User;
use App\Services\LocationAccess;
use App\Services\SiteArchive;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\File;
use Illuminate\Support\Facades\Log;
use Throwable;

class GenerateSiteArchive implements ShouldQueue
{
    use Queueable;

    public int $tries = 1;

    public int $timeout = 45;

    public bool $failOnTimeout = true;

    public function __construct(public string $id) {}

    public function handle(SiteArchive $archive, LocationAccess $access): void
    {
        $query = DB::table('site_exports')->where('id', $this->id);
        if (! (clone $query)->where('status', 'queued')->where('expires_at', '>', now())->update(['status' => 'processing'])) {
            return;
        }
        try {
            $row = $query->first();
            $actor = User::where('uuid', $row->actor_uuid)->firstOrFail();
            $access->clear();
            $access->run($actor, function () use ($archive, $actor, $row) {
                $site = Site::findOrFail($row->site_id);
                SiteArchive::authorize($actor, $site, $row->scope);
                $archive->write($site, $row->id);
                SiteArchive::authorize($actor->fresh(), $site, $row->scope);
            });
            $query->update(['status' => 'ready']);
        } catch (Throwable $e) {
            $this->failed($e);
        }
    }

    public function failed(?Throwable $error): void
    {
        File::deleteDirectory(SiteArchive::directory($this->id));
        DB::table('site_exports')->where('id', $this->id)->update(['status' => 'failed']);
        Log::warning('site.export_failed', ['id' => $this->id, 'reason' => get_debug_type($error)]);
    }
}
