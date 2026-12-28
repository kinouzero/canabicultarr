<?php

namespace App\Services\Native;

use App\Models\Asset;
use App\Models\User;
use App\Services\AssetCommandHistory;
use App\Services\AssetMaintenance;
use App\Services\LocationAccess;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerDeviceCare
{
    private const ACTIONS = [
        'serverPlanTask' => 'plan',
        'serverCompleteTask' => 'complete',
        'serverPostponeTask' => 'postpone',
        'serverCancelTask' => 'cancel',
    ];

    public const SCREENS = [
        'serverCommandHistory', 'serverEquipmentDue', 'serverEquipmentTasks', 'serverEquipmentLog',
        'serverPlanTask', 'serverCompleteTask', 'serverPostponeTask', 'serverCancelTask',
    ];

    public function __construct(private AssetMaintenance $maintenance, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('viewAny', Asset::class);
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_if($page < 1 || $page > 10000 || $search !== '', 422);
        $action = self::ACTIONS[$screen] ?? null;
        abort_if($action ? $page !== 1 : $values !== null, 422);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $page, $action, $values) {
            if ($screen === 'serverEquipmentDue') {
                abort_if($id !== '', 422);

                return $this->tasks($actor, null, $page);
            }
            $parts = explode(':', $id);
            abort_unless(Str::isUuid($parts[0]) && count($parts) === ($action && $action !== 'plan' ? 3 : 1), 422);
            $device = Asset::findOrFail($parts[0]);
            Gate::forUser($actor)->authorize($action ? 'update' : 'view', $device);

            return match ($screen) {
                'serverEquipmentTasks' => $this->tasks($actor, $device, $page),
                'serverEquipmentLog' => $this->log($actor, $device, $page),
                'serverCommandHistory' => $this->commands($actor, $device, $page),
                default => $this->editor($actor, $device, $action, $parts, $values),
            };
        });
    }

    private function tasks(User $actor, ?Asset $device, int $page): array
    {
        $rows = [];
        $edit = $device && $actor->can('update', $device);
        if ($device && $page === 1) {
            if ($edit) {
                $rows[] = ['screen' => 'serverPlanTask', 'id' => $device->id];
            }
            $rows[] = ['screen' => 'serverEquipmentLog', 'id' => $device->id];
        }
        $query = $device
            ? $this->maintenance->tasks($actor)->where('asset_id', $device->id)->whereNotNull('due_on')
            : $this->maintenance->due($actor);
        $tasks = $query->orderBy('due_on')->orderBy('id')->simplePaginate(10, ['*'], 'page', $page);
        $names = $device ? [] : Asset::whereKey($tasks->pluck('asset_id'))->pluck('name', 'id');
        $today = $this->maintenance->today();
        foreach ($tasks as $task) {
            $rows[] = [
                'name' => $device ? $task->title : $names[$task->asset_id].' · '.$task->title,
                'detail' => $task->due_on, 'warning' => $task->due_on <= $today,
                ...($task->repeat_days ? ['label' => 'serverRecurringTask'] : []),
                ...($device ? [] : ['screen' => 'serverEquipmentTasks', 'id' => $task->asset_id]),
            ];
            if ($edit) {
                foreach (['serverCompleteTask', 'serverPostponeTask', 'serverCancelTask'] as $screen) {
                    $rows[] = ['screen' => $screen, 'id' => $device->id.':'.$task->id.':'.$task->version,
                        'name' => $task->title, 'warning' => $screen === 'serverCancelTask'];
                }
            }
        }

        return ['subject' => $device?->name ?? '', 'rows' => $rows, 'hasNext' => $tasks->hasMorePages()];
    }

    private function editor(User $actor, Asset $device, string $action, array $parts, ?array $values): array
    {
        $data = ['action' => $action];
        $subject = $device->name;
        $fields = [];
        $rows = [];
        if ($action === 'plan') {
            $fields = ['title' => '', 'due_on' => $this->maintenance->today(), 'repeat_days' => ''];
        } else {
            abort_unless(Str::isUuid($parts[1]) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[2]), 422);
            $task = $this->maintenance->tasks($actor)->where('asset_id', $device->id)->where('id', $parts[1])->first();
            abort_unless($task, 404);
            abort_unless($task->due_on !== null && (string) $task->version === $parts[2], 409);
            $subject .= ' · '.$task->title;
            $rows[] = ['label' => 'serverDueDate', 'detail' => $task->due_on];
            if ($task->repeat_days) {
                $rows[] = ['label' => 'serverRepeatDays', 'detail' => (string) $task->repeat_days];
            }
            $data += ['id' => $task->id, 'version' => $task->version];
            if ($action === 'postpone') {
                $fields['due_on'] = CarbonImmutable::parse(max($this->maintenance->today(), $task->due_on))->addDay()->toDateString();
            }
        }
        if ($values === null) {
            return ['subject' => $subject, 'rows' => $rows, 'values' => [...$fields, 'confirm' => 'false']];
        }
        abort_unless(($values['confirm'] ?? null) === 'true', 422);
        unset($values['confirm']);
        abort_if(array_diff_key($fields, $values) || array_diff_key($values, $fields), 422);
        $data += Validator::make(array_map(fn ($value) => trim($value) === '' ? null : trim($value), $values), [
            'title' => 'sometimes|required|string|max:120',
            'due_on' => 'sometimes|required|date_format:Y-m-d',
            'repeat_days' => 'nullable|integer|between:1,3650',
        ])->validate();
        $this->maintenance->record($actor, $device, $data);

        return ['saved' => true];
    }

    private function log(User $actor, Asset $device, int $page): array
    {
        $events = DB::table('maintenance_log as log')->join('asset_maintenance as task', 'task.id', '=', 'log.task_id')
            ->whereIn('log.task_id', $this->maintenance->tasks($actor)->where('asset_id', $device->id)->select('id'))
            ->orderByDesc('log.id')->simplePaginate(20, ['log.action', 'log.due_on', 'log.at', 'task.title'], 'page', $page);
        $labels = array_flip(self::ACTIONS);
        $rows = [];
        foreach ($events as $event) {
            $rows[] = ['name' => $event->title, 'label' => $labels[$event->action] ?? 'serverUnknown',
                'detail' => $event->due_on ?? '', 'at' => CarbonImmutable::parse($event->at, 'UTC')->getTimestampMs()];
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $events->hasMorePages()];
    }

    private function commands(User $actor, Asset $device, int $page): array
    {
        $history = app(AssetCommandHistory::class)->read($actor, $device, ['page' => $page, 'per_page' => 10]);
        $rows = [];
        foreach ($history['data'] as $command) {
            $rows[] = [
                'label' => 'serverCommand'.ucfirst($command['origin']),
                'at' => CarbonImmutable::parse($command['createdAt'])->getTimestampMs(),
                'badge' => $command['requestedOn'] ? 'serverOn' : 'serverOff',
            ];
            $rows[] = [
                'label' => 'serverResult'.ucfirst($command['diagnostic']),
                'warning' => $command['status'] === 'uncertain',
                ...($command['observedOn'] === null ? [] : ['badge' => $command['observedOn'] ? 'serverOn' : 'serverOff']),
                ...($command['confirmedAt'] ? ['at' => CarbonImmutable::parse($command['confirmedAt'])->getTimestampMs()] : []),
            ];
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $page < $history['meta']['last_page']];
    }
}
