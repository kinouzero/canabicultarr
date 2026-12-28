<?php

namespace App\Services;

use App\Exceptions\DocumentException;
use App\Models\Document;
use App\Models\User;
use App\Rules\DocumentFile;
use Closure;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Http\Request;
use Illuminate\Http\UploadedFile;
use Illuminate\Pagination\LengthAwarePaginator;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Throwable;

class DocumentLibrary
{
    public const TEXT_PREVIEW_LIMIT = 1024 * 1024;

    public function __construct(private DocumentContext $context) {}

    public function search(array $criteria): LengthAwarePaginator
    {
        $query = Document::with('uploader:id,uuid,name');
        if (array_key_exists('folder_id', $criteria)) {
            $query->where('folder_id', $criteria['folder_id']);
        }
        $state = $criteria['state'] ?? 'active';
        if ($state !== 'all') {
            $query->where('is_archived', $state === 'archived');
        }
        foreach (['format', 'site_id', 'room_id', 'zone_id', 'asset_id', 'sensor_id', 'event_entry_id'] as $filter) {
            if (! empty($criteria[$filter])) {
                $query->where($filter, $criteria[$filter]);
            }
        }
        if (($search = trim($criteria['search'] ?? '')) !== '') {
            $query->whereRaw("search_text LIKE ? ESCAPE '!'", ['%'.str_replace(['!', '%', '_'], ['!!', '!%', '!_'], Str::lower($search)).'%']);
        }

        match ($criteria['sort'] ?? 'newest') {
            'name' => $query->orderByRaw('LOWER(title)'),
            'oldest' => $query->orderBy('created_at'),
            'size' => $query->orderByDesc('size_bytes'),
            default => $query->orderByDesc('created_at'),
        };

        return $query->orderByDesc('id')->paginate(CollectionPagination::size($criteria), ['*'], 'page', $criteria['page'] ?? 1);
    }

    public function upload(User $actor, array $data, UploadedFile $file, ?MobileAttachmentUpload $mobile = null, ?Closure $afterCreate = null): Document
    {
        $metadata = $this->uploadMetadata($file, $data['disk'] ?? config('documents.disk'));
        $sha = $metadata['sha256'];
        $name = $metadata['original_name'];
        $id = $metadata['id'];
        $prepare = fn () => $this->prepareUpload($actor, $data, $mobile, $sha, $name);
        [, $candidate] = DB::transaction($prepare);
        if ($candidate->exists) {
            return $candidate->load('uploader:id,uuid,name');
        }

        try {
            $this->writePrivate($file, $metadata);
            // Permissions, folder, subject and mobile receipt may have changed during the transfer.
            $document = DB::transaction(function () use ($prepare, $metadata, $mobile, $sha, $name, $afterCreate) {
                [$current, $document] = $prepare();
                if (! $document->exists) {
                    $document->forceFill($metadata)->save();
                    $mobile?->record($current, $document, $sha, $name);
                    // A failed association must roll back the document and discard its private object.
                    if ($afterCreate) {
                        $afterCreate($current, $document);
                    }
                }

                return $document;
            });
        } finally {
            if (! isset($document) || $document->id !== $id) {
                $this->discardUpload($metadata['disk'], $metadata['path'], $id);
            }
        }
        if ($document->id === $id) {
            Log::notice('document.uploaded', ['actor_uuid' => $actor->uuid, 'document_uuid' => $id]);
        }

        return $document->load('uploader:id,uuid,name');
    }

    private function uploadMetadata(UploadedFile $file, string $disk): array
    {
        [$format, $extension, $mime] = DocumentFile::validatedMetadata($file);
        if (! in_array($disk, app(DocumentStorage::class)->disks(), true)) {
            throw new DocumentException('documents.errors.storageUnavailable', 503);
        }
        $sha = hash_file('sha256', $file->getRealPath());
        if ($sha === false) {
            throw new DocumentException('documents.errors.storageUnavailable', 503);
        }
        $id = (string) Str::uuid();

        return ['id' => $id, 'disk' => $disk, 'path' => $id.'/original.'.$extension,
            'original_name' => $this->filename($file->getClientOriginalName()), 'format' => $format,
            'media_type' => $mime, 'size_bytes' => $file->getSize(), 'sha256' => $sha];
    }

