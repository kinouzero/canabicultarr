using System;
using System.Collections.Generic;
using System.Linq;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private Grid CountSummary(out string summary, params (string Key, long Count, bool Warning)[] metrics)
    {
        var grid = new Grid { ColumnSpacing = 8, RowSpacing = 6, Margin = new Thickness(0, 4, 0, 0) };
        var parts = new List<string>();
        foreach (var (key, count, warning) in metrics)
        {
            var name = labels[key];
            var value = count.ToString("N0");
            parts.Add($"{name} · {value}");
            var tile = new StackPanel { Spacing = 2 };
            var number = new Grid { ColumnSpacing = 4, HorizontalAlignment = HorizontalAlignment.Center };
            if (warning)
            {
                number.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                number.ColumnDefinitions.Add(new ColumnDefinition());
                number.Children.Add(new FontIcon { Glyph = "\uE7BA", FontSize = 14 });
            }
            var text = new TextBlock
            {
                Text = value, FontSize = 17, FontWeight = warning ? FontWeights.Bold : FontWeights.SemiBold,
                TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center
            };
            if (warning) Grid.SetColumn(text, 1);
            number.Children.Add(text);
            tile.Children.Add(number);
            tile.Children.Add(new TextBlock
            {
                Text = name, FontSize = 12, TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center
            });
            grid.Children.Add(tile);
        }
        summary = string.Join(", ", parts);
        SitesWindow.ArrangeColumns(grid, 2);
        var columns = metrics.Length;
        grid.SizeChanged += (_, e) => SitesWindow.ArrangeColumns(grid, e.NewSize.Width >= 380 ? columns : e.NewSize.Width >= 170 ? 2 : 1);
        return grid;
    }

    private static readonly (Color Light, Color Dark)[] ChartColors =
    [
        (Color.FromArgb(255, 17, 115, 91), Color.FromArgb(255, 78, 210, 169)),
        (Color.FromArgb(255, 48, 96, 182), Color.FromArgb(255, 130, 177, 255)),
        (Color.FromArgb(255, 163, 91, 13), Color.FromArgb(255, 249, 183, 85)),
        (Color.FromArgb(255, 122, 67, 170), Color.FromArgb(255, 200, 156, 255)),
        (Color.FromArgb(255, 169, 57, 78), Color.FromArgb(255, 255, 141, 160)),
        (Color.FromArgb(255, 15, 113, 141), Color.FromArgb(255, 99, 202, 228))
    ];

    private sealed record ChartItem(string Label, long Count)
    {
        public SolidColorBrush Brush { get; } = new();
        public string Caption => $"{Label} · {Count:N0}";
    }

    private static void BindColors(FrameworkElement owner, params SolidColorBrush[] brushes)
    {
        void ApplyTheme()
        {
            for (var index = 0; index < brushes.Length; index++)
            {
                var palette = ChartColors[index % ChartColors.Length];
                brushes[index].Color = owner.ActualTheme == ElementTheme.Dark ? palette.Dark : palette.Light;
            }
        }
        ApplyTheme();
        owner.ActualThemeChanged += (_, _) => ApplyTheme();
    }

    private static Grid ReadingTrend(double?[] values)
    {
        var chart = new Grid { Height = 48, ColumnSpacing = 1 };
        var brush = new SolidColorBrush();
        BindColors(chart, brush);
        for (var index = 0; index < values.Length; index++)
        {
            chart.ColumnDefinitions.Add(new ColumnDefinition());
            if (values[index] is not double value) continue;
            var bar = new Border
            {
                Background = brush, CornerRadius = new CornerRadius(2), MaxWidth = 16,
                Height = 2 + 46 * Math.Clamp(value, 0, 1), VerticalAlignment = VerticalAlignment.Bottom
            };
            Grid.SetColumn(bar, index);
            chart.Children.Add(bar);
        }
        AutomationProperties.SetAccessibilityView(chart, Microsoft.UI.Xaml.Automation.Peers.AccessibilityView.Raw);
        return chart;
    }

    private static Grid ChartBar(ChartItem[] items, long? peak = null)
    {
        var bar = new Grid { Height = 10, ColumnSpacing = peak == null ? 2 : 0 };
        foreach (var item in items)
        {
            if (item.Count <= 0) continue;
            var segment = new Border { Background = item.Brush, CornerRadius = new CornerRadius(2) };
            ToolTipService.SetToolTip(segment, item.Caption);
            Grid.SetColumn(segment, bar.ColumnDefinitions.Count);
            bar.ColumnDefinitions.Add(new ColumnDefinition
            {
                Width = new GridLength(item.Count, GridUnitType.Star), MinWidth = peak == null ? 2 : 0
            });
            bar.Children.Add(segment);
        }
        if (peak == null) return bar;

        // Reserve the unused share of the busiest day. Empty days keep a visible track.
        var remaining = peak.Value - items.Sum(item => item.Count);
        if (remaining > 0)
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(remaining, GridUnitType.Star) });
        var track = new Border { Background = items[0].Brush, Opacity = 0.15, CornerRadius = new CornerRadius(2) };
        return new Grid { Children = { track, bar } };
    }

    private static Grid ChartLegend(ChartItem[] items, bool compact = false)
    {
        var legend = new Grid { ColumnSpacing = compact ? 6 : 12, RowSpacing = 4 };
        foreach (var item in items)
        {
            var entry = new Grid { ColumnSpacing = 5 };
            entry.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            entry.ColumnDefinitions.Add(new ColumnDefinition());
            entry.Children.Add(new Border { Background = item.Brush, Width = 9, Height = 9, CornerRadius = new CornerRadius(2) });
            var text = new TextBlock
            {
                Text = compact ? item.Count.ToString("N0") : item.Caption,
                FontSize = 12, TextWrapping = TextWrapping.Wrap
            };
            if (compact) ToolTipService.SetToolTip(entry, item.Caption);
            Grid.SetColumn(text, 1);
            entry.Children.Add(text);
            legend.Children.Add(entry);
        }
        SitesWindow.ArrangeColumns(legend, compact ? items.Length : 1);
        if (!compact && items.Length > 1)
            legend.SizeChanged += (_, e) => SitesWindow.ArrangeColumns(legend,
                e.NewSize.Width >= 360 && items.Length == 3 ? 3 : e.NewSize.Width >= 320 ? 2 : 1);
        return legend;
    }

    private StackPanel StageSummary(StageSlice[] stages, out string summary)
    {
        var items = stages.Select(stage => new ChartItem(Label(stage.Stage), stage.Count)).ToArray();
        var panel = new StackPanel { Spacing = 6, Margin = new Thickness(0, 4, 0, 0) };
        BindColors(panel, items.Select(item => item.Brush).ToArray());
        panel.Children.Add(ChartBar(items));
        panel.Children.Add(ChartLegend(items));
        summary = string.Join(", ", items.Select(item => item.Caption));
        return panel;
    }

    private FrameworkElement ActivitySummary(ActivityDay day, string date, out string summary)
    {
        ChartItem[] items =
        [
            new(labels["activityWaterings"], day.Waterings),
            new(labels["maintenance"], day.Maintenance),
            new(labels["activityTransitions"], day.Transitions)
        ];
        summary = string.Join(", ", items.Select(item => item.Caption));
        var legend = ChartLegend(items, day.Day.Length > 0);
        BindColors(legend, items.Select(item => item.Brush).ToArray());
        if (day.Day.Length == 0) return legend;

        var header = new Grid { ColumnSpacing = 8 };
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.Children.Add(new TextBlock
        {
            Text = date, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap
        });
        Grid.SetColumn(legend, 1);
        header.Children.Add(legend);
        return new StackPanel { Spacing = 6, Children = { header, ChartBar(items, day.Peak) } };
    }
}
