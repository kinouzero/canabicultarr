using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.XamlTypeInfo;
using Microsoft.UI.Xaml.Media;
using Windows.Storage.Pickers;

namespace Canabicultarr.Prototype;

internal sealed partial class App : Application, IXamlMetadataProvider
{
    // This code-only app has no App.xaml to generate the provider for built-in control resources.
    private readonly XamlControlsXamlMetaDataProvider controls = new();
    private Window? window;

    public IXamlType GetXamlType(Type type) => controls.GetXamlType(type);
    public IXamlType GetXamlType(string fullName) => controls.GetXamlType(fullName);
    public XmlnsDefinition[] GetXmlnsDefinitions() => controls.GetXmlnsDefinitions();

    [STAThread]
    public static void Main()
    {
        // The per-user installer uses the same mutex during upgrades and removal.
        using var lifetime = new Mutex(false, @"Local\Canabicultarr-Native", out var created);
        if (!created) return;
        WinRT.ComWrappersSupport.InitializeComWrappers();
        Start(_ =>
        {
            SynchronizationContext.SetSynchronizationContext(
                new DispatcherQueueSynchronizationContext(DispatcherQueue.GetForCurrentThread()));
            new App();
        });
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        var preferences = new DisplayPreferences(SitesWindow.ProfileDirectory);
        preferences.ApplyStartupLanguage();
        Resources.MergedDictionaries.Add(new XamlControlsResources());
        window = new SitesWindow(preferences, new DesktopPalette(Resources, preferences.Palette));
        window.Activate();
    }
}

internal static class NativeTab
{
    internal static SelectorBarItem Create(string key, string text, object? tag = null)
    {
        var symbol = key switch
        {
            "sites" => Symbol.Home,
            "strains" => Symbol.Library,
            "agenda" or "agendaPlanned" => Symbol.Calendar,
            "agendaHistory" => Symbol.Clock,
            "inventory" => Symbol.Shop,
            "journal" => Symbol.Read,
            "cycle" => Symbol.Sync,
            "reminders" => Symbol.Clock,
            "filesTab" or "fileExplorer" => Symbol.Folder,
            "photosTab" or "photoLibrary" => Symbol.Pictures,
            "accountTab" => Symbol.Contact,
            "sharingNetwork" => Symbol.Link,
            "sharingDevices" => Symbol.CellPhone,
            _ => throw new ArgumentOutOfRangeException(nameof(key))
        };
        var item = new SelectorBarItem { Tag = tag, Text = text, Icon = new SymbolIcon(symbol) };
        AutomationProperties.SetName(item, text);
        return item;
    }
}

internal sealed partial class SitesWindow : Window
{
    private readonly Dictionary<string, string> labels;
    internal static string ProfileDirectory => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Canabicultarr Prototype");
    private readonly Sites sites = new(ProfileDirectory);
    private readonly TextBlock heading = new() { FontSize = 26, TextTrimming = TextTrimming.CharacterEllipsis };
    private readonly TextBox name = new();
    private readonly Button attach = new();
    private readonly Button back = new();
    private readonly Button settings = new();
    private readonly Button workspace = new();
    private readonly TextBlock workspaceTitle = new();
    private readonly Button imageTools = new();
    private readonly Dictionary<string, (double Signal, double Value)> lightReferences = new();
    private readonly Button sensors = new();
    private readonly SharingServer sharing;
    private readonly Button share = new();
    private LocalRow? sharedSite;
    private enum Section { Sites, Strains, Plants, Journal, Cycle, Reminders, Files, Gallery, Library, Explorer, Agenda, Inventory, Movements }

