<?php

namespace App\Services\Native;

use App\Http\Requests\SaveLocationRequest;
use App\Models\Asset;
use App\Models\Location;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Site;
use App\Models\User;
use App\Models\Zone;
use App\Services\DocumentThumbnail;
use App\Services\LocationAccess;
use App\Services\LocationAdministration;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerLocations
{
    public const SCREENS = [
        'serverLocations', 'serverLocation', 'serverRooms', 'serverZones', 'serverDeleteLocation',
        'serverAddSite', 'serverEditSite', 'serverAddRoom', 'serverEditRoom', 'serverAddZone', 'serverEditZone',
    ];

    private const LEVELS = ['site' => Site::class, 'room' => Room::class, 'zone' => Zone::class];

    public function __construct(private LocationAdministration $locations, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', Site::class) ? [['screen' => 'serverLocations']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless($actor->can('viewAny', Site::class), 403);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $page, $search, $values) {
            if (in_array($screen, ['serverLocations', 'serverRooms', 'serverZones'], true)) {
                abort_if($values !== null || mb_strlen($search) > 120, 422);

                return $this->listing($actor, $screen, $id, $page, $search);
            }
            abort_if($page !== 1 || $search !== '', 422);
            if ($screen === 'serverLocation') {
                abort_if($values !== null, 422);

                return $this->detail($actor, $this->resolve($id));
            }

            if ($screen === 'serverDeleteLocation') {
                abort_unless(preg_match('/^([^:]+:[^:]+):([a-f0-9]{64})$/D', $id, $target), 422);
                $record = $this->resolve($target[1]);
                abort_unless($this->access->record($actor, $record) && $actor->can('delete', $record), 403);
                abort_if(LocationAdministration::revision($record) !== $target[2], 409);
                if ($values === null) {
                    return ['subject' => $record->name, 'rows' => [['label' => 'serverDeleteLocationHint']],
                        'values' => ['confirm' => 'false']];
                }
                abort_unless($values === ['confirm' => 'true'], 422);
                $this->locations->delete($actor, $record, $target[2]);

                return ['saved' => true];
            }

            return $this->editor($actor, $screen, $id, $values);
        });
    }

    public function resolve(string $id, ?string $expected = null, bool $lock = false): Location
    {
        [$kind, $uuid] = array_pad(explode(':', $id, 2), 2, '');
        abort_unless(isset(self::LEVELS[$kind]) && ($expected === null || $expected === $kind) && Str::isUuid($uuid), 422);

        return self::LEVELS[$kind]::query()->when($lock, fn ($query) => $query->lockForUpdate())->findOrFail($uuid);
    }

    private function listing(User $actor, string $screen, string $id, int $page, string $search): array
    {
        $parent = $this->parent($screen, $id);
        $query = match (true) {
            $parent instanceof Site => Room::where('site_id', $parent->id),
            $parent instanceof Room => Zone::where('room_id', $parent->id),
            default => Site::query(),
        };
        $results = $this->locations->search($query, compact('page', 'search'));
        $rows = [];
        if ($page === 1 && $actor->can('create', $query->getModel()::class)
            && ($parent ? $this->access->record($actor, $parent) : ! $this->access->restricted($actor))) {
            $rows[] = ['screen' => 'serverAdd'.ucfirst($query->getModel()->kind()), 'id' => $id];
        }
        $visible = $results->getCollection()->filter(fn (Location $place) => $this->access->record($actor, $place))->keyBy('id');
        $covers = $visible->pluck('photo_document_id', 'id')->filter();
        $thumbnails = app(DocumentThumbnail::class)->inlineJpegs($actor, $covers->unique()->values()->all());
        foreach ($results as $record) {
            $thumbnail = $thumbnails[$covers[$record->id] ?? ''] ?? null;
            $row = ['screen' => 'serverLocation', 'id' => $record->kind().':'.$record->id,
                'label' => 'server'.ucfirst($record->kind()), 'name' => $record->name, 'detail' => $record->code ?? ''];
            if ($visible->has($record->id)) {
                $row['card'] = [
                    'traits' => [], 'links' => [],
                    'plantCount' => $record->plants_count, 'roomCount' => $record->rooms_count, 'zoneCount' => $record->zones_count,
                ];
                if ($thumbnail) {
                    $row['thumbnail'] = $thumbnail;
                }
            }
            $rows[] = $row;
        }

        return ['subject' => $parent->name ?? '', 'rows' => $rows, 'hasNext' => $results->hasMorePages(), 'searchable' => true];
    }

    private function parent(string $screen, string $id): Site|Room|null
    {
        if (in_array($screen, ['serverLocations', 'serverAddSite'], true)) {
            abort_if($id !== '', 422);

            return null;
        }

        return $this->resolve($id, in_array($screen, ['serverRooms', 'serverAddRoom'], true) ? 'site' : 'room');
    }

    private function detail(User $actor, Location $record): array
    {
        $id = $record->kind().':'.$record->id;
        $rows = [];
        if (! ($record instanceof Zone)) {
            $rows[] = ['screen' => $record instanceof Site ? 'serverRooms' : 'serverZones', 'id' => $id];
        }
        // A grant can expose an ancestor for navigation only.
        if ($this->access->record($actor, $record)) {
            if ($actor->can('viewAny', Plant::class)) {
                $rows[] = ['screen' => 'serverPlantList', 'id' => $id];
            }
            if ($actor->can('viewAny', Asset::class)) {
                $rows[] = ['screen' => 'serverLocationDevices', 'id' => $id];
            }
            array_push($rows, ...ServerLocationChannels::links($actor, $record));
            if ($actor->can('update', $record)) {
                $rows[] = ['screen' => 'serverEdit'.ucfirst($record->kind()), 'id' => $id.':'.LocationAdministration::revision($record)];
            }
            array_push($rows, ...ServerRecordPhotos::links($actor, $record));
            if ($actor->can('delete', $record)) {
                $rows[] = ['screen' => 'serverDeleteLocation', 'id' => $id.':'.LocationAdministration::revision($record)];
            }
            if (isset($record->code)) {
                $rows[] = ['label' => 'serverCode', 'detail' => $record->code];
            }
            if ($record->watering_alert_days !== null) {
                $rows[] = ['label' => 'serverAlertDays', 'detail' => (string) $record->watering_alert_days];
            }
            if ($record->description !== null) {
                $rows[] = ['label' => 'serverDescription', 'detail' => $record->description];
            }
        }

        return ['subject' => $record->name, 'rows' => $rows];
    }

    private function editor(User $actor, string $screen, string $id, ?array $values): array
    {
        $creating = str_starts_with($screen, 'serverAdd');
        $kind = strtolower(Str::after($screen, $creating ? 'serverAdd' : 'serverEdit'));
        abort_unless(isset(self::LEVELS[$kind]), 422);
        $model = self::LEVELS[$kind];
        abort_unless($actor->can('create', $model), 403);
        if ($creating) {
            $parent = $this->parent($screen, $id);
            abort_unless($parent ? $this->access->record($actor, $parent) : ! $this->access->restricted($actor), 403);
            $record = new $model;
        } else {
            abort_unless(preg_match('/^([^:]+:[^:]+):([a-f0-9]{64})$/D', $id, $parts), 422);
            $record = $this->resolve($parts[1], $kind);
            abort_unless($actor->can('update', $record), 403);
            abort_if(LocationAdministration::revision($record) !== $parts[2], 409);
        }
        $fields = ['name' => (string) $record->name, 'description' => (string) $record->description,
            'watering_alert_days' => (string) $record->watering_alert_days];
        if ($kind !== 'site') {
            $fields['code'] = (string) $record->code;
        }
        if ($values === null) {
            return ['subject' => $record->name ?? $parent->name ?? '', 'values' => $fields];
        }

        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        if ($creating && ($values['code'] ?? null) === '') {
            unset($values['code']);
        }
        $values['watering_alert_days'] = $values['watering_alert_days'] === '' ? null : $values['watering_alert_days'];
        $values['description'] = $values['description'] === '' ? null : $values['description'];
        $rules = SaveLocationRequest::detailRules(requireName: true, withCode: $kind !== 'site');
        $data = Validator::make($values, $rules)->validate();

        if ($creating) {
            $this->locations->create($actor, $record, $data, $parent);
        } else {
            $this->locations->update($actor, $record, $data, $parts[2]);
        }

        return ['saved' => true];
    }
}
