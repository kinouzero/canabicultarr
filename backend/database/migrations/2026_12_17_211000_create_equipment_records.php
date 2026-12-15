<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('asset_maintenance', function (Blueprint $t) {
            $t->uuid('id')->primary();
            $t->foreignUuid('asset_id')->nullable()->constrained()->nullOnDelete();
            $t->foreignId('asset_context_id')->nullable()->constrained()->nullOnDelete();
            $t->string('title', 120);
            $t->date('due_on')->nullable()->index();
            $t->unsignedInteger('repeat_days')->nullable();
            $t->unsignedInteger('version')->default(1);
            $t->index(['asset_id', 'due_on']);
        });
        Schema::create('maintenance_log', function (Blueprint $t) {
            $t->id();
            $t->foreignUuid('task_id')->constrained('asset_maintenance');
            $t->unsignedInteger('version');
            $t->uuid('actor_uuid');
            $t->string('action', 16);
            $t->date('due_on')->nullable();
            $t->timestampTz('at');
            $t->unique(['task_id', 'version']);
        });
        Schema::create('source_interruptions', function (Blueprint $t) {
            $t->id();
            $t->string('provider', 16);
            $t->uuid('source_id');
            $t->foreignUuid('sensor_id')->nullable()->constrained()->nullOnDelete();
            $t->foreignId('asset_context_id')->nullable()->constrained()->nullOnDelete();
            $t->string('reason', 32);
            $t->unsignedInteger('failures')->default(1);
            $t->timestampTz('started_at');
            $t->timestampTz('ended_at')->nullable();
            $t->index(['provider', 'source_id', 'started_at']);
        });
        DB::statement('CREATE UNIQUE INDEX one_open_interruption ON source_interruptions (provider, source_id) WHERE ended_at IS NULL');
    }

    public function down(): void
    {
        Schema::dropIfExists('source_interruptions');
        Schema::dropIfExists('maintenance_log');
        Schema::dropIfExists('asset_maintenance');
    }
};
