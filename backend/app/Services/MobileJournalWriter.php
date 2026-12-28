<?php

namespace App\Services;

use App\Enums\EventCategory;
use App\Enums\EventSeverity;
use App\Exceptions\EventJournalException;
use App\Models\Site;
use App\Models\User;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class MobileJournalWriter
{
    public const BATCH_SIZE = 50;

    public function __construct(private EventJournal $journal, private LocationAccess $locations) {}

    /**
     * The paired-device transaction holds the actor lock through receipt insertion.
     *
     * @return array{ids: list<string>, created: bool}
     */
    public function write(User $actor, string $site, array $notes): array
    {
        $subject = ['type' => 'site', 'id' => Str::lower($site)];
        if (! $this->locations->allows($actor, $subject) || ! Site::whereKey($subject['id'])->exists()) {
            throw new EventJournalException('offlineSites.siteUnavailable', 422);
        }

        $operations = [];
        foreach ($notes as $note) {
            $operations[Str::lower($note['operation_id'])] = [
                'title' => $note['title'],
                'body' => $note['body'],
                'occurred_at' => $note['occurred_at'],
                'category' => EventCategory::Note->value,
                'severity' => EventSeverity::Info->value,
                'subject' => $subject,
            ];
        }
        $receipts = DB::table('mobile_journal_receipts')->where('user_id', $actor->id)
            ->whereIn('operation_id', array_keys($operations))->get()->keyBy('operation_id');
        $digests = [];
        foreach ($operations as $operation => $payload) {
            $digests[$operation] = hash('sha256', json_encode($payload, JSON_THROW_ON_ERROR));
            $receipt = $receipts->get($operation);
            if ($receipt && ! hash_equals($receipt->payload_digest, $digests[$operation])) {
                throw new EventJournalException('offlineSites.operationConflict');
            }
        }

        $ids = $new = [];
        foreach ($operations as $operation => $payload) {
            if ($receipt = $receipts->get($operation)) {
                $ids[] = $receipt->event_id;

                continue;
            }
            $event = $this->journal->save($actor, $payload);
            $ids[] = $event->id;
            $new[] = [
                'user_id' => $actor->id,
                'operation_id' => $operation,
                'payload_digest' => $digests[$operation],
                'event_id' => $event->id,
            ];
        }
        if ($new) {
            DB::table('mobile_journal_receipts')->insert($new);
        }

        return ['ids' => $ids, 'created' => (bool) $new];
    }
}
