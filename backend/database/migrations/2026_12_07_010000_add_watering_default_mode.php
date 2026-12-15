<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('lifecycle_settings', function (Blueprint $table) {
            $table->string('watering_default_mode')->default('alternate');
        });
    }

    public function down(): void
    {
        Schema::table('lifecycle_settings', function (Blueprint $table) {
            $table->dropColumn('watering_default_mode');
        });
    }
};
