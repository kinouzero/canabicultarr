<?php

namespace App\Services;

use App\Exceptions\AssetException;
use App\Exceptions\CommandStateMismatch;
use App\Models\Asset;
use App\Models\AssetContext;
use App\Models\DeviceCommand;
use App\Models\PumpActivation;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Throwable;

class AssetCommandHistory
{
    public static function contextId(string $assetId, ?CarbonImmutable $at = null): ?int
    {
        return AssetContext::where('asset_id', $assetId)
            ->when($at, fn ($query) => $query->where('effective_at', '<=', $at->format('Y-m-d H:i:s.u')))
            ->latest('effective_at')->orderByDesc('id')->value('id');
    }

    public static function verified(bool $isOn, bool $changed): array
    {
        return ['observed_on' => $isOn, 'diagnostic' => $changed ? 'verified' : 'unchanged'];
    }

    public static function failure(Throwable $failure): array
    {
        if ($failure instanceof CommandStateMismatch) {
            return ['observed_on' => $failure->observedOn, 'diagnostic' => 'mismatch'];
        }
        $unavailable = $failure instanceof AssetException && in_array($failure->errorCode, ['assets.power.unavailable', 'assets.pump.unavailable'], true);

        return ['observed_on' => null, 'diagnostic' => $unavailable ? 'unavailable' : 'unconfirmed'];
    }

    public function read(User $actor, Asset $asset, array $filters): array
    {
        Gate::forUser($actor)->authorize('view', $asset);
        $fields = ['id', 'created_at', 'confirmed_at', 'status', 'observed_on', 'diagnostic'];
        $commands = DeviceCommand::where('asset_id', $asset->id)->select([...$fields, 'is_on'])
            ->selectRaw("CASE WHEN schedule_key IS NOT NULL THEN 'scheduled' ELSE COALESCE(origin, 'manual') END AS origin");
        $starts = PumpActivation::where('asset_id', $asset->id)->select($fields)
            ->selectRaw("TRUE AS is_on, 'pump' AS origin");
        $access = app(LocationAccess::class);
        $access->commandHistory($commands, $actor);
        $access->commandHistory($starts, $actor);
        $page = DB::query()->fromSub($commands->toBase()->unionAll($starts->toBase()), 'history')
            ->orderByDesc('created_at')->orderByDesc('id')->orderBy('origin')
            ->paginate(CollectionPagination::size($filters, 10), ['*'], 'page', $filters['page'] ?? 1);
        $items = $page->getCollection()->map(function ($row) {
            $at = CarbonImmutable::parse($row->created_at, 'UTC');
            $pending = $row->status === 'pending' && $at->greaterThan(now()->subMinutes(2));
            $status = $pending ? 'pending' : match (true) {
                $row->diagnostic === 'submitted' => 'submitted',
                $row->status === 'confirmed' => 'confirmed',
                default => 'uncertain',
            };

            return [
                'createdAt' => $at->toISOString(),
                'confirmedAt' => $row->confirmed_at ? CarbonImmutable::parse($row->confirmed_at, 'UTC')->toISOString() : null,
                'requestedOn' => (bool) $row->is_on,
                'observedOn' => $row->observed_on === null ? null : (bool) $row->observed_on,
                'origin' => in_array($row->origin, ['channel', 'scheduled', 'pump', 'stop', 'timer'], true) ? $row->origin : 'manual',
                'status' => $status,
                'diagnostic' => in_array($row->diagnostic, ['verified', 'unchanged', 'mismatch', 'unavailable', 'submitted'], true)
                    ? $row->diagnostic : ($status === 'confirmed' ? 'legacy' : ($pending ? 'pending' : 'unconfirmed')),
            ];
        });

        return ['data' => $items, 'meta' => [
            'current_page' => $page->currentPage(), 'last_page' => $page->lastPage(),
            'per_page' => $page->perPage(), 'total' => $page->total(),
        ]];
    }
}
