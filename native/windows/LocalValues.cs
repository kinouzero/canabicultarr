using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;

namespace Canabicultarr.Prototype;

internal sealed record ActivityPeriod(string FirstDay, long[] Starts);
internal sealed record SupplyDraft(StockChoice Item, string Quantity, bool PerLiter);
internal sealed record JournalDraft(string Detail, SupplyDraft[] Supplies);

internal sealed class JournalDrafts
{
    private readonly Dictionary<string, JournalDraft> edits = [];
    private string liters = "";
    private SupplyDraft[] products = [];
    private string warning = "";
    private string hint = "";

    public void LoadDefaults(LocalResult entries)
    {
        liters = entries.WaterLiters;
        warning = entries.WateringWarning;
        hint = entries.WateringHint;
        products = (entries.WateringProducts ?? []).Join(entries.CareItems ?? [],
            product => product.ItemId, item => item.Id,
            (product, item) => new SupplyDraft(item, product.Quantity, product.PerLiter)).ToArray();
    }

    public string Hint(string action) =>
        action is "localNote" or "wateringPlain" or "wateringWithFertilizer" ? hint : "";

    public string Warning(string action) => action switch
    {
        "wateringPlain" when warning == "wateringFlush" => warning,
        "wateringWithFertilizer" => warning,
        _ => ""
    };

    public void Store(string action, JournalDraft draft) => edits[action] = draft;

    public JournalDraft Open(string action)
    {
        // An explicitly cleared field or removed product is still an edit.
        if (edits.Remove(action, out var draft)) return draft;
        return action switch
        {
            "wateringPlain" => new(liters, []),
            "wateringWithFertilizer" => new(liters, products),
            _ => new("", [])
        };
    }
}

internal sealed class OverviewSections
{
    internal sealed class Section(WorkspaceOption option, bool visible = true)
    {
        public WorkspaceOption Option { get; } = option;
        public bool Visible { get; set; } = visible;
    }

    private readonly WorkspaceOption[] defaults;
    private readonly List<Section> sections = [];
    public IReadOnlyList<Section> Items => sections;
    public string Value => string.Join(',', sections.Select(item => item.Visible ? item.Option.Value : "-" + item.Option.Value));

    public OverviewSections(WorkspaceOption[] options, string initial)
    {
        defaults = options;
        var remaining = options.ToDictionary(option => option.Value);
        foreach (var token in initial.Split(','))
        {
            var hidden = token.StartsWith('-');
            if (remaining.Remove(hidden ? token[1..] : token, out var option))
                sections.Add(new Section(option, !hidden));
        }
        foreach (var option in options)
            if (remaining.ContainsKey(option.Value)) sections.Add(new Section(option));
    }

    public void Move(int from, int to)
    {
        var item = sections[from];
        sections.RemoveAt(from);
        sections.Insert(to, item);
    }

    public void Reset()
    {
        sections.Clear();
        foreach (var option in defaults) sections.Add(new Section(option));
    }
}

internal sealed class PlantSelection
{
    private Dictionary<string, LocalRow> selected = [];
    public LocalRow[] Plants => selected.Values.ToArray();
    public bool Contains(string id) => selected.ContainsKey(id);
    public void Clear() => selected.Clear();

    public bool TrySetPage(LocalRow[] visible, LocalRow[] checkedRows)
    {
        var next = new Dictionary<string, LocalRow>(selected);
        var ids = checkedRows.Select(row => row.Id).ToHashSet();
        foreach (var row in visible)
        {
            if (ids.Contains(row.Id)) next[row.Id] = row;
            else next.Remove(row.Id);
        }
        // Never silently apply only part of a page.
        if (next.Count > 50) return false;
        selected = next;
        return true;
    }
}

internal sealed class EquipmentSelection
{
    private readonly HashSet<string> selected = [];
    private HashSet<string> visible = [];
    private (string Screen, string Id) destination;

    public int Count => selected.Count;
    public int Hidden => selected.Count(key => !visible.Contains(key));
    public bool CanSubmit => visible.Count > 0 && Count is > 0 and <= 50;
    public bool PageSelected => visible.Count > 0 && visible.IsSubsetOf(selected);
    public bool Contains(string key) => selected.Contains(key);
    public void Clear() => selected.Clear();

