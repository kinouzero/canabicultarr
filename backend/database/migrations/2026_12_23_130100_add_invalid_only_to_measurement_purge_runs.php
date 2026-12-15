<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('measurement_purge_runs', fn (Blueprint $table) => $table->boolean('invalid_only')->default(false));
    }

    public function down(): void
    {
        Schema::table('measurement_purge_runs', fn (Blueprint $table) => $table->dropColumn('invalid_only'));
    }
};