    private function writePrivate(UploadedFile $file, array $metadata): void
    {
        $stream = fopen($file->getRealPath(), 'rb');
        if ($stream === false) {
            throw new DocumentException('documents.errors.storageUnavailable', 503);
        }
        try {
            if (! Storage::disk($metadata['disk'])->put($metadata['path'], $stream, [
                'visibility' => 'private', 'ContentType' => $metadata['media_type'],
            ])) {
                throw new DocumentException('documents.errors.storageUnavailable', 503);
            }
        } catch (Throwable) {
            throw new DocumentException('documents.errors.storageUnavailable', 503);
        } finally {
            fclose($stream);
        }
    }

    /** Stage private objects outside the database transaction. A retry may already have committed other IDs. */
    public function withPlantPhotos(array $manifest, array $uploads, Closure $commit): mixed
    {
        abort_unless(count($uploads) === count($manifest), 422);
        $staged = [];
        try {
            foreach ($manifest as $entry) {
                $event = $entry['eventId'];
                abort_unless(isset($uploads[$event]) && ! isset($staged[$event]), 422);
                $file = $uploads[$event];
                $meta = $this->uploadMetadata($file, config('documents.disk'));
                abort_unless($meta['format'] === 'image' && $meta['size_bytes'] === $entry['size']
                    && $meta['media_type'] === $entry['mediaType'] && hash_equals($entry['sha256'], $meta['sha256']), 422);
                $staged[$event] = $meta;
                $this->writePrivate($file, $meta);
            }

            return $commit($staged);
        } finally {
            if ($staged) {
                $saved = Document::withoutGlobalScopes()->whereIn('id', array_column($staged, 'id'))->pluck('id');
                foreach ($staged as $meta) {
                    if (! $saved->contains($meta['id'])) {
                        $this->discardUpload($meta['disk'], $meta['path'], $meta['id']);
                    }
                }
            }
        }
    }

    /** Called inside the plant import transaction after rechecking the paired actor and location. */
    public function attachPlantPhotos(User $actor, array $location, array $staged): void
    {
        [, $template] = $this->prepareUpload($actor, ['subject' => $location], null, '', '');
        $links = [];
        foreach ($staged as $event => $meta) {
            $document = clone $template;
            $document->title = mb_substr($meta['original_name'], 0, 160);
            $document->forceFill($meta)->save();
            $links[] = ['plant_event_id' => $event, 'document_id' => $document->id];
            DB::afterCommit(fn () => Log::notice('document.uploaded', ['actor_uuid' => $actor->uuid, 'document_uuid' => $document->id]));
        }
        DB::table('plant_event_documents')->insert($links);
    }

    /** @return array{User, Document} */
    private function prepareUpload(User $actor, array $data, ?MobileAttachmentUpload $mobile, string $sha, string $name): array
    {
        $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
        Gate::forUser($current)->authorize('create', Document::class);
        if ($current->session_version !== $actor->session_version) {
            throw new AuthenticationException;
        }

        return app(LocationAccess::class)->run($current, function () use ($current, $data, $mobile, $sha, $name) {
            if ($mobile) {
                $data = $mobile->prepare($current, $sha, $name);
                if ($data instanceof Document) {
                    return [$current, $data];
                }
            }
            $context = $this->context->resolve($data['subject'] ?? null);
            $this->context->authorize($current, $context['subject_snapshot']);
            $document = new Document(Arr::only($data, ['title', 'description']));
            $document->folder_id = app(DocumentFolders::class)->resolve($data['folder_id'] ?? null);
            $document->forceFill(['uploaded_by' => $current->id, 'uploader_uuid' => $current->uuid, ...$context]);

            return [$current, $document];
        });
    }

    private function discardUpload(string $disk, string $path, string $id): void
    {
        try {
            $deleted = Storage::disk($disk)->delete($path);
        } catch (Throwable) {
            $deleted = false;
        }
        if (! $deleted) {
            Log::warning('document.cleanup_failed', ['document_uuid' => $id]);
        }
    }

    private function filename(string $name): string
    {
        $name = basename(str_replace('\\', '/', $name));
        $name = preg_replace('/[\x00-\x1f\x7f<>:"|?*]/u', '_', $name) ?? 'document';

        return Str::limit($name, 180, '');
    }

