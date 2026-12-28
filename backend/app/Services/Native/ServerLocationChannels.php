<?php

namespace App\Services\Native;

use App\Models\Asset;
use App\Models\Location;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\User;
use App\Models\Zone;
use App\Services\LocationAccess;
use App\Services\LocationDashboardMeasurements;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerLocationChannels
{
    public const SCREENS = [
        'serverLocationChannels', 'serverChooseLocationChannel', 'serverEditLocationChannel',
        'serverHideLocationChannels', 'serverResetLocationChannels',
    ];

    public function __construct(
        private LocationAccess $access,
        private ServerLocations $locations,
        private LocationDashboardMeasurements $dashboard,
        private LocationTilePreferences $preferences,
    ) {}

    private static function allowed(User $actor): bool
    {
        return $actor->can('viewAny', Site::class) && $actor->can('viewAny', Plant::class)
            && $actor->can('viewAny', Sensor::class) && $actor->can('viewAny', Asset::class);
    }

    public static function links(User $actor, ?Location $location = null): array
    {
        if (! $location || ! self::allowed($actor) || ! app(LocationAccess::class)->record($actor, $location)) {
            return [];
        }

        return [['screen' => 'serverLocationChannels', 'id' => $location->kind().':'.$location->id]];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless(self::allowed($actor), 403);
        if (in_array($screen, ['serverLocationChannels', 'serverChooseLocationChannel'], true)) {
            $choose = $screen === 'serverChooseLocationChannel';
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120 || (! $choose && $search !== ''), 422);

            return $this->access->run($actor, fn () => $this->listing($actor, $id, $choose, $page, $search));
        }

        $parts = explode(':', $id);
        $edit = $screen === 'serverEditLocationChannel';
        abort_unless(count($parts) === ($edit ? 4 : 3) && preg_match('/^[a-f0-9]{16}$/D', $parts[2])
            && (! $edit || Str::isUuid($parts[3])) && $page === 1 && $search === '', 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->change($actor, $screen, $parts, null));
        }
        ChannelDisplay::validate($values, $edit);

        return DB::transaction(function () use ($actor, $screen, $parts, $values) {
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            abort_unless($current->session_version === $actor->session_version && self::allowed($current), 403);
            $this->access->clear();

            return $this->access->run($current, fn () => $this->change($current, $screen, $parts, $values));
        });
    }

    private function snapshot(User $actor, string $id, bool $lock = false): array
    {
        $location = $this->locations->resolve($id, lock: $lock);
        abort_unless($this->access->record($actor, $location), 404);
        $site = match (true) {
            $location instanceof Site => $location,
            $location instanceof Room => $location->site,
            $location instanceof Zone => $location->room->site,
        };
        // Match the dashboard's synthetic room for devices assigned directly to the site.
        $context = match (true) {
            $location instanceof Site => "dashboard:{$site->id}:room:site",
            $location instanceof Room => "dashboard:{$site->id}:room:{$location->id}",
            $location instanceof Zone => "dashboard:zone:{$location->id}",
        };
        $query = $this->dashboard->channels($site, ['type' => $location->kind(), 'id' => $location->id])
            ->orderBy('sensors.name_key')->orderBy('sensors.id');
        $ids = (clone $query)->limit(ChannelDisplay::LIMIT + 1)->pluck('sensors.id')->all();
        $state = $ids && count($ids) <= ChannelDisplay::LIMIT ? $this->preferences->state($actor, $context, $ids) : null;

        return [$location, $context, $query, $ids, $state];
    }

    private function listing(User $actor, string $id, bool $choose, int $page, string $search): array
    {
        [$location, , $query, $ids, $state] = $this->snapshot($actor, $id);
        $rows = [];
        $editable = $state && $state['revision'] !== '';
        if ($choose) {
            abort_unless($state, 422);
            abort_unless($editable, 503);
        }
        if ($editable) {
            $key = $id.':'.$state['revision'];
            if (! $choose && $page === 1) {
                $rows[] = ['screen' => 'serverChooseLocationChannel', 'id' => $id];
                if ($state['visible']) {
                    $rows[] = ['screen' => 'serverHideLocationChannels', 'id' => $key];
                }
                if ($state['custom']) {
                    $rows[] = ['screen' => 'serverResetLocationChannels', 'id' => $key];
                }
            }
        } elseif ($page === 1 && count($ids) > ChannelDisplay::LIMIT) {
            $rows[] = ['label' => 'serverTileLimit'];
        }

        [$sensors, $more] = ChannelDisplay::page($query, $page, $search, $choose || ! $editable ? null : $state['visible']);
        if ($choose) {
            $rows = ChannelDisplay::choices($sensors, 'serverEditLocationChannel', $key, $state['visible']);
        } elseif ($page === 1 && $sensors->isEmpty()) {
            $rows[] = ['label' => $ids ? 'serverNoVisibleTiles' : 'serverNoLocationChannels'];
        } else {
            $place = ['type' => $location->kind(), 'id' => $location->id];
            array_push($rows, ...ChannelDisplay::readings($sensors, fn ($reading) => LocationDashboardMeasurements::forContext($reading, $place)));
        }

        return ['subject' => $location->name, 'rows' => $rows, 'hasNext' => $more, 'searchable' => $choose];
    }

    private function change(User $actor, string $screen, array $parts, ?array $values): array
    {
        [$location, $context, $query, $ids, $state] = $this->snapshot($actor, $parts[0].':'.$parts[1], $values !== null);
        abort_unless($state, 409);
        abort_if($state['revision'] === '', 503);
        abort_unless($state['revision'] === $parts[2], 409);
        if ($screen === 'serverEditLocationChannel') {
            $sensor = $query->whereKey($ids)->findOrFail($parts[3]);
            if ($values === null) {
                return ChannelDisplay::form($location->name, $sensor, $state['visible']);
            }
            $visible = ChannelDisplay::reorder($state['visible'], $sensor->id, $values);
        } else {
            if ($values === null) {
                return ['subject' => $location->name, 'values' => ['confirm' => 'false']];
            }
            $visible = $screen === 'serverResetLocationChannels' ? null : [];
        }
        $this->preferences->save($actor, $context, $ids, $parts[2], $visible);

        return ['saved' => true];
    }
}
