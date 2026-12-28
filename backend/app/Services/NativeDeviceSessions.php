<?php

namespace App\Services;

use App\Exceptions\AuthFlowException;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;

final class NativeDeviceSessions
{
    public const DURATION_DAYS = 30;

    public static function codeDigest(string $code): string
    {
        // A PWA QR only registers an already authenticated browser. Never exchange it for access.
        return hash('sha256', 'native:'.$code);
    }

    public static function checkCapacity(User $user): void
    {
        $devices = DB::table('mobile_devices')->where('user_id', $user->id);
        (clone $devices)->where('expires_at', '<=', now())->delete();
        if ($devices->count() >= 25) {
            throw new AuthFlowException('mobilePairing.limit', 409);
        }
    }

    public function login(User $user, string $label): array
    {
        return DB::transaction(function () use ($user, $label) {
            $actor = User::whereKey($user->id)->lockForUpdate()->first();
            abort_unless(self::current($actor, $user->session_version), 401);
            self::checkCapacity($actor);

            return $this->activate($actor, $label);
        }, 3);
    }

    public function redeem(string $code, string $label): array
    {
        $digest = self::codeDigest($code);

        return DB::transaction(function () use ($digest, $label) {
            $pending = DB::table('mobile_devices')->where('code_digest', $digest)
                ->whereNull('paired_at')->where('expires_at', '>', now())->first();
            $actor = $pending ? User::whereKey($pending->user_id)->lockForUpdate()->first() : null;
            if (! $pending || ! self::current($actor, $pending->session_version)) {
                throw new AuthFlowException('mobilePairing.invalidCode', 422);
            }

            return $this->activate($actor, $label, $pending->id, $digest);
        }, 3);
    }

    private function activate(User $user, string $label, ?string $pendingId = null, ?string $codeDigest = null): array
    {
        $token = bin2hex(random_bytes(32));
        $expires = now()->addDays(self::DURATION_DAYS);
        $id = $pendingId ?? (string) Str::uuid();
        $values = [
            'label' => $label, 'paired_at' => now(), 'code_digest' => null,
            'native_token_digest' => hash('sha256', $token), 'expires_at' => $expires,
        ];
        if ($pendingId === null) {
            DB::table('mobile_devices')->insert([
                'id' => $id, 'user_id' => $user->id, 'session_version' => $user->session_version, ...$values,
            ]);
        } elseif (DB::table('mobile_devices')->where('id', $id)->where('user_id', $user->id)
            ->where('code_digest', $codeDigest)->whereNull('paired_at')->where('expires_at', '>', now())
            ->update($values) !== 1) {
            throw new AuthFlowException('mobilePairing.invalidCode', 422);
        }

        Log::notice('native.device.paired', ['user_uuid' => $user->uuid, 'device_id' => $id]);

        return ['accountId' => $user->uuid, 'deviceId' => $id, 'token' => $token, 'expiresAt' => $expires->toIso8601String()];
    }

    public static function current(?User $user, int $version): bool
    {
        return $user && $user->is_active && (! $user->email_activation_required || $user->email_verified_at)
            && $user->session_version === $version;
    }
}
