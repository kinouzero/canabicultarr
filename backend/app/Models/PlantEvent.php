<?php

namespace App\Models;

use Illuminate\Database\Eloquent\Concerns\HasUuids;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\SoftDeletes;

class PlantEvent extends Model
{
    use HasUuids, SoftDeletes;

    public $timestamps = false;

    protected $guarded = ['id'];

    protected $hidden = ['request_id', 'request_hash'];

    protected function casts(): array
    {
        return ['snapshot' => 'array', 'fields' => 'array', 'occurred_at' => 'immutable_datetime', 'recorded_at' => 'immutable_datetime'];
    }

    public function revisions()
    {
        return $this->hasMany(PlantEventRevision::class);
    }

    public function latestRevision()
    {
        return $this->hasOne(PlantEventRevision::class)->latestOfMany();
    }

    public function currentValues(): array
    {
        return $this->latestRevision?->corrected ?? [
            'comment' => $this->comment,
            'watering' => $this->snapshot['watering'] ?? null,
            'maintenance' => $this->snapshot['maintenance'] ?? null,
            'substrates' => $this->snapshot['substrates'] ?? [],
        ];
    }

    public function documents()
    {
        return $this->belongsToMany(Document::class, 'plant_event_documents')->orderBy('documents.id');
    }

    public function plant()
    {
        return $this->belongsTo(Plant::class);
    }
}
