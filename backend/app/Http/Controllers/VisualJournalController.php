<?php

namespace App\Http\Controllers;

use App\Models\EventEntry;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\Zone;
use App\Services\LocationRecords;
use Carbon\CarbonImmutable;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;

class VisualJournalController extends Controller
{
    public function __invoke(Request $request)
    {
        Gate::authorize('viewAny', EventEntry::class);
        $input = $request->validate([
            'day' => 'required|date_format:Y-m-d', 'timezone' => 'sometimes|timezone',
            'location_kind' => 'required_with:location_id|in:site,room,zone', 'location_id' => 'required_with:location_kind|uuid',
            'page' => 'sometimes|integer|between:1,100000',
        ]);
        $class = match ($input['location_kind'] ?? null) {
            'site' => Site::class,'room' => Room::class,'zone' => Zone::class,default => null,
        };
        $records = new LocationRecords($class ? $class::findOrFail($input['location_id']) : null);
        $start = CarbonImmutable::parse($input['day'], config('app.display_timezone') ?: ($input['timezone'] ?? 'UTC'))->startOfDay();
        $from = $start->utc();
        $until = $start->addDay()->startOfDay()->utc();
        $range = fn ($q, $col) => $q->where($col, '>=', $from)->where($col, '<', $until)->toBase();
        $rows = $range($records->documents()->where('format', 'image')->whereIn('media_type', ['image/jpeg', 'image/webp', 'image/png']), 'created_at')
            ->selectRaw("id,created_at AS at,'photo' AS kind,id AS target,title,NULL AS detail")
            ->unionAll($range($records->journal(), 'occurred_at')->selectRaw("id,occurred_at,'entry',id,title,NULL"))
            ->unionAll($range($records->actions(), 'occurred_at')->selectRaw("id,occurred_at,'plant',plant_id,NULL,kind"))
            ->unionAll($range($records->readings(), 'observed_at')->selectRaw("id,observed_at,'reading',sensor_id,NULL,CAST(value AS VARCHAR) || ' ' || COALESCE(unit,'')"));
        $page = DB::query()->fromSub($rows, 'activity')->orderByDesc('at')->orderBy('kind')->orderBy('id')->paginate(24, ['*'], 'page', $input['page'] ?? 1);
        $plants = Plant::with('strain:id,name')->whereKey($page->getCollection()->where('kind', 'plant')->pluck('target'))->get()->keyBy('id');
        $channels = Sensor::whereKey($page->getCollection()->where('kind', 'reading')->pluck('target'))->pluck('name', 'id');

        return $page->through(function ($item) use ($plants, $channels) {
            $item->at = CarbonImmutable::parse($item->at)->toISOString();
            if ($item->kind === 'plant') {
                $item->title = $plants->get($item->target)?->displayName();
            }
            if ($item->kind === 'reading') {
                $item->title = $channels->get($item->target);
            }
            if (! $item->title) {
                $item->target = null;
            }

            return $item;
        });
    }
}
