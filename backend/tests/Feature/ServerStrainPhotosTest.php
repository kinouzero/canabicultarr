<?php

namespace Tests\Feature;

use App\Exceptions\CatalogException;
use App\Models\Document;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\DocumentLibrary;
use App\Services\DocumentThumbnail;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use App\Services\StrainCatalog;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerStrainPhotosTest extends TestCase
{
    use RefreshDatabase;

    private User $owner;

    private Strain $strain;

    protected function setUp(): void
    {
        parent::setUp();
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $this->strain = Strain::create(['name' => 'Sample']);
        $this->owner = User::factory()->create(['permission_grants' => ['strains.manage']]);
        $this->connect($this->owner);
    }

    private function connect(User $actor): void
    {
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);
    }

    private function panel(string $screen, ?string $id = null, ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id ?? $this->strain->id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function image(string $title, ?Site $site = null): Document
    {
        $data = ['title' => $title];
        if ($site) {
            $data['subject'] = ['type' => 'site', 'id' => $site->id];
        }

        return app(DocumentLibrary::class)->upload($this->owner, $data, UploadedFile::fake()->image('private-name.png', 240, 120));
    }

    private function link(string $screen, string $id, string $target, string $search = ''): string
    {
        $rows = $this->panel($screen, $id, search: $search)->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $target)['id'];
    }

    private function upload(string $id, UploadedFile $file, array $extra = []): TestResponse
    {
        return $this->post('https://localhost/api/v1/native/record-photos', ['id' => $id, 'file' => $file, ...$extra],
            ['Accept' => 'application/json']);
    }

    private function assertPreview(string $preview): void
    {
        $this->assertLessThanOrEqual(32768, strlen($preview));
        $bytes = base64_decode($preview, true);
        $this->assertNotFalse($bytes);
        $this->assertSame([160, 80, IMAGETYPE_JPEG], array_slice(getimagesizefromstring($bytes), 0, 3));
    }

    private function choice(Document $image): string
    {
        return implode(':', [$this->strain->id, $this->strain->version, $image->id, $image->version]);
    }

    public function test_editor_follows_gallery_links_and_confirms_a_literal_library_result_once(): void
    {
        $image = $this->image('Example 100%_!');
        $this->image('Example 100xY!');
        $this->panel('serverHome', '')->assertOk()->assertJsonMissing(['screen' => 'serverStrainPhotos']);
        $this->panel('serverStrain')->assertOk()->assertJsonFragment(['screen' => 'serverStrainPhotos', 'id' => $this->strain->id]);
        $this->panel('serverStrainPhotos')->assertOk()->assertJsonPath('data.rows', [
            ['screen' => 'serverStrainImages', 'id' => $this->strain->id],
            ['screen' => 'serverUploadImage', 'id' => 'strain:'.$this->strain->id.':1'],
        ]);
        $this->panel('serverStrainImages', search: 'private-name')->assertOk()->assertJsonPath('data.rows', [
            ['screen' => 'serverUploadImage', 'id' => 'strain:'.$this->strain->id.':1'],
        ]);
        $row = $this->panel('serverStrainImages', search: 'EXAMPLE 100%_!')->assertOk()
            ->assertJsonCount(2, 'data.rows')->assertJsonPath('data.rows.1.screen', 'serverLinkStrainImage')
            ->assertJsonPath('data.rows.1.name', $image->title)->assertDontSee('private-name')->assertDontSee($image->path)
            ->json('data.rows.1');
        $this->assertPreview($row['thumbnail']);
        $choice = $row['id'];
        $this->assertSame($this->choice($image), $choice);
        $this->panel('serverLinkStrainImage', $choice)->assertOk()->assertJsonPath('data.values.confirm', 'false')
            ->assertJsonPath('data.subject', $image->title.' → '.$this->strain->name);
        $this->panel('serverLinkStrainImage', $choice, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverLinkStrainImage', $choice, ['confirm' => 'true', 'photo_document_id' => $image->id])->assertUnprocessable();
        $this->assertDatabaseCount('strain_photos', 0);
        $this->panel('serverLinkStrainImage', $choice, ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverLinkStrainImage', $choice, ['confirm' => 'true'])->assertConflict();
        $this->assertSame(2, $this->strain->refresh()->version);
        $this->assertDatabaseHas('strain_photos', ['strain_id' => $this->strain->id, 'document_id' => $image->id]);
        $this->assertDatabaseCount('documents', 2);
        $this->panel('serverStrainImages')->assertOk()->assertJsonMissing(['name' => $image->title]);
        $this->panel('serverLinkStrainImage', $this->choice($image))->assertConflict();
        $this->panel('serverStrainPhotos')->assertOk()->assertJsonPath('data.rows.2.screen', 'serverFile')
            ->assertJsonPath('data.rows.2.id', $image->id)->assertJsonPath('data.rows.2.thumbnail', $row['thumbnail'])
            ->assertDontSee('private-name');
        $this->panel('serverFile', $image->id)->assertOk()->assertJsonPath('data.subject', $image->title);
        $card = collect($this->panel('serverStrains', '')->assertOk()->json('data.rows'))->sole('screen', 'serverStrain');
        $this->assertSame($row['thumbnail'], $card['thumbnail']);
    }

    public function test_access_is_scoped_on_the_gallery_picker_and_confirmation(): void
    {
        $site = Site::create(['name' => 'Visible']);
        $other = Site::create(['name' => 'Outside']);
        $visible = $this->image('Visible photo', $site);
        $hidden = $this->image('Private photo', $other);
        $candidate = $this->image('Available', $site);
        $private = $this->image('Private candidate', $other);
        $this->strain->photos()->attach([$visible->id, $hidden->id]);
        $locations = [['type' => 'site', 'id' => $site->id]];
        $viewer = User::factory()->create(['location_access' => $locations]);
        $this->assertSame([$visible->id], array_keys(app(DocumentThumbnail::class)->inlineJpegs($viewer, [$hidden->id, $visible->id])));
        $this->connect($viewer);
        $this->panel('serverStrainPhotos')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $visible->id)->assertDontSee('Private photo');
        $this->panel('serverStrainImages')->assertForbidden();
        $this->panel('serverLinkStrainImage', $this->choice($candidate), ['confirm' => 'true'])->assertForbidden();
        $this->connect(User::factory()->create(['location_access' => $locations, 'permission_grants' => ['strains.manage']]));
        $this->panel('serverStrainImages')->assertOk()->assertJsonCount(2, 'data.rows')->assertJsonPath('data.rows.1.name', 'Available');
        $this->panel('serverLinkStrainImage', $this->choice($private))->assertNotFound();
        $this->panel('serverLinkStrainImage', $this->choice($private), ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverLinkStrainImage', $this->choice($candidate), ['confirm' => 'true'])->assertOk();
        $this->assertDatabaseMissing('strain_photos', ['document_id' => $private->id]);
    }

    public function test_stale_choices_archives_and_non_images_cannot_be_linked(): void
    {
        $image = $this->image('Before');
        $library = app(DocumentLibrary::class);
        $first = $this->choice($image);
        $image = $library->update($this->owner, $image, ['title' => 'After', 'version' => 1]);
        $this->panel('serverLinkStrainImage', $first, ['confirm' => 'true'])->assertConflict();
        $second = $this->choice($image);
        $this->strain = app(StrainCatalog::class)->save($this->owner, ['version' => 1, 'name' => 'New name'], $this->strain);
        $this->panel('serverLinkStrainImage', $second, ['confirm' => 'true'])->assertConflict();
        $image = $library->update($this->owner, $image, ['is_archived' => true, 'version' => 2]);
        $note = $library->upload($this->owner, ['title' => 'Note'], UploadedFile::fake()->createWithContent('note.txt', 'Private text'));
        $this->panel('serverStrainImages')->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.screen', 'serverUploadImage');
        foreach ([$this->choice($image), $this->choice($note), 'malformed', $first.':extra'] as $invalid) {
            $this->panel('serverLinkStrainImage', $invalid, ['confirm' => 'true'])->assertUnprocessable();
        }
        $this->assertDatabaseCount('strain_photos', 0);
        $this->assertSame(2, $this->strain->fresh()->version);
    }

    public function test_paging_excludes_existing_links_before_limiting_the_picker(): void
    {
        $images = collect(range(1, 21))->map(fn ($index) => $this->image("Photo $index"));
        $first = $this->panel('serverStrainImages')->assertOk()->assertJsonPath('data.hasNext', true)
            ->assertJsonCount(21, 'data.rows')->json('data.rows');
        $last = $this->panel('serverStrainImages', page: 2)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonCount(1, 'data.rows')->json('data.rows.0.id');
        $this->assertNotContains($last, array_column($first, 'id'));
        $this->strain->photos()->attach($images->pluck('id'));
        $this->image('Available');
        $this->panel('serverStrainImages')->assertOk()->assertJsonPath('data.hasNext', false)->assertJsonCount(2, 'data.rows');
        $this->panel('serverStrainPhotos')->assertOk()->assertJsonPath('data.hasNext', true)->assertJsonCount(22, 'data.rows');
        $this->panel('serverStrainPhotos', page: 2)->assertOk()->assertJsonPath('data.hasNext', false)
            ->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.screen', 'serverFile');
    }

    public function test_native_upload_saves_a_private_image_and_its_link_in_the_same_revision(): void
    {
        $this->connect(User::factory()->create(['location_access' => [], 'permission_grants' => ['strains.manage']]));
        foreach (['jpg', 'png', 'webp'] as $index => $extension) {
            $id = 'strain:'.$this->strain->id.':'.($index + 1);
            $this->panel('serverUploadImage', $id)->assertOk()->assertJsonPath('data.subject', $this->strain->name)
                ->assertJsonPath('data.values', ['photo' => '']);
            $file = UploadedFile::fake()->image('private-name.'.$extension, 240, 120);
            $this->upload($id, $file)->assertOk()->assertExactJson(['data' => ['saved' => true]]);
            $document = Document::where('original_name', 'private-name.'.$extension)->sole();
            $this->assertSame(['strain', $this->strain->id], [$document->subject_kind, $document->subject_snapshot['id']]);
            $this->assertSame('private', Storage::disk('documents')->getVisibility($document->path));
            $this->assertSame($file->getContent(), Storage::disk('documents')->get($document->path));
            $this->assertDatabaseHas('strain_photos', ['strain_id' => $this->strain->id, 'document_id' => $document->id]);
            $this->assertSame($index + 2, $this->strain->fresh()->version);
            $this->upload($id, $file)->assertConflict();
        }
        $this->assertCount(3, Storage::disk('documents')->allFiles());
        $rows = $this->panel('serverStrainPhotos')->assertOk()->assertDontSee('private-name')
            ->assertJsonCount(5, 'data.rows')->json('data.rows');
        foreach (array_slice($rows, 2) as $row) {
            $this->assertPreview($row['thumbnail']);
        }
        $this->assertCount(6, Storage::disk('documents')->allFiles());
    }

    public function test_invalid_or_unauthorized_uploads_never_reach_private_storage(): void
    {
        $id = 'strain:'.$this->strain->id.':1';
        $file = UploadedFile::fake()->image('sample.png');
        $this->panel('serverUploadImage', $id, ['photo' => 'not a file'])->assertUnprocessable();
        $this->upload($id, $file, ['disk' => 'documents_s3'])->assertUnprocessable();
        $this->upload($this->strain->id, $file)->assertUnprocessable();
        $this->upload($id, UploadedFile::fake()->createWithContent('spoof.jpg', $file->getContent()))->assertUnprocessable();
        $this->upload($id, UploadedFile::fake()->createWithContent('broken.png', substr($file->getContent(), 0, 33)))->assertUnprocessable();
        $this->upload($id, UploadedFile::fake()->createWithContent('text.txt', 'Private text'))->assertUnprocessable();
        $this->upload($id, UploadedFile::fake()->image('oversize.png')->size(2049))->assertUnprocessable();
        $this->connect(User::factory()->create());
        $this->panel('serverUploadImage', $id)->assertForbidden();
        $this->upload($id, $file)->assertForbidden();
        $this->assertDatabaseCount('documents', 0);
        $this->assertSame([], Storage::disk('documents')->allFiles());
    }

    public function test_a_late_conflict_rolls_back_both_the_document_and_its_private_object(): void
    {
        $this->mock(StrainCatalog::class)->shouldReceive('save')->once()->andThrow(new CatalogException('catalog.errors.conflict'));
        $this->upload('strain:'.$this->strain->id.':1', UploadedFile::fake()->image('sample.jpg'))->assertConflict();
        $this->assertDatabaseCount('documents', 0);
        $this->assertDatabaseCount('strain_photos', 0);
        $this->assertSame([], Storage::disk('documents')->allFiles());
    }

    public function test_an_unavailable_image_keeps_its_caption_without_sending_the_original(): void
    {
        $image = $this->image('Missing');
        $this->assertPreview($this->panel('serverStrainImages')->assertOk()->json('data.rows.1.thumbnail'));
        $derivative = collect(Storage::disk('documents')->files($image->id))->reject(fn ($path) => $path === $image->path)->sole();
        $this->assertSame('private', Storage::disk('documents')->getVisibility($derivative));
        Storage::disk('documents')->delete($image->path);
        $this->panel('serverStrainImages')->assertOk()->assertJsonPath('data.rows.1.name', 'Missing')
            ->assertJsonMissingPath('data.rows.1.thumbnail')->assertDontSee('private-name');
    }

    public function test_plant_gallery_and_library_share_all_visible_sources_and_preserve_the_old_cover(): void
    {
        $editor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $this->connect($editor);
        $site = Site::create(['name' => 'Site']);
        $zone = $site->rooms()->create(['name' => 'Room'])->zones()->create(['name' => 'Zone']);
        $plant = app(PlantTracking::class)->create($editor, [
            'request_id' => (string) Str::uuid(), 'planned' => true, 'strain_id' => $this->strain->id,
            'location' => ['type' => 'zone', 'id' => $zone->id],
        ]);
        $inherited = $this->image('Inherited');
        $event = $this->image('Dated');
        $own = $this->image('Selected');
        $this->strain->photos()->attach($inherited->id);
        $plant->events()->firstOrFail()->documents()->attach($event->id);
        $gallery = $this->link('serverPlant', $plant->id, 'serverPlantPhotos');
        $this->assertSame($plant->id, $gallery);
        $this->panel('serverPlantPhotos', $gallery)->assertOk()->assertJsonCount(5, 'data.rows')
            ->assertJsonPath('data.rows.2.screen', 'serverChooseCover')->assertJsonPath('data.rows.2.id', 'plant:'.$plant->id)
            ->assertJsonPath('data.rows.3.id', $inherited->id)->assertJsonPath('data.rows.3.badge', 'serverCurrentCover')
            ->assertJsonPath('data.rows.4.id', $event->id);
        $picker = $this->link('serverPlantPhotos', $gallery, 'serverRecordImages');
        $this->assertSame('plant:'.$plant->id, $picker);
        $this->panel('serverRecordImages', $picker)->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonPath('data.rows.1.name', $own->title);
        $confirm = $this->link('serverRecordImages', $picker, 'serverLinkRecordImage');
        foreach ([$inherited, $event] as $existing) {
            $this->panel('serverLinkRecordImage', str_replace($own->id, $existing->id, $confirm), ['confirm' => 'true'])->assertConflict();
        }
        $this->panel('serverLinkRecordImage', $confirm)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverLinkRecordImage', $confirm, ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame($own->id, $plant->refresh()->photo_document_id);
        $this->panel('serverLinkRecordImage', $confirm, ['confirm' => 'true'])->assertConflict();
        $upload = $this->link('serverRecordImages', $picker, 'serverUploadImage');
        $this->assertSame($picker.':2', $upload);
        $this->upload($upload, UploadedFile::fake()->image('plant.jpg'))->assertOk();
        $this->upload($upload, UploadedFile::fake()->image('repeat.jpg'))->assertConflict();
        $uploaded = Document::where('original_name', 'plant.jpg')->sole();
        $this->assertSame(['zone', $zone->id], [$uploaded->subject_kind, $uploaded->zone_id]);
        $this->assertSame($uploaded->id, $plant->refresh()->photo_document_id);
        $this->assertSame(3, $plant->version);
        $this->assertDatabaseHas('plant_photos', ['plant_id' => $plant->id, 'document_id' => $own->id]);
        $this->panel('serverPlantPhotos', $gallery)->assertOk()->assertJsonCount(7, 'data.rows')
            ->assertJsonPath('data.rows.2.screen', 'serverChooseCover')->assertJsonPath('data.rows.3.id', $uploaded->id)
            ->assertJsonPath('data.rows.3.badge', 'serverCurrentCover');
        $this->panel('serverRecordImages', $picker)->assertOk()->assertJsonCount(1, 'data.rows');

        $plant->update(['phase' => 'archived']);
        $this->panel('serverPlantPhotos', $gallery)->assertOk()->assertJsonCount(4, 'data.rows')->assertJsonMissing(['screen' => 'serverUploadImage']);
        $this->panel('serverRecordImages', $picker)->assertConflict();
        $this->upload($picker.':3', UploadedFile::fake()->image('archived.jpg'))->assertConflict();
        $this->connect(User::factory()->create(['permission_grants' => ['plants.manage'], 'location_access' => []]));
        $this->panel('serverPlantPhotos', $gallery)->assertNotFound();
        $this->upload($picker.':3', UploadedFile::fake()->image('outside.jpg'))->assertNotFound();
        $this->assertDatabaseCount('documents', 4);
    }

    public function test_location_photos_share_the_editor_revision_even_within_the_same_second(): void
    {
        $this->freezeTime();
        $this->connect(User::factory()->create(['permission_grants' => ['locations.manage']]));
        $site = Site::create(['name' => 'Site']);
        $room = $site->rooms()->create(['name' => 'Room']);
        $zone = $room->zones()->create(['name' => 'Zone']);
        $available = $this->image('From library');
        foreach ([$site, $room, $zone] as $location) {
            $key = $location->kind().':'.$location->id;
            $gallery = $this->link('serverLocation', $key, 'serverLocationPhotos');
            $this->assertSame($key, $gallery);
            $editor = $this->link('serverLocation', $key, 'serverEdit'.ucfirst($location->kind()));
            $picker = $this->link('serverLocationPhotos', $gallery, 'serverRecordImages');
            $this->assertSame($key, $picker);
            $upload = $this->link('serverLocationPhotos', $gallery, 'serverUploadImage');
            $this->assertSame($editor, $upload);
            $choice = $this->link('serverRecordImages', $picker, 'serverLinkRecordImage', 'From library');
            $this->assertLessThanOrEqual(160, strlen($choice));
            $this->panel('serverLinkRecordImage', $choice, ['confirm' => 'true'])->assertOk();
            $this->assertSame($available->id, $location->refresh()->photo_document_id);
            $this->upload($upload, UploadedFile::fake()->image('stale.png'))->assertConflict();
            $upload = $this->link('serverRecordImages', $picker, 'serverUploadImage');
            $this->panel('serverUploadImage', $upload)->assertOk()->assertJsonPath('data.subject', $location->name);
            $this->upload($upload, UploadedFile::fake()->image($location->kind().'.jpg'))->assertOk();
            $this->upload($upload, UploadedFile::fake()->image('stale.png'))->assertConflict();
            $photo = $location->refresh()->photoDocument;
            $this->assertSame($location->kind(), $photo->subject_kind);
            $this->assertSame($location->id, $photo->subject_snapshot['id']);
            $this->panel('serverLocationPhotos', $gallery)->assertOk()->assertJsonCount(5, 'data.rows')
                ->assertJsonPath('data.rows.2.screen', 'serverChooseCover')->assertJsonPath('data.rows.2.id', $key)
                ->assertJsonPath('data.rows.3.id', $photo->id)->assertJsonPath('data.rows.3.badge', 'serverCurrentCover')
                ->assertJsonPath('data.rows.4.id', $available->id);
            $choice = $this->link('serverChooseCover', $key, 'serverSetCover');
            $this->assertLessThanOrEqual(160, strlen($choice));
            $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertOk();
            $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertConflict();
            $this->assertSame($available->id, $location->refresh()->photo_document_id);
            $this->assertSame(2, $location->photos()->count());
            $this->panel('serverLocationPhotos', $gallery)->assertOk()->assertJsonPath('data.rows.3.id', $available->id)
                ->assertJsonPath('data.rows.3.badge', 'serverCurrentCover')->assertJsonPath('data.rows.4.id', $photo->id);
        }
        $this->assertDatabaseCount('documents', 4);
    }

    public function test_cover_picker_shows_only_linked_previews_and_requires_a_current_choice_and_confirmation(): void
    {
        $site = Site::create(['name' => 'South']);
        $this->connect(User::factory()->create(['permission_grants' => ['locations.manage']]));
        $key = 'site:'.$site->id;
        $first = $this->image('Current');
        $next = app(DocumentLibrary::class)->upload($this->owner, ['title' => 'Portrait'], UploadedFile::fake()->image('hidden.png', 120, 240));
        $other = $this->image('Unlinked');
        $site->photos()->attach($first->id);
        $site->forceFill(['photo_document_id' => $first->id])->save();
        $this->panel('serverLocationPhotos', $key)->assertOk()->assertJsonMissing(['screen' => 'serverChooseCover']);
        $site->photos()->attach($next->id);
        $picker = $this->link('serverLocationPhotos', $key, 'serverChooseCover');
        $rows = $this->panel('serverChooseCover', $picker)->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonPath('data.rows.0.badge', 'serverCurrentCover')->assertJsonPath('data.rows.0.id', $first->id)
            ->assertJsonPath('data.rows.1.screen', 'serverSetCover')->assertJsonPath('data.rows.1.name', $next->title)
            ->assertDontSee('Unlinked')->assertDontSee('hidden.png')->assertDontSee($next->path)->json('data.rows');
        $this->assertPreview($rows[0]['thumbnail']);
        $this->assertNotSame($rows[0]['thumbnail'], $rows[1]['thumbnail']);
        $choice = $rows[1]['id'];
        $this->panel('serverSetCover', $choice)->assertOk()->assertJsonPath('data.values', ['confirm' => 'false'])
            ->assertJsonPath('data.subject', 'Portrait → South')->assertJsonPath('data.rows.0.id', $next->id)
            ->assertJsonPath('data.rows.0.thumbnail', $rows[1]['thumbnail'])->assertDontSee('hidden.png');
        foreach ([$first, $other] as $invalid) {
            $forged = str_replace($next->id, $invalid->id, $choice);
            $this->panel('serverSetCover', $forged, ['confirm' => 'true'])->assertConflict();
        }
        $this->panel('serverSetCover', $choice, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverSetCover', $choice, ['confirm' => 'true', 'id' => $other->id])->assertUnprocessable();
        $this->panel('serverChooseCover', $picker, ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverSetCover', $choice, page: 2)->assertUnprocessable();
        $site->photos()->detach($next->id);
        $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertConflict();
        $site->photos()->attach($next->id);
        app(DocumentLibrary::class)->update($this->owner, $next, ['title' => 'Updated', 'version' => 1]);
        $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertConflict();
        $new = $this->link('serverChooseCover', $picker, 'serverSetCover');
        $this->connect(User::factory()->create(['permission_grants' => []]));
        $this->panel('serverLocationPhotos', $key)->assertOk()->assertJsonMissing(['screen' => 'serverChooseCover'])
            ->assertJsonPath('data.rows.0.badge', 'serverCurrentCover');
        $this->panel('serverChooseCover', $picker)->assertForbidden();
        $this->panel('serverSetCover', $new, ['confirm' => 'true'])->assertForbidden();
        $this->assertSame($first->id, $site->fresh()->photo_document_id);
    }

    public function test_plant_can_use_an_event_or_inherited_image_while_strains_keep_their_automatic_cover(): void
    {
        $editor = User::factory()->create(['permission_grants' => ['plants.manage', 'strains.manage']]);
        $this->connect($editor);
        $plant = app(PlantTracking::class)->create($editor, [
            'request_id' => (string) Str::uuid(), 'planned' => true, 'strain_id' => $this->strain->id,
            'location' => ['type' => 'site', 'id' => Site::create(['name' => 'South'])->id],
        ]);
        $inherited = $this->image('Inherited');
        $event = $this->image('Inspection');
        $this->strain->photos()->attach($inherited->id);
        $plant->events()->firstOrFail()->documents()->attach($event->id);
        $picker = $this->link('serverPlantPhotos', $plant->id, 'serverChooseCover');
        $choice = $this->link('serverChooseCover', $picker, 'serverSetCover');
        $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertOk();
        $this->assertSame($event->id, $plant->refresh()->photo_document_id);
        $this->panel('serverSetCover', $choice, ['confirm' => 'true'])->assertConflict();
        $inheritedChoice = $this->link('serverChooseCover', $picker, 'serverSetCover');
        $this->panel('serverSetCover', $inheritedChoice, ['confirm' => 'true'])->assertOk();
        $this->assertSame($inherited->id, $plant->refresh()->photo_document_id);
        $this->assertSame(3, $plant->version);
        $this->assertDatabaseHas('plant_photos', ['plant_id' => $plant->id, 'document_id' => $event->id]);
        $this->panel('serverStrainPhotos')->assertOk()->assertJsonMissing(['screen' => 'serverChooseCover']);
        $this->panel('serverChooseCover', 'strain:'.$this->strain->id)->assertUnprocessable();
        $this->panel('serverSetCover', 'strain:'.$this->choice($inherited), ['confirm' => 'true'])->assertUnprocessable();
        $stale = $this->link('serverChooseCover', $picker, 'serverSetCover');
        $plant->update(['phase' => 'archived']);
        $this->panel('serverChooseCover', $picker)->assertConflict();
        $this->panel('serverSetCover', $stale, ['confirm' => 'true'])->assertConflict();
        $this->assertDatabaseCount('documents', 2);
    }

    public function test_ancestor_navigation_never_grants_photo_access_and_readers_cannot_manage_links(): void
    {
        $site = Site::create(['name' => 'Site']);
        $room = $site->rooms()->create(['name' => 'Room']);
        $zone = $room->zones()->create(['name' => 'Zone']);
        $this->connect(User::factory()->create(['permission_grants' => ['locations.manage']]));
        $key = 'room:'.$room->id;
        $upload = $this->link('serverLocationPhotos', $key, 'serverUploadImage');
        $private = $this->image('Private', $site);
        $room->photos()->attach($private->id);
        $this->connect(User::factory()->create(['permission_grants' => ['locations.manage'],
            'location_access' => [['type' => 'zone', 'id' => $zone->id]]]));
        $this->panel('serverLocation', $key)->assertOk()->assertJsonMissing(['screen' => 'serverLocationPhotos']);
        $this->panel('serverLocationPhotos', $key)->assertNotFound();
        $this->panel('serverChooseCover', $key)->assertNotFound();
        $this->panel('serverRecordImages', $key)->assertNotFound();
        $this->panel('serverUploadImage', $upload)->assertNotFound();
        $this->upload($upload, UploadedFile::fake()->image('outside.jpg'))->assertNotFound();
        $allowed = 'zone:'.$zone->id;
        $allowedUpload = $this->link('serverLocationPhotos', $allowed, 'serverUploadImage');
        $this->panel('serverRecordImages', $allowed)->assertOk()->assertJsonCount(1, 'data.rows')->assertDontSee('Private');
        $this->panel('serverLinkRecordImage', $allowedUpload.':'.$private->id.':1', ['confirm' => 'true'])->assertNotFound();
        $zone->photos()->attach($private->id);
        $this->panel('serverChooseCover', $allowed)->assertOk()->assertJsonCount(0, 'data.rows')->assertDontSee('Private');
        $this->panel('serverSetCover', $allowedUpload.':'.$private->id.':1', ['confirm' => 'true'])->assertNotFound();
        $this->connect(User::factory()->create(['permission_grants' => []]));
        $this->panel('serverLocationPhotos', $key)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.name', 'Private');
        $this->panel('serverRecordImages', $key)->assertForbidden();
        $this->panel('serverUploadImage', $upload)->assertForbidden();
        $this->upload($upload, UploadedFile::fake()->image('unauthorized.jpg'))->assertForbidden();
        $this->assertDatabaseCount('documents', 1);
    }

    public function test_photo_targets_are_strictly_typed_and_versioned(): void
    {
        $site = Site::create(['name' => 'Room']);
        $this->connect(User::factory()->create(['permission_grants' => ['locations.manage', 'strains.manage']]));
        $id = $site->id;
        $this->panel('serverLocationPhotos', 'plant:'.$id)->assertUnprocessable();
        $this->panel('serverPlantPhotos', 'site:'.$id)->assertUnprocessable();
        $this->panel('serverRecordImages', 'strain:'.$this->strain->id)->assertUnprocessable();
        $this->panel('serverRecordImages', 'site:'.$id.':1')->assertUnprocessable();
        $this->panel('serverLinkRecordImage', 'strain:'.$this->strain->id.':1:'.$id.':1')->assertUnprocessable();
        foreach (['site:'.$id.':1', 'site:'.$id.':'.str_repeat('A', 64), 'plant:foo:1', 'unknown:'.$id.':1',
            'strain:'.$this->strain->id.':01', 'strain:'.$this->strain->id.':1:more', $this->strain->id.':1'] as $bad) {
            $this->panel('serverUploadImage', $bad)->assertUnprocessable();
            $this->upload($bad, UploadedFile::fake()->image('reject.png'))->assertUnprocessable();
        }
        $this->assertSame([], Storage::disk('documents')->allFiles());
    }
}
