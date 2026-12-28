<?php

namespace App\Http\Controllers;

use App\Http\Requests\RecordPlantMaintenanceRequest;
use App\Http\Requests\RecordPlantWateringRequest;
use App\Http\Requests\SavePlantRequest;
use App\Http\Requests\StockMovementRequest;
use App\Models\Document;
use App\Models\EventEntry;
use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\User;
use App\Rules\StockQuantity;
use App\Rules\ZonedTimestamp;
use App\Services\AuthenticationSession;
use App\Services\DocumentLibrary;
use App\Services\Inventory;
use App\Services\InventoryLocations;
use App\Services\LocationAccess;
use App\Services\LocationAdministration;
use App\Services\LocationOptions;
use App\Services\MobileAttachmentUpload;
use App\Services\MobileJournalFeed;
use App\Services\MobileJournalWriter;
use App\Services\MobileOfflineFiles;
use App\Services\MobilePlantCatalog;
use App\Services\MobilePlantImport;
use App\Services\MobileStockLedger;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Closure;
use Illuminate\Database\Query\Builder;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class MobileDeviceController extends Controller
{
    public function index(Request $request): JsonResponse
    {
        $current = $request->session()->get('mobile_device_id');
        $devices = $this->owned($request)->whereNotNull('paired_at')
            ->where(fn ($query) => $query->whereNull('expires_at')->orWhere('expires_at', '>', now()))
            ->orderByDesc('paired_at')
            ->select(['id', 'label', 'paired_at'])
            ->selectRaw('native_token_digest is not null as native')
            ->get()
            ->map(fn ($device) => [
                'id' => $device->id,
                'label' => $device->label,
                'paired_at' => Carbon::parse($device->paired_at)->toIso8601String(),
                'native' => (bool) $device->native,
                'current' => $device->id === $current,
            ]);

        return response()->json(['data' => $devices]);
    }

    public function offlineFiles(Request $request, MobileOfflineFiles $files): JsonResponse
    {
        $this->offlineFileBinding($request);
        $input = $request->validate(['search' => ['nullable', 'string', 'max:120']]);

        return response()->json(['data' => $files->list(trim($input['search'] ?? ''))]);
    }

    public function offlineFileSelection(Request $request, MobileOfflineFiles $files): JsonResponse
    {
        $binding = $this->offlineFileBinding($request);
        $input = $request->validate([
            'ids' => ['required_without:ticket', 'prohibits:ticket', 'array', 'list', 'min:1', 'max:'.MobileOfflineFiles::MAX_FILES],
            'ids.*' => ['uuid', 'distinct:ignore_case'],
            'ticket' => ['required_without:ids', 'string', 'max:2048'],
        ]);
        if (isset($input['ticket'])) {
            $files->validateTicket($input['ticket'], $binding);

            return response()->json(['data' => ['valid' => true]]);
        }

        return response()->json(['data' => $files->select(array_map('strtolower', $input['ids']), $binding)]);
    }

    public function downloadOfflineFile(Request $request, string $file, MobileOfflineFiles $files, DocumentLibrary $library)
    {
        $this->offlineFileBinding($request);

        return $library->download($files->file($file), $request);
    }

    private function offlineFileBinding(Request $request): string
    {
        $device = $this->sessionDeviceId($request);
        abort_unless($this->paired($request, $device)->exists() && $request->user()->can('viewAny', Document::class), 403);

        return hash('sha256', $request->user()->uuid.':'.$device.':'.$request->user()->session_version);
    }

    private const SITE_PAGE = 50;

    private const MAX_PAGES = 20;

    private function catalogPage(Request $request): int
    {
        if (! $request->attributes->has('native_device_id')) {
            return 1;
        }

        return (int) ($request->validate(['page' => ['sometimes', 'integer', 'min:1', 'max:'.self::MAX_PAGES]])['page'] ?? 1);
    }

    public function offlineSites(Request $request): JsonResponse
    {
        $device = $this->sessionDeviceId($request);
        abort_unless($this->paired($request, $device)->exists(), 403);
        $page = $this->catalogPage($request);
        $directory = $this->offlineDirectory($request);
        if ($request->attributes->has('native_device_id')) {
            if ($page > 1) {
                $input = $request->validate(['version' => ['required', 'string', 'size:64']]);
                abort_unless(hash_equals($directory['version'], $input['version']), 409);
            }
            $more = count($directory['sites']) > $page * self::SITE_PAGE;
            $directory['sites'] = array_slice($directory['sites'], ($page - 1) * self::SITE_PAGE, self::SITE_PAGE);
            $directory['journalSiteIds'] = array_values(array_intersect($directory['journalSiteIds'], array_column($directory['sites'], 'id')));
            $directory['truncated'] = $more;
            $directory['nextPage'] = $more ? $page + 1 : null;
            $directory['workspaceEnabled'] = true;
        }
        $now = now();

        return response()->json(['data' => [
            ...$directory,
            'accountId' => $request->user()->uuid,
            'deviceId' => $device,
            'savedAt' => $now->toIso8601String(),
            'expiresAt' => $now->copy()->addHours(24)->toIso8601String(),
        ]]);
    }

    private function journalDevice(Request $request): string
    {
        $device = $this->sessionDeviceId($request);
        abort_unless($this->paired($request, $device)->exists(), 403);
        abort_unless($request->user()->can('viewAny', EventEntry::class), 403);

        return $device;
    }

    public function createFirstSite(Request $request, LocationAdministration $locations): JsonResponse
    {
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'name' => ['required', 'string', 'max:120'],
        ]);

        return $this->withPairedActor($request, function (User $current) use ($request, $input, $locations) {
            abort_unless($current->can('create', Site::class), 403);
            app(LocationAccess::class)->assertGlobal($current);
            // Lock even an empty table against concurrent site creation, including from the web UI.
            if (DB::getDriverName() === 'pgsql') {
                DB::statement('LOCK TABLE sites IN SHARE ROW EXCLUSIVE MODE');
            }
            $directory = $this->offlineDirectory($request, $current);
            abort_unless($directory['canCreateFirstSite'] && hash_equals($directory['version'], $input['version']), 409);
            $site = $locations->create($current, new Site, ['name' => $input['name']]);

            return response()->json(['data' => ['id' => $site->id, 'name' => $site->name]], 201);
        });
    }

    public function transferJournal(Request $request, MobileJournalFeed $feed): JsonResponse
    {
        $this->journalDevice($request);
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'site_id' => ['required', 'uuid'],
            'after' => ['nullable', 'uuid'],
        ]);
        $directory = $this->offlineDirectory($request);
        abort_unless(in_array($input['site_id'], $directory['journalSiteIds'], true), 403);
        abort_unless(hash_equals($directory['version'], $input['version']), 409);

        return response()->json(['data' => $feed->transferPage($input['site_id'], $input['after'] ?? null)]);
    }

    public function offlineJournal(Request $request, MobileJournalFeed $feed): JsonResponse
    {
        $device = $this->journalDevice($request);
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'cursor' => ['nullable', 'string', 'max:1024'],
        ]);
        $directory = $this->offlineDirectory($request);
        abort_unless(hash_equals($directory['version'], $input['version']), 409);

        $scope = hash('sha256', $request->user()->uuid.$device.$directory['version']);

        return response()->json(['data' => $feed->read($directory['journalSiteIds'], $scope, $input['cursor'] ?? null)]);
    }

    public function offlinePlants(Request $request, MobilePlantCatalog $catalog, LocationOptions $locationOptions): JsonResponse
    {
        $device = $this->sessionDeviceId($request);
        abort_unless($this->paired($request, $device)->exists(), 403);
        abort_unless($request->user()->can('viewAny', Plant::class), 403);
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'check' => ['sometimes', 'boolean'],
        ]);
        $directory = $this->offlineDirectory($request);
        abort_unless(hash_equals($directory['version'], $input['version']), 409);

        $data = $catalog->read(
            $request->user(), array_column($directory['sites'], 'id'), $request->boolean('check'),
            $locationOptions, $request->attributes->has('native_device_id'), $this->catalogPage($request),
        );
        abort_if(($data['nextPage'] ?? 0) > self::MAX_PAGES, 413);

        return response()->json(['data' => $data]);
    }

    public function importPlant(Request $request, MobilePlantImport $plants, DocumentLibrary $library): JsonResponse
    {
        if (! $request->isJson()) {
            $raw = $request->input('payload');
            abort_unless(is_string($raw) && is_array($payload = json_decode($raw, true, 16)), 422);
            $request->replace($payload);
        }
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'preview' => ['required', 'boolean:strict'],
            'stamp' => ['nullable', 'string', 'size:64'],
            'source_id' => ['required', 'uuid', 'lowercase'],
            'name' => ['nullable', 'string', 'max:120', 'not_regex:/\p{C}/u'],
            'location' => ['required', 'array:id,name,type'],
            'location.id' => ['required', 'uuid'],
            'location.type' => ['required', 'in:site,room,zone'],
            'location.name' => ['required', 'string', 'max:512'],
            'strain' => ['required', 'array:id,name'],
            'strain.id' => ['required', 'uuid'],
            'strain.name' => ['required', 'string', 'max:120'],
            'phases' => ['required', 'array', 'list', 'min:1', 'max:'.MobilePlantImport::LIMIT],
            'phases.*' => ['required', 'string', 'max:24'],
            'events' => ['present', 'array', 'list', 'max:'.MobilePlantImport::LIMIT],
            'files' => ['sometimes', 'array', 'list', 'max:'.MobileOfflineFiles::MAX_FILES],
            'files.*' => ['array:eventId,size,mediaType,sha256'],
            'files.*.eventId' => ['required', 'uuid', 'lowercase', 'distinct'],
            'files.*.size' => ['required', 'integer:strict', 'between:1,'.MobileOfflineFiles::MAX_BYTES],
            'files.*.mediaType' => ['required', 'in:image/jpeg,image/png,image/webp'],
            'files.*.sha256' => ['required', 'regex:/\A[a-f0-9]{64}\z/'],
            'photos' => ['sometimes', 'array', 'max:'.MobileOfflineFiles::MAX_FILES],
            'photos.*' => ['file', 'max:'.MobileAttachmentUpload::MAX_KIB],
        ]);

        $uploads = $request->file('photos', []);
        $import = function (array $data, array $staged) use ($request, $plants) {
            return $this->withPairedActor($request, function (User $actor) use ($request, $plants, $data, $staged) {
                abort_unless($actor->can('create', Plant::class), 403);
                $directory = $this->offlineDirectory($request, $actor);
                abort_unless(hash_equals($directory['version'], $data['version']), 409);
                $result = $plants->import($actor, array_column($directory['sites'], 'id'), $data, $staged);

                return response()->json(['data' => $result], $data['preview'] ? 200 : 201);
            });
        };
        if ($input['preview'] || empty($input['files'])) {
            abort_if($uploads !== [], 422);

            return $import($input, []);
        }

        // Check the destination before any object storage I/O and again under lock when publishing.
        $preview = $import([...$input, 'preview' => true, 'events' => []], [])->getData(true)['data'];
        abort_if($preview['conflict'] || ! hash_equals($preview['stamp'], $input['stamp'] ?? ''), 409);

        return $library->withPlantPhotos($input['files'], $uploads, fn ($staged) => $import($input, $staged));
    }

    public function plantHistory(Request $request, string $plant, MobilePlantCatalog $catalog): JsonResponse
    {
        $actor = $request->user();
        abort_unless($this->paired($request, $this->sessionDeviceId($request))->exists() && $actor->can('create', Plant::class), 403);
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'plant_version' => ['required', 'integer', 'min:1'],
            'after' => ['sometimes', 'integer', 'min:1'],
        ]);
        $directory = $this->offlineDirectory($request);
        abort_unless(hash_equals($directory['version'], $input['version']), 409);

        return response()->json(['data' => $catalog->history($actor, $plant, array_column($directory['sites'], 'id'),
            (int) $input['plant_version'], (int) ($input['after'] ?? 0))]);
    }

    private function offlineDirectory(Request $request, ?User $actor = null): array
    {
        $actor ??= $request->user();
        abort_unless($actor->can('viewAny', Site::class), 403);
        // All endpoints must use the same site scope, independent of the displayed page.
        $native = $request->attributes->has('native_device_id');
        $limit = $native ? self::SITE_PAGE * self::MAX_PAGES : self::SITE_PAGE;
        $sites = Site::query()->orderBy('name_key')->orderBy('id')->limit($limit + 1)->get(['id', 'name']);
        abort_if($native && $sites->count() > $limit, 413);
        $visible = $sites->take($limit);
        $locations = app(LocationAccess::class);
        $subjects = $visible->map(fn (Site $site) => ['type' => 'site', 'id' => $site->id])->all();
        $locations->prepare($actor, $visible);
        $directory = [
            'sites' => $visible->map(fn (Site $site) => ['id' => $site->id, 'name' => $site->name])->values()->all(),
            'truncated' => $sites->count() > $limit,
            'journalSiteIds' => collect($subjects)->filter(fn (array $site) => $locations->allows($actor, $site))->pluck('id')->all(),
        ];

        $scope = $directory;
        if ($request->attributes->has('native_device_id')) {
            $directory['journalBatchSize'] = MobileJournalWriter::BATCH_SIZE;
            $directory['canCreateFirstSite'] = $sites->isEmpty() && ! $locations->restricted($actor)
                && $actor->can('create', Site::class);
            $directory['stockEnabled'] = $actor->can('create', InventoryItem::class);
            // Revoke cached balances when either the permission or the storage scope changes.
            $scope = [$directory, $actor->effectiveOperationalPermissions(), $actor->location_access,
                app(InventoryLocations::class)->restricted($actor) ? $actor->inventory_location_access : null];
        }

        return [...$directory, 'version' => hash('sha256', json_encode($scope, JSON_THROW_ON_ERROR))];
    }

    private function authorizeStockRead(Request $request): void
    {
        $device = $this->sessionDeviceId($request);
        abort_unless($this->paired($request, $device)->exists(), 403);
        $input = $request->validate(['version' => ['required', 'string', 'size:64']]);
        $directory = $this->offlineDirectory($request);
        abort_unless($directory['stockEnabled'], 403);
        abort_unless(hash_equals($directory['version'], $input['version']), 409);
    }

    public function stockLedger(Request $request, string $balance, MobileStockLedger $ledger): JsonResponse
    {
        $this->authorizeStockRead($request);
        $input = $request->validate(['item_version' => ['required', 'integer', 'min:1']]);

        return response()->json(['data' => $ledger->read($balance, (int) $input['item_version'])]);
    }

    public function importStockLedger(Request $request, string $balance, MobileStockLedger $ledger): JsonResponse
    {
        return $this->stockImport($request, [
            'item_version' => ['required', 'integer:strict', 'min:1'],
            'movements' => ['required', 'array', 'list', 'min:1', 'max:'.MobileStockLedger::LIMIT],
        ], fn (User $actor, array $input) => $ledger->append($actor, $balance, $input['item_version'], $input['movements']));
    }

    public function importStockItem(Request $request, MobileStockLedger $ledger): JsonResponse
    {
        return $this->stockImport($request, [
            'preview' => ['required', 'boolean:strict'],
            'movements' => ['present', 'array', 'list', 'max:'.MobileStockLedger::LIMIT],
            'source_id' => ['required', 'uuid', 'lowercase'],
            'create_location' => ['sometimes', 'boolean:strict'],
            'location_id' => ['nullable', 'uuid'],
            'location_name' => ['required', 'string', 'max:240', 'not_regex:/[\x00\r\n]/'],
            'name' => ['required', 'string', 'max:120', 'not_regex:/[\x00\r\n]/'],
            'unit' => ['required', 'string', 'in:piece,g,kg,ml,l,m'],
            'decimal_places' => ['required', 'integer:strict', 'between:0,3'],
        ], fn (User $actor, array $input) => $ledger->importItem($actor, $input));
    }

    private function stockImport(Request $request, array $rules, Closure $operation): JsonResponse
    {
        $input = $request->validate([
            ...$rules,
            'version' => ['required', 'string', 'size:64'],
            'movements.*' => ['required', 'array:id,delta,time'],
            'movements.*.id' => ['required', 'uuid', 'distinct:ignore_case'],
            'movements.*.delta' => ['required', 'integer:strict', 'not_in:0', 'between:-'.StockQuantity::MAX_UNITS.','.StockQuantity::MAX_UNITS],
            'movements.*.time' => ['required', 'integer:strict', 'between:1,253402300799999'],
        ]);

        return $this->withPairedActor($request, function (User $actor) use ($request, $operation, $input) {
            $directory = $this->offlineDirectory($request, $actor);
            abort_unless($directory['stockEnabled'], 403);
            abort_unless(hash_equals($directory['version'], $input['version']), 409);

            return response()->json(['data' => $operation($actor, $input)], ($input['preview'] ?? false) ? 200 : 201);
        });
    }

    public function offlineStock(Request $request): JsonResponse
    {
        $this->authorizeStockRead($request);
        $page = $this->catalogPage($request);
        $offset = ($page - 1) * 100;

        $global = ! app(InventoryLocations::class)->restricted($request->user());
        $locations = ! $global ? collect() : StorageLocation::query()
            ->where('is_archived', false)->orderBy('name')->orderBy('id')->offset($offset)->limit(101)->get(['id', 'name']);

        // Start from scoped balances. Item totals can include other storage locations.
        $balances = InventoryBalance::query()
            ->join('inventory_items as item', 'item.id', '=', 'inventory_balances.inventory_item_id')
            ->join('storage_locations as storage', 'storage.id', '=', 'inventory_balances.storage_location_id')
            ->where('item.is_archived', false)->where('storage.is_archived', false)
            ->orderBy('item.name')->orderBy('storage.name')->orderBy('inventory_balances.id')
            ->offset($offset)->limit(101)->get([
                'inventory_balances.id', 'inventory_balances.quantity_units',
                'item.id as item_id', 'item.name', 'item.version', 'item.unit',
                'storage.id as location_id', 'storage.name as location',
            ]);

        $more = $locations->count() > 100 || $balances->count() > 100;
        abort_if($more && $page === self::MAX_PAGES, 413);

        return response()->json(['data' => [
            'nextPage' => $more ? $page + 1 : null,
            'ledger' => true,
            'ledgerUpload' => true,
            'importLocations' => $locations->take(100),
            'canCreateFirstLocation' => $global && $locations->isEmpty() && ! StorageLocation::withoutGlobalScopes()->exists(),
            'locationsTruncated' => $locations->count() > 100,
            'truncated' => $balances->count() > 100,
            'balances' => $balances->take(100)->map(fn (InventoryBalance $balance) => [
                'id' => $balance->id, 'itemId' => $balance->item_id, 'locationId' => $balance->location_id,
                'name' => $balance->name, 'location' => $balance->location, 'version' => (int) $balance->version,
                'unit' => $balance->unit, 'units' => $balance->quantity_units,
            ]),
        ]]);
    }

    public function uploadStock(StockMovementRequest $request, InventoryItem $item, Inventory $inventory): JsonResponse
    {
        $request->validate(['kind' => ['in:receipt,issue']]);

        return $this->withPairedActor($request, function (User $actor) use ($request, $item, $inventory) {
            $movement = $inventory->record($actor, $item, $request->validated());

            return response()->json(['data' => ['id' => $movement->id, 'requestId' => $movement->request_id]]);
        });
    }

    public function uploadAttachment(Request $request, Plant $plant, DocumentLibrary $library): JsonResponse
    {
        $device = $this->boundDeviceId($request);
        $input = $request->validate([
            'upload_id' => ['required', 'uuid'],
            'version' => ['required', 'integer', 'min:1'],
            'gallery' => ['sometimes', 'boolean'],
            'file' => ['required', 'file', 'max:'.MobileAttachmentUpload::MAX_KIB, ...($request->boolean('gallery') ? ['mimes:jpg,jpeg,png,webp'] : [])],
        ]);
        $actor = $request->user();
        $upload = new MobileAttachmentUpload($device, $actor->session_version, $plant->id, Str::lower($input['upload_id']), (int) $input['version'], $request->boolean('gallery'));
        $document = $library->upload($actor, [], $request->file('file'), $upload);

        return response()->json(['data' => ['id' => $document->id, 'gallery' => $request->boolean('gallery')]]);
    }

    public function uploadMaintenance(RecordPlantMaintenanceRequest $request, Plant $plant, PlantTracking $tracking): JsonResponse
    {
        $input = $request->validate(['document_ids' => ['prohibited'], 'attachment_id' => ['nullable', 'uuid'], 'occurred_at' => ['required']]);

        return $this->withPairedActor($request, function (User $actor) use ($request, $plant, $tracking, $input) {
            $documents = MobileAttachmentUpload::documents($actor, $plant, $input['attachment_id'] ?? null);
            $record = $tracking->maintain($actor, $plant, [...$request->validated(), 'document_ids' => $documents]);

            return response()->json(['data' => ['id' => $record->id]]);
        });
    }

    public function uploadWatering(RecordPlantWateringRequest $request, Plant $plant, PlantTracking $tracking): JsonResponse
    {
        $input = $request->validate([
            'document_ids' => ['prohibited'],
            'attachment_id' => ['nullable', 'uuid'],
            'fertilizers' => $request->boolean('with_products') ? ['required', 'array', 'min:1'] : ['prohibited'],
            'water_liters' => $request->boolean('with_products') ? ['required'] : ['nullable'],
            'occurred_at' => ['required'],
        ]);

        return $this->withPairedActor($request, function (User $actor) use ($request, $plant, $tracking, $input) {
            $documents = MobileAttachmentUpload::documents($actor, $plant, $input['attachment_id'] ?? null);
            $record = $tracking->water($actor, $plant, [...$request->validated(), 'document_ids' => $documents], offline: true);

            return response()->json(['data' => ['id' => $record->id]]);
        });
    }

    public function uploadPlannedPlant(SavePlantRequest $request, PlantTracking $tracking): JsonResponse
    {
        $request->validate([
            'planned' => ['required', 'accepted'],
            'device_ids' => ['prohibited'],
            'summary_sensor_ids' => ['prohibited'],
        ]);

        return $this->withPairedActor($request, function (User $actor) use ($request, $tracking) {
            $record = $tracking->create($actor, $request->validated());

            return response()->json(['data' => ['id' => $record->id]]);
        });
    }

    private function noteRules(string $prefix = ''): array
    {
        return [
            $prefix.'operation_id' => ['required', 'uuid', ...($prefix ? ['distinct:ignore_case'] : [])],
            $prefix.'title' => ['required', 'string', 'max:160', 'not_regex:/\x00/'],
            $prefix.'body' => ['required', 'string', 'max:2000', 'not_regex:/\x00/'],
            $prefix.'occurred_at' => ['required', new ZonedTimestamp],
        ];
    }

    public function uploadJournalNote(Request $request, MobileJournalWriter $writer): JsonResponse
    {
        $this->sessionDeviceId($request);
        $input = $request->validate([
            'site_id' => ['required', 'uuid'],
            ...$this->noteRules(),
        ]);

        return $this->withPairedActor($request, function (User $current) use ($writer, $input) {
            $result = $writer->write($current, $input['site_id'], [$input]);

            return response()->json(['data' => ['id' => $result['ids'][0]]], $result['created'] ? 201 : 200);
        });
    }

    public function importJournal(Request $request, MobileJournalWriter $writer): JsonResponse
    {
        $input = $request->validate([
            'version' => ['required', 'string', 'size:64'],
            'site_id' => ['required', 'uuid'],
            'notes' => ['required', 'array', 'list', 'min:1', 'max:'.MobileJournalWriter::BATCH_SIZE],
            'notes.*' => ['required', 'array:operation_id,title,body,occurred_at'],
            ...$this->noteRules('notes.*.'),
        ]);

        return $this->withPairedActor($request, function (User $current) use ($request, $writer, $input) {
            $directory = $this->offlineDirectory($request, $current);
            abort_unless(in_array($input['site_id'], $directory['journalSiteIds'], true), 403);
            abort_unless(hash_equals($directory['version'], $input['version']), 409);
            $result = $writer->write($current, $input['site_id'], $input['notes']);

            return response()->json(['data' => $result['ids']], $result['created'] ? 201 : 200);
        });
    }

    private function boundDeviceId(Request $request): string
    {
        $device = $this->sessionDeviceId($request);
        $scope = $request->validate(['account_id' => ['required', 'uuid'], 'device_id' => ['required', 'uuid']]);
        abort_unless(Str::lower($scope['account_id']) === $request->user()->uuid && Str::lower($scope['device_id']) === $device, 403);

        return $device;
    }

    private function withPairedActor(Request $request, Closure $action): JsonResponse
    {
        $device = $this->boundDeviceId($request);

        return DB::transaction(function () use ($request, $device, $action) {
            $current = User::whereKey($request->user()->getKey())->lockForUpdate()->firstOrFail();
            abort_unless($current->is_active && (! $current->email_activation_required || $current->email_verified_at)
                && $current->session_version === $request->user()->session_version
                && $this->paired($request, $device)->lockForUpdate()->first(['id']), 403);

            return app(LocationAccess::class)->run($current, fn () => $action($current));
        }, 3);
    }

    public function issue(Request $request): JsonResponse
    {
        return $this->issueCode($request, false);
    }

    public function issueNative(Request $request): JsonResponse
    {
        abort_unless($request->isSecure() && $request->user()->can('account.security'), 403);
        if (! AuthenticationSession::recentlyVerified($request)) {
            return response()->json(['error' => ['code' => 'mobilePairing.reauthenticate']], 409);
        }

        return $this->issueCode($request, true);
    }

    private function issueCode(Request $request, bool $native): JsonResponse
    {
        abort_unless($request->isSecure(), 403);
        $code = rtrim(strtr(base64_encode(random_bytes(32)), '+/', '-_'), '=');
        $expires = now()->addMinutes(5);

        return DB::transaction(function () use ($request, $code, $expires, $native) {
            $user = $request->user();
            DB::table('users')->where('id', $user->getKey())->lockForUpdate()->first(['id']);
            $this->owned($request)->whereNull('paired_at')->delete();
            NativeDeviceSessions::checkCapacity($user);

            DB::table('mobile_devices')->insert([
                'id' => (string) Str::uuid(),
                'user_id' => $user->getKey(),
                'code_digest' => $native ? NativeDeviceSessions::codeDigest($code) : hash('sha256', $code),
                'session_version' => $user->session_version,
                'expires_at' => $expires,
            ]);

            return response()->json(['data' => ['code' => $code, 'expires_at' => $expires->toIso8601String()]], 201);
        }, 3);
    }

    public function redeem(Request $request): JsonResponse
    {
        abort_unless($request->isSecure(), 403);
        $input = $request->validate([
            'code' => ['required', 'string', 'regex:/^[A-Za-z0-9_-]{43}$/D'],
            'label' => ['required', 'string', 'max:80'],
        ]);
        $match = $this->owned($request)->where('code_digest', hash('sha256', $input['code']))
            ->where('session_version', $request->user()->session_version)
            ->where('expires_at', '>', now())->whereNull('paired_at');

        $id = DB::transaction(function () use ($match, $input) {
            $id = (clone $match)->value('id');
            if ($id === null || $match->where('id', $id)->update([
                'label' => $input['label'], 'paired_at' => now(), 'code_digest' => null, 'expires_at' => null,
            ]) !== 1) {
                return null;
            }

            return $id;
        }, 3);
        if ($id === null) {
            return response()->json(['error' => ['code' => 'mobilePairing.invalidCode']], 422);
        }

        $request->session()->put('mobile_device_id', $id);

        return response()->json(['data' => ['id' => $id]], 201);
    }

    public function destroy(Request $request, string $device): Response
    {
        abort_unless($this->owned($request)->whereNotNull('paired_at')->where('id', $device)->delete(), 404);
        if ($request->session()->get('mobile_device_id') === $device) {
            $request->session()->forget('mobile_device_id');
        }

        return response()->noContent();
    }

    private function sessionDeviceId(Request $request): string
    {
        $device = $request->attributes->get('native_device_id') ?? $request->session()->get('mobile_device_id');
        abort_unless($request->isSecure() && is_string($device) && Str::isUuid($device), 403);

        return $device;
    }

    private function paired(Request $request, string $device): Builder
    {
        return $this->owned($request)->where('id', $device)->whereNotNull('paired_at')
            ->where(fn ($query) => $query->whereNull('expires_at')->orWhere('expires_at', '>', now()));
    }

    private function owned(Request $request): Builder
    {
        return DB::table('mobile_devices')->where('user_id', $request->user()->getKey());
    }
}
