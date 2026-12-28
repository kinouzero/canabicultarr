using System;
using System.Collections.Generic;
using System.Linq;

namespace Canabicultarr.Prototype;

internal sealed record ConnectedPage<T, TCounts>(T[] Items, TCounts Counts, int Total, int Page, int Pages);

internal abstract class ConnectedBrowser
{
    private const int PageSize = 20;
    public string Search { get; set; } = "";
    public string Filter { get; set; } = "all";
    public string Sort { get; set; } = "sortName";
    public int Page { get; set; } = 1;
    public string? SelectedId { get; set; }

    public virtual void ResetFilters()
    {
        Search = "";
        Filter = "all";
        Sort = "sortName";
        Page = 1;
    }

    protected string SearchTerm => Search.Trim().TrimStart('#').TrimStart();

    // Always resolve permissions and version from the latest authorized catalog.
    protected T? Resolve<T>(T[] entries, Func<T, string> id) where T : class
    {
        if (SelectedId == null) return null;
        var target = entries.FirstOrDefault(entry => id(entry) == SelectedId);
        if (target == null) SelectedId = null;
        return target;
    }

    protected ConnectedPage<T, TCounts> Paginate<T, TCounts>(IOrderedEnumerable<T> rows, int total, TCounts counts)
    {
        var pages = Math.Max(1, (total + PageSize - 1) / PageSize);
        Page = Math.Clamp(Page, 1, pages);
        return new(rows.Skip((Page - 1) * PageSize).Take(PageSize).ToArray(), counts, total, Page, pages);
    }
}

internal sealed record StageCalendar(DateTime Anchor, bool Month = false, DateTime? Day = null)
{
    public StageCalendar Select(DateTime day) => this with { Day = Day == day.Date ? null : day.Date };
}

internal sealed record CalendarTotals(DateTime First, long[] Days);

internal sealed record ConnectedPlantCounts(
    int Total, int Active, int Planned, int Maturation, int Due, int Week, int Later, int Watering,
    CalendarTotals? Calendar = null);

internal sealed record DirectoryScope(bool Location, DirectoryEntry Entry)
{
    public string Kind => Location
        ? Entry.Facts.FirstOrDefault(fact => fact.Label == "catalogKind")?.Terms.FirstOrDefault() ?? "plantLocation"
        : "strain";

    public bool Matches(PhotoTarget plant) =>
        !string.IsNullOrEmpty(Entry.Id) && Entry.Id == (Location ? plant.LocationId : plant.StrainId);

    public bool HasPlants(PhotoTarget[]? plants, string? exceptId = null) =>
        plants?.Any(plant => plant.Id != exceptId && Matches(plant)) == true;

    public static IEnumerable<DirectoryScope> ForPlant(PhotoTarget plant, ConnectedMedia media)
    {
        if (plant.StrainId is { Length: > 0 } strainId &&
            media.Strains.FirstOrDefault(entry => entry.Id == strainId) is { } strain)
            yield return new(false, strain);
        if (plant.LocationId is { Length: > 0 } locationId &&
            media.Locations.FirstOrDefault(entry => entry.Id == locationId) is { } location)
            yield return new(true, location);
    }
}

internal sealed class ConnectedPlantBrowser : ConnectedBrowser
{
    public static readonly string[] Deadlines = ["due", "connectedWeek", "connectedLater", "connectedWatering"];

    public PhotoTarget? Selection(PhotoTarget[] plants) => Resolve(plants, plant => plant.Id);

    public DirectoryScope? Scope { get; private set; }

    public void OpenScope(DirectoryScope scope)
    {
        ResetFilters();
        Scope = scope;
    }

    public void RefreshScope(ConnectedMedia media)
    {
        if (Scope is not { } scope) return;
        var entries = scope.Location ? media.Locations : media.Strains;
        var current = entries.FirstOrDefault(entry => entry.Id == scope.Entry.Id);
        if (current == null || !scope.HasPlants(media.Plants)) ResetFilters();
        else Scope = scope with { Entry = current };
    }

    private PhotoTarget[] Scoped(PhotoTarget[] plants) => Scope is { } scope ? plants.Where(scope.Matches).ToArray() : plants;

    public bool HasCalendar { get; private set; }
    public StageCalendar? Calendar { get; private set; }

    private static bool Dated(PhotoTarget plant) => plant.ScheduleGroup != null && plant.StageDueAt.HasValue;

    public void SetCalendar(StageCalendar? calendar)
    {
        Calendar = HasCalendar && Filter != "connectedWatering" ? calendar : null;
        Page = 1;
    }

    public override void ResetFilters()
    {
        base.ResetFilters();
        Scope = null;
        Calendar = null;
    }

    public string[] DeadlineFilters(PhotoTarget[] plants)
    {
        plants = Scoped(plants);
        HasCalendar = plants.Any(Dated);
        if (!HasCalendar && Calendar != null) SetCalendar(null);
        if (plants.Any(plant => plant.ScheduleGroup != null || plant.WateringDue)) return Deadlines;
        if (Filter is "connectedWeek" or "connectedLater" or "connectedWatering") ToggleDeadline(Filter);
        return ["due"];
    }

    public void ToggleDeadline(string key)
    {
        Filter = Filter == key ? "all" : key;
        if (Filter == "connectedWatering") Calendar = null;
        if (Filter is "due" or "connectedWeek" or "connectedLater") Sort = "stageDue";
        Page = 1;
    }

