using System;
using System.Collections.Generic;
using System.Linq;

namespace Canabicultarr.Prototype;

internal static class ConnectedStatus
{
    public static string Pending(ConnectionState state, IReadOnlyDictionary<string, string> labels)
    {
        var total = $"{labels["pending"]} · {state.Pending}";
        if (state.PendingBreakdown is not { Count: > 0 } breakdown) return total;
        var parts = breakdown.Where(pair => pair.Value > 0 && labels.ContainsKey(pair.Key))
            .Select(pair => $"{labels[pair.Key]} {pair.Value}");
        var summary = string.Join(" · ", parts);
        return summary.Length > 0 ? total + "\n" + summary : total;
    }

    public static string? Catalog(ConnectedMedia media, IReadOnlyDictionary<string, string> labels, Func<long, string> timestamp)
    {
        var lines = new List<string>(2);
        if (media.CatalogSyncedAt is long sync) lines.Add(labels["catalogLastSync"] + " · " + timestamp(sync));
        if (media.CatalogExpiresAt is long expiry) lines.Add(labels["catalogAccessUntil"] + " · " + timestamp(expiry));
        return lines.Count == 0 ? null : string.Join("\n", lines);
    }

    public static string FactValue(PlantFact fact, IReadOnlyDictionary<string, string> labels, Func<long, string>? timestamp = null)
    {
        var time = fact.Time is long ms ? timestamp?.Invoke(ms) : null;
        var values = new[] { fact.Value, time }.Where(value => !string.IsNullOrWhiteSpace(value));
        return string.Join(" · ", values.Concat(fact.Terms.Where(labels.ContainsKey).Select(key => labels[key])));
    }

    private static string? Value(PhotoTarget plant, string key, IReadOnlyDictionary<string, string> labels) =>
        plant.Facts?.FirstOrDefault(fact => fact.Label == key) is { } fact ? FactValue(fact, labels) : null;

    public static string PlantRow(PhotoTarget plant, IReadOnlyDictionary<string, string> labels, Func<long, string> timestamp)
    {
        var status = Plant(plant, labels);
        var action = Value(plant, "nextStageAction", labels);
        if (plant.StageDueAt is not long due)
            return string.IsNullOrEmpty(action) ? status : $"{labels["nextStageAction"]} · {action}\n{status}";
        var deadline = labels[plant.IsStageDue ? "filterStageDue" : "stageDue"];
        var title = string.IsNullOrEmpty(action) ? deadline : $"{action} · {deadline}";
        return $"{title} · {timestamp(due)}\n{status}";
    }

    public static string Plant(PhotoTarget plant, IReadOnlyDictionary<string, string> labels)
    {
        var keys = (plant.AccessLabels ?? []).Where(labels.ContainsKey).ToArray();
        var access = string.Join(" · ", keys.Select(key => labels[key]));
        if (keys.Length == 0) access = labels["plantReadOnly"];
        else if (!keys.Contains("plantReadOnly")) access = labels["plantAllowedActions"] + " · " + access;
        if (plant.WateringDue)
        {
            var watering = labels["connectedWatering"];
            var plan = Value(plant, "plannedWatering", labels);
            if (!string.IsNullOrEmpty(plan)) watering += " · " + plan;
            access = watering + "\n" + access;
        }
        if (plant.PendingCount <= 0) return access;
        var pending = $"{labels["pending"]} · {plant.PendingCount}";
        if (plant.PausedCount > 0) pending += $" ({labels["pendingPaused"]} · {plant.PausedCount})";
        return access + "\n" + pending;
    }
}
