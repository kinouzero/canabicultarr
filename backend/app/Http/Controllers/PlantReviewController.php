<?php

namespace App\Http\Controllers;

use App\Models\Plant;
use App\Services\PlantArchive;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Gate;

class PlantReviewController extends Controller
{
    public function lineage(Request $request, Plant $plant): array
    {
        Gate::authorize('view', $plant);
        $data = $request->validate(['depth' => 'sometimes|integer|between:1,5']);
        $depth = $data['depth'] ?? 4;
        $parents = [];
        $children = [];
        $seen = [$plant->id => true];
        $cursor = $plant;
        $missing = false;
        for ($level = 1; $level <= $depth && $cursor->is_cutting; $level++) {
            $cursor = $cursor->sourcePlant()->with('strain:id,name')->first();
            if (! $cursor || isset($seen[$cursor->id])) {
                $missing = true;
                break;
            }
            $seen[$cursor->id] = true;
            $parents[] = ['id' => $cursor->id, 'name' => $cursor->displayName(), 'depth' => $level];
        }
        $front = [$plant->id];
        $limit = 80;
        $partial = false;
        for ($level = 1; $level <= $depth && $front; $level++) {
            $rows = Plant::with('strain:id,name')->whereIn('source_plant_id', $front)->whereNotIn('id', array_keys($seen))
                ->orderBy('source_plant_id')->orderBy('name_key')->orderBy('id')->limit($limit + 1)->get();
            $front = [];
            foreach ($rows as $row) {
                if (! $limit) {
                    $partial = true;
                    break 2;
                }
                $front[] = $row->id;
                $seen[$row->id] = true;
                $children[] = ['id' => $row->id, 'name' => $row->displayName(), 'depth' => $level, 'parentId' => $row->source_plant_id];
                $limit--;
            }
        }

        return ['data' => ['parents' => $parents, 'children' => $children, 'missing' => $missing, 'partial' => $partial, 'depth' => $depth]];
    }

    public function archive(Plant $plant, PlantArchive $report): array
    {
        Gate::authorize('view', $plant);
        abort_unless($plant->phase === 'archived', 404);

        return ['data' => $report->read($plant)];
    }
}
