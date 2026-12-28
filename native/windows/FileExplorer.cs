using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private sealed record MoveSource(LocalRow? Item, string? Folder, int Page, string Search, string[] Ids);
    private static readonly (string Value, string Key)[] fileOrders =
        [("newest", "sortNewest"), ("oldest", "sortOldest"), ("name", "sortName"), ("size", "sortLargest")];
    private static readonly (string Value, string Key)[] fileFormats =
        [("", "fileAllFormats"), ("image", "fileImages"), ("pdf", "filePdf")];
    private readonly ComboBox fileFilter = new(), fileSort = new(), fileFormat = new();
    private readonly Button clearFileFilters = new();
    private string SelectedFileSort => fileOrders[Math.Max(0, fileSort.SelectedIndex)].Value;
    private string SelectedFileFormat => fileFormats[Math.Max(0, fileFormat.SelectedIndex)].Value;
    private readonly Button selectFiles = new();
    private readonly TextBlock fileCount = new()
    {
        VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis
    };
    private readonly CommandBar fileBatch = new()
    {
        Visibility = Visibility.Collapsed, DefaultLabelPosition = CommandBarDefaultLabelPosition.Right,
        IsDynamicOverflowEnabled = true, HorizontalContentAlignment = HorizontalAlignment.Stretch
    };
    private readonly AppBarButton selectFilePage = new() { Icon = new SymbolIcon(Symbol.SelectAll) };
    private readonly AppBarButton moveFiles = new() { Icon = new SymbolIcon(Symbol.Forward) };
    private readonly AppBarButton archiveFiles = new();
    private readonly Dictionary<string, CheckBox> fileChoices = [];
    private readonly List<FrameworkElement> fileDetails = [];
    private bool ArchivedFiles => fileFilter.SelectedIndex == 1;
    private bool SelectingFiles => fileBatch.Visibility == Visibility.Visible;
    private string folderQuery = "";
    private readonly StackPanel explorerPanel = new() { Spacing = 12 };
    private readonly TextBox folderSearch = new() { MaxLength = 240 };
    private readonly Grid fileFilters = new();
    private readonly Grid fileCriteria = new() { ColumnSpacing = 12, RowSpacing = 12 };
    private LocalRow? versionSource;
    private int versionReturnPage;
    private readonly Button folderUp = new(), newFolder = new(), importFile = new();
    private readonly Button moveHere = new(), cancelMove = new();
    private readonly Grid moveActions;
    private readonly BreadcrumbBar folderTrail = new() { VerticalAlignment = VerticalAlignment.Center };
    private string? folderId;
    private LocalRow[] folderPath = [];
    private MoveSource? moving;
    private bool folderLoaded;

    private void ResetExplorerFilters()
    {
        resettingFilters = true;
        fileFilter.SelectedIndex = fileSort.SelectedIndex = fileFormat.SelectedIndex = 0;
        folderQuery = folderSearch.Text = "";
        searchTimer.Stop();
        resettingFilters = false;
    }

    private void ConfigureFileFilters()
    {
        BindSearch(folderSearch, Section.Explorer, "searchFolder");
        fileCriteria.Children.Add(folderSearch);
        void Choice(ComboBox selector, string label, IEnumerable<string> keys)
        {
            selector.MinWidth = 0;
            selector.HorizontalAlignment = HorizontalAlignment.Stretch;
            selector.ItemsSource = keys.Select(key => labels[key]).ToArray();
            selector.SelectedIndex = 0;
            AutomationProperties.SetName(selector, labels[label]);
            selector.SelectionChanged += async (_, _) =>
            {
                if (!resettingFilters && active == null && section == Section.Explorer && moving == null && versionSource == null)
                    await OpenFolder(folderId, search: folderSearch.Text);
            };
            fileCriteria.Children.Add(selector);
        }
        Choice(fileSort, "catalogSort", fileOrders.Select(order => order.Key));
        Choice(fileFilter, "fileExplorer", ["activeFiles", "archivedFiles"]);
        Choice(fileFormat, "fileFormat", fileFormats.Select(format => format.Key));
        IconButton(clearFileFilters, "clearFilters", Symbol.Clear);
        clearFileFilters.Click += async (_, _) =>
        {
            ResetExplorerFilters();
            await OpenFolder(folderId);
        };
        clearFileFilters.Margin = new Thickness(12, 0, 0, 0);
        clearFileFilters.VerticalAlignment = VerticalAlignment.Bottom;
        fileFilters.ColumnDefinitions.Add(new ColumnDefinition());
        fileFilters.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(clearFileFilters, 1);
        fileFilters.Children.Add(fileCriteria);
        fileFilters.Children.Add(clearFileFilters);
        fileCriteria.SizeChanged += (_, e) => ArrangeFileFilters(e.NewSize.Width);
        ArrangeFileFilters(0);
    }

    private void ArrangeFileFilters(double width)
    {
        var columns = moving != null || width >= 760 ? 4 : width >= 312 ? 2 : 1;
        ArrangeColumns(fileCriteria, columns);
        Grid.SetColumnSpan(folderSearch, moving == null ? 1 : columns);
    }

    private StackPanel Explorer()
    {
        ConfigureFileFilters();
        IconButton(selectFiles, "selectFiles", Symbol.SelectAll);
        selectFiles.Click += (_, _) =>
        {
            if (SelectingFiles) EndFileSelection();
            else StartFileSelection([]);
        };
        fileBatch.Content = fileCount;
        selectFilePage.Label = labels["selectPage"];
        selectFilePage.Click += (_, _) =>
        {
            foreach (var choice in fileChoices.Values) choice.IsChecked = true;
            CountFiles();
        };
        moveFiles.Label = labels["moveFile"];
        moveFiles.Click += async (_, _) => await StartMove(null);
        archiveFiles.Click += async (_, _) => await ConfirmArchive();
        fileBatch.PrimaryCommands.Add(selectFilePage);
        fileBatch.PrimaryCommands.Add(moveFiles);
        fileBatch.PrimaryCommands.Add(archiveFiles);
        localView.KeyDown += (_, args) =>
        {
            if (args.Key != Windows.System.VirtualKey.Escape || !SelectingFiles || active != null) return;
            EndFileSelection();
            selectFiles.Focus(FocusState.Keyboard);
            args.Handled = true;
        };
        IconButton(folderUp, "back", Symbol.Up);
        IconButton(newFolder, "newFolder", Symbol.Add);
        IconButton(importFile, "importFile", Symbol.Import);
        folderTrail.ItemClicked += async (_, args) =>
        {
            // Path components can have identical names. Resolve the clicked index to its stored ID.
            if (versionSource != null || args.Index < 0 || args.Index >= folderPath.Length) return;
            await OpenFolder(args.Index == 0 ? null : folderPath[args.Index - 1].Id);
        };
        folderUp.Click += async (_, _) =>
        {
            if (versionSource != null) await OpenFolder(folderId, versionReturnPage, folderSearch.Text);
            else await OpenFolder(folderPath.LastOrDefault()?.ParentId);
        };
        newFolder.Click += async (_, _) => await EditFolder(null);
        importFile.Click += PickFile;
        var tools = new Grid { ColumnSpacing = 8 };
        foreach (var child in new FrameworkElement[] { folderUp, folderTrail, selectFiles, newFolder, importFile })
        {
            Grid.SetColumn(child, tools.ColumnDefinitions.Count);
            tools.ColumnDefinitions.Add(new ColumnDefinition
            {
                Width = child == folderTrail ? new GridLength(1, GridUnitType.Star) : GridLength.Auto
            });
            tools.Children.Add(child);
        }
        moveHere.Content = labels["moveHere"];
        moveHere.Click += async (_, _) =>
        {
            if (moving is not { } source || active != null) return;
            var target = folderId;
            var item = source.Item;
            var archived = ArchivedFiles;
            if (item == null)
                await Load(1, token => sites.MoveDocuments(source.Ids, source.Folder, target, archived, token), notice: "filesMoved");
            else
                await Load(1, token => item.Operation == "folder"
                    ? sites.SaveFolder(item.Name!, target, item, token)
                    : sites.MoveDocuments([item.Id], source.Folder, target, archived, token), notice: "fileMoved");
        };
        cancelMove.Content = labels["cancel"];
        cancelMove.Click += async (_, _) =>
        {
            if (moving is not { } source || active != null) return;
            moving = null;
            await OpenFolder(source.Folder, source.Page, source.Search);
            if (source.Item == null && folderLoaded && !closed) StartFileSelection(source.Ids);
        };
        explorerPanel.Children.Add(tools);
        explorerPanel.Children.Add(fileFilters);
        explorerPanel.Children.Add(fileBatch);
        explorerPanel.Children.Add(moveActions);
        return explorerPanel;
    }

    private string[] SelectedFileIds() => fileChoices.Where(pair => pair.Value.IsChecked == true)
        .Select(pair => pair.Key).ToArray();

    private string SelectionLabel(int count) => $"{count:N0} · {labels["selectedFiles"]}";

    private void CountFiles()
    {
        var count = fileChoices.Values.Count(choice => choice.IsChecked == true);
        fileCount.Text = SelectionLabel(count);
        AutomationProperties.SetName(fileBatch, fileCount.Text);
        selectFilePage.IsEnabled = count < fileChoices.Count;
        moveFiles.IsEnabled = archiveFiles.IsEnabled = count > 0;
    }

    private void StartFileSelection(string[] ids)
    {
        if (fileChoices.Count == 0 || !folderLoaded || active != null || searchTimer.IsEnabled) return;
        fileBatch.Visibility = Visibility.Visible;
        IconButton(selectFiles, "cancelSelection", Symbol.Cancel);
        archiveFiles.Label = labels[ArchivedFiles ? "restoreFiles" : "archiveFiles"];
        archiveFiles.Icon = new SymbolIcon(ArchivedFiles ? Symbol.Undo : Symbol.Folder);
        foreach (var (id, choice) in fileChoices)
        {
            choice.IsChecked = ids.Contains(id);
            choice.Visibility = Visibility.Visible;
        }
        foreach (var element in fileDetails) element.Visibility = Visibility.Collapsed;
        CountFiles();
        EnableExplorer(true);
    }

    private void EndFileSelection()
    {
        if (!SelectingFiles) return;
        fileBatch.Visibility = Visibility.Collapsed;
        IconButton(selectFiles, "selectFiles", Symbol.SelectAll);
        foreach (var choice in fileChoices.Values)
        {
            choice.Visibility = Visibility.Collapsed;
            choice.IsChecked = false;
        }
        foreach (var element in fileDetails) element.Visibility = Visibility.Visible;
        EnableExplorer(active == null);
    }

    private Task StartMove(LocalRow? item)
    {
        moving = new MoveSource(item, folderId, page, folderSearch.Text, SelectedFileIds());
        return OpenFolder(folderId);
    }

    private async Task ConfirmArchive()
    {
        var ids = SelectedFileIds();
        if (ids.Length == 0 || active != null || closed) return;
        var folder = folderId;
        var restore = ArchivedFiles;
        var key = restore ? "restoreFiles" : "archiveFiles";
        var message = labels[restore ? "confirmRestoreFiles" : "confirmArchiveFiles"];
        if (await ConfirmAction(key, message, SelectionLabel(ids.Length)))
            await Load(1, token => sites.SetDocumentsArchived(ids, folder, !restore, token),
                notice: restore ? "filesRestored" : "filesArchived");
    }

    private void ResetFileRows()
    {
        EndFileSelection();
        fileChoices.Clear();
        fileDetails.Clear();
    }

    private void ConfigureExplorer(Section target)
    {
        ResetFileRows();
        explorerPanel.Visibility = target == Section.Explorer ? Visibility.Visible : Visibility.Collapsed;
        moving = null;
        versionSource = null;
        IconButton(folderUp, "back", Symbol.Up);
        folderId = null;
        folderPath = [];
        folderLoaded = false;
        ResetExplorerFilters();
        if (target == Section.Explorer) hint.Text = labels["exportHint"];
    }

    private void EnableExplorer(bool enabled)
    {
        var history = versionSource != null;
        fileFilters.Visibility = history ? Visibility.Collapsed : Visibility.Visible;
        folderTrail.IsEnabled = enabled;
        folderUp.IsEnabled = enabled && (history || folderId != null);
        newFolder.IsEnabled = importFile.IsEnabled = enabled && folderLoaded;
        newFolder.Visibility = history || SelectingFiles ? Visibility.Collapsed : Visibility.Visible;
        importFile.Visibility = !history && moving == null && !ArchivedFiles && !SelectingFiles ? Visibility.Visible : Visibility.Collapsed;
        fileFilter.Visibility = fileSort.Visibility = fileFormat.Visibility = clearFileFilters.Visibility =
            selectFiles.Visibility = !history && moving == null ? Visibility.Visible : Visibility.Collapsed;
        ArrangeFileFilters(fileCriteria.ActualWidth);
        fileBatch.IsEnabled = fileFilter.IsEnabled = fileFormat.IsEnabled = fileSort.IsEnabled =
            clearFileFilters.IsEnabled = enabled;
        selectFiles.IsEnabled = enabled && folderLoaded && fileChoices.Count > 0 && !searchTimer.IsEnabled;
        moveActions.Visibility = moving == null ? Visibility.Collapsed : Visibility.Visible;
        moveHere.IsEnabled = enabled && folderLoaded && moving is { } source && source.Folder != folderId &&
            (source.Item is not { Operation: "folder" } item || !folderPath.Any(row => row.Id == item.Id));
        cancelMove.IsEnabled = enabled;
    }

    private async Task OpenFolder(string? id, int number = 1, string search = "", string? notice = null,
        LocalRow? versions = null)
    {
        if (active != null || closed) return;
        if (versions != null) versionReturnPage = page;
        versionSource = versions;
        IconButton(folderUp, "back", versions == null ? Symbol.Up : Symbol.Back);
        ResetFileRows();
        folderId = id;
        folderLoaded = false;
        folderPath = [];
        folderTrail.ItemsSource = Array.Empty<string>();
        folderQuery = search.Trim();
        folderSearch.Text = search;
        searchTimer.Stop();
        ClearRows();
        page = number;
        hasNext = false;
        await Load(number, notice: notice);
        if (!closed && section == Section.Explorer)
        {
            if (versions == null) folderSearch.Focus(FocusState.Programmatic);
            else folderUp.Focus(FocusState.Programmatic);
        }
    }

    private void ExplorerSaved(LocalResult saved, string? notice)
    {
        // Keep the new document visible when importing a PDF in an image-only view or vice versa.
        if (notice is "fileImported" or "fileReplaced" &&
            saved.Data is [{ MimeType: string mime }] && SelectedFileFormat != "" &&
            SelectedFileFormat != (mime == "application/pdf" ? "pdf" : "image"))
            fileFormat.SelectedIndex = 0;
        ResetFileRows();
        moving = null;
        folderQuery = folderSearch.Text = "";
        searchTimer.Stop();
        ClearRows();
        folderLoaded = false;
    }

    private void ShowFolder(LocalRow[] path)
    {
        ResetFileRows();
        folderLoaded = true;
        folderPath = path;
        string[] names = versionSource == null
            ? path.Select(item => item.Name ?? "").Prepend(labels["rootFolder"]).ToArray()
            : [$"{labels["fileVersions"]} · {versionSource.Title ?? versionSource.Name}"];
        folderTrail.ItemsSource = names;
        var trail = string.Join("  ›  ", names);
        ToolTipService.SetToolTip(folderTrail, trail);
        AutomationProperties.SetName(folderTrail, trail);
        hint.Text = moving == null ? labels["exportHint"] :
            $"{labels["movingTo"]} · {moving.Item?.Name ?? SelectionLabel(moving.Ids.Length)}";
    }

    private async Task EditFolder(LocalRow? current)
    {
        if (active != null || closed) return;
        var field = new TextBox { Header = labels["folderName"], Text = current?.Name ?? "", MaxLength = 120 };
        field.Loaded += (_, _) => { field.Focus(FocusState.Programmatic); field.SelectAll(); };
        var parent = folderId;
        string? destination = parent;
        async Task<LocalResult> Save()
        {
            var title = field.Text;
            var result = await Task.Run(() => sites.SaveFolder(title, parent, current, CancellationToken.None));
            if (result.Error != null) return result;
            if (result.Status is < 200 or >= 300 || result.Data is not [var saved])
                return new LocalResult(500, [], "storageUnavailable", false);
            if (moving != null && current == null) destination = saved.Id;
            return result;
        }
        if (await SaveDialog(current == null ? "newFolder" : "renameFolder", field, Save))
            await OpenFolder(destination, notice: current == null ? "folderCreated" : "folderUpdated");
    }

    private async Task ConfirmDelete(LocalRow item)
    {
        if (await ConfirmAction("deleteFolder", labels["confirmDeleteFolder"], item.Name))
            await Load(1, token => sites.DeleteFolder(item, token), notice: "folderDeleted");
    }

    private async Task EditFileInfo(LocalRow item)
    {
        if (closed || active != null || SelectingFiles || moving != null || versionSource != null) return;
        var folder = folderId;
        var archived = ArchivedFiles;
        var title = new TextBox
        {
            Header = labels["fileTitle"], MaxLength = 320, Text = item.Title ?? item.Name ?? ""
        };
        title.Loaded += (_, _) => { title.Focus(FocusState.Programmatic); title.SelectAll(); };
        var description = new TextBox
        {
            Header = labels["fileDescription"], AcceptsReturn = true, TextWrapping = TextWrapping.Wrap,
            MaxLength = 4000, Height = 140, Text = item.Description ?? ""
        };
        var fields = new StackPanel
        {
            Spacing = 12,
            Children =
            {
                new TextBlock { Text = item.Name, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true },
                title, description
            }
        };
        async Task<LocalResult> Save()
        {
            var name = title.Text.Trim();
            // The input counts UTF-16 units. The shared engine validates Unicode code points.
            if (name.Length == 0 || name.EnumerateRunes().Count() > 160)
                return new LocalResult(422, [], "fileTitleInvalid", false);
            var text = description.Text.ReplaceLineEndings("\n").Trim();
            if (text.EnumerateRunes().Count() > 2000)
                return new LocalResult(422, [], "fileDescriptionInvalid", false);
            var result = await Task.Run(() => sites.UpdateDocumentInfo(item, name, text.Length == 0 ? null : text,
                folder, archived, CancellationToken.None));
            if (result.Error != null) return result;
            return result.Status == 200 && result.Data is [var saved] && saved.Id == item.Id
                ? result : new LocalResult(500, [], "storageUnavailable", false);
        }
        if (await SaveDialog("editFileInfo", fields, Save)) await Load(page, notice: "fileInfoSaved");
    }

    private static string? FileLabel(LocalRow item) =>
        item.Title == null || item.Title == item.Name ? item.Name : $"{item.Title} · {item.Name}";

    private async Task ConfirmFileDelete(LocalRow item)
    {
        var folder = folderId;
        if (ArchivedFiles && await ConfirmAction("deleteFile", labels["confirmDeleteFile"], FileLabel(item)))
            await Load(1, token => sites.DeleteDocument(item.Id, folder, token), notice: "fileDeleted");
    }

    private MenuFlyout FileMenu(LocalRow item)
    {
        var menu = new MenuFlyout();
        void Add(string key, Symbol icon, Func<Task> command)
        {
            var option = new MenuFlyoutItem { Text = labels[key], Icon = new SymbolIcon(icon) };
            option.Click += async (_, _) => await command();
            menu.Items.Add(option);
        }
        if (item.Operation == "folder")
        {
            Add("renameFolder", Symbol.Edit, () => EditFolder(item));
            Add("moveFile", Symbol.Forward, () => StartMove(item));
            menu.Items.Add(new MenuFlyoutSeparator());
            Add("deleteFolder", Symbol.Delete, () => ConfirmDelete(item));
            return menu;
        }
        Add("editFileInfo", Symbol.Edit, () => EditFileInfo(item));
        Add("fileVersions", Symbol.Clock, () => OpenFolder(folderId, search: folderSearch.Text, versions: item));
        Add("export", Symbol.Save, () => Load(page, token => sites.ExportDocument(item.Id, token)));
        Add("moveFile", Symbol.Forward, () => StartMove(item));
        if (ArchivedFiles)
        {
            menu.Items.Add(new MenuFlyoutSeparator());
            Add("deleteFile", Symbol.Delete, () => ConfirmFileDelete(item));
        }
        else Add("replaceFile", Symbol.Import, () => PickMedia(item));
        return menu;
    }

    private static TextBlock FileText(string text, bool title = false)
    {
        var line = new TextBlock
        {
            Text = text, FontSize = title ? 14 : 12, Opacity = title ? 1 : 0.8,
            MaxLines = title ? 2 : 1, TextWrapping = title ? TextWrapping.Wrap : TextWrapping.NoWrap,
            TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center
        };
        if (title) line.FontWeight = FontWeights.SemiBold;
        ToolTipService.SetToolTip(line, text);
        return line;
    }

    private FrameworkElement FileThumbnail(LocalRow item)
    {
        var pdf = item.MimeType == "application/pdf";
        var icon = new SymbolIcon(pdf ? Symbol.Document : Symbol.Pictures);
        var tile = new Grid { Width = 56, Height = 56, CornerRadius = new CornerRadius(8), Children = { icon } };
        if (pdf || item.Path == null) return tile;
        async void LoadPreview(object sender, RoutedEventArgs args)
        {
            tile.Loaded -= LoadPreview;
            var preview = await ImageToolsPanel.Preview(item.Path, maximum: 128);
            if (closed || preview == null) return;
            tile.Children.Clear();
            tile.Children.Add(new Image { Source = preview, Stretch = Stretch.UniformToFill });
        }
        tile.Loaded += LoadPreview;
        return tile;
    }

    private async Task OpenFilePreview(LocalRow item)
    {
        if (closed || active != null || SelectingFiles || moving != null ||
            section is not (Section.Explorer or Section.Files)) return;
        var origin = section == Section.Files ? "filesTab" : "fileExplorer";
        var file = new WorkspaceRow("", FileLabel(item) ?? labels["untitledFile"], item.MimeType ?? "",
            item.CreatedAt, "", "entryFile", item.Id, false);
        await ShowDialog(new WorkspaceDialog(this, sites, labels, origin, item.Id, file: file));
    }

    private StackPanel DocumentCaption(LocalRow item)
    {
        var caption = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        if (versionSource != null)
        {
            var current = versionSource.Id == item.Id ? " · " + labels["currentVersion"] : "";
            caption.Children.Add(FileText($"{labels["fileVersion"]} {item.Version:N0}{current}", title: true));
            caption.Children.Add(FileText(item.Name ?? ""));
        }
        else
        {
            caption.Children.Add(FileText(item.Title ?? item.Name ?? labels["untitledFile"], title: true));
            if (item.Title != null && item.Title != item.Name) caption.Children.Add(FileText(item.Name ?? ""));
            if (!string.IsNullOrWhiteSpace(item.Description)) caption.Children.Add(FileText(item.Description));
        }
        var format = item.MimeType switch
        {
            "application/pdf" => labels["filePdf"], "image/png" => "PNG", "image/jpeg" => "JPEG",
            "image/webp" => "WebP", _ => labels["untitledFile"]
        };
        var date = DateTimeOffset.FromUnixTimeMilliseconds(item.CreatedAt).LocalDateTime;
        var size = LocalValues.FileSize(item.ByteCount, labels);
        caption.Children.Add(new TextBlock
        {
            Text = $"{format} · {size} · {date:g}", FontSize = 12, Opacity = 0.85, TextWrapping = TextWrapping.Wrap
        });
        return caption;
    }

    private void DisplayFile(StackPanel row, LocalRow item)
    {
        var folder = item.Operation == "folder";
        var manage = section == Section.Explorer && versionSource == null;
        var label = FileLabel(item) ?? labels["untitledFile"];
        var line = new Grid { ColumnSpacing = 12 };
        void Add(FrameworkElement child, bool stretch = false)
        {
            Grid.SetColumn(child, line.ColumnDefinitions.Count);
            line.ColumnDefinitions.Add(new ColumnDefinition
            {
                Width = stretch ? new GridLength(1, GridUnitType.Star) : GridLength.Auto
            });
            line.Children.Add(child);
        }
        row.Padding = new Thickness(0, 6, 0, 6);
        if (folder)
        {
            var content = new Grid { ColumnSpacing = 12 };
            content.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            content.ColumnDefinitions.Add(new ColumnDefinition());
            content.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var name = FileText(label, title: true);
            var arrow = new FontIcon { Glyph = "\uE76C", FontSize = 14, Opacity = 0.75 };
            Grid.SetColumn(name, 1);
            Grid.SetColumn(arrow, 2);
            content.Children.Add(new SymbolIcon(Symbol.Folder));
            content.Children.Add(name);
            content.Children.Add(arrow);
            var open = new Button
            {
                Content = content, HorizontalAlignment = HorizontalAlignment.Stretch, Padding = new Thickness(12),
                HorizontalContentAlignment = HorizontalAlignment.Stretch, IsEnabled = item.Id != moving?.Item?.Id
            };
            AutomationProperties.SetName(open, labels["chooseFolder"] + " · " + item.Name);
            open.Click += async (_, _) => await OpenFolder(item.Id);
            Add(open, stretch: true);
            row.Children.Add(line);
        }
        else
        {
            var preview = new Button { Content = FileThumbnail(item), Padding = new Thickness(0), CornerRadius = new CornerRadius(8) };
            var action = labels["filePreview"] + " · " + label;
            AutomationProperties.SetName(preview, action);
            ToolTipService.SetToolTip(preview, action);
            preview.Click += async (_, _) => await OpenFilePreview(item);
            var leading = new Grid { Children = { preview } };
            if (manage)
            {
                var choice = new CheckBox { Visibility = Visibility.Collapsed, MinWidth = 0 };
                AutomationProperties.SetName(choice, label);
                choice.Click += (_, _) => CountFiles();
                fileChoices.Add(item.Id, choice);
                leading.Children.Add(choice);
                fileDetails.Add(preview);
            }
            Add(leading);
            var caption = DocumentCaption(item);
            caption.Tapped += async (_, args) =>
            {
                args.Handled = true;
                if (SelectingFiles && fileChoices.TryGetValue(item.Id, out var choice))
                {
                    choice.IsChecked = choice.IsChecked != true;
                    CountFiles();
                }
                else await OpenFilePreview(item);
            };
            Add(caption, stretch: true);
            row.Children.Add(RecordCards.Frame(line));
        }
        if (moving != null) return;
        var button = new Button();
        var key = folder ? "folderActions" : manage ? "fileActions" : "export";
        IconButton(button, key, manage ? Symbol.More : Symbol.Save);
        AutomationProperties.SetName(button, labels[key] + " · " + label);
        if (!manage)
            button.Click += async (_, _) => await Load(page, token => sites.ExportDocument(item.Id, token));
        else
        {
            button.Click += (_, _) => FileMenu(item).ShowAt(button);
            fileDetails.Add(button);
        }
        Add(button);
    }
}