    public function update(User $actor, Document $target, array $data): Document
    {
        [$document,$fields] = DB::transaction(function () use ($actor, $target, $data) {
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            $document = Document::whereKey($target->id)->lockForUpdate()->firstOrFail();
            Gate::forUser($current)->authorize('update', $document);
            if ((int) $data['version'] !== $document->version) {
                throw new DocumentException('documents.errors.conflict');
            }
            if (array_key_exists('folder_id', $data)) {
                $document->folder_id = app(DocumentFolders::class)->resolve($data['folder_id']);
            }
            $document->fill(Arr::only($data, ['title', 'description', 'is_archived']));
            $contextChanged = false;
            if (array_key_exists('subject', $data)) {
                $old = $document->subject_snapshot;
                $next = $data['subject'];
                $contextChanged = ($old['type'] ?? null) !== ($next['type'] ?? null) || ($old['id'] ?? null) !== ($next['id'] ?? null);
                if ($contextChanged) {
                    $document->forceFill($this->context->resolve($next));
                }
            }
            $this->context->authorize($current, $document->subject_snapshot);
            $fields = array_values(array_intersect(array_keys($document->getDirty()), ['title', 'description', 'is_archived', 'folder_id']));
            if ($contextChanged) {
                $fields[] = 'subject';
            }
            if ($fields) {
                $document->version++;
                $document->save();
            }

            return [$document, $fields];
        });
        if ($fields) {
            Log::notice('document.updated', ['actor_uuid' => $actor->uuid, 'document_uuid' => $document->id, 'fields' => $fields, 'version' => $document->version]);
        }

        return $document->load('uploader:id,uuid,name');
    }

    public function preview(Document $document)
    {
        $limit = $document->format === 'text' ? self::TEXT_PREVIEW_LIMIT : null;
        $response = $this->stream($document, $limit);
        $response->headers->set('Content-Disposition', 'inline');
        $response->headers->set('X-Preview-Truncated', $limit !== null && $document->size_bytes > $limit ? 'true' : 'false');

        return $response;
    }

    public function download(Document $document, ?Request $rangeRequest = null)
    {
        return $this->stream($document, rangeRequest: $rangeRequest);
    }

    private function stream(Document $document, ?int $limit = null, ?Request $rangeRequest = null)
    {
        Gate::authorize('view', $document);
        $size = (int) $document->size_bytes;
        $offset = 0;
        $headers = [];
        if ($rangeRequest !== null) {
            $etag = '"'.$document->sha256.'"';
            $headers = ['Accept-Ranges' => 'bytes', 'ETag' => $etag];
            $range = $rangeRequest->header('Range');
            if ($range !== null && $rangeRequest->header('If-Range', $etag) === $etag
                && preg_match('/^bytes=(\d*)-(\d*)$/iD', trim($range), $match)) {
                $offset = $match[1] === '' ? max(0, $size - (int) $match[2]) : (int) $match[1];
                $end = $match[1] === '' || $match[2] === '' ? $size - 1 : min($size - 1, (int) $match[2]);
                if ($offset > $end) {
                    return response('', 416, ['Content-Range' => "bytes */$size", 'Cache-Control' => 'private, no-store']);
                }
                $limit = $end - $offset + 1;
                $headers['Content-Range'] = "bytes $offset-$end/$size";
            }
        }
        try {
            $disk = Storage::disk($document->disk);
            if (! $disk->exists($document->path)) {
                throw new DocumentException('documents.errors.fileUnavailable', 404);
            }
            $stream = $disk->readStream($document->path);
            if (! is_resource($stream)) {
                throw new DocumentException('documents.errors.storageUnavailable', 503);
            }
        } catch (DocumentException $exception) {
            throw $exception;
        } catch (Throwable) {
            throw new DocumentException('documents.errors.storageUnavailable', 503);
        }

        $response = response()->streamDownload(function () use ($stream, $offset, $limit) {
            $output = fopen('php://output', 'wb');
            try {
                // Object storage can return a forward-only stream. Skip in bounded reads.
                if ($offset > 0 && (! stream_get_meta_data($stream)['seekable'] || fseek($stream, $offset) !== 0)) {
                    while ($offset > 0) {
                        $chunk = fread($stream, min(65536, $offset));
                        if ($chunk === false || $chunk === '') {
                            throw new DocumentException('documents.errors.storageUnavailable', 503);
                        }
                        $offset -= strlen($chunk);
                    }
                }
                stream_copy_to_stream($stream, $output, $limit ?? -1);
            } finally {
                fclose($stream);
                fclose($output);
            }
        }, $document->original_name, [
            ...$headers,
            'Content-Type' => $document->media_type, 'Content-Length' => (string) min($document->size_bytes, $limit ?? $document->size_bytes), 'X-Content-Type-Options' => 'nosniff',
            'Content-Security-Policy' => "sandbox; default-src 'none'", 'Referrer-Policy' => 'no-referrer', 'Cache-Control' => 'private, no-store',
        ]);

        return isset($headers['Content-Range']) ? $response->setStatusCode(206) : $response;
    }
}
