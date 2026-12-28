using System;
using System.Collections.Generic;
using System.Globalization;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Windows.System;

namespace Canabicultarr.Prototype;

internal sealed class ScheduleCalendar
{
    private readonly IReadOnlyDictionary<string, string> labels;
    private readonly Button previousPeriod = new();
    private readonly Button nextPeriod = new();
    private readonly ComboBox calendarMode = new();
    private DateTime calendarFirst;

    public StackPanel Navigation { get; }
    public Grid Days { get; } = new() { ColumnSpacing = 4, RowSpacing = 4 };
    public TextBlock Title { get; } = new() { FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap };
    public bool ShowMonth => calendarMode.SelectedIndex == 1;
    public event Action<int>? Shift;
    public event Action? Today;
    public event Action? ModeChanged;
    public event Action<DateTime>? DayPressed;

    public ScheduleCalendar(IReadOnlyDictionary<string, string> labels, bool month = false)
    {
        this.labels = labels;
        calendarMode.ItemsSource = new[] { labels["week"], labels["month"] };
        calendarMode.SelectedIndex = month ? 1 : 0;
        AutomationProperties.SetName(calendarMode, labels["calendarView"]);
        calendarMode.SelectionChanged += (_, _) => ModeChanged?.Invoke();
        void Arrow(Button button, string key, Symbol icon, int delta)
        {
            button.Content = new SymbolIcon(icon);
            AutomationProperties.SetName(button, labels[key]);
            ToolTipService.SetToolTip(button, labels[key]);
            button.Padding = new Thickness(8, 4, 8, 4);
            button.Click += (_, _) => Shift?.Invoke(delta);
        }
        Arrow(previousPeriod, "previousPeriod", Symbol.Back, -1);
        Arrow(nextPeriod, "nextPeriod", Symbol.Forward, 1);
        var today = new Button { Content = labels["today"] };
        today.Click += (_, _) => Today?.Invoke();
        Navigation = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 6,
            Children = { previousPeriod, today, nextPeriod, calendarMode }
        };
        Days.SizeChanged += (_, e) =>
        {
            for (var index = 7; index < Days.Children.Count; index++)
                ArrangeDay((StackPanel)((ToggleButton)Days.Children[index]).Content, e.NewSize.Width);
        };
    }

    public DateTime Move(DateTime anchor, int delta) => ShowMonth ? anchor.AddMonths(delta) : anchor.AddDays(delta * 7);

    public void Clear()
    {
        Title.Text = "";
        Days.Children.Clear();
    }

    private static void ArrangeDay(StackPanel day, double width)
    {
        day.Orientation = width < 510 ? Orientation.Vertical : Orientation.Horizontal;
        day.Spacing = width < 510 ? 1 : 8;
    }

    public void Show(DateTime first, long[] counts, string countLabel, DateTime calendarAnchor,
        DateTime? selected, DateTime min, DateTime max, bool includeAdjacent = false)
    {
        var last = first.AddDays(counts.Length - 1);
        previousPeriod.IsEnabled = first > min;
        nextPeriod.IsEnabled = last < max;
        var title = ShowMonth ? calendarAnchor.ToString("Y") : $"{first:d} – {last:d}";
        calendarFirst = first;
        long total = 0;
        if (Days.Children.Count != counts.Length + 7) CreateCalendarCells(counts.Length);
        var today = DateTime.Today;
        for (var index = 0; index < counts.Length; index++)
        {
            var date = first.AddDays(index);
            var button = (ToggleButton)Days.Children[index + 7];
            var content = (StackPanel)button.Content;
            var number = (TextBlock)content.Children[0];
            var count = (InfoBadge)content.Children[1];
            var outsideMonth = ShowMonth && date.Month != calendarAnchor.Month;
            if (!outsideMonth || includeAdjacent) total += counts[index];
            number.Text = date.ToString("%d");
            number.TextDecorations = date == today ? Windows.UI.Text.TextDecorations.Underline : Windows.UI.Text.TextDecorations.None;
            number.FontWeight = date == today ? FontWeights.Bold : FontWeights.Normal;
            count.Value = (int)Math.Min(int.MaxValue, counts[index]);
            count.Visibility = counts[index] == 0 ? Visibility.Collapsed : Visibility.Visible;
            button.IsEnabled = date >= min && date <= max;
            button.IsChecked = selected == date;
            button.Opacity = outsideMonth && button.IsChecked != true ? 0.65 : 1;
            var label = $"{date:D} · {countLabel} · {counts[index]:N0}";
            if (date == today) label = labels["today"] + " · " + label;
            AutomationProperties.SetName(button, label);
            ToolTipService.SetToolTip(button, label);
        }
        Title.Text = $"{title}  ·  {countLabel} · {total:N0}";
        AutomationProperties.SetName(Days, Title.Text);
    }

    private void CreateCalendarCells(int length)
    {
        Days.Children.Clear();
        Days.ColumnDefinitions.Clear();
        for (var index = 0; index < 7; index++)
            Days.Children.Add(new TextBlock
            {
                Text = DateTimeFormatInfo.CurrentInfo.GetAbbreviatedDayName((DayOfWeek)((index + 1) % 7)),
                HorizontalAlignment = HorizontalAlignment.Center, FontSize = 12
            });
        for (var index = 0; index < length; index++)
        {
            var dayIndex = index;
            var button = new ToggleButton
            {
                Padding = new Thickness(1, 3, 1, 3), MinWidth = 0, HorizontalAlignment = HorizontalAlignment.Stretch,
                VerticalAlignment = VerticalAlignment.Stretch,
                Content = new StackPanel
                {
                    Children =
                    {
                        new TextBlock { TextAlignment = TextAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
                        new InfoBadge { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center }
                    }
                }
            };
            ArrangeDay((StackPanel)button.Content, Days.ActualWidth);
            button.Click += (_, _) => DayPressed?.Invoke(calendarFirst.AddDays(dayIndex));
            button.KeyDown += (_, e) =>
            {
                var offset = e.Key switch
                {
                    VirtualKey.Left => -1, VirtualKey.Right => 1,
                    VirtualKey.Up => -7, VirtualKey.Down => 7, _ => 0
                };
                var target = dayIndex + offset;
                if (offset == 0 || target < 0 || target >= length) return;
                e.Handled = ((ToggleButton)Days.Children[target + 7]).Focus(FocusState.Keyboard);
            };
            Days.Children.Add(button);
        }
        SitesWindow.ArrangeColumns(Days, 7);
    }
}
