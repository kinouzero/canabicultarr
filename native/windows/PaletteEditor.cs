using System;
using System.Linq;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    // Reuse the About dialog so a connected session and any unsaved fields remain mounted.
    private StackPanel PaletteEditor(Action close)
    {
        var panel = new StackPanel { Spacing = 12 };
        panel.Children.Add(new TextBlock { Text = labels["paletteEdit"], FontSize = 18, TextWrapping = TextWrapping.Wrap });
        panel.Children.Add(new TextBlock { Text = labels["paletteHint"], TextWrapping = TextWrapping.Wrap });
        var inputs = new TextBox[6];
        var previews = new Border[2];
        string[] names = ["paletteAccent", "paletteCanvas", "paletteSurface"];
        for (int mode = 0; mode < previews.Length; mode++)
        {
            string title = labels[mode == 0 ? "themeLight" : "themeDark"];
            panel.Children.Add(new TextBlock { Text = title, FontSize = 16 });
            var row = new Grid { ColumnSpacing = 8 };
            for (int column = 0; column < names.Length; column++)
            {
                var name = labels[names[column]];
                var input = new TextBox
                {
                    Header = new TextBlock { Text = name, TextWrapping = TextWrapping.Wrap },
                    IsSpellCheckEnabled = false, IsTextPredictionEnabled = false, PlaceholderText = "#RRGGBB"
                };
                AutomationProperties.SetName(input, title + " · " + name);
                inputs[mode * 3 + column] = input;
                row.ColumnDefinitions.Add(new ColumnDefinition());
                Grid.SetColumn(input, column);
                row.Children.Add(input);
            }
            panel.Children.Add(row);
            previews[mode] = new Border { Padding = new Thickness(10), CornerRadius = new CornerRadius(8) };
            panel.Children.Add(previews[mode]);
        }

        var error = new InfoBar { Severity = InfoBarSeverity.Error, IsClosable = false };
        panel.Children.Add(error);
        var actions = new Grid { ColumnSpacing = 8 };
        Button Command(string key)
        {
            var button = new Button
            {
                Content = new TextBlock { Text = labels[key], TextWrapping = TextWrapping.Wrap },
                HorizontalAlignment = HorizontalAlignment.Stretch
            };
            AutomationProperties.SetName(button, labels[key]);
            Grid.SetColumn(button, actions.ColumnDefinitions.Count);
            actions.ColumnDefinitions.Add(new ColumnDefinition());
            actions.Children.Add(button);
            return button;
        }
        var reset = Command("paletteReset");
        var cancel = Command("cancel");
        var save = Command("save");
        panel.Children.Add(actions);
        bool updating = false;
        bool Preview(out PaletteColors colors)
        {
            var problem = PaletteColors.Validate(inputs.Select(field => field.Text).ToArray(), out colors);
            save.IsEnabled = problem == null;
            error.IsOpen = problem != null;
            if (problem != null)
            {
                error.Message = labels[problem];
                return false;
            }
            ShowPreview(previews[0], colors.Light);
            ShowPreview(previews[1], colors.Dark);
            return true;
        }
        void SetFields(PaletteColors colors)
        {
            updating = true;
            var fields = colors.Values;
            for (int i = 0; i < fields.Length; i++) inputs[i].Text = fields[i];
            updating = false;
            Preview(out _);
        }
        SetFields(preferences.Palette.Colors);
        foreach (var input in inputs)
            input.TextChanged += (_, _) => { if (!updating) Preview(out _); };
        reset.Click += (_, _) => SetFields(PaletteColors.Botanical);
        cancel.Click += (_, _) => close();
        save.Click += (_, _) =>
        {
            if (!Preview(out var colors)) return;
            if (!preferences.Palette.SaveCustom(colors))
            {
                error.Message = labels["storageUnavailable"];
                error.IsOpen = true;
                return;
            }
            palette.Apply(preferences.Palette);
            close();
        };
        return panel;
    }

    private void ShowPreview(Border canvas, PaletteMode mode)
    {
        static SolidColorBrush Brush(int color) => new(DesktopPalette.Rgb(color));
        canvas.Background = Brush(mode.Canvas);
        var accent = new Border
        {
            Background = Brush(mode.DisplayAccent), Padding = new Thickness(10, 4, 10, 4),
            CornerRadius = new CornerRadius(4),
            Child = new TextBlock { Text = labels["paletteAccent"], Foreground = Brush(mode.OnAccent) }
        };
        Grid.SetColumn(accent, 1);
        canvas.Child = new Border
        {
            Background = Brush(mode.Surface), Padding = new Thickness(8),
            BorderThickness = new Thickness(1), BorderBrush = Brush(mode.Border), CornerRadius = new CornerRadius(6),
            Child = new Grid
            {
                ColumnDefinitions = { new ColumnDefinition(), new ColumnDefinition { Width = GridLength.Auto } },
                Children =
                {
                    new TextBlock { Text = labels["palettePreview"], Foreground = Brush(mode.Text),
                        VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap },
                    accent
                }
            }
        };
    }
}