    public static bool Applies(string screen, string title) => (screen, title) switch
    {
        ("assignPlant" or "assignRoom" or "assignZone" or "assignSite", "assignEquipment") => true,
        ("detachPlant" or "detachRoom" or "detachZone", "detachEquipment") => true,
        ("enableEquipment", "enableEquipment") or ("disableEquipment", "disableEquipment") => true,
        _ => false
    };

    public void Show(string screen, string id, IEnumerable<string> keys)
    {
        if (destination != (screen, id)) Clear();
        destination = (screen, id);
        visible = keys.Where(key => key != "confirm").ToHashSet();
    }

    public bool TrySetPage(IEnumerable<string> checkedKeys)
    {
        // Only an explicit check replaces the old source of a device that has moved.
        var page = checkedKeys.Where(visible.Contains).ToHashSet();
        var devices = page.Select(key => key.Split(':', 2)[0]).ToHashSet();
        var keep = selected.Where(key => !visible.Contains(key) && !devices.Contains(key.Split(':', 2)[0])).ToArray();
        if (keep.Length + page.Count > 50) return false;
        selected.Clear();
        selected.UnionWith(keep);
        selected.UnionWith(page);
        return true;
    }

    public void IncludeHidden(Dictionary<string, string> values)
    {
        foreach (var key in selected)
            if (!visible.Contains(key)) values.Add(key, "true");
    }
}

// These choices belong to the desktop app, independent of any database or paired account.
internal sealed class DisplayPreferences(string directory)
{
    public Choice Language { get; } = new(directory, "language", "system", "en", "fr");
    public Choice Theme { get; } = new(directory, "appearance", "system", "light", "dark");
    public PaletteSettings Palette { get; } = new(directory);

    public void ApplyStartupLanguage()
    {
        if (Language.Value == "system") return;
        var culture = CultureInfo.CurrentCulture;
        if (culture.TwoLetterISOLanguageName != Language.Value)
            culture = CultureInfo.GetCultureInfo(Language.Value == "fr" ? "fr-FR" : "en-US");
        CultureInfo.DefaultThreadCurrentCulture = CultureInfo.CurrentCulture = culture;
        CultureInfo.DefaultThreadCurrentUICulture = CultureInfo.CurrentUICulture = culture;
    }

    internal interface IChoice
    {
        int Index { get; }
        bool Save(int index);
    }

    internal sealed class Choice : IChoice
    {
        private readonly string path;
        private readonly string[] choices;
        public int Index { get; private set; }
        public int InitialIndex { get; }
        public string Value => choices[Index];
        public bool ReadError { get; }

        internal Choice(string directory, string file, params string[] choices)
        {
            path = Path.Combine(directory, file);
            this.choices = choices;
            try
            {
                if (new FileInfo(path) is { Exists: true, Length: <= 64 })
                    Index = Math.Max(0, Array.IndexOf(choices, File.ReadAllText(path).Trim()));
                InitialIndex = Index;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                ReadError = true;
            }
        }

        public bool Save(int index)
        {
            if (index < 0 || index >= choices.Length) return false;
            try
            {
                if (index == 0) File.Delete(path);
                else
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                    File.WriteAllText(path, choices[index]);
                }
                Index = index;
                return true;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return false;
            }
        }
    }
}

internal sealed record JournalLine(LocalRow Entry, DateTime? Time, bool StartsDay, string Title, string Text, string Details);

internal static class LocalValues
{
    internal static IEnumerable<JournalLine> JournalLines(IEnumerable<LocalRow> entries, IReadOnlyDictionary<string, string> labels)
    {
        DateTime? day = null;
        foreach (var item in entries)
        {
            DateTime? time = item.OccurredAt >= DateTimeOffset.MinValue.ToUnixTimeMilliseconds() &&
                item.OccurredAt <= DateTimeOffset.MaxValue.ToUnixTimeMilliseconds()
                ? DateTimeOffset.FromUnixTimeMilliseconds(item.OccurredAt).LocalDateTime : null;
            var details = new List<string>();
            if (item.Corrected) details.Add(labels["serverHistoryCorrected"]);
            if (item.AttachmentCount > 0) details.Add($"{labels["filesTab"]} · {item.AttachmentCount:N0}");
            yield return new(item, time, time != null && time.Value.Date != day,
                labels.TryGetValue(item.JournalTitleKey, out var title) ? title : labels["plantEvent_commented"],
                item.JournalText ?? item.Note ?? "", string.Join("   ·   ", details));
            day = time?.Date;
        }
    }

