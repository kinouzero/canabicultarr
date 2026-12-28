<?php

namespace App\Http\Controllers;

use App\Http\Requests\LoginRequest;
use App\Services\LocalAuthentication;
use App\Services\NativeDeviceSessions;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;

final class NativeDeviceController extends Controller
{
    public function login(LoginRequest $request, LocalAuthentication $authentication, NativeDeviceSessions $sessions): JsonResponse
    {
        $this->requireSecureBody($request);
        $label = $request->validate(['label' => ['required', 'string', 'max:80']])['label'];
        $user = $authentication->verify($request->validated(), $request);

        return response()->json(['data' => $sessions->login($user, $label)], 201);
    }

    public function redeem(Request $request, NativeDeviceSessions $sessions): JsonResponse
    {
        $this->requireSecureBody($request);
        $input = $request->validate([
            'code' => ['required', 'string', 'regex:/^[A-Za-z0-9_-]{43}$/D'],
            'label' => ['required', 'string', 'max:80'],
        ]);

        return response()->json(['data' => $sessions->redeem($input['code'], $input['label'])], 201);
    }

    public function logout(Request $request): Response
    {
        $id = $request->attributes->get('native_device_id');
        DB::table('mobile_devices')->where('user_id', $request->user()->id)->where('id', $id)->delete();
        Log::notice('native.device.disconnected', ['user_uuid' => $request->user()->uuid, 'device_id' => $id]);

        return response()->noContent();
    }

    private function requireSecureBody(Request $request): void
    {
        abort_unless($request->isSecure(), 403);
        abort_unless($request->isJson() && $request->query->count() === 0, 400);
    }
}
