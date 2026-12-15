<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('plant_reminder_snoozes', function (Blueprint $table) {
            $table->foreignId('user_id')->constrained()->cascadeOnDelete();
            $table->foreignUuid('plant_id')->constrained()->cascadeOnDelete();
            $table->unsignedInteger('plant_version');
            $table->timestampTz('until');
            $table->primary(['user_id', 'plant_id']);
            $table->index('plant_id');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('plant_reminder_snoozes');
    }
};
