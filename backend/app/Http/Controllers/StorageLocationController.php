<?php

namespace App\Http\Controllers;

use App\Enums\DelegatedPermission;
use App\Http\Requests\ListInventoryRequest;
use App\Http\Requests\SaveStorageLocationRequest;
use App\Http\Resources\StorageLocationResource;
use App\Models\StorageLocation;
use App\Services\CollectionPagination;
use App\Services\InventoryLocations;
use Illuminate\Support\Str;

class StorageLocationController extends Controller
{
    public function index(ListInventoryRequest $request)
    {
        $query = StorageLocation::query()->orderBy('name')->orderBy('id');
        if ($request->input('state', 'active') !== 'all') {
            $query->where('is_archived', $request->input('state') === 'archived');
        }
        if ($search = trim($request->input('search', ''))) {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search)).'%';
            $query->whereRaw("LOWER(name) LIKE ? ESCAPE '!'", [$pattern]);
        }

        return StorageLocationResource::collection($query->paginate(CollectionPagination::size($request->validated())))
            ->additional(['canManage' => $request->user()->hasOperationalPermission(DelegatedPermission::Inventory) && ! app(InventoryLocations::class)->restricted($request->user())]);
    }

    public function show(StorageLocation $location)
    {
        return new StorageLocationResource($location);
    }

    public function store(SaveStorageLocationRequest $request)
    {
        return $this->save($request);
    }

    public function update(SaveStorageLocationRequest $request, StorageLocation $location)
    {
        return $this->save($request, $location);
    }

    private function save(SaveStorageLocationRequest $request, ?StorageLocation $target = null)
    {
        $location = app(InventoryLocations::class)->save($request->user(), $request->validated(), $target);

        return (new StorageLocationResource($location))->response()->setStatusCode($target ? 200 : 201);
    }
}
