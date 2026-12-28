using System;
using System.Collections.Generic;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace Canabicultarr.Prototype;

internal static class RecordCards
{
    internal const double Width = 328;

    private static readonly Style frame = (Style)XamlReader.Load("""
        <Style xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" TargetType="Border">
            <Setter Property="Padding" Value="12"/>
            <Setter Property="CornerRadius" Value="12"/>
            <Setter Property="BorderThickness" Value="1"/>
            <Setter Property="BorderBrush" Value="{ThemeResource ButtonBorderBrush}"/>
            <Setter Property="Background" Value="{ThemeResource CardBackgroundFillColorDefaultBrush}"/>
        </Style>
        """);

    internal static Border Frame(FrameworkElement child) => new() { Style = frame, Child = child };

    internal static Border Empty(string text, Symbol icon = Symbol.Shop) => Frame(new StackPanel
    {
        Spacing = 12, Margin = new Thickness(0, 12, 0, 12),
        Children =
        {
            new SymbolIcon(icon),
            new TextBlock { Text = text, TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap }
        }
    });

    internal static StackPanel Journal(JournalLine line, FrameworkElement? thumbnail)
    {
        var row = new StackPanel { Tag = line.Entry, Padding = new Thickness(0, 8, 0, 8), Spacing = 8 };
        if (line.StartsDay && line.Time is { } date)
        {
            var day = new TextBlock { Text = date.ToString("d"), FontWeight = FontWeights.SemiBold };
            AutomationProperties.SetHeadingLevel(day, Microsoft.UI.Xaml.Automation.Peers.AutomationHeadingLevel.Level3);
            row.Children.Add(day);
        }
        var body = new Grid { ColumnSpacing = 10 };
        body.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        body.ColumnDefinitions.Add(new ColumnDefinition());
        var glyph = line.Entry.JournalIcon switch
        {
            "water" => "💧", "scissors" => "✂", "pot" => "🪴", "seed" or "sprout" => "🌱", "edit" => "✎",
            "leaf" => "🍃", "harvest" => "🧺", "rack" => "🕸", "jar" => "🫙", "hourglass" => "⏳",
            "archive" => "📦", _ => "📓"
        };
        body.Children.Add(new Border
        {
            VerticalAlignment = VerticalAlignment.Top, CornerRadius = new CornerRadius(16), Width = 32, Height = 32,
            Background = new SolidColorBrush(Color.FromArgb(40, 93, 154, 104)),
            Child = new FontIcon { FontFamily = new FontFamily("Segoe UI Emoji"), Glyph = glyph, FontSize = 16 }
        });
        var content = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        var heading = new Grid { ColumnSpacing = 8 };
        heading.ColumnDefinitions.Add(new ColumnDefinition());
        heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        heading.Children.Add(new TextBlock { Text = line.Title, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap });
        var time = new TextBlock { Text = line.Time?.ToString("t") ?? "", FontSize = 12, Opacity = 0.85 };
        Grid.SetColumn(time, 1);
        heading.Children.Add(time);
        content.Children.Add(heading);
        if (line.Details.Length > 0) content.Children.Add(new TextBlock
        {
            Text = line.Details, FontSize = 12, TextWrapping = TextWrapping.Wrap
        });
        if (line.Text.Length > 0)
        {
            var note = new TextBlock
            {
                Text = line.Text, TextWrapping = TextWrapping.Wrap, MaxLines = 3, TextTrimming = TextTrimming.CharacterEllipsis,
                IsTextSelectionEnabled = true
            };
            ToolTipService.SetToolTip(note, line.Text);
            content.Children.Add(note);
        }
        Grid.SetColumn(content, 1);
        body.Children.Add(content);
        if (thumbnail != null)
        {
            body.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            Grid.SetColumn(thumbnail, 2);
            body.Children.Add(thumbnail);
        }
        body.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var next = new FontIcon { Glyph = "\uE76C", FontSize = 14, Opacity = 0.75 };
        Grid.SetColumn(next, body.ColumnDefinitions.Count - 1);
        body.Children.Add(next);
        row.Children.Add(body);
        AutomationProperties.SetName(row, $"{line.Title} {line.Time:g} {line.Details} {line.Text}");
        return row;
    }

