<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('plant_event_revisions', function (Blueprint $table) {
            $table->id();
            $table->foreignUuid('plant_event_id')->constrained()->cascadeOnDelete();
            $table->uuid('actor_uuid');
            $table->unsignedInteger('plant_version');
            $table->string('reason', 500);
            $table->json('previous');
            $table->json('corrected');
            $table->timestampTz('recorded_at', 6);
            $table->unique(['plant_event_id', 'plant_version']);
        });

        Schema::create('plant_stock_adjustments', function (Blueprint $table) {
            $table->foreignUuid('movement_id')->primary()->constrained('inventory_movements')->restrictOnDelete();
            $table->foreignUuid('original_id')->constrained('inventory_movements')->restrictOnDelete();
            $table->foreignId('revision_id')->nullable()->constrained('plant_event_revisions')->nullOnDelete();
            $table->bigInteger('delta_units');
            $table->index('original_id');
            $table->index('revision_id');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('plant_stock_adjustments');
        Schema::dropIfExists('plant_event_revisions');
    }
};
