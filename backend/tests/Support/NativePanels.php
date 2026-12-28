<?php

namespace Tests\Support;

use Illuminate\Testing\TestResponse;

trait NativePanels
{
    private function panel(string $screen, string $id, ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }
}