    internal static long? PlantStageEnd(LocalRow plant) =>
        plant.StageIndefinite || plant.Stage is "planned" or "maturation" or "archived" ? null : plant.StageDueAt;

    internal static string? LateLabel(DateTimeOffset due, DateTimeOffset now, IReadOnlyDictionary<string, string> labels)
    {
        if (DaysLate(due, now) is not int days) return null;
        return days > 0 ? labels["daysLate"].Replace("{days}", days.ToString("N0")) : labels["overdue"];
    }

    internal static IEnumerable<(string Key, string Value)> PlantMetrics(LocalRow plant,
        IReadOnlyDictionary<string, string> labels, DateTimeOffset now)
    {
        static string Stamp(long value) => DateTimeOffset.FromUnixTimeMilliseconds(value).LocalDateTime.ToString("g");
        if (plant.Stage == "planned") yield break;
        if (plant.SownAt is long sown) yield return ("sownAt", Stamp(sown));
        if (plant.CuttingTakenAt is long cutting) yield return ("cuttingTakenAt", Stamp(cutting));
        if (plant.StageStartedAt is long start && start != plant.SownAt && start != plant.CuttingTakenAt)
            yield return ("stageSince", Stamp(start));
        if (PlantStageEnd(plant) is long due)
        {
            var value = Stamp(due);
            if (LateLabel(DateTimeOffset.FromUnixTimeMilliseconds(due), now, labels) is { } delay)
                value = $"{delay} · {value}";
            yield return ("stageDue", value);
        }
        else if (plant.StageIndefinite && plant.Stage is not ("maturation" or "archived"))
            yield return ("stageDue", labels["serverIndefiniteStage"]);
        if (plant.LastWatering is long watered) yield return ("connectedLastWatering", Stamp(watered));
        if (decimal.TryParse(plant.HarvestWeightGrams, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var weight))
            yield return ("harvestWeightGrams", weight.ToString("G29"));
    }

    internal static string StageAge(IReadOnlyDictionary<string, string> labels, int day, int? duration)
    {
        var text = labels[duration == null ? "connectedStageDay" : "connectedStageAge"]
            .Replace("{week}", ((day - 1) / 7 + 1).ToString()).Replace("{day}", day.ToString());
        return duration == null ? text : $"{text} / {duration}";
    }

    internal static (int? Day, int? Duration) StageTiming(long? since, long? due, DateTime today,
        int? serverDay = null)
    {
        if (since is not long start) return (serverDay, null);
        var firstDay = DateTimeOffset.FromUnixTimeMilliseconds(start).LocalDateTime.Date;
        var day = serverDay ?? Math.Max(1, (today.Date - firstDay).Days + 1);
        // Calendar days determine age. A daylight saving transition can shorten or extend the interval.
        var duration = due is long end && end > start
            ? (int)Math.Round((end - (double)start) / TimeSpan.MillisecondsPerDay, MidpointRounding.AwayFromZero)
            : 0;
        return (day, duration > 0 ? duration : null);
    }

    internal static string DisplayLanguage => CultureInfo.CurrentUICulture.TwoLetterISOLanguageName == "fr" ? "fr" : "en";

    internal static bool LocalEntryFile(bool connected, string parent, WorkspaceRow row) =>
        !connected && row.Screen == "entryFile" &&
        parent is ("entryReview" or "filesTab" or "fileExplorer" or "locations" or "room" or "zone" or "locationCovers" or "locationCover") &&
        Guid.TryParseExact(row.Id, "D", out var document) && document.ToString("D") == row.Id &&
        row.Detail is "image/jpeg" or "image/png" or "image/webp" or "application/pdf";

    internal static string FileSize(long bytes, IReadOnlyDictionary<string, string> labels) => bytes switch
    {
        < 1024 => $"{bytes:N0} {labels["fileBytes"]}",
        < 1024 * 1024 => $"{bytes / 1024d:0.#} {labels["fileKiB"]}",
        _ => $"{bytes / (1024d * 1024):0.#} {labels["fileMiB"]}"
    };

    private static readonly string[] careKeys = ["wateringPlain", "wateringWithFertilizer", "maintenance"];

    public static bool IsCareAction(string key) => careKeys.Contains(key);

