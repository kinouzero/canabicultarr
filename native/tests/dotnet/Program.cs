using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Canabicultarr.Prototype;

if (args is ["--sync", var profileId, var step])
{
    try { ServerSync.Run(Guid.ParseExact(profileId, "D"), step); }
    catch (Exception error)
    {
        Console.Error.WriteLine($"Server sync failed at {step}: {error.GetType().Name}");
        Environment.ExitCode = 1;
    }
    return;
}

if (args is ["--share"] or ["--share-resume"])
{
    await SharingSmoke.Run(pauseForSleep: args[0] == "--share-resume");
    return;
}

if (args is ["--window", var appDirectory])
{
    if (!OperatingSystem.IsWindows() || !Environment.UserInteractive)
        throw new InvalidOperationException("Run the window test in an interactive Windows session.");
    var folder = Path.GetFullPath(appDirectory);
    using var app = Process.Start(new ProcessStartInfo(Path.Combine(folder, "Canabicultarr.Desktop.exe"))
    {
        WorkingDirectory = folder,
        UseShellExecute = false
    }) ?? throw new Exception("Could not start WinUI");
    try
    {
        var clock = Stopwatch.StartNew();
        while (clock.Elapsed < TimeSpan.FromMinutes(2))
        {
            if (app.WaitForExit(500)) throw new Exception($"WinUI exited before activation ({app.ExitCode:X8})");
            app.Refresh();
            if (app.MainWindowTitle != "Canabicultarr" || !app.Responding) continue;
            if (!app.CloseMainWindow() || !app.WaitForExit(30000) || app.ExitCode != 0)
                throw new Exception("WinUI failed to close cleanly");
            Console.WriteLine("WinUI window opened, responded and closed");
            return;
        }
        throw new TimeoutException("WinUI did not show a responsive window");
    }
    finally { if (!app.HasExited) app.Kill(); }
}

CheckDisplayPreferences();
CheckUpdateStatus();
CheckLocalEntryFiles();
CheckJournalAttachments();
CheckPlantSelection();
CheckEquipmentSelection();
CheckRecordCards();
CheckPlantGallery();
CheckStockPaging();
CheckConnectedPlants();
CheckConnectedDirectory();
CheckConnectedStatus();
CheckConnectedWorkspace();
var image = Enumerable.Repeat((byte)128, 16 * 8 * 4).ToArray();
try
{
    Sites.AnalyzeImage(image, 16, 8, false);
    throw new Exception("Image-based light measurement must be rejected");
}
catch (InvalidDataException) { }
var heads = Sites.AnalyzeImage(image, 16, 8, true);
if (heads.Issue != "photoBlur" || heads.Quality != "photoInsufficient" || heads.Stage != "")
    throw new Exception("Image report decoding failed");
try
{
    Sites.AnalyzeImage(image, 15, 8, true);
    throw new Exception("Incorrect RGBA size accepted");
}
catch (InvalidDataException) { }
if (Sites.EstimateLight(0.5, 0.25, 50.5) != 101 || !double.IsNaN(Sites.EstimateLight(0.5, 0, 100)))
    throw new Exception("Light reference or invalid baseline handling failed");
Console.WriteLine("Image analysis, calibration and frame validation passed");

var channels = BleChannel.Supported().ToDictionary(channel => channel.Kind);
if (channels["temperature"].Decode([0x85, 0xff]) != -1.23 || channels["air_humidity"].Decode([0xff, 0xff]) != null ||
    channels["battery"].Decode([87]) != 87 || channels["battery"].Decode([101]) != null)
    throw new Exception("Invalid BLE channel decoder");

var profile = Directory.CreateTempSubdirectory("canabicultarr-é-");
try
{
    var sites = new Sites(profile.FullName);
    var stopped = await Task.Run(() => sites.Create("Canceled", new CancellationToken(true)));
    if (stopped.Error != "cancelled") throw new Exception("Cancellation failed");
    var result = await Task.Run(() => sites.Create(" Étage ", CancellationToken.None));
    if (result.Status != 201) throw new Exception("Create failed");
    var duplicate = sites.Create("étage", CancellationToken.None);
    if (duplicate.Error != "locations.errors.nameTaken") throw new Exception("Duplicate accepted");
    var page = new Sites(profile.FullName).List(1, CancellationToken.None);
    if (page.Data.Length != 1 || page.Data[0].Name != "Étage" || page.Data[0].Id != result.Data[0].Id)
        throw new Exception("Read after reopening failed");
    var token = CancellationToken.None;
    var site = page.Data.Single();
    var plant = sites.CreatePlant(site.Id, "Rose", "Flora", token).Data.Single();
    var invitation = sites.ManageSite(site.Id, "invitePlants").Data!;
    if (!invitation.Plants || invitation.Code == null) throw new Exception("Missing plant access on invitation");
    var redeem = new { operation = "redeem", body = new { code = invitation.Code, label = "Phone" } };
    using (var response = JsonDocument.Parse(sites.MobileRequest(site.Id, JsonSerializer.Serialize(redeem))))
    {
        if (response.RootElement.GetProperty("status").GetInt32() != 201)
            throw new Exception("Plant invitation rejected");
    }
    var reader = sites.ManageSite(site.Id, "view").Data!.Devices.Single();
    if (!reader.Plants || reader.Workspace || reader.Label != "Phone") throw new Exception("Incorrect device access");
    var pdf = Path.Combine(profile.FullName, "sample.pdf");
    File.WriteAllText(pdf, "%PDF-test");
    if (sites.ImportSharedDocument(pdf).Status != 201) throw new Exception("Document import failed");
    var files = sites.ManageSite(site.Id, "resources", new { reader.Id, kind = "files" }).Data!.Resources!;
    var file = files.Entries.Single();
    var grant = new { reader.Id, kind = "files", grant = file.Id };
    if (file.Shared || !sites.ManageSite(site.Id, "resources", grant).Data!.Resources!.Entries.Single().Shared)
        throw new Exception("File authorization failed");
    if (!sites.ManageSite(site.Id, "shareWorkspace", new { reader.Id }).Data!.Devices.Single().Workspace)
        throw new Exception("Sharing a workspace failed");
    var renamed = sites.ManageSite(site.Id, "renameDevice", new { reader.Id, label = "Work" }).Data!.Devices.Single();
    if (renamed.Id != reader.Id || renamed.Label != "Work" || !renamed.Plants || !renamed.Workspace)
        throw new Exception("Renaming changed device access");
    if (sites.ManageSite(site.Id, "hideWorkspace", new { reader.Id }).Data!.Devices.Single() is not { Workspace: false, Plants: true })
        throw new Exception("Hiding the workspace should preserve separate plant access");
    if (!sites.ManageSite(site.Id, "shareWorkspace", new { reader.Id }).Data!.Devices.Single().Workspace ||
        sites.ManageSite(site.Id, "hidePlants", new { reader.Id }).Data!.Devices.Single() is not { Workspace: false, Plants: false } ||
        sites.ManageSite(site.Id, "sharePlants", new { reader.Id }).Data!.Devices.Single() is not { Workspace: false, Plants: true } ||
        !sites.ManageSite(site.Id, "resources", new { reader.Id, kind = "files" }).Data!.Resources!.Entries.Single().Shared)
        throw new Exception("Changing plant access affected the file grant");
    if (sites.ManageSite(site.Id, "revoke", new { id = reader.Id }).Data!.Devices.Length != 0)
        throw new Exception("Plant access not revoked");
    var path = Path.Combine(profile.FullName, "photo.png");
    var bytes = Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    CheckPhotoPicker(bytes);
    File.WriteAllBytes(path, bytes);
    var note = string.Concat(Enumerable.Repeat("🌿", 2000));
    var added = sites.AddEntry(plant.Id, note, path, token);
    if (added.Status != 201) throw new Exception($"Photo entry failed ({added.Status}, {added.Error})");
    var created = added.Data.Single();
    File.Delete(path);
    var reopened = new Sites(profile.FullName);
    var restored = reopened.Plants(site.Id, 1, token).Data.Single();
    if (restored.Id != plant.Id || restored.Name != "Flora" || restored.Strain != "Rose")
        throw new Exception("Plant lookup failed");
    var entry = reopened.Entries(restored.Id, 1, token).Data.Single();
    var document = reopened.PlantFiles(restored.Id, 1, token).Data.Single();
    var preview = reopened.PlantFiles(restored.Id, 1, token, photosOnly: true).Data.Single();
    if (document.Path != null || preview.Id != document.Id || preview.Path != entry.PhotoPath)
        throw new Exception("Photo gallery did not return this plant's thumbnail path");
    if (restored.CoverPath != null || reopened.Plants(site.Id, 1, token, includeCovers: true).Data.Single().CoverPath != preview.Path)
        throw new Exception("The plant cover should only be resolved for card queries");
    var saved = reopened.ExportDocument(document.Id, token).Data.Single().File;
    if (document.Id != entry.DocumentId || saved?.Name != $"Canabicultarr-{document.Id}.png" ||
        !bytes.SequenceEqual(saved.Content)) throw new Exception("Journal file export failed");
    if (entry.Note != note || entry.DocumentId != created.DocumentId || entry.OccurredAt != created.OccurredAt)
        throw new Exception("Journal entry changed");
    if (entry.PhotoPath == null || Path.GetFullPath(entry.PhotoPath) != Path.Combine(ResolvedDirectory(profile), "media", created.DocumentId!) ||
        !File.ReadAllBytes(entry.PhotoPath).SequenceEqual(bytes))
        throw new Exception("Lost photo");
    var libraryPath = Path.Combine(profile.FullName, "daylight.png");
    File.WriteAllBytes(libraryPath, bytes);
    var imported = reopened.ImportPhoto(libraryPath, null, token);
    File.Delete(libraryPath);
    var available = reopened.PhotoLibrary(1, "daylight", restored.Id, token).Data.Single();
    if (imported.Status != 201 || imported.Data.Single().Id != available.Id || !File.Exists(available.Path) ||
        reopened.PhotoLibrary(1, "Flora", null, token).Data.Single().Id != document.Id)
        throw new Exception("Photo library search failed");
    if (reopened.AttachPhoto(restored.Id, available.Id, token).Status != 200 ||
        reopened.PhotoLibrary(1, "", restored.Id, token).Data.Length != 0 ||
        reopened.PlantFiles(restored.Id, 1, token, photosOnly: true).Data.Count(row => row.Id == available.Id) != 1 ||
        reopened.Entries(restored.Id, 1, token).Data.Single().Id != entry.Id)
        throw new Exception("Linking a library photo changed the journal or kept it available for this plant");
    var strainId = restored.StrainId ?? throw new Exception("Missing plant strain");
    var strainPath = Path.Combine(profile.FullName, "rose.png");
    File.WriteAllBytes(strainPath, bytes);
    var strainImport = reopened.ImportPhoto(strainPath, strainId, token, strain: true);
    File.Delete(strainPath);
    var strainPhoto = reopened.StrainPhotos(strainId, 1, token).Data.Single();
    if (reopened.Strains(1, "", token, includeCovers: true).Data.Single(row => row.Id == strainId).CoverPath != strainPhoto.Path)
        throw new Exception("The strain card must use its own photo");
    if (strainImport.Status != 201 || strainPhoto.Id != strainImport.Data.Single().Id || !File.Exists(strainPhoto.Path) ||
        reopened.PhotoLibrary(1, "daylight", strainId, token, strain: true).Data.Single().Id != available.Id ||
        reopened.AttachPhoto(strainId, available.Id, token, strain: true).Status != 200 ||
        reopened.PhotoLibrary(1, "daylight", strainId, token, strain: true).Data.Length != 0 ||
        reopened.StrainPhotos(strainId, 1, token).Data.Length != 2)
        throw new Exception("Strain photo import, preview or reuse failed");
    var inherited = reopened.PlantFiles(restored.Id, 1, token, photosOnly: true).Data;
    if (inherited.Length != 3 || inherited.Single(row => row.Id == strainPhoto.Id).Path != strainPhoto.Path ||
        inherited.Count(row => row.Id == available.Id) != 1 || reopened.Entries(restored.Id, 1, token).Data.Single().Id != entry.Id)
        throw new Exception("Strain photos should appear once in the plant gallery without journal changes");
    CheckFolders(reopened, strainPhoto, pdf, token);
    CheckLocalTools(reopened, site, restored, token);
    CheckWorkspace(reopened, site, token);
    var (moved, greenhouse) = CheckDashboard(reopened, token);
    CheckSuggestion(reopened, greenhouse.Id, moved.Id, token);
    CheckLocationPhotos(reopened, greenhouse.Id, profile.FullName, bytes, token);
    CheckBatch(reopened, moved, token);
    CheckStrainBatch(reopened, token);
    CheckStrainCatalog(reopened, token);
    CheckStagePaths(reopened, restored.Id, token);
    CheckCustomStage(reopened, site.Id, restored.Id, token);
    var weighed = CheckHarvestWeight(reopened, site.Id, token);
    var archive = Path.Combine(profile.FullName, "backup.cana");
    var destination = new Sites(Path.Combine(profile.FullName, "copy"));
    var password = $"Échantillon-{Guid.NewGuid()}";
    if (sites.Backup(archive, false, password, token) != null)
        throw new Exception("Standalone backup export failed");
    CheckBackupVerification(sites, profile.FullName, archive, password, token);
    if (destination.Backup(archive, true, password, token) != null ||
        destination.Backup(archive, true, password, token) != "backupNotEmpty")
        throw new Exception("Standalone backup failed");
    if (destination.Stages(weighed, 1, token).Data.Single(row => row.HarvestWeightGrams != null) is not
        { Stage: "maturation", HarvestWeightGrams: "125.50" })
        throw new Exception("Encrypted restore lost the weight or attached it to a different stage");
    var restoredPlant = destination.Plant(moved.Id, token).Data.Single();
    if (restoredPlant.Room != moved.Room || restoredPlant.Zone != moved.Zone || restoredPlant.NextReminder != moved.NextReminder ||
        restoredPlant.Traits != moved.Traits || restoredPlant.StrainId != moved.StrainId)
        throw new Exception("Plant location, strain or reminder changed after restore");
    var linked = destination.PlantFiles(plant.Id, 1, token, photosOnly: true).Data.Single(row => row.Id == available.Id);
    if (!File.Exists(linked.Path)) throw new Exception("Linked library photo lost after restore");
    if (destination.StrainPhotos(strainId, 1, token).Data.Length != 2 ||
        !destination.PlantFiles(plant.Id, 1, token, photosOnly: true).Data.Any(row => row.Id == strainPhoto.Id))
        throw new Exception("Strain gallery lost after restore");
    var copied = destination.Entries(plant.Id, 1, token).Data.Single();
    if (copied.DocumentId != created.DocumentId || copied.AttachmentCount != 1 || copied.PhotoPath == null ||
        !File.ReadAllBytes(copied.PhotoPath).SequenceEqual(bytes) ||
        destination.Items(1, token).Data.Single().Balance != 100)
        throw new Exception("Journal photo or stock lost after restore");
    var restoredCatalog = destination.Strains(2, "Catalog ", token);
    if (restoredCatalog.StrainCount != 22 ||
        !restoredCatalog.Data.Select(row => row.Name).SequenceEqual(["Catalog 21", "Catalog 21 extra"]))
        throw new Exception("Strain catalog paging changed after encrypted restore");
    Console.WriteLine("Encrypted backup, photo, ledger and occupied target passed");
    CheckWateringDefaults(destination, site.Id, token);
    CheckRepotting(destination, site.Id, token);
    const string origin = "https://server.example.test:8443";
    var link = origin + "/#native-pairing=" + new string('a', 43);
    if (reopened.Connection(new { operation = "resolve", link }).Origin != origin ||
        reopened.Connection(new { operation = "resolve", address = "http://host" }).Error != "invalidLink")
        throw new Exception("Invalid server boundary");
    var session = System.Text.Json.JsonSerializer.Serialize(new
    {
        origin, installationId = Guid.NewGuid(), accountId = Guid.NewGuid(), deviceId = Guid.NewGuid(),
        expiresAt = "2021-01-01T00:00:00Z", token = new string('a', 64)
    });
    var expired = reopened.Connection(new { operation = "refresh", session });
    var upload = reopened.Connection(new
    {
        operation = "refresh", session, media = new { kind = "addPhoto", id = plant.Id }
    }, bytes);
    if (upload.State?.Error != "sessionExpired" || upload.State.Pending != 0)
        throw new Exception("Photo upload accepted for an expired session");
    if (expired.State?.Error != "sessionExpired" || expired.State.Sites.Length != 0 ||
        reopened.Connection(new { operation = "disconnect", session }).Error != null)
        throw new Exception("Expired connection did not fail closed");
    Console.WriteLine(".NET passed: origin, expiry, disconnect, UTF-8, cancellation, errors, plant, journal, photo, reopen");
}
finally
{
    profile.Delete(recursive: true);
}

if (OperatingSystem.IsWindows() && args.Contains("--vault"))
{
    var target = $"app.canabicultarr.test.{Guid.NewGuid():N}";
    var vault = new SessionVault(target);
    const string sample = "Test éphémère 🌱";
    vault.Save(sample, hello: true);
    try
    {
        var reopened = new SessionVault(target);
        if (reopened.Read(false, out var locked) != true || locked != null ||
            reopened.Read(true, out var unlocked) != true || unlocked != sample)
            throw new Exception("Credential verification gate failed");
        try
        {
            reopened.Save("replacement", hello: false);
            throw new Exception("Existing credential overwritten");
        }
        catch (IOException) { }
    }
    finally { vault.Remove(); }
    if (vault.Read(false, out _) != null) throw new Exception("Credential not removed");
    Console.WriteLine("Windows credential storage, verification gate and cleanup passed");
}

static void CheckBackupVerification(Sites sites, string root, string encrypted, string password, CancellationToken token)
{
    var plain = Path.Combine(root, "preview.cana");
    if (sites.Backup(plain, false, "", token) != null) throw new Exception("Plain backup export failed");
    var active = Path.Combine(root, "profile.sqlite");
    var before = File.ReadAllBytes(active);
    var original = File.ReadAllBytes(encrypted);
    var (error, totals) = sites.VerifyBackup(encrypted, password, token);
    if (error != null || totals is not { Sites: > 0, Plants: > 0, Documents: > 0 })
        throw new Exception("Verification must report the encrypted backup's contents with an occupied profile");
    if (sites.VerifyBackup(encrypted, "", token).Error != "backupNeedsPassword" ||
        sites.VerifyBackup(encrypted, password + "!", token) is not ("backupInvalid", null) ||
        sites.VerifyBackup(plain, "", new CancellationToken(true)).Error != "cancelled")
        throw new Exception("Cancelled or locked backups must not appear verified");
    var unopened = Path.Combine(root, "unopened");
    var checkedPlain = new Sites(unopened).VerifyBackup(plain, "", token);
    if (checkedPlain.Error != null || checkedPlain.Totals != totals || Directory.Exists(unopened) ||
        !before.SequenceEqual(File.ReadAllBytes(active)) || !original.SequenceEqual(File.ReadAllBytes(encrypted)))
        throw new Exception("Verification changed a profile or archive, or returned inconsistent totals");
}

