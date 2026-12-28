<?php

namespace Tests\Feature;

use App\Models\Document;
use App\Models\DocumentFolder;
use App\Models\Site;
use App\Models\User;
use App\Services\DocumentFolders;
use App\Services\DocumentLibrary;
use App\Services\NativeDeviceSessions;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerFilesTest extends TestCase
{
    use RefreshDatabase;

    protected function setUp(): void
    {
        parent::setUp();
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
    }

    private function connect(?User $actor = null): User
    {
        $actor ??= User::factory()->create();
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function file(User $actor, array $data = []): Document
    {
        return app(DocumentLibrary::class)->upload($actor, ['title' => 'Test file', ...$data],
            UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
    }

    public function test_browsing_nested_folders_and_confirming_moves_preserves_private_content(): void
    {
        $actor = $this->connect();
        $file = $this->file($actor);
        $this->panel('serverHome')->assertOk()->assertJsonFragment(['screen' => 'serverFiles']);
        $this->panel('serverFiles')->assertOk()->assertJsonFragment(['screen' => 'serverFolders'])
            ->assertJsonFragment(['id' => $file->id])->assertJsonMissing(['path' => $file->path]);
        $this->panel('serverAddFolder', values: ['name' => '..'])->assertUnprocessable();
        $this->panel('serverAddFolder', values: ['name' => 'Lab'])->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverAddFolder', values: ['name' => 'LAB'])->assertUnprocessable();
        $parent = DocumentFolder::sole();
        $destination = $this->panel('serverFileDestinations', $file->id)->assertOk()
            ->assertJsonMissing(['screen' => 'serverMoveFile'])->assertJsonPath('data.rows.1.name', 'Lab')
            ->json('data.rows.1.id');
        $create = $this->panel('serverFileDestinations', $destination)->assertOk()
            ->assertJsonPath('data.rows.1.screen', 'serverAddFolder')->json('data.rows.1.id');
        $this->panel('serverAddFolder', $create)->assertOk()->assertJsonPath('data.subject', 'Lab');
        $this->panel('serverAddFolder', $create, ['name' => 'Lab', 'parent_id' => ''])->assertUnprocessable();
        $this->panel('serverAddFolder', $create, ['name' => 'Lab'])->assertOk();
        $child = DocumentFolder::where('parent_id', $parent->id)->sole();
        $nested = $this->panel('serverFileDestinations', $destination)->assertOk()->json('data.rows.2.id');
        $move = $this->panel('serverFileDestinations', $nested)->assertOk()->assertJsonPath('data.rows.0.screen', 'serverMoveFile')
            ->json('data.rows.0.id');
        $this->panel('serverMoveFile', $move)->assertOk()->assertJsonPath('data.values.confirm', 'false')
            ->assertJsonPath('data.rows.0.name', 'Lab › Lab');
        $this->panel('serverMoveFile', $move, ['confirm' => 'false'])->assertUnprocessable();
        $this->assertNull($file->fresh()->folder_id);
        $this->panel('serverMoveFile', $move, ['confirm' => 'true'])->assertOk();
        $this->panel('serverMoveFile', $move, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverFolders')->assertOk()->assertJsonMissing(['id' => $file->id]);
        $this->panel('serverFolders', $parent->id)->assertOk()->assertJsonFragment(['id' => $child->id]);
        $this->panel('serverFolders', $child->id)->assertOk()->assertJsonFragment(['id' => $file->id]);
        $root = $this->panel('serverFileDestinations', $file->id)->assertOk()->assertJsonPath('data.rows.0.badge', 'serverRootFolder')
            ->json('data.rows.0.id');
        $this->panel('serverMoveFile', $root, ['confirm' => 'true'])->assertOk();
        $this->assertNull($file->fresh()->folder_id);
        $this->assertSame('Private text', Storage::disk('documents')->get($file->path));
    }

    public function test_edit_archive_and_restore_enforce_revisions_and_reject_extra_fields(): void
    {
        $owner = $this->connect();
        $file = $this->file($owner, ['description' => 'Original']);
        $id = $this->panel('serverFile', $file->id)->assertOk()->assertJsonPath('data.rows.3.screen', 'serverEditFile')
            ->json('data.rows.3.id');
        $this->panel('serverEditFile', $id)->assertOk()->assertJsonPath('data.values.description', 'Original');
        $draft = ['title' => 'Report 100%_!', 'description' => ''];
        $this->panel('serverEditFile', $id, $draft + ['disk' => 'documents_s3'])->assertUnprocessable();
        $this->panel('serverEditFile', $id, [...$draft, 'title' => ' '])->assertUnprocessable();
        $this->panel('serverEditFile', $id, [...$draft, 'description' => str_repeat('a', 2001)])->assertUnprocessable();
        $this->panel('serverEditFile', $id, $draft)->assertOk();
        $this->assertNull($file->fresh()->description);
        $this->panel('serverEditFile', $id, $draft)->assertConflict();
        $this->panel('serverArchiveFile', $id, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverFiles', search: '%_!')->assertOk()->assertJsonFragment(['name' => $draft['title']]);
        $id = $file->id.':2';
        $this->panel('serverArchiveFile', $id, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverArchiveFile', $id, ['confirm' => 'true'])->assertOk();
        $this->panel('serverFiles')->assertOk()->assertJsonMissing(['id' => $file->id]);
        $this->panel('serverArchivedFiles')->assertOk()->assertJsonPath('data.rows.0.badge', 'serverArchived');
        $restore = $this->panel('serverFile', $file->id)->assertOk()->assertJsonPath('data.rows.4.screen', 'serverRestoreFile')
            ->json('data.rows.4.id');
        $this->panel('serverRestoreFile', $restore, ['confirm' => 'true', 'folder_id' => ''])->assertUnprocessable();
        $this->panel('serverRestoreFile', $restore, ['confirm' => 'true'])->assertOk();
        $this->assertFalse($file->fresh()->is_archived);
        $this->assertSame(4, $file->fresh()->version);
    }

    public function test_readers_do_not_gain_authority_by_opening_a_link_or_guessing_an_identifier(): void
    {
        $owner = User::factory()->create();
        $site = Site::create(['name' => 'Elsewhere']);
        $file = $this->file($owner, ['subject' => ['type' => 'site', 'id' => $site->id]]);
        $this->connect(User::factory()->create(['location_access' => []]));
        $this->panel('serverFiles')->assertOk()->assertJsonMissing(['name' => $file->title]);
        $this->panel('serverFolders')->assertOk()->assertJsonMissing(['name' => $file->title]);
        $this->panel('serverFile', $file->id)->assertNotFound();
        $this->panel('serverArchiveFile', $file->id.':1', ['confirm' => 'true'])->assertNotFound();
        $this->connect();
        $this->panel('serverFile', $file->id)->assertOk()->assertJsonMissing(['screen' => 'serverEditFile'])
            ->assertJsonMissing(['screen' => 'serverFileDestinations'])->assertJsonMissing(['screen' => 'serverArchiveFile']);
        $this->panel('serverFileDestinations', $file->id)->assertForbidden();
        $this->panel('serverEditFile', $file->id.':1', ['title' => 'Denied', 'description' => ''])->assertForbidden();
        $this->panel('serverArchiveFile', $file->id.':1', ['confirm' => 'true'])->assertForbidden();
        $this->connect(User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]));
        $this->panel('serverArchiveFile', $file->id.':1', ['confirm' => 'true'])->assertOk();
    }

    public function test_only_supported_active_files_offer_a_revision_for_export(): void
    {
        $file = $this->file($this->connect());
        $this->panel('serverFile', $file->id)->assertOk()
            ->assertJsonPath('data.fileRevision', '1:'.hash('sha256', 'Private text'))
            ->assertJsonFragment(['label' => 'exportHint']);
        $file->forceFill(['is_archived' => true])->save();
        $this->panel('serverFile', $file->id)->assertOk()->assertJsonMissingPath('data.fileRevision');
        $file->forceFill(['is_archived' => false, 'size_bytes' => 2 * 1024 * 1024 + 1])->save();
        $this->panel('serverFile', $file->id)->assertOk()->assertJsonMissingPath('data.fileRevision');
        $file->forceFill(['size_bytes' => 10, 'media_type' => 'application/octet-stream'])->save();
        $this->panel('serverFile', $file->id)->assertOk()->assertJsonMissingPath('data.fileRevision');
    }

    public function test_folder_mutations_check_permissions_parent_revision_cycles_and_hidden_content(): void
    {
        $owner = $this->connect();
        $this->panel('serverAddFolder', values: ['name' => 'Branch'])->assertOk();
        $branch = DocumentFolder::sole();
        $this->panel('serverAddFolder', $branch->id.':1', ['name' => 'Leaf'])->assertOk();
        $leaf = DocumentFolder::where('name', 'Leaf')->sole();
        $this->panel('serverAddFolder', values: ['name' => 'Target'])->assertOk();
        $target = DocumentFolder::where('name', 'Target')->sole();
        $source = $branch->id.':1';
        $confirm = ['confirm' => 'true'];
        $this->panel('serverFolders', $branch->id)->assertOk()->assertJsonFragment(['screen' => 'serverRenameFolder', 'id' => $source]);
        $this->panel('serverRenameFolder', $source, ['name' => 'New', 'parent_id' => ''])->assertUnprocessable();
        $this->panel('serverDeleteFolder', $source, $confirm)->assertConflict();
        $this->panel('serverFolderPicker', $source)->assertOk()->assertJsonMissing(['name' => 'Branch']);
        $this->panel('serverFolderPicker', $source.':'.$leaf->id)->assertUnprocessable();
        $this->panel('serverMoveFolder', $source.':'.$leaf->id.':1', $confirm)->assertUnprocessable();
        $move = $this->panel('serverFolderPicker', $source.':'.$target->id)->assertOk()
            ->assertJsonPath('data.rows.0.screen', 'serverMoveFolder')->json('data.rows.0.id');
        $this->panel('serverMoveFolder', $move, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverRenameFolder', $target->id.':1', ['name' => 'Updated'])->assertOk();
        $this->panel('serverMoveFolder', $move, $confirm)->assertConflict();
        $this->panel('serverMoveFolder', $source.':'.$target->id.':2', $confirm)->assertOk();
        $this->assertSame($target->id, $branch->fresh()->parent_id);
        $this->panel('serverRenameFolder', $source, ['name' => 'Stale'])->assertConflict();
        $this->panel('serverMoveFolder', $branch->id.':2', $confirm)->assertUnprocessable();
        $this->panel('serverMoveFolder', $branch->id.':2:root', $confirm)->assertOk();
        $this->assertNull($branch->fresh()->parent_id);
        $this->connect();
        $this->panel('serverFolders', $branch->id)->assertOk()->assertJsonMissing(['screen' => 'serverDeleteFolder']);
        $this->panel('serverDeleteFolder', $leaf->id.':1', $confirm)->assertForbidden();
        $this->panel('serverRenameFolder', $leaf->id.':1', ['name' => 'Unauthorized'])->assertForbidden();
        $this->panel('serverFolderPicker', $leaf->id.':1')->assertForbidden();
        $this->connect($owner);
        $this->panel('serverDeleteFolder', $leaf->id.':1', $confirm)->assertOk();
        $this->assertModelMissing($leaf);
        $file = $this->file($owner, ['folder_id' => $branch->id]);
        $file->forceFill(['is_archived' => true])->save();
        $this->panel('serverDeleteFolder', $branch->id.':3', $confirm)->assertConflict();
        $this->assertModelExists($branch);
    }

    public function test_folder_paging_and_destination_revisions_survive_web_updates(): void
    {
        $owner = $this->connect();
        $file = $this->file($owner);
        foreach (range(1, 20) as $index) {
            DocumentFolder::create(['name' => 'Lab '.sprintf('%02d', $index)]);
        }
        $this->panel('serverFolders')->assertOk()->assertJsonPath('data.hasNext', true);
        $this->panel('serverFolders', page: 2)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonPath('data.rows.0.name', 'Lab 19');
        $this->panel('serverFolders', search: '%')->assertOk()->assertJsonCount(1, 'data.rows');
        $this->panel('serverFolders', 'invalid')->assertUnprocessable();
        $this->panel('serverFolders', (string) Str::uuid())->assertNotFound();
        $folder = app(DocumentFolders::class)->save($owner, null, ['name' => 'Photos', 'parent_id' => null]);
        $move = $this->panel('serverFileDestinations', $file->id.':'.$folder->id)->assertOk()->json('data.rows.0.id');
        app(DocumentFolders::class)->save($owner, $folder, ['name' => 'Renamed', 'parent_id' => null, 'version' => 1]);
        $this->panel('serverMoveFile', $move, ['confirm' => 'true'])->assertConflict();
        $this->panel('serverAddFolder', $folder->id.':1', ['name' => 'Child'])->assertConflict();
        $this->assertNull($file->fresh()->folder_id);
        $this->assertDatabaseMissing('document_folders', ['name' => 'Child']);
    }
}
