using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Windows.System;

namespace Canabicultarr.Prototype;

internal sealed class WorkspaceDialog : ContentDialog
{
    private readonly WorkspaceView view;
    public bool Saved => view.Saved;
    public string? RemovedPlantId => view.RemovedPlantId;
    public LocalRow? PhotoGallery => view.PhotoGallery;

    public WorkspaceDialog(SitesWindow owner, Sites sites, Dictionary<string, string> labels, string screen, string id,
        string[]? plantIds = null, WorkspaceRow? file = null)
    {
        XamlRoot = owner.Content.XamlRoot;
        CloseButtonText = labels["close"];
        view = new WorkspaceView(this, owner, sites, labels, screen, id, plantIds);
        Content = view.Panel;
        Opened += async (_, _) => await view.Open(file);
        Closing += (_, args) => { if (!view.Close()) args.Cancel = true; };
    }
}

// Both the local dialog and the already-open connection dialog host the same controls.
internal sealed partial class WorkspaceView
{
    private readonly ContentDialog dialog;
    private readonly ConnectionDialog? connection;
    public Grid Panel { get; } = new() { RowSpacing = 4 };

    private sealed record Route(string Screen, string Id, int Page = 1, string Search = "",
        Dictionary<string, string>? Draft = null)
    {
        // Keep the displayed dates when returning from a day or exporting after midnight.
        public ActivityPeriod? Period { get; init; } = Screen == "dailyActivity" ? LocalValues.ActivityDays(Id, DateTime.Today) : null;
        public bool HasExportFormats => Screen is "overview" or "readings" or "readingReport" || Sites.ServerReport(Screen);
        public string? ReportAsOf { get; init; }
        public string ExportFormat { get; init; } = "csv";
        public WorkspaceRow? EntryFile { get; init; }
    }

    private readonly Stack<Route> parents = new();
    private readonly SitesWindow owner;
    private readonly Sites sites;
    private readonly string[]? plantIds;
    public bool Saved { get; private set; }
    public string? RemovedPlantId { get; private set; }
    public LocalRow? PhotoGallery { get; private set; }
    private readonly Dictionary<string, string> labels;
    private Dictionary<string, string>? stageNames;
    private Dictionary<string, string>? stageIcons;
    private readonly TextBlock heading = new() { TextWrapping = TextWrapping.Wrap, FontSize = 20, FontWeight = FontWeights.SemiBold };
    private readonly TextBlock subject = new() { TextWrapping = TextWrapping.Wrap, Opacity = 0.8 };
    private readonly Button back = new() { Content = new SymbolIcon(Symbol.Back), Visibility = Visibility.Collapsed };
    private readonly Button retry = new() { Visibility = Visibility.Collapsed };
    private readonly TextBox search = new() { MaxLength = 240, Visibility = Visibility.Collapsed };
    private readonly DispatcherTimer debounce = new() { Interval = TimeSpan.FromMilliseconds(250) };
    private readonly ProgressBar busy = new() { IsIndeterminate = true, Visibility = Visibility.Collapsed };
    private readonly InfoBar error = new() { Severity = InfoBarSeverity.Error, IsClosable = false };
    private readonly TextBlock exportStatus = new() { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
    private readonly StackPanel body = new() { Spacing = 8 };
    private readonly ScrollViewer scroll = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };
    private readonly StackPanel pager = new()
    {
        Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center,
        Spacing = 12, Visibility = Visibility.Collapsed
    };
    private readonly Button previous = new();
    private readonly Button next = new();
    private readonly TextBlock page = new() { VerticalAlignment = VerticalAlignment.Center };
    private Route current;
    private EquipmentSelection? equipment;
    private string? pathTarget;
    private CancellationTokenSource? active;
    private bool saving;
    private byte[]? photo;
    private bool readingPhoto;
    private bool closed;

