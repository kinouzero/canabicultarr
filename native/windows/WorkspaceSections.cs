using System;
using System.Collections.Generic;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private (Control Editor, Func<string> Read) SectionPicker(WorkspaceField field, string initial)
    {
        var layout = new OverviewSections(field.Options, initial);
        var rows = new List<(ToggleSwitch Toggle, TextBlock Title, Button Up, Button Down)>();
        var panel = new StackPanel { Spacing = 6 };
        panel.Children.Add(new TextBlock { Text = labels["overviewHint"], TextWrapping = TextWrapping.Wrap });
        var reset = new Button
        {
            Content = labels["restoreDefaults"], Margin = new Thickness(0, 0, 0, 4)
        };
        panel.Children.Add(reset);

        void Refresh()
        {
            for (var i = 0; i < rows.Count; i++)
            {
                var (toggle, title, up, down) = rows[i];
                var section = layout.Items[i];
                var name = section.Option.Caption(labels);
                title.Text = name;
                toggle.IsOn = section.Visible;
                AutomationProperties.SetName(toggle, name);
                AutomationProperties.SetName(up, $"{labels["moveUp"]} · {name}");
                AutomationProperties.SetName(down, $"{labels["moveDown"]} · {name}");
            }
        }

        void ReadVisibility()
        {
            for (var i = 0; i < rows.Count; i++) layout.Items[i].Visible = rows[i].Toggle.IsOn;
        }

        void Move(int from, int to)
        {
            ReadVisibility();
            layout.Move(from, to);
            Refresh();
            Control target = to < from ? rows[to].Up : rows[to].Down;
            if (!target.IsEnabled) target = rows[to].Toggle;
            target.Focus(FocusState.Programmatic);
            target.StartBringIntoView();
        }

        Button Arrow(string glyph, string label, bool enabled)
        {
            var button = new Button
            {
                Content = new FontIcon { Glyph = glyph, FontSize = 16 }, IsEnabled = enabled, Padding = new Thickness(6)
            };
            ToolTipService.SetToolTip(button, labels[label]);
            return button;
        }

        for (var i = 0; i < layout.Items.Count; i++)
        {
            var index = i;
            var toggle = new ToggleSwitch
            {
                OnContent = "", OffContent = "", MinWidth = 0, VerticalAlignment = VerticalAlignment.Center
            };
            AutomationProperties.SetPositionInSet(toggle, index + 1);
            AutomationProperties.SetSizeOfSet(toggle, layout.Items.Count);
            var title = new TextBlock { TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
            var up = Arrow("\uE74A", "moveUp", index > 0);
            var down = Arrow("\uE74B", "moveDown", index + 1 < layout.Items.Count);
            up.Click += (_, _) => Move(index, index - 1);
            down.Click += (_, _) => Move(index, index + 1);
            rows.Add((toggle, title, up, down));

            var line = new Grid { ColumnSpacing = 6 };
            foreach (var child in new FrameworkElement[] { toggle, title, up, down })
            {
                Grid.SetColumn(child, line.ColumnDefinitions.Count);
                line.ColumnDefinitions.Add(new ColumnDefinition
                {
                    Width = child == title ? new GridLength(1, GridUnitType.Star) : GridLength.Auto
                });
                line.Children.Add(child);
            }
            panel.Children.Add(line);
        }
        reset.Click += (_, _) => { layout.Reset(); Refresh(); };
        Refresh();
        var editor = new ContentControl
        {
            Content = panel, IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        return (editor, () =>
        {
            ReadVisibility();
            return layout.Value;
        });
    }
}