    public static bool IsConfirmation(string key) => key == "confirm" || key.StartsWith("review_", StringComparison.Ordinal);

    public static bool WorkspaceConfirmed(IEnumerable<(string Key, bool IsOn)> fields) =>
        fields.All(field => !IsConfirmation(field.Key) || field.IsOn);

    public static bool ReturnToGuestReport(string screen, string parent, int status) =>
        status == 404 && (screen, parent) is ("guestStagePlants", "guestStageReport") or ("guestStrainPlants", "guestActiveStrains");

    public static int CompletedWorkspacePickers(string action, IEnumerable<string> parents, string? targetStage = null)
    {
        if (action is "guestTransition" or "guestApplyPath")
        {
            // A confirmed path invalidates the transition form. Archived plants also leave the guest directory.
            var steps = action == "guestApplyPath" && parents.FirstOrDefault() == "guestTransition" ? 1 : 0;
            if (targetStage == "archived" && parents.ElementAtOrDefault(steps) == "guestPlant") steps++;
            return steps;
        }
        if (action is "serverAddThreshold" or "serverAddMissing")
        {
            var steps = 0;
            foreach (var screen in parents)
            {
                if (screen is "serverNewRule" or "serverChooseRuleChannel") steps++;
                else return screen == "serverRules" ? steps : 0;
            }
            return 0;
        }
        if (action == "serverDeleteFolder")
            return parents.FirstOrDefault() == "serverFolders" ? 1 : 0;
        if (action is "serverRecordStage" or "serverWeighPlant" or "serverWaterPlant" or "serverFertilizePlant" or "serverMaintainPlant")
            return parents.TakeWhile(screen => screen is "serverPlantActions" or "serverTemplatePicker").Count();
        if (action == "serverUploadImage")
            return parents.FirstOrDefault() is "serverStrainImages" or "serverRecordImages" ? 1 : 0;
        var picker = action switch
        {
            "guestRemovePoint" => "guestRestore",
            "guestRemovePlant" => "guestPlant",
            "guestArchiveStrain" or "guestRestoreStrain" => "guestEditStrain",
            "guestOfflineMerge" or "guestOfflineRetry" or "guestOfflineDiscard" => "guestOfflineChange",
            "serverOfflineMerge" or "serverOfflineRetry" or "serverOfflineDiscard" => "serverOfflineChange",
            "serverEditReminder" or "serverCompleteReminder" or "serverRemoveReminder" => "serverReminder",
            "serverNewPeriod" or "serverPeriodDose" => "serverPeriodPicker",
            "serverRemovePeriod" => "serverPeriodProducts",
            "serverEditTransition" or "serverInsertStage" => "serverTransitionTargets",
            "serverStageDestination" => "serverStagePlaces",
            "serverMoveFolder" => "serverFolderPicker",
            "serverMoveFile" => "serverFileDestinations",
            "serverMovePlant" => "serverPlantPlaces",
            "serverAttachLocation" => "serverChooseDeviceLocation",
            "serverAttachPlantDevice" => "serverChoosePlantDevice",
            "serverEditPlantChannel" => "serverChoosePlantChannel",
            "serverEditLocationChannel" => "serverChooseLocationChannel",
            "serverDeletePlant" => "serverPlant",
            "serverDeleteLocation" => "serverLocation",
            "serverRemoveSource" => "serverSource",
            "serverPairBluetooth" => "serverBluetoothResult",
            "serverReadBluetooth" => "serverBluetoothDevice",
            "serverUnpairBluetooth" => "serverBluetoothDevice",
            "serverActionBatch" => "serverChooseBatchAction",
            "serverAddDevice" => "serverChooseDevicePlace",
            "serverPowerSettings" or "serverPumpSettings" => "serverChooseControl",
            "serverReceiveStock" or "serverIssueStock" or "serverTransferStock" or "serverCountStock" => "serverChooseStockLocation",
            "serverChangeStrain" => "serverPlantStrains",
            "serverChangePot" => "serverPlantPots",
            "changePot" => "plantPots",
            "serverLinkSeedStock" => "serverSeedStocks",
            "serverLinkStrainImage" => "serverStrainImages",
            "serverLinkRecordImage" => "serverRecordImages",
            "serverSetCover" => "serverChooseCover",
            "serverAttachEventFile" => "serverEventFiles",
            "entryAttach" => "entryLibrary",
            "locationCover" => "locationCovers",
            "newChannel" => "channelTypes",
            "guestNewChannel" => "guestChannelTypes",
            _ => null
        };
        return picker == null ? 0 : parents.TakeWhile(screen => screen == picker).Count();
    }

