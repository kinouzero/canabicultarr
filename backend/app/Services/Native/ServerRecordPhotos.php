<?php

namespace App\Services\Native;

use App\Models\Document;
use App\Models\Location;
use App\Models\Plant;
use App\Models\Room;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Models\Zone;
use App\Rules\DocumentFile;
use App\Services\DocumentLibrary;
use App\Services\DocumentThumbnail;
use App\Services\LocationAccess;
use App\Services\LocationAdministration;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use App\Services\RecordPhotoGallery;
use App\Services\StrainCatalog;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerRecordPhotos
{
    public const SCREENS = [
        'serverStrainPhotos', 'serverStrainImages', 'serverLinkStrainImage',
        'serverPlantPhotos', 'serverLocationPhotos', 'serverRecordImages', 'serverLinkRecordImage', 'serverUploadImage',
        'serverChooseCover', 'serverSetCover',
    ];

    private const MEDIA_TYPES = ['image/jpeg', 'image/png', 'image/webp'];

    private const LOCATIONS = ['site' => Site::class, 'room' => Room::class, 'zone' => Zone::class];

    private const MODELS = ['strain' => Strain::class, 'plant' => Plant::class, ...self::LOCATIONS];

    public function __construct(
        private RecordPhotoGallery $gallery,
        private LocationAccess $access,
        private DocumentThumbnail $thumbnails,
        private DocumentLibrary $library,
    ) {}

    public static function links(User $actor, Strain|Plant|Location|null $record = null): array
    {
        if (! $record || ! $actor->can('view', $record) || ! $actor->can('viewAny', Document::class)
            || ($record instanceof Location && ! app(LocationAccess::class)->record($actor, $record))) {
            return [];
        }

        return [match (true) {
            $record instanceof Strain => ['screen' => 'serverStrainPhotos', 'id' => $record->id],
            $record instanceof Plant => ['screen' => 'serverPlantPhotos', 'id' => $record->id],
            default => ['screen' => 'serverLocationPhotos', 'id' => $record->kind().':'.$record->id],
        }];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', Document::class), 403);

        return $this->access->run($actor, function () use ($actor, $screen, $id, $page, $search, $values) {
            if ($screen === 'serverUploadImage') {
                abort_if($page !== 1 || $search !== '' || $values !== null, 422);

                return ['subject' => $this->name($this->uploadTarget($actor, $id)), 'values' => ['photo' => '']];
            }
            if (in_array($screen, ['serverLinkStrainImage', 'serverLinkRecordImage', 'serverSetCover'], true)) {
                abort_if($page !== 1 || $search !== '' || ($values !== null && $values !== ['confirm' => 'true']), 422);

                return $this->link($actor, $id, $screen, $values !== null);
            }

            $library = in_array($screen, ['serverStrainImages', 'serverRecordImages'], true);
            abort_if($values !== null || $page < 1 || $page > 10000, 422);
            abort_if($library ? mb_strlen($search) > 120 : $search !== '', 422);
            [$kind, $uuid] = match ($screen) {
                'serverStrainPhotos', 'serverStrainImages' => ['strain', $id],
                'serverPlantPhotos' => ['plant', $id],
                default => array_pad(explode(':', $id, 2), 2, ''),
            };
            abort_if(($screen === 'serverLocationPhotos' && ! isset(self::LOCATIONS[$kind]))
                || (in_array($screen, ['serverRecordImages', 'serverChooseCover'], true) && $kind === 'strain'), 422);
            $record = $this->record($actor, $kind, $uuid);

            if ($library || $screen === 'serverChooseCover') {
                $this->assertEditable($actor, $record);
            }

            return $this->listing($actor, $record, $screen, $page, trim($search));
        });
    }

    private function record(User $actor, string $kind, string $uuid, bool $lock = false): Plant|Strain|Location
    {
        abort_unless(isset(self::MODELS[$kind]) && Str::isUuid($uuid), 422);
        $model = self::MODELS[$kind];
        abort_unless($actor->can('viewAny', $model), 403);
        $record = $model::when($lock, fn ($query) => $query->lockForUpdate())->findOrFail($uuid);
        // Restricted users can browse ancestors in the hierarchy without seeing their contents.
        abort_if($record instanceof Location && ! $this->access->record($actor, $record), 404);
        abort_unless($actor->can('view', $record), 403);

        return $record;
    }

    private function name(Plant|Strain|Location $record): string
    {
        return $record instanceof Plant ? $record->displayName() : $record->name;
    }

    private function revision(Plant|Strain|Location $record): string
    {
        return $record instanceof Location ? LocationAdministration::revision($record) : (string) $record->version;
    }

    private function assertEditable(User $actor, Plant|Strain|Location $record, ?string $revision = null): void
    {
        abort_unless($actor->can('update', $record), 403);
        abort_if($record instanceof Plant && $record->phase === 'archived', 409);
        if ($revision !== null) {
            abort_unless(preg_match($record instanceof Location ? '/^[a-f0-9]{64}$/D' : '/^[1-9][0-9]{0,9}$/D', $revision), 422);
            abort_unless($this->revision($record) === $revision, 409);
        }
    }

    private function uploadTarget(User $actor, string $id): Plant|Strain|Location
    {
        abort_unless($actor->can('viewAny', Document::class) && $actor->can('create', Document::class), 403);
        $parts = explode(':', $id);
        abort_unless(count($parts) === 3, 422);
        $record = $this->record($actor, $parts[0], $parts[1]);
        $this->assertEditable($actor, $record, $parts[2]);

        return $record;
    }

    public function upload(User $actor, string $deviceId, string $id, UploadedFile $file): void
    {
        $record = $this->uploadTarget($actor, $id);
        abort_unless($file->getSize() <= 2 * 1024 * 1024 && DocumentFile::validatedMetadata($file)[0] === 'image', 422);
        $bytes = file_get_contents($file->getRealPath(), false, null, 0, 2 * 1024 * 1024 + 1);
        abort_unless($bytes !== false && strlen($bytes) === $file->getSize() && $this->thumbnails->canDecode($bytes), 422);
        unset($bytes);

        $subject = $record instanceof Plant ? $record->locationDetails() : [
            'type' => $record instanceof Location ? $record->kind() : 'strain', 'id' => $record->id,
        ];
        abort_unless($subject, 422);
        $this->library->upload($actor, [
            'title' => mb_substr($this->name($record), 0, 140).' · '.now()->format('Y-m-d H:i'),
            'subject' => ['type' => $subject['type'], 'id' => $subject['id']],
        ], $file, afterCreate: function (User $current, Document $image) use ($actor, $deviceId, $record) {
            // The device may have been unpaired while its image was being transferred.
            abort_unless(NativeDeviceSessions::current($current, $actor->session_version)
                && DB::table('mobile_devices')->where('id', $deviceId)->where('user_id', $current->id)
                    ->where('session_version', $current->session_version)->whereNotNull('native_token_digest')
                    ->whereNotNull('paired_at')->where('expires_at', '>', now())->lockForUpdate()->first(['id']), 401);
            $this->attach($current, $record, $image);
        });
    }

    private function cover(User $actor, Plant|Strain|Location $record): ?string
    {
        // Strains use the most recent image and have no independently editable cover.
        return $record instanceof Plant
            ? ($this->gallery->primaryPhoto($record, $actor) ?? $this->gallery->inheritedCover($record))?->id
            : ($record->photo_document_id ?? null);
    }

    private function listing(User $actor, Plant|Strain|Location $record, string $screen, int $page, string $search): array
    {
        $library = in_array($screen, ['serverStrainImages', 'serverRecordImages'], true);
        $choosingCover = $screen === 'serverChooseCover';
        $strain = $record instanceof Strain;
        $kind = $record instanceof Location ? $record->kind() : ($strain ? 'strain' : 'plant');
        $key = $kind.':'.$record->id;
        $pickerId = $strain ? $record->id : $key;
        $revision = $this->revision($record);
        $rows = [];
        $cover = null;
        if ($library) {
            $query = Document::where('format', 'image')->where('is_archived', false)
                ->whereIn('media_type', self::MEDIA_TYPES)
                ->whereNotIn('id', $this->gallery->documents($record)->select('documents.id'));
            if ($search !== '') {
                // The general library search index includes private filenames.
                $term = str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search));
                $query->whereRaw("LOWER(title) LIKE ? ESCAPE '!'", ["%$term%"]);
            }
            $images = $query->orderByDesc('created_at')->orderByDesc('id')
                ->simplePaginate(20, ['id', 'title', 'version', 'created_at'], 'page', $page);
        } else {
            $cover = $this->cover($actor, $record);
            $images = $this->gallery->photos($record, $page, $cover);
        }
        if (! $choosingCover && $page === 1 && ! ($record instanceof Plant && $record->phase === 'archived') && $actor->can('update', $record)) {
            if (! $library) {
                $rows[] = ['screen' => $strain ? 'serverStrainImages' : 'serverRecordImages', 'id' => $pickerId];
            }
            if ($actor->can('create', Document::class)) {
                $rows[] = ['screen' => 'serverUploadImage', 'id' => $key.':'.$revision];
            }
            if (! $library && ! $strain && $images->getCollection()->contains(fn ($image) => $image->id !== $cover)) {
                $rows[] = ['screen' => 'serverChooseCover', 'id' => $key];
            }
        }
        $previews = $this->thumbnails->inlineJpegs($actor, $images->getCollection()->modelKeys());
        foreach ($images as $image) {
            $action = match (true) {
                $library => $strain ? 'serverLinkStrainImage' : 'serverLinkRecordImage',
                $choosingCover && $image->id !== $cover => 'serverSetCover',
                default => 'serverFile',
            };
            $rows[] = [
                'screen' => $action,
                'id' => $action === 'serverFile' ? $image->id : implode(':', [$pickerId, $revision, $image->id, $image->version]),
                'name' => $image->title, 'at' => $image->created_at->getTimestampMs(),
                ...$image->id === $cover ? ['badge' => 'serverCurrentCover'] : [],
                ...isset($previews[$image->id]) ? ['thumbnail' => $previews[$image->id]] : [],
            ];
        }

        return ['subject' => $this->name($record), 'rows' => $rows, 'hasNext' => $images->hasMorePages(), 'searchable' => $library];
    }

    private function link(User $actor, string $id, string $screen, bool $saving): array
    {
        $strain = $screen === 'serverLinkStrainImage';
        $cover = $screen === 'serverSetCover';
        $parts = explode(':', $strain ? 'strain:'.$id : $id);
        abort_unless(count($parts) === 5 && ($parts[0] === 'strain') === $strain
            && Str::isUuid($parts[3]) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[4]), 422);
        [$kind, $target, $revision, $imageId, $version] = $parts;

        $resolve = function (User $actor) use ($kind, $target, $revision, $imageId, $version, $saving, $cover) {
            $record = $this->record($actor, $kind, $target, $saving);
            $this->assertEditable($actor, $record, $revision);
            $image = Document::when($saving, fn ($query) => $query->lockForUpdate())->findOrFail($imageId);
            abort_unless($actor->can('view', $image), 403);
            abort_if((string) $image->version !== $version, 409);
            abort_if($image->format !== 'image' || $image->is_archived || ! in_array($image->media_type, self::MEDIA_TYPES, true), 422);
            $linked = $this->gallery->documents($record)->whereKey($image->id)->exists();
            abort_if($linked !== $cover || ($cover && $image->id === $this->cover($actor, $record)), 409);
            if (! $saving) {
                $form = ['subject' => $image->title.' → '.$this->name($record), 'values' => ['confirm' => 'false']];
                if ($cover) {
                    $previews = $this->thumbnails->inlineJpegs($actor, [$image->id]);
                    $form['rows'] = [['screen' => 'serverFile', 'id' => $image->id, 'name' => $image->title,
                        ...isset($previews[$image->id]) ? ['thumbnail' => $previews[$image->id]] : []]];
                }

                return $form;
            }

            $this->attach($actor, $record, $image);

            return ['saved' => true];
        };
        if (! $saving) {
            return $resolve($actor);
        }

        // Keep the domain services' actor → record → document lock order while checking both revisions.
        return DB::transaction(function () use ($actor, $resolve) {
            $current = User::whereKey($actor->id)->lockForUpdate()->first();
            abort_unless(NativeDeviceSessions::current($current, $actor->session_version), 401);
            $this->access->clear();

            return $this->access->run($current, fn () => $resolve($current));
        });
    }

    private function attach(User $actor, Plant|Strain|Location $record, Document $image): void
    {
        $photo = ['photo_document_id' => $image->id];
        if ($record instanceof Location) {
            app(LocationAdministration::class)->update($actor, $record, $photo, $this->revision($record));
        } elseif ($record instanceof Plant) {
            app(PlantTracking::class)->update($actor, $record, $photo + ['version' => $record->version]);
        } else {
            app(StrainCatalog::class)->save($actor, $photo + ['version' => $record->version], $record);
        }
    }
}
