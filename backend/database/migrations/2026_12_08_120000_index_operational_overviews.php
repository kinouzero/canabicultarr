<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('inventory_movements', function (Blueprint $table) {
            $table->index(['kind', 'recorded_at'], 'inventory_movements_kind_recorded');
        });
        DB::statement('CREATE INDEX device_commands_latest_scheduled ON device_commands (asset_id, created_at DESC, id DESC) WHERE schedule_key IS NOT NULL');
    }

    public function down(): void
    {
        DB::statement('DROP INDEX device_commands_latest_scheduled');
        Schema::table('inventory_movements', fn (Blueprint $table) => $table->dropIndex('inventory_movements_kind_recorded'));
    }
};