static void CheckLocalEntryFiles()
{
    var file = new WorkspaceRow("", "Lab notes", "application/pdf", null, "", "entryFile",
        Guid.NewGuid().ToString("D"), false);
    if (!LocalValues.LocalEntryFile(false, "filesTab", file) ||
        LocalValues.LocalEntryFile(true, "filesTab", file) ||
        !LocalValues.LocalEntryFile(false, "fileExplorer", file) ||
        LocalValues.LocalEntryFile(true, "fileExplorer", file) ||
        !LocalValues.LocalEntryFile(false, "entryReview", file) ||
        !LocalValues.LocalEntryFile(false, "entryReview", file with { Detail = "image/webp" }) ||
        LocalValues.LocalEntryFile(true, "entryReview", file) ||
        LocalValues.LocalEntryFile(false, "guestJournal", file) ||
        LocalValues.LocalEntryFile(false, "entryReview", file with { Id = "../file" }) ||
        LocalValues.LocalEntryFile(false, "entryReview", file with { Detail = "text/html" }))
        throw new Exception("Only reviewed local media may open the document preview");
    var photo = file with { Detail = "image/png" };
    foreach (var screen in new[] { "locations", "room", "zone", "locationCovers", "locationCover" })
        if (!LocalValues.LocalEntryFile(false, screen, photo) || LocalValues.LocalEntryFile(true, screen, photo))
            throw new Exception("Location previews must be scoped to local profiles");
    if (LocalValues.CompletedWorkspacePickers("locationCover", ["locationCovers", "zone"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("newChannel", ["device"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("guestNewChannel", ["guestChannelTypes", "guestDevice"]) != 1)
        throw new Exception("Saving must skip a completed picker");
    if (LocalValues.CompletedWorkspacePickers("entryAttach", ["entryLibrary", "entryReview"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("entryCorrect", ["entryReview"]) != 0)
        throw new Exception("Saving a journal entry must return to the refreshed review");
}

static void CheckJournalAttachments()
{
    var profile = Directory.CreateTempSubdirectory("canabicultarr-entry-");
    try
    {
        var pdf = Path.Combine(profile.FullName, "résumé.pdf");
        var photo = Path.Combine(profile.FullName, "image.PNG");
        var large = Path.Combine(profile.FullName, "large.webp");
        File.WriteAllText(pdf, "%PDF-1.7\n%%EOF");
        File.WriteAllBytes(photo, Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="));
        var first = EntryAttachments.Empty.Append([pdf]).Selection;
        var draft = first.Append([photo]).Selection;
        var failed = draft.Append([pdf, Path.Combine(profile.FullName, "notes.txt")]);
        var ten = draft.Append(Enumerable.Repeat(pdf, 8).ToArray()).Selection;
        if (draft.Items.Count != 2 || first.Items.Count != 1 || failed.Selection != draft ||
            failed.Error != "entryFilesInvalid" || ten.Items.Count != 10 ||
            ten.Append([pdf]).Error != "entryFilesLimit")
            throw new Exception("Attachment batches should keep the last valid selection on failure");
        using (var stream = File.Create(large)) stream.SetLength(10 * 1024 * 1024 - first.Size);
        var exact = first.Append([large]).Selection;
        if (exact.Size != 10 * 1024 * 1024 || exact.Append([pdf]).Error != "entryFilesLimit")
            throw new Exception("The combined attachment byte limit should apply before reading");

        var token = CancellationToken.None;
        var sites = new Sites(profile.FullName);
        var site = sites.Create("Attachments", token).Data.Single();
        var plant = sites.CreatePlant(site.Id, "Rose", "Leaf", token).Data.Single();
        sites.RecordStage(plant.Id, "growth", token);
        var care = new { requestId = Guid.NewGuid().ToString(), kind = "wateringPlain", title = "Water", detail = "1" };
        var added = sites.AddEntryFiles(plant.Id, "Observation", draft, token, care);
        if (added.Status != 201 || added.Data.Single().Id != care.requestId ||
            sites.AddEntryFiles(plant.Id, "Observation", draft, token, care).Status != 201 ||
            sites.AddEntryFiles(plant.Id, "Observation", first, token, care).Error != "careConflict")
            throw new Exception("A retry must preserve the identity of the complete care attachment set");
        var linked = sites.Workspace("entryReview", care.requestId, token).Panel!.Rows
            .Where(row => row.Screen == "entryFile").ToDictionary(row => row.Name);
        if (linked.Count != 2 || linked["résumé.pdf"].Detail != "application/pdf" ||
            linked["image.PNG"].Detail != "image/png" || linked["image.PNG"].Id != added.Data.Single().DocumentId)
            throw new Exception("Journal review must preserve each basename and its matching bytes");
        File.AppendAllText(photo, "changed");
        if (sites.AddEntryFiles(plant.Id, "Draft", draft, token).Error != "entryFilesInvalid")
            throw new Exception("An attachment changed after selection");
        var note = sites.AddEntryFiles(plant.Id, "Draft", draft.Remove(1), token).Data.Single();
        if (note.DocumentId != null || sites.Workspace("entryReview", note.Id, token).Panel!.Rows
            .Single(row => row.Screen == "entryFile").Name != "résumé.pdf")
            throw new Exception("A PDF-only entry should be available without a cover photo");
    }
    finally { profile.Delete(recursive: true); }
}

static void CheckUpdateStatus()
{
    var calls = 0;
    var available = Sites.CheckUpdate("0.2.0+buildhash", version =>
    {
        if (version != "0.2.0" || ++calls != 1) throw new Exception("Unexpected installed release sent to update bridge");
        return """{"status":"serverAboutAvailable","latest":"0.3.0"}""";
    });
    if (available != new AppUpdate("serverAboutAvailable", "0.3.0") || calls != 1)
        throw new Exception("Available update did not expose the latest release");
    var preview = Sites.CheckUpdate("0.0.0+buildhash", version =>
        version == "" ? """{"status":"serverAboutUnknown"}""" : throw new Exception("Invalid preview version"));
    if (preview != new AppUpdate("serverAboutUnknown") ||
        Sites.CheckUpdate("0.3.0", _ => """{"status":"serverAboutLimited"}""").Status != "serverAboutLimited")
        throw new Exception("The update check lost a versionless result");
    foreach (var response in new string?[] { null, "{", """{"status":"arbitraryLabel"}""",
        """{"status":"serverAboutCurrent","latest":"https://example.test/"}""" })
        if (Sites.CheckUpdate(null, _ => response) != new AppUpdate("serverAboutUnavailable"))
            throw new Exception("Invalid release data was displayed");
}

static void CheckDisplayPreferences()
{
    var directory = Directory.CreateTempSubdirectory("canabicultarr-preferences-");
    var culture = CultureInfo.CurrentCulture;
    var ui = CultureInfo.CurrentUICulture;
    var defaultCulture = CultureInfo.DefaultThreadCurrentCulture;
    var defaultUi = CultureInfo.DefaultThreadCurrentUICulture;
    try
    {
        CultureInfo.CurrentCulture = CultureInfo.CurrentUICulture = CultureInfo.GetCultureInfo("en-GB");
        var path = directory.FullName;
        var marker = Path.Combine(path, "open-server");
        File.WriteAllText(marker, "connected");
        File.WriteAllText(Path.Combine(path, "appearance"), "dark");
        var options = new DisplayPreferences(path);
        options.ApplyStartupLanguage();
        if (LocalValues.DisplayLanguage != "en" || CultureInfo.CurrentCulture.Name != "en-GB" ||
            options.Palette.Value != "botanical" || options.Theme.Value != "dark" ||
            !options.Language.Save(2) || !options.Palette.Save(1) || LocalValues.DisplayLanguage != "en")
            throw new Exception("App preferences lost the system locale or changed an active session");
        var french = new DisplayPreferences(path);
        french.ApplyStartupLanguage();
        if (LocalValues.DisplayLanguage != "fr" || 1.5m.ToString("F1") != "1,5" ||
            french.Palette.Value != "ocean" || french.Theme.Value != "dark" || !french.Language.Save(1))
            throw new Exception("App language or palette did not survive a restart");
        var english = new DisplayPreferences(path);
        english.ApplyStartupLanguage();
        if (LocalValues.DisplayLanguage != "en" || 1.5m.ToString("F1") != "1.5" ||
            !english.Language.Save(0) || !english.Palette.Save(0) || english.Theme.Save(-1))
            throw new Exception("App language or preference reset failed");
        File.WriteAllText(Path.Combine(path, "palette"), "unrecognized");
        var reset = new DisplayPreferences(path);
        if (reset.Language.Value != "system" || reset.Palette.Value != "botanical" ||
            reset.Theme.Value != "dark" || File.ReadAllText(marker) != "connected")
            throw new Exception("Resetting preferences affected another setting or the paired startup mode");
        CheckPalette(path);
    }
    finally
    {
        CultureInfo.DefaultThreadCurrentCulture = defaultCulture;
        CultureInfo.DefaultThreadCurrentUICulture = defaultUi;
        CultureInfo.CurrentCulture = culture;
        CultureInfo.CurrentUICulture = ui;
        directory.Delete(recursive: true);
    }
}

static void CheckPalette(string directory)
{
    var settings = new DisplayPreferences(directory).Palette;
    string[] entries = ["#ffffff", "EEF4FA", "#FBFCFF", "000000", "#0b151f", "#192536"];
    if (PaletteColors.Validate(entries, out var custom) != null ||
        custom.Light.DisplayAccent == custom.Light.Accent || custom.Dark.DisplayAccent == custom.Dark.Accent ||
        !settings.SaveCustom(custom))
        throw new Exception("Low-contrast accents should be adapted, not rejected");
    foreach (var variant in new[] { custom.Light, custom.Dark })
    {
        double accent = PaletteMode.Luminance(variant.DisplayAccent) + 0.05;
        foreach (var color in new[] { variant.Canvas, variant.Surface, variant.OnAccent })
        {
            double other = PaletteMode.Luminance(color) + 0.05;
            if (Math.Max(accent, other) / Math.Min(accent, other) < 4.5)
                throw new Exception("Custom accent lost contrast");
        }
    }
    var reopened = new DisplayPreferences(directory).Palette;
    if (reopened.Value != "custom" || reopened.Colors != custom || !reopened.Save(0))
        throw new Exception("Custom palette was not persisted");
    var preset = new DisplayPreferences(directory).Palette;
    if (preset.Value != "botanical" || preset.Colors != custom || !preset.Save(settings.Index) ||
        preset.Value != "custom" || new DisplayPreferences(directory).Palette.Colors != custom)
        throw new Exception("Selecting a preset discarded the user's custom colors");
    entries[0] = "#12345";
    if (PaletteColors.Validate(entries, out _) != "paletteInvalid")
        throw new Exception("An incomplete color was accepted");
    entries[0] = "#ABCDEF";
    entries[2] = "#AAAAAA";
    if (PaletteColors.Validate(entries, out _) != "paletteContrast")
        throw new Exception("A dark surface was accepted for light mode");
    entries[2] = "#FFFFFF";
    entries[4] = "#777777";
    if (PaletteColors.Validate(entries, out _) != "paletteContrast")
        throw new Exception("A light canvas was accepted for dark mode");
    File.WriteAllLines(Path.Combine(directory, "palette"), entries.Prepend("custom"));
    var damaged = new DisplayPreferences(directory).Palette;
    if (!damaged.ReadError || damaged.Value != "botanical" || damaged.Colors != PaletteColors.Botanical)
        throw new Exception("Invalid stored colors must not make the application unreadable");
}

static void CheckPlantSelection()
{
    var selection = new PlantSelection();
    var all = Enumerable.Range(1, 60).Select(i => new LocalRow
    {
        Id = i.ToString(), CareActions = i == 1 ? ["maintenance"] : ["maintenance", "wateringPlain"]
    }).ToArray();
    var first = all[..20];
    var second = all[20..40];
    var third = all[40..];
    if (!selection.TrySetPage(first, first) || !selection.TrySetPage(second, second) ||
        !selection.TrySetPage(third, third[..10]) || selection.TrySetPage(third, third) ||
        selection.Plants.Length != 50 || !selection.Contains("1") || selection.Contains("51"))
        throw new Exception("Plant selections must stay intact at the 50-plant limit");
    if (!LocalValues.SharedCare(selection.Plants.Select(row => row.CareActions).ToArray()).SequenceEqual(["maintenance"]))
        throw new Exception("Earlier pages must also restrict care actions");
    if (!selection.TrySetPage(first, []) || selection.Plants.Length != 30 || selection.Contains("1") ||
        !selection.Contains("21") || !selection.Contains("50"))
        throw new Exception("Clearing a page must preserve the rest of the selection");
    selection.Clear();
    if (selection.Plants.Length != 0) throw new Exception("Previous plant selection retained");
}

static void CheckEquipmentSelection()
{
    var selection = new EquipmentSelection();
    var keys = Enumerable.Range(1, 60).Select(i => $"{i}:source").ToArray();
    selection.Show("assignPlant", "plant", keys[..20]);
    if (selection.CanSubmit || !selection.TrySetPage(keys[..20]) || !selection.PageSelected)
        throw new Exception("Equipment assignment must start empty and support selecting a whole page");
    selection.Show("assignPlant", "plant", keys[20..40]);
    selection.TrySetPage(keys[20..40]);
    selection.Show("assignPlant", "plant", keys[40..]);
    if (!selection.TrySetPage(keys[40..50]) || selection.TrySetPage(keys[40..]) ||
        selection.Count != 50 || selection.Hidden != 40 || selection.Contains(keys[50]))
        throw new Exception("A page exceeding the equipment limit must leave the entire selection intact");
    selection.Show("assignPlant", "plant", []);
    if (selection.CanSubmit || selection.Hidden != 50)
        throw new Exception("A search without results must preserve equipment but disable submission");
    selection.Show("assignPlant", "plant", ["1:changed", keys[1], keys[59]]);
    if (!selection.CanSubmit || selection.Contains("1:changed") || !selection.Contains(keys[1]) ||
        !selection.TrySetPage([keys[1]]))
        throw new Exception("A changed assignment must not silently replace the selected source");
    var values = new Dictionary<string, string> { ["1:changed"] = "false", [keys[1]] = "true", [keys[59]] = "false" };
    selection.IncludeHidden(values);
    if (values.Count != 52 || values["1:changed"] != "false" || values[keys[59]] != "false" ||
        keys[..50].Any(key => values[key] != "true"))
        throw new Exception("Submit visible choices and only selected keys outside the filtered page");
    if (!selection.TrySetPage(["1:changed", keys[1]]) || selection.Count != 50 ||
        selection.Contains(keys[0]) || !selection.Contains("1:changed"))
        throw new Exception("Explicitly selecting a moved device must replace its stale key even at the limit");
    selection.Show("assignPlant", "other", keys[..20]);
    if (selection.Count != 0) throw new Exception("Equipment selection leaked to a different plant");
    selection.TrySetPage(keys[..20]);
    selection.Show("detachPlant", "other", ["device", "confirm"]);
    if (selection.Count != 0 || !selection.TrySetPage(["device", "confirm"]) ||
        selection.Count != 1 || selection.Contains("confirm") || !selection.PageSelected)
        throw new Exception("Detachment must start empty and never count or retain confirmation");
    selection.Clear();
    if (selection.CanSubmit || EquipmentSelection.Applies("guestAssignPlant", "assignEquipment") ||
        EquipmentSelection.Applies("assignPlant", "detachEquipment") ||
        !EquipmentSelection.Applies("disableEquipment", "disableEquipment"))
        throw new Exception("Only matching local equipment forms support a persistent selection");
}

static void CheckRecordCards()
{
    var today = new DateTime(2026, 3, 30, 0, 5, 0, DateTimeKind.Local);
    var start = new DateTimeOffset(today.Date.AddMinutes(-5)).ToUnixTimeMilliseconds();
    var due = start + 167 * TimeSpan.MillisecondsPerHour;
    if (LocalValues.StageTiming(start, due, today) != (2, 7) ||
        LocalValues.StageTiming(start, due, today, 9) != (9, 7) ||
        LocalValues.StageTiming(start, null, today.AddDays(-4)) != (1, null) ||
        LocalValues.StageTiming(null, null, today) != (null, null))
        throw new Exception("Card progress must use calendar days and preserve the server's day");
    const string json = """
        {"record":{"status":200,"data":[],"panel":{"title":"serverPlants","rows":[
            {"screen":"serverPlant","id":"abc","card":{"traits":["trait_f1"],"strain":"Rose",
             "day":8,"wateringDue":true,"lastWatering":1710000000000}}
        ]}}}
        """;
    var result = JsonSerializer.Deserialize<ConnectionReply>(json, JsonSerializerOptions.Web)?.WorkspaceResult();
    if (result?.Panel?.Rows.Single().Card is not
        { Traits: ["trait_f1"], Strain: "Rose", Day: 8, WateringDue: true, LastWatering: 1710000000000 })
        throw new Exception("Connected plant card lost its traits or watering status");
}

static void CheckPlantGallery()
{
    var profile = Directory.CreateTempSubdirectory("canabicultarr-gallery-");
    try
    {
        var sites = new Sites(profile.FullName);
        var token = CancellationToken.None;
        var site = sites.Create("Gallery", token).Data.Single().Id;
        sites.CreatePlant(site, "Rose", "Leaf", token, "A", "West", 21);
        var room = sites.CreatePlant(site, "Rose", "No zone", token, "A").Data.Single();
        foreach (var other in new[] { "B", "C", "D" })
            sites.CreatePlant(site, "Rose", other, token, other, "West");
        var unassigned = sites.CreatePlant(site, "Rose", "No room", token).Data.Single();

        LocalResult Gallery(int page) => sites.Plants(site, page, token, filter: "planned", sort: "name",
            groupByLocation: true, gallery: true);
        var first = Gallery(1);
        var second = Gallery(2);
        var visible = first.Data.Concat(second.Data).ToArray();
        var preview = visible.Where(row => row.Room == "A" && row.Zone == "West").ToArray();
        if (!first.HasNext || second.HasNext || first.PlantCounts is not { Total: 26, Planned: 26 } ||
            first.Data.Select(row => (row.Room, row.Zone)).Distinct().Count() != 5 ||
            visible.Length != 15 || preview.Length != 10 || preview.Any(row => row.LocationTotal != 21))
            throw new Exception("Gallery pagination must count locations, not cards or omitted plants");

        var selection = new PlantSelection();
        if (!selection.TrySetPage(first.Data, first.Data) || !selection.TrySetPage(second.Data, second.Data) ||
            selection.Plants.Length != visible.Length)
            throw new Exception("Selecting both gallery pages should include only displayed plants");
        var place = new PlantLocation("A", "West");
        var full = sites.Plants(site, 1, token, filter: "planned", sort: "name", location: place);
        var last = sites.Plants(site, 2, token, filter: "planned", sort: "name", location: place);
        if (!full.HasNext || full.Data.Length != 20 || last.HasNext || last.Data.Length != 1 ||
            full.PlantCounts != first.PlantCounts || full.Data.Concat(last.Data).Any(row => row.Room != "A" || row.Zone != "West") ||
            !preview.Select(row => row.Id).SequenceEqual(full.Data.Take(10).Select(row => row.Id)) ||
            sites.Plants(site, 1, token, location: new("A", null)).Data.Single().Id != room.Id ||
            sites.Plants(site, 1, token, location: new(null, null)).Data.Single().Id != unassigned.Id)
            throw new Exception("The complete location must retain sorting, isolate its scope and use ordinary pagination");
    }
    finally { profile.Delete(recursive: true); }
}

static void CheckStockPaging()
{
    var profile = Directory.CreateTempSubdirectory("canabicultarr-stock-pages-");
    try
    {
        var sites = new Sites(profile.FullName);
        var token = CancellationToken.None;
        var id = sites.CreateItem("Seeds", "piece", 0, token).Data.Single().Id;
        var empty = sites.StockHistory(id, 1, null, token);
        if (empty.Result is not { StockSnapshot: { MovementCount: 0, Item.Balance: 0 }, Panel.Rows.Length: 0 })
            throw new Exception("An empty history must still include the item");
        for (var index = 0; index < 21; index++)
            if (sites.MoveStock(id, 1, token).Status != 201) throw new Exception("Could not populate the ledger");

        var first = sites.StockHistory(id, 1, 0, token);
        if (first.Page != 1 || first.Result is not
            { HasNext: true, Panel.Rows.Length: 20, StockSnapshot: { MovementCount: 21, Item.Balance: 21 } })
            throw new Exception("The first page and item snapshot disagree");
        var second = sites.StockHistory(id, 2, first.Result.StockSnapshot.MovementCount, token);
        if (second.Page != 2 || second.Result is not { HasNext: false, Panel.Rows.Length: 1 })
            throw new Exception("A stable ledger must keep the requested page");

        var other = new Sites(profile.FullName);
        if (other.MoveStock(id, 2, token).Status != 201 || other.MoveStock(id, -2, token).Status != 201)
            throw new Exception("Could not simulate another stock writer");
        var refreshed = sites.StockHistory(id, 2, first.Result.StockSnapshot.MovementCount, token);
        if (refreshed.Page != 1 || refreshed.Result is not
            { HasNext: true, StockSnapshot: { MovementCount: 23, Item.Balance: 21 }, Panel.Rows.Length: 20 } ||
            refreshed.Result.Panel.Rows[0].Label != "stockOut")
            throw new Exception("Concurrent writes must restart history even when the balance did not change");
    }
    finally { profile.Delete(recursive: true); }
}

static void CheckConnectedPlants()
{
    var plants = Enumerable.Range(1, 21).Select(index => new PhotoTarget(
        $"plant-{index:D2}", "Rose", 1, false, false, false, null, [], false,
        [new("strain", "Alpine", [], null), new("plantLocation", index == 21 ? "East" : "West", [], null)],
        index == 1 ? "planned" : index == 2 ? "maturation" : "active",
        index switch { 21 => 10, 4 => 20, _ => null }, index == 21)).Reverse().ToArray();
    var browser = new ConnectedPlantBrowser { Search = "ALPINE", Page = 2 };
    var second = browser.Browse(plants);
    if (second.Items.Single().Id != "plant-21" || second.Pages != 2 || second.Total != 21 ||
        second.Counts != new ConnectedPlantCounts(21, 19, 1, 1, 1, 0, 0, 0) || browser.SelectedId != null)
        throw new Exception("Connected plant pagination or counts failed");
    browser.SelectedId = "plant-21";
    browser.Search = "west";
    browser.Filter = "due";
    var hidden = browser.Browse(plants);
    if (hidden.Total != 0 || hidden.Page != 1 || hidden.Counts.Total != 20 || hidden.Counts.Due != 0 ||
        browser.Selection(plants)?.Id != "plant-21")
        throw new Exception("A filter changed the selected plant");
    browser.Search = " #PLANT-21 ";
    if (browser.Browse(plants).Items.Single().Id != "plant-21") throw new Exception("Short ID search failed");
    browser.Search = "";
    browser.Filter = "active";
    browser.Sort = "stageDue";
    var active = browser.Browse(plants);
    if (active.Total != 19 || !active.Items.Take(3).Select(item => item.Id).SequenceEqual(["plant-21", "plant-04", "plant-03"]))
        throw new Exception("Connected plant deadline ordering failed");
    browser.ResetFilters();
    if (browser.Browse(plants).Total != 21 || browser.Sort != "sortName" || browser.Selection(plants)?.Id != "plant-21")
        throw new Exception("Resetting filters lost the selected plant");
    if (browser.Selection([plants[0] with { Version = 2 }])?.Version != 2 ||
        browser.Selection(plants[1..]) != null || browser.Selection(plants) != null)
        throw new Exception("Connected plant selection did not follow access changes");
    CheckConnectedDeadlines(plants[0]);
    CheckConnectedCalendar(plants[0]);
    CheckDirectoryScope(plants[0]);
    Console.WriteLine("Connected plant search, counts, deadlines, paging and selection passed");
}

static void CheckConnectedDeadlines(PhotoTarget seed)
{
    PhotoTarget[] plants = [
        seed with { Id = "past", Label = "East", ScheduleGroup = "filterStageDue", WateringDue = true },
        seed with { Id = "a", Label = "East", IsStageDue = false, ScheduleGroup = "connectedWeek", StageDueAt = 30 },
        seed with { Id = "z", Label = "East", IsStageDue = false, ScheduleGroup = "connectedWeek", StageDueAt = 20, WateringDue = true },
        seed with { Id = "far", Label = "East", IsStageDue = false, ScheduleGroup = "connectedLater", StageDueAt = 40 },
        seed with { Id = "other", Label = "West", Facts = [], IsStageDue = false, ScheduleGroup = "connectedLater", StageDueAt = 40 }
    ];
    var browser = new ConnectedPlantBrowser { Page = 2, SelectedId = "far", Search = "east" };
    browser.ToggleDeadline("connectedWeek");
    var week = browser.Browse(plants);
    if (browser.DeadlineFilters(plants).Length != 4 || browser.Page != 1 || browser.Sort != "stageDue" ||
        !week.Items.Select(plant => plant.Id).SequenceEqual(["z", "a"]) || week.Counts is not
            { Total: 4, Week: 2, Later: 1, Due: 1, Watering: 2 } || browser.Selection(plants)?.Id != "far")
        throw new Exception("Upcoming deadlines did not preserve the search counts, date order or selection");
    browser.ToggleDeadline("connectedWeek");
    if (browser.Filter != "all" || browser.Sort != "stageDue" || browser.Browse(plants).Total != 4)
        throw new Exception("Repeating a deadline should clear the filter and keep the order");
    browser.ResetFilters();
    browser.ToggleDeadline("connectedWatering");
    if (browser.Sort != "sortName" || browser.Browse(plants).Total != 2 ||
        browser.DeadlineFilters([plants[0] with { ScheduleGroup = null, IsStageDue = false }]).Length != 4)
        throw new Exception("Watering deadlines must remain available independently of stage dates");
    browser.ToggleDeadline("due");
    if (browser.Browse(plants).Items.Single().Id != "past") throw new Exception("Stage due shortcut failed");
    browser.ToggleDeadline("connectedLater");
    if (browser.Browse(plants).Total != 2) throw new Exception("Later stage shortcut failed");
    browser.Search = "unknown";
    if (browser.DeadlineFilters(plants).Length != 4 || browser.Browse(plants).Total != 0)
        throw new Exception("An empty search hid the schedule");
    if (!browser.DeadlineFilters([]).SequenceEqual(["due"]) || browser.Filter != "all")
        throw new Exception("A stale shortcut remained active after schedule data disappeared");
}

static void CheckConnectedCalendar(PhotoTarget seed)
{
    var zone = TimeZoneInfo.FindSystemTimeZoneById(OperatingSystem.IsWindows() ? "Romance Standard Time" : "Europe/Paris");
    var sunday = new DateTime(2026, 3, 29);
    var week = LocalValues.CalendarDays(sunday, false, zone).Starts;
    var month = LocalValues.CalendarDays(sunday, true, zone).Starts;
    var active = seed with { Label = "East", ScheduleGroup = "connectedWeek", StageDueAt = week[^1] - 1 };
    PhotoTarget[] plants = [
        .. Enumerable.Range(1, 21).Select(index => active with { Id = $"a{index}" }),
        active with { Id = "past", Label = "West", Facts = [], StageDueAt = week[0], ScheduleGroup = "filterStageDue" },
        active with { Id = "next", Category = "planned", StageDueAt = week[^1] },
        active with { Id = "adjacent", StageDueAt = month[^1] - 1, ScheduleGroup = "connectedLater" },
        active with { Id = "outside", StageDueAt = month[^1], WateringDue = true },
        active with { Id = "undated", StageDueAt = null, WateringDue = true },
        active with { Id = "unshared", ScheduleGroup = null }
    ];
    var browser = new ConnectedPlantBrowser { SelectedId = "outside" };
    browser.DeadlineFilters(plants);
    browser.SetCalendar(new(sunday));
    browser.Page = 2;
    var result = browser.Browse(plants, zone);
    if (result.Total != 22 || result.Items.Length != 2 || result.Counts.Total != plants.Length ||
        result.Counts.Calendar?.Days is not [1, 0, 0, 0, 0, 0, 21])
        throw new Exception("Connected calendar lost the DST boundary, shortcut counts or an earlier page");
    browser.SetCalendar(browser.Calendar!.Select(sunday));
    if (browser.Page != 1 || browser.Browse(plants, zone) is not { Total: 21, Counts.Calendar.Days: [1, .., 21] })
        throw new Exception("Selecting a day did not reset paging or changed neighboring counts");
    browser.SetCalendar(browser.Calendar!.Select(sunday));
    if (browser.Browse(plants, zone).Total != 22) throw new Exception("Repeating a date did not reopen its week");
    browser.SetCalendar(new(sunday, Month: true));
    browser.Search = "East";
    var filtered = browser.Browse(plants, zone);
    if (filtered.Total != 23 || filtered.Counts.Calendar?.Days[^1] != 1 || filtered.Counts.Calendar.Days.Sum() != 23)
        throw new Exception("Search or the visible days of the next month were lost");
    browser.Filter = "planned";
    if (browser.Browse(plants, zone).Counts.Calendar?.Days.Sum() != 1)
        throw new Exception("The stage calendar ignored a status filter");
    browser.ToggleDeadline("connectedLater");
    if (browser.Browse(plants, zone).Counts.Calendar?.Days.Sum() != 1)
        throw new Exception("The stage calendar ignored a deadline shortcut");
    browser.ToggleDeadline("connectedWatering");
    if (browser.Calendar != null || browser.Browse(plants, zone).Total != 2)
        throw new Exception("Watering excluded an undated plant or retained the calendar period");
    browser.ToggleDeadline("connectedWatering");
    browser.SetCalendar(new(sunday));
    browser.ResetFilters();
    if (browser.Calendar != null || browser.Selection(plants)?.Id != "outside")
        throw new Exception("Reset did not close the calendar or keep the selected plant");
    browser.SetCalendar(new(sunday));
    browser.DeadlineFilters([plants[^1]]);
    if (browser.HasCalendar || browser.Calendar != null)
        throw new Exception("A catalog without shared stage dates kept a stale calendar");
}

static void CheckDirectoryScope(PhotoTarget seed)
{
    var strain = new DirectoryEntry("s1", "Alpine", []);
    var room = new DirectoryEntry("r1", "East", [new("catalogKind", null, ["catalogRoom"], null)]);
    var zone = room with { Id = "r1-child" };
    var day = new DateTime(2026, 3, 29);
    var due = LocalValues.CalendarDays(day, false).Starts[4];
    var target = seed with { StrainId = strain.Id, LocationId = room.Id, StageDueAt = due, ScheduleGroup = "filterStageDue" };
    PhotoTarget[] plants = [
        .. Enumerable.Range(1, 21).Select(index => target with { Id = $"a{index}" }),
        target with { Id = "nested", LocationId = zone.Id, WateringDue = true },
        seed with { Id = "selected", StrainId = "s10", LocationId = room.Id, ScheduleGroup = null },
        seed with { Id = "unlinked" }
    ];
    var media = new ConnectedMedia(plants, false, [], [], false, null, null, [], null, [strain], [room, zone]);
    var nested = plants[^3];
    var linked = DirectoryScope.ForPlant(nested, media).ToArray();
    if (linked.Length != 2 || linked[0] != new DirectoryScope(false, strain) || linked[1] != new DirectoryScope(true, zone))
        throw new Exception("Plant details did not resolve the exact strain and direct zone");
    if (!linked[0].HasPlants(plants, nested.Id) || linked[1].HasPlants(plants, nested.Id) ||
        linked[1].HasPlants([nested, nested], nested.Id) || !linked[1].HasPlants(plants) ||
        !linked[1].HasPlants([nested, nested with { Id = "neighbor" }], nested.Id))
        throw new Exception("Linked navigation did not require a distinct plant from the same strain or direct location");
    if (DirectoryScope.ForPlant(plants[^1], media).Any() ||
        DirectoryScope.ForPlant(plants[^2], media).Single() != new DirectoryScope(true, room))
        throw new Exception("Plant details guessed a link from a name or ID prefix");
    var refreshed = media with { Strains = [], Locations = [room, zone with { Name = "Updated" }] };
    if (DirectoryScope.ForPlant(nested, refreshed).Single() is not { Location: true, Entry.Name: "Updated" })
        throw new Exception("Plant details retained a revoked strain or an outdated location");
    var browser = new ConnectedPlantBrowser { SelectedId = "selected", Search = "stale", Filter = "planned", Page = 4 };
    browser.OpenScope(new(false, strain));
    browser.DeadlineFilters(plants);
    browser.SetCalendar(new(day));
    browser.Page = 2;
    var page = browser.Browse(plants);
    if (page.Items.Length != 2 || page.Counts is not { Total: 22, Watering: 1 } ||
        page.Counts.Calendar?.Days.Sum() != 22 || browser.Selection(plants)?.Id != "selected")
        throw new Exception("Strain scope failed before badges, date counts or paging, or changed the selected plant");

    browser.OpenScope(new(true, room));
    if (browser.Page != 1 || browser.Calendar != null || browser.Browse(plants).Counts is not { Total: 22, Watering: 0 })
        throw new Exception("Location scope included descendants or retained the previous strain");
    browser.Search = "nested";
    if (browser.Browse(plants).Counts.Total != 0) throw new Exception("A search escaped the exact room ID");
    browser.RefreshScope(media with { Locations = [room with { Name = "Updated" }] });
    if (browser.Scope is not { Kind: "catalogRoom", Entry.Name: "Updated" })
        throw new Exception("The room caption did not follow a catalog refresh");
    browser.RefreshScope(media with { Plants = [plants[^3]] });
    if (browser.Scope != null || browser.Search.Length != 0)
        throw new Exception("An empty room kept its stale plant filter");
    browser.OpenScope(new(false, strain));
    browser.RefreshScope(media with { Strains = [] });
    if (browser.Scope != null) throw new Exception("A removed strain kept its catalog scope");
    browser.OpenScope(new(true, room));
    browser.ResetFilters();
    if (browser.Scope != null || browser.Browse(plants).Total != plants.Length || browser.Selection(plants)?.Id != "selected")
        throw new Exception("Returning to all plants lost the selection or kept filtering");
    Console.WriteLine("Exact strain and location scopes, direct assignments and catalog refresh passed");
}

static void CheckConnectedDirectory()
{
    var strains = Enumerable.Range(1, 21).Select(index => new DirectoryEntry($"strain-{index:D2}", "Rose", [
        new("catalogReference", $"#R{index:D2}", [], null),
        new("catalogParents", index == 21 ? "Snow" : "Autumn", [], null),
        new("plantTraits", null, index == 21 ? ["trait_hybrid", "trait_f1", "trait_auto"] : ["trait_indica"], null),
        new("catalogPlants", index == 21 ? "10" : index == 1 ? "2" : "0", [], null)
    ])).Reverse().ToArray();
    var browser = new ConnectedDirectoryBrowser(false) { Search = "ROSE", Page = 2 };
    var second = browser.Browse(strains);
    if (second.Items.Single().Entry.Id != "strain-21" || second.Pages != 2 || second.Total != 21 ||
        second.Counts["catalogWithPlants"] != 2 || second.Counts["catalogNoPlants"] != 19 || browser.SelectedId != null)
        throw new Exception("Strain paging or occupancy counts failed");
    browser.SelectedId = "strain-21";
    browser.Sort = "catalogMostPlants";
    browser.Filter = "catalogWithPlants";
    var occupied = browser.Browse(strains);
    if (occupied.Page != 1 || !occupied.Items.Select(row => row.Count).SequenceEqual([10, 2]))
        throw new Exception("Strain numeric sorting or page clamping failed");
    browser.Search = "snow";
    browser.Filter = "trait_indica";
    var hidden = browser.Browse(strains);
    if (hidden.Items.Length != 0 || hidden.Counts["all"] != 1 || hidden.Counts["trait_auto"] != 1 ||
        hidden.Counts["trait_hybrid"] != 1 || hidden.Counts["trait_indica"] != 0 || browser.Selection(strains)?.Id != "strain-21")
        throw new Exception("Strain search, overlapping traits or retained selection failed");
    browser.Filter = "trait_f1";
    foreach (var term in new[] { "#r21", "STRAIN-21", " #Strain-21 " })
    {
        browser.Search = term;
        if (browser.Browse(strains).Items.Single().Reference != "#R21") throw new Exception("Strain ID or reference search failed");
    }

    DirectoryEntry[] places = [
        new("room", "Farm / North", [new("catalogKind", null, ["catalogRoom"], null), new("catalogDirectPlants", "0", [], null)]),
        new("zone", "Farm / North / A", [new("catalogKind", null, ["catalogZone"], null),
            new("catalogDirectPlants", "12", [], null), new("catalogReference", "Z-12", [], null)])
    ];
    var locations = new ConnectedDirectoryBrowser(true) { Search = "FARM / north", Filter = "catalogZone" };
    var zones = locations.Browse(places);
    if (zones.Items.Single().Count != 12 || zones.Counts["catalogRoom"] != 1 || zones.Counts["catalogNoPlants"] != 1)
        throw new Exception("Location path, type or direct plant counts failed");
    locations.ResetFilters();
    locations.Search = "z-12";
    if (locations.Browse(places).Items.Single().Entry.Id != "zone") throw new Exception("Location code search failed");
    browser.ResetFilters();
    if (browser.Selection([strains[0] with { Name = "Updated" }])?.Name != "Updated" ||
        browser.Selection(strains[1..]) != null || browser.Selection(strains) != null)
        throw new Exception("Directory selection did not follow authorized entries");
    Console.WriteLine("Strain and location search, filters, counts, sorting, paging and selection passed");
}

static void CheckConnectedWorkspace()
{
    static ConnectionReply Reply(string json) => JsonSerializer.Deserialize<ConnectionReply>(json, JsonSerializerOptions.Web)
        ?? throw new Exception("Missing workspace reply");
    var state = Reply("""{"state":{"origin":"https://desktop.local:8443","workspaceEnabled":true,"journal":{"offline":false},"media":{}}}""").State!;
    if (!state.CanOpenWorkspace ||
        Reply("""{"state":{"journal":{"offline":false},"media":{}}}""").State!.CanOpenWorkspace ||
        !(state with { Journal = state.Journal! with { Offline = true }, Media = null }).CanOpenWorkspace ||
        (state with { Error = "accessDenied" }).CanOpenWorkspace)
        throw new Exception("The engine grants workspace access independently from the offline journal and media");
    foreach (var error in new[] { "sessionExpired", "accessDenied", "keychainError", "pairAgain", "unlockFailed" })
        if (ConnectionState.WorkspaceAccessError(new(400, [], error, false)) != error)
            throw new Exception("Lost authorization should lock the workspace");
    if (ConnectionState.WorkspaceAccessError(new(419, [], null, false)) != "sessionExpired" ||
        ConnectionState.WorkspaceAccessError(new(502, [], "serverUnavailable", false)) != null)
        throw new Exception("A transient connection error should not revoke the session");

    const string response = """
        {"record":{"status":200,"data":[],"hasNext":true,"panel":{"title":"connectedWorkspace","subject":"",
          "action":"","searchable":true,"canExport":false,"fields":[],"webPath":"/account/security",
          "rows":[{"label":"sites","screen":"serverSites","id":""},
                  {"label":"readingTrend","screen":"","id":"","readingTrend":[0,null,0.5,1]}]}}}
        """;
    if (Reply(response).WorkspaceResult() is not { Status: 200, HasNext: true, Panel.Rows.Length: 2 } ||
        Reply(response.Replace("serverSites", "sitePhotos")).WorkspaceResult().Error != "invalidServerResponse" ||
        Reply("""{"error":"sessionExpired"}""").WorkspaceResult().Error != "sessionExpired" ||
        Reply("""{"record":{"status":403,"error":"accessDenied"}}""").WorkspaceResult().Status != 403 ||
        Reply("{}").WorkspaceResult().Error != "invalidServerResponse")
        throw new Exception("Workspace pagination, denial or server-only navigation failed");

    if (Reply(response).WorkspaceResult().Panel!.Rows[1].ReadingTrend is not [0, null, 0.5, 1])
        throw new Exception("Reading trends must preserve zero values and gaps");

    const string guest = """
        {"record":{"status":200,"panel":{"title":"guestHome","webPath":"","rows":[{"screen":"guestPlants","id":""}]}}}
        """;
    if (!Sites.ServerScreen("guestPlants") || Reply(guest).WorkspaceResult("serverHome").Status != 200 ||
        Reply(guest.Replace("guestPlants", "serverAccount")).WorkspaceResult("serverHome").Error != "invalidServerResponse" ||
        Reply(guest.Replace("guestPlants", "sitePhotos")).WorkspaceResult("guestPlants").Error != "invalidServerResponse" ||
        Reply(response).WorkspaceResult("guestPlants").Error != "invalidServerResponse")
        throw new Exception("Desktop guests should only receive links to the shared workspace");

    const string asOf = "2026-03-01T10:12:34.120056Z";
    const string report = """
        {"record":{"status":200,"data":[],"hasNext":false,"panel":{"title":"serverTrendWeek","subject":"",
          "action":"","searchable":false,"canExport":true,"reportAsOf":"2026-03-01T10:12:34.120056Z","fields":[],"rows":[]}}}
        """;
    foreach (var screen in new[] { "serverTrendDay", "serverTrendWeek", "serverTrendMonth" })
        if (Reply(report.Replace("serverTrendWeek", screen)).WorkspaceResult(screen).Panel?.ReportAsOf != asOf)
            throw new Exception("Reading export timestamps must preserve the original microseconds");
    if (Reply(report).WorkspaceResult("serverHome").Error != "invalidServerResponse" ||
        Reply(report.Replace(asOf, "")).WorkspaceResult("serverTrendWeek").Error != "invalidServerResponse")
        throw new Exception("Only a dated reading report may enable connected exports");
    const string download = """
        {"record":{"status":200,"data":[{"operation":"exportedDocument","id":"copy","createdAt":0,
          "file":{"name":"readings.pdf","content":"AQID"}}],"hasNext":false}}
        """;
    foreach (var format in new[] { "pdf", "csv" })
    {
        var document = Reply(download.Replace(".pdf", "." + format)).WorkspaceResult("serverTrendWeek", format);
        if (document.Data is not [{ File.Content: [1, 2, 3] }])
            throw new Exception("Connected reports should be ready to save without local rendering");
    }
    if (Reply(download).WorkspaceResult("serverTrendWeek", "csv").Error != "fileUnavailable")
        throw new Exception("A mismatched report format must not open the file saver");

    var path = Reply(response).WorkspaceResult().Panel!.WebPath;
    if (state.WorkspaceAddress(path)?.AbsoluteUri != "https://desktop.local:8443/account/security" ||
        (state with { WorkspaceEnabled = false }).WorkspaceAddress(path) != null ||
        (state with { Origin = "https://example.test?session=test" }).WorkspaceAddress(path) != null ||
        (state with { Origin = "https://user@example.test" }).WorkspaceAddress(path) != null ||
        (state with { Origin = "http://example.test" }).WorkspaceAddress(path) != null)
        throw new Exception("Browser handoff must stay on the authorized HTTPS origin");
    foreach (var bad in new string?[] { null, "", "/", "//other", "/a//b", "/a/..", "/a/", "/a?b", "/a#b",
        "/a%2fb", "/a\\b", "https://other.test", "/a\n", "/é" })
        if (state.WorkspaceAddress(bad) != null) throw new Exception("Unsafe workspace path accepted");

    string[] destinationStack = ["serverFileDestinations", "serverFileDestinations", "serverFile", "serverFolders"];
    if (LocalValues.CompletedWorkspacePickers("serverMoveFile", destinationStack) != 2 ||
        LocalValues.CompletedWorkspacePickers("serverAddFolder", destinationStack) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverChangeStrain", ["serverPlantStrains", "serverPlant"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverAttachLocation", ["serverChooseDeviceLocation", "serverDeviceLocations"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverAttachPlantDevice", ["serverChoosePlantDevice", "serverPlantDevices"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverEditPlantChannel", ["serverChoosePlantChannel", "serverPlantChannels"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverDetachLocation", ["serverDeviceLocations", "serverDevice"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverDetachPlantDevice", ["serverPlantDevices", "serverPlant"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverResetPlantChannels", ["serverPlantChannels", "serverPlant"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverHidePlantChannels", ["serverPlantChannels", "serverPlant"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverLinkSeedStock", ["serverSeedStocks", "serverStrain"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverUnlinkSeedStock", ["serverStrain", "serverStrains"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverLinkStrainImage", ["serverStrainImages", "serverStrainPhotos"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverUploadImage", ["serverStrainPhotos"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("serverUploadImage", ["serverStrainImages", "serverStrainPhotos"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverMovePlant", ["serverPlantPlaces", "serverPlant"]) != 1)
        throw new Exception("Only a confirmed selection should return directly to the updated record");

    if (LocalValues.CompletedWorkspacePickers("serverDeleteFolder", ["serverFolders", "serverFolders"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverMoveFolder", ["serverFolderPicker", "serverFolderPicker", "serverFolders"]) != 2 ||
        LocalValues.CompletedWorkspacePickers("serverMaintainPlant", ["serverPlantActions", "serverTemplatePicker", "serverPlant"]) != 2 ||
        LocalValues.CompletedWorkspacePickers("serverRemoveReminder", ["serverReminder", "serverReminders"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("serverRemovePeriod", ["serverPeriodProducts", "serverStagePeriods"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("guestRemovePlant", ["guestPlant", "guestPlants"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("guestRestoreStrain", ["guestEditStrain", "guestContributions"]) != 1)
        throw new Exception("Stale records should close, keeping the nearest valid parent");
    foreach (var prefix in new[] { "guestOffline", "serverOffline" })
        foreach (var action in new[] { "Merge", "Retry", "Discard" })
            if (LocalValues.CompletedWorkspacePickers(prefix + action, [prefix + "Change", prefix + "Queue"]) != 1)
                throw new Exception("Resolving a queued operation should return to the queue");

    string[] transitionStack = ["guestTransition", "guestPlant", "guestPlants"];
    if (LocalValues.CompletedWorkspacePickers("guestRemovePoint", ["guestRestore", "guestPoints"]) != 1 ||
        LocalValues.CompletedWorkspacePickers("guestRestore", ["guestPoints"]) != 0 ||
        LocalValues.CompletedWorkspacePickers("guestApplyPath", transitionStack, "maturation") != 1 ||
        LocalValues.CompletedWorkspacePickers("guestApplyPath", transitionStack, "archived") != 2 ||
        LocalValues.CompletedWorkspacePickers("guestTransition", ["guestPlant", "guestReminders"], "archived") != 1 ||
        LocalValues.CompletedWorkspacePickers("guestTransition", ["guestPlant", "guestPlants"], "growth") != 0 ||
        LocalValues.CompletedWorkspacePickers("guestTransition", ["guestBatch", "guestPlants"], "archived") != 0)
        throw new Exception("Guest navigation should skip only forms and records invalidated by a successful action");

    if (!LocalValues.ReturnToGuestReport("guestStagePlants", "guestStageReport", 404) ||
        !LocalValues.ReturnToGuestReport("guestStrainPlants", "guestActiveStrains", 404) ||
        LocalValues.ReturnToGuestReport("guestStagePlants", "guestStageReport", 200) ||
        LocalValues.ReturnToGuestReport("guestStagePlants", "guestStageReport", 403) ||
        LocalValues.ReturnToGuestReport("guestPlant", "guestStagePlants", 404))
        throw new Exception("Only a missing stage or strain group should return to its own report");

    foreach (var action in new[] { "serverAddThreshold", "serverAddMissing" })
        if (LocalValues.CompletedWorkspacePickers(action, ["serverNewRule", "serverChooseRuleChannel", "serverRules"]) != 2 ||
            LocalValues.CompletedWorkspacePickers(action, ["serverNewRule", "serverRules", "serverChannel"]) != 1 ||
            LocalValues.CompletedWorkspacePickers(action, ["serverNewRule", "serverChannel"]) != 0)
            throw new Exception("Alert creation should skip setup steps only when returning to the rules list");

    foreach (var gallery in new[] { "serverPlantPhotos", "serverLocationPhotos" })
        if (LocalValues.CompletedWorkspacePickers("serverUploadImage", [gallery]) != 0 ||
            LocalValues.CompletedWorkspacePickers("serverUploadImage", ["serverRecordImages", gallery]) != 1 ||
            LocalValues.CompletedWorkspacePickers("serverLinkRecordImage", ["serverRecordImages", gallery]) != 1)
            throw new Exception("A photo save must return to the correct record gallery");

    if (LocalValues.WorkspaceConfirmed([("confirm", false), ("other", true)]) ||
        !LocalValues.WorkspaceConfirmed([("confirm", true), ("other", false)]) ||
        LocalValues.WorkspaceConfirmed([("review_current", false)]) ||
        !LocalValues.WorkspaceConfirmed([("review_current", true)]) ||
        !LocalValues.WorkspaceConfirmed([("is_enabled", false)]))
        throw new Exception("Only a checked confirmation may unlock a server action that requires one");

    var guestDraft = LocalValues.WorkspacePageDraft("guestMove", new() { ["plant_old"] = "true" },
        [("zone", "East"), ("confirm", "true"), ("plant_current", "true")]);
    if (guestDraft is not { Count: 1 } || guestDraft["zone"] != "East")
        throw new Exception("A guest changing search must select plants again");

    var wateringDraft = LocalValues.WorkspacePageDraft("serverWaterBatch", null,
        [("with_products", "false"), ("water_liters", "1.5"), ("confirm", "true"), ("plant_old", "true")]);
    if (wateringDraft is not { Count: 2 } || wateringDraft["with_products"] != "false" || wateringDraft["water_liters"] != "1.5")
        throw new Exception("Changing the list must require new consent and preserve only shared watering values");

    var draft = LocalValues.WorkspacePageDraft("serverCareBatch", null,
        [("careType", "Repot"), ("comment", "Check roots"), ("plant_old", "true")]);
    var empty = LocalValues.WorkspacePageDraft("serverCareBatch", draft, []);
    var edited = LocalValues.WorkspacePageDraft("serverCareBatch", empty, [("comment", ""), ("plant_new", "true")]);
    if (empty is not { Count: 2 } || empty["careType"] != "Repot" || empty["comment"] != "Check roots" ||
        edited is not { Count: 2 } || edited["comment"] != "" ||
        LocalValues.WorkspacePageDraft("serverMoveBatch", draft, [("plant_old", "true")]) != null)
        throw new Exception("Changing batch pages must keep edited text only, including across empty search results");

    if (LocalValues.StrainBatchReady([("strain_current_1", "true"), ("is_triploid", ""), ("lineage", "  ")]) ||
        LocalValues.StrainBatchReady([("strain_current_1", "false"), ("is_f1", "true")]) ||
        !LocalValues.StrainBatchReady([("is_f1", "false"), ("strain_current_1", "true")]) ||
        !LocalValues.StrainBatchReady([("seed_type", "clear"), ("strain_current_1", "true")]) ||
        !LocalValues.StrainBatchReady([("strain_current_1", "true"), ("theoretical_yield", "0")]))
        throw new Exception("Strain changes require a selection and a nonblank change, including false, clear and zero");

    var traits = LocalValues.WorkspacePageDraft("serverStrainBatch", null,
        [("is_triploid", "false"), ("classification", "clear"), ("strain_old_1", "true")]);
    var noMatches = LocalValues.WorkspacePageDraft("serverStrainBatch", traits, []);
    var keep = LocalValues.WorkspacePageDraft("serverStrainBatch", noMatches,
        [("is_triploid", ""), ("strain_new_1", "true")]);
    if (noMatches is not { Count: 2 } || noMatches["is_triploid"] != "false" ||
        keep is not { Count: 2 } || keep["is_triploid"] != "" || keep["classification"] != "clear")
        throw new Exception("A strain batch draft must preserve edits across empty searches and discard row selections");

    var profile = Directory.CreateTempSubdirectory("canabicultarr-workspace-");
    try
    {
        var sites = new Sites(profile.FullName);
        if (sites.ConnectedWorkspace("test", "serverHome", "id", 1, "", null,
                exportFormat: "pdf", reportAsOf: asOf).Error != "invalidRequest" ||
            sites.ConnectedWorkspace("test", "serverTrendWeek", "id", 1, "", null,
                exportFormat: "csv").Error != "invalidRequest" ||
            sites.ConnectedWorkspace("test", "serverTrendWeek", "id", 1, "", new(),
                exportFormat: "pdf", reportAsOf: asOf).Error != "invalidRequest")
            throw new Exception("A report export cannot be undated, unrelated or combined with a mutation");
        var upload = new Dictionary<string, string> { ["photo"] = "" };
        if (sites.ConnectedWorkspace("test", "serverUploadImage", "id", 1, "", upload).Error != "photoHint" ||
            sites.ConnectedWorkspace("test", "serverUploadImage", "id", 1, "", upload, new byte[2_097_153]).Error != "photoHint" ||
            sites.ConnectedWorkspace("test", "serverUploadImage", "id", 1, "", null, [1]).Error != "invalidRequest" ||
            sites.ConnectedWorkspace("test", "serverHome", "", 1, "", upload, [1]).Error != "invalidRequest")
            throw new Exception("Invalid or unrelated workspace photos should not reach the engine");
        if (sites.ConnectedWorkspace("test", "sitePhotos", "id", 1, "", new()).Status != 403 ||
            sites.ConnectedWorkspace("", "serverHome", "", 1, "", null).Status != 403 ||
            sites.Workspace("serverHome", "", CancellationToken.None, values: new()).Status != 403 ||
            profile.EnumerateFileSystemInfos().Any())
            throw new Exception("Workspace crossed the local/server boundary");
    }
    finally { profile.Delete(true); }
    Console.WriteLine("Connected workspace availability, routing, pagination and denials passed");
}

static void CheckConnectedStatus()
{
    const string json = """
        {
          "state": {
            "pending": 5, "pendingBreakdown": { "pendingCare": 2, "pendingPhotos": 3, "pendingNotes": 0 },
            "journal": { "lastSync": 9100 },
            "media": {
              "catalogSyncedAt": 3200, "catalogExpiresAt": 8200,
              "plants": [
                { "id": "p1", "accessLabels": ["watering", "plantAccessCopy"], "pendingCount": 3, "pausedCount": 1,
                  "wateringDue": true, "scheduleGroup": "connectedWeek", "strainId": "s1", "locationId": "r1" },
                { "id": "p2", "accessLabels": ["plantReadOnly"] }
              ]
            }
          }
        }
        """;
    var state = JsonSerializer.Deserialize<ConnectionReply>(json, JsonSerializerOptions.Web)?.State
        ?? throw new Exception("Missing connected status");
    if (state.Media is not { Plants: { Length: 2 } plants } media) throw new Exception("Missing status catalog");
    if (plants[0] is not { StrainId: "s1", LocationId: "r1" } || plants[1] is not { StrainId: null, LocationId: null })
        throw new Exception("The optional catalog IDs were not decoded");
    string[] keys = ["pending", "pendingCare", "pendingPhotos", "pendingNotes", "pendingPaused", "catalogLastSync",
        "catalogAccessUntil", "watering", "plantAccessCopy", "plantAllowedActions", "plantReadOnly", "connectedWatering"];
    var labels = keys.ToDictionary(key => key, key => key.ToUpperInvariant());
    var summary = ConnectedStatus.Pending(state, labels);
    if (!summary.Contains("5") || !summary.Contains("PENDINGCARE 2") || !summary.Contains("PENDINGPHOTOS 3") ||
        summary.Contains("PENDINGNOTES"))
        throw new Exception("Pending activity breakdown did not preserve the total or exclude zero counts");
    var catalog = ConnectedStatus.Catalog(media, labels, ms => $"T{ms}");
    if (catalog == null || !catalog.Contains("T3200") || !catalog.Contains("T8200") || catalog.Contains("T9100") ||
        ConnectedStatus.Catalog(media with { CatalogSyncedAt = null, CatalogExpiresAt = null }, labels, ms => $"T{ms}") != null)
        throw new Exception("Plant catalog freshness was missing or taken from the journal");
    var rights = ConnectedStatus.Plant(plants[0], labels);
    if (!rights.Contains("CONNECTEDWATERING") || !rights.Contains(" WATERING") || plants[0].ScheduleGroup != "connectedWeek" ||
        !rights.Contains("PLANTACCESSCOPY") || !rights.Contains("PLANTALLOWEDACTIONS") ||
        !rights.Contains("3") || !rights.Contains("PENDINGPAUSED") || !rights.Contains("1") ||
        ConnectedStatus.Plant(plants[1], labels) != "PLANTREADONLY")
        throw new Exception("Plant access or pending status failed");
    CheckConnectedPlan(plants[1]);
    Console.WriteLine("Connected pending breakdown, independent catalog dates, plant access and expected actions passed");
}

static void CheckConnectedPlan(PhotoTarget readOnly)
{
    var labels = new Dictionary<string, string>
    {
        ["plantReadOnly"] = "Read only", ["connectedWatering"] = "Watering due",
        ["plantWithFertilizer"] = "With fertilizer", ["plantWithoutFertilizer"] = "Without fertilizer",
        ["nextStageAction"] = "Next action", ["plantEvent_harvest"] = "Harvest", ["stageDue"] = "Expected end",
        ["filterStageDue"] = "Stage due", ["stageWeightRequired"] = "Weight required"
    };
    string Row(PhotoTarget plant) => ConnectedStatus.PlantRow(plant, labels, ms => $"T{ms}");
    if (Row(readOnly) != "Read only") throw new Exception("Unavailable actions should not be inferred");

    var target = new PlantFact("nextStageTarget", "Custom stage", ["stageWeightRequired"], null);
    var standard = readOnly with
    {
        StageDueAt = 1234, IsStageDue = true, WateringDue = true,
        Facts = [new("nextStageAction", null, ["plantEvent_harvest"], null), target,
            new("plannedWatering", null, ["plantWithFertilizer"], null)]
    };
    var row = Row(standard);
    if (!row.Contains("Harvest") || !row.Contains("Stage due") || !row.Contains("T1234") ||
        !row.Contains("Watering due") || !row.Contains("With fertilizer") || !row.Contains("Read only"))
        throw new Exception("The plant browser lost a localized action, deadline, reminder or access label");
    var destination = ConnectedStatus.FactValue(target, labels);
    if (!destination.Contains("Custom stage") || !destination.Contains("Weight required"))
        throw new Exception("A custom target must retain its localized weight requirement");

    var custom = standard with
    {
        StageDueAt = null, IsStageDue = false,
        Facts = [new("nextStageAction", "plantEvent_harvest", [], null),
            new("plannedWatering", null, ["plantWithoutFertilizer"], null)]
    };
    var undated = Row(custom);
    if (!undated.Contains("plantEvent_harvest") || !undated.Contains("Without fertilizer") ||
        Row(custom with { WateringDue = false }).Contains("fertilizer"))
        throw new Exception("Custom actions must stay literal and watering plans only appear when due");
    var dateOnly = Row(standard with { Facts = [], IsStageDue = false });
    if (!dateOnly.Contains("Expected end") || !dateOnly.Contains("T1234") || !dateOnly.Contains("Watering due") ||
        dateOnly.Contains("fertilizer"))
        throw new Exception("Missing suggestions must not hide a deadline or imply a watering type");
}

static void CheckFolders(Sites sites, LocalRow photo, string pdf, CancellationToken token)
{
    var parent = sites.SaveFolder("Photos", null, null, token).Data.Single();
    var nested = sites.SaveFolder("Samples", parent.Id, null, token).Data.Single();
    var renamed = sites.SaveFolder("Notes", parent.Id, nested, token).Data.Single();
    var listing = sites.BrowseFolder(parent.Id, 1, "Notes", true, token);
    if (listing.FolderPath?.Single().Id != parent.Id || listing.Data.Single().Operation != "folder" ||
        listing.Data.Single().Version != renamed.Version || renamed.ParentId != parent.Id)
        throw new Exception("Folder navigation or rename failed");
    var imported = sites.ImportDocument(pdf, renamed.Id, token).Data.Single();
    if (sites.DeleteFolder(renamed, token).Error != "folderNotEmpty" ||
        sites.MoveDocument(photo.Id, null, renamed.Id, token).Error != null ||
        sites.MoveDocument(photo.Id, null, parent.Id, token).Error != "fileConflict")
        throw new Exception("Folder deletion or stale file move was allowed");
    var files = sites.BrowseFolder(renamed.Id, 1, "", false, token);
    if (files.Data.Length != 2 || files.Data.Single(row => row.Id == photo.Id).Path != photo.Path ||
        files.Data.Single(row => row.Id == imported.Id).MimeType != "application/pdf" ||
        sites.BrowseFolder(renamed.Id, 1, "", true, token).Data.Length != 0)
        throw new Exception("Document import, image preview or folder-only listing failed");
    const string description = "North shelf\nJanuary";
    var saved = sites.UpdateDocumentInfo(imported, "Monthly inspection", description, renamed.Id, false, token);
    if (saved.Status != 200 || saved.Data.Single().MetadataVersion != 1 ||
        sites.UpdateDocumentInfo(imported, "Outdated", null, renamed.Id, false, token).Error != "fileChanged")
        throw new Exception("Stale document details overwrote newer changes");
    var details = sites.BrowseFolder(renamed.Id, 1, "", false, token).Data.Single(row => row.Id == imported.Id);
    if (details.Title != "Monthly inspection" || details.Description != description ||
        details.Name != imported.Name || details.MetadataVersion != 1)
        throw new Exception("Updated details or original filename missing from folder");
    var child = sites.SaveFolder("Notes", renamed.Id, null, token).Data.Single();
    var bySize = sites.BrowseFolder(renamed.Id, 1, "", false, token, sort: "size").Data;
    var byTitle = sites.BrowseFolder(renamed.Id, 1, "", false, token, sort: "name").Data;
    var images = sites.BrowseFolder(renamed.Id, 1, "", false, token, format: "image", sort: "oldest").Data;
    if (!bySize.Select(row => row.Id).SequenceEqual([child.Id, photo.Id, imported.Id]) ||
        bySize[1].ByteCount <= bySize[2].ByteCount || bySize[2].ByteCount != new FileInfo(pdf).Length ||
        !byTitle.Select(row => row.Id).SequenceEqual([child.Id, imported.Id, photo.Id]) ||
        !images.Select(row => row.Id).SequenceEqual([child.Id, photo.Id]) ||
        sites.BrowseFolder(renamed.Id, 1, "Monthly", false, token, format: "pdf").Data.Single().Id != imported.Id ||
        sites.DeleteFolder(child, token).Status != 200)
        throw new Exception("Explorer filters must keep folders first and use file titles and actual sizes");
    sites.SaveFolder("Notes", null, renamed, token);
    if (sites.BrowseFolder(renamed.Id, 1, "", false, token).FolderPath?.Single().Id != renamed.Id ||
        sites.DeleteFolder(parent, token).Error != null ||
        sites.MoveDocument(photo.Id, renamed.Id, null, token).Error != null)
        throw new Exception("Folder or document move to root failed");

    string[] ids = [photo.Id, imported.Id];
    if (sites.SetDocumentsArchived(ids, renamed.Id, true, token).Error != "fileConflict" ||
        sites.BrowseFolder(renamed.Id, 1, "", false, token).Data.Single().Id != imported.Id)
        throw new Exception("A stale selection archived part of the batch");
    if (sites.MoveDocuments([photo.Id], null, renamed.Id, false, token).Status != 200 ||
        sites.SetDocumentsArchived(ids, renamed.Id, true, token).Status != 200 ||
        sites.BrowseFolder(renamed.Id, 1, "", false, token).Data.Length != 0 ||
        sites.BrowseFolder(renamed.Id, 1, "", false, token, archived: true).Data.Length != 2)
        throw new Exception("Archive filter or batch archive failed");
    var archived = sites.UpdateDocumentInfo(details, "Archive", null, renamed.Id, true, token);
    if (archived.Status != 200 || archived.Data is not [{ Title: "Archive", Description: null, MetadataVersion: 2 }])
        throw new Exception("Editing an archived document did not clear the description");
    if (sites.MoveDocuments(ids, renamed.Id, null, false, token).Error != "batchChanged" ||
        sites.MoveDocuments(ids, renamed.Id, null, true, token).Status != 200 ||
        sites.BrowseFolder(null, 1, "", false, token, archived: true).Data.Count(row => row.Operation == "document") != 2 ||
        sites.SetDocumentsArchived(ids, null, false, token).Status != 200 ||
        sites.BrowseFolder(null, 1, "", false, token).Data.Count(row => ids.Contains(row.Id)) != 2)
        throw new Exception("Archived file move or restore failed");
    CheckVersions(sites, imported.Id, photo.Id, pdf, token);
}

static void CheckVersions(Sites sites, string original, string linked, string pdf, CancellationToken token)
{
    var updated = Path.ChangeExtension(pdf, "next.pdf");
    File.WriteAllText(updated, "%PDF-1.4\n%%EOF");
    var replacement = sites.ReplaceDocument(original, updated, null, token);
    var current = replacement.Data.Single().Id;
    var versions = sites.DocumentVersions(current, 1, token);
    if (replacement.Status != 201 || current == original || versions.HasNext ||
        versions.Data is not [{ Version: 2 }, { Version: 1 }] ||
        versions.Data[0].Id != current || versions.Data[1].Id != original ||
        !sites.ExportDocument(original, token).Data.Single().File!.Content.SequenceEqual(File.ReadAllBytes(pdf)) ||
        !sites.ExportDocument(current, token).Data.Single().File!.Content.SequenceEqual(File.ReadAllBytes(updated)))
        throw new Exception("Replacement lost the previous file contents or history order");
    if (sites.DeleteDocument(current, null, token).Status < 400 ||
        sites.SetDocumentsArchived([linked, current], null, true, token).Status != 200 ||
        sites.DeleteDocument(linked, null, token).Error != "fileProtected" ||
        sites.SetDocumentsArchived([linked], null, false, token).Status != 200 ||
        sites.DeleteDocument(current, null, token).Status != 200 ||
        sites.ExportDocument(original, token).Status < 400 || sites.ExportDocument(current, token).Status < 400)
        throw new Exception("Permanent deletion ignored document protection or retained a version");
}

static void CheckWorkspace(Sites sites, LocalRow site, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id)
    {
        var result = sites.Workspace(screen, id, token);
        if (result is not { Status: 200, Error: null, Panel: { Title.Length: > 0, Rows: not null, Fields: not null } panel })
            throw new Exception($"Could not open workspace panel {screen}");
        return panel;
    }

    if (!LocalValues.TryWorkspaceNumber(" -1,25 ", out var number) || number != "-1.25" ||
        !LocalValues.TryWorkspaceNumber(" ", out var blank) || blank != "" ||
        LocalValues.TryWorkspaceNumber("1.234,56", out _) || LocalValues.TryWorkspaceNumber("NaN", out _))
        throw new Exception("Invalid workspace decimal conversion");

    var templates = Open("home", "").Rows.Single(row => row.Screen == "templates");
    var catalog = Open(templates.Screen, templates.Id);
    var sitePanel = Open("site", site.Id);
    var schedule = sitePanel.Rows.Single(row => row.Screen == "schedules");
    if (Open(schedule.Screen, schedule.Id).Title != "equipmentSchedule")
        throw new Exception("Desktop equipment schedules unavailable");
    var overview = sitePanel.Rows.Single(row => row.Screen == "overview");
    var summary = Open(overview.Screen, overview.Id);
    if (overview.Id != site.Id || summary.Subject != site.Name ||
        summary.Rows.Single(row => row.Screen == "locationReport").LocationCounts?.Total != 1)
        throw new Exception("Workspace overview lost the site context");
    var periods = summary.Rows.Single(row => row.Screen == "sitePeriods");
    var menu = Open(periods.Screen, periods.Id);
    var all = menu.Rows.Single(row => row.Label == "stockAllTime");
    var activity = Open(all.Screen, all.Id);
    var latest = activity.Rows.First(row => row.Screen == "plant");
    var report = sites.ExportReport(all.Screen, all.Id, "", token);
    if (!activity.CanExport || !summary.CanExport || report.Data is not [{ File: FileCopy file }] ||
        !file.Name.EndsWith(".csv", StringComparison.Ordinal) ||
        !System.Text.Encoding.UTF8.GetString(file.Content).Contains(latest.Id))
        throw new Exception("Activity CSV export lost the selected plant");
    if (activity.Rows.Single(row => row.Label == "activityPlants").Name != "1" ||
        latest.At == null || Open(latest.Screen, latest.Id).Subject.Length == 0)
        throw new Exception("Site activity lost plant context");
    CheckDailyActivity(sites, menu, latest.Id, token);
    CheckOverviewExports(sites, site.Id, token);
    CheckOverviewLayout(sites, summary, token);

    var create = catalog.Rows.Single(row => row.Screen == "newTemplate");
    var fields = Open(create.Screen, create.Id).Fields;
    if (!fields.Single(field => field.Key == "name").Required || fields.Single(field => field.Key == "body").Kind != "notes")
        throw new Exception("Missing template fields");
    var values = new System.Collections.Generic.Dictionary<string, string>
    {
        ["name"] = "Observation", ["body"] = "État de {plant}\n{strain}"
    };
    if (sites.Workspace(create.Screen, create.Id, token, values: values) is not { Status: 200, Error: null, Panel: null })
        throw new Exception("Template creation failed");
    var created = sites.Workspace(templates.Screen, templates.Id, token, search: "observ").Panel!.Rows
        .Single(row => row.Screen == "template");
    var restored = Open(created.Screen, created.Id);
    if (created.Name != values["name"] || restored.Fields.Single(field => field.Key == "body").Value != values["body"])
        throw new Exception("Workspace lost template content");
    Console.WriteLine("Workspace home, template round-trip, site and overview passed");
}

static void CheckOverviewExports(Sites sites, string siteId, CancellationToken token)
{
    var period = LocalValues.ActivityDays("30", DateTime.Today);
    var result = sites.ExportReport("overview", siteId, "", token, period, format: "pdf");
    if (result is not { Status: 200, Data.Length: 0, OverviewPdf: { } pdf } ||
        !pdf.Filename.EndsWith(".pdf", StringComparison.OrdinalIgnoreCase) || pdf.Pages.Length < 2 ||
        pdf.Pages.Any(page => page.Length > 23) || pdf.Pages.SelectMany(page => page).Count(line => line.Kind == "day") != 30)
        throw new Exception("Overview PDF lost its activity period or page boundaries");

    var csv = sites.ExportReport("overview", siteId, "", token, period, format: "csv").Data.Single().File!;
    var text = System.Text.Encoding.UTF8.GetString(csv.Content);
    if (!csv.Name.EndsWith(".csv", StringComparison.Ordinal) ||
        pdf.Pages.SelectMany(page => page).Where(line => line.Kind == "day").Any(day => !text.Contains(day.Name)))
        throw new Exception("Overview CSV did not include the same local dates as the PDF");

    var labels = new Dictionary<string, string> { ["siteOverview"] = "Vue générale", ["activePlants"] = "Plantes actives" };
    var culture = System.Globalization.CultureInfo.GetCultureInfo("fr-FR");
    const string unsafeName = "<script>alert(1)</script>";
    var sample = pdf with
    {
        Site = "Étage & jardin",
        Pages = [[new("metric", "activePlants", "", "12.30", []), new("bar", "", unsafeName, "1 / 2", [500])]]
    };
    var html = sample.Html(labels, culture);
    if (html.Contains(unsafeName) || !html.Contains("&lt;script&gt;") || !html.Contains("&amp; jardin") ||
        !html.Contains("Plantes actives") || !html.Contains("12,30") || !html.Contains("1 / 2"))
        throw new Exception("Overview PDF did not escape user input or localize its values");
}

static void CheckOverviewLayout(Sites sites, WorkspacePanel overview, CancellationToken token)
{
    var link = overview.Rows.Last();
    WorkspaceField Open() => sites.Workspace(link.Screen, link.Id, token).Panel!.Fields.Single(field => field.Kind == "sections");
    WorkspacePanel Save(OverviewSections layout)
    {
        if (sites.Workspace(link.Screen, link.Id, token, values: new() { ["sections"] = layout.Value })
            is not { Status: 200, Error: null, Panel: null })
            throw new Exception("Could not save the overview sections");
        return sites.Workspace("overview", link.Id, token).Panel!;
    }

    var field = Open();
    var layout = new OverviewSections(field.Options, field.Value);
    layout.Items[1].Visible = false;
    layout.Move(2, 1);
    layout.Move(1, 0);
    var draft = new OverviewSections(field.Options, layout.Value);
    var updated = Save(draft);
    if (draft.Items[2].Visible || updated.Rows[0].Label != field.Options[2].Label ||
        updated.Rows.Any(row => row.Label == field.Options[1].Label) || Open().Value != layout.Value)
        throw new Exception("The overview lost a hidden section or the draft order");

    draft.Items.Single(item => item.Option.Value == "activityReport").Visible = false;
    if (!Save(draft).CanExport || sites.ExportReport("overview", link.Id, "", token).OverviewPdf is not { } pdf ||
        pdf.Pages.SelectMany(page => page).Any(line => line.Kind == "day"))
        throw new Exception("The PDF required a period or included hidden activity");
    var csv = sites.ExportReport("overview", link.Id, "", token, format: "csv").Data.Single().File!;
    if (!csv.Name.EndsWith(".csv", StringComparison.Ordinal) ||
        System.Text.Encoding.UTF8.GetString(csv.Content).Contains("activityReport"))
        throw new Exception("The CSV required a period or included hidden activity");

    foreach (var item in draft.Items) item.Visible = false;
    var empty = Save(draft);
    if (empty.CanExport || empty.Rows is not [{ Label: "overviewEmpty" }, { Screen: "overviewLayout" }])
        throw new Exception("Hiding every section made the customization screen unreachable");
    draft.Reset();
    if (draft.Value != field.Value || !Save(draft).Rows.Select(row => row.Label).SequenceEqual(overview.Rows.Select(row => row.Label)))
        throw new Exception("Restoring the default overview lost sections or their order");
}

static void CheckDailyActivity(Sites sites, WorkspacePanel menu, string plantId, CancellationToken token)
{
    foreach (var size in new[] { 7, 30 })
    {
        var link = menu.Rows.Single(row => row.Label == $"dailyActivity{size}");
        // The second report was opened before today, so it must keep its original, empty period on export.
        var lastDay = size == 7 ? DateTime.Today : DateTime.Today.AddMonths(-1);
        var period = LocalValues.ActivityDays(link.Id, lastDay);
        var chart = sites.Workspace(link.Screen, link.Id, token, period: period).Panel!;
        var days = chart.Rows.Skip(1).ToArray();
        if (!chart.CanExport || days.Length != size ||
            chart.Rows[0].DailyActivity is not { Day: "", Waterings: 0, Maintenance: 0 } totals ||
            totals.Transitions != (size == 7 ? 2 : 0) ||
            days.Any(row => row.Screen != "activityDay" || row.DailyActivity == null))
            throw new Exception("Daily activity omitted dates or counted plain notes as maintenance");
        var peak = days.Max(row => row.DailyActivity!.Transitions);
        for (var index = 0; index < days.Length; index++)
        {
            var day = days[index].DailyActivity!;
            if (day.Day != lastDay.AddDays(-index).ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture) ||
                day.Peak != peak || day.LocalizedDay.Length == 0)
                throw new Exception("Daily activity changed local dates or used inconsistent scales");
        }
        if (totals.Transitions > 0)
        {
            var active = days.First(row => row.DailyActivity!.Transitions > 0);
            var detail = sites.Workspace(active.Screen, active.Id, token).Panel!;
            if (!detail.CanExport || !detail.Rows.Any(row => row.Screen == "plant" && row.Id == plantId))
                throw new Exception("Daily activity drill-down lost the plant or export");
        }

        var file = sites.ExportReport(link.Screen, link.Id, "", token, period).Data.Single().File!;
        var lines = System.Text.Encoding.UTF8.GetString(file.Content).Split('\n', StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length != size + 1 || days.Where((row, i) => !lines[size - i].Contains(row.DailyActivity!.Day)).Any())
            throw new Exception("Daily activity chart and export covered different dates");
    }
}

static (LocalRow Plant, LocalRow Site) CheckDashboard(Sites sites, CancellationToken token)
{
    var location = sites.Create("Greenhouse", token).Data.Single();
    var traits = new StrainTraits(Classification: "hybrid", SeedType: "regular", IsF1: true,
        TheoreticalYield: "18,25", Notes: "Échantillon", SourceUrl: "https://example.test/aster");
    var original = sites.SaveStrain(null, "Aster", traits, token).Data.Single();
    var batch = sites.CreatePlant(location.Id, original.Name!, "Flora", token, "North", "West", 2);
    var page = sites.Plants(location.Id, 1, token, "North", "planned", "name");
    if (batch.Data.Length != 2 || page.PlantCounts is not { Total: 2, Planned: 2, Active: 0 } ||
        !page.Data.Select(row => row.Name).SequenceEqual(["Flora 1", "Flora 2"]))
        throw new Exception("Incorrect location, batch or dashboard counts");
    var planned = sites.Workspace("overview", location.Id, token).Panel!.Rows.Single(row => row.Screen == "stageReport");
    if (planned.StageDistribution is not [])
        throw new Exception("A site with only planned plants should have an empty active distribution");
    var id = page.Data[1].Id;
    if (page.Data[1].StrainId != original.Id || page.Data[1].Traits is not { IsF1: true, IsTriploid: false })
        throw new Exception("Dashboard lost strain metadata");
    var expected = traits with { IsTriploid = true, TheoreticalYield = "18.25" };
    var update = sites.SaveStrain(original, "Aster blue", expected, token).Data.Single();
    var saved = sites.Strain(original.Id, token).Data.Single();
    if (update.Version <= original.Version || saved.Traits != expected ||
        sites.Strains(1, "blue", token).Data.Single().Id != original.Id ||
        sites.SaveStrain(original, "Old", traits, token).Error != "strainConflict")
        throw new Exception("Catalog lost updated traits or accepted a stale edit");
    if (sites.UpdatePlant(id, "Flora", "", "West", token).Error != "invalidLocation" ||
        sites.UpdatePlant(id, "Flora", "South", "East", token).Status != 200)
        throw new Exception("Invalid placement handling");
    var due = DateTimeOffset.UtcNow.AddMinutes(-1).ToUnixTimeMilliseconds();
    sites.RecordStage(id, "growth", token);
    sites.AddReminder(id, "Contrôle", due, token);
    var overdue = sites.Plants(location.Id, 1, token, "East", "due", "due");
    var plant = sites.Plant(id, token).Data.Single();
    if (overdue.PlantCounts is not { Active: 1, Planned: 1, Due: 1 } || overdue.Data.Single().Id != id ||
        plant.Name != "Flora" || plant.Room != "South" || plant.Zone != "East" || plant.StageStartedAt == null ||
        plant.Strain != "Aster blue" || plant.Traits != expected ||
        plant.NextReminder != "Contrôle" || plant.NextDueAt != due)
        throw new Exception("Plant detail and dashboard disagree");
    var flat = sites.Plants(location.Id, 1, token, sort: "name");
    var grouped = sites.Plants(location.Id, 1, token, sort: "name", groupByLocation: true);
    if (flat.Data.First().Id != id || !grouped.Data.Select(row => row.Room).SequenceEqual(["North", "South"]) ||
        grouped.PlantCounts != flat.PlantCounts)
        throw new Exception("Location grouping changed the totals or did not take precedence over the requested sort");

    WorkspacePanel Open(WorkspaceRow row) => sites.Workspace(row.Screen, row.Id, token).Panel!;
    var overview = sites.Workspace("overview", location.Id, token).Panel!;
    var report = overview.Rows.Single(row => row.Screen == "locationReport");
    var groups = Open(report).Rows.Where(row => row.Screen == "locationPlants").ToArray();
    if (report.LocationCounts != flat.PlantCounts || groups.Length != 2 ||
        groups.Single(row => row.LocationCounts?.Planned == 1).LocationCounts?.Due != 0)
        throw new Exception("Location report lost dashboard counts or mixed the two zones");
    var east = Open(groups.Single(row => row.LocationCounts?.Due == 1));
    var dueOnly = Open(east.Rows.Single(row => row.Screen == "locationDue"));
    if (east.Rows.Single(row => row.Screen == "plant").Id != id ||
        dueOnly.Rows.Single(row => row.Screen == "plant") is not { Warning: true } action || action.Id != id)
        throw new Exception("Location actions lost the selected zone or plant");
    Console.WriteLine("Dashboard, strain catalog, trait edits, batch creation, location report and next reminder passed");
    return (plant, location);
}

static void CheckSuggestion(Sites sites, string siteId, string plantId, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel!;
    void Save(string screen, string id, params (string Key, string Value)[] edits)
    {
        var values = Open(screen, id).Fields.ToDictionary(field => field.Key, field => field.Value);
        foreach (var (key, value) in edits) values[key] = value;
        if (sites.Workspace(screen, id, token, values: values).Status != 200)
            throw new Exception($"Could not save {screen}");
    }

    Save("newDevice", plantId, ("name", "Probe"));
    var device = Open("plantDevices", plantId).Rows.Single(row => row.Screen == "device").Id;
    Save("newChannel", device, ("name", "Air"), ("unit", "°C"), ("high", "20"));
    var channel = Open("device", device).Rows.Single(row => row.Screen == "channel").Id;
    Save("reading", channel, ("value", "22"));
    var suggestion = sites.Plant(plantId, token).Data.Single().ReadingSuggestion;
    var dashboard = sites.Plants(siteId, 1, token).Data;
    if (suggestion is not { Action: "checkReading", Direction: "aboveThreshold", MeasuredAt: > 0,
            Value: "22 °C", Threshold: "20 °C", Channel: "Probe · Air" } ||
        suggestion.ChannelId != channel || Open("plantSuggestions", plantId).Rows.Single().Id != channel ||
        dashboard.Single(row => row.Id == plantId).ReadingSuggestion != suggestion ||
        dashboard.Any(row => row.Id != plantId && row.ReadingSuggestion != null))
        throw new Exception("Reading suggestion lost its plant, reading or threshold");
    Console.WriteLine("Plant suggestion and dashboard scope passed");

    var rows = Open("channel", channel).Rows;
    Save("acknowledge", rows.Single(row => row.Screen == "acknowledge").Id);
    Save("reading", channel, ("value", "19.5"));
    var retention = Open("site", siteId).Rows.Single(row => row.Screen == "localRetention");
    var previews = Open(retention.Screen, retention.Id).Rows.Where(row => row.Screen == "purgeLocalReadings").ToArray();
    if (previews.Length != 3 || previews.Select(row => row.Id).Distinct().Count() != 3 ||
        previews.Any(row => Open(row.Screen, row.Id) is not { Title: "purgeLocalReadings", Action: "" }))
        throw new Exception("Retention previews must not offer to purge recent readings");
    var history = rows.Single(row => row.Screen == "readings");
    var periods = Open(history.Screen, history.Id).Rows.Single(row => row.Screen == "readingPeriods");
    var week = Open(periods.Screen, periods.Id).Rows.Single(row => row.Label == "stockLast7");
    CheckReadingExports(sites, history, week, token);
}

static void CheckReadingExports(Sites sites, WorkspaceRow history, WorkspaceRow week, CancellationToken token)
{
    foreach (var route in new[] { history, week })
    {
        var result = sites.ExportReport(route.Screen, route.Id, "", token, format: "pdf");
        if (result is not { Status: 200, Data.Length: 0, OverviewPdf: { Title: "readingHistory" } pdf } ||
            !pdf.Site.Contains("Probe · Air") || !pdf.Filename.StartsWith("Canabicultarr-readings-"))
            throw new Exception("Reading PDF lost its channel or report type");
        var lines = pdf.Pages.SelectMany(page => page).ToArray();
        if (lines.First().Label != (route == week ? "stockLast7" : "stockAllTime") ||
            lines.Single(line => line.Kind == "trend").Bars is not [1000, 0] ||
            lines.Where(line => line.Kind == "reading").ToArray() is not
                [{ Value: "19.5", Label: "" }, { Value: "22", Label: "acknowledged" }])
            throw new Exception("Reading PDF lost its period, trend or acknowledged alert");

        var labels = new Dictionary<string, string> { ["readingHistory"] = "Mesures", ["acknowledged"] = "Acquitté", ["pdfReadings"] = "Relevés" };
        var html = System.Net.WebUtility.HtmlDecode(pdf.Html(labels, System.Globalization.CultureInfo.GetCultureInfo("fr-FR")));
        if (!html.Contains("Mesures") || !html.Contains("Relevés · °C") ||
            !html.Contains("19,5") || !html.Contains(" · Acquitté"))
            throw new Exception("Reading PDF lost translated labels, unit or decimal separator");
    }
    var csv = sites.ExportReport(week.Screen, week.Id, "", token).Data.Single().File!;
    if (!System.Text.Encoding.UTF8.GetString(csv.Content).Contains("measured_at_utc"))
        throw new Exception("The default reading export must remain CSV");
    Console.WriteLine("Reading PDF, weekly report and default CSV passed");
}

static void CheckPhotoPicker(byte[] bytes)
{
    var profile = Directory.CreateTempSubdirectory("canabicultarr-library-");
    try
    {
        var sites = new Sites(profile.FullName);
        var token = CancellationToken.None;
        var path = Path.Combine(profile.FullName, "sample.png");
        File.WriteAllBytes(path, bytes);
        for (var index = 0; index < 21; index++)
            if (sites.ImportPhoto(path, null, token).Status != 201) throw new Exception("Photo fixture failed");
        var pdf = Path.ChangeExtension(path, "pdf");
        File.WriteAllText(pdf, "%PDF-test");
        if (sites.ImportDocument(pdf, null, token).Status != 201) throw new Exception("PDF fixture failed");

        var first = sites.PhotoLibrary(1, "sample", null, token);
        var next = sites.PhotoLibrary(2, "sample", null, token);
        if (!first.HasNext || first.Data.Length != 20 || next.HasNext || next.Data is not [var photo] ||
            first.Data.Any(row => row.Id == photo.Id || row.MimeType != "image/png") || photo.Path == null)
            throw new Exception("Photo pages must exclude PDFs and keep distinct images with the same filename");
        sites.UpdateDocumentInfo(photo, "Close-up", null, null, false, token);
        File.Delete(photo.Path);
        var missing = sites.PhotoLibrary(1, "close-up", null, token);
        if (missing.HasNext || missing.Data is not [{ Title: "Close-up", Name: "sample.png", Path: null }] ||
            sites.ExportDocument(photo.Id, token).Error != "missingFile")
            throw new Exception("A missing photo must remain searchable without an unsafe preview");
    }
    finally { profile.Delete(recursive: true); }
}

static void CheckLocationPhotos(Sites sites, string siteId, string directory, byte[] bytes, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel!;
    var locations = Open("locations", siteId);
    var sitePhotos = locations.Rows.Single(row => row.Screen == "sitePhotos");
    var room = Open("room", locations.Rows.First(row => row.Screen == "room").Id);
    var roomPhotos = room.Rows.Single(row => row.Screen == "roomPhotos");
    var zone = Open("zone", room.Rows.First(row => row.Screen == "zone").Id);
    var zonePhotos = zone.Rows.Single(row => row.Screen == "zonePhotos");
    var path = Path.Combine(directory, "greenhouse.png");
    File.WriteAllBytes(path, bytes);
    var photo = sites.ImportPhoto(path, sitePhotos.Id, token, locationType: "site").Data.Single();
    File.Delete(path);
    if (sites.LocationPhotos("site", siteId, 1, token).Data.Single().Id != photo.Id ||
        sites.PhotoLibrary(1, "greenhouse.png", siteId, token, locationType: "site").Data.Length != 0 ||
        sites.PhotoLibrary(1, "greenhouse.png", zonePhotos.Id, token, locationType: "zone").Data.Single().Id != photo.Id ||
        sites.AttachPhoto(zonePhotos.Id, photo.Id, token, locationType: "zone").Status != 200)
        throw new Exception("Location gallery target or library filtering failed");
    var linked = sites.LocationPhotos("zone", zonePhotos.Id, 1, token).Data.Single();
    if (linked.Id != photo.Id || !File.Exists(linked.Path) ||
        sites.LocationPhotos("room", roomPhotos.Id, 1, token).Data.Length != 0 ||
        sites.ExportDocument(linked.Id, token).Data.Single().File?.Content.SequenceEqual(bytes) != true)
        throw new Exception("Location photo leaked into another gallery or failed to export");
}

static void CheckStrainCatalog(Sites sites, CancellationToken token)
{
    var created = Enumerable.Range(1, 21).Reverse()
        .Select(index => sites.SaveStrain(null, $"Catalog {index:00}", new StrainTraits(), token).Data.Single()).ToArray();
    foreach (var sort in new[] { "name", "recent", "oldest" })
    {
        var first = sites.Strains(1, "Catalog ", token, sort: sort);
        var second = sites.Strains(2, "Catalog ", token, sort: sort);
        var expected = created.OrderBy(row => sort switch
        {
            "recent" => -row.CreatedAt, "oldest" => row.CreatedAt, _ => 0
        }).ThenBy(row => row.Name, StringComparer.Ordinal);
        if (first.StrainCount != 21 || second.StrainCount != 21 || !first.HasNext || second.HasNext ||
            !first.Data.Concat(second.Data).Select(row => row.Id).SequenceEqual(expected.Select(row => row.Id)))
            throw new Exception($"Strain order or filtered total changed across pages ({sort})");
    }
    var site = sites.Create("Catalog sample", token).Data.Single();
    var strain = sites.Strains(1, "#" + created[0].Id, token).Data.Single();
    sites.CreatePlant(site.Id, strain.Name!, "Test", token, "Room", "Zone", 21);
    sites.CreatePlant(site.Id, strain.Name + " extra", "Other", token, "Room", "Zone");
    var scoped = sites.Plants(site.Id, 2, token, "Zone", "planned", "name", strainId: strain.Id);
    if (scoped.PlantCounts is not { Total: 21, Planned: 21 } || scoped.Data.Single().StrainId != strain.Id ||
        sites.Plants(site.Id, 1, token, strainId: strain.Id, gallery: true, groupByLocation: true).Data[0].LocationTotal != 21 ||
        sites.Plants(site.Id, 1, token).PlantCounts?.Total != 22)
        throw new Exception("Strain scope mixed similarly named strains or changed site totals");
    Console.WriteLine("Strain sort, search, filtered totals, site and zone counts, and batch scope passed");
}

static void CheckStrainBatch(Sites sites, CancellationToken token)
{
    foreach (var name in new[] { "Batch Amber", "Batch Blue" })
        sites.SaveStrain(null, name, new StrainTraits(Classification: "hybrid", IsF1: true, Notes: name), token);
    var versions = sites.Strains(1, "Batch", token).Data.ToDictionary(row => row.Id, row => row.Version);
    if (versions.Count != 2 || sites.BatchStrains(versions, new()
        { ["classification"] = "", ["isF1"] = false, ["isTriploid"] = true, ["theoreticalYield"] = "9,5" }, token).Status != 200)
        throw new Exception("Strain batch was not applied");
    if (sites.BatchStrains(versions, new() { ["seedType"] = "auto" }, token).Error != "strainBatchConflict")
        throw new Exception("Stale catalog selection should not overwrite a newer revision");
    foreach (var (id, version) in versions)
    {
        var row = sites.Strain(id, token).Data.Single();
        if (row.Version != version + 1 || row.Traits != new StrainTraits(IsTriploid: true, TheoreticalYield: "9.5", Notes: row.Name))
            throw new Exception("Unexpected strain batch values");
    }
}

static void CheckBatch(Sites sites, LocalRow other, CancellationToken token)
{
    var site = sites.Create("Lower garden", token).Data.Single();
    var ids = sites.CreatePlant(site.Id, "Rose", "Test", token, "A", "West", 2).Data.Select(row => row.Id).ToArray();
    if (sites.MovePlants(site.Id, [ids[0], other.Id], "B", "East", token).Error != "batchChanged" ||
        sites.Plant(ids[0], token).Data.Single().Room != "A")
        throw new Exception("Mixed-site selection was not rejected atomically");
    if (sites.MovePlants(site.Id, ids, "B", "East", token).Status != 200 ||
        sites.Plants(site.Id, 1, token).Data.Any(row => row.Room != "B" || row.Zone != "East"))
        throw new Exception("Batch placement failed");
    var end = DateTimeOffset.UtcNow.AddDays(1).ToUnixTimeMilliseconds();
    if (sites.ChangeStages(site.Id, ids, "growth", token, end, "Next").Status != 200 ||
        sites.ChangeStages(site.Id, ids, "growth", token).Status != 200 ||
        ids.Any(id => sites.Stages(id, 1, token).Data.Single(row => row.Stage == "growth").StageDueAt != end))
        throw new Exception("Reapplying the same stage changed a deadline");
    if (sites.AddReminders(site.Id, ids, "Check", end - 60000, token).Status != 200 ||
        ids.Any(id => sites.Plant(id, token).Data.Single().NextReminder != "Check") ||
        sites.MovePlants(site.Id, ids, "", "", token).Status != 200 ||
        sites.Plants(site.Id, 1, token).Data.Any(row => row.Room != null || row.Zone != null))
        throw new Exception("Batch reminder or site-level placement failed");
    CheckStageDeadlines(sites, site.Id, ids, end, token);
    var group = sites.Plants(site.Id, 1, token).Data.Select(row => row.CareActions).ToArray();
    var common = LocalValues.SharedCare(group);
    if (!common.SequenceEqual(["wateringPlain", "wateringWithFertilizer", "maintenance"]) ||
        LocalValues.SharedCare(common, []).Length != 0 || LocalValues.SharedCare(common, null).Length != 0 ||
        !LocalValues.SharedCare(common, ["maintenance"]).SequenceEqual(["maintenance"]))
        throw new Exception("Batch care included actions unavailable to one of the selected plants");
    var action = sites.Workspace("maintenance", site.Id, token, plantIds: ids).Panel!;
    var fields = action.Fields.ToDictionary(field => field.Key, field => field.Value);
    fields["caption"] = "Entretien";
    fields["detail"] = "Inspection";
    fields["note"] = "Vérification";
    var saved = sites.Workspace("maintenance", site.Id, token, values: fields, plantIds: ids);
    if (saved.Status != 200 || saved.Panel != null ||
        ids.Any(id => !sites.Entries(id, 1, token).Data.Single().Note!.Contains(fields["note"])))
        throw new Exception("Batch maintenance did not reach all selected plants");
    CheckSiteSchedule(sites, site, other, token);
    CheckActiveStrains(sites, site.Id, token);
    Console.WriteLine("Multiple selection, site isolation, stage deadlines, reminders, batch care and active strains passed");
}

static void CheckSiteSchedule(Sites sites, LocalRow site, LocalRow other, CancellationToken token)
{
    var days = LocalValues.ActivityDays("7", DateTime.Today.AddDays(2)).Starts;
    LocalResult Schedule(bool history = false, int page = 1) =>
        sites.Agenda(null, null, page, token, days, history, site.Id);
    var upcoming = Schedule();
    if (upcoming.Data.Length != 4 || upcoming.Data.Any(row => row.SiteName != site.Name) ||
        upcoming.DayCounts?.Sum() != 4 || Schedule(page: 2).DayCounts?.Sum() != 4 ||
        !sites.Agenda(null, null, 1, token).Data.Any(row => row.PlantId == other.Id))
        throw new Exception("Site schedule mixed reminders, changed calendar totals on paging or filtered global alerts");

    var task = upcoming.Data.First(row => row.Label == "Check");
    if (sites.CompleteReminder(task.Id, token).Status != 200 || Schedule().DayCounts?.Sum() != 3)
        throw new Exception("Completing a site reminder did not refresh its calendar");
    var history = Schedule(history: true);
    if (history.DayCounts?.Sum() != history.Data.Length || history.Data.Any(row => row.SiteName != site.Name) ||
        !history.Data.Any(row => row.ActivityKey == "agendaCompleted" && row.PlantId == task.PlantId))
        throw new Exception("Site history lost a completed reminder or included other sites");
    Console.WriteLine("Site schedule, completion, history and global reminders passed");
}

static void CheckActiveStrains(Sites sites, string siteId, CancellationToken token)
{
    WorkspacePanel Open(WorkspaceRow row, string search = "") =>
        sites.Workspace(row.Screen, row.Id, token, search: search).Panel!;
    var pair = sites.CreatePlant(siteId, "Ivy", "Lila", token, quantity: 2).Data;
    if (pair.Length != 2 || sites.RecordStage(pair[0].Id, "flowering", token).Status != 201)
        throw new Exception("Could not add an active and a planned plant alongside the two active roses");

    var overview = sites.Workspace("overview", siteId, token).Panel!;
    var link = overview.Rows.Single(row => row.Screen == "activeStrains");
    var report = Open(link);
    var strains = report.Rows.Where(row => row.Screen == "strainPlants").ToArray();
    if (link.Id != siteId || link.ActiveStrainCount != 2 || link.Name != "Rose" || !report.Searchable || !report.CanExport ||
        strains is not [{ Name: "Rose", StrainShare: { Active: 2, Total: 3 } }, { Name: "Ivy" }])
        throw new Exception("Active strain totals or ranking included a planned or unrelated plant");

    var match = Open(link, "ivy").Rows.Single(row => row.Screen == "strainPlants");
    var plants = Open(match);
    var plant = plants.Rows.Single(row => row.Screen == "plant");
    if (match.StrainShare is not { Active: 1, Total: 3 } || !plants.Searchable || !plants.CanExport ||
        plant.Id != pair[0].Id || Open(plant).Subject.Length == 0)
        throw new Exception("Filtering changed the site total or opened the wrong plant");
    var file = sites.ExportReport(match.Screen, match.Id, "Lila", token).Data.Single().File!;
    var csv = System.Text.Encoding.UTF8.GetString(file.Content);
    if (!csv.Contains(pair[0].Id) || csv.Contains(pair[1].Id))
        throw new Exception("Active strain export lost its plant scope");
    CheckStageReport(sites, overview, pair[0].Id, token);
}

static void CheckStageReport(Sites sites, WorkspacePanel overview, string plantId, CancellationToken token)
{
    var link = overview.Rows.Single(row => row.Screen == "stageReport");
    if (link.StageDistribution is not [{ Stage: "growth", Count: 2 }, { Stage: "flowering", Count: 1 }])
        throw new Exception("The stage distribution included a planned plant or lost cycle order");
    var report = sites.Workspace(link.Screen, link.Id, token).Panel!;
    var flowering = report.Rows.Single(row => row.Label == "flowering");
    if (!report.CanExport || flowering.ActivePlantShare is not { Active: 1, Total: 3 } ||
        report.Rows.Single(row => row.Label == "planned") is not { Name: "1", ActivePlantShare: null })
        throw new Exception("The stage report mixed active shares and planned plants");
    var plants = sites.Workspace(flowering.Screen, flowering.Id, token).Panel!;
    if (!plants.CanExport || !plants.Searchable || plants.Rows.Single(row => row.Screen == "plant").Id != plantId)
        throw new Exception("Opening a stage lost the selected plant");
    var file = sites.ExportReport(flowering.Screen, flowering.Id, "", token).Data.Single().File!;
    if (!System.Text.Encoding.UTF8.GetString(file.Content).Contains(plantId))
        throw new Exception("The stage export omitted its plant");
}

static void CheckStageDeadlines(Sites sites, string siteId, string[] ids, long end, CancellationToken token)
{
    var overview = sites.Workspace("overview", siteId, token).Panel!;
    var link = overview.Rows.Single(row => row.Screen == "stageDeadlines");
    var report = sites.Workspace(link.Screen, link.Id, token).Panel!;
    var plants = report.Rows.Where(row => row.Screen == "plant").ToArray();
    if (link.Id != siteId || link.DeadlineCounts is not { Overdue: 0, Upcoming: 2 } ||
        !report.Searchable || !report.CanExport || plants.Any(row => row.Warning || row.At != end) ||
        !plants.Select(row => row.Id).SequenceEqual(ids.Order(StringComparer.Ordinal)))
        throw new Exception("Free reminders replaced stage deadlines or changed the report order");

    var search = "#" + ids[0];
    var match = sites.Workspace(link.Screen, link.Id, token, search: search).Panel!.Rows.Single(row => row.Screen == "plant");
    if (match.Id != ids[0] || sites.Workspace(match.Screen, match.Id, token).Panel is not { Subject.Length: > 0 })
        throw new Exception("Stage deadline search lost the selected plant");
    var file = sites.ExportReport(link.Screen, link.Id, search, token).Data.Single().File!;
    var csv = System.Text.Encoding.UTF8.GetString(file.Content);
    if (!csv.Contains(ids[0]) || csv.Contains(ids[1]))
        throw new Exception("Deadline export ignored the plant filter");
}

static void CheckLocalTools(Sites sites, LocalRow site, LocalRow plant, CancellationToken token)
{
    void SetNotifications(bool manual, bool cycle)
    {
        var fields = new Dictionary<string, string>
        {
            ["manual"] = manual ? "true" : "false", ["cycle"] = cycle ? "true" : "false"
        };
        if (sites.Workspace("siteNotifications", site.Id, token, values: fields).Status != 200 ||
            sites.Workspace("siteNotifications", site.Id, token).Panel?.Fields is not { Length: 2 } saved ||
            saved.Any(field => fields[field.Key] != field.Value))
            throw new Exception("Site notification choices were not persisted");
    }

    var end = DateTimeOffset.UtcNow.AddDays(1).ToUnixTimeMilliseconds();
    if (sites.RecordStage(plant.Id, "sowing", token, end, "Check").Status != 201 ||
        sites.Stages(plant.Id, 1, token).Data.First().StageDueAt != end ||
        sites.Plants(site.Id, 1, token).Data.Single().NextReminderStage != "sowing" ||
        sites.Reminders(plant.Id, 1, token).Data.Single().ReminderStage != "sowing" ||
        sites.Agenda(null, null, 1, token).Data.Single() is not { ReminderStage: "sowing" } scheduled || scheduled.DueAt != end)
        throw new Exception("Stage deadline missing");
    SetNotifications(manual: true, cycle: false);
    if (sites.NotificationAgenda(end, token) is not { Status: 200, Data.Length: 0 } ||
        sites.Agenda(end, null, 1, token).Data.Single().Id != scheduled.Id)
        throw new Exception("Muting cycle notifications should not hide the stage deadline");
    SetNotifications(manual: false, cycle: true);
    if (sites.NotificationAgenda(end, token).Data.Single().Id != scheduled.Id)
        throw new Exception("Cycle notifications did not resume independently");
    if (sites.RecordStage(plant.Id, "growth", token).Status != 201 ||
        sites.Agenda(null, null, 1, token).Data.Length != 0 ||
        sites.Plants(site.Id, 1, token).Data.Single().Stage != "growth" ||
        !sites.Stages(plant.Id, 1, token).Data.Select(row => row.Stage).SequenceEqual(["growth", "sowing", "planned"]))
        throw new Exception("Cycle history lost");

    var due = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    var reminder = sites.AddReminder(plant.Id, "Contrôle", due, token).Data.Single();
    var date = DateTimeOffset.FromUnixTimeMilliseconds(due).LocalDateTime;
    var week = LocalValues.CalendarDays(date, false);
    var month = LocalValues.CalendarDays(date, true);
    var entry = sites.Agenda(due, due + 1, 1, token).Data.Single();
    var empty = sites.Agenda(due + 1, due + 2, 1, token, week.Starts);
    var calendar = sites.Agenda(null, null, 2, token, month.Starts);
    if (empty.Data.Length != 0 || empty.DayCounts is not { Length: 7 } daily ||
        daily.Sum() != 1 || daily[(date.Date - week.First).Days] != 1 ||
        calendar.DayCounts is not { } totals || totals.Length != month.Starts.Length - 1 ||
        totals.Sum() != 1 || totals[(date.Date - month.First).Days] != 1)
        throw new Exception("Calendar totals depend on the detail filter or page");
    if (entry.SiteName != site.Name || entry.PlantName != plant.Name || entry.Id != reminder.Id ||
        entry.Label != "Contrôle" || entry.DueAt != due || entry.PlantId != plant.Id || entry.ActivityKey != null ||
        entry.ReminderStage != null || sites.Plant(plant.Id, token).Data.Single().NextReminderStage != null ||
        sites.Reminders(plant.Id, 1, token).Data.Single().Id != reminder.Id)
        throw new Exception("Reminder not listed");
    var clock = new ReminderClock();
    bool ReadReminders(long now)
    {
        var agenda = sites.NotificationAgenda(clock.BeginRead(now), token);
        if (agenda.Status != 200) throw new Exception("Notification queue unavailable");
        return clock.ShouldNotify(agenda, now);
    }
    if (ReadReminders(due - 1000) || clock.Next != null)
        throw new Exception("A muted manual reminder armed the timer");
    SetNotifications(manual: true, cycle: true);
    if (ReadReminders(due + 500) || clock.Next != null)
        throw new Exception("Restoring a site's notifications replayed a missed reminder");
    clock.Reset();
    if (ReadReminders(due - 1000) || clock.Next != due)
        throw new Exception("Upcoming reminder was not scheduled");
    clock.BeginRead(due);
    if (clock.RetryDelay() != TimeSpan.FromSeconds(15) || !clock.ReadFailed ||
        clock.RetryDelay() != TimeSpan.FromSeconds(30) || clock.RetryDelay() != TimeSpan.FromSeconds(60) ||
        clock.RetryDelay() != null || clock.Next != due)
        throw new Exception("Read retries must stop without losing the outstanding reminder");
    if (!ReadReminders(due + 500) || ReadReminders(due + 501))
        throw new Exception("An edit overlapping the timer lost or duplicated a reminder");
    if (clock.ReadFailed || clock.RetryDelay() != TimeSpan.FromSeconds(15))
        throw new Exception("Successful recovery did not reset the retry delay");
    clock.Reset();
    if (clock.ReadFailed || ReadReminders(due + 1000) || clock.Next != null)
        throw new Exception("Re-enabling alerts replayed an old task");

    var later = due + 3600000;
    var future = new LocalRow { Id = "future", DueAt = later };
    var mixed = new LocalResult(200, [entry, future], null, false);
    if (!clock.ShouldNotify(mixed, due) || clock.Next != later)
        throw new Exception("The next timer must be ready before attempting delivery");
    var full = new LocalResult(200, Enumerable.Repeat(entry, 20).ToArray(), null, true);
    if (!clock.ShouldNotify(full, due) || clock.BeginRead(due + 15000) != due + 1)
        throw new Exception("The next page must skip all tasks already due");
    if (sites.UpdateReminder(entry.Id, "Moved", later, token).Status != 200 ||
        sites.Agenda(due, later, 1, token).Data.Length != 0 ||
        sites.Agenda(later, later + 1, 1, token).Data.Single().Id != entry.Id ||
        sites.Reminders(plant.Id, 1, token).Data.Single().Label != "Moved" ||
        ReadReminders(due + 2000) || clock.Next != later)
        throw new Exception("Reminder edit did not propagate");
    if (sites.CompleteReminder(entry.Id, token).Status != 200 ||
        ReadReminders(later) || clock.Next != null ||
        sites.UpdateReminder(entry.Id, "Closed", due, token).Status != 404 ||
        sites.Agenda(null, null, 1, token).Data.Length != 0 ||
        sites.Agenda(null, null, 1, token, month.Starts).DayCounts?.Sum() != 0 ||
        sites.CompleteReminder(entry.Id, token).Status != 404)
        throw new Exception("Reminder completion did not propagate");
    var history = sites.Agenda(null, null, 1, token, LocalValues.CalendarDays(DateTime.Today, true).Starts, history: true);
    if (history.DayCounts?.Sum() is not > 0 ||
        !history.Data.Any(row => row.Label == "Moved" && row.ActivityKey == "agendaCompleted" &&
            row.SiteName == site.Name && row.PlantId == plant.Id && row.DueAt < later) ||
        history.Data.Any(row => string.IsNullOrEmpty(row.ActivityKey)))
        throw new Exception("History must list the completed reminder at its actual completion time");

    var comma = new System.Globalization.NumberFormatInfo { NumberDecimalSeparator = "," };
    if (!LocalValues.TryQuantity("1,25", 2, out var units, comma) || units != 125 ||
        LocalValues.TryQuantity("0,001", 2, out _, comma) || LocalValues.TryQuantity("1,0", 0, out _, comma) ||
        LocalValues.TryQuantity("1.234", 2, out _, comma) || LocalValues.TryQuantity("-3", 0, out _, comma) ||
        LocalValues.TryQuantity("9223372036854775808", 0, out _, comma))
        throw new Exception("Invalid stock precision");
    var item = sites.CreateItem("Terre", "kg", 2, token).Data.Single();
    if (sites.MoveStock(item.Id, units, token).Status != 201 ||
        sites.MoveStock(item.Id, -126, token).Error != "insufficientStock" ||
        sites.Item(item.Id, token).Data.Single().Balance != 125 ||
        sites.MoveStock(item.Id, -25, token).Status != 201 ||
        sites.Items(1, token).Data.Single().Balance != 100 ||
        !sites.Movements(item.Id, 1, token).Data.Select(row => row.Delta).SequenceEqual([-25L, 125L]))
        throw new Exception("Inconsistent stock ledger");

    if (LocalValues.StockCaption("A · B · 0.125 kg") != ("A · B", "0.125 kg") ||
        LocalValues.StockCaption("3 pcs") != ("", "3 pcs"))
        throw new Exception("Stock captions must preserve separators inside references");
    var historyRows = sites.Workspace("stockMovements", item.Id, token).Panel?.Rows;
    if (historyRows is not [
        { Label: "stockOut", Name: "0.25 kg", At: not null, Detail: "1.25 kg → 1.00 kg" },
        { Label: "stockIn", Name: "1.25 kg", At: not null, Detail: "0.00 kg → 1.25 kg" }])
        throw new Exception("Movement history lost the signed direction or running balance");
    CheckStockLocations(sites, item.Id, token);
    CheckLocalDates();
    Console.WriteLine("Cycle, agenda, reminder completion, decimal stock ledger and storage transfers passed");
}

static void CheckWateringDefaults(Sites sites, string siteId, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel
        ?? throw new Exception($"Missing watering workspace {screen}");
    void Save(string screen, string id, params (string Key, string Value)[] edits)
    {
        var fields = Open(screen, id).Fields.ToDictionary(field => field.Key, field => field.Value);
        foreach (var (key, value) in edits) fields[key] = value;
        if (sites.Workspace(screen, id, token, values: fields) is not { Status: 200, Error: null })
            throw new Exception($"Could not configure {screen}");
    }

    var plant = sites.CreatePlant(siteId, "Rose", "Iris", token).Data.Single();
    var product = sites.CreateItem("Blend", "ml", 3, token).Data.Single();
    sites.MoveStock(product.Id, 5000, token);
    Save("item", product.Id, ("kind", "stockFertilizer"));
    Save("rule", "growth", ("waterLiters", "1.5"));
    var link = Open("rule", "growth").Rows.Single(row => row.Screen == "wateringProducts");
    var create = Open(link.Screen, link.Id).Rows.Single(row => row.Screen == "newWateringProduct");
    Save(create.Screen, create.Id, ("product", product.Id), ("dose", "0.25"));
    sites.RecordStage(plant.Id, "growth", token);

    const string fertilizer = "wateringWithFertilizer";
    var entries = sites.Entries(plant.Id, 1, token);
    var drafts = new JournalDrafts();
    drafts.LoadDefaults(entries);
    var preset = drafts.Open(fertilizer);
    if (drafts.Open("wateringPlain") is not { Detail: "1.5", Supplies.Length: 0 } ||
        drafts.Open("maintenance") is not { Detail.Length: 0, Supplies.Length: 0 } ||
        preset.Detail != "1.5" || preset.Supplies is not [{ Quantity: "0.25", PerLiter: true }] ||
        preset.Supplies[0].Item.Id != product.Id || drafts.Warning(fertilizer).Length != 0)
        throw new Exception("Journal did not isolate the watering presets by mode");

    drafts.Store(fertilizer, new("", []));
    drafts.Store("wateringPlain", new("2,25", []));
    drafts.LoadDefaults(entries);
    if (drafts.Open(fertilizer) is not { Detail.Length: 0, Supplies.Length: 0 } || drafts.Open("wateringPlain").Detail != "2,25")
        throw new Exception("A refresh overwrote manually cleared or edited defaults");
    var batch = sites.Workspace(fertilizer, siteId, token, plantIds: [plant.Id]).Panel!;
    if (batch.Fields.Single(field => field.Key == "detail").Value != "1.5" ||
        !batch.Fields.Any(field => field.Key == "dose:" + product.Id &&
            field.Subject.Contains("Blend") && field.Value == "0.25"))
        throw new Exception("Batch watering lost its volume, dose or product label");

    sites.MoveStock(product.Id, -5000, token);
    drafts.LoadDefaults(sites.Entries(plant.Id, 1, token));
    if (drafts.Warning(fertilizer).Length == 0 || drafts.Warning("wateringPlain").Length != 0 ||
        drafts.Warning("maintenance").Length != 0 || drafts.Open(fertilizer).Supplies.Length != 0)
        throw new Exception("Missing stock should affect only fertilized watering");
    sites.MoveStock(product.Id, 5000, token);
    Save("rule", "flowering", ("days", "10"), ("reminder", "Review"), ("flushDays", "10"), ("waterLiters", "2"));
    var schedule = Open("rule", "flowering").Rows.Single(row => row.Screen == "wateringProducts");
    var addPeriod = Open(schedule.Screen, schedule.Id).Rows.Single(row => row.Screen == "newFertilizerPeriod");
    var periodFields = Open(addPeriod.Screen, addPeriod.Id).Fields;
    var start = periodFields.Single(field => field.Key == "start");
    var unit = periodFields.Single(field => field.Key == "unit");
    if (unit.Kind != "choice" || !start.UsesDigits() ||
        !LocalValues.TryWorkspaceNumber(" 0 ", out var zero, start.UsesDigits()) || zero != "0" ||
        LocalValues.TryWorkspaceNumber("-1", out _, start.UsesDigits()) ||
        LocalValues.TryWorkspaceNumber("0,5", out _, start.UsesDigits()) ||
        periodFields.Single(field => field.Key == "end").Required)
        throw new Exception("Fertilizer periods require a nonnegative start and an optional end");
    Save(addPeriod.Screen, addPeriod.Id, ("name", "First"), ("unit", unit.Options.First().Value), ("start", zero));
    var period = Open(schedule.Screen, schedule.Id).Rows.Single(row => row.Screen == "fertilizerPeriod");
    var addDose = Open(period.Screen, period.Id).Rows.Single(row => row.Screen == "newWateringProduct");
    Save(addDose.Screen, addDose.Id, ("product", product.Id), ("dose", "0.5"));
    var editPeriod = Open(period.Screen, period.Id);
    if (!editPeriod.Fields.Any(field => field.Key == "remove" && field.Kind == "toggle") ||
        !editPeriod.Rows.Any(row => row.Screen == "wateringProduct"))
        throw new Exception("The period editor did not retain its product");

    sites.RecordStage(plant.Id, "flowering", token);
    var flowering = sites.Plant(plant.Id, token).Data.Single();
    var flush = sites.Entries(plant.Id, 1, token);
    var allowed = LocalValues.SharedCare(flowering.CareActions, flush.CareActions);
    var journal = new JournalDrafts();
    journal.LoadDefaults(flush);
    if (!allowed.Contains("wateringPlain") || allowed.Contains(fertilizer) ||
        flush.WateringPreferred != "wateringPlain" || flush.WateringHint.Length != 0 ||
        journal.Open("wateringPlain") is not { Detail: "2", Supplies.Length: 0 } ||
        journal.Warning("wateringPlain") != "wateringFlush" || journal.Warning("localNote") != "" ||
        journal.Warning("maintenance") != "")
        throw new Exception("Flush should offer plain water and explain it only on the watering form");

    var strain = flowering.StrainId ?? throw new Exception("Missing plant strain for flush override");
    var rule = Open("strainPlan", strain).Rows.Single(row => row.Label == "flowering");
    Save(rule.Screen, rule.Id, ("flushDays", "1"));
    sites.RecordStage(plant.Id, "growth", token);
    sites.RecordStage(plant.Id, "flowering", token);
    var firstDay = sites.Entries(plant.Id, 1, token);
    journal.LoadDefaults(firstDay);
    if (firstDay.CareActions?.Contains(fertilizer) != true || journal.Warning("wateringPlain") != "" ||
        journal.Open(fertilizer).Supplies is not [{ Quantity: "0.5", PerLiter: true }])
        throw new Exception("A strain override should allow the first period dose before flush");
    Console.WriteLine("Watering defaults, drafts, stock warning, batch labels, periods and flush overrides passed");
    CheckWateringPreference(sites, siteId, plant.Id, firstDay, token);
}

static void CheckWateringPreference(Sites sites, string siteId, string plantId, LocalResult initial, CancellationToken token)
{
    const string plain = "wateringPlain", fertilizer = "wateringWithFertilizer";
    if (initial.WateringPreferred != "" || initial.WateringHint != "" ||
        LocalValues.JournalActions(initial.CareActions, initial) is not ["localNote", plain, fertilizer, ..])
        throw new Exception("A new journal should start with notes and no watering suggestion");

    var care = new { requestId = Guid.NewGuid().ToString(), kind = plain, title = "Water", detail = "1" };
    if (sites.AddEntry(plantId, "", null, token, care).Status != 201)
        throw new Exception("Could not save watering history for alternation");
    var plant = sites.Plants(siteId, 1, token).Data.Single(row => row.Id == plantId);
    var entries = sites.Entries(plantId, 1, token);
    var drafts = new JournalDrafts();
    drafts.Store(plain, new("2", []));
    drafts.LoadDefaults(entries);
    if (entries.WateringPreferred != fertilizer || plant.WateringHint != "wateringNextFertilizer" ||
        drafts.Hint("localNote") != plant.WateringHint || drafts.Hint(plain) != plant.WateringHint ||
        drafts.Hint("maintenance") != "" || drafts.Open(plain).Detail != "2" ||
        LocalValues.JournalActions(plant.CareActions, entries) is not ["localNote", fertilizer, plain, ..] ||
        LocalValues.JournalActions([plain], entries) is not ["localNote", plain])
        throw new Exception("Alternation must agree across the list and journal without changing drafts or access");

    foreach (var (mode, preferred) in new[] { ("water", plain), ("fertilizer", fertilizer) })
    {
        if (sites.Workspace("wateringSettings", "", token, values: new() { ["mode"] = mode }).Status != 200)
            throw new Exception("Could not change the default watering mode");
        var fixedMode = sites.Entries(plantId, 1, token);
        if (fixedMode.WateringPreferred != preferred || fixedMode.WateringHint != "" ||
            sites.Plant(plantId, token).Data.Single().WateringHint != "" ||
            LocalValues.JournalActions(plant.CareActions, fixedMode)[1] != preferred)
            throw new Exception("Fixed watering should reorder the choices without an alternation hint");
    }
    Console.WriteLine("Watering preference, authorized actions and journal/card hints passed");
}

static void CheckRepotting(Sites sites, string siteId, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel
        ?? throw new Exception($"Missing repotting workspace {screen}");
    Dictionary<string, string> Fields(string screen, string id) =>
        Open(screen, id).Fields.ToDictionary(field => field.Key, field => field.Value);
    string Supply(string name, string kind, string unit, int decimals, long quantity)
    {
        var item = sites.CreateItem(name, unit, decimals, token).Data.Single();
        var values = Fields("item", item.Id);
        values["kind"] = kind;
        if (sites.Workspace("item", item.Id, token, values: values).Status != 200)
            throw new Exception($"Could not set the type of {name}");
        sites.MoveStock(item.Id, quantity, token);
        return item.Id;
    }
    long Balance(string id) => sites.Item(id, token).Data.Single().Balance;

    var pot = Supply("Small pot", "stockPot", "pcs", 0, 1);
    var larger = Supply("Large pot", "stockPot", "pcs", 0, 2);
    var soil = Supply("Mix", "stockSoil", "L", 2, 500);
    if (sites.Workspace("potCapacity", pot, token, values: new() { ["liters"] = "1" }).Status != 200)
        throw new Exception("Could not save the initial pot capacity");
    var capacity = Open("item", larger).Rows.Single(row => row.Screen == "potCapacity");
    if (sites.Workspace(capacity.Screen, capacity.Id, token, values: new() { ["liters"] = "3.5" }).Status != 200 ||
        Fields(capacity.Screen, capacity.Id)["liters"] != "3.5")
        throw new Exception("Could not save the pot capacity");

    var plant = sites.CreatePlant(siteId, "Rose", "Lily", token).Data.Single();
    sites.RecordStage(plant.Id, "growth", token);
    var direct = Open("plant", plant.Id).Rows.Single(row => row.Screen == "repot");
    var first = Fields(direct.Screen, direct.Id);
    first["caption"] = "Repot";
    first["stage"] = "";
    first["pot"] = pot;
    first["soil"] = soil;
    first["quantity"] = "1.25";
    if (sites.Workspace(direct.Screen, direct.Id, token, values: first).Status != 200 ||
        sites.Plant(plant.Id, token).Data.Single().Stage != "growth" || Balance(pot) != 0 || Balance(soil) != 375)
        throw new Exception("Repotting from the plant should keep its stage and consume the selected stock");

    var cycle = Open("lifecycle", plant.Id).Rows.Single(row => row.Screen == "repot");
    var second = Fields(cycle.Screen, cycle.Id);
    second["caption"] = "Change pot";
    second["stage"] = "flowering";
    second["pot"] = larger;
    second["previous"] = "return";
    if (sites.Workspace(cycle.Screen, cycle.Id, token, values: second).Status != 200 ||
        sites.Plant(plant.Id, token).Data.Single().Stage != "flowering" || Balance(pot) != 1 || Balance(larger) != 1)
        throw new Exception("Repotting from the cycle should change stage and return the previous pot");
    if (sites.Workspace(cycle.Screen, cycle.Id, token, values: second).Status == 200 ||
        Balance(pot) != 1 || Balance(larger) != 1 || Balance(soil) != 375)
        throw new Exception("A stale repotting form changed the inventory twice");
    Console.WriteLine("Pot capacity, repotting from plant and cycle, stock movements and stale form rejection passed");
}

static void CheckCustomStage(Sites sites, string siteId, string plantId, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel
        ?? throw new Exception($"Missing stage workspace {screen}");
    const string name = "Éclosion";
    var create = Open("rules", "").Rows.Single(row => row.Screen == "newStage");
    var fields = Open(create.Screen, create.Id).Fields;
    var values = fields.ToDictionary(field => field.Key, field => field.Value);
    var icons = fields.Single(field => field.Key == "icon");
    var icon = icons.Options.First(option => option.Icon.Length > 0 && option.Value != icons.Value);
    if (!fields.Any(field => field.Key == "flushDays" && !field.Required && field.UsesDigits()) ||
        values["watering"] != "false" || values["maintenance"] != "false" ||
        Open("rule", "planned").Fields.Any(field => field.Key is "watering" or "maintenance"))
        throw new Exception("Unexpected care options on a new or planned stage");
    values["icon"] = icon.Value;
    values["name"] = name;
    values["after"] = "growth";
    values["days"] = "3";
    values["reminder"] = "Check";
    values["next"] = "flowering";
    if (sites.Workspace(create.Screen, create.Id, token, values: values) is not { Status: 200, Error: null })
        throw new Exception("Could not create a custom stage");
    var options = sites.Plants(siteId, 1, token).StageOptions ?? throw new Exception("Missing plant batch stages");
    var index = Array.FindIndex(options, option => option.Name == name);
    if (index < 1 || options[index - 1].Value != "growth" || options.ElementAtOrDefault(index + 1)?.Value != "flowering")
        throw new Exception("Custom stage was not inserted after growth");
    var id = options[index].Value;
    var rule = Open("rule", id);
    var labels = new Dictionary<string, string> { [name] = "Do not translate this name", [icon.Label] = "Symbol" };
    if (rule.StageNames?.GetValueOrDefault(id) != name || rule.StageIcons?.GetValueOrDefault(id) != icon.Icon ||
        options[index].Caption(labels) != $"{icon.Icon} {name}" || icon.Caption(labels) != $"{icon.Icon} Symbol" ||
        !Open("lifecycle", plantId).Fields.Single(field => field.Key == "stage").Options.Contains(options[index]))
        throw new Exception("Stage settings and pickers lost the symbol, translated option or literal custom name");

    var due = DateTimeOffset.UtcNow.AddDays(1).ToUnixTimeMilliseconds();
    if (sites.ChangeStages(siteId, [plantId], id, token, due, "Check").Status != 200)
        throw new Exception("Batch transition to a custom stage failed");
    if (sites.Entries(plantId, 1, token).CareActions is not { Length: 0 })
        throw new Exception("A new custom stage unexpectedly allows care");
    const string renamed = "Acclimatation";
    var edit = rule.Fields.ToDictionary(field => field.Key, field => field.Value);
    edit["name"] = renamed;
    edit["maintenance"] = "true";
    if (sites.Workspace("rule", id, token, values: edit) is not { Status: 200, Error: null })
        throw new Exception("Could not rename a custom stage");
    var plant = sites.Plant(plantId, token);
    var history = sites.Stages(plantId, 1, token);
    var allowed = LocalValues.SharedCare(plant.Data.Single().CareActions, sites.Entries(plantId, 1, token).CareActions);
    if (!allowed.SequenceEqual(["maintenance"]) || plant.Data.Single().StageIcon != icon.Icon ||
        history.Data.First().StageIcon != icon.Icon)
        throw new Exception("Stage edit lost the symbol or incorrectly enabled watering");
    if (plant.StageOptions?.Single(option => option.Value == id).Name != renamed ||
        history.StageOptions?.Single(option => option.Value == id).Name != renamed ||
        plant.Data.Single() is not { StageName: renamed, NextReminderStageName: renamed } ||
        history.Data.First() is not { StageName: renamed } ||
        sites.Reminders(plantId, 1, token).Data.Single().ReminderStageName != renamed ||
        sites.Agenda(null, null, 1, token).Data.Single(row => row.PlantId == plantId).ReminderStageName != renamed)
        throw new Exception("Renaming a stage lost its identity or left stale labels on a plant, its history or reminders");
    var overview = Open("overview", siteId);
    var link = overview.Rows.Single(row => row.Screen == "stageReport");
    var report = Open(link.Screen, link.Id);
    if (link.StageDistribution?.Single().Stage != id || overview.StageNames?.GetValueOrDefault(id) != renamed ||
        report.Rows.Single(row => row.Label == id).ActivePlantShare?.Active != 1 || report.StageIcons?.GetValueOrDefault(id) != icon.Icon)
        throw new Exception("The stage breakdown lost its custom stage, label or icon");
    Console.WriteLine("Custom stage order, selection, rename, overview and reminder labels passed");
}

static string CheckHarvestWeight(Sites sites, string siteId, CancellationToken token)
{
    var id = sites.CreatePlant(siteId, "Rose", "Jade", token).Data.Single().Id;
    if (sites.RecordStage(id, "curing", token).Status != 201 ||
        sites.RecordStage(id, "maturation", token).Status != 422 ||
        sites.Plant(id, token).Data.Single().Stage != "curing")
        throw new Exception("Maturation without a weight should keep the plant in curing");
    var cycle = sites.Workspace("lifecycle", id, token).Panel!;
    if (cycle.Fields.Single(field => field.Key == "harvestWeightGrams") is not { Kind: "number" } weight ||
        weight.UsesDigits())
        throw new Exception("The cycle must allow fractional grams");
    if (sites.RecordStage(id, "maturation", token, harvestWeightGrams: "125,5").Status != 201 ||
        sites.RecordStage(id, "archived", token).Status != 201 ||
        sites.Stages(id, 1, token).Data.Single(row => row.Stage == "maturation").HarvestWeightGrams != "125.50")
        throw new Exception("The cycle lost the recorded harvest weight after archival");
    WorkspacePanel Open(WorkspaceRow row) => sites.Workspace(row.Screen, row.Id, token).Panel!;
    var overview = sites.Workspace("overview", siteId, token).Panel!;
    var periods = overview.Rows.Single(row => row.Screen == "harvestPeriods");
    var report = Open(Open(periods).Rows.Single(row => row.Label == "stockAllTime"));
    var strain = report.Rows.Single(row => row.Screen == "harvestPlants");
    var weighed = Open(strain).Rows.Single(row => row.Screen == "plant");
    var labels = new Dictionary<string, string> { ["harvestedPlant"] = "plante pesée", ["harvestedPlants"] = "plantes pesées" };
    var comma = new System.Globalization.NumberFormatInfo { NumberDecimalSeparator = "," };
    if (periods.HarvestCount != 1 || report.Rows.Single(row => row.Label == "harvestTotal").Detail != "125.50" ||
        strain.Name != "Rose" || strain.LocalizedDetail(labels, comma) != "125,50 g · 1 plante pesée" ||
        weighed.Id != id || weighed.LocalizedDetail(labels, comma) != "125,50")
        throw new Exception("Harvest totals or plant detail lost the archived plant or its localized weight");
    Console.WriteLine("Required harvest weight, stage history and localized site and strain totals passed");
    return id;
}

static void CheckStagePaths(Sites sites, string plantId, CancellationToken token)
{
    WorkspacePanel Open(WorkspaceRow row) => sites.Workspace(row.Screen, row.Id, token).Panel
        ?? throw new Exception($"Missing stage workspace {row.Screen}");
    WorkspaceRow Link(WorkspacePanel panel, string screen) => panel.Rows.Single(row => row.Screen == screen);
    void Save(WorkspaceRow row, Dictionary<string, string> fields)
    {
        if (sites.Workspace(row.Screen, row.Id, token, values: fields) is not { Status: 200, Error: null })
            throw new Exception($"Could not submit {row.Screen}");
    }

    var home = sites.Workspace("home", "", token).Panel!;
    var rules = Open(Link(home, "rules"));
    var growth = Open(rules.Rows.Single(row => row.Screen == "rule" && row.Id == "growth"));
    var paths = Link(growth, "stagePaths");
    var create = Link(Open(paths), "newStagePath");
    const string name = "Start flowering";
    Save(create, new() { ["name"] = name, ["target"] = "flowering", ["order"] = "1", ["requiresHarvestWeight"] = "false" });
    var cycle = sites.Workspace("lifecycle", plantId, token).Panel!;
    var action = cycle.Rows.Single(row => row.Screen == "applyStagePath" && row.Name == name);
    if (action.Badge != "flowering" || Open(action) is not { Action: "applyStagePath", Fields.Length: 0 } ||
        sites.Plant(plantId, token).Data.Single().Stage != "growth")
        throw new Exception("Cycle preview changed the plant or lost the target");
    Save(action, []);
    var edit = Open(paths).Rows.Single(row => row.Screen == "stagePath" && row.Name == name);
    var delete = Link(Open(edit), "deleteStagePath");
    if (Open(delete).Fields.Length != 0) throw new Exception("Unexpected stage path confirmation fields");
    Save(delete, []);
    if (Open(paths).Rows.Any(row => row.Screen == "stagePath" && row.Id == edit.Id) ||
        sites.Plant(plantId, token).Data.Single().Stage != "flowering" ||
        sites.Stages(plantId, 1, token).Data.First() is not { Stage: "flowering", ActionName: name })
        throw new Exception("Deleting a stage action must preserve the plant history");
    Console.WriteLine("Stage path creation, confirmation, deletion and action history passed");
}

static void CheckStockLocations(Sites sites, string itemId, CancellationToken token)
{
    WorkspacePanel Open(string screen, string id) => sites.Workspace(screen, id, token).Panel
        ?? throw new Exception($"Missing stock workspace {screen}");
    if (sites.Workspace("newPlace", "", token, values: new() { ["name"] = "Shelf" }).Status != 200)
        throw new Exception("Could not create a stock location");
    var placeId = Open("places", "").Rows.Single(row => row.Screen == "place" && row.Name == "Shelf").Id;
    var move = Open("stockPlaces", itemId).Rows.Single(row => row.Screen == "stockMove");
    var form = Open(move.Screen, move.Id);
    if (form.Action != "transferStock" ||
        !form.Fields.Single(field => field.Key == "source").Options.Any(option => option.Value == "@base") ||
        !form.Fields.Single(field => field.Key == "target").Options.Any(option => option.Value == placeId) ||
        !LocalValues.TryWorkspaceNumber("0,25", out var quantity))
        throw new Exception("Stock transfer lost its source, destination or quantity");

    var values = new Dictionary<string, string> { ["source"] = "@base", ["target"] = placeId, ["quantity"] = quantity };
    if (sites.Workspace(move.Screen, move.Id, token, values: values) is not { Status: 200, Error: null })
        throw new Exception("Stock transfer failed");
    values["quantity"] = "0.76";
    if (sites.Workspace(move.Screen, move.Id, token, values: values).Error != "insufficientStock")
        throw new Exception("The source limit must be the remaining 0.75 kg, not the total balance");
    var locations = Open("stockPlaces", itemId);
    var history = locations.Rows.Single(row => row.Screen == "stockTransfers");
    var shelf = locations.Rows.Single(row => row.Screen == "stockAt" && row.Name == "Shelf");
    var movement = Open(shelf.Screen, shelf.Id);
    var transfer = movement.Rows.Single(row => row.Screen == "stockMove");
    if (movement.Fields.Single(field => field.Key == "location").Value != placeId ||
        Open(transfer.Screen, transfer.Id).Fields.Single(field => field.Key == "source").Value != placeId ||
        Open(history.Screen, history.Id).Rows.Count(row => row.At != null) != 1 ||
        sites.Item(itemId, token).Data.Single().Balance != 100)
        throw new Exception("The transfer was not recorded or changed the total balance");

    if (sites.Items(1, token, lowOnly: true).Data.Length != 0)
        throw new Exception("Items without a threshold cannot be low stock");
    var settings = new Dictionary<string, string> { ["kind"] = "stockSoil", ["location"] = placeId, ["minimum"] = "1" };
    if (sites.Workspace("item", itemId, token, values: settings).Status != 200 ||
        sites.Items(1, token, "shelf", lowOnly: true).Data is not
            [{ Balance: 100, Kind: "stockSoil", Place: "Shelf", Minimum: 100, LowStock: true }] ||
        sites.Items(1, token, "unrelated", lowOnly: true).Data.Length != 0 ||
        sites.Item(itemId, token).Data.Single() is not { Kind: "stockSoil", Place: "Shelf", LowStock: true })
        throw new Exception("Threshold equality and preferred location must match in list and detail");
    if (sites.MoveStock(itemId, 1, token).Status != 201 || sites.Items(1, token, lowOnly: true).Data.Length != 0 ||
        sites.Items(1, token, "terre").Data.Single() is not { Balance: 101, LowStock: false })
        throw new Exception("Replenishment did not refresh the low stock filter");
    if (sites.MoveStock(itemId, -1, token).Status != 201 ||
        sites.Items(1, token, lowOnly: true).Data.Single().Id != itemId)
        throw new Exception("The item should return to low stock when its balance reaches the threshold");
}

// The engine returns canonical paths. The temporary root may include links such as /var on macOS.
static string ResolvedDirectory(DirectoryInfo directory)
{
    if (directory.Parent is not { } parent) return directory.FullName;
    var current = new DirectoryInfo(Path.Combine(ResolvedDirectory(parent), directory.Name));
    return current.ResolveLinkTarget(returnFinalTarget: true)?.FullName ?? current.FullName;
}

static void CheckLocalDates()
{
    var zone = TimeZoneInfo.FindSystemTimeZoneById(OperatingSystem.IsWindows() ? "Romance Standard Time" : "Europe/Paris");
    var spring = new DateTimeOffset(2026, 3, 29, 0, 0, 0, TimeSpan.FromHours(1));
    var autumn = new DateTimeOffset(2026, 10, 25, 0, 0, 0, TimeSpan.FromHours(2));
    var march = LocalValues.DayRange(spring, zone);
    var october = LocalValues.DayRange(autumn, zone);
    if (march.Until - march.From != 23 * 3600000L || october.Until - october.From != 25 * 3600000L ||
        LocalValues.TryDueTime(spring.Date, TimeSpan.FromHours(2.5), out _, zone) ||
        LocalValues.TryDueTime(autumn.Date, TimeSpan.FromHours(2.5), out _, zone) ||
        !LocalValues.TryDueTime(spring.Date, TimeSpan.FromHours(5), out var stamp, zone) ||
        stamp != spring.AddHours(4).ToUnixTimeMilliseconds())
        throw new Exception("Local reminder date crossed a DST boundary incorrectly");

    if (LocalValues.DaysLate(spring, spring.AddMilliseconds(-1), zone) != null ||
        LocalValues.DaysLate(spring, spring, zone) != 0 ||
        LocalValues.DaysLate(spring, spring.AddHours(23), zone) != 1 ||
        LocalValues.DaysLate(autumn, autumn.AddHours(24), zone) != 0)
        throw new Exception("Days late must count local dates across clock changes");

    var week = LocalValues.CalendarDays(spring.Date, false, zone);
    var month = LocalValues.CalendarDays(spring.Date, true, zone);
    if (week.First.DayOfWeek != DayOfWeek.Monday || week.Starts.Length != 8 ||
        week.Starts[^2] != march.From || week.Starts[^1] != march.Until ||
        month.Starts.Length != 43 || month.First != new DateTime(2026, 2, 23) ||
        LocalValues.CalendarDays(new DateTime(2027, 2, 1), true, zone).Starts.Length != 29 ||
        LocalValues.CalendarDays(autumn.Date, false, zone).Starts[^1] != october.Until)
        throw new Exception("The agenda must cover whole local weeks across clock changes");

    var dailyWeek = LocalValues.ActivityDays("site:7", spring.Date, zone);
    var dailyMonth = LocalValues.ActivityDays("site:30", autumn.Date, zone);
    if (dailyWeek.FirstDay != "2026-03-23" || !dailyWeek.Starts.SequenceEqual(week.Starts) ||
        dailyMonth.FirstDay != "2026-09-26" || dailyMonth.Starts.Length != 31 ||
        dailyMonth.Starts[^2] != october.From || dailyMonth.Starts[^1] != october.Until)
        throw new Exception("Activity periods must include today and end at the next local midnight");

    var endOfOverlap = autumn.AddHours(4);
    if (LocalValues.SuggestedTime(spring.AddMinutes(90), zone) != spring.AddMinutes(150) ||
        LocalValues.SuggestedTime(autumn.AddMinutes(90), zone) != endOfOverlap ||
        LocalValues.SuggestedTime(autumn.AddMinutes(150), zone) != endOfOverlap ||
        LocalValues.SuggestedTime(spring.AddMinutes(-45).AddSeconds(12), zone) != spring.AddMinutes(15))
        throw new Exception("Invalid default reminder time");

    var havana = TimeZoneInfo.FindSystemTimeZoneById(OperatingSystem.IsWindows() ? "Cuba Standard Time" : "America/Havana");
    var repeated = new DateTimeOffset(2024, 11, 3, 0, 0, 0, TimeSpan.FromHours(-4));
    var november = LocalValues.DayRange(repeated, havana);
    if (november.From != repeated.ToUnixTimeMilliseconds() || november.Until != repeated.AddHours(25).ToUnixTimeMilliseconds() ||
        LocalValues.DayRange(repeated.AddDays(-1), havana).Until != november.From ||
        LocalValues.TryDueTime(repeated.Date, TimeSpan.FromMinutes(30), out _, havana))
        throw new Exception("The first midnight must belong to the day with two midnights");
    var skipped = new DateTimeOffset(2024, 3, 10, 1, 0, 0, TimeSpan.FromHours(-4));
    var marchHavana = LocalValues.DayRange(skipped, havana);
    if (marchHavana.From != skipped.ToUnixTimeMilliseconds() || marchHavana.Until != skipped.AddHours(23).ToUnixTimeMilliseconds())
        throw new Exception("The day with no midnight must begin at its first valid instant");
}
