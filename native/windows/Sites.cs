using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;

namespace Canabicultarr.Prototype;

internal sealed class LocalRow
{
    public required string Id { get; init; }
    public string? Operation { get; init; }
    public string? ParentId { get; init; }
    public string? MimeType { get; init; }
    public long ByteCount { get; init; }
    public string? Title { get; init; }
    public string? Description { get; init; }
    public long MetadataVersion { get; init; }
    public string? Name { get; init; }
    public string? Strain { get; init; }
    public string? StrainId { get; init; }
    public long Version { get; init; }
    public StrainTraits? Traits { get; init; }
    public string? Stage { get; init; }
    public string? StageName { get; init; }
    public string? StageIcon { get; init; }
    public string[]? CareActions { get; init; }
    public string WateringHint { get; init; } = "";
    public string? ActionName { get; init; }
    public string? HarvestWeightGrams { get; init; }
    public string? Room { get; init; }
    public string? Zone { get; init; }
    public long? LocationTotal { get; init; }
    public long? SownAt { get; init; }
    public long? CuttingTakenAt { get; init; }
    public long? StageStartedAt { get; init; }
    public bool StageIndefinite { get; init; }
    public bool SameReminderAsStage { get; init; }
    public string? NextReminder { get; init; }
    public string? NextReminderStage { get; init; }
    public string? NextReminderStageName { get; init; }
    public long? NextDueAt { get; init; }
    public ReadingSuggestion? ReadingSuggestion { get; init; }
    public long StartedAt { get; init; }
    public long? StageDueAt { get; init; }
    public long? LastWatering { get; init; }
    public string? CurrentPot { get; init; }
    public bool CanManagePot { get; init; }
    public string? CoverPath { get; init; }
    public string? Note { get; init; }
    public string JournalTitleKey { get; init; } = "plantEvent_commented";
    public string JournalIcon { get; init; } = "journal";
    public string? JournalText { get; init; }
    public long AttachmentCount { get; init; }
    public bool Corrected { get; init; }
    public long OccurredAt { get; init; }
    public string? DocumentId { get; init; }
    public FileCopy? File { get; init; }
    public string? PhotoPath { get; init; }
    public string? Path { get; init; }
    public string? Label { get; init; }
    public string? ActivityKey { get; init; }
    public string? PlantId { get; init; }
    public string? PlantName { get; init; }
    public string? SiteName { get; init; }
    public long DueAt { get; init; }
    public string? ReminderStage { get; init; }
    public string? ReminderStageName { get; init; }
    public string? Unit { get; init; }
    public int Decimals { get; init; }
    public long Balance { get; init; }
    public string? Kind { get; init; }
    public long? Minimum { get; init; }
    public string? Place { get; init; }
    public bool LowStock => Minimum is long minimum && Balance <= minimum;
    public long Delta { get; init; }
    public long CreatedAt { get; init; }
}

internal sealed record ReadingSuggestion(string Action, string ChannelId, string Channel, string Value,
    string Threshold, string Direction, long MeasuredAt);
internal sealed record StrainTraits(
    string? Classification = null, string? SeedType = null, bool IsTriploid = false, bool IsF1 = false,
    string? Thc = null, string? Cbd = null, string? TheoreticalYield = null, string? Lineage = null,
    string? Aroma = null, string? ReportedEffects = null, string? Notes = null, string? SourceUrl = null);

internal sealed record PlantCounts(long Total, long Active, long Planned, long Due, long Maturation, long Archived);
internal sealed record PlantLocation(string? Room, string? Zone);
internal sealed record BackupSchedule(int Days, long[] Archives, bool Due);

internal sealed record BackupTotals
{
    public required long Sites { get; init; }
    public required long Plants { get; init; }
    public required long Documents { get; init; }
}
internal sealed record DeadlineCounts(long Overdue, long Upcoming);
internal sealed record StrainShare(long Active, long Total);
internal sealed record StockComparison(string Balance, double WithdrawnBar, double BalanceBar);
internal sealed record StockSnapshot(LocalRow Item, long MovementCount);
internal sealed record StageSlice(string Stage, long Count);
internal sealed record ActivityDay(string Day, long Waterings, long Maintenance, long Transitions, long Peak)
{
    internal string LocalizedDay => DateOnly.TryParseExact(Day, "yyyy-MM-dd", CultureInfo.InvariantCulture,
        DateTimeStyles.None, out var date) ? date.ToString("ddd d MMM yyyy", CultureInfo.CurrentCulture) : Day;
}

internal sealed record LocalResult(int Status, LocalRow[] Data, string? Error, bool HasNext,
    StockChoice[]? CareItems = null, bool MoreCareItems = false, PlantCounts? PlantCounts = null,
    long[]? DayCounts = null, WorkspacePanel? Panel = null, LocalRow[]? FolderPath = null,
    WorkspaceOption[]? StageOptions = null, string[]? CareActions = null,
    string WaterLiters = "", WateringProduct[]? WateringProducts = null, string WateringWarning = "",
    string WateringPreferred = "", string WateringHint = "", OverviewPdf? OverviewPdf = null,
    StockSnapshot? StockSnapshot = null, long? StrainCount = null);

