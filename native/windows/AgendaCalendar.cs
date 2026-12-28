using System;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly Button siteAgenda = new();
    private readonly StackPanel agendaPanel = new() { Spacing = 8 };
    private readonly Grid agendaAlerts = new() { ColumnSpacing = 12 };
    private ScheduleCalendar calendar = null!;
    private readonly SelectorBar agendaMode = new();
    private bool resettingAgenda;
    private bool AgendaHistory => agendaMode.SelectedItem?.Tag is "agendaHistory";
    private DateTime calendarAnchor = DateTime.Today;
    private bool ShowMonth => calendar.ShowMonth;

    private void ConfigureCalendar()
    {
        IconButton(siteAgenda, "agendaSite", Symbol.Calendar);
        siteAgenda.Click += (_, _) =>
        {
            if (section != Section.Plants || context == null || active != null || SelectingRecords) return;
            parents.Push((section, context, page));
            Navigate(Section.Agenda, context, 1);
        };

        day.PlaceholderText = labels["chooseDay"];
        day.MinWidth = 0;
        day.HorizontalAlignment = HorizontalAlignment.Stretch;
        AutomationProperties.SetName(day, labels["chooseDay"]);
        allDays.Content = labels["allDays"];
        allDays.IsEnabled = false;
        allDays.Click += (_, _) => day.Date = null;
        day.DateChanged += (_, _) =>
        {
            allDays.IsEnabled = day.Date.HasValue;
            if (day.Date is { } selected)
            {
                var period = LocalValues.CalendarDays(calendarAnchor, ShowMonth);
                if (selected.Date < period.First || selected.Date >= period.First.AddDays(period.Starts.Length - 1))
                    calendarAnchor = selected.Date;
            }
            if (section == Section.Agenda && !resettingAgenda) _ = Load(1);
        };

        calendar = new ScheduleCalendar(labels);
        calendar.ModeChanged += () =>
        {
            calendarAnchor = day.Date?.Date ?? calendarAnchor;
            _ = Load(1);
        };
        calendar.Shift += delta =>
        {
            calendarAnchor = calendar.Move(calendarAnchor, delta);
            if (day.Date.HasValue) day.Date = null;
            else _ = Load(1);
        };
        calendar.Today += () =>
        {
            calendarAnchor = DateTime.Today;
            if (day.Date?.Date == calendarAnchor) _ = Load(1);
            else day.Date = DateTimeOffset.Now;
        };
        calendar.DayPressed += date => day.Date = date == day.Date?.Date ? null : new DateTimeOffset(date);
        var navigation = calendar.Navigation;
        var toolbar = new Grid { ColumnSpacing = 8, Children = { navigation, day, allDays } };
        toolbar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        toolbar.ColumnDefinitions.Add(new ColumnDefinition());
        toolbar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        toolbar.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        toolbar.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        Grid.SetColumn(day, 1);
        Grid.SetColumn(allDays, 2);
        toolbar.SizeChanged += (_, e) =>
        {
            var stack = e.NewSize.Width < 655;
            Grid.SetColumnSpan(navigation, stack ? 3 : 1);
            Grid.SetRow(day, stack ? 1 : 0);
            Grid.SetRow(allDays, stack ? 1 : 0);
            Grid.SetColumn(day, stack ? 0 : 1);
            Grid.SetColumnSpan(day, stack ? 2 : 1);
            toolbar.RowSpacing = stack ? 6 : 0;
        };
        foreach (var key in new[] { "agendaPlanned", "agendaHistory" })
            agendaMode.Items.Add(NativeTab.Create(key, labels[key], key));
        agendaMode.SelectedItem = agendaMode.Items[0];
        AutomationProperties.SetName(agendaMode, labels["agenda"]);
        agendaPanel.Children.Add(agendaMode);
        agendaPanel.Children.Add(toolbar);
        agendaPanel.Children.Add(calendar.Title);
        agendaPanel.Children.Add(calendar.Days);
        agendaAlerts.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        agendaAlerts.ColumnDefinitions.Add(new ColumnDefinition());
        Grid.SetColumn(alertHint, 1);
        alertHint.VerticalAlignment = VerticalAlignment.Center;
        agendaAlerts.Children.Add(alertSwitch);
        agendaAlerts.Children.Add(alertHint);
        agendaPanel.Children.Add(agendaAlerts);
        agendaMode.SelectionChanged += (_, _) =>
        {
            if (section != Section.Agenda) return;
            ClearRows();
            PrepareAgenda();
            page = 1;
            hasNext = false;
            if (!resettingAgenda) _ = Load(1);
        };
    }

    private void PrepareAgenda()
    {
        // Notification preferences cover the whole profile, even when viewing one site.
        agendaAlerts.Visibility = context == null && !AgendaHistory ? Visibility.Visible : Visibility.Collapsed;
        calendar.Clear();
    }

    private void ShowCalendar(DateTime first, long[] counts, bool history) =>
        calendar.Show(first, counts, labels[history ? "agendaActivityCount" : "pendingCount"],
            calendarAnchor, day.Date?.Date, day.MinDate.Date, day.MaxDate.Date);
}