    public WorkspaceView(ContentDialog dialog, SitesWindow owner, Sites sites, Dictionary<string, string> labels,
        string screen, string id, string[]? plantIds = null)
    {
        this.dialog = dialog;
        connection = dialog as ConnectionDialog;
        this.plantIds = plantIds;
        this.owner = owner;
        this.sites = sites;
        this.labels = labels;
        current = new Route(screen, id);
        heading.Text = labels["workspace"];
        AutomationProperties.SetName(back, labels["back"]);
        ToolTipService.SetToolTip(back, labels["back"]);
        back.KeyboardAccelerators.Add(new KeyboardAccelerator { Key = VirtualKey.Left, Modifiers = VirtualKeyModifiers.Menu });
        back.Click += async (_, _) =>
        {
            if (active == null && parents.TryPop(out var parent)) await Load(parent);
        };
        retry.Content = labels["retry"];
        retry.Click += async (_, _) => await Load(current);
        previous.Content = labels["previous"];
        next.Content = labels["next"];
        previous.Click += async (_, _) => await LoadPage(current.Page - 1, current.Search);
        next.Click += async (_, _) => await LoadPage(current.Page + 1, current.Search);
        pager.Children.Add(previous);
        pager.Children.Add(page);
        pager.Children.Add(next);
        ConfigureSearch();

        var title = new Grid { ColumnSpacing = 8, Children = { back, heading } };
        title.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        title.ColumnDefinitions.Add(new ColumnDefinition());
        Grid.SetColumn(heading, 1);
        scroll.Content = body;
        var panel = Panel;
        foreach (var child in new FrameworkElement[] { title, subject, search, busy, error, exportStatus, retry, scroll, pager })
        {
            Grid.SetRow(child, panel.RowDefinitions.Count);
            panel.RowDefinitions.Add(new RowDefinition { Height = child == scroll ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
            panel.Children.Add(child);
        }
        Resize(dialog.XamlRoot, null);
    }

    private void Resize(XamlRoot root, XamlRootChangedEventArgs? args)
    {
        Panel.Width = Math.Clamp(root.Size.Width - 100, 0, 480);
        Panel.Height = Math.Clamp(root.Size.Height - (connection == null ? 175 : 220), 150, 600);
    }

    public async Task Open(WorkspaceRow? file = null)
    {
        closed = false;
        if (file != null)
        {
            if (file.Id != current.Id || !LocalValues.LocalEntryFile(connection != null, current.Screen, file))
            {
                ShowError("fileUnavailable");
                return;
            }
            current = new Route(file.Screen, file.Id) { EntryFile = file };
        }
        PhotoGallery = null;
        dialog.XamlRoot.Changed += Resize;
        dialog.PrimaryButtonClick += Submit;
        dialog.SecondaryButtonClick += Export;
        Resize(dialog.XamlRoot, null);
        await Load(current);
    }

    public bool Close(bool force = false)
    {
        if (saving && !force) return false;
        closed = true;
        equipment = null;
        photo = null;
        active?.Cancel();
        ClearEntryPreview();
        debounce.Stop();
        dialog.XamlRoot.Changed -= Resize;
        dialog.PrimaryButtonClick -= Submit;
        dialog.SecondaryButtonClick -= Export;
        dialog.PrimaryButtonText = dialog.SecondaryButtonText = "";
        dialog.DefaultButton = ContentDialogButton.None;
        dialog.IsPrimaryButtonEnabled = dialog.IsSecondaryButtonEnabled = true;
        return true;
    }

    private bool Ready => !closed && active == null && !debounce.IsEnabled && search.Text == current.Search;

    private bool IsStrainBatch => current.Screen == "serverStrainBatch";

    private string StrainBatchLabel()
    {
        var count = inputs.Count(input => input.Field.Key.StartsWith("strain_", StringComparison.Ordinal)
            && input.Editor is ToggleSwitch { IsOn: true });
        return $"{labels["editStrains"]} ({count})";
    }

    private bool CanSubmit
    {
        get
        {
            if (!Ready) return false;
            if (inputs.Any(input => input.Field is { Key: "previous", Required: true } && input.Read().Length == 0)) return false;
            if (!LocalValues.WorkspaceConfirmed(inputs.Select(input =>
                (input.Field.Key, input.Editor is ToggleSwitch { IsOn: true })))) return false;
            if (connection == null) return equipment == null || (equipment.CanSubmit && dialog.PrimaryButtonText.Length > 0);
            if (current.Screen == "serverUploadImage") return !readingPhoto && photo != null;
            var batch = current.Screen is "serverActionBatch" or "serverWaterBatch" or "serverCareBatch" or "serverMoveBatch"
                || (current.Id.Length == 0 && LocalValues.GuestPlantAction(current.Screen));
            if (batch && !inputs.Any(input => input.Field.Key.StartsWith("plant_", StringComparison.Ordinal)
                    && input.Editor is ToggleSwitch { IsOn: true })) return false;
            if (IsStrainBatch) return LocalValues.StrainBatchReady(inputs.Select(input => (input.Field.Key, input.Read())));
            return true;
        }
    }

    private async void Submit(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        args.Cancel = true;
        if (CanSubmit && ReadFields() is { } values) await Load(current, values);
    }

    private async void Export(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        args.Cancel = true;
        if (debounce.IsEnabled || active != null) return;
        if (current.HasExportFormats) ChooseExport();
        else if (current.Screen == "serverFile") await Load(current with { ExportFormat = "file" }, export: true);
        else await Load(current, export: true);
    }

    private void ConfigureSearch()
    {
        search.PlaceholderText = labels["searchWorkspace"];
        AutomationProperties.SetName(search, labels["searchWorkspace"]);
        search.TextChanged += (_, _) =>
        {
            if (closed || search.Text == current.Search && !debounce.IsEnabled) return;
            debounce.Stop();
            debounce.Start();
            ResetEquipmentConfirmation();
            dialog.IsPrimaryButtonEnabled = dialog.IsSecondaryButtonEnabled = false;
            pager.Visibility = Visibility.Collapsed;
        };
        debounce.Tick += async (_, _) =>
        {
            if (active != null) return;
            debounce.Stop();
            await LoadPage(1, search.Text);
        };
    }

    private Task LoadPage(int page, string query)
    {
        if (closed || active != null || debounce.IsEnabled) return Task.CompletedTask;
        ResetEquipmentConfirmation();
        var draft = LocalValues.WorkspacePageDraft(current.Screen, current.Draft,
            inputs.Select(input => (input.Field.Key, input.Read())));
        return Load(current with { Page = page, Search = query, Draft = draft });
    }

    private async Task Load(Route target, Dictionary<string, string>? values = null, bool export = false)
    {
        if (closed || active != null) return;
        if (export && connection != null && (!Sites.ServerExport(target.Screen) || string.IsNullOrEmpty(target.ReportAsOf))) return;
        debounce.Stop();
        using var request = new CancellationTokenSource();
        active = request;
        saving = values != null;
        busy.Visibility = Visibility.Visible;
        scroll.IsEnabled = back.IsEnabled = retry.IsEnabled = dialog.IsPrimaryButtonEnabled = false;
        dialog.IsSecondaryButtonEnabled = false;
        exportStatus.Visibility = Visibility.Collapsed;
        search.IsEnabled = !saving && !export;
        var previousPager = pager.Visibility;
        pager.Visibility = Visibility.Collapsed;
        error.IsOpen = false;
        try
        {
            if (export)
            {
                await SaveExport(target, request.Token);
                return;
            }
            if (values != null)
            {
                var saved = await Request(target, request.Token, values);
                if (closed) return;
                if (saved.Status != 200 || saved.Error != null) { ShowError(saved.Error); return; }
                equipment = null;
                Saved = true;
                if (connection == null && target.Screen == "removeLocalPlant" && target.Id.Length > 0)
                {
                    // The owner refreshes reminders and the dashboard without reopening the deleted plant.
                    RemovedPlantId = target.Id.Split(':', 2)[0];
                    saving = false;
                    dialog.Hide();
                    return;
                }
                if (connection == null) owner.RefreshAlerts();
                // Only confirmed transitions invalidate the parent form. Back navigation keeps its draft.
                if (target.Screen == "retireCareType" && parents.TryPeek(out var picker) && picker.Screen == "mergeCareType")
                    parents.Pop();
                var stage = target.Screen == "guestApplyPath" ? pathTarget : values.GetValueOrDefault("stage");
                var completed = LocalValues.CompletedWorkspacePickers(target.Screen, parents.Select(route => route.Screen), stage);
                for (var index = 0; index < completed; index++) parents.Pop();
                var invalidated = target.Screen switch
                {
                    "applyStagePath" or "repot" => "lifecycle",
                    "deleteStagePath" => "stagePath",
                    "deleteStage" => "rule",
                    "retireCareType" => "careType",
                    "deleteTemplate" => "template",
                    "deleteEventType" => "eventType",
                    "deleteMeasureType" => "measureType",
                    "newWateringProduct" => "findWateringProduct",
                    _ => null
                };
                if (parents.TryPeek(out var form) && form.Screen == invalidated)
                {
                    parents.Pop();
                    // A product found beyond the first page also completes the original add form.
                    if (target.Screen == "newWateringProduct" && parents.TryPeek(out var add) && add.Screen == target.Screen)
                        parents.Pop();
                }
                if (plantIds != null || ((invalidated != null || completed > 0) && parents.Count == 0))
                {
                    saving = false;
                    dialog.Hide();
                    return;
                }
                target = parents.TryPop(out var parent) ? parent : current;
            }

            saving = false;
            ShowRoute(target);
            if (connection == null && target.EntryFile is { } file)
            {
                await PreviewEntry(file, target.Page, request.Token);
                return;
            }
            var result = await Request(target, request.Token);
            if (closed || debounce.IsEnabled) return;
            // The last plant may have left this group, either on save or before returning from its details.
            if (parents.TryPeek(out var report) && LocalValues.ReturnToGuestReport(target.Screen, report.Screen, result.Status))
            {
                ShowRoute(parents.Pop());
                result = await Request(report, request.Token);
                if (closed || debounce.IsEnabled) return;
            }
            if (result.Status != 200 || result.Error != null || result.Panel == null)
            {
                ShowError(result.Error);
                return;
            }
            Render(result.Panel, result.HasNext);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or
            DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            if (!closed) ShowError(connection == null ? "storageUnavailable" : "serverUnavailable", keepReport: export);
        }
        finally
        {
            active = null;
            if ((saving || export) && !closed) pager.Visibility = previousPager;
            saving = false;
            if (!closed)
            {
                busy.Visibility = Visibility.Collapsed;
                dialog.IsPrimaryButtonEnabled = CanSubmit;
                dialog.IsSecondaryButtonEnabled = Ready;
                scroll.IsEnabled = back.IsEnabled = retry.IsEnabled = search.IsEnabled = true;
            }
        }
    }

    private void ShowRoute(Route target)
    {
        if (current.Screen != target.Screen || current.Id != target.Id)
        {
            equipment = null;
            ClearEntryPreview();
            photo = null;
            search.Visibility = subject.Visibility = Visibility.Collapsed;
            heading.Text = labels["workspace"];
            body.Children.Clear();
            inputs.Clear();
        }
        current = target;
        if (search.Text != target.Search) search.Text = target.Search;
        dialog.PrimaryButtonText = dialog.SecondaryButtonText = "";
        back.Visibility = parents.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        retry.Visibility = Visibility.Collapsed;
    }

    private Task<LocalResult> Request(Route route, CancellationToken token, Dictionary<string, string>? values = null) =>
        connection != null
            ? connection.LoadWorkspace(route.Screen, route.Id, route.Page, route.Search, values, token, values == null ? null : photo)
            : Task.Run(() => sites.Workspace(route.Screen, route.Id, token, route.Page, route.Search, values, plantIds, route.Period));

    private void ShowError(string? key, bool keepReport = false)
    {
        if (!saving && !keepReport)
        {
            retry.Visibility = Visibility.Visible;
            body.Children.Clear();
        }
        error.Message = labels.GetValueOrDefault(key ?? "", labels["storageUnavailable"]);
        error.IsOpen = true;
    }

    private string Label(string key) => LocalValues.WithIcon(stageIcons?.GetValueOrDefault(key),
        stageNames?.GetValueOrDefault(key) ?? labels.GetValueOrDefault(key, key));

    private async Task OpenWeb(string path)
    {
        if (closed || active != null || debounce.IsEnabled || connection?.WorkspaceAddress(path) is not { } address)
            return;
        try
        {
            if (await Launcher.LaunchUriAsync(address)) return;
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or UnauthorizedAccessException)
        {
            // Report the launch failure without exposing the server address.
        }
        if (!closed)
        {
            error.Message = labels["noBrowser"];
            error.IsOpen = true;
        }
    }

    private void Render(WorkspacePanel panel, bool hasNext)
    {
        stageNames = panel.StageNames;
        stageIcons = panel.StageIcons;
        pathTarget = current.Screen == "guestApplyPath" ? panel.Rows.FirstOrDefault(row => row.Label == "nextStageTarget")?.Badge : null;
        dialog.DefaultButton = (connection == null && current.Screen is "removeLocalPlant" or "purgeLocalReadings") ||
            panel.Title is "deleteStage" or "deleteStagePath" or "retireCareType" or "confirmCareTypeMerge" or
                "deleteEventType" or "deleteTemplate" or "deleteMeasureType" or "purgeLocalReadings" or
                "serverDeletePlant" or "serverDeleteLocation" or "serverDeleteFolder" or "serverRemoveReminder" or
                "serverRemoveSource" or "serverRemoveStage" or "serverRemoveTransition" or "serverRemovePeriod" or
                "serverRemoveDose" or "guestRemovePoint" or "offlineDiscard"
            ? ContentDialogButton.Close : ContentDialogButton.None;
        heading.Text = Label(panel.Title);
        subject.Text = panel.Subject;
        subject.Visibility = panel.Subject.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        search.Visibility = panel.Searchable ? Visibility.Visible : Visibility.Collapsed;
        body.Children.Clear();
        inputs.Clear();
        if (connection == null && EquipmentSelection.Applies(current.Screen, panel.Title))
        {
            equipment ??= new EquipmentSelection();
            equipment.Show(current.Screen, current.Id, panel.Fields.Where(field => field.Kind == "toggle").Select(field => field.Key));
        }
        else equipment = null;
        for (var i = ShowStockSummary(panel.Rows); i < panel.Rows.Length; i++)
        {
            var row = panel.Rows[i];
            if (current.Screen is ("guestDashboard" or "serverDashboardGroup") &&
                row.Screen is ("guestPlant" or "serverPlant" or "serverChannel"))
            {
                var strip = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12 };
                while (true)
                {
                    var card = Row(panel.Rows[i]);
                    card.Width = row.Screen == "serverPlant" ? RecordCards.Width : 280;
                    strip.Children.Add(card);
                    if (i + 1 >= panel.Rows.Length || panel.Rows[i + 1].Screen != row.Screen) break;
                    i++;
                }
                body.Children.Add(new ScrollViewer
                {
                    Content = strip, HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                    HorizontalScrollMode = ScrollMode.Enabled, VerticalScrollMode = ScrollMode.Disabled,
                    VerticalScrollBarVisibility = ScrollBarVisibility.Disabled, Padding = new Thickness(0, 0, 0, 8)
                });
            }
            else body.Children.Add(Row(row));
        }
        if ((panel.Rows.Length == 0 && panel.Fields.Length == 0 && panel.Action.Length == 0) ||
            (panel.Searchable && panel.Rows.All(row =>
                row.Label.Length != 0 && row.Name.Length == 0 && row.Detail.Length == 0 && row.Screen.Length != 0)))
        {
            var stock = current.Screen is "stock" or "stockLow" or "places" or "stockPlaces" or "stockMovements" or
                "serverItems" or "serverLowStock" or "serverStockBalances" or "serverStockMovements";
            body.Children.Add(stock ? RecordCards.Empty(labels["emptyWorkspace"]) :
                new TextBlock { Text = labels["emptyWorkspace"], TextWrapping = TextWrapping.Wrap });
        }
        var firstField = body.Children.Count;
        foreach (var field in panel.Fields)
        {
            var guestCare = current.Screen is "guestWater" or "guestFertilize" or "guestMaintain";
            var value = field.Key == "caption" && (plantIds != null || current.Screen == "repot" || guestCare) && field.Value.Length == 0
                ? Label(guestCare ? panel.Title : current.Screen) : field.Value;
            if (equipment != null)
                value = equipment.Contains(field.Key) ? "true" : "false";
            else if (current.Draft?.TryGetValue(field.Key, out var draft) == true &&
                (field.Kind != "choice" || draft.Length == 0 || field.Options.Any(option => option.Value == draft)))
                value = draft;
            AddField(field, value);
        }
        if (equipment != null) BindEquipmentSelection(equipment, firstField);
        if (panel.WebPath is { } path && connection?.WorkspaceAddress(path) != null)
        {
            var open = new Button { Content = labels["serverOpenWeb"], HorizontalAlignment = HorizontalAlignment.Stretch };
            open.Click += async (_, _) => await OpenWeb(path);
            body.Children.Add(open);
        }
        if (current.Screen is "lifecycle" or "guestTransition") BindHarvestWeight();
        if (panel.Action.Length != 0) dialog.PrimaryButtonText = IsStrainBatch ? StrainBatchLabel() : Label(panel.Action);
        chooseOverviewDays = current.Screen == "overview" && panel.Rows.Any(row => row.Screen == "sitePeriods");
        if (connection != null) current = current with { ReportAsOf = panel.CanExport ? panel.ReportAsOf : null };
        if (panel.CanExport)
            dialog.SecondaryButtonText = labels[current.Screen == "serverFile" ? "export" : current.HasExportFormats ? "exportReportMenu" : "exportCsv"];
        pager.Visibility = current.Page > 1 || hasNext ? Visibility.Visible : Visibility.Collapsed;
        previous.IsEnabled = current.Page > 1;
        next.IsEnabled = hasNext;
        page.Text = current.Page.ToString("N0");
        scroll.ChangeView(null, 0, null, true);
    }
}