    public static bool StrainBatchReady(IEnumerable<(string Key, string Value)> fields)
    {
        var selected = false;
        var changed = false;
        foreach (var (key, value) in fields)
        {
            if (key.StartsWith("strain_", StringComparison.Ordinal)) selected |= value == "true";
            else changed |= !string.IsNullOrWhiteSpace(value);
            if (selected && changed) return true;
        }
        return false;
    }

    public static bool GuestPlantAction(string screen) =>
        screen is "guestMove" or "guestTransition" or "guestWater" or "guestFertilize" or "guestMaintain";

    public static Dictionary<string, string>? WorkspacePageDraft(string screen, Dictionary<string, string>? previous,
        IEnumerable<(string Key, string Value)> fields)
    {
        if (screen == "serverMoveBatch") return null;
        var guest = GuestPlantAction(screen);
        if (!guest && screen is not ("serverCareBatch" or "serverActionBatch" or "serverWaterBatch" or "serverStrainBatch")) return previous;
        // An empty result page has no editors. Keep shared changes, never the selection.
        bool Shared(string key) => screen switch
        {
            "serverStrainBatch" => !key.StartsWith("strain_", StringComparison.Ordinal),
            _ when guest => !key.StartsWith("plant_", StringComparison.Ordinal) && key != "confirm",
            _ => key is "careType" or "comment" or "water_liters" or "with_products"
        };
        var draft = new Dictionary<string, string>();
        if (previous != null)
            foreach (var (key, value) in previous)
                if (Shared(key)) draft[key] = value;
        foreach (var (key, value) in fields)
            if (Shared(key)) draft[key] = value;
        return draft;
    }

    public static string[] SharedCare(params string[]?[] permissions) => permissions.Length == 0 ? [] :
        careKeys.Where(key => permissions.All(actions => actions?.Contains(key) == true)).ToArray();

    public static string[] JournalActions(string[]? plantActions, LocalResult entries)
    {
        var allowed = SharedCare(plantActions, entries.CareActions);
        var preferred = entries.WateringPreferred == "wateringWithFertilizer" ? "wateringWithFertilizer" : "wateringPlain";
        return ["localNote", .. allowed.OrderByDescending(key => key == preferred)];
    }

    public static string WithIcon(string? icon, string label) =>
        string.IsNullOrEmpty(icon) ? label : $"{icon} {label}";

    // Stock stays in integer subunits. Reject extra digits rather than rounding a movement.
    private static readonly decimal[] Scales = [1, 10, 100, 1_000, 10_000, 100_000, 1_000_000];

    public static bool TryQuantity(string text, int decimals, out long units, NumberFormatInfo? format = null)
    {
        units = 0;
        format ??= NumberFormatInfo.CurrentInfo;
        var value = text.Trim();
        if (decimals < 0 || decimals >= Scales.Length || value.Length is 0 or > 32) return false;
        var separator = format.NumberDecimalSeparator;
        int split = value.IndexOf(separator, StringComparison.Ordinal);
        if (split >= 0 && (decimals == 0 || value.Length - split - separator.Length > decimals)) return false;
        if (!decimal.TryParse(value, NumberStyles.AllowDecimalPoint, format, out var quantity) ||
            quantity <= 0 || quantity > long.MaxValue / Scales[decimals]) return false;
        units = (long)(quantity * Scales[decimals]);
        return true;
    }

    public static bool TryWorkspaceNumber(string text, out string value, bool digitsOnly = false)
    {
        value = text.Trim().Replace(',', '.');
        if (value.Length == 0) return true;
        if (digitsOnly) return int.TryParse(value, NumberStyles.None, CultureInfo.InvariantCulture, out _);
        const NumberStyles format = NumberStyles.AllowLeadingSign | NumberStyles.AllowDecimalPoint;
        return decimal.TryParse(value, format, CultureInfo.InvariantCulture, out _);
    }

    public static string Quantity(long value, LocalRow item, string piece = "piece") =>
        (value / Scales[item.Decimals]).ToString("F" + item.Decimals, CultureInfo.CurrentCulture) + " " +
        (item.Unit == "piece" ? piece : item.Unit);

