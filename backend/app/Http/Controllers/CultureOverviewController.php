<?php

namespace App\Http\Controllers;

use App\Http\Requests\CultureOverviewExportRequest;
use App\Services\CollectionPagination;
use App\Services\CultureOverview;
use App\Services\CulturePlanning;
use App\Services\MeasurementReportExports;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Gate;
use Illuminate\Validation\Rule;

class CultureOverviewController extends Controller
{
    public function planning(Request $request, CulturePlanning $planning)
    {
        Gate::authorize('dashboard.view');

        return response()->json($planning->read($this->planningFilters($request), $request->user()))->header('Cache-Control', 'private, no-store');
    }

    public function calendar(Request $request, CulturePlanning $planning)
    {
        Gate::authorize('dashboard.view');

        return response()->json(['data' => $planning->calendar($this->planningFilters($request, true))])->header('Cache-Control', 'private, no-store');
    }

    private function planningFilters(Request $request, bool $calendar = false): array
    {
        return $request->validate([
            'location_kind' => ['required_with:location_id', Rule::in(['site', 'room', 'zone'])],
            'location_id' => ['required_with:location_kind', 'uuid'],
            'kind' => ['sometimes', Rule::in(['all', 'watering', 'maintenance', 'lifecycle'])],
            'days' => ['sometimes', 'integer', Rule::in([1, 7, 14, 30])],
            'include_calendar' => ['sometimes', 'boolean'],
            'from' => [$calendar || $request->boolean('include_calendar') ? 'required' : 'required_with:range_days', 'date_format:Y-m-d'],
            'range_days' => ['required_with:from', 'integer', 'between:1,42'],
            'completed' => ['sometimes', 'boolean'],
            'timezone' => ['sometimes', 'timezone'],
            'page' => ['sometimes', 'integer', 'between:1,1000000'],
            'per_page' => CollectionPagination::rules(),
        ]);
    }

    public function exports(Request $request, MeasurementReportExports $exports)
    {
        Gate::authorize('dashboard.view');

        return response()->json(['data' => $exports->listing($request->user(), null)])->header('Cache-Control', 'private, no-store');
    }

    public function createExport(CultureOverviewExportRequest $request, MeasurementReportExports $exports)
    {
        return response()->json(['data' => $exports->payload($exports->create($request->user(), null, $request->validated()))], 202)->header('Cache-Control', 'private, no-store');
    }

    public function show(Request $request, CultureOverview $overview)
    {
        $filters = $request->validate(['site_id' => ['nullable', 'uuid'], 'days' => ['sometimes', 'integer', Rule::in([7, 30])]]);

        return ['data' => $overview->read($request->user(), $filters)];
    }
}
