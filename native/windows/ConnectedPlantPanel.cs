using System;
using System.Collections.Generic;
using System.Linq;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private ConnectedPlantBrowser plantBrowser = new();
    private ConnectedDirectoryBrowser strainBrowser = new(false);
    private ConnectedDirectoryBrowser locationBrowser = new(true);

    private sealed record BrowserLabels(string Search, string Filter, string Sort, string AlternateSort, string Empty);
    private sealed record BrowserRow(string Id, string Title, string? Detail);
    private sealed record BrowserResults(BrowserRow[] Items, long[] Counts, int Total, int Page, int Pages,
        CalendarTotals? Calendar = null);

    private Action<DirectoryScope> ShowPlantBrowser(ConnectionState state, PhotoTarget[] plants, PhotoTarget? currentPlant)
    {
        var picker = new StackPanel { Spacing = 8 };
        form.Children.Add(picker);

        BrowserResults Load()
        {
            var result = plantBrowser.Browse(plants);
            var counts = result.Counts;
            var rows = result.Items.Select(plant =>
                new BrowserRow(plant.Id, plant.Label, ConnectedStatus.PlantRow(plant, labels, Timestamp)));
            return new(rows.ToArray(), [counts.Total, counts.Active, counts.Planned, counts.Maturation,
                counts.Due, counts.Week, counts.Later, counts.Watering], result.Total, result.Page, result.Pages, counts.Calendar);
        }

        void Select(string id)
        {
            if (currentPlant?.Id == id) return;
            plantBrowser.SelectedId = id;
            Directory(state);
        }

        // Rebuild only this picker. Recreating the full form would discard the import destination.
        void Show(bool expand)
        {
            picker.Children.Clear();
            var deadlines = plantBrowser.DeadlineFilters(plants);
            ShowBrowser(picker, plantBrowser, currentPlant == null ? null : () => labels["changePlant"],
                new("searchPlants", "filterPlants", "sortPlants", "stageDue", "noMatches"),
                ["all", "active", "planned", "maturation", .. deadlines],
                ["filterAll", "filterActive", "planned", "maturation", .. deadlines.Select(key => key == "due" ? "filterStageDue" : key)],
                Load, Select, expand, () => Show(true));
            if (expand) scroll.ChangeView(null, 0, null, true);
        }
        Show(false);
        return scope =>
        {
            plantBrowser.OpenScope(scope);
            Show(true);
        };
    }

    private Button PlantListButton(DirectoryScope scope, Action<DirectoryScope> viewPlants)
    {
        var label = labels[scope.Location ? "catalogViewDirectPlants" : "catalogViewPlants"];
        var button = new Button { Content = label, HorizontalAlignment = HorizontalAlignment.Stretch };
        AutomationProperties.SetName(button, $"{label} · {scope.Entry.Name}");
        button.Click += (_, _) => viewPlants(scope);
        return button;
    }

    private void ShowDirectoryBrowser(ConnectedDirectoryBrowser browser, DirectoryEntry[] entries,
        PhotoTarget[]? plants, Action<DirectoryScope>? viewPlants)
    {
        if (entries.Length == 0) return;
        var title = labels[browser.Locations ? "plantLocation" : "strain"];
        var search = browser.Locations ? "catalogSearchLocation" : "catalogSearchStrain";
        var details = new StackPanel { Spacing = 6 };
        var selected = browser.Selection(entries);
        string Caption() => title + " · " + (selected?.Name ?? entries.Length.ToString());

        BrowserResults Load()
        {
            var result = browser.Browse(entries);
            var counts = browser.Filters.Select(key => (long)result.Counts[key]);
            var rows = result.Items.Select(row =>
            {
                var terms = string.Join(" · ", row.Terms.Select(key => labels[key]));
                var summary = $"{row.Reference} · {labels[browser.CountKey]} · {row.Count}";
                return new BrowserRow(row.Entry.Id, row.Entry.Name, terms.Length == 0 ? summary : terms + "\n" + summary);
            });
            return new(rows.ToArray(), counts.ToArray(), result.Total, result.Page, result.Pages);
        }

        void Details()
        {
            ShowFacts(details, selected?.Facts);
            if (selected == null || viewPlants == null) return;
            var scope = new DirectoryScope(browser.Locations, selected);
            if (!scope.HasPlants(plants)) return;
            details.Children.Add(PlantListButton(scope, viewPlants));
            details.Visibility = Visibility.Visible;
        }

        ShowBrowser(form, browser, Caption, new(search, "catalogFilter", "catalogSort", "catalogMostPlants", "catalogNoMatches"),
            browser.Filters, browser.Filters.Select(key =>
                key == "all" ? (browser.Locations ? "catalogAllLocations" : "filterAll") : key).ToArray(), Load, id =>
            {
                browser.SelectedId = id;
                selected = browser.Selection(entries);
                Details();
            });
        Details();
        form.Children.Add(details);
    }

    private void ShowBrowser(StackPanel host, ConnectedBrowser browser, Func<string>? caption, BrowserLabels keys,
        string[] categories, string[] titles, Func<BrowserResults> load, Action<string> select,
        bool expand = false, Action? resetScope = null)
    {
        var search = new TextBox { PlaceholderText = labels[keys.Search], Text = browser.Search, MaxLength = 240 };
        AutomationProperties.SetName(search, labels[keys.Search]);
        var chooser = new StackPanel { Spacing = 8 };
        var changeTitle = new TextBlock { Text = caption?.Invoke() ?? "", TextWrapping = TextWrapping.Wrap };
        var change = new Button
        {
            Content = changeTitle, HorizontalContentAlignment = HorizontalAlignment.Stretch, HorizontalAlignment = HorizontalAlignment.Stretch
        };
        void ToggleChooser()
        {
            var open = chooser.Visibility == Visibility.Collapsed;
            chooser.Visibility = open ? Visibility.Visible : Visibility.Collapsed;
            changeTitle.Text = open ? labels["cancel"] : caption!();
            if (open)
            {
                ShowPage(browser.Page);
                search.Focus(FocusState.Programmatic);
            }
            else change.Focus(FocusState.Programmatic);
        }
        if (caption != null)
        {
            chooser.Visibility = Visibility.Collapsed;
            host.Children.Add(change);
        }
        host.Children.Add(chooser);

        Button? all = null;
        if (browser is ConnectedPlantBrowser { Scope: { } scope })
        {
            var reference = ConnectedDirectoryBrowser.Reference(scope.Entry);
            var kind = labels.GetValueOrDefault(scope.Kind, labels["plantLocation"]);
            chooser.Children.Add(new TextBlock
            {
                Text = $"{kind} · {scope.Entry.Name} · {reference}", TextWrapping = TextWrapping.Wrap,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold
            });
            all = new Button { Content = labels["catalogAllPlants"], HorizontalAlignment = HorizontalAlignment.Stretch };
            chooser.Children.Add(all);
        }

        Button Icon(string key, Symbol icon)
        {
            var button = new Button { Content = new SymbolIcon(icon) };
            AutomationProperties.SetName(button, labels[key]);
            ToolTipService.SetToolTip(button, labels[key]);
            return button;
        }

        var clear = Icon("clearFilters", Symbol.Clear);
        var filter = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch, MinWidth = 0 };
        AutomationProperties.SetName(filter, labels[keys.Filter]);
        foreach (var key in titles) filter.Items.Add(new ComboBoxItem { Content = labels[key] });
        filter.SelectedIndex = Array.IndexOf(categories, browser.Filter);
        var sort = new ComboBox
        {
            HorizontalAlignment = HorizontalAlignment.Stretch, MinWidth = 0,
            ItemsSource = new[] { labels["sortName"], labels[keys.AlternateSort] },
            SelectedIndex = browser.Sort == keys.AlternateSort ? 1 : 0
        };
        AutomationProperties.SetName(sort, labels[keys.Sort]);
        var fields = new Grid { ColumnSpacing = 8, RowSpacing = 8 };
        fields.ColumnDefinitions.Add(new ColumnDefinition());
        fields.ColumnDefinitions.Add(new ColumnDefinition());
        fields.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        fields.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        fields.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        Grid.SetColumnSpan(search, 2);
        Grid.SetColumn(clear, 2);
        Grid.SetRow(filter, 1);
        Grid.SetRow(sort, 1);
        Grid.SetColumn(sort, 1);
        Grid.SetColumnSpan(sort, 2);
        fields.Children.Add(search);
        fields.Children.Add(clear);
        fields.Children.Add(filter);
        fields.Children.Add(sort);
        chooser.Children.Add(fields);

        var shortcuts = new ToggleButton?[categories.Length];
        var previous = Icon("previous", Symbol.Previous);
        var next = Icon("next", Symbol.Next);
        var summary = new TextBlock { TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
        var navigation = new Grid { ColumnSpacing = 8 };
        navigation.ColumnDefinitions.Add(new ColumnDefinition());
        navigation.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        navigation.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(previous, 1);
        Grid.SetColumn(next, 2);
        navigation.Children.Add(summary);
        navigation.Children.Add(previous);
        navigation.Children.Add(next);
        var results = new StackPanel { Spacing = 6 };
        Action<CalendarTotals?>? renderCalendar = null;

        void ShowPage(int page)
        {
            browser.Page = page;
            var result = load();
            renderCalendar?.Invoke(result.Calendar);
            for (var index = 0; index < titles.Length; index++)
            {
                var title = $"{labels[titles[index]]} · {result.Counts[index]}";
                ((ComboBoxItem)filter.Items[index]).Content = title;
                if (shortcuts[index] is not { } button) continue;
                ((TextBlock)button.Content).Text = title;
                AutomationProperties.SetName(button, title);
                button.IsChecked = categories[index] == browser.Filter;
            }
            summary.Text = result.Total == 0 ? labels[keys.Empty] : labels["connectedMatches"]
                .Replace("{count}", result.Total.ToString()).Replace("{page}", result.Page.ToString())
                .Replace("{pages}", result.Pages.ToString());
            previous.IsEnabled = result.Page > 1;
            next.IsEnabled = result.Page < result.Pages;
            previous.Visibility = next.Visibility = result.Pages > 1 ? Visibility.Visible : Visibility.Collapsed;
            results.Children.Clear();
            foreach (var row in result.Items)
            {
                var info = new StackPanel { Spacing = 4 };
                info.Children.Add(new TextBlock { Text = row.Title, TextWrapping = TextWrapping.Wrap });
                if (row.Detail != null)
                    info.Children.Add(new TextBlock
                    {
                        Text = row.Detail, FontSize = 12, Opacity = 0.8, TextWrapping = TextWrapping.Wrap
                    });
                var choose = new Button
                {
                    Content = info, HorizontalAlignment = HorizontalAlignment.Stretch,
                    HorizontalContentAlignment = HorizontalAlignment.Stretch, Padding = new Thickness(12, 8, 12, 8)
                };
                AutomationProperties.SetName(choose, row.Detail == null ? row.Title : row.Title + " · " + row.Detail);
                choose.Click += (_, _) =>
                {
                    select(row.Id);
                    if (caption != null && change.Parent == host && host.XamlRoot != null) ToggleChooser();
                };
                results.Children.Add(choose);
            }
        }

        var resetting = false;
        void SyncControls()
        {
            resetting = true;
            if (search.Text != browser.Search) search.Text = browser.Search;
            filter.SelectedIndex = Array.IndexOf(categories, browser.Filter);
            sort.SelectedIndex = browser.Sort == keys.AlternateSort ? 1 : 0;
            resetting = false;
            ShowPage(browser.Page);
        }

        void ApplyFilters()
        {
            if (resetting || filter.SelectedIndex < 0 || sort.SelectedIndex < 0) return;
            var category = categories[filter.SelectedIndex];
            var order = sort.SelectedIndex == 1 ? keys.AlternateSort : "sortName";
            if (browser.Search == search.Text && browser.Filter == category && browser.Sort == order) return;
            browser.Search = search.Text;
            if (browser is ConnectedPlantBrowser plants && category != browser.Filter &&
                ConnectedPlantBrowser.Deadlines.Contains(category))
            {
                plants.ToggleDeadline(category);
                SyncControls();
                return;
            }
            browser.Filter = category;
            browser.Sort = order;
            ShowPage(1);
        }

        if (browser is ConnectedPlantBrowser agenda && categories.Contains("connectedWeek"))
        {
            var bar = new Grid { ColumnSpacing = 6, RowSpacing = 6 };
            AutomationProperties.SetName(bar, labels["connectedDeadlines"]);
            foreach (var key in ConnectedPlantBrowser.Deadlines)
            {
                var button = new ToggleButton
                {
                    HorizontalAlignment = HorizontalAlignment.Stretch, VerticalAlignment = VerticalAlignment.Stretch,
                    Padding = new Thickness(4), CornerRadius = new CornerRadius(8), MinWidth = 0,
                    Content = new TextBlock { TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center, FontSize = 12 }
                };
                if (key == "connectedWatering")
                {
                    ToolTipService.SetToolTip(button, labels["connectedWateringHint"]);
                    AutomationProperties.SetHelpText(button, labels["connectedWateringHint"]);
                }
                button.Click += (_, _) =>
                {
                    agenda.ToggleDeadline(key);
                    SyncControls();
                };
                shortcuts[Array.IndexOf(categories, key)] = button;
                bar.Children.Add(button);
            }
            SitesWindow.ArrangeColumns(bar, 4);
            bar.SizeChanged += (_, e) => SitesWindow.ArrangeColumns(bar, e.NewSize.Width >= 400 ? 4 : 2);
            chooser.Children.Add(bar);
            if (agenda.HasCalendar)
                renderCalendar = AddStageCalendar(chooser, agenda, () => ShowPage(1));
        }

        chooser.Children.Add(navigation);
        chooser.Children.Add(results);
        search.TextChanged += (_, _) => ApplyFilters();
        filter.SelectionChanged += (_, _) => ApplyFilters();
        sort.SelectionChanged += (_, _) => ApplyFilters();
        previous.Click += (_, _) => ShowPage(browser.Page - 1);
        next.Click += (_, _) => ShowPage(browser.Page + 1);
        void Reset(object sender, RoutedEventArgs args)
        {
            browser.ResetFilters();
            if (all != null && resetScope != null) resetScope();
            else
            {
                SyncControls();
                search.Focus(FocusState.Programmatic);
            }
        }
        clear.Click += Reset;
        if (all != null) all.Click += Reset;
        if (expand) search.Loaded += (_, _) => search.Focus(FocusState.Programmatic);
        if (caption == null) ShowPage(browser.Page);
        else
        {
            change.Click += (_, _) => ToggleChooser();
            if (expand) ToggleChooser();
        }
    }

    private Action<CalendarTotals?> AddStageCalendar(StackPanel chooser, ConnectedPlantBrowser browser, Action refresh)
    {
        var calendar = new ScheduleCalendar(labels, browser.Calendar?.Month ?? false);
        var hint = new TextBlock { Text = labels["connectedCalendarHint"], TextWrapping = TextWrapping.Wrap, Opacity = 0.8 };
        var section = new Expander
        {
            Header = labels["connectedCalendar"], IsExpanded = browser.Calendar != null,
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Padding = new Thickness(8),
            Content = new StackPanel { Spacing = 8, Children = { hint, calendar.Navigation, calendar.Title, calendar.Days } }
        };
        AutomationProperties.SetName(section, labels["connectedCalendar"]);
        AutomationProperties.SetHelpText(section, hint.Text);
        chooser.Children.Add(section);

        void Change(StageCalendar? value)
        {
            browser.SetCalendar(value);
            refresh();
        }
        section.Expanding += (_, _) =>
        {
            if (browser.Calendar == null) Change(new(DateTime.Today, calendar.ShowMonth));
        };
        section.Collapsed += (_, _) =>
        {
            if (browser.Calendar != null) Change(null);
        };
        calendar.Shift += delta =>
        {
            if (browser.Calendar is { } current)
                Change(new(calendar.Move(current.Anchor, delta), current.Month));
        };
        calendar.Today += () => Change(new(DateTime.Today, calendar.ShowMonth, DateTime.Today));
        calendar.ModeChanged += () =>
        {
            if (browser.Calendar is { } current)
                Change(new(current.Day ?? current.Anchor, calendar.ShowMonth, current.Day));
        };
        calendar.DayPressed += date =>
        {
            if (browser.Calendar is { } current) Change(current.Select(date));
        };

        return totals =>
        {
            section.Visibility = browser.Filter == "connectedWatering" ? Visibility.Collapsed : Visibility.Visible;
            if (browser.Calendar is not { } current || totals == null)
            {
                section.IsExpanded = false;
                return;
            }
            calendar.Show(totals.First, totals.Days, labels["connectedDayCount"], current.Anchor, current.Day,
                DateTime.MinValue.AddYears(1), DateTime.MaxValue.AddYears(-1), includeAdjacent: true);
        };
    }

    private void ShowPlantLink(DirectoryScope link, Action<DirectoryScope>? viewPlants)
    {
        var title = labels[link.Location ? "catalogPlantLocation" : "catalogPlantStrain"];
        var content = new StackPanel { Spacing = 6 };
        ShowFacts(content, link.Entry.Facts);
        content.Children.Insert(0, new TextBlock
        {
            Text = link.Entry.Name, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold
        });
        if (viewPlants != null) content.Children.Add(PlantListButton(link, viewPlants));
        content.Visibility = Visibility.Visible;
        var section = new Expander
        {
            Header = new TextBlock { Text = title, TextWrapping = TextWrapping.Wrap },
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Padding = new Thickness(8), Content = content
        };
        AutomationProperties.SetName(section, $"{title} · {link.Entry.Name} · {ConnectedDirectoryBrowser.Reference(link.Entry)}");
        form.Children.Add(section);
    }

    private void ShowPlantTarget(ConnectionState state, PhotoTarget plant, Action<DirectoryScope> viewPlants)
    {
        var facts = plant.Facts?.Where(fact => fact.Label != "plannedWatering").ToArray();
        if (facts is { Length: > 0 })
        {
            var details = new StackPanel { Spacing = 6 };
            ShowFacts(details, facts);
            form.Children.Add(details);
        }
        else Text(plant.Label);
        Text(ConnectedStatus.Plant(plant, labels));
        if (plant.WateringDue) Text(labels["connectedWateringHint"]);
        if (state.Media is { } media)
            foreach (var link in DirectoryScope.ForPlant(plant, media))
                ShowPlantLink(link, link.HasPlants(media.Plants, plant.Id) ? viewPlants : null);
        if (plant.CanWater) Action("watering", () => EditCare(state, plant, "watering"));
        if (plant.CanMaintain) Action("maintenance", () => EditCare(state, plant, "maintenance"));
        if (plant.CanCopy)
        {
            Action("plantTransfer", () => Transfer(new { kind = "copyPlant", id = plant.Id, version = plant.Version }));
            if (state.Media?.Transfer is { LocationId: null } plan && plan.Id == plant.Id && plan.Version == plant.Version)
                PlantReport(null, plan);
        }
        if (plant.CanAttach)
        {
            Text(labels["photoHint"]);
            Action("attach", () => ChooseFile(new { kind = "addPhoto", id = plant.Id, version = plant.Version }, false));
        }
    }
}
