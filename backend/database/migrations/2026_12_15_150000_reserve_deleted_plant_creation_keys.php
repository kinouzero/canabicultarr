<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('deleted_plant_creations', function (Blueprint $table) {
            $table->uuid('creation_key')->primary();
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('deleted_plant_creations');
    }
};