internal sealed record WateringProduct(string ItemId, string Quantity, bool PerLiter);

internal sealed record ImageMarker(int X, int Y, int Radius, int Rgb);
internal sealed record ImageAssessment(double Level, string Issue, int Clear, int Milky, int Amber, int Unknown,
    string Stage, string Quality, ImageMarker[] Heads);

internal sealed record WorkspacePanel(string Title, string Subject, WorkspaceRow[] Rows, WorkspaceField[] Fields,
    string Action, bool Searchable, bool CanExport, Dictionary<string, string>? StageNames = null,
    Dictionary<string, string>? StageIcons = null, string? WebPath = null, string? ReportAsOf = null);
internal sealed record WorkspaceCard(string[] Traits, string? Strain = null, string? Location = null,
    string? StageName = null, long? Since = null, long? Due = null, int? Day = null,
    bool? WateringDue = null, long? LastWatering = null, int? PlantCount = null, int? RoomCount = null,
    int? ZoneCount = null, string? SeedStock = null, string? Yield = null, string? Thc = null, string? Cbd = null);
internal sealed record WorkspaceRow(string Label, string Name, string Detail, long? At, string Badge,
    string Screen, string Id, bool Warning, long? HarvestCount = null, PlantCounts? LocationCounts = null,
    DeadlineCounts? DeadlineCounts = null, long? ActiveStrainCount = null, StrainShare? StrainShare = null,
    StageSlice[]? StageDistribution = null, StrainShare? StageShare = null, ActivityDay? DailyActivity = null,
    StockComparison? StockComparison = null, string? Thumbnail = null, double?[]? ReadingTrend = null,
    WorkspaceCard? Card = null)
{
    internal StrainShare? ActivePlantShare => StageShare ?? StrainShare;

    public string LocalizedDetail(IReadOnlyDictionary<string, string> labels, NumberFormatInfo? format = null)
    {
        if (ActiveStrainCount != null)
            return Name.Length == 0 ? "" : $"{labels["topStrain"]} · {Name}";
        if (StageDistribution is { } stages)
            return stages.Length == 0 ? labels["noActivePlants"] :
                $"{labels["activePlants"]} · {stages.Sum(stage => stage.Count).ToString("N0", format)}";
        if (ActivePlantShare is { } share)
            return $"{labels["activePlants"]} · {share.Active.ToString("N0", format)} / {share.Total.ToString("N0", format)}";
        if (HarvestCount == null && Label != "harvestWeightGrams") return Detail;
        if (!decimal.TryParse(Detail, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var grams))
            return Detail;

        var weight = grams.ToString("N2", format);
        if (HarvestCount is not long count) return weight;
        var unit = labels[count == 1 ? "harvestedPlant" : "harvestedPlants"];
        return $"{weight} g · {count.ToString("N0", format)} {unit}";
    }
}
internal sealed record WorkspaceField(string Key, string Label, string Kind, string Value, WorkspaceOption[] Options,
    bool Required, string Subject = "")
{
    public bool UsesDigits() => Kind == "number" && (Label == "batchQuantity" || Key is "days" or "flushDays" or "start" or "end");
}
internal sealed record WorkspaceOption(string Value, string Label, string Name, string Icon = "")
{
    public string Caption(IReadOnlyDictionary<string, string> labels) =>
        LocalValues.WithIcon(Icon, string.IsNullOrEmpty(Name) ? labels.GetValueOrDefault(Label, Value) : Name);
}

internal sealed record ConnectionState(
    string Origin, DateTimeOffset ExpiresAt, string[] Sites, int Pending, bool Truncated, string? Error,
    ConnectedJournal? Journal, string? Issue, bool Accepted, ConnectedMedia? Media = null, ConnectedStock? Stock = null,
    Dictionary<string, int>? PendingBreakdown = null, bool WorkspaceEnabled = false)
{
    internal bool CanOpenWorkspace => WorkspaceEnabled && Error == null;

    internal static string? WorkspaceAccessError(LocalResult result) => result.Error switch
    {
        "pairAgain" or "unlockFailed" or "keychainError" or "accessDenied" or "sessionExpired" => result.Error,
        _ when result.Status is 401 or 419 => "sessionExpired",
        _ when result.Status == 403 => "accessDenied",
        _ => null
    };

    internal Uri? WorkspaceAddress(string? path)
    {
        if (!CanOpenWorkspace || path is not { Length: > 1 and <= 256 } ||
            !Regex.IsMatch(path, @"\A(?:/[a-z-]+)+(?:/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})?\z", RegexOptions.NonBacktracking) ||
            !Uri.TryCreate(Origin, UriKind.Absolute, out var origin) || !origin.IsWellFormedOriginalString() ||
            origin.Scheme != Uri.UriSchemeHttps || origin.Host.Length == 0 || origin.UserInfo.Length != 0 ||
            origin.PathAndQuery != "/" || origin.Fragment.Length != 0) return null;
        return new Uri(origin, path);
    }
}
internal sealed record ConnectedStock(bool Enabled, StockBalance[]? Balances, bool Truncated, StockDraft[] Drafts,
    bool CanCopy, bool CanUpload, StockTransfer? Transfer, StockChoice[] SharedStock, StockChoice[] LocalItems, StockChoice[] ImportLocations,
    bool ImportsTruncated, StockAvailabilityReport? Availability = null);
