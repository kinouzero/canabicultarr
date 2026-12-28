using System;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace Canabicultarr.Prototype;

internal static class InventoryCards
{
    internal static string TypeName(string kind, string label) => LocalValues.WithIcon(kind switch
    {
        "stockSeed" or "serverTypeSeeds" => "🌰",
        "stockPot" or "serverTypeContainer" => "🪴",
        "stockFertilizer" or "serverTypeFertilizer" => "💧",
        "stockSoil" or "serverTypeSubstrate" => "🌱",
        _ => "📦"
    }, label);

    internal static StackPanel Item(string type, string name, string amount, string? detail = null,
        string? status = null, bool warning = false, bool selectable = false)
    {
        var info = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        if (type.Length > 0) info.Children.Add(new TextBlock
        {
            Text = type, FontSize = 12, TextWrapping = TextWrapping.Wrap, Opacity = 0.85
        });
        info.Children.Add(new TextBlock
        {
            Text = name, FontSize = 16, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap,
            IsTextSelectionEnabled = selectable
        });
        var header = new Grid { ColumnSpacing = 12, Children = { info } };
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        if (amount.Length > 0)
        {
            var counter = new Border
            {
                Padding = new Thickness(10, 6, 10, 6), CornerRadius = new CornerRadius(8),
                VerticalAlignment = VerticalAlignment.Center, MaxWidth = 160,
                Background = new SolidColorBrush(warning ? Color.FromArgb(42, 223, 141, 30) : Color.FromArgb(35, 91, 152, 100)),
                Child = new TextBlock
                {
                    Text = amount, FontSize = 17, FontWeight = FontWeights.SemiBold,
                    TextAlignment = TextAlignment.Right, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = selectable
                }
            };
            header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            counter.HorizontalAlignment = HorizontalAlignment.Right;
            Grid.SetColumn(counter, 1);
            header.Children.Add(counter);
            header.SizeChanged += (_, e) =>
            {
                var stacked = e.NewSize.Width < 300;
                Grid.SetColumnSpan(info, stacked ? 2 : 1);
                Grid.SetColumn(counter, stacked ? 0 : 1);
                Grid.SetColumnSpan(counter, stacked ? 2 : 1);
                Grid.SetRow(counter, stacked ? 1 : 0);
                header.RowSpacing = stacked ? 8 : 0;
            };
        }
        var card = new StackPanel { Spacing = 8, Children = { header } };
        if (!string.IsNullOrWhiteSpace(detail))
            card.Children.Add(new TextBlock { Text = detail, TextWrapping = TextWrapping.Wrap, Opacity = 0.85, IsTextSelectionEnabled = selectable });
        if (!string.IsNullOrWhiteSpace(status))
            card.Children.Add(new TextBlock
            {
                Text = warning ? "⚠ " + status : status, TextWrapping = TextWrapping.Wrap, FontWeight = FontWeights.SemiBold
            });
        return card;
    }

    internal static StackPanel Movement(WorkspaceRow row, string label)
    {
        var type = row.Label switch
        {
            "stockIn" or "serverReceiveStock" => "↙",
            "stockOut" or "serverIssueStock" => "↗",
            "serverTransferStock" => "⇄",
            _ => "≡"
        };
        var date = row.At is long stamp ? DateTimeOffset.FromUnixTimeMilliseconds(stamp).LocalDateTime.ToString("g") : "";
        var amount = row.Label switch
        {
            "stockIn" => "+" + row.Name,
            "stockOut" => "−" + row.Name,
            _ => row.Name
        };
        return Item(date, LocalValues.WithIcon(type, label), amount, row.Detail);
    }
}
