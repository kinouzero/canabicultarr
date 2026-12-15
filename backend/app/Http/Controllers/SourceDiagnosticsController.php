<?php

namespace App\Http\Controllers;

use App\Http\Requests\SourceDiagnosticsRequest;
use App\Services\SourceDiagnostics;
use App\Services\SourceInterruptions;

class SourceDiagnosticsController extends Controller
{
    public function history(SourceDiagnosticsRequest $request, string $kind, string $source, SourceInterruptions $interruptions)
    {
        return $interruptions->history($request->user(), $kind, $source, (int) ($request->validated('page') ?? 1));
    }

    public function index(SourceDiagnosticsRequest $request, SourceDiagnostics $diagnostics)
    {
        return response()->json($diagnostics->read($request->user(), $request->validated()));
    }
}