internal sealed record StockAvailabilityReport(StockRollup[] Items, int DepletedCount, int LocationCount);
internal sealed record StockRollup(string Id, string Title, string Breakdown, bool Depleted);
internal sealed record StockChoice(string Id, string Name);
internal sealed record StockTransfer(string Kind, string Id, string? Projection, long Version, int Incoming, int Duplicates, bool Conflict,
    bool CreateItem, string? Proof, bool Completed, string? LocationId, string? LocationName);
internal sealed record StockBalance(string Id, string Label, long Version);
internal sealed record StockDraft(string Id, long Attempts, bool Paused, string? Error, string? Label,
    string? Kind, string? Quantity, string? Previous, long? Version);
internal sealed record ConnectedMedia(
    PhotoTarget[]? Plants, bool Truncated, PhotoDraft[] Uploads, LibraryFile[] Files,
    bool Partial, LibraryFile[]? Results, FileCopy? Export, CareDraft[] CareDrafts, PlantTransfer? Transfer,
    DirectoryEntry[] Strains, DirectoryEntry[] Locations, PlantImports? Imports = null,
    long? CatalogSyncedAt = null, long? CatalogExpiresAt = null, ConnectedOverview? Overview = null);
internal sealed record ConnectedOverview(PlantFact[] Summary, PlantPriority[] Priorities, int Remaining);
internal sealed record PlantPriority(string Id, string Label, PlantFact Reason);
internal sealed record DirectoryEntry(string Id, string Name, PlantFact[] Facts);
internal sealed record PlantImports(StockChoice[] Plants, StockChoice[] Locations, StockChoice[] Strains, bool Truncated);
internal sealed record PlantTransfer(string Id, long Version, string Site, string Strain, int Incoming, int Duplicates,
    int Stages, bool CreateSite, bool CreatePlant, bool Conflict, string? Proof, bool Completed,
    string? LocationId = null, string? StrainId = null, int Attachments = 0, int FileBytes = 0, int Excluded = 0);
internal sealed record PlantFact(string Label, string? Value, string[] Terms, long? Time);
internal sealed record PhotoTarget(string Id, string Label, long Version, bool CanMaintain, bool CanWater, bool CanAttach,
    string? WaterLiters, CareProduct[] Products, bool CanCopy, PlantFact[]? Facts = null,
    string Category = "other", long? StageDueAt = null, bool IsStageDue = false,
    string[]? AccessLabels = null, int PendingCount = 0, int PausedCount = 0,
    string? ScheduleGroup = null, bool WateringDue = false, string? StrainId = null, string? LocationId = null);
internal sealed record CareProduct(string Id, string Name, string Unit, string Dose, CareBalance[] Balances);
internal sealed record CareBalance(string Id, string Name);
internal sealed record CareDraft(string Id, long Attempts, long? Version, bool Paused, string? Error,
    string? Label, string? Kind, string? Detail, long CreatedAt, bool Attached, long? RetryAt);
internal sealed record PhotoDraft(
    string Id, string? Label, long? Version, long CreatedAt, long Attempts, bool Paused, string? Error, long? RetryAt);
internal sealed record LibraryFile(string Id, string Label);
internal sealed record FileCopy(string Name, byte[] Content);
internal sealed record ConnectedJournal(
    long LastSync, long? LastUpload, bool Offline, JournalSite[] Targets, JournalItem[] Drafts, JournalItem[] Entries,
    JournalTransfer? Transfer = null, bool CreatingFirstSite = false);
internal sealed record JournalTransfer(
    string Kind, string SiteId, string Site, int Incoming, int Duplicates, int Conflicts,
    bool CreateSite, bool Completed, string? Proof);
internal sealed record JournalSite(string Id, string Name);
internal sealed record JournalItem(
    string Id, string? Site, string Title, string Body, long OccurredAt, long Attempts,
    string? Error, long? RetryAt, bool Paused);

// Never auto-format the session into logs.
internal sealed class ConnectionReply
{
    public string? Origin { get; init; }
    public string? Session { get; init; }
    public ConnectionState? State { get; init; }
    public LocalResult? Record { get; init; }
    public string? Error { get; init; }

    internal LocalResult WorkspaceResult(string screen = "", string exportFormat = "")
    {
        if (Error != null) return new(400, [], Error, false);
        var guest = screen.StartsWith("guest", StringComparison.Ordinal) || (screen == "serverHome" && Record?.Panel?.Title == "guestHome");
        var prefix = guest ? "guest" : "server";
        if (Record == null || Record.Panel is { } panel && (
            guest && !string.IsNullOrEmpty(panel.WebPath) ||
            panel.CanExport && (!Sites.ServerExport(screen) || string.IsNullOrEmpty(panel.ReportAsOf)) ||
            panel.Rows == null || panel.Rows.Any(row => row?.Screen == null || row.Screen.Length > 0 && !row.Screen.StartsWith(prefix, StringComparison.Ordinal))))
            return new(502, [], "invalidServerResponse", false);
        if (exportFormat == "pdf" && Record is { Status: 200, Error: null, Panel: null, Data: [], OverviewPdf: not null })
            return Record;
        if (exportFormat != "" && Record.Status == 200 && Record.Error == null &&
            (Record.Panel != null || Record.Data is not [{ File: { Content.Length: > 0, Name: string name } }] ||
             !(exportFormat == "file"
                 ? Regex.IsMatch(name, @"\ACanabicultarr-[0-9a-f-]{36}\.(?:jpg|png|webp|pdf|txt|csv)\z")
                 : name.EndsWith("." + exportFormat, StringComparison.Ordinal))))
            return new(502, [], "fileUnavailable", false);
        return Record;
    }
}

