<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('strains', function (Blueprint $table) {
            $table->boolean('is_f1')->default(false);
            $table->enum('seed_type', ['feminized', 'regular', 'auto'])->nullable();
        });
    }

    public function down(): void
    {
        Schema::table('strains', function (Blueprint $table) {
            $table->dropColumn(['is_f1', 'seed_type']);
        });
    }
};
