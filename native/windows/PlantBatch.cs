using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly PlantSelection plantSelection = new();
    private bool restoringPlantSelection;
    private readonly Button selectRecords = new();
    private readonly AppBarToggleButton selectPage = new() { Icon = new SymbolIcon(Symbol.SelectAll) };
    private readonly AppBarButton editStrains = new() { Icon = new SymbolIcon(Symbol.Edit) };
    private readonly List<AppBarButton> batchCommands = [];
    private readonly TextBlock selectedRecords = new()
    {
        VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis
    };
    private readonly CommandBar batchActions = new()
    {
        Visibility = Visibility.Collapsed, DefaultLabelPosition = CommandBarDefaultLabelPosition.Right,
        IsDynamicOverflowEnabled = true, HorizontalContentAlignment = HorizontalAlignment.Stretch
    };

    private bool SelectingRecords => batchActions.Visibility == Visibility.Visible;
    // The outer list contains location headers in gallery mode. Only its inner lists contain plants.
    private IEnumerable<ListView> RecordLists => galleryRows.Count == 0 ? [list] : galleryRows.Select(row => row.Cards);

    private CommandBar BatchActions()
    {
        selectRecords.Click += (_, _) =>
        {
            if (SelectingRecords) EndSelection();
            else if (active == null && section is Section.Plants or Section.Strains && list.Items.Count != 0 && !searchTimer.IsEnabled)
            {
                managePlant.IsEnabled = false;
                openStrain.IsEnabled = siteAgenda.IsEnabled = false;
                batchActions.PrimaryCommands.Clear();
                batchActions.PrimaryCommands.Add(selectPage);
                if (section == Section.Strains) batchActions.PrimaryCommands.Add(editStrains);
                else foreach (var button in batchCommands) batchActions.PrimaryCommands.Add(button);
                foreach (var records in RecordLists)
                {
                    records.IsItemClickEnabled = false;
                    records.SelectionMode = ListViewSelectionMode.Multiple;
                }
                batchActions.Visibility = Visibility.Visible;
                UpdateGalleryControls(true);
                IconButton(selectRecords, "cancelSelection", Symbol.Cancel);
                ShowSelection();
            }
        };
        list.SelectionChanged += RecordSelectionChanged;
        localView.KeyDown += (_, args) =>
        {
            if (args.Key != Windows.System.VirtualKey.Escape || !SelectingRecords) return;
            EndSelection();
            selectRecords.Focus(FocusState.Keyboard);
            args.Handled = true;
        };

        batchActions.Content = selectedRecords;
        selectPage.Label = labels["selectPage"];
        selectPage.Click += (_, _) =>
        {
            if (section == Section.Plants)
            {
                var visible = VisiblePlants();
                ApplyPlantSelection(visible, selectPage.IsChecked == true ? visible : [], restore: true);
            }
            else if (selectPage.IsChecked == true) list.SelectAll();
            else list.SelectedItems.Clear();
        };
        editStrains.Label = labels["editStrains"];
        editStrains.Click += async (_, _) =>
        {
            if (!SelectingRecords || section != Section.Strains || active != null) return;
            var versions = list.SelectedItems.OfType<StackPanel>().Select(panel => (LocalRow)panel.Tag)
                .ToDictionary(row => row.Id, row => row.Version);
            if (versions.Count > 0) await EditStrain(null, versions);
        };
        foreach (var (key, icon) in new[]
        {
            ("movePlants", Symbol.MapPin), ("recordStage", Symbol.Sync), ("addReminder", Symbol.Clock),
            ("wateringPlain", Symbol.Filter), ("wateringWithFertilizer", Symbol.Add), ("maintenance", Symbol.Repair)
        })
        {
            var button = new AppBarButton { Tag = key, Label = labels[key], Icon = new SymbolIcon(icon) };
            button.Click += async (_, _) => await ChangeSelection(key);
            batchCommands.Add(button);
        }
        return batchActions;
    }

    private void RecordSelectionChanged(object sender, SelectionChangedEventArgs args)
    {
        if (active != null || !SelectingRecords || restoringPlantSelection) return;
        if (section == Section.Plants)
        {
            var checkedRows = RecordLists.SelectMany(records => records.SelectedItems.OfType<StackPanel>())
                .Select(panel => (LocalRow)panel.Tag).ToArray();
            ApplyPlantSelection(VisiblePlants(), checkedRows);
        }
        else ShowSelection();
    }

    private LocalRow[] VisiblePlants() => RecordLists
        .SelectMany(records => records.Items.OfType<StackPanel>()).Select(panel => (LocalRow)panel.Tag).ToArray();

    private void ApplyPlantSelection(LocalRow[] visible, LocalRow[] checkedRows, bool restore = false)
    {
        if (!plantSelection.TrySetPage(visible, checkedRows))
        {
            Error("batchPlantLimit");
            restore = true;
        }
        else if (status.Text == labels["batchPlantLimit"])
        {
            status.Text = "";
            status.Visibility = Visibility.Collapsed;
        }
        if (restore) RestorePlantSelection();
        else ShowSelection();
    }

    private void RestorePlantSelection()
    {
        var visible = VisiblePlants();
        plantSelection.TrySetPage(visible, visible.Where(row => plantSelection.Contains(row.Id)).ToArray());
        restoringPlantSelection = true;
        try
        {
            foreach (var records in RecordLists)
            {
                records.SelectedItems.Clear();
                foreach (var panel in records.Items.OfType<StackPanel>())
                    if (plantSelection.Contains(((LocalRow)panel.Tag).Id)) records.SelectedItems.Add(panel);
            }
        }
        finally { restoringPlantSelection = false; }
        ShowSelection();
    }

    private static string[] CommonCare(LocalRow[] plants) =>
        LocalValues.SharedCare(plants.Select(plant => plant.CareActions).ToArray());

    private void ShowSelection()
    {
        var plants = plantSelection.Plants;
        var count = section == Section.Plants ? plants.Length : list.SelectedItems.Count;
        selectedRecords.Text = $"{count:N0} · {labels[section == Section.Strains ? "selectedStrains" : "selectedPlants"]}";
        AutomationProperties.SetName(batchActions, selectedRecords.Text);
        selectPage.IsChecked = list.Items.Count != 0 && RecordLists.All(records => records.SelectedItems.Count == records.Items.Count);
        editStrains.IsEnabled = count > 0;
        if (section != Section.Plants) return;
        var allowed = CommonCare(plants);
        foreach (var button in batchCommands)
        {
            var key = (string)button.Tag;
            var visible = !LocalValues.IsCareAction(key) || allowed.Contains(key);
            button.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
            button.IsEnabled = visible && count > 0;
        }
    }

    private void EndSelection()
    {
        if (!SelectingRecords) return;
        batchActions.Visibility = Visibility.Collapsed;
        foreach (var records in RecordLists)
        {
            records.SelectedItems.Clear();
            records.SelectionMode = ListViewSelectionMode.None;
            records.IsItemClickEnabled = true;
        }
        plantSelection.Clear();
        UpdateGalleryControls(active == null);
        managePlant.IsEnabled = openStrain.IsEnabled = siteAgenda.IsEnabled = active == null;
        IconButton(selectRecords, section == Section.Strains ? "selectStrains" : "selectPlants", Symbol.SelectAll);
    }

    private async Task ChangeSelection(string key)
    {
        if (closed || active != null || !SelectingRecords || section != Section.Plants || context == null) return;
        var site = context.Id;
        var plants = plantSelection.Plants;
        if (plants.Length == 0) return;
        var ids = plants.Select(plant => plant.Id).ToArray();
        if (LocalValues.IsCareAction(key))
        {
            if (!CommonCare(plants).Contains(key)) return;
            var dialog = new WorkspaceDialog(this, sites, labels, key, site, ids);
            await ShowDialog(dialog);
            if (dialog.Saved && !closed) await Load(page);
            return;
        }

        var fields = new StackPanel { Spacing = 12 };
        Func<Task<LocalResult>> save;
        switch (key)
        {
            case "movePlants":
                var room = new TextBox { Header = labels["room"], MaxLength = 120 };
                var zone = new TextBox { Header = labels["zone"], MaxLength = 120 };
                fields.Children.Add(Pair(room, zone, 320));
                fields.Children.Add(new TextBlock { Text = labels["toSite"], TextWrapping = TextWrapping.Wrap });
                save = () =>
                {
                    var parent = room.Text;
                    var destination = zone.Text;
                    return Task.Run(() => sites.MovePlants(site, ids, parent, destination, CancellationToken.None));
                };
                break;
            case "recordStage":
                var picker = new ComboBox { Header = labels["cycle"] };
                var days = new TextBox { Header = labels["stageDays"], Visibility = Visibility.Collapsed };
                var preview = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                ConfigureStagePicker(picker, days, preview);
                fields.Children.Add(picker);
                fields.Children.Add(days);
                fields.Children.Add(preview);
                fields.Children.Add(new TextBlock { Text = labels["batchStageHint"], TextWrapping = TextWrapping.Wrap });
                save = async () =>
                {
                    if (picker.SelectedIndex < 0) return new LocalResult(422, [], "chooseStage", false);
                    if (!ReadStageDeadline(days.Text, preview, out var end))
                        return new LocalResult(422, [], "invalidStageDays", false);
                    var option = stageOptions[picker.SelectedIndex];
                    var reminder = StageReminder(option, end);
                    return await Task.Run(() => sites.ChangeStages(site, ids, option.Value, CancellationToken.None, end, reminder));
                };
                break;
            case "addReminder":
                var title = new TextBox { Header = labels["reminderName"], MaxLength = 120 };
                var suggested = LocalValues.SuggestedTime(DateTimeOffset.Now);
                var date = new CalendarDatePicker { Header = labels["dueDate"], MinDate = dueDate.MinDate, Date = suggested };
                var time = new TimePicker { Header = labels["dueTime"], Time = suggested.TimeOfDay };
                fields.Children.Add(title);
                fields.Children.Add(Pair(date, time));
                save = async () =>
                {
                    if (date.Date == null || !LocalValues.TryDueTime(date.Date.Value.Date, time.Time, out var due))
                        return new LocalResult(422, [], "invalidDueTime", false);
                    var label = title.Text;
                    return await Task.Run(() => sites.AddReminders(site, ids, label, due, CancellationToken.None));
                };
                break;
            default: return;
        }

        if (!await SaveDialog(key, fields, save, ids.Length)) return;
        if (key != "movePlants") RefreshAlerts();
        await Load(page);
    }
}
