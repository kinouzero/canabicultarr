<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('backup_checks', function (Blueprint $table) {
            $table->string('archive', 100)->primary();
            $table->char('sha256', 64);
            $table->boolean('intact')->nullable();
            $table->timestampTz('checked_at')->nullable();
        });
        Schema::create('recycle_entries', function (Blueprint $table) {
            $table->uuid('id')->primary();
            $table->string('kind', 32);
            $table->uuid('record_id');
            $table->string('name');
            $table->uuid('parent_id')->nullable();
            $table->unsignedBigInteger('owner_id')->nullable();
            $table->unsignedInteger('version');
            $table->uuid('removed_by');
            $table->timestampTz('removed_at');
            $table->index(['kind', 'removed_at']);
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('recycle_entries');
        Schema::dropIfExists('backup_checks');
    }
};
