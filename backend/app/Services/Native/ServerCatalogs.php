<?php

namespace App\Services\Native;

use App\Http\Requests\SaveEventTypeRequest;
use App\Http\Requests\SaveMeasurementTypeRequest;
use App\Http\Requests\SavePlantMaintenanceTypeRequest;
use App\Http\Requests\SaveStorageLocationRequest;
use App\Models\CommentTemplate;
use App\Models\EventEntry;
use App\Models\EventType;
use App\Models\InventoryItem;
use App\Models\MeasurementType;
use App\Models\Plant;
use App\Models\PlantMaintenanceType;
use App\Models\StorageLocation;
use App\Models\User;
use App\Services\CommentTemplateCatalog;
use App\Services\EventTypes;
use App\Services\InventoryLocations;
use App\Services\LocationAccess;
use App\Services\MeasurementTypeAdministration;
use App\Services\PlantMaintenanceTypes;
use Illuminate\Contracts\Pagination\Paginator;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerCatalogs
{
    public const SCREENS = [
        'serverCatalogs', 'serverTemplates', 'serverEditTemplate', 'serverAddTemplate',
        'serverCareTypes', 'serverEditCare', 'serverAddCare', 'serverCleanCare', 'serverRemoveCare',
        'serverStorage', 'serverEditStorage', 'serverAddStorage',
        'serverMeasurementTypes', 'serverAddMeasurement', 'serverEditMeasurement',
        'serverEventTypes', 'serverAddEvent', 'serverEditEvent',
    ];

    private const PAGE_SIZE = 20;

    private const EDITORS = [
        'serverTemplates' => [CommentTemplate::class, 'serverAddTemplate', 'serverEditTemplate'],
        'serverCareTypes' => [PlantMaintenanceType::class, 'serverAddCare', 'serverEditCare'],
        'serverStorage' => [StorageLocation::class, 'serverAddStorage', 'serverEditStorage'],
        'serverMeasurementTypes' => [MeasurementType::class, 'serverAddMeasurement', 'serverEditMeasurement'],
        'serverEventTypes' => [EventType::class, 'serverAddEvent', 'serverEditEvent'],
    ];

    public static function links(User $actor): array
    {
        return $actor->is_active ? [self::link('serverCatalogs')] : [];
    }

    private static function link(string $screen): array
    {
        return ['screen' => $screen, 'label' => $screen];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless($actor->is_active, 403);
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        $visible = [
            'serverTemplates' => true,
            'serverCareTypes' => $actor->can('create', Plant::class),
            'serverStorage' => $actor->can('viewAny', InventoryItem::class),
            'serverMeasurementTypes' => $actor->can('viewAny', MeasurementType::class),
            'serverEventTypes' => $actor->can('viewAny', EventEntry::class),
        ];

        if ($screen === 'serverCleanCare' || $screen === 'serverRemoveCare') {
            abort_unless($visible['serverCareTypes'], 403);
            if ($screen === 'serverCleanCare') {
                abort_if($id !== '' || $values !== null, 422);

                return $this->listing($actor, 'serverCareTypes', $page, trim($search), removing: true);
            }
            abort_if($page !== 1 || $search !== '', 422);
            $key = Str::before($id, ':');
            abort_unless(Str::isUuid($key) && str_contains($id, ':'), 422);
            $type = PlantMaintenanceType::findOrFail($key);
            abort_unless($id === $this->identifier($type), 409);
            if ($values === null) {
                return ['subject' => $type->name, 'values' => ['confirm' => 'false']];
            }
            abort_unless($values === ['confirm' => 'true'], 422);
            app(PlantMaintenanceTypes::class)->remove($actor, $type, $type->version);

            return ['saved' => true];
        }

        foreach (self::EDITORS as $catalog => [$model, $add, $edit]) {
            if ($screen === $add || $screen === $edit) {
                abort_unless($visible[$catalog] && $this->canWrite($actor, $catalog), 403);
                abort_if($page !== 1 || $search !== '', 422);

                return $this->form($actor, $model, $screen === $edit, $id, $values);
            }
        }

        abort_if($values !== null || $id !== '', 422);
        if ($screen === 'serverCatalogs') {
            abort_if($page !== 1 || $search !== '', 422);

            return ['rows' => array_map(self::link(...), array_keys(array_filter($visible)))];
        }
        abort_unless($visible[$screen], 403);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > ($screen === 'serverStorage' ? 160 : 120), 422);

        return app(LocationAccess::class)->run($actor, fn () => $this->listing($actor, $screen, $page, trim($search)));
    }

    private function canWrite(User $actor, string $catalog): bool
    {
        return match ($catalog) {
            'serverTemplates' => $actor->can('lifecycle.manage'),
            'serverCareTypes' => $actor->can('create', Plant::class),
            'serverStorage' => $actor->can('create', InventoryItem::class) && ! app(InventoryLocations::class)->restricted($actor),
            'serverMeasurementTypes' => $actor->can('create', MeasurementType::class),
            'serverEventTypes' => $actor->can('instance-settings.manage'),
        };
    }

    private function listing(User $actor, string $screen, int $page, string $search, bool $removing = false): array
    {
        $criteria = ['page' => $page, 'per_page' => self::PAGE_SIZE, 'search' => $search];
        $records = match ($screen) {
            'serverTemplates' => app(CommentTemplateCatalog::class)->search($criteria + ['status' => 'all']),
            'serverMeasurementTypes' => app(MeasurementTypeAdministration::class)->search($criteria),
            'serverEventTypes' => app(EventTypes::class)->search($criteria),
            'serverStorage', 'serverCareTypes' => $this->namedRecords($screen, $criteria),
        };

        $rows = [];
        $edit = null;
        if ($removing) {
            $edit = 'serverRemoveCare';
        } elseif ($this->canWrite($actor, $screen)) {
            [, $add, $edit] = self::EDITORS[$screen];
            if ($page === 1) {
                $rows[] = self::link($add);
                if ($screen === 'serverCareTypes' && $search === '' && $records->isNotEmpty()) {
                    $rows[] = self::link('serverCleanCare');
                }
            }
        }
        if ($screen === 'serverEventTypes' && $page === 1 && $search === '') {
            foreach (['serverObservation', 'serverMaintenance', 'serverIncident', 'serverNote'] as $label) {
                $rows[] = ['label' => $label, 'badge' => 'serverSystem'];
            }
        }
        foreach ($records as $record) {
            $row = ['name' => $record->name];
            if ($edit !== null) {
                $row += ['screen' => $edit, 'id' => $this->identifier($record)];
            }
            if ($record instanceof CommentTemplate || $record instanceof StorageLocation || $record instanceof EventType) {
                $row['badge'] = $record->is_archived ? 'serverArchived' : 'serverEnabled';
            }
            if ($record instanceof MeasurementType) {
                $row['detail'] = implode(' · ', array_filter([$record->code, $record->unit, $record->description], filled(...)));
            } elseif ($record instanceof CommentTemplate || $record instanceof StorageLocation) {
                $row['detail'] = $record instanceof CommentTemplate ? $record->body : (string) $record->description;
            }
            $rows[] = $row;
        }

        return ['rows' => $rows, 'hasNext' => $records->hasMorePages(), 'searchable' => true];
    }

    private function namedRecords(string $screen, array $criteria): Paginator
    {
        $storage = $screen === 'serverStorage';
        $query = $storage ? StorageLocation::query() : PlantMaintenanceType::query();
        if ($criteria['search'] !== '') {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($criteria['search'])).'%';
            $query->whereRaw($storage ? "LOWER(name) LIKE ? ESCAPE '!'" : "name_key LIKE ? ESCAPE '!'", [$pattern]);
        }

        return $query->orderBy($storage ? 'name' : 'name_key')->orderBy('id')->simplePaginate($criteria['per_page'], ['*'], 'page', $criteria['page']);
    }

    private function identifier(Model $record): string
    {
        $revision = match (true) {
            $record instanceof StorageLocation => InventoryLocations::revision($record),
            $record instanceof MeasurementType => hash('sha256', json_encode(
                $record->only(['name', 'code', 'unit', 'decimal_places', 'nature', 'description', 'updated_at']),
                JSON_THROW_ON_ERROR
            )),
            default => $record->version,
        };

        return $record->id.':'.$revision;
    }

    private function form(User $actor, string $model, bool $editing, string $id, ?array $values): array
    {
        $target = null;
        if ($editing) {
            $key = Str::before($id, ':');
            abort_unless(Str::isUuid($key) && str_contains($id, ':'), 422);
            $target = $model::findOrFail($key);
            if ($target instanceof MeasurementType) {
                abort_unless($actor->can('update', $target), 403);
            }
            abort_unless($id === $this->identifier($target), 409);
        } else {
            abort_if($id !== '', 422);
        }

        $fields = $this->fields($target ?? new $model);
        if ($values === null) {
            $panel = ['subject' => $fields['name'], 'values' => $fields];
            if ($target instanceof MeasurementType && $target->sensors()->exists()) {
                $panel['rows'] = [['label' => 'serverMeasurementInUse', 'warning' => true]];
            }

            return $panel;
        }

        abort_if(array_diff_key($values, $fields) || ! array_all($values, fn ($value) => is_string($value)), 422);
        abort_if($model === EventType::class && array_diff_key($fields, $values), 422);
        $this->save($actor, $target, $model, $values);

        return ['saved' => true];
    }

    private function save(User $actor, ?Model $target, string $model, array $values): void
    {
        foreach ($values as $key => $value) {
            if ($key === 'is_archived' || str_starts_with($key, 'context_')) {
                abort_unless(in_array($value, ['true', 'false'], true), 422);
                $values[$key] = $value === 'true';
            }
        }
        if (isset($values['description']) && blank($values['description'])) {
            $values['description'] = null;
        }
        if ($model === MeasurementType::class) {
            $this->saveMeasurement($actor, $target, $values);
        } elseif ($model === EventType::class) {
            $values['contexts'] = array_values(array_filter(EventTypes::CONTEXTS, fn ($context) => $values['context_'.$context]));
            $data = Validator::make($values, (new SaveEventTypeRequest)->rules())->validate();
            app(EventTypes::class)->save($actor, $data + ['version' => $target?->version], $target);
        } elseif ($model === StorageLocation::class) {
            $data = Validator::make($values, (new SaveStorageLocationRequest)->rules())->validate();
            app(InventoryLocations::class)->save($actor, $data, $target, $target ? InventoryLocations::revision($target) : null);
        } elseif ($model === PlantMaintenanceType::class) {
            $values['name'] = trim(preg_replace('/\s+/u', ' ', $values['name'] ?? ''));
            $data = Validator::make($values, (new SavePlantMaintenanceTypeRequest)->rules())->validate();
            app(PlantMaintenanceTypes::class)->save($actor, $data + ['version' => $target?->version], $target);
        } else {
            $data = Validator::make($values, [
                'name' => ['required', 'string', 'max:120', 'regex:/\S/u'],
                'body' => ['required', 'string', 'max:2000', 'regex:/\S/u'],
                'is_archived' => ['sometimes', 'boolean'],
            ])->validate();
            app(CommentTemplateCatalog::class)->save($actor, $data + ['version' => $target?->version], $target);
        }
    }

    private function fields(Model $record): array
    {
        $fields = ['name' => (string) $record->name];
        if ($record instanceof MeasurementType) {
            return $fields + [
                'code' => (string) $record->code, 'nature' => $record->nature,
                'unit' => (string) $record->unit, 'decimal_places' => (string) $record->decimal_places,
                'description' => (string) $record->description,
            ];
        }
        if ($record instanceof PlantMaintenanceType) {
            return $fields;
        }
        if ($record instanceof EventType) {
            $fields['icon'] = $record->icon ?? 'journal';
            foreach (EventTypes::CONTEXTS as $context) {
                $fields['context_'.$context] = in_array($context, $record->contexts ?? EventTypes::CONTEXTS, true) ? 'true' : 'false';
            }
        } elseif ($record instanceof CommentTemplate) {
            $fields['body'] = (string) $record->body;
        } else {
            $fields['description'] = (string) $record->description;
        }
        $fields['is_archived'] = $record->is_archived ? 'true' : 'false';

        return $fields;
    }

    private function saveMeasurement(User $actor, ?MeasurementType $target, array $values): void
    {
        $values['code'] = Str::lower(trim($values['code'] ?? ''));
        if (isset($values['unit']) && blank($values['unit'])) {
            // Imported channels may store an empty unit. Keep it unchanged on a label edit.
            $values['unit'] = $target?->unit === '' ? '' : null;
        }
        $data = Validator::make($values, (new SaveMeasurementTypeRequest)->rules())->validate();

        // The web service has no revision column. Recheck under its user-then-type lock order.
        DB::transaction(function () use ($actor, $target, $data) {
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            abort_unless($current->session_version === $actor->session_version, 403);
            if ($target) {
                $locked = MeasurementType::whereKey($target->id)->lockForUpdate()->firstOrFail();
                abort_unless($this->identifier($locked) === $this->identifier($target), 409);
            }
            app(MeasurementTypeAdministration::class)->save($current, $data, $target);
        });
    }
}
