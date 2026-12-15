<?php

namespace App\Services;

use App\Enums\AssetCategory;
use App\Enums\AssetStatus;
use App\Models\Asset;
use App\Models\DeviceCommand;
use Carbon\CarbonImmutable;
use DateTimeZone;

class AssetScheduleOverview
{
    public function read(array $filters): array
    {
        $now = CarbonImmutable::now('UTC')->startOfMinute();
        $latest = DeviceCommand::whereColumn('asset_id', 'assets.id')->whereNotNull('schedule_key')
            ->latest('created_at')->orderByDesc('id')->select('id')->limit(1);
        app(LocationAccess::class)->commandHistory($latest);
        $query = Asset::with(Asset::locationRelations())->whereIn('category', AssetCategory::POWER_CONTROLLED)
            ->whereNotNull('power_control')->where('power_control->mode', 'auto')->select('assets.*')
            ->addSelect(['last_scheduled_command_id' => $latest]);
        foreach (['status', 'category'] as $filter) {
            if (! empty($filters[$filter])) {
                $query->where($filter, $filters[$filter]);
            }
        }
        if (($search = trim($filters['search'] ?? '')) !== '') {
            $pattern = '%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], mb_strtolower($search)).'%';
            $query->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern]);
        }
        $page = CollectionSorting::apply($query, $filters['sort'] ?? null, AssetAdministration::SORT_COLUMNS)
            ->paginate(CollectionPagination::size($filters));
        $commands = DeviceCommand::whereKey($page->getCollection()->pluck('last_scheduled_command_id')->filter())->get()->keyBy('id');
        $control = app(AssetPowerControl::class);
        $rows = $page->getCollection()->map(function (Asset $asset) use ($now, $commands, $control) {
            $settings = $asset->power_control;
            $last = $commands->get($asset->last_scheduled_command_id);

            return [
                'id' => $asset->id, 'name' => $asset->name, 'category' => $asset->category->value,
                'status' => $asset->status->value, 'locations' => $asset->locationList(),
                'provider' => $settings['provider'], 'onAt' => $settings['on_at'], 'offAt' => $settings['off_at'],
                'timezone' => $settings['timezone'],
                'next' => $asset->status === AssetStatus::Active ? $this->next($settings, $now) : null,
                'last' => $last ? $control->result($last) : null,
            ];
        });

        return ['data' => $rows, 'meta' => [
            'current_page' => $page->currentPage(), 'last_page' => $page->lastPage(),
            'per_page' => $page->perPage(), 'total' => $page->total(),
        ]];
    }

    private function next(array $settings, CarbonImmutable $now): ?array
    {
        $zone = new DateTimeZone($settings['timezone']);
        $day = $now->setTimezone($zone)->format('Y-m-d');
        $base = CarbonImmutable::parse($day, 'UTC');
        $next = null;
        foreach (['on_at' => true, 'off_at' => false] as $key => $isOn) {
            for ($offset = 0; $offset < 3; $offset++) {
                $wallTime = $base->addDays($offset)->format('Y-m-d').' '.$settings[$key];
                $epoch = CarbonImmutable::parse($wallTime, 'UTC')->timestamp;
                $offsets = array_unique(array_column($zone->getTransitions($epoch - 86400, $epoch + 86400) ?: [], 'offset'));
                $matching = array_filter(array_map(fn ($shift) => $epoch - $shift, $offsets),
                    fn ($timestamp) => CarbonImmutable::createFromTimestampUTC($timestamp)->setTimezone($zone)->format('Y-m-d H:i') === $wallTime);
                // The scheduler uses one slot per local day and time, including the repeated DST hour.
                if (! $matching || ($timestamp = min($matching)) <= $now->timestamp) {
                    continue;
                }
                if (! $next || $timestamp < $next['timestamp']) {
                    $next = ['timestamp' => $timestamp, 'at' => CarbonImmutable::createFromTimestampUTC($timestamp)->toISOString(), 'isOn' => $isOn];
                }
                break;
            }
        }

        return $next ? ['at' => $next['at'], 'isOn' => $next['isOn']] : null;
    }
}
