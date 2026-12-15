<?php

namespace App\Http\Controllers;

use App\Services\RecycleBin;
use Carbon\CarbonImmutable;
use Illuminate\Http\Request;

class RecycleController extends Controller
{
    public function index(Request $request, RecycleBin $bin)
    {
        $data = $request->validate(['page' => 'sometimes|integer|between:1,100000']);

        return $bin->visible($request->user())->orderByDesc('removed_at')->orderByDesc('id')
            ->paginate(15, ['id', 'kind', 'name', 'removed_at'], 'page', $data['page'] ?? 1)
            ->through(fn ($row) => ['id' => $row->id, 'kind' => $row->kind, 'name' => $row->name, 'at' => CarbonImmutable::parse($row->removed_at)->toISOString()]);
    }

    public function restore(Request $request, string $id, RecycleBin $bin)
    {
        $bin->restore($request->user(), $id);

        return response()->noContent();
    }
}
