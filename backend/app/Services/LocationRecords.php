<?php

namespace App\Services;

use App\Models\Document;
use App\Models\EventEntry;
use App\Models\Location;
use App\Models\Measurement;
use App\Models\Plant;
use App\Models\PlantEvent;
use App\Models\Room;
use App\Models\Zone;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\DB;

class LocationRecords
{
    public function __construct(private ?Location $location) {}

    public function plants(): Builder
    {
        $plants = Plant::query();
        if (! $this->location) {
            return $plants;
        }
        $id = $this->location->id;

        return $plants->where(fn ($query) => match ($this->location->kind()) {
            'site' => $query->where('site_id', $id)->orWhereHas('room', fn ($room) => $room->where('site_id', $id))->orWhereHas('zone.room', fn ($room) => $room->where('site_id', $id)),
            'room' => $query->where('room_id', $id)->orWhereHas('zone', fn ($zone) => $zone->where('room_id', $id)),
            'zone' => $query->where('zone_id', $id),
        });
    }

    public function actions(): Builder
    {
        $query = PlantEvent::query();
        if ($this->location) {
            $query->where('snapshot->location->'.$this->location->kind().'->id', $this->location->id);
        }

        return $query;
    }

    public function documents(): Builder
    {
        $files = Document::where('is_archived', false);
        if (! $this->location) {
            return $files;
        }

        // Photos selected from the library may only be linked through a gallery or an action.
        $id = $this->location->id;
        $kind = $this->location->kind();
        $links = DB::table('plant_event_documents')->select('document_id')->whereIn('plant_event_id', $this->actions()->select('plant_events.id'))
            ->unionAll(DB::table('plant_photos')->select('document_id')->whereIn('plant_id', $this->plants()->select('plants.id')));
        if ($kind === 'site') {
            $links->unionAll(DB::table('site_photos')->select('document_id')->where('site_id', $id));
        }
        $zones = Zone::select('zones.id');
        if ($kind === 'zone') {
            $zones->whereKey($id);
        } else {
            $rooms = Room::where($kind === 'site' ? 'site_id' : 'id', $id)->select('rooms.id');
            $links->unionAll(DB::table('room_photos')->select('document_id')->whereIn('room_id', $rooms));
            $zones->whereIn('room_id', $rooms);
        }
        $links->unionAll(DB::table('zone_photos')->select('document_id')->whereIn('zone_id', $zones));

        return $files->where(fn ($q) => $this->atLocation($q)->orWhere(fn ($library) => $library->whereNull('subject_snapshot')->whereIn('documents.id', $links)));
    }

    public function journal(): Builder
    {
        return $this->atLocation(EventEntry::query());
    }

    public function readings(): Builder
    {
        return $this->atLocation(Measurement::without('assignmentContext'), true);
    }

    private function atLocation(Builder $query, bool $measurement = false): Builder
    {
        if (! $this->location) {
            return $query;
        }
        $kind = $this->location->kind();
        $id = $this->location->id;
        $context = $measurement ? 'asset_context_id' : 'subject_snapshot->assetContextId';
        $snapshot = $measurement ? 'location_snapshot' : 'subject_snapshot->location';
        $placements = DB::table('asset_context_locations')->select('asset_context_id');
        // A shared device must never carry another site's data into an archive.
        $outside = (clone $placements)->where(fn ($q) => $q->whereNull($kind.'_id')->orWhere($kind.'_id', '!=', $id));
        $inside = $placements->where($kind.'_id', $id)->whereNotIn('asset_context_id', $outside);
        if (! $measurement) {
            $inside->select(DB::raw('CAST(asset_context_id AS VARCHAR)'));
            $context = DB::raw('CAST('.DB::connection()->getQueryGrammar()->wrap($context).' AS VARCHAR)');
        }

        return $query->where(fn ($q) => $q->where(fn ($legacy) => $legacy->whereNull($context)->where($snapshot.'->'.$kind.'->id', $id))->orWhereIn($context, $inside));
    }
}
