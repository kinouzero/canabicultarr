<?php

namespace App\Services;

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Validation\ValidationException;

final class LocationGrants
{
    private const TABLES = ['site' => 'sites', 'room' => 'rooms', 'zone' => 'zones'];

    public static function normalize(array $entries): array
    {
        $unique = [];
        foreach ($entries as $entry) {
            $type = $entry['type'] ?? '';
            $id = strtolower($entry['id'] ?? '');
            if (! isset(self::TABLES[$type]) || ! Str::isUuid($id)) {
                throw ValidationException::withMessages(['location_access' => ['locationAccess.errors.invalidSelection']]);
            }
            $unique[$type.':'.$id] = ['type' => $type, 'id' => $id];
        }
        if (count(self::names($unique)) !== count($unique)) {
            throw ValidationException::withMessages(['location_access' => ['locationAccess.errors.invalidSelection']]);
        }
        ksort($unique);

        return array_values($unique);
    }

    public static function describe(array $entries): array
    {
        $names = self::names($entries);

        return array_map(fn ($entry) => [...$entry, 'name' => $names[$entry['type'].':'.$entry['id']] ?? ''], $entries);
    }

    private static function byType(array $entries): array
    {
        $ids = array_fill_keys(array_keys(self::TABLES), []);
        foreach ($entries as $entry) {
            $ids[$entry['type']][] = $entry['id'];
        }

        return $ids;
    }

    private static function names(array $entries): array
    {
        $names = [];
        foreach (self::byType($entries) as $type => $ids) {
            foreach (array_chunk($ids, 250) as $batch) {
                foreach (DB::table(self::TABLES[$type])->whereIn('id', $batch)->pluck('name', 'id') as $id => $name) {
                    $names[$type.':'.$id] = $name;
                }
            }
        }

        return $names;
    }

    public static function sets(array $entries): array
    {
        $direct = self::byType($entries);
        $sites = $direct['site'];
        // Keep inheritance inside SQL: bindings depend on explicit grants, not descendants.
        $rooms = DB::table('rooms')->select('id')->whereIn('id', $direct['room'])->orWhereIn('site_id', $sites);
        $zones = DB::table('zones')->leftJoin('rooms as access_rooms', 'access_rooms.id', '=', 'zones.room_id')
            ->select('zones.id')->whereIn('zones.id', $direct['zone'])
            ->orWhereIn('zones.room_id', $direct['room'])->orWhereIn('access_rooms.site_id', $sites);
        // Navigation adds ancestors of direct grants, not ancestors of another inherited query.
        $navRooms = (clone $rooms)
            ->orWhereIn('id', DB::table('zones')->select('room_id')->whereIn('id', $direct['zone']));
        $navSites = DB::table('sites')->select('id')->whereIn('id', $sites)
            ->orWhereIn('id', DB::table('rooms')->select('site_id')->whereIn('id', $direct['room']))
            ->orWhereIn('id', DB::table('zones')->join('rooms', 'rooms.id', '=', 'zones.room_id')
                ->select('rooms.site_id')->whereIn('zones.id', $direct['zone']));

        return ['site' => $sites, 'room' => $rooms, 'zone' => $zones, 'nav_site' => $navSites, 'nav_room' => $navRooms, 'direct' => $direct];
    }
}
