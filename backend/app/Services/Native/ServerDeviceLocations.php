<?php

namespace App\Services\Native;

use App\Enums\AssetStatus;
use App\Models\Asset;
use App\Models\AssetContext;
use App\Models\Site;
use App\Models\User;
use App\Services\AssetAdministration;
use App\Services\LocationAccess;
use App\Services\LocationOptions;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerDeviceLocations
{
    public const SCREENS = [
        'serverLocationDevices', 'serverDeviceLocations', 'serverChooseDeviceLocation',
        'serverAttachLocation', 'serverDetachLocation',
    ];

    public function __construct(
        private AssetAdministration $assets,
        private LocationAccess $access,
        private ServerLocations $locations,
        private LocationOptions $options,
    ) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', Asset::class) && $actor->can('viewAny', Site::class), 403);
        if (in_array($screen, ['serverAttachLocation', 'serverDetachLocation'], true)) {
            abort_if($page !== 1 || $search !== '' || ($values !== null && $values !== ['confirm' => 'true']), 422);
            $attach = $screen === 'serverAttachLocation';
            if ($values === null) {
                return $this->access->run($actor, fn () => $this->change($actor, $id, $attach, false));
            }

            // Match the web location editor's lock order before checking the revision.
            return DB::transaction(function () use ($actor, $id, $attach) {
                $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
                abort_unless($current->is_active && $current->session_version === $actor->session_version, 403);
                $this->access->clear();

                return $this->access->run($current, fn () => $this->change($current, $id, $attach, true));
            });
        }

        abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $page, $search) {
            // The assignment panel has a link to the picker plus up to two rows per location.
            $criteria = ['search' => trim($search), 'page' => $page, 'per_page' => $screen === 'serverDeviceLocations' ? 19 : 20];
            if ($screen === 'serverLocationDevices') {
                $location = $this->locations->resolve($id);
                abort_unless($this->access->record($actor, $location), 404);
                $results = $this->assets->search([...$criteria, 'location_type' => $location->kind(), 'location_id' => $location->id]);
                $rows = $results->getCollection()->map(fn (Asset $device) => [
                    'screen' => 'serverDevice', 'id' => $device->id, ...ServerMonitoring::hardware($device),
                ])->all();

                return ['subject' => $location->name, 'rows' => $rows, 'hasNext' => $results->hasMorePages(), 'searchable' => true];
            }

            $device = $this->device($actor, $id);
            if ($screen === 'serverChooseDeviceLocation') {
                abort_unless($actor->can('update', $device), 403);
                abort_unless($this->canAdd($device), 422);

                return $this->choices($actor, $device, $criteria);
            }

            return $this->assignments($actor, $device, $criteria);
        });
    }

    private function device(User $actor, string $id, bool $lock = false): Asset
    {
        abort_unless(Str::isUuid($id), 422);
        $device = Asset::with(Asset::locationRelations())->when($lock, fn ($query) => $query->lockForUpdate())->findOrFail($id);
        // A detach rebuilds all direct assignments. Never process a partially visible list.
        abort_unless($actor->can('view', $device) && count($device->locationList()) === $device->locations->count(), 403);

        return $device;
    }

    private function canAdd(Asset $device): bool
    {
        return $device->status !== AssetStatus::Retired && $device->locations->count() < 100;
    }

    private function canRemove(User $actor, Asset $device): bool
    {
        // A scoped editor cannot turn hardware into an unassigned, inaccessible device.
        return ! $this->access->restricted($actor) || $device->locations->count() > 1 || $device->plants()->exists();
    }

    private function revision(Asset $device): string
    {
        $context = AssetContext::where('asset_id', $device->id)->orderByDesc('effective_at')->orderByDesc('id')->value('id');

        return hash('sha256', json_encode([$device->id, $device->name, $device->status, $context,
            $device->locations->pluck('id')->sort()->values()], JSON_THROW_ON_ERROR));
    }

    private function actionId(string $device, string $place, string $name, string $revision): string
    {
        return $device.':'.$place.':'.hash('sha256', $revision.':'.$place.':'.$name);
    }

    private function name(object $place): string
    {
        return implode(' › ', array_filter([$place->site_name, $place->room_name, $place->zone_name], filled(...)));
    }

    private function choices(User $actor, Asset $device, array $criteria): array
    {
        $results = $this->options->search($criteria);
        $this->access->prepare($actor, $results);
        $revision = $this->revision($device);
        $rows = [];
        foreach ($results as $place) {
            if ($device->locations->contains($place->kind.'_id', $place->id)
                || ! $this->access->allows($actor, ['type' => $place->kind, 'id' => $place->id])) {
                continue;
            }
            $name = $this->name($place);
            $rows[] = ['screen' => 'serverAttachLocation', 'label' => 'server'.ucfirst($place->kind), 'name' => $name,
                'id' => $this->actionId($device->id, $place->kind.':'.$place->id, $name, $revision)];
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $results->hasMorePages(), 'searchable' => true];
    }

    private function assignments(User $actor, Asset $device, array $criteria): array
    {
        $edit = $actor->can('update', $device);
        $rows = [];
        if ($edit && $this->canAdd($device) && $criteria['page'] === 1) {
            $rows[] = ['screen' => 'serverChooseDeviceLocation', 'id' => $device->id];
        }
        $revision = $edit && $this->canRemove($actor, $device) ? $this->revision($device) : null;
        // A device holds at most 100 direct assignments; use the same snapshot for search and confirmation.
        $places = collect($device->locationList())->mapWithKeys(fn ($place) => [
            $place['type'].':'.$place['id'] => implode(' › ', array_column(Arr::only($place, ['site', 'room', 'zone']), 'name')),
        ])->filter(fn ($name) => $criteria['search'] === '' || Str::contains($name, $criteria['search'], ignoreCase: true))->sort();
        foreach ($places->forPage($criteria['page'], $criteria['per_page']) as $id => $name) {
            $rows[] = ['screen' => 'serverLocation', 'id' => $id, 'label' => 'server'.ucfirst(Str::before($id, ':')), 'name' => $name];
            if ($revision !== null) {
                $rows[] = ['screen' => 'serverDetachLocation', 'name' => $name,
                    'id' => $this->actionId($device->id, $id, $name, $revision)];
            }
        }

        return ['subject' => $device->name, 'rows' => $rows, 'hasNext' => $places->count() > $criteria['page'] * $criteria['per_page'], 'searchable' => true];
    }

    private function change(User $actor, string $id, bool $attach, bool $save): array
    {
        $parts = explode(':', $id);
        abort_unless(count($parts) === 4 && preg_match('/^[a-f0-9]{64}$/D', $parts[3]), 422);
        [$deviceId, $kind, $uuid] = $parts;
        $place = $kind.':'.$uuid;
        $location = $this->locations->resolve($place, lock: $save);
        abort_unless($this->access->record($actor, $location), 404);
        $device = $this->device($actor, $deviceId, $save);
        abort_unless($actor->can('update', $device), 403);
        $name = $this->name($this->options->find($kind, $uuid));
        abort_unless($id === $this->actionId($device->id, $place, $name, $this->revision($device)), 409);
        abort_if($device->locations->contains($kind.'_id', $uuid) === $attach, 409);
        if ($attach) {
            abort_unless($this->canAdd($device), 422);
        } else {
            abort_unless($this->canRemove($actor, $device), 403);
        }
        if (! $save) {
            return ['subject' => $device->name.' · '.$name, 'values' => ['confirm' => 'false']];
        }

        $target = ['type' => $kind, 'id' => $uuid];
        $data = $attach ? ['add_location' => $target] : ['locations' => collect($device->locationList())
            ->map(fn ($entry) => Arr::only($entry, ['type', 'id']))->reject(fn ($entry) => $entry == $target)->values()->all()];
        $this->assets->save($actor, $data, $device);

        return ['saved' => true];
    }
}
