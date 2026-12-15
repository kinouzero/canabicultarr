<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        foreach (['device_commands', 'pump_activations'] as $name) {
            Schema::table($name, function (Blueprint $table) use ($name) {
                // Older commands have no verified assignment. Never infer one from today's hardware.
                $table->foreignId('asset_context_id')->nullable()->constrained()->nullOnDelete();
                $table->boolean('observed_on')->nullable();
                $table->string('diagnostic', 24)->nullable();
                if ($name === 'device_commands') {
                    $table->string('origin', 16)->nullable();
                } else {
                    $table->index(['asset_id', 'created_at']);
                }
            });
        }
    }

    public function down(): void
    {
        foreach (['device_commands', 'pump_activations'] as $name) {
            Schema::table($name, function (Blueprint $table) use ($name) {
                if ($name === 'device_commands') {
                    $table->dropColumn('origin');
                } else {
                    $table->dropIndex(['asset_id', 'created_at']);
                }
                $table->dropConstrainedForeignId('asset_context_id');
                $table->dropColumn(['observed_on', 'diagnostic']);
            });
        }
    }
};
