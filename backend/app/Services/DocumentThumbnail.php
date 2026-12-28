<?php

namespace App\Services;

use App\Models\Document;
use App\Models\User;
use App\Rules\DocumentFile;
use GdImage;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Storage;
use Throwable;

class DocumentThumbnail
{
    public const EDGE = 640;

    public const SCREEN_EDGE = 1600;

    private const INLINE_EDGE = 160;

    private const INLINE_BYTES = 24576;

    public function inlineJpegs(User $actor, array $ids): array
    {
        if (! $ids || ! $actor->can('viewAny', Document::class)) {
            return [];
        }
        // Fetch private paths in one location-scoped query, never from client-provided metadata.
        $ids = array_slice($ids, 0, 20);
        $documents = app(LocationAccess::class)->run($actor, fn () => Document::whereKey($ids)
            ->where('format', 'image')->where('is_archived', false)
            ->whereIn('media_type', ['image/jpeg', 'image/png', 'image/webp'])
            ->get(['id', 'disk', 'path', 'size_bytes', 'sha256'])->keyBy('id'));
        $previews = [];
        $budget = 40 * 1024 * 1024;
        foreach ($ids as $id) {
            $document = $documents->get($id);
            if (! $document || $document->size_bytes < 1 || $document->size_bytes > DocumentFile::MAX_BYTES) {
                continue;
            }
            try {
                $disk = Storage::disk($document->disk);
                $path = $document->id.'/inline-v1-'.$document->sha256.'.jpg';
                if ($disk->exists($path)) {
                    if ($disk->exists($document->path)) {
                        $preview = $this->read($document, $path, self::INLINE_BYTES);
                        $info = $preview ? @getimagesizefromstring($preview) : false;
                        if ($info && $info[2] === IMAGETYPE_JPEG && max($info[0], $info[1]) <= self::INLINE_EDGE) {
                            $previews[$id] = base64_encode($preview);
                        }
                    }

                    continue;
                }
                if ($document->size_bytes > $budget) {
                    continue;
                }
                $budget -= $document->size_bytes;
                $bytes = $this->read($document, $document->path, $document->size_bytes);
                if ($bytes === null || ! hash_equals($document->sha256, hash('sha256', $bytes))) {
                    continue;
                }
                $preview = $this->render($bytes, self::INLINE_EDGE, jpeg: true);
                if ($preview && strlen($preview) <= self::INLINE_BYTES) {
                    $previews[$id] = base64_encode($preview);
                    $disk->put($path, $preview, ['visibility' => 'private', 'ContentType' => 'image/jpeg']);
                }
            } catch (Throwable) {
                // Continue listing the title if a private object or decoder is unavailable.
            }
        }

        return $previews;
    }

    private function read(Document $document, string $path, int $limit = DocumentFile::MAX_BYTES): ?string
    {
        $stream = Storage::disk($document->disk)->readStream($path);
        if (! is_resource($stream)) {
            return null;
        }
        try {
            $bytes = stream_get_contents($stream, $limit + 1);

            return $bytes === false || strlen($bytes) > $limit ? null : $bytes;
        } finally {
            fclose($stream);
        }
    }

    public function response(Document $document, DocumentLibrary $library, bool $screen = false)
    {
        Gate::authorize('view', $document);
        abort_unless($document->format === 'image' && in_array($document->media_type, ['image/jpeg', 'image/png', 'image/webp'], true), 404);

        // Derivatives stay on the original private disk and never bypass current access.
        $profile = $screen ? 'screen' : 'thumbnail';
        $path = $document->id.'/'.$profile.'-v1-'.$document->sha256.'.webp';
        try {
            $disk = Storage::disk($document->disk);
            if (! $disk->exists($document->path)) {
                return $library->preview($document);
            }
            if ($disk->exists($path)) {
                $bytes = $disk->get($path);
            } else {
                $original = $this->read($document, $document->path);
                $bytes = $original === null ? null : $this->render($original, $screen ? self::SCREEN_EDGE : self::EDGE);
                if ($bytes === null) {
                    return $library->preview($document);
                }
                $disk->put($path, $bytes, ['visibility' => 'private', 'ContentType' => 'image/webp']);
            }
        } catch (Throwable) {
            // A failed derivative must not hide an otherwise available original.
            return $library->preview($document);
        }

        return response($bytes, 200, [
            'Content-Type' => 'image/webp', 'Content-Length' => (string) strlen($bytes),
            'Content-Disposition' => 'inline', 'Cache-Control' => 'private, no-store',
            'X-Content-Type-Options' => 'nosniff', 'Content-Security-Policy' => "sandbox; default-src 'none'",
            'Referrer-Policy' => 'no-referrer',
        ]);
    }

    public function canDecode(string $bytes): bool
    {
        return $this->decode($bytes) !== null;
    }

    private function decode(string $bytes): ?array
    {
        if (strlen($bytes) > DocumentFile::MAX_BYTES) {
            return null;
        }
        $info = @getimagesizefromstring($bytes);
        if (! $info || ! in_array($info[2], [IMAGETYPE_JPEG, IMAGETYPE_PNG, IMAGETYPE_WEBP], true)
            || $info[0] < 1 || $info[1] < 1 || $info[0] * $info[1] > 16000000) {
            return null;
        }
        $memory = ini_parse_quantity(ini_get('memory_limit'));
        if ($memory > 0 && $memory - memory_get_usage(true) < $info[0] * $info[1] * 6 + strlen($bytes) * 2 + 8388608) {
            return null;
        }
        $source = @imagecreatefromstring($bytes);

        return $source ? [$source, $info] : null;
    }

    private function render(string $bytes, int $edge, bool $jpeg = false): ?string
    {
        $decoded = $this->decode($bytes);
        if (! $decoded) {
            return null;
        }
        [$source, $info] = $decoded;
        unset($decoded);
        $scale = min(1, $edge / max($info[0], $info[1]));
        $image = imagescale($source, max(1, (int) round($info[0] * $scale)), max(1, (int) round($info[1] * $scale)));
        unset($source);
        if (! $image) {
            return null;
        }
        if ($info[2] === IMAGETYPE_JPEG && function_exists('exif_read_data')) {
            $metadata = fopen('php://temp', 'w+b');
            try {
                fwrite($metadata, $bytes);
                rewind($metadata);
                $orientation = (@exif_read_data($metadata)['Orientation']) ?? 1;
            } finally {
                fclose($metadata);
            }
            $image = $this->orient($image, (int) $orientation);
        }
        imagealphablending($image, false);
        imagesavealpha($image, true);
        ob_start();
        try {
            $ok = $jpeg ? imagejpeg($image, null, 72) : imagewebp($image, null, 80);

            return $ok ? ob_get_contents() : null;
        } finally {
            ob_end_clean();
        }
    }

    private function orient(GdImage $image, int $orientation): GdImage
    {
        if (in_array($orientation, [2, 4, 5, 7], true)) {
            imageflip($image, in_array($orientation, [4, 5], true) ? IMG_FLIP_VERTICAL : IMG_FLIP_HORIZONTAL);
        }
        $angle = match ($orientation) {
            3 => 180, 5, 6, 7 => -90, 8 => 90, default => 0,
        };

        return $angle ? imagerotate($image, $angle, 0) : $image;
    }
}
