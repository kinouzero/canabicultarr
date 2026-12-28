<?php

namespace App\Services\Native;

use App\Http\Requests\SavePlantRequest;
use App\Models\Plant;
use App\Models\User;
use App\Services\LifecycleDefinition;
use App\Services\LocationAccess;
use App\Services\PlantChanges;
use App\Services\PlantTracking;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerPlantRecords
{
    public const SCREENS = ['serverCuttings', 'serverTakeCuttings', 'serverMarkMother', 'serverEndMother', 'serverDeletePlant'];

    public function __construct(
        private ServerPlants $plants, private LocationAccess $access, private PlantTracking $tracking,
    ) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public static function forPlant(User $actor, Plant $plant): array
    {
        $rows = [];
        if ($plant->source_plant_id && ($parent = $plant->sourcePlant) && $actor->can('view', $parent)) {
            $rows[] = ['screen' => 'serverPlant', 'label' => 'serverSourcePlant', 'id' => $parent->id, 'name' => $parent->displayName()];
        }
        if ($plant->cuttings()->exists()) {
            $rows[] = ['screen' => 'serverCuttings', 'id' => $plant->id];
        }
        $key = $plant->id.':'.$plant->version;
        if ($plant->phase === 'growth' && $actor->can('update', $plant)) {
            $cutting = LifecycleDefinition::stage('cutting');
            if ($plant->is_mother || $cutting) {
                $rows[] = ['screen' => $plant->is_mother ? 'serverEndMother' : 'serverMarkMother', 'id' => $key];
            }
            if ($cutting && ! $plant->strain->is_archived) {
                $rows[] = ['screen' => 'serverTakeCuttings', 'id' => $key.':'.Str::uuid()];
            }
        }
        if ($actor->can('delete', $plant)) {
            $rows[] = ['screen' => 'serverDeletePlant', 'id' => $key, 'warning' => true];
        }

        return $rows;
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values, ?string $occurredAt = null): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 422);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $page, $search, $values, $occurredAt) {
            if ($screen === 'serverCuttings') {
                abort_if($values !== null, 422);
                $plant = $this->plants->plant($actor, $id);

                return $this->plants->plantRows($actor, Plant::where('source_plant_id', $plant->id),
                    ['page' => $page, 'search' => trim($search)], $plant->displayName());
            }
            $cutting = $screen === 'serverTakeCuttings';
            $delete = $screen === 'serverDeletePlant';
            $parts = explode(':', $id);
            abort_unless($page === 1 && $search === '' && count($parts) === ($cutting ? 3 : 2)
                && preg_match('/^[1-9]\d{0,9}$/D', $parts[1]) && (! $cutting || Str::isUuid($parts[2])), 422);

            return DB::transaction(function () use ($actor, $screen, $parts, $cutting, $delete, $values, $occurredAt) {
                $changes = app(PlantChanges::class);
                $user = $values === null ? $actor : $changes->lockActor($actor);
                $plant = $this->plants->plant($user, $parts[0], lock: $values !== null);
                abort_unless($user->can($delete ? 'delete' : 'update', $plant), 403);
                $changes->assertVersion($plant, (int) $parts[1]);
                if (! $delete) {
                    abort_unless($plant->phase === 'growth', 409);
                    abort_if(! $cutting && $plant->is_mother !== ($screen === 'serverEndMother'), 409);
                }
                $fields = $cutting ? ['amount' => '1', 'prefix' => '', 'confirm' => 'false'] : ['confirm' => 'false'];
                if ($values === null) {
                    $rows = match ($screen) {
                        'serverTakeCuttings' => [['label' => 'strain', 'name' => $plant->strain->name],
                            ['label' => 'plantLocation', 'detail' => ServerPlants::location($plant)]],
                        'serverDeletePlant' => [['label' => 'serverDeletePlantWarning', 'warning' => true]],
                        'serverMarkMother' => [['label' => 'serverMotherExplanation']],
                        default => [['label' => 'serverEndMotherExplanation']],
                    };

                    return ['subject' => $plant->displayName(), 'rows' => $rows, 'values' => $fields];
                }
                abort_unless(($values['confirm'] ?? null) === 'true' && count($values) === count($fields)
                    && ! array_diff_key($values, $fields), 422);
                if ($delete) {
                    $this->tracking->delete($user, $plant, $plant->version);
                } elseif ($cutting) {
                    $place = $plant->zone ?? $plant->room ?? $plant->site;
                    abort_unless($place && $user->can('view', $place), 403);
                    $input = ['source_plant_id' => $plant->id, 'strain_id' => $plant->strain_id,
                        'location' => ['type' => $place->kind(), 'id' => $place->id], 'use_selected_location' => true,
                        'request_id' => $parts[2], 'name' => $values['prefix'], 'started_at' => $occurredAt];
                    if ($values['amount'] !== '1') {
                        $input['batch_size'] = $values['amount'];
                    }
                    $this->tracking->createBatch($user, Validator::make($input, SavePlantRequest::plantRules(editing: false, hasSource: true))->validate());
                } else {
                    $this->tracking->update($user, $plant, ['version' => $plant->version, 'is_mother' => $screen === 'serverMarkMother']);
                }

                return ['saved' => true];
            });
        });
    }
}
