<?php

namespace App\Http\Middleware;

use App\Models\User;
use App\Services\NativeDeviceSessions;
use Closure;
use Illuminate\Contracts\Auth\Middleware\AuthenticatesRequests;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Auth;
use Illuminate\Support\Facades\DB;

final class AuthenticateNativeDevice implements AuthenticatesRequests
{
    public function handle(Request $request, Closure $next)
    {
        abort_unless($request->isSecure(), 403);
        $header = $request->header('Authorization', '');
        abort_unless(preg_match('/^(?i:Bearer) ([a-f0-9]{64})$/D', $header, $match), 401);
        $token = $match[1];
        $device = DB::table('mobile_devices')->where('native_token_digest', hash('sha256', $token))
            ->whereNotNull('paired_at')->where('expires_at', '>', now())->first(['id', 'user_id', 'session_version']);
        $user = $device ? User::find($device->user_id) : null;
        abort_unless($device && NativeDeviceSessions::current($user, $device->session_version), 401);

        // Route model binding and the existing location scopes must see the same actor.
        $request->attributes->set('native_device_id', $device->id);
        Auth::setUser($user);
        try {
            return $next($request);
        } finally {
            Auth::forgetUser();
        }
    }
}
