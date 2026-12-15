<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    // Foreign key checks on source removal must not scan unrelated channels.
    private const SOURCES = ['home_assistant_link_id', 'homebridge_link_id', 'bluetooth_link_id', 'mqtt_measurement_source_id', 'http_measurement_source_id'];

    public function up(): void
    {
        foreach (self::SOURCES as $column) {
            DB::statement("CREATE INDEX measurements_{$column}_idx ON measurements ($column) WHERE $column IS NOT NULL");
        }
    }

    public function down(): void
    {
        foreach (self::SOURCES as $column) {
            DB::statement("DROP INDEX measurements_{$column}_idx");
        }
    }
};
