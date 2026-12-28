<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('native_plant_reminders', function (Blueprint $table) {
            $table->uuid('id')->primary();
            $table->foreignId('user_id')->constrained()->cascadeOnDelete();
            $table->foreignUuid('plant_id')->constrained()->cascadeOnDelete();
            $table->string('name', 120);
            $table->date('due_on');
            $table->boolean('completed')->default(false);
            $table->unsignedInteger('version')->default(1);
            $table->index(['user_id', 'completed', 'due_on', 'id'], 'reminders_owner_due');
            $table->index(['plant_id', 'user_id']);
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('native_plant_reminders');
    }
};
