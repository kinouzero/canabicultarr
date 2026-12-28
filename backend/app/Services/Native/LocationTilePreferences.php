<?php

namespace App\Services\Native;

use App\Models\User;
use App\Services\UiPreferences;
use Illuminate\Support\Str;
use RedisException;

final class LocationTilePreferences
{
    public function __construct(private UiPreferences $preferences) {}

    public function state(User $actor, string $context, array $defaultIds): array
    {
        $snapshot = $this->snapshot($actor, $context, $defaultIds);
        if ($snapshot === null) {
            // Let users read measurements during a Redis outage, but hide editing controls.
            return ['ordered' => $defaultIds, 'visible' => $defaultIds, 'revision' => '', 'custom' => false];
        }

        return $this->project($actor, $context, $defaultIds, $snapshot);
    }

    public function save(User $actor, string $context, array $defaultIds, string $revision, ?array $visible): void
    {
        $snapshot = $this->snapshot($actor, $context, $defaultIds) ?? abort(503);
        $state = $this->project($actor, $context, $defaultIds, $snapshot);
        abort_unless($state['revision'] === $revision, 409);

        if ($visible === null) {
            $changes = array_fill_keys(array_keys($snapshot), null);
        } else {
            abort_unless(array_is_list($visible) && count($visible) <= count($defaultIds), 422);
            $available = array_fill_keys($defaultIds, true);
            $selected = [];
            foreach ($visible as $id) {
                abort_unless(is_string($id) && isset($available[$id]) && ! isset($selected[$id]), 422);
                $selected[$id] = true;
            }

            // Preserve the hidden tiles' positions. Toggling visibility alone never rewrites ranks.
            $changes = [];
            $ordered = $state['ordered'];
            $previous = array_fill_keys($state['visible'], true);
            $next = 0;
            foreach ($ordered as $index => $id) {
                $show = isset($selected[$id]);
                if ($show !== isset($previous[$id])) {
                    $changes[self::visibility($context, $id)] = $show;
                }
                if ($show) {
                    $ordered[$index] = $visible[$next++];
                }
            }
            if ($ordered !== $state['ordered']) {
                foreach ($ordered as $rank => $id) {
                    $changes[self::rank($context, $id)] = $rank;
                }
            }
        }

        try {
            $this->preferences->updateSnapshot($actor, $snapshot, $changes);
        } catch (RedisException) {
            abort(503);
        }
    }

    private function snapshot(User $actor, string $context, array $defaultIds): ?array
    {
        abort_unless(preg_match('/^dashboard:[A-Za-z0-9:_-]{1,160}$/D', $context)
            && array_is_list($defaultIds) && count($defaultIds) <= ChannelDisplay::LIMIT, 422);
        $keys = [];
        foreach ($defaultIds as $id) {
            abort_unless(is_string($id) && Str::isUuid($id), 422);
            $keys[] = self::visibility($context, $id);
            $keys[] = self::rank($context, $id);
        }
        abort_unless(count(array_unique($defaultIds)) === count($defaultIds), 422);

        if (config('database.redis.client') === 'phpredis' && ! extension_loaded('redis')) {
            return null;
        }
        try {
            return $this->preferences->snapshot($actor, $keys);
        } catch (RedisException) {
            return null;
        }
    }

    private function project(User $actor, string $context, array $defaultIds, array $snapshot): array
    {
        $ranks = [];
        foreach ($defaultIds as $id) {
            $rank = json_decode($snapshot[self::rank($context, $id)]);
            $ranks[$id] = (is_int($rank) || is_float($rank)) && is_finite($rank) ? $rank : INF;
        }
        // LocationReadings.vue sorts numeric ranks stably and hides only explicit boolean false.
        $ordered = $defaultIds;
        usort($ordered, fn ($left, $right) => $ranks[$left] <=> $ranks[$right]);
        $visible = array_filter($ordered, fn ($id) => $snapshot[self::visibility($context, $id)] !== 'false');
        $revision = hash('sha256', json_encode([$actor->uuid, $context, $snapshot], JSON_THROW_ON_ERROR));

        return ['ordered' => $ordered, 'visible' => array_values($visible), 'revision' => substr($revision, 0, 16),
            'custom' => count(array_filter($snapshot, 'strlen')) > 0];
    }

    private static function visibility(string $context, string $id): string
    {
        return "culture:dashboard-tiles:{$context}:{$id}";
    }

    private static function rank(string $context, string $id): string
    {
        return "culture:dashboard-tile-order:{$context}:{$id}";
    }
}