    internal static Grid Title(string nameText, string id)
    {
        var reference = "#" + id[..Math.Min(8, id.Length)];
        var suffix = " · " + reference;
        if (nameText.EndsWith(suffix, StringComparison.Ordinal)) nameText = nameText[..^suffix.Length];
        var title = new Grid { ColumnSpacing = 8 };
        title.ColumnDefinitions.Add(new ColumnDefinition());
        title.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var name = new TextBlock { Text = nameText, FontSize = 18, FontWeight = FontWeights.SemiBold, TextTrimming = TextTrimming.CharacterEllipsis };
        ToolTipService.SetToolTip(name, name.Text);
        title.Children.Add(name);
        var code = new TextBlock { Text = reference, Opacity = 0.7, VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(code, 1);
        title.Children.Add(code);
        title.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var next = new FontIcon { Glyph = "\uE76C", FontSize = 14, Opacity = 0.75 };
        Grid.SetColumn(next, 2);
        title.Children.Add(next);
        return title;
    }

    internal static string Traits(StackPanel card, IReadOnlyDictionary<string, string> labels, IEnumerable<string?> kinds)
    {
        var captions = new List<string>();
        var badges = new Grid { ColumnSpacing = 6, RowSpacing = 4, HorizontalAlignment = HorizontalAlignment.Left };
        foreach (var kind in kinds)
        {
            if (kind == null || !labels.TryGetValue("trait_" + kind, out var label)) continue;
            captions.Add(label);
            var tint = kind switch
            {
                "sativa" => Color.FromArgb(52, 220, 65, 60),
                "indica" => Color.FromArgb(52, 35, 122, 224),
                "hybrid" => Color.FromArgb(52, 223, 167, 28),
                _ => Color.FromArgb(45, 93, 154, 104)
            };
            badges.Children.Add(new Border
            {
                Background = new SolidColorBrush(tint), CornerRadius = new CornerRadius(10),
                Padding = new Thickness(8, 2, 8, 2),
                Child = new TextBlock { Text = label, FontSize = 12, TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center }
            });
        }
        if (badges.Children.Count > 0)
        {
            void Arrange(double width) => SitesWindow.ArrangeColumns(badges,
                Math.Min(badges.Children.Count, Math.Max(1, (int)(width / 105))));
            Arrange(320);
            card.SizeChanged += (_, e) => Arrange(e.NewSize.Width);
            card.Children.Add(badges);
        }
        return string.Join(" · ", captions);
    }

    internal static string Stage(StackPanel card, IReadOnlyDictionary<string, string> labels,
        string key, string name, long? since, long? due, long? lastWatering, int? serverDay = null)
    {
        if (key is "maturation" or "archived") due = null;
        var now = DateTimeOffset.Now;
        var (day, duration) = key == "planned" ? default :
            LocalValues.StageTiming(since, due, now.LocalDateTime, serverDay);
        if (day is int age) name += " · " + LocalValues.StageAge(labels, age, duration);
        card.Children.Add(new TextBlock { Text = name, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap });
        if (duration is int days && day is int current)
        {
            var bar = new ProgressBar { Maximum = days, Value = Math.Min(current, days) };
            AutomationProperties.SetName(bar, name);
            card.Children.Add(bar);
        }
        var summary = new List<string> { name };
        void Date(string label, long? stamp)
        {
            if (stamp == null) return;
            var date = DateTimeOffset.FromUnixTimeMilliseconds(stamp.Value);
            var text = $"{labels[label]} · {date.LocalDateTime:g}";
            if (label == "stageDue" && LocalValues.LateLabel(date, now, labels) is { } delay)
                text = $"{delay} · {text}";
            card.Children.Add(new TextBlock { Text = text, FontSize = 12, TextWrapping = TextWrapping.Wrap });
            summary.Add(text);
        }
        Date("stageDue", due);
        Date("connectedLastWatering", lastWatering);
        return string.Join(" · ", summary);
    }
}
