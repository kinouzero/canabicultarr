<?php

namespace App\Services\Native;

use App\Http\Requests\BatchUpdateStrainsRequest;
use App\Http\Requests\SaveStrainRequest;
use App\Models\LifecycleSetting;
use App\Models\Plant;
use App\Models\Strain;
use App\Models\User;
use App\Services\LifecycleDefinition;
use App\Services\LocationAccess;
use App\Services\StrainCatalog;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerStrains
{
    public const SCREENS = [
        'serverStrains', 'serverStrainBatch', 'serverStrain', 'serverAddStrain', 'serverEditStrain',
        'serverStrainDurations', 'serverStrainDuration', 'serverArchiveStrain', 'serverRestoreStrain',
    ];

    private const FIELDS = [
        'name' => 'serverName', 'classification' => 'classification',
        'is_triploid' => 'trait_triploid', 'is_f1' => 'trait_f1', 'seed_type' => 'seedType',
        'thc' => 'thc', 'cbd' => 'cbd', 'theoretical_yield' => 'theoreticalYield',
        'lineage' => 'lineage', 'aroma' => 'aroma', 'reported_effects' => 'reportedEffects',
        'source_url' => 'sourceUrl', 'notes' => 'notes',
    ];

    public function __construct(private StrainCatalog $catalog, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', Strain::class) ? [['screen' => 'serverStrains']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', Strain::class), 403);
        $batch = $screen === 'serverStrainBatch';
        if ($screen === 'serverStrains' || $batch) {
            abort_if($batch && ! $actor->can('updateAny', Strain::class), 403);
            abort_if($id !== '' || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
            if ($values !== null) {
                abort_if(! $batch || $page !== 1 || $search !== '', 422);

                return $this->updateBatch($actor, $values);
            }

            return $this->access->run($actor, fn () => $this->listing($actor, $page, $search, $batch));
        }
        abort_if($page !== 1 || $search !== '', 422);
        if ($screen === 'serverAddStrain') {
            abort_unless($actor->can('create', Strain::class), 403);
            abort_if($id !== '', 422);

            return $this->form($actor, null, $values);
        }
        if (in_array($screen, ['serverStrain', 'serverStrainDurations'], true)) {
            abort_if($values !== null || ! Str::isUuid($id), 422);
            $strain = Strain::findOrFail($id);
            abort_unless($actor->can('view', $strain), 403);

            return $screen === 'serverStrain'
                ? $this->access->run($actor, fn () => $this->detail($actor, $strain))
                : $this->durations($actor, $strain);
        }

        abort_unless($actor->can('updateAny', Strain::class), 403);
        $parts = explode(':', $id);
        abort_unless(count($parts) === ($screen === 'serverStrainDuration' ? 4 : 2) && Str::isUuid($parts[0]), 422);
        $strain = Strain::findOrFail($parts[0]);
        abort_unless($actor->can('update', $strain), 403);
        abort_unless((string) $strain->version === $parts[1], 409);

        return match ($screen) {
            'serverEditStrain' => $this->form($actor, $strain, $values),
            'serverStrainDuration' => $this->duration($actor, $strain, $parts[2], $parts[3], $values),
            'serverArchiveStrain', 'serverRestoreStrain' => $this->archive($actor, $strain, $screen === 'serverArchiveStrain', $values),
        };
    }

    private function listing(User $actor, int $page, string $search, bool $batch): array
    {
        $strains = $this->catalog->search(['page' => $page, 'per_page' => $batch ? 100 : 20, 'search' => $search, 'status' => 'all']);
        $panel = ['hasNext' => $strains->hasMorePages(), 'searchable' => true];
        if ($batch) {
            $subjects = [];
            foreach ($strains as $strain) {
                if ($actor->can('update', $strain)) {
                    $subjects['strain_'.$strain->id.'_'.$strain->version] = $strain->name;
                }
            }
            if (! $subjects) {
                return $panel;
            }

            return $panel + [
                'rows' => [['label' => 'serverStrainSelectionPage']],
                'subjects' => $subjects,
                'values' => array_fill_keys(array_keys(SaveStrainRequest::traitRules()), '') + array_fill_keys(array_keys($subjects), 'false'),
            ];
        }
        $rows = [];
        if ($page === 1 && $actor->can('create', Strain::class)) {
            $rows[] = ['screen' => 'serverAddStrain'];
        }
        if ($page === 1 && $actor->can('updateAny', Strain::class)) {
            $rows[] = ['screen' => 'serverStrainBatch'];
        }
        $covers = ServerCards::covers($actor, $strains->getCollection());
        foreach ($strains as $strain) {
            $rows[] = ['screen' => 'serverStrain', 'id' => $strain->id, 'name' => $strain->name,
                'card' => ServerCards::strain($actor, $strain),
                ...isset($covers[$strain->id]) ? ['thumbnail' => $covers[$strain->id]] : [],
                'badge' => $strain->is_archived ? 'serverArchived' : 'serverActive'];
        }

        return $panel + ['rows' => $rows];
    }

    private function updateBatch(User $actor, array $values): array
    {
        $traits = SaveStrainRequest::traitRules();
        $selection = array_diff_key($values, $traits);
        abort_if(array_diff_key($traits, $values) || count($selection) > 100, 422);
        $strains = $seen = [];
        foreach ($selection as $key => $value) {
            abort_unless(is_string($key) && preg_match('/^strain_([a-f0-9-]{36})_([1-9][0-9]{0,9})$/D', $key, $parts)
                && Str::isUuid($parts[1]) && ! isset($seen[$parts[1]]) && in_array($value, ['true', 'false'], true), 422);
            $seen[$parts[1]] = true;
            if ($value === 'true') {
                $strains[] = ['id' => $parts[1], 'version' => (int) $parts[2]];
            }
        }
        $changes = $this->fieldValues(array_intersect_key($values, $traits), batch: true);
        $data = Validator::make(compact('strains', 'changes'), (new BatchUpdateStrainsRequest)->rules())->validate();
        $this->catalog->updateTraits($actor, $data['strains'], $data['changes']);

        return ['saved' => true];
    }

    private function detail(User $actor, Strain $strain): array
    {
        $rows = [['label' => 'serverStrain', 'detail' => '#'.substr($strain->id, 0, 8),
            'badge' => $strain->is_archived ? 'serverArchived' : 'serverActive']];
        $editable = $actor->can('update', $strain);
        $id = $strain->id.':'.$strain->version;
        if ($editable) {
            $rows[] = ['screen' => 'serverEditStrain', 'id' => $id];
        }
        $rows[] = ['screen' => 'serverStrainDurations', 'id' => $strain->id];
        if ($actor->can('viewAny', Plant::class)) {
            $count = Plant::whereBelongsTo($strain)->count();
            if ($count > 0) {
                $rows[] = ['screen' => 'serverPlantList', 'id' => 'strain:'.$strain->id, 'detail' => (string) $count];
            }
        }
        $strain->load(['seedInventoryItem' => fn ($query) => $query->withSum('balances', 'quantity_units')]);
        $rows[0]['card'] = ServerCards::strain($actor, $strain);
        if ($thumbnail = ServerCards::covers($actor, collect([$strain]))[$strain->id] ?? null) {
            $rows[0]['thumbnail'] = $thumbnail;
        }
        if ($rows[0]['card']['seedStock'] !== null) {
            $stock = $strain->seedInventoryItem;
            $rows[] = ['screen' => 'serverItem', 'id' => $stock->id, 'label' => 'stockForStrain', 'name' => $stock->name,
                'detail' => $rows[0]['card']['seedStock']];
        }
        array_push($rows, ...ServerRecordPhotos::links($actor, $strain));
        array_push($rows, ...ServerStrainStock::links($actor, $strain));
        foreach (self::FIELDS as $key => $label) {
            $value = $strain->$key;
            if ($key === 'name' || blank($value)) {
                continue;
            }
            $rows[] = ['label' => $label, ...match (true) {
                $key === 'is_triploid', $key === 'is_f1' => ['badge' => $value ? 'yes' : 'no'],
                $key === 'seed_type' && in_array($value, Strain::SEED_TYPES, true),
                $key === 'classification' && in_array($value, ['indica', 'sativa', 'hybrid'], true) => ['badge' => 'trait_'.$value],
                default => ['detail' => (string) $value],
            }];
        }
        if ($editable) {
            $rows[] = ['screen' => $strain->is_archived ? 'serverRestoreStrain' : 'serverArchiveStrain', 'id' => $id];
        }

        return ['subject' => $strain->name, 'rows' => $rows];
    }

    private function form(User $actor, ?Strain $strain, ?array $values): array
    {
        if ($values === null) {
            $record = $strain ?? new Strain;
            $fields = [];
            foreach (self::FIELDS as $key => $_) {
                $fields[$key] = match ($key) {
                    'is_triploid', 'is_f1' => $record->$key ? 'true' : 'false',
                    default => (string) $record->$key,
                };
            }

            return ['subject' => $fields['name'], 'values' => $fields];
        }

        abort_if(array_diff_key($values, self::FIELDS) || array_diff_key(self::FIELDS, $values), 422);
        $validated = Validator::make($this->fieldValues($values), (new SaveStrainRequest)->rules())->validate();
        $this->catalog->save($actor, $validated + ['version' => $strain?->version], $strain);

        return ['saved' => true];
    }

    private function fieldValues(array $values, bool $batch = false): array
    {
        $data = [];
        foreach ($values as $key => $value) {
            abort_unless(is_string($value), 422);
            $value = trim($value);
            if ($batch && $value === '') {
                continue;
            }
            $data[$key] = match ($key) {
                'is_triploid', 'is_f1' => match ($value) {
                    'true' => true, 'false' => false, default => abort(422),
                },
                'classification', 'seed_type' => $value === '' || ($batch && $value === 'clear') ? null : $value,
                'theoretical_yield' => $value === '' ? null : str_replace(',', '.', $value),
                default => $value === '' ? null : $value,
            };
        }

        return $data;
    }

    private function archive(User $actor, Strain $strain, bool $archive, ?array $values): array
    {
        abort_if($strain->is_archived === $archive, 409);
        if ($values === null) {
            return ['subject' => $strain->name, 'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        $this->catalog->save($actor, ['version' => $strain->version, 'is_archived' => $archive], $strain);

        return ['saved' => true];
    }

    private function stageLabel(string $key): array
    {
        if ($key === 'flush') {
            return ['label' => 'flushDays'];
        }
        $name = LifecycleDefinition::stage($key)['name'] ?? null;

        return ! filled($name) && in_array($key, array_column(LifecycleDefinition::defaults(), 'id'), true)
            ? ['label' => $key] : ['name' => $name ?: $key];
    }

    private function durations(User $actor, Strain $strain): array
    {
        $settings = LifecycleDefinition::settings();
        $editable = $actor->can('update', $strain);
        $rows = [];
        foreach (LifecycleDefinition::durationKeys() as $key) {
            $override = $strain->duration_overrides[$key] ?? null;
            $days = $override ?? $settings->durations[$key] ?? null;
            $row = $this->stageLabel($key) + [
                'detail' => (string) $days,
                'badge' => $override !== null ? 'serverDurationOverride' : ($days === null ? 'serverUnlimited' : 'inheritedDays'),
            ];
            if ($editable) {
                $row += ['screen' => 'serverStrainDuration', 'id' => implode(':', [$strain->id, $strain->version, $settings->version, $key])];
            }
            $rows[] = $row;
        }

        return ['subject' => $strain->name, 'rows' => $rows];
    }

    private function duration(User $actor, Strain $strain, string $revision, string $key, ?array $values): array
    {
        $settings = LifecycleDefinition::settings();
        abort_unless((string) $settings->version === $revision, 409);
        abort_unless(in_array($key, LifecycleDefinition::durationKeys(), true), 422);
        if ($values === null) {
            $default = $settings->durations[$key] ?? null;

            return ['subject' => $strain->name, 'rows' => [
                $this->stageLabel($key) + ['detail' => (string) $default, 'badge' => $default === null ? 'serverUnlimited' : 'inheritedDays'],
            ], 'values' => ['days' => (string) ($strain->duration_overrides[$key] ?? '')]];
        }
        abort_unless(array_keys($values) === ['days'] && is_string($values['days']), 422);
        $days = trim($values['days']);
        $rule = (new SaveStrainRequest)->rules()['duration_overrides.'.$key];
        $data = Validator::make(['days' => $days === '' ? null : $days], ['days' => $rule])->validate();
        $overrides = $strain->duration_overrides ?? [];
        $overrides[$key] = $data['days'];
        DB::transaction(function () use ($actor, $strain, $revision, $overrides) {
            // Match the catalog lock order and keep the selected stage stable until commit.
            User::whereKey($actor->id)->lockForUpdate()->firstOrFail(['id']);
            $current = LifecycleSetting::whereKey(1)->sharedLock()->value('version');
            abort_unless((string) $current === $revision, 409);
            $this->catalog->save($actor, ['version' => $strain->version, 'duration_overrides' => $overrides], $strain);
        });

        return ['saved' => true];
    }
}