    // Keep formatted quantities intact. Names and SKUs may contain the same separator.
    internal static (string Caption, string Amount) StockCaption(string label)
    {
        const string separator = " · ";
        var split = label.LastIndexOf(separator, StringComparison.Ordinal);
        return split < 0 ? ("", label) : (label[..split], label[(split + separator.Length)..]);
    }

    public static int? DaysLate(DateTimeOffset due, DateTimeOffset now, TimeZoneInfo? zone = null)
    {
        if (due > now) return null;
        zone ??= TimeZoneInfo.Local;
        return (TimeZoneInfo.ConvertTime(now, zone).Date - TimeZoneInfo.ConvertTime(due, zone).Date).Days;
    }

    public static DateTimeOffset SuggestedTime(DateTimeOffset now, TimeZoneInfo? zone = null)
    {
        zone ??= TimeZoneInfo.Local;
        var target = DateTimeOffset.FromUnixTimeSeconds(now.ToUnixTimeSeconds() / 60 * 60 + 3600);
        var local = TimeZoneInfo.ConvertTime(target, zone);
        while (zone.IsAmbiguousTime(local))
        {
            target = target.AddMinutes(1);
            local = TimeZoneInfo.ConvertTime(target, zone);
        }
        return local;
    }

    public static bool TryDueTime(DateTime day, TimeSpan time, out long timestamp, TimeZoneInfo? zone = null)
    {
        zone ??= TimeZoneInfo.Local;
        timestamp = 0;
        if (time < TimeSpan.Zero || time >= TimeSpan.FromDays(1)) return false;
        var local = DateTime.SpecifyKind(day.Date + time, DateTimeKind.Unspecified);
        if (zone.IsInvalidTime(local) || zone.IsAmbiguousTime(local)) return false;
        timestamp = new DateTimeOffset(local, zone.GetUtcOffset(local)).ToUnixTimeMilliseconds();
        return timestamp > 0;
    }

    public static (long? From, long? Until) DayRange(DateTimeOffset? day, TimeZoneInfo? zone = null)
    {
        if (day == null) return (null, null);
        zone ??= TimeZoneInfo.Local;
        var date = day.Value.Date;
        return (Math.Max(0, Midnight(date, zone)), Midnight(date.AddDays(1), zone));
    }

    public static (DateTime First, long[] Starts) CalendarDays(DateTime anchor, bool month, TimeZoneInfo? zone = null)
    {
        zone ??= TimeZoneInfo.Local;
        var date = month ? new DateTime(anchor.Year, anchor.Month, 1) : DateTime.SpecifyKind(anchor.Date, DateTimeKind.Unspecified);
        var offset = ((int)date.DayOfWeek + 6) % 7;
        var first = date.AddDays(-offset);
        var weeks = month ? (offset + DateTime.DaysInMonth(date.Year, date.Month) + 6) / 7 : 1;
        return (first, DayStarts(first, weeks * 7, zone));
    }

    public static ActivityPeriod ActivityDays(string id, DateTime today, TimeZoneInfo? zone = null)
    {
        var days = id[(id.LastIndexOf(':') + 1)..] switch { "7" => 7, "30" => 30, _ => 0 };
        if (days == 0) return new("", []);
        var first = DateTime.SpecifyKind(today.Date.AddDays(1 - days), DateTimeKind.Unspecified);
        return new(first.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), DayStarts(first, days, zone ?? TimeZoneInfo.Local));
    }

    private static long[] DayStarts(DateTime first, int days, TimeZoneInfo zone)
    {
        var starts = new long[days + 1];
        // Advance the local date, never the UTC timestamp. A day may span 23 or 25 hours.
        for (var index = 0; index < starts.Length; index++) starts[index] = Midnight(first.AddDays(index), zone);
        return starts;
    }

    private static long Midnight(DateTime local, TimeZoneInfo zone)
    {
        // When midnight repeats, the larger offset gives the first occurrence.
        var offset = zone.GetUtcOffset(local);
        if (zone.IsAmbiguousTime(local))
        {
            var offsets = zone.GetAmbiguousTimeOffsets(local);
            offset = offsets[0] > offsets[1] ? offsets[0] : offsets[1];
        }
        return new DateTimeOffset(local, offset).ToUnixTimeMilliseconds();
    }
}
