<?php

namespace App\Services\Native;

use App\Enums\EventCategory;
use App\Enums\EventSeverity;
use App\Models\EventEntry;
use App\Models\User;
use App\Services\EventJournal;
use App\Services\LocationAccess;
use Carbon\CarbonImmutable;
use Illuminate\Support\Str;

final class ServerDashboardJournal
{
    public function __construct(
        private EventJournal $journal,
        private LocationAccess $access,
        private ServerLocations $locations,
    ) {}

    public function read(User $actor, string $screen, string $id, array $criteria): array
    {
        if ($screen === 'serverJournalEvent') {
            abort_unless(Str::isUuid($id), 422);
            $event = EventEntry::with('author:id,name')->findOrFail($id);
            abort_unless($actor->can('view', $event), 403);

            return $this->entry($event);
        }

        $parts = explode('.', $id);
        $scope = array_shift($parts);
        abort_if($parts ? $scope === '' : $scope === 'all', 422);
        $scope = $scope === 'all' ? '' : $scope;
        $place = $scope === '' ? null : $this->locations->resolve($scope);
        abort_if($place && ! $actor->can('view', $place), 403);
        if ($place) {
            $criteria[$place->kind().'_id'] = $place->id;
        }
        $subject = $place->name ?? '';
        $filters = ['category' => 'all', 'severity' => 'all', 'days' => 'all'];
        $options = [
            'category' => array_column(EventCategory::cases(), 'value'),
            'severity' => array_column(EventSeverity::cases(), 'value'),
            'days' => ['7', '30'],
        ];
        if ($parts) {
            abort_unless(count($parts) === count($filters), 422);
            $filters = array_combine(array_keys($filters), $parts);
            foreach ($filters as $field => $value) {
                abort_unless($value === 'all' || in_array($value, $options[$field], true), 422);
                if ($value === 'all') {
                    continue;
                }
                if ($field === 'days') {
                    $now = CarbonImmutable::now(config('app.display_timezone') ?? 'UTC');
                    $criteria['date_from'] = $now->subDays((int) $value - 1)->startOfDay()->toISOString();
                    $criteria['date_to'] = $now->toISOString();
                } else {
                    $criteria[$field] = $value;
                }
            }
        }

        $rows = [];
        if ($screen === 'serverJournalFilters') {
            $rows[] = ['screen' => 'serverJournal', 'id' => $scope, 'label' => 'serverClearFilters'];
            foreach ($options as $field => $choices) {
                foreach ($choices as $choice) {
                    $selected = $filters[$field] === $choice;
                    $next = array_replace($filters, [$field => $selected ? 'all' : $choice]);
                    $rows[] = ['screen' => 'serverJournal', 'id' => ($scope ?: 'all').'.'.implode('.', $next),
                        'label' => self::label($choice), 'badge' => $selected ? 'serverSelected' : ''];
                }
            }

            return compact('subject', 'rows');
        }
        $rows[] = ['screen' => 'serverJournalFilters', 'id' => $id];
        foreach ($filters as $choice) {
            if ($choice !== 'all') {
                $rows[] = ['label' => self::label($choice), 'badge' => 'serverSelected'];
            }
        }
        $events = $this->journal->search($criteria);
        $this->access->prepare($actor, $events);
        foreach ($events as $entry) {
            if ($actor->can('view', $entry)) {
                $rows[] = ['screen' => 'serverJournalEvent', 'id' => $entry->id, ...self::header($entry)];
            }
        }

        return ['subject' => $subject, 'rows' => $rows, 'hasNext' => $events->hasMorePages(), 'searchable' => true];
    }

    private static function label(string $value): string
    {
        return match ($value) {
            '7' => 'serverTrendWeek',
            '30' => 'serverTrendMonth',
            default => 'server'.ucfirst($value),
        };
    }

    private static function header(EventEntry $event): array
    {
        return ['label' => self::label($event->category->value), 'name' => $event->title,
            'detail' => implode(' · ', array_filter([$event->event_type_snapshot['name'] ?? null,
                $event->subject_snapshot['deviceName'] ?? null, $event->subject_snapshot['name'] ?? null], filled(...))),
            'at' => $event->occurred_at->getTimestampMs(), 'badge' => self::label($event->severity->value),
            'warning' => $event->severity !== EventSeverity::Info];
    }

    private function entry(EventEntry $event): array
    {
        $rows = [self::header($event), ['label' => 'serverBody', 'detail' => $event->body]];
        if ($event->author) {
            $rows[] = ['label' => 'serverAuthor', 'name' => $event->author->name];
        }
        $location = $event->subject_snapshot['location'] ?? null;
        if ($location) {
            $rows[] = ['label' => 'plantLocation', 'detail' => implode(' › ', array_filter([
                $location['site']['name'] ?? null, $location['room']['name'] ?? null, $location['zone']['name'] ?? null,
            ], filled(...)))];
        }

        return ['rows' => $rows];
    }
}