    private readonly Stack<(Section Section, LocalRow? Context, int Page)> parents = new();
    private Section section;
    private LocalRow? context;
    private readonly Grid localView = new() { Padding = new Thickness(20), RowSpacing = 12, MaxWidth = 1040 };
    private readonly SelectorBar rootTabs;
    private readonly SelectorBar plantTabs;
    private readonly ToggleSwitch photosOnly = new();
    private readonly Button importPhoto = new();
    private readonly Button choosePhoto = new();
    private readonly TextBox photoSearch = new() { MaxLength = 240 };
    private readonly Grid fileTools;
    private WorkspaceDialog? galleryWorkspace;
    private string? GalleryLocation => context?.Operation switch
    {
        "sitePhotos" => "site", "roomPhotos" => "room", "zonePhotos" => "zone", _ => null
    };
    private bool PickingStrainPhoto => section == Section.Library && parents.TryPeek(out var source) &&
        source.Section == Section.Gallery && GalleryLocation == null;
    private readonly ContentControl editor = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };
    private readonly StackPanel inputs = new() { Spacing = 12 };
    private readonly TextBlock hint = new() { TextWrapping = TextWrapping.Wrap, Opacity = 0.75 };
    private EntryAttachments entryFiles = EntryAttachments.Empty;
    private readonly StackPanel entryFileRows = new() { Spacing = 6 };
    private readonly TextBlock status = new() { TextWrapping = TextWrapping.Wrap };
    private readonly ListView list = new() { SelectionMode = ListViewSelectionMode.None };
    private readonly Button action = new();
    private readonly Button previous = new();
    private readonly Button next = new();
    private readonly Button refresh = new();
    private CancellationTokenSource? active;
    private bool closed;
    private int page = 1;
    private bool hasNext;

    public SitesWindow(DisplayPreferences preferences, DesktopPalette palette)
    {
        this.preferences = preferences;
        this.palette = palette;
        Title = "Canabicultarr";
        var language = LocalValues.DisplayLanguage;
        string Catalog(string name) => File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "strings", name + ".json"));
        labels = JsonSerializer.Deserialize<Dictionary<string, string>>(Catalog(language)) ?? throw new InvalidDataException();
        var stageKeys = JsonSerializer.Deserialize<string[]>(Catalog("stages")) ?? throw new InvalidDataException();
        defaultStages = stageOptions = Array.ConvertAll(stageKeys, key => new WorkspaceOption(key, key, ""));

        var form = new StackPanel { Spacing = 12 };
        var top = new ScrollViewer { Content = form, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        localView.SizeChanged += (_, e) => top.MaxHeight = Math.Max(100, e.NewSize.Height - 200);
        back.KeyboardAccelerators.Add(new KeyboardAccelerator
        {
            Key = Windows.System.VirtualKey.Left, Modifiers = Windows.System.VirtualKeyModifiers.Menu
        });
        refresh.KeyboardAccelerators.Add(new KeyboardAccelerator { Key = Windows.System.VirtualKey.F5 });
        back.Click += async (_, _) =>
        {
            if (section == Section.Plants && galleryDetail != null)
            {
                await ReturnToGallery();
                return;
            }
            if (active != null || !parents.TryPop(out var parent)) return;
            if (section == Section.Gallery && galleryWorkspace is { } workspaceDialog)
            {
                galleryWorkspace = null;
                ConfigureSection(parent.Section, parent.Context, parent.Page);
                await OpenWorkspace(workspaceDialog);
            }
            else Navigate(parent.Section, parent.Context, parent.Page);
        };
        sharing = new SharingServer(sites);
        sharing.Stopped += UpdateSharing;
        share.Click += async (_, _) => await ShowSharing(sharing.Running ? sharedSite : context);
        IconButton(sensors, "bleOpen", Symbol.Find);
        sensors.Click += async (_, _) => await ShowTool("bleTitle");
        rootTabs = Tabs((Section.Sites, "sites"), (Section.Strains, "strains"), (Section.Agenda, "agenda"),
            (Section.Inventory, "inventory"), (Section.Library, "photoLibrary"), (Section.Explorer, "fileExplorer"));
        plantTabs = Tabs((Section.Journal, "journal"), (Section.Cycle, "cycle"), (Section.Reminders, "reminders"),
            (Section.Files, "filesTab"));
        ConfigureFields();
        editor.Content = inputs;
        form.Children.Add(Header());
        form.Children.Add(rootTabs);
        form.Children.Add(strainLink);
        form.Children.Add(plantTraits);
        form.Children.Add(hint);
        form.Children.Add(plantTabs);
        photosOnly.Header = labels["photosOnly"];
        photosOnly.Toggled += async (_, _) =>
        {
            if (section != Section.Files || active != null) return;
            ClearRows();
            page = 1;
            hasNext = false;
            await Load(1);
        };
        choosePhoto.Content = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 8,
            Children = { new SymbolIcon(Symbol.Pictures), new TextBlock { Text = labels["choosePhoto"] } }
        };
        choosePhoto.Click += (_, _) =>
        {
            if (active != null || context == null) return;
            parents.Push((section, context, page));
            Navigate(Section.Library, context, 1);
        };
        fileTools = new Grid { ColumnSpacing = 12 };
        fileTools.ColumnDefinitions.Add(new ColumnDefinition());
        fileTools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(choosePhoto, 1);
        fileTools.Children.Add(photosOnly);
        fileTools.Children.Add(choosePhoto);
        form.Children.Add(fileTools);
        form.Children.Add(photoSearch);
        moveActions = Pair(moveHere, cancelMove, 320);
        form.Children.Add(Explorer());
        importPhoto.Click += PickFile;
        form.Children.Add(Dashboard());
        form.Children.Add(StrainTools());
        form.Children.Add(InventoryTools());
        form.Children.Add(stockSummary);
        form.Children.Add(BatchActions());
        form.Children.Add(editor);
        form.Children.Add(action);
        form.Children.Add(status);
        attach.Content = labels["entryAddFiles"];
        attach.Click += PickFile;
        list.ItemContainerStyle = new Style(typeof(ListViewItem))
        {
            Setters = { new Setter(Control.HorizontalContentAlignmentProperty, HorizontalAlignment.Stretch) }
        };
        list.ItemClick += async (_, e) =>
        {
            if (active != null || SelectingRecords || e.ClickedItem is not StackPanel { Tag: LocalRow row }) return;
            if (section == Section.Journal)
            {
                if (!closed) await OpenWorkspace(new WorkspaceDialog(this, sites, labels, "entryReview", row.Id));
                return;
            }
            if (section == Section.Strains)
            {
                await OpenStrain(row.Id);
                return;
            }
            if (hosting && section == Section.Sites)
            {
                await ShowSharing(row);
                return;
            }
            var target = section switch
            {
                Section.Sites => Section.Plants,
                Section.Plants => Section.Journal,
                Section.Inventory => Section.Movements,
                _ => section
            };
            OpenRecord(target, row);
        };
        foreach (var field in new[] { name, quantity, reminderName })
            field.KeyDown += (_, e) =>
            {
                if (e.Key != Windows.System.VirtualKey.Enter || active != null) return;
                e.Handled = true;
                Submit();
            };
        action.Click += (_, _) =>
        {
            if (active != null) active.Cancel();
            else Submit();
        };

        foreach (var (button, key, delta) in new[] { (previous, "previous", -1), (next, "next", 1) })
        {
            button.Content = labels[key];
            button.Click += (_, _) => _ = Load(page + delta, paging: true);
            navigation.Children.Add(button);
        }
        navigation.Children.Insert(1, pageNumber);
        foreach (var control in new FrameworkElement[] { top, list, navigation })
        {
            Grid.SetRow(control, localView.RowDefinitions.Count);
            localView.RowDefinitions.Add(new RowDefinition { Height = control == list ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
            localView.Children.Add(control);
        }
        var backupTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(15) };
        var backupCancellation = new CancellationTokenSource();
        async Task BackupIfDue()
        {
            if (closed || sharing.Running) return;
            try
            {
                var result = await Task.Run(() => sites.ScheduledBackup("scheduleTick", backupCancellation.Token));
                if (!closed && result.Error != null) Error(result.Error);
            }
            catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or IOException or InvalidDataException
                or UnauthorizedAccessException or JsonException or DllNotFoundException or EntryPointNotFoundException
                or BadImageFormatException)
            {
                if (!closed) Error("backupScheduleDue");
            }
        }
        backupTimer.Tick += async (_, _) => await BackupIfDue();
        backupTimer.Start();
        var controlTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(20) };
        var checking = false;
        controlTimer.Tick += async (_, _) =>
        {
            if (closed || checking) return;
            checking = true;
            try
            {
                var stamp = DateTime.Now.ToString("yyyyMMddHHmm", System.Globalization.CultureInfo.InvariantCulture);
                var result = await Task.Run(() => sites.Workspace("desktopControlTick", stamp, backupCancellation.Token));
                if (!closed && result.Error != null) Error(result.Error);
            }
            catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException
                or JsonException or DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
            {
                if (!closed) Error("desktopUnavailable");
            }
            finally { checking = false; }
        };
        controlTimer.Start();
        Closed += (_, _) =>
        {
            searchTimer.Stop();
            controlTimer.Stop();
            backupTimer.Stop();
            backupCancellation.Cancel();
            closed = true;
            active?.Cancel();
            sharing.Dispose();
        };
        _ = BackupIfDue();
        ConfigureModes(localView);
        ConfigureAlerts();
    }

    private SelectorBar Tabs(params (Section Target, string Label)[] choices)
    {
        var tabs = new SelectorBar();
        foreach (var choice in choices)
            tabs.Items.Add(NativeTab.Create(choice.Label, labels[choice.Label], choice.Label));
        tabs.SelectedItem = tabs.Items[0];
        tabs.SelectionChanged += (_, _) =>
        {
            if (tabs.SelectedItem == null || tabs.Visibility != Visibility.Visible) return;
            var index = tabs.Items.IndexOf(tabs.SelectedItem);
            if (index >= 0 && active == null && choices[index].Target != section)
                Navigate(choices[index].Target, context, 1);
        };
        return tabs;
    }

    private async Task OpenWorkspace(WorkspaceDialog? previous = null)
    {
        if (closed || active != null || hosting || localView.Visibility != Visibility.Visible) return;
        var screen = section switch
        {
            Section.Sites => "home",
            Section.Plants => "site",
            Section.Movements => "stockPlaces",
            Section.Cycle => "lifecycle",
            _ => "plant"
        };
        var dialog = previous ?? new WorkspaceDialog(this, sites, labels, screen, context?.Id ?? "");
        await ShowDialog(dialog);
        if (closed) return;
        if (dialog.PhotoGallery is { } location)
        {
            galleryWorkspace = dialog;
            parents.Push((section, context, page));
            Navigate(Section.Gallery, location, 1);
            return;
        }
        RefreshAlerts();
        if (dialog.RemovedPlantId is { } removed && context?.Id == removed &&
            section is Section.Journal or Section.Cycle or Section.Reminders or Section.Files)
        {
            if (parents.TryPeek(out var dashboard) && dashboard.Section == Section.Plants && dashboard.Context != null)
            {
                parents.Pop();
                ConfigureSection(Section.Plants, dashboard.Context, dashboard.Page);
            }
            else
            {
                parents.Clear();
                ConfigureSection(Section.Sites, null, 1);
            }
        }
        var cycleSaved = section == Section.Cycle && dialog.Saved && dialog.RemovedPlantId == null;
        if (cycleSaved) ClearAfterSave();
        await Load(cycleSaved ? 1 : page);
    }

    private async Task ShowSharing(LocalRow? selected)
    {
        if (active != null || selected == null) return;
        hosting = false;
        sharedSite = selected;
        await ShowDialog(new SharingDialog(this, sites, sharing, selected, labels));
        UpdateSharing();
    }

    private void UpdateSharing()
    {
        if (closed) return;
        var running = sharing.Running;
        if (!running) sharedSite = null;
        if (section == Section.Agenda)
            hint.Text = labels[context == null ? "agendaAllSites" : "agendaSite"] +
                (running ? Environment.NewLine + labels["sharingScope"] : "");
        else if (section is Section.Sites or Section.Strains or Section.Plants or Section.Inventory)
            hint.Text = labels[running ? "sharingScope" : hosting ? "modeHostNext" : "hint"];
        backup.IsEnabled = !running;
        ToolTipService.SetToolTip(backup, running ? labels["backupSharing"] : null);
        activeHost.Visibility = running ? Visibility.Visible : Visibility.Collapsed;
        activeHost.Text = running ? $"{labels["sharingOn"]} · {sharedSite?.Name}" : "";
        share.Visibility = running || section == Section.Plants ? Visibility.Visible : Visibility.Collapsed;
        var access = running ? $"{labels["sharingOn"]} · {sharedSite?.Name ?? context?.Name}" : labels["shareSite"];
        share.Content = new SymbolIcon(running ? Symbol.Link : Symbol.Share);
        AutomationProperties.SetName(share, access);
        ToolTipService.SetToolTip(share, access);
    }

    private void OpenRecord(Section target, LocalRow row)
    {
        if (closed || active != null || SelectingRecords || section == target) return;
        parents.Push((section, context, page));
        Navigate(target, row, 1);
    }

    private void Navigate(Section target, LocalRow? row, int requested)
    {
        ConfigureSection(target, row, requested);
        _ = Load(requested);
    }

    private void ConfigureSection(Section target, LocalRow? row, int requested)
    {
        EndSelection();
        if (target != Section.Sites) hosting = false;
        section = target;
        if (context != row)
        {
            ResetJournal();
            reminderName.Text = "";
            SetDefaultDueTime();
        }
        else if (row == null) name.Text = "";
        context = row;
        UpdateSharing();
        page = requested;
        hasNext = false;
        ClearRows();
        sensors.Visibility = target == Section.Sites && !hosting ? Visibility.Visible : Visibility.Collapsed;
        siteAgenda.Visibility = target == Section.Plants ? Visibility.Visible : Visibility.Collapsed;
        rootTabs.Visibility = row == null ? Visibility.Visible : Visibility.Collapsed;
        var plant = target is Section.Journal or Section.Cycle or Section.Reminders or Section.Files;
        plantTabs.Visibility = plant ? Visibility.Visible : Visibility.Collapsed;
        photosOnly.Visibility = target == Section.Files ? Visibility.Visible : Visibility.Collapsed;
        fileTools.Visibility = target is Section.Files or Section.Gallery ? Visibility.Visible : Visibility.Collapsed;
        importPhoto.Visibility = target is Section.Files or Section.Gallery || target == Section.Library && row == null
            ? Visibility.Visible : Visibility.Collapsed;
        if (target is not (Section.Files or Section.Library)) photosOnly.IsOn = false;
        if (target != Section.Library) photoSearch.Text = "";
        workspace.Visibility = !hosting && (plant || target is Section.Sites or Section.Plants or Section.Movements)
            ? Visibility.Visible : Visibility.Collapsed;
        workspaceTitle.Text = labels[target switch
        {
            Section.Movements => "stockByLocation",
            Section.Cycle => "stageActions",
            _ => "workspace"
        }];
        AutomationProperties.SetName(workspace, workspaceTitle.Text);
        ToolTipService.SetToolTip(workspace, workspaceTitle.Text);
        if (plant && target == Section.Journal) plantTabs.SelectedItem = plantTabs.Items[0];
        settings.Visibility = row == null ? Visibility.Visible : Visibility.Collapsed;
        imageTools.Visibility = about.Visibility = target == Section.Sites && !hosting ? Visibility.Visible : Visibility.Collapsed;
        back.Visibility = row == null ? Visibility.Collapsed : Visibility.Visible;
        list.IsItemClickEnabled = target is Section.Sites or Section.Strains or Section.Plants or Section.Inventory or Section.Journal;
        ConfigureDashboard(target, plant);
        inventoryTools.Visibility = addItem.Visibility = target == Section.Inventory ? Visibility.Visible : Visibility.Collapsed;
        displayedMovementCount = null;
        stockSummary.Visibility = Visibility.Collapsed;
        stockSummary.Content = null;
        hint.Visibility = target == Section.Movements ? Visibility.Collapsed : Visibility.Visible;
        ConfigureExplorer(target);
        heading.Text = target == Section.Strains ? labels["strains"] : row?.Name ?? row?.Strain ?? labels[target switch
        {
            Section.Inventory => "inventory", Section.Agenda => "agenda", Section.Library => "photoLibrary",
            Section.Explorer => "fileExplorer", _ => "title"
        }];
        if (plant) ShowPlantSummary(row!);
        if (target == Section.Movements) hint.Text = "";
        if (target == Section.Gallery) hint.Text = labels[GalleryLocation == null ? "strainPhotos" : row!.Operation!];
        if (target == Section.Library) hint.Text = labels[row == null ? "exportHint" : "choosePhoto"];
        ShowFields();
    }

    private void ResetJournal()
    {
        name.Text = "";
        careId = Guid.NewGuid().ToString();
        draftCare = "localNote";
        SetCareActions(["localNote"]);
        careKind.SelectedIndex = 0;
        ResetCareFields();
        ShowEntryFiles(EntryAttachments.Empty);
    }

    private void ShowEntryFiles(EntryAttachments selection)
    {
        entryFiles = selection;
        entryFileRows.Children.Clear();
        entryFileRows.Visibility = selection.Items.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        for (var i = 0; i < selection.Items.Count; i++)
        {
            var index = i;
            var item = selection.Items[i];
            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition());
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.Children.Add(new TextBlock
            {
                Text = item.Name, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center
            });
            var remove = new Button { Content = new SymbolIcon(Symbol.Cancel) };
            var label = labels["entryRemoveFile"] + " · " + item.Name;
            AutomationProperties.SetName(remove, label);
            ToolTipService.SetToolTip(remove, label);
            remove.Click += (_, _) =>
            {
                if (!closed && active == null && attach.IsEnabled && entryFiles == selection)
                    ShowEntryFiles(selection.Remove(index));
            };
            Grid.SetColumn(remove, 1);
            row.Children.Add(remove);
            entryFileRows.Children.Add(row);
        }
    }

    private async Task PickEntryFiles(FileOpenPicker picker)
    {
        if (!attach.IsEnabled) return;
        var draft = careId;
        var pending = entryFiles;
        bool Current() => !closed && section == Section.Journal && active == null && draft == careId && pending == entryFiles;
        attach.IsEnabled = false;
        try
        {
            var chosen = await picker.PickMultipleFilesAsync();
            if (!Current() || chosen == null || chosen.Count == 0) return;
            if (chosen.Count > EntryAttachments.MaxCount - pending.Items.Count)
            {
                Error("entryFilesLimit");
                return;
            }
            var paths = chosen.Select(file => file.Path).ToArray();
            var (selection, error) = await Task.Run(() => pending.Append(paths));
            if (!Current()) return;
            if (error != null) Error(error);
            else ShowEntryFiles(selection);
        }
        finally
        {
            if (!closed) attach.IsEnabled = true;
        }
    }

    private async void PickFile(object sender, RoutedEventArgs args) => await PickMedia();

    private async Task PickMedia(LocalRow? replacement = null)
    {
        if (active != null || closed) return;
        var document = section == Section.Explorer;
        if (replacement != null && !document) return;
        var destination = folderId;
        var source = section;
        var target = context;
        try
        {
            var picker = new FileOpenPicker();
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(this));
            foreach (var type in EntryAttachments.Extensions)
                if (type != ".pdf" || document || source == Section.Journal) picker.FileTypeFilter.Add(type);
            if (source == Section.Journal)
            {
                await PickEntryFiles(picker);
                return;
            }
            var file = await picker.PickSingleFileAsync();
            if (file == null || closed || section != source || context != target || (document && (destination != folderId ||
                ArchivedFiles || versionSource != null || moving != null || SelectingFiles))) return;
            if (string.IsNullOrEmpty(file.Path))
            {
                Error(document ? "invalidDocument" : "invalidMedia");
                return;
            }
            if (document)
            {
                var path = file.Path;
                if (replacement == null)
                    await Load(1, token => sites.ImportDocument(path, destination, token), notice: "fileImported");
                else
                    await Load(1, token => sites.ReplaceDocument(replacement.Id, path, destination, token), notice: "fileReplaced");
            }
            else
            {
                var location = GalleryLocation;
                var strain = section == Section.Gallery && location == null;
                var path = file.Path;
                await Load(1, token => sites.ImportPhoto(path, target?.Id, token, strain, location), notice: "photoImported");
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.Runtime.InteropServices.COMException)
        {
            if (!closed) Error("storageUnavailable");
        }
    }

    private StackPanel Display(LocalRow item)
    {
        var row = new StackPanel { Tag = item, Spacing = 6, Padding = new Thickness(0, 8, 0, 8) };
        if (section == Section.Inventory)
        {
            row.Padding = new Thickness(0, 6, 0, 6);
            row.Children.Add(InventoryItem(item));
        }
        else if (section is Section.Agenda or Section.Reminders or Section.Cycle)
            DisplayDetails(row, item);
        else if (section is Section.Explorer or Section.Files) DisplayFile(row, item);
        else ShowCard(row, item);
        return row;
    }

    private async Task Load(int requested, Func<CancellationToken, LocalResult>? write = null,
        bool existingReminder = false, string? notice = null, bool paging = false)
    {
        if (active != null || closed) return;
        if (!paging || section != Section.Plants) EndSelection();
        if (section == Section.Explorer && write == null) EndFileSelection();
        if (section == Section.Library && searchTimer.IsEnabled && write == null)
        {
            searchTimer.Stop();
            requested = 1;
        }
        selectRecords.IsEnabled = false;
        using var operation = new CancellationTokenSource();
        active = operation;
        SetBusy(true);
        status.Text = labels["busy"];
        try
        {
            if (write != null)
            {
                var added = await Task.Run(() => write(operation.Token));
                if (closed || Failed(added)) return;
                if (added.Data is [{ File: FileCopy file }])
                {
                    status.Text = "";
                    await FileExport.Save(file, WinRT.Interop.WindowNative.GetWindowHandle(this), status, labels);
                    return;
                }
                if (existingReminder || section is Section.Reminders or Section.Cycle) RefreshAlerts();
                if (section == Section.Explorer) ExplorerSaved(added, notice);
                else if (notice != null)
                {
                    if (section == Section.Library && context != null)
                    {
                        var source = parents.Pop();
                        ConfigureSection(source.Section, source.Context, requested);
                    }
                    else if (section == Section.Library)
                    {
                        photoSearch.Text = "";
                        searchTimer.Stop();
                    }
                }
                else if (!existingReminder) ClearAfterSave();
            }

            var contextId = context?.Id;
            var id = contextId ?? "";
            var range = LocalValues.DayRange(day.Date);
            var history = section == Section.Agenda && AgendaHistory;
            var period = section == Section.Agenda ? LocalValues.CalendarDays(calendarAnchor, ShowMonth) : default;
            var token = operation.Token;
            if (section is Section.Journal or Section.Cycle or Section.Reminders or Section.Files)
            {
                var plant = await Task.Run(() => sites.Plant(id, token));
                if (closed || Failed(plant)) return;
                context = plant.Data[0];
                ShowPlantSummary(context);
            }
            if (section is Section.Plants or Section.Strains or Section.Inventory or Section.Explorer) searchTimer.Stop();
            var terms = (section switch
            {
                Section.Inventory => inventorySearch, Section.Strains => strainSearch, Section.Library => photoSearch, Section.Explorer => folderSearch,
                _ => plantSearch
            }).Text.Trim();
            var directory = folderId;
            var documentId = versionSource?.Id;
            var foldersOnly = moving != null;
            var archived = ArchivedFiles;
            var format = foldersOnly ? "" : SelectedFileFormat;
            var fileOrder = foldersOnly ? "newest" : SelectedFileSort;
            if (section == Section.Explorer)
            {
                if (folderQuery != terms) requested = 1;
                folderQuery = terms;
            }
            var strainLibrary = PickingStrainPhoto;
            var location = GalleryLocation;
            var filter = filters[selectedFilter].Value;
            var order = orders[Math.Max(0, plantOrder.SelectedIndex)].Value;
            var strainSort = strainOrders[Math.Max(0, strainOrder.SelectedIndex)].Value;
            var strainId = strainScope?.Id;
            var plantLocation = galleryDetail?.Location;
            var grouped = section == Section.Plants && groupLocations.IsChecked == true && plantLocation == null;
            var gallery = photosOnly.IsOn;
            var lowOnly = lowStock.IsChecked == true;
            LocalResult Read(int number) => section switch
            {
                Section.Sites => sites.List(number, token),
                Section.Strains => sites.Strains(number, terms, token, includeCovers: true, sort: strainSort),
                Section.Plants => sites.Plants(id, number, token, terms, filter, order, grouped,
                    gallery: grouped, location: plantLocation, includeCovers: true, strainId: strainId),
                Section.Journal => sites.Entries(id, number, token),
                Section.Files => sites.PlantFiles(id, number, token, gallery),
                Section.Gallery when location != null => sites.LocationPhotos(location, id, number, token),
                Section.Gallery => sites.StrainPhotos(id, number, token),
                Section.Library => sites.PhotoLibrary(number, terms, contextId, token, strainLibrary, location),
                Section.Explorer when documentId != null => sites.DocumentVersions(documentId, number, token),
                Section.Explorer => sites.BrowseFolder(directory, number, terms, foldersOnly, token, archived, format, fileOrder),
                Section.Cycle => sites.Stages(id, number, token),
                Section.Reminders => sites.Reminders(id, number, token),
                Section.Agenda => sites.Agenda(range.From, range.Until, number, token, period.Starts, history, contextId),
                Section.Inventory => sites.Items(number, token, terms, lowOnly),
                _ => throw new InvalidOperationException()
            };
            LocalResult result;
            if (section == Section.Movements)
            {
                var previousCount = displayedMovementCount;
                (requested, result) = await Task.Run(() => sites.StockHistory(id, requested, previousCount, token));
            }
            else result = await Task.Run(() => Read(requested));
            bool Superseded() => closed || (section == Section.Library && searchTimer.IsEnabled);
            if (Superseded() || Failed(result)) return;
            if ((existingReminder || section is Section.Plants or Section.Strains or Section.Explorer or Section.Inventory
                or Section.Library or Section.Gallery or Section.Files or Section.Journal) &&
                result.Data.Length == 0 && requested > 1)
            {
                requested--;
                result = await Task.Run(() => Read(requested));
                if (Superseded() || Failed(result)) return;
            }
            if (section == Section.Agenda)
            {
                if (!history && reminderClock.ReadFailed && !alertTimer.IsEnabled) RefreshAlerts();
                if (result.DayCounts?.Length != period.Starts.Length - 1)
                {
                    Error("storageUnavailable");
                    return;
                }
                ShowCalendar(period.First, result.DayCounts, history);
            }
            if (section == Section.Explorer) ShowFolder(result.FolderPath ?? []);
            var pageChanged = requested != page;
            page = requested;
            hasNext = result.HasNext;
            if (section is Section.Plants or Section.Cycle) SetStageOptions(result.StageOptions);
            if (section == Section.Plants && result.PlantCounts is { } counts) ShowCounts(counts);
            if (section == Section.Journal) LoadCareItems(result);
            if (section == Section.Strains) strainTotal.Text = $"{labels["strains"]} · {result.StrainCount:N0}";
            ClearRows();
            if (section == Section.Cycle) UpdateHarvestWeight();
            if (section == Section.Movements) DisplayStockHistory(result.StockSnapshot!, result.Panel!.Rows);
            else if (ShowingPhotos && result.Data.Length > 0) DisplayPhotos(result.Data);
            else if (grouped && result.Data.Length > 0) ShowLocationGroups(result.Data);
            else if (section == Section.Journal)
            {
                foreach (var line in LocalValues.JournalLines(result.Data, labels))
                    list.Items.Add(RecordCards.Journal(line, line.Entry.DocumentId == null ? null : JournalPhoto(line.Entry.PhotoPath)));
            }
            else foreach (var item in result.Data) list.Items.Add(Display(item));
            if (SelectingRecords && section == Section.Plants) RestorePlantSelection();
            if (pageChanged && list.Items.Count != 0)
                list.ScrollIntoView(list.Items[0], ShowingPhotos ? ScrollIntoViewAlignment.Leading : ScrollIntoViewAlignment.Default);
            if (list.Items.Count == 0 && section is Section.Inventory or Section.Movements or Section.Explorer
                or Section.Library or Section.Gallery or Section.Files or Section.Journal)
            {
                var filtered = section == Section.Inventory && (terms.Length > 0 || lowOnly);
                var icon = section switch
                {
                    Section.Journal => Symbol.Read, Section.Movements => Symbol.Clock, Section.Explorer => Symbol.Folder,
                    Section.Files when !ShowingPhotos => Symbol.Document,
                    Section.Files or Section.Gallery or Section.Library => Symbol.Pictures, _ => Symbol.Shop
                };
                list.Items.Add(RecordCards.Empty(labels[filtered ? "emptyWorkspace" : EmptyKey()], icon));
            }
            status.Text = notice != null ? labels[notice] : list.Items.Count == 0 ? labels[EmptyKey()] : "";
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or
            DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            if (!closed) Error("storageUnavailable");
        }
        finally
        {
            active = null;
            if (!closed) SetBusy(false);
        }
    }

    private void SetBusy(bool busy)
    {
        var enabled = !busy;
        var searchingPhotos = section == Section.Library && searchTimer.IsEnabled;
        imageTools.IsEnabled = about.IsEnabled = workspace.IsEnabled = sensors.IsEnabled = share.IsEnabled = settings.IsEnabled = enabled;
        list.IsEnabled = back.IsEnabled = editor.IsEnabled = importPhoto.IsEnabled = choosePhoto.IsEnabled = enabled;
        rootTabs.IsEnabled = plantTabs.IsEnabled = photosOnly.IsEnabled = refresh.IsEnabled = enabled;
        previous.IsEnabled = enabled && page > 1;
        next.IsEnabled = enabled && hasNext;
        pageNumber.Text = page.ToString("N0");
        navigation.Visibility = !searchingPhotos && (page > 1 || hasNext) ? Visibility.Visible : Visibility.Collapsed;
        foreach (ToggleButton tile in filterBar.Children) tile.IsEnabled = enabled;
        plantOrder.IsEnabled = resetFilters.IsEnabled = strainLink.IsEnabled = strainOrder.IsEnabled = enabled;
        allStrains.IsEnabled = enabled && !SelectingRecords;
        foreach (Control control in inventoryActions.Children) control.IsEnabled = enabled;
        stockSummary.IsEnabled = addItem.IsEnabled = enabled;
        UpdateGalleryControls(enabled);
        managePlant.IsEnabled = openStrain.IsEnabled = siteAgenda.IsEnabled = enabled && !SelectingRecords;
        batchActions.IsEnabled = enabled;
        selectRecords.IsEnabled = enabled && (SelectingRecords ||
            (section is Section.Plants or Section.Strains && list.Items.Count != 0 && !searchTimer.IsEnabled));
        // Keep the search and calendar controls stationary while the list refreshes.
        if (section == Section.Explorer) EnableExplorer(enabled);
        var refreshing = busy && section is Section.Plants or Section.Strains or Section.Agenda or Section.Library or Section.Explorer or Section.Inventory;
        busyRing.IsActive = refreshing || searchingPhotos;
        action.Visibility = (busy ? !refreshing : section != Section.Agenda && editor.Visibility == Visibility.Visible)
            ? Visibility.Visible : Visibility.Collapsed;
        action.Content = labels[busy ? "cancel" : ActionKey()];
        status.Visibility = !refreshing && !searchingPhotos && (busy || status.Text.Length > 0) ? Visibility.Visible : Visibility.Collapsed;
    }

    private bool Failed(LocalResult result)
    {
        if (result.Error == null && result.Status is >= 200 and < 300) return false;
        status.Text = labels.GetValueOrDefault(result.Error ?? "storageUnavailable", labels["storageUnavailable"]);
        return true;
    }
}
