using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Markup;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private static readonly (string Value, string Key)[] filters =
    [
        ("all", "filterAll"), ("active", "filterActive"), ("planned", "planned"),
        ("due", "filterDue"), ("maturation", "maturation"), ("archived", "archived")
    ];
    private static readonly (string Value, string Key)[] orders =
        [("recent", "sortRecent"), ("name", "sortName"), ("due", "sortDue")];

    private readonly StackPanel dashboard = new() { Spacing = 12 };
    private readonly Grid filterBar = new() { ColumnSpacing = 12, RowSpacing = 12 };
    private readonly TextBox plantSearch = new() { MaxLength = 120 };
    private readonly ComboBox plantOrder = new() { HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly Button resetFilters = new();
    private readonly ToggleButton groupLocations = new() { Content = new SymbolIcon(Symbol.MapPin), IsChecked = true };
    private sealed record GalleryDetail(PlantLocation Location, int Page, string Search, int Filter, int Sort);
    private sealed record GalleryRow(PlantLocation Location, Button Header, FontIcon Chevron, ListView Cards);
    private GalleryDetail? galleryDetail;
    private readonly List<GalleryRow> galleryRows = [];
    private readonly HashSet<PlantLocation> collapsedLocations = [];
    private readonly Button galleryBack = new() { Visibility = Visibility.Collapsed };
    private readonly ItemsPanelTemplate galleryPanel = (ItemsPanelTemplate)XamlReader.Load("""
        <ItemsPanelTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
            <ItemsStackPanel Orientation="Horizontal"/>
        </ItemsPanelTemplate>
        """);
    private readonly Style galleryCard = (Style)XamlReader.Load("""
        <Style xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" TargetType="ListViewItem">
            <Setter Property="HorizontalContentAlignment" Value="Stretch"/>
            <Setter Property="VerticalContentAlignment" Value="Top"/>
            <Setter Property="Margin" Value="0,0,12,4"/>
            <Setter Property="Padding" Value="0"/>
            <Setter Property="CornerRadius" Value="12"/>
            <Setter Property="BorderThickness" Value="1"/>
            <Setter Property="BorderBrush" Value="{ThemeResource ButtonBorderBrush}"/>
            <Setter Property="Background" Value="{ThemeResource CardBackgroundFillColorDefaultBrush}"/>
        </Style>
        """);
    private readonly Button managePlant = new();
    private readonly ProgressRing busyRing = new() { Width = 18, Height = 18, IsActive = false };
    private readonly DispatcherTimer searchTimer = new() { Interval = TimeSpan.FromMilliseconds(240) };
    private readonly List<TextBlock> metrics = [];
    private readonly StackPanel navigation = new()
    {
        Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center, Spacing = 12
    };
    private readonly TextBlock pageNumber = new() { VerticalAlignment = VerticalAlignment.Center };
    private int selectedFilter;
    private bool resettingFilters;

    private void IconButton(Button button, string key, Symbol icon)
    {
        button.Content = new SymbolIcon(icon);
        AutomationProperties.SetName(button, labels[key]);
        ToolTipService.SetToolTip(button, labels[key]);
    }

    private StackPanel Dashboard()
    {
        AutomationProperties.SetName(busyRing, labels["busy"]);
        AutomationProperties.SetName(dashboard, labels["dashboard"]);
        AutomationProperties.SetName(filterBar, labels["filterPlants"]);
        for (var index = 0; index < filters.Length; index++)
        {
            var icon = filters[index].Value switch
            {
                "active" => Symbol.Favorite, "planned" => Symbol.Calendar, "due" => Symbol.Clock,
                "maturation" => Symbol.Accept, "archived" => Symbol.Folder, _ => Symbol.AllApps
            };
            var number = new TextBlock { FontSize = 21, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold };
            metrics.Add(number);
            var tile = new ToggleButton
            {
                Tag = index, IsChecked = index == 0,
                HorizontalAlignment = HorizontalAlignment.Stretch, VerticalAlignment = VerticalAlignment.Stretch,
                Padding = new Thickness(6), CornerRadius = new CornerRadius(8),
                Content = new StackPanel
                {
                    Children =
                    {
                        new StackPanel
                        {
                            Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center,
                            Spacing = 8, Children = { new SymbolIcon(icon), number }
                        },
                        new TextBlock { Text = labels[filters[index].Key], TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center }
                    }
                }
            };
            tile.Click += (_, _) =>
            {
                var value = (int)tile.Tag;
                SelectFilter(selectedFilter == value ? 0 : value);
                _ = Load(1);
            };
            filterBar.Children.Add(tile);
        }
        ArrangeColumns(filterBar, 3);
        filterBar.SizeChanged += (_, e) => ArrangeColumns(filterBar, e.NewSize.Width >= 740 ? 6 : e.NewSize.Width >= 360 ? 3 : 2);
        dashboard.Children.Add(filterBar);

        BindSearch(plantSearch, Section.Plants, "searchPlants");
        BindSearch(strainSearch, Section.Strains, "searchStrains");
        BindSearch(photoSearch, Section.Library, "searchPhotos");
        searchTimer.Tick += (_, _) =>
        {
            if (active != null) return;
            searchTimer.Stop();
            if (!closed && section is Section.Plants or Section.Strains or Section.Library or Section.Explorer or Section.Inventory) _ = Load(1);
        };
        AutomationProperties.SetName(plantOrder, labels["sortPlants"]);
        plantOrder.ItemsSource = orders.Select(order => labels[order.Key]).ToArray();
        plantOrder.SelectedIndex = 0;
        plantOrder.SelectionChanged += (_, _) =>
        {
            if (!resettingFilters && section == Section.Plants && plantOrder.SelectedIndex >= 0) _ = Load(1);
        };
        AutomationProperties.SetName(groupLocations, labels["groupByLocation"]);
        ToolTipService.SetToolTip(groupLocations, labels["groupByLocation"]);
        groupLocations.Click += (_, _) => _ = Load(1);
        galleryBack.Click += async (_, _) => await ReturnToGallery();
        allStrains.Click += async (_, _) => await ClearPlantFilters();
        IconButton(resetFilters, "clearFilters", Symbol.Clear);
        resetFilters.Click += async (_, _) => await ClearPlantFilters();
        var tools = new Grid { ColumnSpacing = 8 };
        tools.ColumnDefinitions.Add(new ColumnDefinition());
        tools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        tools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        tools.Children.Add(Pair(plantSearch, plantOrder));
        Grid.SetColumn(groupLocations, 1);
        groupLocations.VerticalAlignment = VerticalAlignment.Bottom;
        tools.Children.Add(groupLocations);
        Grid.SetColumn(resetFilters, 2);
        resetFilters.VerticalAlignment = VerticalAlignment.Bottom;
        tools.Children.Add(resetFilters);
        dashboard.Children.Add(tools);
        allStrains.Content = labels["catalogAllPlants"];
        strainFilter.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        strainFilter.ColumnDefinitions.Add(new ColumnDefinition());
        strainFilter.Children.Add(allStrains);
        Grid.SetColumn(filteredStrain, 1);
        strainFilter.Children.Add(filteredStrain);
        dashboard.Children.Add(strainFilter);
        dashboard.Children.Add(galleryBack);
        return dashboard;
    }

    private void ClearRows()
    {
        photoGeneration++;
        galleryRows.Clear();
        list.Items.Clear();
        if (section == Section.Plants) list.IsItemClickEnabled = !SelectingRecords;
    }

    private string LocationTitle(PlantLocation location) => location.Room == null
        ? labels["siteLevel"] : Trail(location.Room, location.Zone ?? labels["noZone"]);

    private void UpdateGalleryControls(bool enabled)
    {
        var detail = section == Section.Plants ? galleryDetail : null;
        groupLocations.Visibility = detail == null ? Visibility.Visible : Visibility.Collapsed;
        galleryBack.Visibility = detail == null ? Visibility.Collapsed : Visibility.Visible;
        groupLocations.IsEnabled = galleryBack.IsEnabled = enabled && !SelectingRecords;
        if (detail != null) back.IsEnabled = galleryBack.IsEnabled;
        foreach (var row in galleryRows) UpdateGalleryRow(row, enabled);
    }

    private void UpdateGalleryRow(GalleryRow row, bool enabled)
    {
        // Selection reveals every loaded card without overwriting the user's collapsed locations.
        var expanded = SelectingRecords || !collapsedLocations.Contains(row.Location);
        row.Cards.Visibility = expanded ? Visibility.Visible : Visibility.Collapsed;
        row.Chevron.Glyph = expanded ? "\uE70D" : "\uE76C";
        row.Header.IsEnabled = enabled && !SelectingRecords;
        var caption = labels[expanded ? "collapse" : "expand"] + " · " + AutomationProperties.GetName(row.Cards);
        AutomationProperties.SetName(row.Header, caption);
        ToolTipService.SetToolTip(row.Header, caption);
        if (row.Cards.Footer is Button all) all.IsEnabled = row.Header.IsEnabled;
    }

    private async Task ReturnToGallery()
    {
        if (closed || active != null || SelectingRecords || galleryDetail is not { } detail) return;
        galleryDetail = null;
        SetFilters(detail.Search, detail.Filter, detail.Sort);
        ClearRows();
        await Load(detail.Page);
    }

    private async Task ShowWholeLocation(PlantLocation location)
    {
        if (closed || active != null || SelectingRecords || searchTimer.IsEnabled || section != Section.Plants) return;
        galleryDetail = new(location, page, plantSearch.Text, selectedFilter, plantOrder.SelectedIndex);
        var text = labels["plantGalleryBack"] + " · " + LocationTitle(location);
        galleryBack.Content = new TextBlock { Text = text, TextTrimming = TextTrimming.CharacterEllipsis };
        AutomationProperties.SetName(galleryBack, text);
        ToolTipService.SetToolTip(galleryBack, text);
        ClearRows();
        await Load(1);
    }

    private void ShowLocationGroups(LocalRow[] plants)
    {
        list.IsItemClickEnabled = false;
        foreach (var group in plants.GroupBy(plant => new PlantLocation(plant.Room, plant.Zone)))
        {
            var title = LocationTitle(group.Key);
            var count = group.First().LocationTotal ?? group.Count();
            var heading = new Grid { ColumnSpacing = 8 };
            heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            heading.ColumnDefinitions.Add(new ColumnDefinition());
            heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            heading.Children.Add(new SymbolIcon(Symbol.MapPin));
            var name = new TextBlock
            {
                Text = title, FontSize = 16, MaxLines = 2,
                TextWrapping = TextWrapping.Wrap, TextTrimming = TextTrimming.CharacterEllipsis
            };
            Grid.SetColumn(name, 1);
            heading.Children.Add(name);
            var total = new TextBlock { Text = count.ToString("N0"), Opacity = 0.8, VerticalAlignment = VerticalAlignment.Center };
            Grid.SetColumn(total, 2);
            heading.Children.Add(total);
            var chevron = new FontIcon { FontSize = 14, VerticalAlignment = VerticalAlignment.Center };
            Grid.SetColumn(chevron, 3);
            heading.Children.Add(chevron);
            var header = new Button
            {
                Content = heading, HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Stretch, Padding = new Thickness(12, 8, 12, 8),
                CornerRadius = new CornerRadius(8)
            };
            var cards = new ListView
            {
                ItemsPanel = galleryPanel, ItemContainerStyle = galleryCard, IsItemClickEnabled = !SelectingRecords,
                SelectionMode = SelectingRecords ? ListViewSelectionMode.Multiple : ListViewSelectionMode.None
            };
            ScrollViewer.SetHorizontalScrollMode(cards, ScrollMode.Enabled);
            ScrollViewer.SetHorizontalScrollBarVisibility(cards, ScrollBarVisibility.Auto);
            ScrollViewer.SetVerticalScrollMode(cards, ScrollMode.Disabled);
            ScrollViewer.SetVerticalScrollBarVisibility(cards, ScrollBarVisibility.Disabled);
            AutomationProperties.SetName(cards, title + " · " + total.Text);
            cards.ItemClick += (_, args) =>
            {
                if (args.ClickedItem is StackPanel { Tag: LocalRow plant }) OpenRecord(Section.Journal, plant);
            };
            cards.SelectionChanged += RecordSelectionChanged;
            cards.SizeChanged += (_, args) =>
            {
                if (args.NewSize.Width <= 0 || args.NewSize.Width == args.PreviousSize.Width) return;
                // Reserve the selection marker and padding when the window is narrow.
                var width = Math.Clamp(args.NewSize.Width - 56, 232, RecordCards.Width);
                foreach (var panel in cards.Items.OfType<StackPanel>()) panel.Width = width;
            };
            foreach (var plant in group)
            {
                var card = Display(plant);
                card.Width = RecordCards.Width;
                cards.Items.Add(card);
            }
            if (count > cards.Items.Count)
            {
                var all = new Button { Content = $"{labels["plantGalleryAll"]} ({count:N0})", VerticalAlignment = VerticalAlignment.Center };
                AutomationProperties.SetName(all, labels["plantGalleryAll"] + " · " + title + " · " + total.Text);
                all.Click += async (_, _) => await ShowWholeLocation(group.Key);
                cards.Footer = all;
            }
            var row = new GalleryRow(group.Key, header, chevron, cards);
            header.Click += (_, _) =>
            {
                if (active != null || closed || SelectingRecords) return;
                if (!collapsedLocations.Add(row.Location)) collapsedLocations.Remove(row.Location);
                UpdateGalleryRow(row, true);
            };
            galleryRows.Add(row);
            list.Items.Add(new StackPanel { Spacing = 12, Padding = new Thickness(0, 6, 0, 6), Children = { header, cards } });
        }
    }

    private void BindSearch(TextBox search, Section target, string key)
    {
        search.PlaceholderText = labels[key];
        var find = new KeyboardAccelerator
        {
            Key = Windows.System.VirtualKey.F, Modifiers = Windows.System.VirtualKeyModifiers.Control
        };
        find.Invoked += (_, args) =>
        {
            if (section != target) return;
            search.Focus(FocusState.Keyboard);
            search.SelectAll();
            args.Handled = true;
        };
        search.KeyboardAccelerators.Add(find);
        AutomationProperties.SetName(search, labels[key]);
        search.TextChanged += (_, _) =>
        {
            if (section != target) return;
            if (target == Section.Library)
            {
                page = 1;
                hasNext = false;
                ClearRows();
                status.Visibility = navigation.Visibility = Visibility.Collapsed;
                busyRing.IsActive = true;
            }
            if (target == Section.Explorer)
            {
                if (search.Text.Trim() == folderQuery && !searchTimer.IsEnabled) return;
                EndFileSelection();
                selectFiles.IsEnabled = false;
            }
            EndSelection();
            selectRecords.IsEnabled = false;
            searchTimer.Stop();
            searchTimer.Start();
        };
    }

    internal static void ArrangeColumns(Grid grid, int columns)
    {
        if (grid.ColumnDefinitions.Count == columns) return;
        grid.ColumnDefinitions.Clear();
        grid.RowDefinitions.Clear();
        for (var i = 0; i < columns; i++) grid.ColumnDefinitions.Add(new ColumnDefinition());
        for (var i = 0; i < grid.Children.Count; i++)
        {
            if (i % columns == 0) grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            Grid.SetRow((FrameworkElement)grid.Children[i], i / columns);
            Grid.SetColumn((FrameworkElement)grid.Children[i], i % columns);
        }
    }

    private void ShowCounts(PlantCounts counts)
    {
        long[] values = [counts.Total, counts.Active, counts.Planned, counts.Due, counts.Maturation, counts.Archived];
        for (var i = 0; i < values.Length; i++)
        {
            metrics[i].Text = values[i].ToString("N0");
            AutomationProperties.SetName(filterBar.Children[i], labels[filters[i].Key] + " · " + metrics[i].Text);
        }
    }

    private void SelectFilter(int selected)
    {
        selectedFilter = selected;
        for (var i = 0; i < filters.Length; i++)
            ((ToggleButton)filterBar.Children[i]).IsChecked = i == selected;
    }

    private async Task ClearPlantFilters()
    {
        if (closed || active != null || section != Section.Plants) return;
        galleryDetail = null;
        SetStrainScope();
        SetFilters();
        await Load(1);
    }

    private void SetFilters(string search = "", int filter = 0, int sort = 0)
    {
        SelectFilter(filter);
        plantSearch.Text = search;
        searchTimer.Stop();
        resettingFilters = true;
        plantOrder.SelectedIndex = sort;
        resettingFilters = false;
    }

    private void ConfigureDashboard(Section target, bool plant)
    {
        searchTimer.Stop();
        var catalog = target == Section.Strains;
        var plants = target == Section.Plants;
        photoSearch.Visibility = target == Section.Library ? Visibility.Visible : Visibility.Collapsed;
        busyRing.Visibility = plants || catalog || target is Section.Library or Section.Explorer or Section.Inventory ? Visibility.Visible : Visibility.Collapsed;
        dashboard.Visibility = plants ? Visibility.Visible : Visibility.Collapsed;
        selectRecords.Visibility = plants || catalog ? Visibility.Visible : Visibility.Collapsed;
        IconButton(selectRecords, catalog ? "selectStrains" : "selectPlants", Symbol.SelectAll);
        strainTools.Visibility = catalog ? Visibility.Visible : Visibility.Collapsed;
        managePlant.Visibility = plant || plants || catalog || target == Section.Sites ? Visibility.Visible : Visibility.Collapsed;
        var actionKey = plant ? "editPlant" : catalog ? "addStrain" : plants ? "addPlant" : "create";
        IconButton(managePlant, actionKey, plant ? Symbol.Edit : Symbol.Add);
        openStrain.Visibility = plants ? Visibility.Visible : Visibility.Collapsed;
        IconButton(openStrain, "strains", Symbol.Library);
        strainLink.Visibility = plant ? Visibility.Visible : Visibility.Collapsed;
        plantTraits.Visibility = Visibility.Collapsed;
        plantTraits.Content = null;
        if (target == Section.Sites)
        {
            galleryDetail = null;
            SetStrainScope();
            collapsedLocations.Clear();
            SetFilters();
            strainSearch.Text = "";
            foreach (var metric in metrics) metric.Text = "—";
        }
    }

    private static string Trail(params string?[] values) =>
        string.Join("  ›  ", values.Where(value => !string.IsNullOrWhiteSpace(value)));

    private FrameworkElement? ReminderSummary(LocalRow item)
    {
        if (item.NextDueAt is not long stamp || string.IsNullOrEmpty(item.NextReminder)) return null;
        var same = item.SameReminderAsStage && LocalValues.PlantStageEnd(item) != null;
        var title = labels[same ? "cycleReminder" : "nextReminder"] + " · " + item.NextReminder;
        var value = same ? title : ReminderDetails(stamp, item.NextReminderStage, item.NextReminderStageName).Text;
        var row = PlantFact("\U0001F514", same ? null : title, value);
        ToolTipService.SetToolTip(row, same ? title : title + Environment.NewLine + value);
        return row;
    }

    private void AddReadingSuggestion(StackPanel parent, LocalRow plant)
    {
        if (plant.ReadingSuggestion is not { } reading) return;
        var action = labels[reading.Action];
        var comparison = reading.Direction == "belowThreshold" ? "<" : ">";
        var stamp = DateTimeOffset.FromUnixTimeMilliseconds(reading.MeasuredAt).LocalDateTime;
        var source = $"{stamp:g} · {reading.Channel}";
        var content = new StackPanel { Spacing = 2 };
        content.Children.Add(new TextBlock
        {
            Text = $"{action} · {reading.Value} {comparison} {reading.Threshold}", TextWrapping = TextWrapping.Wrap
        });
        content.Children.Add(new TextBlock
        {
            Text = source, TextTrimming = TextTrimming.CharacterEllipsis, FontSize = 12, Opacity = 0.8
        });
        var name = string.Join(" · ", labels["readingSuggestions"], plant.Name ?? plant.Strain,
            action, reading.Value, labels[reading.Direction], reading.Threshold, source);
        var button = PlantDetailAction(content, name, source);
        button.Click += async (_, _) =>
        {
            if (active == null && !SelectingRecords)
                await OpenWorkspace(new WorkspaceDialog(this, sites, labels, "plantSuggestions", plant.Id));
        };
        parent.Children.Add(button);
    }

    private Button PlantDetailAction(FrameworkElement content, string name, string tooltip)
    {
        var button = new Button
        {
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Content = content
        };
        AutomationProperties.SetName(button, name);
        ToolTipService.SetToolTip(button, tooltip);
        button.SetBinding(Control.IsEnabledProperty, new Microsoft.UI.Xaml.Data.Binding
        {
            Source = managePlant, Path = new PropertyPath(nameof(Control.IsEnabled))
        });
        return button;
    }

    private static Grid PlantFact(string glyph, string? title, string value)
    {
        var row = new Grid { ColumnSpacing = 8 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.Children.Add(new FontIcon
        {
            FontFamily = new Microsoft.UI.Xaml.Media.FontFamily("Segoe UI Emoji"), Glyph = glyph, FontSize = 16
        });
        var caption = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        if (title != null) caption.Children.Add(new TextBlock
        {
            Text = title, FontSize = 12, Opacity = 0.9, TextTrimming = TextTrimming.CharacterEllipsis
        });
        caption.Children.Add(new TextBlock
        {
            Text = value, TextTrimming = TextTrimming.CharacterEllipsis, TextWrapping = TextWrapping.Wrap, MaxLines = 2
        });
        Grid.SetColumn(caption, 1);
        row.Children.Add(caption);
        return row;
    }

    private static Border PlantMetric(Grid row, string hint)
    {
        var tile = RecordCards.Frame(row);
        tile.Padding = new Thickness(10, 6, 10, 6);
        ToolTipService.SetToolTip(tile, hint);
        return tile;
    }

    private FrameworkElement PlantPotSummary(LocalRow plant)
    {
        var pot = plant.CurrentPot;
        var action = labels[pot == null ? "serverAssignPot" : "serverPlantPots"];
        var row = PlantFact("\U0001FAB4", pot == null ? null : labels["currentPot"], pot ?? action);
        if (!plant.CanManagePot) return PlantMetric(row, $"{labels["currentPot"]} · {pot}");
        var icon = new SymbolIcon(pot == null ? Symbol.Add : Symbol.Edit);
        Grid.SetColumn(icon, 2);
        row.Children.Add(icon);
        var name = pot == null ? action : $"{action} · {pot}";
        var button = PlantDetailAction(row, name, name);
        button.Click += async (_, _) =>
        {
            if (closed || active != null || hosting || context?.Id != plant.Id) return;
            var dialog = new WorkspaceDialog(this, sites, labels, "plantPots", plant.Id);
            await ShowDialog(dialog);
            if (!closed && dialog.Saved) await Load(section == Section.Journal ? 1 : page);
        };
        return button;
    }

    private void ShowPlantSummary(LocalRow plant)
    {
        heading.Text = plant.Name ?? plant.Strain;
        var site = parents.TryPeek(out var parent) ? parent.Context?.Name : null;
        strainLink.Content = new TextBlock
        {
            Text = plant.Name == null ? labels["editStrain"] : labels["strain"] + " · " + plant.Strain,
            TextTrimming = TextTrimming.CharacterEllipsis
        };
        AutomationProperties.SetName(strainLink, labels["editStrain"] + " · " + plant.Strain);
        ToolTipService.SetToolTip(strainLink, plant.Strain);
        var chips = new StackPanel { Spacing = 8 };
        if (plant.Traits is { } traits) AddTraits(chips, traits);
        var stage = StageName(plant.Stage!, plant.StageName, plant.StageIcon);
        var now = DateTimeOffset.Now;
        var (day, duration) = plant.Stage == "planned" ? default :
            LocalValues.StageTiming(plant.StageStartedAt, LocalValues.PlantStageEnd(plant), now.LocalDateTime);
        var stageLine = new Grid { ColumnSpacing = 8 };
        stageLine.ColumnDefinitions.Add(new ColumnDefinition());
        stageLine.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        stageLine.Children.Add(new TextBlock
        {
            Text = stage, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis
        });
        ToolTipService.SetToolTip(stageLine, stage);
        if (day is int age)
        {
            var ageLabel = new TextBlock { Text = LocalValues.StageAge(labels, age, duration) };
            Grid.SetColumn(ageLabel, 1);
            stageLine.Children.Add(ageLabel);
        }
        chips.Children.Add(stageLine);
        if (section != Section.Reminders && ReminderSummary(plant) is { } reminder) chips.Children.Add(reminder);
        var facts = new Grid { ColumnSpacing = 8, RowSpacing = 8 };
        foreach (var (key, value) in LocalValues.PlantMetrics(plant, labels, now))
        {
            var glyph = key switch
            {
                "sownAt" => "\U0001F330", "cuttingTakenAt" => "\U0001F331", "stageSince" => "\U0001F4C5",
                "connectedLastWatering" => "\U0001F4A7", "harvestWeightGrams" => "\U0001F9FA", _ => "\U0001F552"
            };
            facts.Children.Add(PlantMetric(PlantFact(glyph, labels[key], value), $"{labels[key]} · {value}"));
        }
        if (plant.CanManagePot || plant.CurrentPot != null) facts.Children.Add(PlantPotSummary(plant));
        if (facts.Children.Count != 0)
        {
            void Arrange(double width) => ArrangeColumns(facts, Math.Clamp((int)(width / 188), 1, Math.Min(5, facts.Children.Count)));
            Arrange(480);
            facts.SizeChanged += (_, e) => Arrange(e.NewSize.Width);
            chips.Children.Add(facts);
        }
        AddReadingSuggestion(chips, plant);
        plantTraits.Visibility = Visibility.Visible;
        plantTraits.Content = chips;
        var details = new[] { "#" + plant.Id[..Math.Min(8, plant.Id.Length)], Trail(site, plant.Room, plant.Zone) };
        hint.Text = string.Join(" · ", details.Where(value => !string.IsNullOrEmpty(value)));
    }

    private FrameworkElement Cover(string? path, bool gallery)
    {
        var fallback = BrandIcon(gallery ? 56 : 36);
        var frame = new Grid
        {
            Height = gallery ? 160 : 84, Width = gallery ? double.NaN : 84,
            CornerRadius = gallery ? new CornerRadius(12, 12, 0, 0) : new CornerRadius(8),
            Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Windows.UI.Color.FromArgb(22, 107, 145, 95)),
            Children = { fallback }
        };
        if (string.IsNullOrEmpty(path)) return frame;
        var image = new Image { Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill };
        async void LoadCover(object sender, RoutedEventArgs args)
        {
            image.Loaded -= LoadCover;
            var source = await ImageToolsPanel.Preview(path);
            if (closed || source == null) return;
            image.Source = source;
            fallback.Visibility = Visibility.Collapsed;
        }
        image.Loaded += LoadCover;
        frame.Children.Add(image);
        return frame;
    }

    private void ShowCard(StackPanel row, LocalRow item)
    {
        var gallery = section == Section.Plants && groupLocations.IsChecked == true && galleryDetail == null;
        var main = new StackPanel { Spacing = 8 };
        main.Children.Add(RecordCards.Title(item.Name ?? item.Strain ?? "", item.Id));
        if (item.Name != null && item.Strain is { Length: > 0 } strain && item.Name != strain)
            main.Children.Add(new TextBlock { Text = strain, TextWrapping = TextWrapping.Wrap, Opacity = 0.85 });
        if (item.Traits is { } traits) AddTraits(main, traits);
        if (section == Section.Strains)
        {
            var photos = new Button { Content = labels["strainPhotos"] };
            AutomationProperties.SetName(photos, labels["strainPhotos"] + " · " + item.Name);
            photos.SetBinding(Control.IsEnabledProperty, new Microsoft.UI.Xaml.Data.Binding
            {
                Source = managePlant, Path = new PropertyPath(nameof(Control.IsEnabled))
            });
            photos.Click += (_, _) =>
            {
                if (active != null || SelectingRecords || section != Section.Strains) return;
                parents.Push((section, context, page));
                Navigate(Section.Gallery, item, 1);
            };
            main.Children.Add(photos);
        }
        if (item.Stage != null)
        {
            if (item.Room != null && !gallery)
                main.Children.Add(new TextBlock { Text = Trail(item.Room, item.Zone), TextWrapping = TextWrapping.Wrap, Opacity = 0.8 });
            RecordCards.Stage(main, labels, item.Stage, StageName(item.Stage, item.StageName, item.StageIcon),
                item.StageStartedAt, LocalValues.PlantStageEnd(item), item.LastWatering);
            if (ReminderSummary(item) is { } reminder) main.Children.Add(reminder);
            if (item.WateringHint.Length > 0 && labels.TryGetValue(item.WateringHint, out var watering))
                main.Children.Add(new TextBlock { Text = watering, TextWrapping = TextWrapping.Wrap, FontSize = 12, Opacity = 0.8 });
            AddReadingSuggestion(main, item);
        }
        if (gallery)
        {
            row.Padding = new Thickness(0);
            row.Spacing = 0;
            row.Children.Add(Cover(item.CoverPath, true));
            main.Padding = new Thickness(12);
            row.Children.Add(main);
            return;
        }
        var card = new Grid { ColumnSpacing = 12 };
        card.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        card.ColumnDefinitions.Add(new ColumnDefinition());
        card.Children.Add(section == Section.Sites ? new SymbolIcon(Symbol.Home) : Cover(item.CoverPath, false));
        Grid.SetColumn(main, 1);
        card.Children.Add(main);
        row.Children.Add(card);
    }

    private async Task EditRecord()
    {
        if (active != null || closed) return;
        var site = section == Section.Sites;
        var editing = !site && section != Section.Plants;
        var record = context;
        var name = new TextBox
        {
            Header = labels[site ? "name" : "plantName"], MaxLength = 120, Text = editing ? record?.Name ?? "" : ""
        };
        var strain = new TextBox { Header = labels["strain"], MaxLength = 120, Text = strainScope?.Name ?? "" };
        var location = section == Section.Plants ? galleryDetail?.Location : null;
        var room = new TextBox { Header = labels["room"], MaxLength = 120, Text = (editing ? record?.Room : location?.Room) ?? "" };
        var zone = new TextBox { Header = labels["zone"], MaxLength = 120, Text = (editing ? record?.Zone : location?.Zone) ?? "" };
        var count = new NumberBox { Header = labels["batchQuantity"], Minimum = 1, Maximum = 50, Value = 1,
            SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline, ValidationMode = NumberBoxValidationMode.Disabled };
        var fields = new StackPanel { Spacing = 12 };
        if (section == Section.Plants) fields.Children.Add(StrainPicker(strain));
        fields.Children.Add(name);
        if (!site) fields.Children.Add(Pair(room, zone));
        if (section == Section.Plants) fields.Children.Add(count);
        async Task<LocalResult> Save()
        {
            var title = name.Text;
            var kind = strain.Text;
            var parent = room.Text;
            var location = zone.Text;
            var number = 1;
            if (section == Section.Plants && (!int.TryParse(count.Text, out number) || number is < 1 or > 50))
                return new LocalResult(422, [], "invalidBatch", false);
            return await Task.Run(() => site ? sites.Create(title, CancellationToken.None) :
                editing ? sites.UpdatePlant(record!.Id, title, parent, location, CancellationToken.None) :
                sites.CreatePlant(record!.Id, kind, title, CancellationToken.None, parent, location, number));
        }
        if (!await SaveDialog(site ? "name" : editing ? "editPlant" : "addPlant", fields, Save)) return;
        if (section == Section.Plants)
        {
            if (location != null && (room.Text.Trim() != (location.Room ?? "") || zone.Text.Trim() != (location.Zone ?? "")))
                galleryDetail = null;
            if (strain.Text.Trim() != strainScope?.Name) SetStrainScope();
            SetFilters();
        }
        await Load(section == Section.Plants ? 1 : page);
    }

    private async Task<bool> SaveDialog(string key, FrameworkElement fields, Func<Task<LocalResult>> save,
        int batchCount = 0, Action<Action<bool>>? validate = null,
        (string Label, Func<bool> HasChanges, Action Open)? shortcut = null)
    {
        var error = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        var body = new ScrollViewer
        {
            Content = fields, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            MaxHeight = Math.Clamp(Content.XamlRoot.Size.Height - 260, 100, 520)
        };
        var content = new StackPanel { Spacing = 8, Children = { body, error } };
        if (batchCount > 0) content.Children.Add(new TextBlock
        {
            Text = $"{labels[key == "editStrains" ? "selectedStrains" : "batchConfirm"]} · {batchCount:N0}",
            TextWrapping = TextWrapping.Wrap
        });
        var dialog = new ContentDialog
        {
            XamlRoot = Content.XamlRoot, Content = content, Title = labels[key],
            PrimaryButtonText = batchCount == 0 ? labels["save"] : $"{labels["save"]} ({batchCount:N0})",
            CloseButtonText = labels["cancel"], SecondaryButtonText = shortcut?.Label ?? "",
            DefaultButton = batchCount == 0 ? ContentDialogButton.Primary : ContentDialogButton.None
        };
        var saving = false;
        var valid = true;
        validate?.Invoke(enabled =>
        {
            valid = enabled;
            dialog.IsPrimaryButtonEnabled = enabled && !saving;
        });
        dialog.Closing += (_, args) => args.Cancel = saving;
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (saving || !valid) return;
            var pending = args.GetDeferral();
            saving = true;
            dialog.IsPrimaryButtonEnabled = false;
            fields.IsHitTestVisible = false;
            try
            {
                var failure = (await save()).Error;
                if (failure == null) args.Cancel = false;
                else error.Text = labels.GetValueOrDefault(failure, labels["storageUnavailable"]);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or
                DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
            {
                error.Text = labels["storageUnavailable"];
            }
            finally
            {
                saving = false;
                error.Visibility = Visibility.Visible;
                fields.IsHitTestVisible = true;
                dialog.IsPrimaryButtonEnabled = valid;
                pending.Complete();
            }
        };
        while (!closed)
        {
            var result = await ShowDialog(dialog);
            if (closed || result != ContentDialogResult.Secondary || shortcut is not { } link)
                return !closed && result == ContentDialogResult.Primary;
            if (link.HasChanges() && !await ConfirmAction("connectedDiscard", labels["connectedDiscardChanges"], link.Label))
                continue;
            if (!closed) link.Open();
            break;
        }
        return false;
    }
}
