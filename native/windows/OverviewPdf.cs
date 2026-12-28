using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Net;
using System.Text;

namespace Canabicultarr.Prototype;

internal sealed record OverviewPdfLine(string Kind, string Label, string Name, string Value, int[] Bars);

internal sealed record OverviewPdf(string Site, long CreatedAt, string Filename, OverviewPdfLine[][] Pages,
    string Title = "siteOverview")
{
    internal const double Width = 595, Height = 842;
    private const string Head = """
        <!doctype html><html><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
        <style>
        @page { size: 595pt 842pt; margin: 0 }
        * { box-sizing: border-box }
        body { margin: 0; color: #164638; background: white; font: 10pt/1.2 'Segoe UI', sans-serif;
               print-color-adjust: exact; -webkit-print-color-adjust: exact }
        article { width: 595pt; height: 841pt; padding: 28pt 34pt 24pt; display: flex; flex-direction: column }
        article + article { break-before: page }
        header, footer, .row { display: flex; align-items: center; gap: 12pt; justify-content: space-between }
        header { font-size: 15pt; font-weight: 600 }
        header b { font-size: 19pt }
        .row.site { height: 45pt; margin-bottom: 14pt; border-bottom: 1pt solid #abc8bd }
        .site span { font-size: 13pt; font-weight: 600; line-height: 16pt }
        time, footer { font-size: 9pt; color: #46655b }
        footer { margin-top: auto; padding-top: 10pt; border-top: 1pt solid #abc8bd }
        .row { height: 28pt; padding: 0 7pt; border-bottom: .5pt solid #e1ece6 }
        .row.heading { font-weight: 700; background: #e2f1e9; border-radius: 4pt; border: 0 }
        .row span { flex: 1; min-width: 0; overflow-wrap: anywhere; display: -webkit-box;
                    -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow: hidden }
        strong { max-width: 44%; text-align: right; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
                 font-variant-numeric: tabular-nums }
        .chart + strong { flex: 0 0 78pt }
        .chart { flex: 0 0 152pt; display: flex; height: 6pt; background: #eef4f1; border-radius: 3pt; overflow: hidden }
        .trend { flex: 0 0 350pt; height: 21pt; border-radius: 3pt; background: #eef4f1 }
        i { display: inline-block; height: 100%; background: #238363 }
        .blue { background: #316aba }
        .orange { background: #c36c14 }
        .legend { justify-content: flex-start; font-size: 9pt }
        .legend i { width: 7pt; height: 7pt; border-radius: 2pt; margin-right: 4pt }
        </style></head><body>
        """;

    public string Html(IReadOnlyDictionary<string, string> labels, CultureInfo? culture = null)
    {
        if (Pages.Length == 0) throw new InvalidDataException();
        culture ??= CultureInfo.CurrentCulture;
        string Text(string key) => WebUtility.HtmlEncode(labels.GetValueOrDefault(key, key));
        var title = Text(Title);
        var site = WebUtility.HtmlEncode(Site);
        var created = DateTimeOffset.FromUnixTimeMilliseconds(CreatedAt).LocalDateTime.ToString("g", culture);
        var html = new StringBuilder(Head);
        for (var index = 0; index < Pages.Length; index++)
        {
            if (Pages[index].Length > 23) throw new InvalidDataException();
            html.Append($"<article><header><b>Canabicultarr</b>{title}</header>");
            html.Append($"<div class='row site'><span>{site}</span><time>{WebUtility.HtmlEncode(created)}</time></div>");
            foreach (var line in Pages[index])
            {
                if (line.Kind == "legend")
                {
                    html.Append("<div class='row legend'>");
                    html.Append($"<span><i class='blue'></i>{Text("activityWaterings")}</span>");
                    html.Append($"<span><i></i>{Text("maintenance")}</span>");
                    html.Append($"<span><i class='orange'></i>{Text("activityTransitions")}</span></div>");
                    continue;
                }

                var name = line.Name;
                if (line.Kind == "day" && DateOnly.TryParseExact(name, "yyyy-MM-dd", CultureInfo.InvariantCulture,
                    DateTimeStyles.None, out var date)) name = date.ToString("ddd d MMM yyyy", culture);
                var label = line.Label.Length > 0 ? Text(line.Label) : "";
                var encoded = WebUtility.HtmlEncode(name);
                var caption = line.Kind switch
                {
                    "heading" when label.Length > 0 && name.Length > 0 => $"{label} · {encoded}",
                    "reading" when label.Length > 0 => $"{encoded} · {label}",
                    _ => label.Length > 0 ? label : encoded
                };
                var value = line.Value;
                if (decimal.TryParse(value, NumberStyles.AllowDecimalPoint | NumberStyles.AllowLeadingSign,
                    CultureInfo.InvariantCulture, out var number)) value = number.ToString($"N{number.Scale}", culture);
                html.Append(line.Kind == "heading" ? "<div class='row heading'>" : "<div class='row'>");
                html.Append($"<span>{caption}</span>");
                if (line.Kind is "bar" or "day") Chart(html, line);
                if (line.Kind == "trend") Trend(html, line.Bars);
                if (value.Length > 0) html.Append($"<strong>{WebUtility.HtmlEncode(value)}</strong>");
                html.Append("</div>");
            }
            html.Append($"<footer>Canabicultarr<span>{index + 1} / {Pages.Length}</span></footer></article>");
        }
        return html.Append("</body></html>").ToString();
    }

    private static void Trend(StringBuilder html, int[] samples)
    {
        if (samples.Length == 0) return;
        static double Y(int sample) => 19.5 - Math.Clamp(sample, 0, 1000) * 0.018;

        html.Append("<svg class='trend' viewBox='0 0 350 21' width='350pt' height='21pt'>");
        if (samples.Length == 1)
            html.Append(CultureInfo.InvariantCulture, $"<circle cx='175' cy='{Y(samples[0]):0.###}' r='1.5' fill='#238363'/>");
        else
        {
            html.Append("<polyline fill='none' stroke='#238363' stroke-width='1.5' stroke-linejoin='round' stroke-linecap='round' points='");
            for (var index = 0; index < samples.Length; index++)
            {
                var x = 1.5 + 347.0 * index / (samples.Length - 1);
                html.Append(CultureInfo.InvariantCulture, $"{x:0.###},{Y(samples[index]):0.###} ");
            }
            html.Append("'/>");
        }
        html.Append("</svg>");
    }

    private static void Chart(StringBuilder html, OverviewPdfLine line)
    {
        html.Append("<div class='chart'>");
        var available = 1000;
        for (var i = 0; i < line.Bars.Length && i < (line.Kind == "day" ? 3 : 1); i++)
        {
            var width = Math.Clamp(line.Bars[i], 0, available);
            available -= width;
            var color = line.Kind == "bar" ? "" : i switch { 0 => "blue", 1 => "", _ => "orange" };
            html.Append($"<i class='{color}' style='width:{(width / 10m).ToString(CultureInfo.InvariantCulture)}%'></i>");
        }
        html.Append("</div>");
    }
}
