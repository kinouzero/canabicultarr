<?php

namespace App\Services\Native;

use App\Models\Location;
use App\Models\Plant;
use App\Models\User;
use App\Services\LocationAccess;
use App\Services\LocationRecords;
use App\Services\PlantChanges;
use Carbon\CarbonImmutable;
use Illuminate\Database\Query\Builder;
use Illuminate\Support\Collection;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerReminders
{
    public const SCREENS = [
        'serverReminders', 'serverPlantReminders', 'serverReminder', 'serverAddReminder',
        'serverEditReminder', 'serverCompleteReminder', 'serverRemoveReminder',
    ];

    public function __construct(private ServerPlants $plants, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', Plant::class) ? [['screen' => 'serverReminders']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 422);
        if ($screen === 'serverReminders' || $screen === 'serverPlantReminders') {
            abort_if($values !== null || ($screen === 'serverReminders') !== ($id === '') || mb_strlen($search) > 120, 422);
            abort_unless($actor->can('viewAny', Plant::class), 403);

            return $this->access->run($actor, fn () => $this->listing($actor, $id, $page, trim($search)));
        }

        abort_if($page !== 1 || $search !== '' || ($screen === 'serverReminder' && $values !== null), 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->record($actor, $screen, $id, null));
        }

        return DB::transaction(function () use ($actor, $screen, $id, $values) {
            $current = app(PlantChanges::class)->lockActor($actor);

            return $this->access->run($current, fn () => $this->record($current, $screen, $id, $values));
        });
    }

    private function owned(User $actor): Builder
    {
        return DB::table('native_plant_reminders')->where('user_id', $actor->id);
    }

    private function today(): string
    {
        return CarbonImmutable::now(config('app.display_timezone') ?: 'UTC')->toDateString();
    }

    private function scheduled(User $actor, ?Location $place, ?string $start, string $end): Builder
    {
        $plants = (new LocationRecords($place))->plants()->select('id');
        $query = $this->owned($actor)->whereIn('plant_id', $plants)->where('due_on', '<=', $end);

        // The upcoming view also includes outstanding reminders from previous days.
        return $start === null ? $query->where('completed', false) : $query->where('due_on', '>=', $start);
    }

    public function counts(User $actor, ?Location $place, string $start, string $end): Collection
    {
        return $this->scheduled($actor, $place, $start, $end)->groupBy('due_on')
            ->selectRaw('due_on, count(*) as total, sum(case when completed then 1 else 0 end) as done')
            ->get()->keyBy('due_on');
    }

    public function planning(User $actor, ?Location $place, ?string $start, string $end, int $page): array
    {
        return $this->page($this->scheduled($actor, $place, $start, $end), $page);
    }

    private function listing(User $actor, string $id, int $page, string $search): array
    {
        $plant = $id !== '' ? $this->plants->plant($actor, $id) : null;
        $query = $this->owned($actor)->whereIn('plant_id', Plant::select('id'));
        if ($plant) {
            $query->where('plant_id', $plant->id);
        }
        if ($search !== '') {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search)).'%';
            $query->where(fn ($query) => $query->whereRaw("lower(name) LIKE ? ESCAPE '!'", [$pattern])
                ->orWhereIn('plant_id', Plant::select('id')->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern])
                    ->orWhereHas('strain', fn ($query) => $query->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern]))));
        }

        return $this->page($query, $page, $plant, $search === '') + ['searchable' => true];
    }

    private function page(Builder $query, int $page, ?Plant $plant = null, bool $offerAdd = false): array
    {
        $items = $query->orderBy('completed')->orderBy('due_on')->orderBy('id')->simplePaginate(20, ['*'], 'page', $page);
        $plants = $plant ? [$plant->id => $plant] : Plant::with('strain:id,name')->whereKey($items->pluck('plant_id'))->get()->keyBy('id');
        $rows = [];
        if ($plant && $page === 1 && $offerAdd) {
            $rows[] = ['screen' => 'serverAddReminder', 'id' => $plant->id];
        }
        $today = $this->today();
        foreach ($items as $item) {
            if (! isset($plants[$item->plant_id])) {
                continue;
            }
            $rows[] = [
                'screen' => 'serverReminder', 'id' => $item->id.':'.$item->version, 'name' => $item->name,
                'detail' => $item->due_on.($plant ? '' : ' · '.$plants[$item->plant_id]->displayName()),
                'badge' => $item->completed ? 'serverReminderCompleted' : '',
                'warning' => ! $item->completed && $item->due_on <= $today,
            ];
        }

        return ['subject' => $plant?->displayName() ?? '', 'rows' => $rows, 'hasNext' => $items->hasMorePages()];
    }

    private function record(User $actor, string $screen, string $id, ?array $values): array
    {
        $item = null;
        $adding = $screen === 'serverAddReminder';
        if (! $adding) {
            [$uuid, $version] = array_pad(explode(':', $id, 2), 2, '');
            abort_unless(Str::isUuid($uuid) && preg_match('/^[1-9]\d{0,9}$/D', $version), 422);
            $item = $this->owned($actor)->where('id', $uuid)->first();
            abort_unless($item, 404);
        }
        // A reminder belongs to its author, but access also follows the plant's current location.
        $plant = $this->plants->plant($actor, $item?->plant_id ?? $id, lock: $values !== null);
        if ($screen === 'serverReminder') {
            $key = $item->id.':'.$item->version;
            $rows = [['screen' => 'serverPlant', 'id' => $plant->id, 'name' => $plant->displayName(),
                'detail' => $item->due_on, 'badge' => $item->completed ? 'serverReminderCompleted' : '']];
            if (! $item->completed) {
                $rows[] = ['screen' => 'serverEditReminder', 'id' => $key];
                $rows[] = ['screen' => 'serverCompleteReminder', 'id' => $key];
            }
            $rows[] = ['screen' => 'serverRemoveReminder', 'id' => $key];

            return ['subject' => $item->name, 'rows' => $rows];
        }

        $remove = $screen === 'serverRemoveReminder';
        $complete = $screen === 'serverCompleteReminder';
        abort_if($item && ((string) $item->version !== $version || ($item->completed && ! $remove)), 409);
        if ($values === null) {
            return ['subject' => $item?->name ?? $plant->displayName(), 'values' => $remove || $complete
                ? ['confirm' => 'false']
                : ['name' => $item?->name ?? '', 'date' => $item?->due_on ?? $this->today()]];
        }
        if ($complete || $remove) {
            abort_unless($values === ['confirm' => 'true'], 422);
            $changes = ['completed' => true];
        } else {
            abort_unless(count($values) === 2, 422);
            Validator::make($values, [
                'name' => ['required', 'string', 'max:120'],
                'date' => ['required', 'date_format:Y-m-d', 'after_or_equal:0001-01-01'],
            ])->validate();
            $changes = ['name' => trim($values['name']), 'due_on' => $values['date']];
        }
        if ($adding) {
            DB::table('native_plant_reminders')->insert($changes + [
                'id' => (string) Str::uuid(), 'user_id' => $actor->id, 'plant_id' => $plant->id,
            ]);
        } else {
            $target = $this->owned($actor)->where('id', $item->id)->where('version', $item->version);
            $count = $remove ? $target->delete() : $target->update($changes + ['version' => $item->version + 1]);
            abort_unless($count === 1, 409);
        }

        return ['saved' => true];
    }
}
