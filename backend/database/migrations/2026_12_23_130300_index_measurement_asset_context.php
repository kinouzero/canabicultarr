<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    // Removing hardware checks the measurements foreign key for every past assignment.
    public function up(): void
    {
        DB::statement('CREATE INDEX measurements_asset_context_id_idx ON measurements (asset_context_id) WHERE asset_context_id IS NOT NULL');
    }

    public function down(): void
    {
        DB::statement('DROP INDEX measurements_asset_context_id_idx');
    }
};
