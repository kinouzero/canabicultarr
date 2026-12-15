<?php

namespace Tests\Feature;

use App\Models\User;
use App\Services\BackupIntegrity;
use App\Services\InstanceBackup;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\File;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Queue;
use Tests\TestCase;

class InstanceStatusTest extends TestCase
{
    use RefreshDatabase;

    private const URL = '/api/v1/instance-settings/status';

    public function test_only_admins_can_see_diagnostics_without_credentials_or_external_probes(): void
    {
        $this->getJson(self::URL)->assertUnauthorized();
        $this->actingAs(User::factory()->create())->getJson(self::URL)->assertForbidden();
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $path = sys_get_temp_dir().'/canabicultarr-status-'.bin2hex(random_bytes(6));
        Http::preventStrayRequests();
        Http::fake();
        config([
            'backup.enabled' => true, 'backup.path' => $path, 'backup.recipient' => 'invalid-recipient',
            'documents.disk' => 'documents_s3', 'homebridge.url' => 'https://bridge.example.test',
            'homebridge.username' => 'private-login', 'homebridge.password' => 'private-password',
        ]);
        File::makeDirectory($path, 0700);
        try {
            $archive = $path.'/canabicultarr-20261217T101530Z-123456abcdef.tar.age';
            File::put($archive, 'fixture');
            File::put($archive.'.part', 'incomplete');
            File::put($path.'/unrelated.tar.age', 'unrelated');
            $this->actingAs($admin)->getJson(self::URL)->assertOk()
                ->assertHeader('Cache-Control', 'no-store, private')
                ->assertJsonPath('data.storage.driver', 's3')
                ->assertJsonPath('data.storage.freeBytes', null)
                ->assertJsonPath('data.configured.homebridge', true)
                ->assertJsonPath('data.backups.recipient', false)
                ->assertJsonPath('data.backups.archives.count', 1)
                ->assertJsonPath('data.backups.archives.latestAt', gmdate(DATE_ATOM, filemtime($archive)))
                ->assertDontSee('private-')->assertDontSee('invalid-recipient')->assertDontSee('bridge.example.test')
                ->assertDontSee(basename($path))->assertDontSee('123456abcdef');
            Http::assertNothingSent();
        } finally {
            File::deleteDirectory($path);
        }
    }

    public function test_offline_queue_and_unreadable_backups_do_not_hide_the_other_indicators(): void
    {
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        config(['queue.default' => 'redis', 'backup.path' => 'invalid', 'backup.time' => '99:99']);
        Queue::shouldReceive('size')->once()->andThrow(new \RuntimeException('private-failure'));
        $this->actingAs($admin)->getJson(self::URL)->assertOk()
            ->assertJsonPath('data.backups.archives', null)
            ->assertJsonPath('data.backups.frequency', null)
            ->assertJsonPath('data.queue.size', null)
            ->assertJsonPath('data.queue.failed', 0)
            ->assertDontSee('private-failure');
    }

    public function test_encrypted_archive_verification_detects_changed_missing_and_linked_copies(): void
    {
        $dir = sys_get_temp_dir().'/verify-'.bin2hex(random_bytes(6));
        mkdir($dir, 0700);
        config(['backup.path' => $dir]);
        $name = 'canabicultarr-20261217T190000Z-abcdeffedcba.tar.age';
        $file = $dir.'/'.$name;
        $check = app(BackupIntegrity::class);
        try {
            file_put_contents($file, 'isolated encrypted sample');
            $check::remember($name, $file);
            $this->assertSame(1, InstanceBackup::archiveSummary()['unchecked']);
            $this->assertTrue($check->verify());
            $this->assertSame(1, $check::summary()['verified']);
            $this->assertSame(0, InstanceBackup::archiveSummary()['unchecked']);
            file_put_contents($file, 'altered');
            $this->assertFalse($check->verify());
            $this->assertSame(1, $check::summary()['failed']);
            $this->assertSame(0, InstanceBackup::archiveSummary()['unchecked']);
            unlink($file);
            $this->assertFalse($check->verify());
            if (PHP_OS_FAMILY !== 'Windows') {
                file_put_contents($dir.'/copy', 'isolated encrypted sample');
                symlink($dir.'/copy', $file);
                $this->assertFalse($check->verify());
            }
        } finally {
            File::deleteDirectory($dir);
        }
    }
}
