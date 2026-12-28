<?php

namespace App\Services\Native;

use App\Models\CommentTemplate;
use App\Models\Document;
use App\Models\Plant;
use App\Models\User;
use App\Services\CommentTemplateCatalog;
use App\Services\LocationAccess;
use Illuminate\Support\Str;

final class ServerCareSelections
{
    private const LIMIT = 50;

    public function templates(Plant $plant, int $page, string $search): array
    {
        $items = app(CommentTemplateCatalog::class)->search(['page' => $page, 'per_page' => 20, 'search' => $search]);
        $rows = [];
        foreach ($items as $template) {
            $rows[] = ['screen' => 'serverPlantActions', 'id' => $plant->id.':'.$template->id,
                'name' => $template->name, 'detail' => Str::limit($template->body, 240)];
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'searchable' => true, 'hasNext' => $items->hasMorePages()];
    }

    public function choices(User $actor, Plant $plant, ?string $selected = null): array
    {
        $values = $subjects = [];
        $templates = CommentTemplate::where('is_archived', false)->orderBy('name_key')->orderBy('id')
            ->limit(self::LIMIT)->get(['id', 'version', 'name']);
        if ($selected !== null && ! $templates->contains('id', $selected)) {
            $templates = $templates->take(self::LIMIT - 1);
            $templates->prepend(CommentTemplate::where('is_archived', false)->findOrFail($selected));
        }
        foreach ($templates as $template) {
            $token = $this->key($actor, $plant, $template);
            $values['template'] ??= '';
            if ($template->id === $selected) {
                $values['template'] = $token;
            }
            $subjects[$token] = $template->name;
        }

        if ($actor->can('viewAny', Document::class)) {
            $files = Document::where('is_archived', false)->latest()->orderBy('id')->limit(self::LIMIT)
                ->get(['id', 'version', 'title', 'subject_kind', 'subject_snapshot']);
            app(LocationAccess::class)->prepare($actor, $files);
            $files = $files->filter(fn (Document $file) => $actor->can('view', $file));
            $duplicates = $files->pluck('title')->duplicates()->flip();
            foreach ($files as $file) {
                $values['attachment'] = '';
                $subjects[$this->key($actor, $plant, $file)] = Str::limit($file->title, 240)
                    .($duplicates->has($file->title) ? ' #'.substr($file->id, 0, 8) : '');
            }
        }

        return [$values, $subjects];
    }

    private function key(User $actor, Plant $plant, CommentTemplate|Document $item): string
    {
        $id = ($item instanceof Document ? 'file:' : 'tpl:').$item->id;
        $version = implode(':', [$actor->uuid, $plant->id, $id, $item->version]);

        return $id.':'.hash_hmac('sha256', $version, config('app.key'));
    }

    public function bind(array $data, array $values): array
    {
        $choices = [];
        foreach (['template' => 'tpl', 'attachment' => 'file'] as $name => $prefix) {
            $token = $values[$name] ?? '';
            if ($token === '') {
                continue;
            }
            abort_unless(is_string($token) && preg_match('/^'.$prefix.':([0-9a-f-]{36}):[0-9a-f]{64}$/D', $token, $match)
                && Str::isUuid($match[1]), 422);
            $choices[$name] = $token;
            if ($name === 'attachment') {
                $data['document_ids'] = [$match[1]];
            }
        }
        if ($choices) {
            $data['comment_input'] = ['comment' => $data['comment'], ...$choices];
        }

        return $data;
    }

    // Only expand a new action. Replays use the stored input fingerprint and never insert a second event.
    public function resolve(User $actor, Plant $plant, array $data, ?array $definition): array
    {
        $input = $data['comment_input'] ?? [];
        $file = null;
        if (isset($input['attachment'])) {
            $file = Document::lockForUpdate()->findOrFail($data['document_ids'][0]);
            abort_unless($actor->can('view', $file), 403);
            abort_if($file->is_archived || ! hash_equals($this->key($actor, $plant, $file), $input['attachment']), 409);
        }
        if (isset($input['template'])) {
            $template = CommentTemplate::lockForUpdate()->findOrFail(explode(':', $input['template'])[1]);
            abort_if($template->is_archived || ! hash_equals($this->key($actor, $plant, $template), $input['template']), 409);
            $data['comment'] = app(ServerCareComment::class)->expand($actor, $plant, $template->body, $data, $definition, $file);
        }

        return $data;
    }
}
