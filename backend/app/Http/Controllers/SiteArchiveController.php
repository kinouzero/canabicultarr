<?php

namespace App\Http\Controllers;

use App\Jobs\GenerateSiteArchive;
use App\Models\Site;
use App\Models\User;
use App\Services\SiteArchive;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;

class SiteArchiveController extends Controller
{
    public function create(Request $request, Site $site)
    {
        SiteArchive::authorize($request->user(), $site);
        abort_unless(in_array(config('queue.connections.'.config('queue.default').'.driver'), ['redis', 'database', 'sqs', 'beanstalkd'], true), 503);
        $id = DB::transaction(function () use ($request, $site) {
            $user = User::whereKey($request->user()->id)->lockForUpdate()->firstOrFail();
            abort_unless($user->session_version === $request->user()->session_version, 403);
            $scope = SiteArchive::authorize($user, $site);
            $rows = DB::table('site_exports')->where('actor_uuid', $user->uuid)->where('expires_at', '>', now());
            if ($current = (clone $rows)->where('scope', $scope)->where('site_id', $site->id)->whereIn('status', ['queued', 'processing'])->first()) {
                return $current->id;
            }
            abort_if($rows->count() >= 5, 429);
            $id = (string) Str::uuid();
            DB::table('site_exports')->insert(['id' => $id, 'actor_uuid' => $user->uuid, 'site_id' => $site->id, 'scope' => $scope, 'status' => 'queued', 'expires_at' => now()->addHour()]);
            DB::afterCommit(function () use ($id) {
                try {
                    GenerateSiteArchive::dispatch($id)->onQueue('exports');
                } catch (\Throwable) {
                    DB::table('site_exports')->where('id', $id)->update(['status' => 'failed']);
                    Log::warning('site.export_queue_unavailable', ['id' => $id]);
                    abort(503);
                }
            });
            Log::notice('site.export_requested', ['actor_uuid' => $user->uuid, 'site_id' => $site->id, 'id' => $id]);

            return $id;
        });

        return response()->json(['data' => ['id' => $id]], 202);
    }

    public function show(Request $request, Site $site)
    {
        $scope = SiteArchive::authorize($request->user(), $site);
        $row = DB::table('site_exports')->where('site_id', $site->id)->where('actor_uuid', $request->user()->uuid)->where('scope', $scope)->where('expires_at', '>', now())->orderByDesc('expires_at')->first(['id', 'status']);

        return ['data' => ['current' => $row]];
    }

    public function download(Request $request, Site $site, string $id)
    {
        $row = DB::table('site_exports')->where('id', $id)->where('site_id', $site->id)->where('actor_uuid', $request->user()->uuid)->where('expires_at', '>', now())->first();
        abort_unless($row, 404);
        SiteArchive::authorize($request->user(), $site, $row->scope);
        abort_unless($row->status === 'ready', 409);
        $file = SiteArchive::directory($row->id).'/site.zip';
        abort_unless(is_file($file), 410);
        Log::notice('site.export_downloaded', ['actor_uuid' => $row->actor_uuid, 'id' => $id]);

        return response()->download($file, 'site-'.$site->id.'.zip', ['Content-Type' => 'application/zip', 'Cache-Control' => 'private, no-store']);
    }
}
