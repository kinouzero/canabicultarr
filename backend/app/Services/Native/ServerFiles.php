<?php

namespace App\Services\Native;

use App\Http\Requests\SaveDocumentFolderRequest;
use App\Http\Requests\SaveDocumentRequest;
use App\Models\Document;
use App\Models\DocumentFolder;
use App\Models\User;
use App\Services\DocumentFolders;
use App\Services\DocumentLibrary;
use App\Services\DocumentThumbnail;
use App\Services\LocationAccess;
use App\Services\MobileOfflineFiles;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerFiles
{
    public const SCREENS = [
        'serverFiles', 'serverArchivedFiles', 'serverFolders', 'serverFile', 'serverFileDestinations',
        'serverRenameFolder', 'serverFolderPicker', 'serverMoveFolder', 'serverDeleteFolder',
        'serverAddFolder', 'serverEditFile', 'serverMoveFile', 'serverArchiveFile', 'serverRestoreFile',
    ];

    // A folder page combines two independently paged lists and navigation links.
    private const PAGE_SIZE = 18;

    public function __construct(private DocumentLibrary $library, private DocumentFolders $folders, private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('viewAny', Document::class) ? [['screen' => 'serverFiles']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless($actor->can('viewAny', Document::class), 403);
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 160, 422);
        if (in_array($screen, ['serverFiles', 'serverArchivedFiles', 'serverFolders', 'serverFileDestinations', 'serverFolderPicker'], true)) {
            abort_if($values !== null, 422);
            $criteria = ['page' => $page, 'per_page' => self::PAGE_SIZE, 'search' => trim($search), 'sort' => 'name'];

            return $this->access->run($actor, fn () => $this->listing($actor, $screen, $id, $criteria));
        }
        abort_if($page !== 1 || $search !== '', 422);
        if (in_array($screen, ['serverAddFolder', 'serverRenameFolder', 'serverMoveFolder', 'serverDeleteFolder'], true)) {
            return $this->editFolder($actor, $screen, $id, $values);
        }

        return $this->access->run($actor, fn () => $this->file($actor, $screen, $id, $values));
    }

    private function listing(User $actor, string $screen, string $id, array $criteria): array
    {
        $panel = ['rows' => [], 'searchable' => true, 'hasNext' => false];
        $first = $criteria['page'] === 1;
        if ($screen === 'serverFiles' || $screen === 'serverArchivedFiles') {
            abort_if($id !== '', 422);
            $criteria['state'] = $screen === 'serverFiles' ? 'active' : 'archived';
            if ($first && $screen === 'serverFiles') {
                if ($actor->can('viewAny', DocumentFolder::class)) {
                    $panel['rows'][] = ['screen' => 'serverFolders'];
                }
                $panel['rows'][] = ['screen' => 'serverArchivedFiles'];
            }
        } else {
            abort_unless($actor->can('viewAny', DocumentFolder::class), 403);
            $movingFile = $screen === 'serverFileDestinations';
            $movingFolder = $screen === 'serverFolderPicker';
            if ($movingFile) {
                [$file, $id] = array_pad(explode(':', $id, 2), 2, '');
                $document = $this->document($actor, $file, true);
            } elseif ($movingFolder) {
                [$source, $version, $id] = array_pad(explode(':', $id, 3), 3, '');
                $branch = $this->folder($source.':'.$version, true);
                abort_unless($actor->can('update', $branch), 403);
            }
            $folder = $id === '' ? null : $this->folder($id);
            $destination = $folder ? $this->identifier($folder) : '';
            $criteria['folder_id'] = $folder?->id;
            $panel['subject'] = $this->folderPath($folder);
            if ($movingFile && $first && $document->folder_id !== $folder?->id) {
                $panel['rows'][] = ['screen' => 'serverMoveFile', 'id' => $this->identifier($document).':'.($destination ?: 'root'),
                    'name' => $folder?->name ?? '', 'badge' => $folder ? 'serverFolder' : 'serverRootFolder'];
            }
            if ($movingFolder) {
                abort_if($folder && array_key_exists($branch->id, $this->folders->ancestors([$folder->id])), 422);
                if ($first && $branch->parent_id !== $folder?->id) {
                    $panel['rows'][] = ['screen' => 'serverMoveFolder', 'id' => $this->identifier($branch).':'.($destination ?: 'root'),
                        'name' => $folder?->name ?? '', 'badge' => $folder ? 'serverFolder' : 'serverRootFolder'];
                }
            } elseif ($first && $folder && ! $movingFile && $criteria['search'] === '') {
                if ($actor->can('update', $folder)) {
                    $panel['rows'][] = ['screen' => 'serverRenameFolder', 'id' => $destination];
                    $panel['rows'][] = ['screen' => 'serverFolderPicker', 'id' => $destination];
                }
                if ($actor->can('delete', $folder)) {
                    $panel['rows'][] = ['screen' => 'serverDeleteFolder', 'id' => $destination];
                }
            }
            if ($first && $actor->can('create', DocumentFolder::class)) {
                $panel['rows'][] = ['screen' => 'serverAddFolder', 'id' => $destination];
            }
            $children = DocumentFolder::where('parent_key', $folder?->id ?? 'root');
            if ($movingFolder) {
                $children->whereKeyNot($branch->id);
            }
            if ($criteria['search'] !== '') {
                $term = str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($criteria['search']));
                $children->whereRaw("name_key LIKE ? ESCAPE '!'", ["%$term%"]);
            }
            $folders = $children->orderBy('name_key')->orderBy('id')->simplePaginate(self::PAGE_SIZE, ['*'], 'page', $criteria['page']);
            foreach ($folders as $child) {
                $prefix = $movingFile ? $file.':' : ($movingFolder ? $this->identifier($branch).':' : '');
                $panel['rows'][] = ['screen' => $screen, 'id' => $prefix.$child->id,
                    'label' => 'serverFolder', 'name' => $child->name];
            }
            $panel['hasNext'] = $folders->hasMorePages();
            if ($movingFile || $movingFolder) {
                return $panel;
            }
        }

        $files = $this->library->search($criteria);
        $images = $files->getCollection()->where('format', 'image')->pluck('id')->all();
        $previews = app(DocumentThumbnail::class)->inlineJpegs($actor, $images);
        foreach ($files as $file) {
            $panel['rows'][] = ['screen' => 'serverFile', 'id' => $file->id, 'name' => $file->title,
                ...isset($previews[$file->id]) ? ['thumbnail' => $previews[$file->id]] : [],
                'detail' => $file->original_name, 'at' => $file->created_at->getTimestampMs(),
                'badge' => $file->is_archived ? 'serverArchived' : ''];
        }
        $panel['hasNext'] = $panel['hasNext'] || $files->hasMorePages();

        return $panel;
    }

    private function document(User $actor, string $id, bool $editing): Document
    {
        abort_unless(Str::isUuid($id), 422);
        $file = Document::findOrFail($id);
        abort_unless($actor->can('view', $file) && (! $editing || $actor->can('update', $file)), 403);

        return $file;
    }

    private function identifier(Document|DocumentFolder $record): string
    {
        return $record->id.':'.$record->version;
    }

    private function folder(string $id, bool $versioned = false): DocumentFolder
    {
        $key = $versioned ? Str::before($id, ':') : $id;
        abort_unless(Str::isUuid($key) && (! $versioned || str_contains($id, ':')), 422);
        $folder = DocumentFolder::findOrFail($key);
        abort_if($versioned && $this->identifier($folder) !== $id, 409);

        return $folder;
    }

    private function editFolder(User $actor, string $screen, string $id, ?array $values): array
    {
        abort_unless($actor->can('viewAny', DocumentFolder::class), 403);
        $creating = $screen === 'serverAddFolder';
        $moving = $screen === 'serverMoveFolder';
        $deleting = $screen === 'serverDeleteFolder';
        if ($moving) {
            [$key, $version, $target] = array_pad(explode(':', $id, 3), 3, '');
            abort_if($target === '', 422);
            $id = $key.':'.$version;
        }
        $folder = $creating ? null : $this->folder($id, true);
        $ability = $creating ? 'create' : ($deleting ? 'delete' : 'update');
        abort_unless($actor->can($ability, $folder ?? DocumentFolder::class), 403);
        $destination = $creating ? $id : ($moving && $target !== 'root' ? $target : '');
        $parent = $destination !== '' ? $this->folder($destination, true) : null;
        if ($moving) {
            abort_if($folder->parent_id === $parent?->id, 422);
            abort_if($parent && array_key_exists($folder->id, $this->folders->ancestors([$parent->id])), 422);
        }
        if ($values === null) {
            $panel = ['subject' => $this->folderPath($folder ?? $parent)];
            if ($moving) {
                $panel['rows'] = [$this->folderRow($parent)];
            }
            if ($deleting) {
                $panel['rows'] = [['label' => 'serverEmptyFolderOnly', 'warning' => true]];
            }

            return $panel + ['values' => $moving || $deleting ? ['confirm' => 'false'] : ['name' => $folder?->name ?? '']];
        }

        if ($moving || $deleting) {
            abort_unless($values === ['confirm' => 'true'], 422);
        } else {
            abort_unless(array_keys($values) === ['name'], 422);
        }
        if ($deleting) {
            $this->folders->delete($actor, $folder, $folder->version);

            return ['saved' => true];
        }
        $data = Validator::make([
            'parent_id' => $creating || $moving ? $parent?->id : $folder->parent_id,
            'name' => $moving ? $folder->name : $values['name'],
        ], (new SaveDocumentFolderRequest)->rules())->validate();
        DB::transaction(function () use ($actor, $data, $destination, $folder) {
            $this->folders->save($actor, $folder, $data + ['version' => $folder?->version]);
            if ($destination !== '') {
                $this->folder($destination, true);
            }
        });

        return ['saved' => true];
    }

    private function file(User $actor, string $screen, string $id, ?array $values): array
    {
        if ($screen === 'serverFile') {
            abort_if($values !== null, 422);

            return $this->detail($actor, $this->document($actor, $id, false));
        }

        [$key, $version, $target] = array_pad(explode(':', $id, 3), 3, null);
        abort_unless($version !== null && ($target !== null) === ($screen === 'serverMoveFile'), 422);
        $file = $this->document($actor, $key, true);
        abort_unless($this->identifier($file) === $key.':'.$version, 409);
        $panel = ['subject' => $file->title];
        $data = ['version' => $file->version];
        if ($screen === 'serverEditFile') {
            if ($values === null) {
                return $panel + ['values' => ['title' => $file->title, 'description' => $file->description ?? '']];
            }
            abort_unless(count($values) === 2 && isset($values['title'], $values['description']), 422);
            $rules = Arr::only((new SaveDocumentRequest)->rules(), ['title', 'description']);
            $data += Validator::make($values, $rules)->validate();
            $data['description'] = blank($data['description']) ? null : $data['description'];
        } else {
            if ($screen === 'serverMoveFile') {
                abort_unless($actor->can('viewAny', DocumentFolder::class), 403);
                $folder = $target === 'root' ? null : $this->folder($target, true);
                abort_if($file->folder_id === $folder?->id, 422);
                $data['folder_id'] = $folder?->id;
                $panel['rows'] = [$this->folderRow($folder)];
            } else {
                $data['is_archived'] = $screen === 'serverArchiveFile';
                abort_if($file->is_archived === $data['is_archived'], 409);
            }
            if ($values === null) {
                return $panel + ['values' => ['confirm' => 'false']];
            }
            abort_unless($values === ['confirm' => 'true'], 422);
        }

        DB::transaction(function () use ($actor, $file, $data, $target) {
            $this->library->update($actor, $file, $data);
            if ($target !== null && $target !== 'root') {
                $this->folder($target, true);
            }
        });

        return ['saved' => true];
    }

    private function detail(User $actor, Document $file): array
    {
        $previews = $file->format === 'image' ? app(DocumentThumbnail::class)->inlineJpegs($actor, [$file->id]) : [];
        $rows = [['label' => 'serverFile', 'name' => $file->original_name,
            ...isset($previews[$file->id]) ? ['thumbnail' => $previews[$file->id]] : [],
            'detail' => $file->media_type.' · '.$file->size_bytes.' B', 'at' => $file->created_at->getTimestampMs(),
            'badge' => $file->is_archived ? 'serverArchived' : '']];
        if ($file->description !== null) {
            $rows[] = ['label' => 'serverDescription', 'detail' => $file->description];
        }
        $folders = $actor->can('viewAny', DocumentFolder::class);
        if ($folders) {
            $rows[] = $this->folderRow($file->folder_id ? $this->folder($file->folder_id) : null);
        }
        if ($actor->can('update', $file)) {
            $rows[] = ['screen' => 'serverEditFile', 'id' => $this->identifier($file)];
            if ($folders) {
                $rows[] = ['screen' => 'serverFileDestinations', 'id' => $file->id];
            }
            $rows[] = ['screen' => $file->is_archived ? 'serverRestoreFile' : 'serverArchiveFile', 'id' => $this->identifier($file)];
        }

        $panel = ['subject' => $file->title, 'rows' => $rows];
        if (MobileOfflineFiles::supportsCopy($file)) {
            $panel['fileRevision'] = $file->version.':'.$file->sha256;
            $panel['rows'][] = ['label' => 'exportHint'];
        } else {
            $panel['rows'][] = ['label' => 'serverCopyBrowser'];
        }

        return $panel;
    }

    private function folderPath(?DocumentFolder $folder): string
    {
        if (! $folder?->parent_id) {
            return $folder?->name ?? '';
        }

        // Repeated names are valid. Keep the four closest levels within the native title limit.
        $parents = $this->folders->ancestors([$folder->parent_id]);
        $ids = [];
        $id = $folder->parent_id;
        while ($id && count($ids) < 3) {
            $ids[] = $id;
            $id = $parents[$id] ?? null;
        }
        $names = DocumentFolder::whereKey($ids)->pluck('name', 'id')->all();
        $path = array_map(fn ($key) => $names[$key] ?? '…', array_reverse($ids));

        return ($id ? '… › ' : '').implode(' › ', [...$path, $folder->name]);
    }

    private function folderRow(?DocumentFolder $folder): array
    {
        return $folder ? ['label' => 'serverFolder', 'name' => $this->folderPath($folder)] : ['label' => 'serverRootFolder'];
    }
}
