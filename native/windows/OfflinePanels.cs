using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly WorkspaceOption[] defaultStages;
    private WorkspaceOption[] stageOptions;
    private readonly TextBox stageDays = new() { Visibility = Visibility.Collapsed };
    private readonly TextBlock stagePreview = new() { Visibility = Visibility.Collapsed };
    private string[] careKeys = ["localNote"];
    private string draftCare = "localNote";
    private readonly ComboBox careKind = new() { HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly TextBlock careHint = new() { TextWrapping = TextWrapping.Wrap, FontSize = 12, Opacity = 0.8 };
    private readonly TextBox careDetail = new();
    private readonly ComboBox careItem = new() { HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly StackPanel supplyRows = new() { Spacing = 10 };
    private readonly List<StockChoice> availableSupplies = [];
    private readonly List<SupplyRow> supplies = [];
    private sealed record SupplyRow(StockChoice Item, TextBox Quantity, CheckBox PerLiter, TextBlock Total);
    private JournalDrafts careDrafts = new();
    private readonly InfoBar careWarning = new() { IsClosable = false, Severity = InfoBarSeverity.Warning };
    private readonly TextBlock careLimit = new() { TextWrapping = TextWrapping.Wrap };
    private StockChoice[] careItems = [];
    private bool moreCareItems;
    private string careId = Guid.NewGuid().ToString();
    private readonly ComboBox stage = new();
    private readonly TextBox harvestWeight = new() { Visibility = Visibility.Collapsed, InputScope = NumberScope() };
    private readonly TextBox reminderName = new();
    private readonly CalendarDatePicker dueDate = new();
    private readonly TimePicker dueTime = new();
    private readonly CalendarDatePicker day = new();
    private readonly Button allDays = new();
    private readonly ComboBox unit = new() { IsEditable = true };
    private readonly ComboBox precision = new();
    private readonly ComboBox direction = new();
    private readonly TextBox quantity = new() { InputScope = NumberScope() };
    private readonly Dictionary<Section, Grid> pairs = new();

    private Grid Header()
    {
        var header = new Grid { ColumnSpacing = 10, RowSpacing = 6 };
        IconButton(back, "back", Symbol.Back);
        IconButton(settings, "modeSettings", Symbol.Setting);
        IconButton(imageTools, "nativeTools", Symbol.Camera);
        imageTools.Click += async (_, _) => await ShowTool("nativeTools");
        IconButton(importPhoto, "importPhoto", Symbol.Import);
        IconButton(about, "aboutNative", Symbol.Help);
        about.Content = new FontIcon { Glyph = "\uE946", FontSize = 18 };
        about.Click += async (_, _) => await ShowTool("aboutNative");
        IconButton(refresh, "refresh", Symbol.Refresh);
        refresh.Click += (_, _) => _ = Load(page);
        managePlant.Click += async (_, _) =>
        {
            if (section == Section.Strains) await EditStrain(null);
            else await EditRecord();
        };
        openStrain.Click += async (_, _) => await OpenStrain();
        strainLink.Click += async (_, _) => await OpenStrain();
        heading.VerticalAlignment = VerticalAlignment.Center;
        heading.RegisterPropertyChangedCallback(TextBlock.TextProperty, static (sender, _) =>
            ToolTipService.SetToolTip(sender, ((TextBlock)sender).Text));
        var logo = BrandIcon(32);
        var leading = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { back, logo } };
        workspace.Content = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 6,
            Children = { new SymbolIcon(Symbol.ViewAll), workspaceTitle }
        };
        workspace.Click += async (_, _) => await OpenWorkspace();
        var actions = new StackPanel
        {
            Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Spacing = 6,
            Children = { busyRing, workspace, siteAgenda, imageTools, sensors, share, openStrain, selectRecords, refresh, addItem, importPhoto, managePlant, about, settings }
        };
        header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(heading, 1);
        Grid.SetColumn(actions, 2);
        header.Children.Add(leading);
        header.Children.Add(heading);
        header.Children.Add(actions);
        header.SizeChanged += (_, args) =>
        {
            var stacked = args.NewSize.Width < 620;
            workspaceTitle.Visibility = args.NewSize.Width < 475 ? Visibility.Collapsed : Visibility.Visible;
            Grid.SetColumnSpan(heading, stacked ? 2 : 1);
            Grid.SetColumnSpan(actions, stacked ? 3 : 1);
            Grid.SetColumn(actions, stacked ? 0 : 2);
            Grid.SetRow(actions, stacked ? 1 : 0);
            header.RowSpacing = stacked ? 6 : 0;
        };
        return header;
    }

    private static Grid Pair(Control left, Control right, int minimumWidth = 510)
    {
        var row = new Grid { ColumnSpacing = 12, RowSpacing = 12 };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        foreach (var field in new[] { left, right })
        {
            field.VerticalAlignment = VerticalAlignment.Bottom;
            field.HorizontalAlignment = HorizontalAlignment.Stretch;
            row.Children.Add(field);
        }
        Grid.SetColumn(right, 1);
        row.SizeChanged += (_, e) =>
        {
            var stacked = e.NewSize.Width < minimumWidth;
            Grid.SetRow(right, stacked ? 1 : 0);
            Grid.SetColumn(right, stacked ? 0 : 1);
            Grid.SetColumnSpan(left, stacked ? 2 : 1);
            Grid.SetColumnSpan(right, stacked ? 2 : 1);
            row.RowSpacing = stacked ? 12 : 0;
        };
        return row;
    }

    private void ConfigureFields()
    {
        void Prompt(TextBox field, string key)
        {
            field.PlaceholderText = labels[key];
            AutomationProperties.SetName(field, labels[key]);
        }

        careKind.ItemsSource = Array.ConvertAll(careKeys, key => labels[key]);
        careKind.PlaceholderText = labels["careAction"];
        AutomationProperties.SetName(careKind, labels["localAction"]);
        AutomationProperties.SetName(careItem, labels["careAdd"]);
        careItem.PlaceholderText = labels["careAdd"];
        careDetail.TextChanged += (_, _) => UpdateTotals();
        careKind.SelectionChanged += SelectCare;
        careItem.SelectionChanged += (_, _) => AddSupply();
        careKind.SelectedIndex = 0;
        ShowCareFields();
        Prompt(reminderName, "reminderName");
        AutomationProperties.SetName(unit, labels["unit"]);
        Prompt(quantity, "quantity");
        Prompt(stageDays, "stageDays");
        ConfigureStagePicker(stage, stageDays, stagePreview);
        harvestWeight.Header = labels["harvestWeightGrams"] + " *";
        AutomationProperties.SetName(harvestWeight, labels["harvestWeightGrams"]);
        AutomationProperties.SetIsRequiredForForm(harvestWeight, true);
        stage.SelectionChanged += (_, _) => UpdateHarvestWeight();
        day.MinDate = dueDate.MinDate = new DateTimeOffset(1970, 1, 1, 0, 0, 0, TimeSpan.Zero);
        ConfigureCalendar();
        AutomationProperties.SetName(dueDate, labels["dueDate"]);
        AutomationProperties.SetName(dueTime, labels["dueTime"]);
        SetDefaultDueTime();
        precision.Header = labels["decimalPlaces"];
        unit.Header = labels["unit"];
        unit.ItemsSource = new[] { labels["stockPiece"], "g", "kg", "ml", "l", "m" };
        unit.SelectionChanged += (_, _) =>
        {
            if (unit.SelectedIndex == 0) precision.SelectedIndex = 0;
            else if (unit.SelectedIndex > 0) precision.SelectedIndex = 3;
        };
        precision.ItemsSource = new[] { "0", "1", "2", "3", "4", "5", "6" };
        unit.SelectedIndex = 0;
        precision.SelectedIndex = 0;
        direction.Header = labels["movement"];
        direction.ItemsSource = new[] { labels["stockIn"], labels["stockOut"] };
        direction.SelectedIndex = 0;
        AutomationProperties.SetName(direction, labels["movement"]);
        pairs[Section.Reminders] = Pair(dueDate, dueTime);
        pairs[Section.Inventory] = Pair(unit, precision);
        pairs[Section.Movements] = Pair(direction, quantity);
    }

    private void SetStageOptions(WorkspaceOption[]? options)
    {
        var next = options is { Length: > 0 } ? options : defaultStages;
        if (next.SequenceEqual(stageOptions)) return;
        // A renamed or reordered stage must not redirect an unfinished edit to a different stage.
        var selected = stage.SelectedIndex < 0 ? null : stageOptions[stage.SelectedIndex].Value;
        var days = stageDays.Text;
        var weight = harvestWeight.Text;
        stage.SelectedIndex = -1;
        stageOptions = next;
        stage.ItemsSource = Array.ConvertAll(stageOptions, StageOptionName);
        if (selected == null) return;
        stage.SelectedIndex = Array.FindIndex(stageOptions, option => option.Value == selected);
        if (stage.SelectedIndex >= 0) stageDays.Text = days;
        if (NeedsHarvestWeight) harvestWeight.Text = weight;
    }

    private bool NeedsHarvestWeight => context?.Stage == "curing" && stage.SelectedIndex >= 0 &&
        stageOptions[stage.SelectedIndex].Value == "maturation";

    private void UpdateHarvestWeight()
    {
        harvestWeight.Visibility = NeedsHarvestWeight ? Visibility.Visible : Visibility.Collapsed;
        if (!NeedsHarvestWeight) harvestWeight.Text = "";
    }

    private string StageOptionName(WorkspaceOption option) => option.Caption(labels);

    private string? StageReminder(WorkspaceOption option, long? deadline)
    {
        if (deadline == null) return null;
        // The current custom name is displayed with the reminder, even after a rename.
        return string.IsNullOrEmpty(option.Name)
            ? labels["stageDue"] + " · " + labels.GetValueOrDefault(option.Label, option.Value) : labels["stageDue"];
    }

    private void ConfigureStagePicker(ComboBox stage, TextBox stageDays, TextBlock stagePreview)
    {
        stage.PlaceholderText = labels["chooseStage"];
        stage.HorizontalAlignment = HorizontalAlignment.Stretch;
        AutomationProperties.SetName(stage, labels["chooseStage"]);
        stage.ItemsSource = Array.ConvertAll(stageOptions, StageOptionName);
        stage.SelectionChanged += (_, _) =>
        {
            stageDays.Text = "";
            stageDays.Visibility = stage.SelectedIndex >= 0 && stageOptions[stage.SelectedIndex].Value != "archived"
                ? Visibility.Visible : Visibility.Collapsed;
        };
        stageDays.TextChanged += (_, _) => ReadStageDeadline(stageDays.Text, stagePreview, out _);
    }

    private bool ReadStageDeadline(out long? deadline) =>
        ReadStageDeadline(stageDays.Text, stagePreview, out deadline);

    private bool ReadStageDeadline(string value, TextBlock stagePreview, out long? deadline)
    {
        deadline = null;
        var text = value.Trim();
        stagePreview.Visibility = text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        if (text.Length == 0) return true;
        if (!int.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out var days) ||
            days is < 1 or > 9999 || !LocalValues.TryDueTime(DateTime.Today.AddDays(days), TimeSpan.FromHours(12), out var due))
        {
            stagePreview.Text = labels["invalidStageDays"];
            return false;
        }
        deadline = due;
        stagePreview.Text = labels["stageDue"] + " · " + DateTimeOffset.FromUnixTimeMilliseconds(due).LocalDateTime.ToString("g");
        return true;
    }

    private string StageName(string key, string? name, string? icon = null)
    {
        var label = defaultStages.Any(option => option.Value == key) ? labels[key] : key;
        return LocalValues.WithIcon(icon, string.IsNullOrEmpty(name) ? label : name);
    }

    private void SetDefaultDueTime()
    {
        var nextHour = LocalValues.SuggestedTime(DateTimeOffset.Now);
        dueDate.Date = nextHour;
        dueTime.Time = new TimeSpan(nextHour.Hour, nextHour.Minute, 0);
    }

    internal static InputScope NumberScope(bool digitsOnly = false) => new()
    {
        Names = { new InputScopeName { NameValue = digitsOnly ? InputScopeNameValue.Digits : InputScopeNameValue.Number } }
    };

    private void SelectCare(object sender, SelectionChangedEventArgs args)
    {
        if (careKind.SelectedIndex < 0) return;
        var next = careKeys[careKind.SelectedIndex];
        if (next == draftCare) return;
        careDrafts.Store(draftCare, new JournalDraft(careDetail.Text, supplies.Select(row =>
            new SupplyDraft(row.Item, row.Quantity.Text, row.PerLiter.IsChecked == true)).ToArray()));
        draftCare = next;
        supplies.Clear();
        supplyRows.Children.Clear();
        var draft = careDrafts.Open(next);
        careDetail.InputScope = next is "wateringPlain" or "wateringWithFertilizer" ? NumberScope() : null;
        careDetail.Text = draft.Detail;
        foreach (var line in draft.Supplies)
        {
            var item = careItems.FirstOrDefault(current => current.Id == line.Item.Id) ?? line.Item;
            BuildSupply(item, line.Quantity, line.PerLiter);
        }
        UpdateTotals();
        ShowCareFields();
    }

    private void SetCareActions(string[] actions)
    {
        if (careKeys.SequenceEqual(actions)) return;
        // A refresh may reorder choices or revoke the action being edited. Never submit that draft as a note.
        careKind.SelectionChanged -= SelectCare;
        try
        {
            careKeys = actions;
            careKind.ItemsSource = Array.ConvertAll(careKeys, key => labels[key]);
            careKind.SelectedIndex = Array.IndexOf(careKeys, draftCare);
        }
        finally { careKind.SelectionChanged += SelectCare; }
    }

    private void ResetCareFields()
    {
        careDrafts = new JournalDrafts();
        supplies.Clear();
        supplyRows.Children.Clear();
        careDetail.Text = "";
        ShowCareFields();
    }

    private void ShowCareFields()
    {
        var unavailable = careKind.SelectedIndex < 0;
        var detailTitle = labels[draftCare == "maintenance" ? "careType" : "waterLiters"];
        careDetail.Header = detailTitle;
        AutomationProperties.SetName(careDetail, detailTitle);
        careHint.Text = unavailable ? "" : labels.GetValueOrDefault(careDrafts.Hint(draftCare), "");
        careHint.Visibility = careHint.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        AutomationProperties.SetHelpText(careKind, careHint.Text);
        var warning = careDrafts.Warning(draftCare);
        careWarning.IsOpen = !unavailable && !string.IsNullOrEmpty(warning);
        careWarning.Message = careWarning.IsOpen ? labels.GetValueOrDefault(warning, labels["careUnavailable"]) : "";
        careDetail.Visibility = !unavailable && draftCare != "localNote" ? Visibility.Visible : Visibility.Collapsed;
        var stock = !unavailable && (draftCare is "wateringWithFertilizer" or "maintenance") && careItems.Length > 0;
        availableSupplies.Clear();
        availableSupplies.AddRange(careItems.Where(item => supplies.All(row => row.Item.Id != item.Id)));
        careItem.ItemsSource = availableSupplies.Select(item => item.Name).ToArray();
        careItem.SelectedIndex = -1;
        careItem.Visibility = stock && availableSupplies.Count > 0 && supplies.Count < 20
            ? Visibility.Visible : Visibility.Collapsed;
        supplyRows.Visibility = !unavailable && supplies.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        careLimit.Text = labels[unavailable ? "careChanged" : "careItemLimit"];
        careLimit.Visibility = unavailable || stock && moreCareItems ? Visibility.Visible : Visibility.Collapsed;
    }

    private void LoadCareItems(LocalResult result)
    {
        SetCareActions(LocalValues.JournalActions(context?.CareActions, result));
        careDrafts.LoadDefaults(result);
        careItems = result.CareItems ?? [];
        moreCareItems = result.MoreCareItems;
        ShowCareFields();
    }

    private void AddSupply()
    {
        if (careKind.SelectedIndex < 0 || draftCare is not ("wateringWithFertilizer" or "maintenance")) return;
        var index = careItem.SelectedIndex;
        if (index < 0 || index >= availableSupplies.Count || supplies.Count >= 20) return;
        var item = availableSupplies[index];
        if (supplies.Any(line => line.Item.Id == item.Id)) return;
        var row = BuildSupply(item, "", draftCare == "wateringWithFertilizer");
        UpdateTotals();
        ShowCareFields();
        row.Quantity.Focus(FocusState.Programmatic);
    }

    private SupplyRow BuildSupply(StockChoice item, string quantity, bool perLiter)
    {
        var fertilizer = draftCare == "wateringWithFertilizer";
        var row = new SupplyRow(item, new TextBox { Text = quantity, InputScope = NumberScope() }, new CheckBox
        {
            Content = labels["careDose"], IsChecked = fertilizer && perLiter,
            Visibility = fertilizer ? Visibility.Visible : Visibility.Collapsed
        }, new TextBlock());
        var fields = new StackPanel { Spacing = 4 };
        var remove = new Button { Content = labels["careRemove"] };
        AutomationProperties.SetName(remove, labels["careRemove"] + " · " + item.Name);
        AutomationProperties.SetName(row.PerLiter, labels["careDose"] + " · " + item.Name);
        fields.Children.Add(new TextBlock { Text = item.Name, TextWrapping = TextWrapping.Wrap });
        fields.Children.Add(row.PerLiter);
        fields.Children.Add(row.Quantity);
        fields.Children.Add(row.Total);
        fields.Children.Add(remove);
        row.Quantity.TextChanged += (_, _) => UpdateTotals();
        row.PerLiter.Checked += (_, _) => UpdateTotals();
        row.PerLiter.Unchecked += (_, _) => UpdateTotals();
        remove.Click += (_, _) =>
        {
            supplies.Remove(row);
            supplyRows.Children.Remove(fields);
            ShowCareFields();
        };
        supplies.Add(row);
        supplyRows.Children.Add(fields);
        return row;
    }

    private void UpdateTotals()
    {
        static bool Amount(string text, out decimal amount) =>
            decimal.TryParse(text.Trim().Replace(',', '.'), NumberStyles.AllowDecimalPoint,
                CultureInfo.InvariantCulture, out amount) && amount is > 0 and <= 1_000_000 &&
                decimal.Round(amount, 3) == amount;
        foreach (var row in supplies)
        {
            var perLiter = row.PerLiter.IsChecked == true;
            var title = labels[perLiter ? "careDose" : "careQuantity"];
            row.Quantity.Header = perLiter ? null : title;
            AutomationProperties.SetName(row.Quantity, row.Item.Name + " · " + title);
            row.Total.Visibility = Visibility.Collapsed;
            if (perLiter && Amount(careDetail.Text, out var liters) && Amount(row.Quantity.Text, out var dose))
            {
                row.Total.Text = labels["careQuantity"] + " · " + (liters * dose).ToString("0.######");
                row.Total.Visibility = Visibility.Visible;
            }
        }
    }

    private object? CareRequest()
    {
        if (draftCare == "localNote") return null;
        return new
        {
            requestId = careId, kind = draftCare, title = labels[draftCare], detail = careDetail.Text,
            supplies = supplies.Select(row => new
            {
                itemId = row.Item.Id, quantity = row.Quantity.Text, perLiter = row.PerLiter.IsChecked == true
            }).ToArray()
        };
    }

    private void ShowFields()
    {
        editor.Visibility = section is Section.Plants or Section.Strains or Section.Sites or Section.Files or Section.Gallery or Section.Library or Section.Explorer ? Visibility.Collapsed : Visibility.Visible;
        if (section == Section.Inventory && addItem.IsChecked != true) editor.Visibility = Visibility.Collapsed;
        inputs.Children.Clear();
        var key = section switch
        {
            Section.Journal => "note",
            Section.Inventory => "itemName", _ => null
        };
        if (section == Section.Journal)
        {
            inputs.Children.Add(careKind);
            inputs.Children.Add(careHint);
            inputs.Children.Add(careDetail);
            inputs.Children.Add(careWarning);
            inputs.Children.Add(careItem);
            inputs.Children.Add(careLimit);
            inputs.Children.Add(supplyRows);
        }
        if (key != null)
        {
            name.PlaceholderText = labels[key];
            AutomationProperties.SetName(name, labels[key]);
            inputs.Children.Add(name);
        }
        switch (section)
        {
            case Section.Agenda:
                PrepareAgenda();
                inputs.Children.Add(agendaPanel);
                break;
            case Section.Journal:
                inputs.Children.Add(attach);
                inputs.Children.Add(new TextBlock
                {
                    Text = labels["entryFilesHint"], TextWrapping = TextWrapping.Wrap, Opacity = 0.8
                });
                inputs.Children.Add(entryFileRows);
                break;
            case Section.Reminders: inputs.Children.Add(reminderName); break;
            case Section.Cycle:
                stage.SelectedIndex = -1;
                inputs.Children.Add(stage);
                inputs.Children.Add(harvestWeight);
                inputs.Children.Add(stageDays);
                inputs.Children.Add(stagePreview);
                break;
            case Section.Movements:
                quantity.Text = "";
                direction.SelectedIndex = 0;
                quantity.PlaceholderText = labels["quantity"];
                break;
        }
        if (pairs.TryGetValue(section, out var fields)) inputs.Children.Add(fields);
    }

    private string ActionKey() => section switch
    {
        Section.Journal => "addEntry",
        Section.Cycle => "recordStage", Section.Reminders => "addReminder",
        Section.Inventory => "createItem", Section.Movements => "moveStock", _ => "refresh"
    };

    private string EmptyKey() => section switch
    {
        Section.Sites => "empty", Section.Strains => "emptyStrains",
        Section.Plants when selectedFilter != 0 || !string.IsNullOrWhiteSpace(plantSearch.Text) => "noMatches",
        Section.Plants => "emptyPlants", Section.Journal => "emptyJournal",
        Section.Library when !string.IsNullOrWhiteSpace(photoSearch.Text) => "noMatchingPhotos",
        Section.Library when GalleryLocation != null => "noAvailableLocationPhotos",
        Section.Library when PickingStrainPhoto => "noAvailableStrainPhotos",
        Section.Library => context == null ? "emptyLibrary" : "noAvailablePhotos",
        Section.Gallery => GalleryLocation != null ? "noLocationPhotos" : "noStrainPhotos",
        Section.Explorer when !string.IsNullOrWhiteSpace(folderSearch.Text) ||
            (moving == null && SelectedFileFormat != "") => "noFolderResults",
        Section.Explorer when moving != null => "noSubfolders",
        Section.Explorer => ArchivedFiles ? "emptyArchivedFiles" : "emptyFolder",
        Section.Files when photosOnly.IsOn => "noPhotos",
        Section.Files => "filesEmpty", Section.Cycle => "emptyCycle", Section.Inventory => "emptyStock", Section.Movements => "emptyMovements",
        Section.Agenda when AgendaHistory => "emptyAgendaHistory",
        Section.Agenda when day.Date.HasValue => "emptyDay", _ => "emptyReminders"
    };

    private void ClearAfterSave()
    {
        switch (section)
        {
            case Section.Reminders: reminderName.Text = ""; break;
            case Section.Cycle: stage.SelectedIndex = -1; break;
            case Section.Inventory:
                addItem.IsChecked = false;
                editor.Visibility = Visibility.Collapsed;
                inventorySearch.Text = "";
                lowStock.IsChecked = false;
                name.Text = "";
                unit.SelectedIndex = 0;
                precision.SelectedIndex = 0;
                break;
            case Section.Movements: quantity.Text = ""; break;
            default: ResetJournal(); break;
        }
    }

    private void Submit()
    {
        if (active != null || closed) return;
        var id = context?.Id ?? "";
        var text = name.Text;
        Func<CancellationToken, LocalResult> write;
        switch (section)
        {
            case Section.Journal:
                if (!attach.IsEnabled) return;
                if (careKind.SelectedIndex < 0 || careKeys[careKind.SelectedIndex] != draftCare)
                {
                    Error("careChanged");
                    return;
                }
                var attachments = entryFiles;
                var care = CareRequest();
                write = token => sites.AddEntryFiles(id, text, attachments, token, care);
                break;
            case Section.Cycle:
                if (stage.SelectedIndex < 0) { Error("chooseStage"); return; }
                var option = stageOptions[stage.SelectedIndex];
                var code = option.Value;
                if (context?.Stage == code) { Error("sameStage"); return; }
                var weight = NeedsHarvestWeight ? harvestWeight.Text.Trim() : null;
                if (weight == "")
                {
                    Error("stageWeightRequired");
                    harvestWeight.Focus(FocusState.Programmatic);
                    return;
                }
                if (!ReadStageDeadline(out var deadline)) return;
                var stageLabel = StageReminder(option, deadline);
                write = token => sites.RecordStage(id, code, token, deadline, stageLabel, weight);
                break;
            case Section.Reminders:
                if (dueDate.Date == null || !LocalValues.TryDueTime(dueDate.Date.Value.Date, dueTime.Time, out var due))
                {
                    Error("invalidDueTime");
                    return;
                }
                var label = reminderName.Text;
                write = token => sites.AddReminder(id, label, due, token);
                break;
            case Section.Inventory:
                var symbol = unit.Text == labels["stockPiece"] ? "piece" : unit.Text;
                var decimals = precision.SelectedIndex;
                if (symbol == "piece" && decimals != 0) { Error("stockImportPrecision"); return; }
                write = token => sites.CreateItem(text, symbol, decimals, token);
                break;
            case Section.Movements:
                if (!LocalValues.TryQuantity(quantity.Text, context!.Decimals, out var amount) || direction.SelectedIndex < 0)
                {
                    Error("invalidQuantity");
                    return;
                }
                var delta = direction.SelectedIndex == 1 ? -amount : amount;
                write = token => sites.MoveStock(id, delta, token);
                break;
            default: return;
        }
        _ = Load(section == Section.Sites ? page : 1, write);
    }

    private void Error(string key)
    {
        status.Text = labels[key];
        status.Visibility = Visibility.Visible;
    }

    private async Task EditReminder(LocalRow item)
    {
        if (active != null || closed) return;
        var local = DateTimeOffset.FromUnixTimeMilliseconds(item.DueAt).ToLocalTime();
        var title = new TextBox { Header = labels["reminderName"], Text = item.Label ?? "" };
        var date = new CalendarDatePicker { Header = labels["dueDate"], MinDate = dueDate.MinDate, Date = local };
        var time = new TimePicker { Header = labels["dueTime"], Time = new TimeSpan(local.Hour, local.Minute, 0) };
        var error = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        var dialog = new ContentDialog
        {
            XamlRoot = Content.XamlRoot,
            Title = labels["editReminder"],
            Content = new StackPanel { Spacing = 12, Children = { title, Pair(date, time), error } },
            PrimaryButtonText = labels["save"],
            CloseButtonText = labels["cancel"],
            DefaultButton = ContentDialogButton.Primary
        };
        long due = 0;
        dialog.PrimaryButtonClick += (_, args) =>
        {
            var empty = string.IsNullOrWhiteSpace(title.Text);
            if (!empty && date.Date.HasValue && LocalValues.TryDueTime(date.Date.Value.Date, time.Time, out due)) return;
            args.Cancel = true;
            error.Text = labels[empty ? "invalidName" : "invalidDueTime"];
            error.Visibility = Visibility.Visible;
        };
        if (await ShowDialog(dialog) != ContentDialogResult.Primary || closed) return;
        var label = title.Text;
        await Load(1, token => sites.UpdateReminder(item.Id, label, due, token), existingReminder: true);
    }

    private (string Text, bool Overdue) ReminderDetails(long timestamp, string? stage, string? name)
    {
        var source = stage == null ? labels["manualReminder"] : labels["cycleReminder"] + " · " + StageName(stage, name);
        var due = DateTimeOffset.FromUnixTimeMilliseconds(timestamp);
        var details = $"{due.LocalDateTime:g} · {source}";
        return LocalValues.LateLabel(due, DateTimeOffset.Now, labels) is { } late ? (late + " · " + details, true) : (details, false);
    }

    private void DisplayDetails(StackPanel row, LocalRow item)
    {
        void Line(string? text, bool subtle = false) => row.Children.Add(new TextBlock
        {
            Text = text, TextWrapping = TextWrapping.Wrap, Opacity = subtle ? 0.75 : 1
        });
        static DateTime Local(long stamp) => DateTimeOffset.FromUnixTimeMilliseconds(stamp).LocalDateTime;

        switch (section)
        {
            case Section.Cycle:
                var current = page == 1 && list.Items.Count == 0;
                Line(StageName(item.Stage!, item.StageName, item.StageIcon) + (current ? " · " + labels["currentStage"] : ""));
                if (!string.IsNullOrWhiteSpace(item.ActionName)) Line(labels["localAction"] + " · " + item.ActionName);
                if (decimal.TryParse(item.HarvestWeightGrams, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var grams))
                    Line($"{labels["harvestWeightGrams"]} · {grams:F2}");
                Line(Local(item.StartedAt).ToString("g"), true);
                if (item.StageDueAt is long dueAt) Line(labels["stageDue"] + " · " + Local(dueAt).ToString("g"));
                break;
            default:
                var historical = !string.IsNullOrEmpty(item.ActivityKey) || section == Section.Agenda && AgendaHistory;
                if (historical) Line(labels.GetValueOrDefault(item.ActivityKey ?? "", labels["agendaHistory"]));
                if (!string.IsNullOrWhiteSpace(item.Label))
                    Line(item.ActivityKey == "currentStage" ? StageName(item.Label, null) : item.Label);
                if (section == Section.Agenda)
                    Line($"{item.SiteName} · {item.PlantName ?? item.Strain} #{item.PlantId![..8]}", true);
                if (historical)
                {
                    Line(Local(item.DueAt).ToString("g"), true);
                    break;
                }
                var details = ReminderDetails(item.DueAt, item.ReminderStage, item.ReminderStageName);
                Line(details.Text, !details.Overdue);
                var edit = new Button { Content = labels["edit"] };
                AutomationProperties.SetName(edit, labels["edit"] + " · " + item.Label);
                edit.Click += async (_, _) => await EditReminder(item);
                var complete = new Button { Content = labels["complete"] };
                AutomationProperties.SetName(complete, labels["complete"] + " · " + item.Label);
                complete.Click += (_, _) => _ = Load(page, token => sites.CompleteReminder(item.Id, token), existingReminder: true);
                row.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { edit, complete } });
                break;
        }
    }
}
