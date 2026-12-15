<?php

use App\Services\LifecycleDefinition;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    public function up(): void
    {
        $settings = DB::table('lifecycle_settings')->where('id', 1)->first();
        if (! $settings) {
            return;
        }

        $stages = json_decode($settings->stages, true, flags: JSON_THROW_ON_ERROR);
        $ids = array_column($stages, 'id');
        $growth = array_search('growth', $ids, true);
        if ($growth === false || in_array('cutting', $ids, true) || count($ids) >= 32) {
            return;
        }
        foreach ($stages as $stage) {
            if (in_array('start_growth', array_column($stage['actions'], 'id'), true)) {
                return;
            }
        }

        array_splice($stages, $growth, 0, [LifecycleDefinition::CUTTING_STAGE]);
        DB::table('lifecycle_settings')->where('id', 1)->update([
            'stages' => json_encode($stages, JSON_THROW_ON_ERROR),
            'version' => $settings->version + 1,
        ]);
    }

    public function down(): void
    {
        // Keep the editable stage. Removing it could orphan plants or discard a customized workflow.
    }
};
