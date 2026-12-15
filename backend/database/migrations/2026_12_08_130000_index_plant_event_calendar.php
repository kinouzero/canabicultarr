<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('plant_events', fn (Blueprint $table) => $table->index('occurred_at', 'plant_events_calendar_date'));
    }

    public function down(): void
    {
        Schema::table('plant_events', fn (Blueprint $table) => $table->dropIndex('plant_events_calendar_date'));
    }
};
