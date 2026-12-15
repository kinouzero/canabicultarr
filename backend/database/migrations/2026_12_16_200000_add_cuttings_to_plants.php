<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('plants', function (Blueprint $table) {
            $table->boolean('is_mother')->default(false);
            // Deleting a source must not turn its cuttings into seed-grown plants.
            $table->boolean('is_cutting')->default(false);
        });

        if (DB::getDriverName() === 'sqlite') {
            // An inline reference avoids rebuilding the table behind the asset_boundaries view.
            DB::statement('ALTER TABLE plants ADD COLUMN source_plant_id varchar REFERENCES plants(id) ON DELETE SET NULL');
        } else {
            Schema::table('plants', fn (Blueprint $table) => $table->foreignUuid('source_plant_id')->nullable()->constrained('plants')->nullOnDelete());
        }
        Schema::table('plants', fn (Blueprint $table) => $table->index('source_plant_id'));
    }

    public function down(): void
    {
        Schema::table('plants', function (Blueprint $table) {
            if (DB::getDriverName() !== 'sqlite') {
                $table->dropForeign(['source_plant_id']);
            }
            $table->dropIndex(['source_plant_id']);
            $table->dropColumn(['source_plant_id', 'is_cutting', 'is_mother']);
        });
    }
};