    public ConnectedPage<PhotoTarget, ConnectedPlantCounts> Browse(PhotoTarget[] plants, TimeZoneInfo? zone = null)
    {
        plants = Scoped(plants);
        var term = SearchTerm;
        bool Matches(string? text) => text?.Contains(term, StringComparison.OrdinalIgnoreCase) == true;
        var matches = term.Length == 0 ? plants : plants.Where(item =>
            Matches(item.Label) || Matches(item.Id) || item.Facts?.Any(fact =>
                (fact.Label is "strain" or "plantLocation") && Matches(fact.Value)) == true).ToArray();
        int Count(string category) => matches.Count(plant => plant.Category == category);
        var counts = new ConnectedPlantCounts(matches.Length, Count("active"), Count("planned"), Count("maturation"),
            matches.Count(plant => plant.IsStageDue), matches.Count(plant => plant.ScheduleGroup == "connectedWeek"),
            matches.Count(plant => plant.ScheduleGroup == "connectedLater"), matches.Count(plant => plant.WateringDue));
        var filtered = matches.Where(plant => Filter switch
        {
            "all" => true,
            "due" => plant.IsStageDue,
            "connectedWeek" or "connectedLater" => plant.ScheduleGroup == Filter,
            "connectedWatering" => plant.WateringDue,
            _ => plant.Category == Filter
        }).ToArray();
        if (Calendar is { } calendar)
        {
            var (first, starts) = LocalValues.CalendarDays(calendar.Anchor, calendar.Month, zone);
            var totals = new long[starts.Length - 1];
            var visible = new List<PhotoTarget>();
            foreach (var plant in filtered)
            {
                if (!Dated(plant) || plant.StageDueAt is not long due || due < starts[0] || due >= starts[^1]) continue;
                // Local midnights can be 23 or 25 hours apart. Each end belongs to the next day.
                var index = Array.BinarySearch(starts, due);
                if (index < 0) index = ~index - 1;
                totals[index]++;
                if (calendar.Day == null || calendar.Day == first.AddDays(index)) visible.Add(plant);
            }
            counts = counts with { Calendar = new(first, totals) };
            filtered = visible.ToArray();
        }
        var ordered = filtered.OrderBy(plant => Sort == "stageDue" ? plant.StageDueAt ?? long.MaxValue : 0)
            .ThenBy(plant => plant.Label, StringComparer.OrdinalIgnoreCase)
            .ThenBy(plant => plant.Id, StringComparer.Ordinal);
        return Paginate(ordered, filtered.Length, counts);
    }
}

internal sealed record DirectoryResult(DirectoryEntry Entry, string Reference, int Count, string[] Terms);

internal sealed class ConnectedDirectoryBrowser(bool locations) : ConnectedBrowser
{
    public bool Locations => locations;
    public string CountKey => locations ? "catalogDirectPlants" : "catalogPlants";
    public string[] Filters { get; } = locations
        ? ["all", "catalogWithPlants", "catalogNoPlants", "journalSite", "catalogRoom", "catalogZone"]
        : ["all", "catalogWithPlants", "catalogNoPlants", "trait_indica", "trait_sativa", "trait_hybrid",
            "trait_triploid", "trait_f1", "trait_feminized", "trait_regular", "trait_auto"];

    public DirectoryEntry? Selection(DirectoryEntry[] entries) => Resolve(entries, entry => entry.Id);

    public static string Reference(DirectoryEntry entry) =>
        entry.Facts.FirstOrDefault(fact => fact.Label == "catalogReference")?.Value ?? "#" + entry.Id[..Math.Min(entry.Id.Length, 8)];

    public ConnectedPage<DirectoryResult, Dictionary<string, int>> Browse(DirectoryEntry[] entries)
    {
        var term = SearchTerm;
        bool Matches(string? text) => text?.Contains(term, StringComparison.OrdinalIgnoreCase) == true;
        var termsKey = locations ? "catalogKind" : "plantTraits";
        var counts = Filters.ToDictionary(key => key, _ => 0);
        var rows = new List<DirectoryResult>();
        foreach (var entry in entries)
        {
            if (term.Length > 0 && !Matches(entry.Name) && !Matches(entry.Id) &&
                !entry.Facts.Any(fact => (fact.Label is "catalogReference" or "catalogParents") && Matches(fact.Value))) continue;

            string? Value(string key) => entry.Facts.FirstOrDefault(fact => fact.Label == key)?.Value;
            int.TryParse(Value(CountKey), out var count);
            var occupancy = count > 0 ? "catalogWithPlants" : "catalogNoPlants";
            var terms = entry.Facts.FirstOrDefault(fact => fact.Label == termsKey)?.Terms ?? [];
            counts["all"]++;
            counts[occupancy]++;
            foreach (var key in terms)
                if (counts.ContainsKey(key)) counts[key]++;
            if (Filter != "all" && Filter != occupancy && !terms.Contains(Filter)) continue;
            rows.Add(new(entry, Reference(entry), count, terms));
        }
        var ordered = rows.OrderByDescending(row => Sort == "catalogMostPlants" ? row.Count : 0)
            .ThenBy(row => row.Entry.Name, StringComparer.OrdinalIgnoreCase)
            .ThenBy(row => row.Entry.Id, StringComparer.Ordinal);
        return Paginate(ordered, rows.Count, counts);
    }
}
