<?php

namespace App\Services;

use App\Models\User;
use Illuminate\Support\Facades\Redis;
use Illuminate\Support\Str;
use Illuminate\Validation\ValidationException;

class UiPreferences
{
    public const MAX_FIELDS = 4096;

    public const MAX_BYTES = 1048576;

    private const PINS = 'measurements:pins';

    public function read(User $user): array
    {
        return array_map(fn (string $value) => json_decode($value, true, flags: JSON_THROW_ON_ERROR), Redis::hgetall($this->key($user)));
    }

    public function update(User $user, array $entries): void
    {
        $values = [];
        foreach ($entries as $entry) {
            $values[$entry['key']] = json_encode($entry['value'] ?? '', JSON_THROW_ON_ERROR);
        }
        $this->write($user, $values);
    }

    /** Capture only the requested fields. A missing field is distinct from any JSON value. */
    public function snapshot(User $user, array $keys): array
    {
        if (! $keys) {
            return [];
        }

        return array_combine($keys, array_map('strval', Redis::hmget($this->key($user), $keys)));
    }

    /** Compare every field in the snapshot, including unchanged ones. Null removes a stored override. */
    public function updateSnapshot(User $user, array $snapshot, array $changes): void
    {
        abort_if(array_diff_key($changes, $snapshot), 422);
        $values = [];
        foreach ($changes as $key => $value) {
            $encoded = $value === null ? '' : json_encode($value, JSON_THROW_ON_ERROR);
            if ($snapshot[$key] !== $encoded) {
                $values[$key] = $encoded;
            }
        }
        abort_unless($this->write($user, $values, $snapshot), 409);
    }

    public function pinnedChannels(User $user): array
    {
        return $this->channelIds((string) Redis::hget($this->key($user), self::PINS));
    }

    private function channelIds(string $raw): array
    {
        $ids = json_decode($raw, true);
        if (! is_array($ids) || ! array_is_list($ids)) {
            return [];
        }

        $ids = array_filter($ids, fn ($id) => is_string($id) && Str::isUuid($id));

        return array_slice(array_unique(array_map('strtolower', $ids)), -100);
    }

    public function setChannelPin(User $user, string $id, bool $pinned): void
    {
        // Retry against the latest web or native selection instead of replacing it with a stale list.
        for ($attempt = 0; $attempt < 3; $attempt++) {
            $raw = (string) Redis::hget($this->key($user), self::PINS);
            $ids = $this->channelIds($raw);
            if (in_array($id, $ids, true) === $pinned) {
                return;
            }
            $next = $pinned ? array_slice([...$ids, $id], -100) : array_values(array_diff($ids, [$id]));
            if ($this->write($user, [self::PINS => json_encode($next, JSON_THROW_ON_ERROR)], [self::PINS => $raw])) {
                return;
            }
        }
        abort(409);
    }

    private function write(User $user, array $values, array $expected = []): bool
    {
        // Enforce the account budget atomically across concurrent independent field updates.
        $arguments = [];
        foreach ($expected as $key => $value) {
            array_push($arguments, $key, $value);
        }
        foreach ($values as $key => $value) {
            array_push($arguments, $key, $value);
        }
        $saved = Redis::eval(<<<'LUA'
local start = 4 + 2 * tonumber(ARGV[3])
for i = 4, start - 1, 2 do
    if (redis.call('HGET', KEYS[1], ARGV[i]) or '') ~= ARGV[i + 1] then return -1 end
end
if start > #ARGV then return 1 end
local fields = redis.call('HLEN', KEYS[1])
local bytes = fields == 0 and 0 or tonumber(redis.call('GET', KEYS[2]))
-- Initialize accounting once after a metadata eviction, preserving existing preferences.
if not bytes then
    local rows = redis.call('HGETALL', KEYS[1])
    bytes = 0
    for i = 1, #rows, 2 do bytes = bytes + #rows[i] + #rows[i + 1] end
end
local updates, removals = {}, {}
for i = start, #ARGV, 2 do
    local key, value = ARGV[i], ARGV[i + 1]
    local old = redis.call('HGET', KEYS[1], key)
    if old then
        fields = fields - 1
        bytes = bytes - #key - #old
    end
    if value == '' then
        removals[#removals + 1] = key
    else
        updates[#updates + 1] = key
        updates[#updates + 1] = value
        fields = fields + 1
        bytes = bytes + #key + #value
    end
end
if fields > tonumber(ARGV[1]) or bytes > tonumber(ARGV[2]) then return 0 end
if #updates > 0 then redis.call('HSET', KEYS[1], unpack(updates)) end
if #removals > 0 then redis.call('HDEL', KEYS[1], unpack(removals)) end
if fields > 0 then redis.call('SET', KEYS[2], bytes) else redis.call('DEL', KEYS[2]) end
return 1
LUA, 2, $this->key($user), $this->key($user).':bytes', self::MAX_FIELDS, self::MAX_BYTES,
            count($expected), ...$arguments);
        if (! $saved) {
            throw ValidationException::withMessages(['entries' => ['collection.preferenceLimit']]);
        }

        return $saved === 1;
    }

    public function key(User $user): string
    {
        return 'ui-preferences:'.$user->uuid;
    }
}