internal sealed record AppUpdate(string Status, string? Latest = null)
{
    public static string Installed(string? version)
    {
        var shortVersion = version?.Split('+')[0];
        return shortVersion is { Length: > 0 and <= 64 } and not "0.0.0" ? shortVersion : "";
    }
}

internal sealed class Sites(string directory)
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    private readonly Lock profileLock = new();

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_check_update([MarshalAs(UnmanagedType.LPUTF8Str)] string installedVersion);

    private static string? QueryUpdate(string version)
    {
        var buffer = cana_v1_check_update(version);
        if (buffer == IntPtr.Zero) return null;
        try { return Marshal.PtrToStringUTF8(buffer); }
        finally { cana_v1_free(buffer); }
    }

    internal static AppUpdate CheckUpdate(string? version, Func<string, string?>? request = null)
    {
        var unavailable = new AppUpdate("serverAboutUnavailable");
        try
        {
            var json = (request ?? QueryUpdate)(AppUpdate.Installed(version));
            if (json is not { Length: > 0 and <= 1024 }) return unavailable;
            var update = JsonSerializer.Deserialize<AppUpdate>(json, Json);
            if (update?.Status is not ("serverAboutAvailable" or "serverAboutCurrent" or "serverAboutUnknown"
                or "serverAboutNoRelease" or "serverAboutInaccessible" or "serverAboutLimited" or "serverAboutUnavailable"))
                return unavailable;
            if (update.Latest is { } latest && !Regex.IsMatch(latest, @"\A[0-9]{1,9}(\.[0-9]{1,9}){2}\z"))
                return unavailable;
            return update;
        }
        catch (Exception ex) when (ex is JsonException or DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            return unavailable;
        }
    }

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_image([In] byte[] pixels, int size, int width, int height, int analyzeHeads);

    [DllImport("canabicultarr", EntryPoint = "cana_v1_estimate", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    internal static extern double EstimateLight(double signal, double baseline, double reference);

    internal static ImageAssessment AnalyzeImage(byte[] pixels, int width, int height, bool analyzeHeads)
    {
        if (width is < 1 or > 1280 || height is < 1 or > 1280 || pixels.Length != width * height * 4)
            throw new InvalidDataException();
        var result = cana_v1_image(pixels, pixels.Length, width, height, analyzeHeads ? 1 : 0);
        if (result == IntPtr.Zero) throw new InvalidDataException();
        try
        {
            var json = Marshal.PtrToStringUTF8(result) ?? throw new InvalidDataException();
            return JsonSerializer.Deserialize<ImageAssessment>(json, Json) ?? throw new InvalidDataException();
        }
        finally { cana_v1_free(result); }
    }

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_host(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string directory,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string siteId, int localControl,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string command);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_backup(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string directory,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string file,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string command, CheckCancellation cancelled, IntPtr context);

    public bool HasTransferBackup => File.Exists(Path.Combine(directory, "before-transfer.cana"));

    public string? Backup(string file, bool restore, string password, CancellationToken token, bool previous = false)
    {
        Directory.CreateDirectory(directory);
        var operation = restore ? "restore" : previous ? "previous" : "export";
        return RunBackup<BackupTotals>(operation, file, previous ? "" : password, token).Error;
    }

    public (string? Error, BackupTotals? Totals) VerifyBackup(string file, string password, CancellationToken token)
    {
        var result = RunBackup<BackupTotals>("verify", file, password, token);
        if (result.Error != null) return (result.Error, null);
        if (result.Data is not [{ Sites: >= 0, Plants: >= 0, Documents: >= 0 } totals])
            throw new InvalidDataException();
        return (null, totals);
    }

    private sealed record BackupReply<T>(int Status, string? Error, T[] Data);

    public (string? Error, BackupSchedule? State) ScheduledBackup(
        string operation, CancellationToken token, string secret = "", string? destination = null)
    {
        (string? Error, BackupSchedule? State) Run(string action, string password = "")
        {
            var result = RunBackup<BackupSchedule>(action, destination ?? directory, password, token);
            return (result.Error, result.Data.SingleOrDefault());
        }

        lock (profileLock)
        {
            var current = Run("scheduleStatus");
            if (current.Error != null || current.State == null || operation == "scheduleStatus") return current;
            var vault = new SessionVault("app.canabicultarr.prototype.backups.v1");
            switch (operation)
            {
                case "scheduleTick":
                    if (!current.State.Due) return current;
                    if (vault.Read(false, out var saved) != false || saved == null) return ("backupScheduleVault", null);
                    return Run(operation, saved);
                case "scheduleOff":
                    vault.Remove();
                    return Run(operation);
                case "scheduleDaily":
                case "scheduleWeekly":
                    if (current.State.Days != 0) return ("busy", null);
                    if (string.IsNullOrWhiteSpace(secret) || secret.Length is < 12 or > 256)
                        return ("transferPasswordLength", null);
                    Directory.CreateDirectory(directory);
                    vault.Remove();
                    vault.Save(secret, false);
                    var started = Run(operation, secret);
                    if (started.Error != null) vault.Remove();
                    return started;
                default:
                    return Run(operation);
            }
        }
    }

    private BackupReply<T> RunBackup<T>(string operation, string file, string password, CancellationToken token)
    {
        var command = JsonSerializer.Serialize(new { operation, password });
        IntPtr buffer;
        lock (profileLock) buffer = cana_v1_backup(directory, file, command,
            _ => token.IsCancellationRequested ? 1 : 0, IntPtr.Zero);
        if (buffer == IntPtr.Zero) throw new IOException("Backup failed");
        try
        {
            var json = Marshal.PtrToStringUTF8(buffer) ?? throw new InvalidDataException();
            var reply = JsonSerializer.Deserialize<BackupReply<T>>(json, Json) ?? throw new InvalidDataException();
            if (reply.Error == null && reply.Status != 200) throw new InvalidDataException();
            return reply;
        }
        finally
        {
            cana_v1_free(buffer);
        }
    }

    public FileStream AcquireSharingLock() =>
        new(Path.Combine(directory, "network.lock"), FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);

    public string CertificateFolder(string address) =>
        Path.Combine(Directory.CreateDirectory(Path.Combine(directory, "network")).FullName, address);

    public SharingResult ManageSite(string siteId, string operation, object? body = null) =>
        JsonSerializer.Deserialize<SharingResult>(SharingCall(siteId, 1,
            JsonSerializer.Serialize(new { operation, body = body ?? new { } }, Json)), Json)
        ?? throw new InvalidDataException();

    public string MobileRequest(string siteId, string message) => SharingCall(siteId, 0, message);

    private string SharingCall(string siteId, int localControl, string message)
    {
        IntPtr buffer;
        lock (profileLock) buffer = cana_v1_host(directory, siteId, localControl, message);
        if (buffer == IntPtr.Zero) throw new IOException("Native sharing call failed");
        try { return Marshal.PtrToStringUTF8(buffer) ?? throw new InvalidDataException(); }
        finally { cana_v1_free(buffer); }
    }

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    private delegate int CheckCancellation(IntPtr context);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_profile(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string directory, IntPtr profile,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string command, [In] byte[]? attachment, int size,
        CheckCancellation cancelled, IntPtr context);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern void cana_v1_free(IntPtr buffer);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_connection(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string directory,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string command);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_connection_photo(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string directory,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string command, [In] byte[] photo, int size);

    public ConnectionReply Connection(object command, byte[]? photo = null)
    {
        var request = JsonSerializer.Serialize(command);
        if (request.Length > 32768) return new() { Error = "invalidRequest" };
        var buffer = photo == null ? cana_v1_connection(directory, request)
                                   : cana_v1_connection_photo(directory, request, photo, photo.Length);
        if (buffer == IntPtr.Zero) throw new IOException("Native connection failed");
        try
        {
            var json = Marshal.PtrToStringUTF8(buffer) ?? throw new InvalidDataException();
            var size = System.Text.Encoding.UTF8.GetByteCount(json);
            Marshal.Copy(new byte[size], 0, buffer, size);
            return JsonSerializer.Deserialize<ConnectionReply>(json, Json) ?? throw new InvalidDataException();
        }
        finally
        {
            cana_v1_free(buffer);
        }
    }

    internal static bool ServerScreen(string screen) =>
        screen.StartsWith("server", StringComparison.Ordinal) || screen.StartsWith("guest", StringComparison.Ordinal);

    internal static bool ServerExport(string screen) => screen == "serverFile" || ServerReport(screen);

    internal static bool ServerReport(string screen) => screen is "serverTrendDay" or "serverTrendWeek" or "serverTrendMonth" or
        "serverOverviewWeek" or "serverOverviewMonth" or "guestOverview" or "guestReadings" or "guestReadingReport";

    public LocalResult ConnectedWorkspace(string session, string screen, string id, int page, string search,
        Dictionary<string, string>? values, byte[]? photo = null, string exportFormat = "", string reportAsOf = "")
    {
        if (string.IsNullOrEmpty(session) || !ServerScreen(screen)) return new(403, [], "accessDenied", false);
        if (screen == "serverUploadImage" && values != null)
        {
            if (values.Count != 1 || values.GetValueOrDefault("photo") != "" || photo is not { Length: > 0 and <= 2_097_152 })
                return new(422, [], "photoHint", false);
        }
        else if (photo != null) return new(422, [], "invalidRequest", false);
        if ((exportFormat != "" || reportAsOf != "") &&
            (!ServerExport(screen) || (string.IsNullOrEmpty(id) && reportAsOf != "refresh") || page != 1 || search != "" || values != null ||
             (screen == "serverFile" ? exportFormat != "file" : exportFormat is not ("csv" or "pdf")) || string.IsNullOrEmpty(reportAsOf)))
            return new(422, [], "invalidRequest", false);
        return Connection(new
        {
            operation = "workspace", session,
            workspace = new
            {
                screen, id, page, search, save = values != null, values = values ?? [],
                exportFormat, reportAsOf, reportLocale = exportFormat == "" ? "" : LocalValues.DisplayLanguage
            }
        }, photo).WorkspaceResult(screen, exportFormat);
    }

    public LocalResult Create(string name, CancellationToken token) =>
        Execute(new { operation = "createSite", name }, token);

    public LocalResult List(int page, CancellationToken token) =>
        Execute(new { operation = "listSites", page, perPage = 20 }, token);

    public LocalResult Workspace(string screen, string id, CancellationToken token, int page = 1, string search = "",
        Dictionary<string, string>? values = null, string[]? plantIds = null, ActivityPeriod? period = null)
    {
        if (ServerScreen(screen)) return new(403, [], "accessDenied", false);
        if (screen == "dailyActivity")
        {
            var (firstDay, dayStarts) = period ?? LocalValues.ActivityDays(id, DateTime.Today);
            return Execute(new
            {
                operation = "workspace", screen, id, page, search, firstDay, dayStarts,
                save = values != null, values = values ?? [], plantIds = plantIds ?? []
            }, token);
        }
        return plantIds == null
            ? Execute(new { operation = "workspace", screen, id, page, search, save = values != null, values = values ?? [] }, token)
            : Execute(new { operation = "workspace", screen, id, plantIds, page, search, save = values != null, values = values ?? [] }, token);
    }

    public LocalResult CreatePlant(string siteId, string strain, string name, CancellationToken token,
        string? room = null, string? zone = null, int quantity = 1) =>
        Execute(new { operation = "createPlant", siteId, strain, name, room, zone, quantity }, token);

    public LocalResult Strains(int page, string search, CancellationToken token, bool includeCovers = false, string sort = "name") =>
        Execute(new { operation = "listStrains", page, search, includeCovers, sort }, token);

    public LocalResult Strain(string id, CancellationToken token) =>
        Execute(new { operation = "getStrain", id }, token);

    public LocalResult SaveStrain(LocalRow? current, string name, StrainTraits traits, CancellationToken token)
    {
        var fields = JsonSerializer.SerializeToElement(traits, Json);
        return current == null
            ? Execute(new { operation = "saveStrain", name, traits = fields }, token)
            : Execute(new { operation = "saveStrain", id = current.Id, version = current.Version, name, traits = fields }, token);
    }

    public LocalResult BatchStrains(Dictionary<string, long> versions, Dictionary<string, object> changes, CancellationToken token) =>
        Execute(new { operation = "batchStrains", versions, changes }, token);

    public LocalResult MovePlants(string siteId, string[] plantIds, string room, string zone, CancellationToken token) =>
        Execute(new { operation = "batchPlants", siteId, plantIds, kind = "move", room, zone }, token);

    public LocalResult ChangeStages(string siteId, string[] plantIds, string stage, CancellationToken token,
        long? dueAt = null, string? label = null) =>
        dueAt == null
            ? Execute(new { operation = "batchPlants", siteId, plantIds, kind = "stage", stage }, token)
            : Execute(new { operation = "batchPlants", siteId, plantIds, kind = "stage", stage, dueAt, label }, token);

    public LocalResult AddReminders(string siteId, string[] plantIds, string label, long dueAt, CancellationToken token) =>
        Execute(new { operation = "batchPlants", siteId, plantIds, kind = "reminder", label, dueAt }, token);

    public LocalResult Plants(string siteId, int page, CancellationToken token, string search = "",
        string filter = "all", string sort = "recent", bool groupByLocation = false, bool gallery = false,
        PlantLocation? location = null, bool includeCovers = false, string? strainId = null) =>
        Execute(new
        {
            operation = "listPlants", siteId, page, search, filter, sort, groupByLocation, gallery, includeCovers, strainId,
            location = location == null ? null : new { room = location.Room, zone = location.Zone }
        }, token);

    public LocalResult Plant(string plantId, CancellationToken token) =>
        Execute(new { operation = "getPlant", plantId }, token);

    public LocalResult UpdatePlant(string plantId, string name, string room, string zone, CancellationToken token) =>
        Execute(new { operation = "updatePlant", plantId, name, room, zone }, token);

    public LocalResult AddEntry(string plantId, string note, string? photo, CancellationToken token, object? care = null) =>
        WithMedia(new { operation = "addEntry", plantId, note, care }, photo, token);

    public LocalResult AddEntryFiles(string plantId, string note, EntryAttachments attachments,
        CancellationToken token, object? care = null)
    {
        if (attachments.Items.Count == 0) return AddEntry(plantId, note, null, token, care);
        var request = JsonSerializer.Serialize(new
        {
            operation = "addEntry", plantId, note, care,
            files = attachments.Items.Select(item => new { name = item.Name, size = item.Size })
        });
        // cana_v1_profile bounds the UTF-8 manifest separately from the binary attachment.
        if (System.Text.Encoding.UTF8.GetByteCount(request) > 32 * 1024)
            return new LocalResult(422, [], "entryFilesLimit", false);
        var bytes = attachments.Read(token);
        if (token.IsCancellationRequested) return new LocalResult(499, [], "cancelled", false);
        if (bytes == null) return new LocalResult(422, [], "entryFilesInvalid", false);
        return ExecuteJson(request, token, bytes);
    }

    public LocalResult ImportPhoto(string path, string? targetId, CancellationToken token, bool strain = false,
        string? locationType = null)
    {
        var name = Path.GetFileName(path);
        return WithMedia(locationType != null ? new { operation = "addPhoto", name, locationType, locationId = targetId }
            : strain ? new { operation = "addPhoto", name, strainId = targetId }
            : new { operation = "addPhoto", name, plantId = targetId }, path, token);
    }

    public LocalResult BrowseFolder(string? folderId, int page, string search, bool foldersOnly, CancellationToken token,
        bool archived = false, string format = "", string sort = "newest") =>
        Execute(new { operation = "browseFolder", folderId, page, search, foldersOnly, archived, format, sort }, token);

    public LocalResult SaveFolder(string name, string? parentId, LocalRow? folder, CancellationToken token) =>
        Execute(new { operation = "saveFolder", name, parentId, id = folder?.Id, version = folder?.Version }, token);

    public LocalResult DeleteFolder(LocalRow folder, CancellationToken token) =>
        Execute(new { operation = "deleteFolder", id = folder.Id, version = folder.Version }, token);

    public LocalResult MoveDocument(string id, string? fromFolderId, string? folderId, CancellationToken token) =>
        Execute(new { operation = "moveDocument", id, folderId, fromFolderId }, token);

    public LocalResult MoveDocuments(string[] ids, string? fromFolderId, string? folderId, bool archived, CancellationToken token) =>
        Execute(new { operation = "moveDocuments", ids, fromFolderId, folderId, archived }, token);

    public LocalResult SetDocumentsArchived(string[] ids, string? folderId, bool archived, CancellationToken token) =>
        Execute(new { operation = "setDocumentsArchived", ids, folderId, archived }, token);

    public LocalResult UpdateDocumentInfo(LocalRow item, string title, string? description, string? folderId,
        bool archived, CancellationToken token) => Execute(new
        {
            operation = "updateDocumentInfo", id = item.Id, title, description,
            metadataVersion = item.MetadataVersion, folderId, archived
        }, token);

    public LocalResult DocumentVersions(string id, int page, CancellationToken token) =>
        Execute(new { operation = "documentVersions", id, page }, token);

    public LocalResult ReplaceDocument(string id, string path, string? folderId, CancellationToken token) =>
        WithMedia(new { operation = "replaceDocument", id, name = Path.GetFileName(path), folderId }, path, token, "invalidDocument");

    public LocalResult DeleteDocument(string id, string? folderId, CancellationToken token) =>
        Execute(new { operation = "deleteDocument", id, folderId }, token);

    public LocalResult ImportDocument(string path, string? folderId, CancellationToken token) =>
        WithMedia(new { operation = "addDocument", name = Path.GetFileName(path), folderId }, path, token, "invalidDocument");

    private LocalResult WithMedia(object command, string? path, CancellationToken token, string invalid = "invalidMedia",
        int maxBytes = 10 * 1024 * 1024)
    {
        if (path == null) return Execute(command, token);
        using var stream = File.OpenRead(path);
        if (stream.Length < 1 || stream.Length > maxBytes)
            return new LocalResult(422, [], invalid, false);
        var bytes = new byte[stream.Length];
        stream.ReadExactly(bytes);
        return Execute(command, token, bytes);
    }

    public LocalResult PhotoLibrary(int page, string search, string? targetId, CancellationToken token,
        bool strain = false, string? locationType = null) =>
        Execute(locationType != null ? new { operation = "photoLibrary", page, search, locationType, locationId = targetId }
            : strain ? new { operation = "photoLibrary", page, search, strainId = targetId }
            : new { operation = "photoLibrary", page, search, plantId = targetId }, token);

    public LocalResult AttachPhoto(string targetId, string documentId, CancellationToken token,
        bool strain = false, string? locationType = null) =>
        Execute(locationType != null ? new { operation = "attachPhoto", locationType, locationId = targetId, documentId }
            : strain ? new { operation = "attachPhoto", strainId = targetId, documentId }
            : new { operation = "attachPhoto", plantId = targetId, documentId }, token);

    public LocalResult LocationPhotos(string locationType, string locationId, int page, CancellationToken token) =>
        Execute(new { operation = "listDocuments", locationType, locationId, page, photosOnly = true }, token);

    public LocalResult StrainPhotos(string strainId, int page, CancellationToken token) =>
        Execute(new { operation = "listDocuments", strainId, page, photosOnly = true }, token);

    public LocalResult ImportSharedDocument(string path) =>
        WithMedia(new { operation = "addDocument", name = Path.GetFileName(path) }, path, CancellationToken.None,
            "sharingInvalidFile", 2 * 1024 * 1024);

    public LocalResult PlantFiles(string plantId, int page, CancellationToken token, bool photosOnly = false) =>
        Execute(new { operation = "listDocuments", plantId, page, photosOnly }, token);

    public LocalResult ExportReport(string screen, string id, string search, CancellationToken token,
        ActivityPeriod? period = null, string format = "")
    {
        if (screen == "dailyActivity") period ??= LocalValues.ActivityDays(id, DateTime.Today);
        if (period != null && screen is "dailyActivity" or "overview")
            return Execute(new { operation = "exportReport", screen, id, search, format, firstDay = period.FirstDay, dayStarts = period.Starts }, token);
        return Execute(new { operation = "exportReport", screen, id, search, format }, token);
    }

    public LocalResult ExportDocument(string id, CancellationToken token) =>
        Execute(new { operation = "exportDocument", id }, token);

    public LocalResult Entries(string plantId, int page, CancellationToken token) =>
        Execute(new { operation = "listEntries", plantId, page }, token);

    public LocalResult Stages(string plantId, int page, CancellationToken token) =>
        Execute(new { operation = "listStages", plantId, page }, token);

    public LocalResult RecordStage(string plantId, string stage, CancellationToken token,
        long? dueAt = null, string? reminderLabel = null, string? harvestWeightGrams = null) =>
        harvestWeightGrams == null
            ? Execute(new { operation = "recordStage", plantId, stage, dueAt, reminderLabel }, token)
            : Execute(new { operation = "recordStage", plantId, stage, dueAt, reminderLabel, harvestWeightGrams }, token);

    public LocalResult Reminders(string plantId, int page, CancellationToken token) =>
        Execute(new { operation = "listReminders", plantId, page }, token);

    public LocalResult Agenda(long? from, long? until, int page, CancellationToken token, long[]? dayStarts = null,
        bool history = false, string? siteId = null) =>
        Execute(new { operation = "listAgenda", from, until, page, dayStarts = dayStarts ?? [], history, siteId }, token);

    public LocalResult NotificationAgenda(long from, CancellationToken token) =>
        Execute(new { operation = "listAgenda", from, notificationsOnly = true }, token);

    public LocalResult AddReminder(string plantId, string label, long dueAt, CancellationToken token) =>
        Execute(new { operation = "addReminder", plantId, label, dueAt }, token);

    public LocalResult UpdateReminder(string id, string label, long dueAt, CancellationToken token) =>
        Execute(new { operation = "updateReminder", id, label, dueAt }, token);

    public LocalResult CompleteReminder(string id, CancellationToken token) =>
        Execute(new { operation = "completeReminder", id }, token);

    public LocalResult Items(int page, CancellationToken token, string search = "", bool lowOnly = false) =>
        Execute(new { operation = "listItems", page, search, lowOnly }, token);

    public LocalResult Item(string itemId, CancellationToken token) =>
        Execute(new { operation = "getItem", itemId }, token);

    public LocalResult CreateItem(string name, string unit, int decimals, CancellationToken token) =>
        Execute(new { operation = "createItem", name, unit, decimals }, token);

    public LocalResult Movements(string itemId, int page, CancellationToken token) =>
        Execute(new { operation = "listMovements", itemId, page }, token);

    internal (int Page, LocalResult Result) StockHistory(string itemId, int page, long? previousCount, CancellationToken token)
    {
        LocalResult Read(int number)
        {
            var result = Workspace("stockMovements", itemId, token, number);
            if (result.Error != null || result.Status is < 200 or >= 300) return result;
            if (result.Panel?.Rows == null || result.StockSnapshot is not { Item: { } item, MovementCount: >= 0 } ||
                item.Id != itemId)
                return new(500, [], "storageUnavailable", false);
            return result;
        }

        var history = Read(page);
        // A new entry shifts every offset, even when two movements leave the total unchanged.
        if (page > 1 && history.StockSnapshot is { } snapshot && snapshot.MovementCount != previousCount)
            return (1, Read(1));
        return (page, history);
    }

    public LocalResult MoveStock(string itemId, long delta, CancellationToken token) =>
        Execute(new { operation = "moveStock", itemId, delta }, token);

    private LocalResult Execute(object command, CancellationToken token, byte[]? photo = null) =>
        ExecuteJson(JsonSerializer.Serialize(command), token, photo);

    private LocalResult ExecuteJson(string request, CancellationToken token, byte[]? photo)
    {
        Directory.CreateDirectory(directory);
        IntPtr buffer;
        lock (profileLock) buffer = cana_v1_profile(directory, IntPtr.Zero, request, photo,
            photo?.Length ?? 0, _ => token.IsCancellationRequested ? 1 : 0, IntPtr.Zero);
        if (buffer == IntPtr.Zero) throw new IOException("Native call failed");
        try
        {
            var json = Marshal.PtrToStringUTF8(buffer) ?? throw new InvalidDataException();
            return JsonSerializer.Deserialize<LocalResult>(json, Json) ?? throw new InvalidDataException();
        }
        finally
        {
            cana_v1_free(buffer);
        }
    }
}
