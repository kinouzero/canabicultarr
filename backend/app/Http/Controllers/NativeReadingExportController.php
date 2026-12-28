<?php

namespace App\Http\Controllers;

use App\Exceptions\ReportException;
use App\Http\Requests\SensorReportRequest;
use App\Models\InstanceSetting;
use App\Models\MeasurementReportExport;
use App\Models\Sensor;
use App\Rules\ZonedTimestamp;
use App\Services\MeasurementReportExports;
use App\Services\MeasurementReportPdf;
use App\Services\Native\ServerReadingReport;
use App\Services\SensorReporting;
use Carbon\CarbonImmutable;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;
use Illuminate\Validation\Rule;

final class NativeReadingExportController
{
    private const MAX_BYTES = 2 * 1024 * 1024;

    private function input(Request $request): array
    {
        abort_unless($request->isJson() && ! $request->query->count(), 422);
        abort_if(strlen($request->getContent()) > 4096, 413);
        // Check the wire values before Laravel's normal text-field whitespace trimming.
        $input = json_decode($request->getContent(), true, 8);
        $rules = [
            'screen' => ['required', 'string', Rule::in(ServerReadingReport::REPORTS)],
            'id' => ['required', 'string', 'uuid'],
            'reportAsOf' => ['bail', 'required', 'string', 'regex:/\.\d{6}Z$/D', new ZonedTimestamp('reports.validation.timeInvalid')],
            'exportFormat' => ['required', 'string', Rule::in(['csv', 'pdf'])],
            'locale' => ['required', 'string', Rule::in(['en', 'fr'])],
        ];
        abort_unless(is_array($input) && ! array_diff_key($input, $rules), 422);

        return Validator::make($input, $rules)->validate();
    }

    public function __invoke(Request $request, SensorReporting $reports, ServerReadingReport $readings): JsonResponse
    {
        $data = $this->input($request);
        $actor = $request->user();
        $criteria = ServerReadingReport::criteria($data['screen'], CarbonImmutable::parse($data['reportAsOf']));
        Validator::make($criteria, (new SensorReportRequest)->rules())->validate();
        $content = $readings->render($actor, $data['id'], fn (Sensor $sensor) => $data['exportFormat'] === 'csv'
            ? $this->csv($reports->export($actor, $sensor, $criteria))
            : $this->pdf($reports->report($actor, $sensor, $criteria), $data['locale']));
        abort_if(strlen($content) > self::MAX_BYTES, 413);

        return response()->json(['data' => ['content' => base64_encode($content)]], 200, [
            'Cache-Control' => 'private, no-store', 'X-Content-Type-Options' => 'nosniff',
        ], JSON_UNESCAPED_SLASHES);
    }

    private function csv(array $file): string
    {
        try {
            abort_if($file['size'] > self::MAX_BYTES, 413);
            $content = stream_get_contents($file['stream'], self::MAX_BYTES + 1);
            if ($content === false || strlen($content) !== $file['size']) {
                throw new ReportException('reports.errors.unavailable', 503);
            }

            return $content;
        } finally {
            fclose($file['stream']);
        }
    }

    private function pdf(array $report, string $locale): string
    {
        abort_if($report['statistics']['count'] > MeasurementReportExports::MAX_PDF_ROWS, 413);
        $settings = InstanceSetting::findOrFail(1);
        // Use the web renderer with a transient export descriptor, without queueing or persisting a file.
        $export = new MeasurementReportExport([
            'locale' => $locale, 'timezone' => config('app.display_timezone') ?? 'UTC',
            'display' => ['dateFormat' => $settings->date_format, 'timeFormat' => $settings->time_format, 'siteTitle' => $settings->site_title],
        ]);
        $export->id = (string) Str::uuid();

        return app(MeasurementReportPdf::class)->render($report, $export);
    }
}
