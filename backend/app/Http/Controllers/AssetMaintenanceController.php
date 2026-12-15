<?php

namespace App\Http\Controllers;

use App\Models\Asset;
use App\Services\AssetMaintenance;
use Carbon\CarbonImmutable;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;

class AssetMaintenanceController extends Controller
{
    public function __construct(private AssetMaintenance $maintenance) {}

    public function index(Request $request, ?Asset $asset = null)
    {
        $page = $request->validate(['page' => 'sometimes|integer|between:1,100000'])['page'] ?? 1;
        if ($asset) {
            Gate::authorize('view', $asset);
            $tasks = $this->maintenance->tasks($request->user())->whereNotNull('due_on')->where('asset_id', $asset->id);
        } else {
            $tasks = $this->maintenance->due($request->user());
        }
        $list = $tasks->orderBy('due_on')->orderBy('id')->paginate(10, ['id', 'asset_id', 'title', 'due_on', 'repeat_days', 'version'], 'page', $page);
        $assets = Asset::whereKey($list->pluck('asset_id'))->get()->keyBy('id');

        $today = $this->maintenance->today();

        return $list->through(fn ($task) => [...((array) $task), 'asset' => $assets->get($task->asset_id)?->name, 'due' => $task->due_on <= $today]);
    }

    public function history(Request $request, Asset $asset)
    {
        Gate::authorize('view', $asset);
        $page = $request->validate(['page' => 'sometimes|integer|between:1,100000'])['page'] ?? 1;

        return DB::table('maintenance_log as log')->join('asset_maintenance as task', 'task.id', '=', 'log.task_id')
            ->whereIn('log.task_id', $this->maintenance->tasks($request->user())->where('asset_id', $asset->id)->select('id'))
            ->orderByDesc('log.id')->paginate(10, ['log.id', 'log.action', 'log.due_on', 'log.at', 'task.title'], 'page', $page)
            ->through(fn ($row) => [...(array) $row, 'at' => CarbonImmutable::parse($row->at)->toISOString()]);
    }

    public function save(Request $request, Asset $asset)
    {
        Gate::authorize('update', $asset);
        $data = $request->validate([
            'action' => 'required|in:plan,postpone,complete,cancel',
            'title' => 'required_if:action,plan|string|max:120',
            'due_on' => 'required_if:action,plan,postpone|date_format:Y-m-d',
            'repeat_days' => 'nullable|integer|between:1,3650',
            'id' => 'required_unless:action,plan|uuid',
            'version' => 'required_unless:action,plan|integer|min:1',
        ]);
        $this->maintenance->record($request->user(), $asset, $data);

        return response()->noContent();
    }
}
