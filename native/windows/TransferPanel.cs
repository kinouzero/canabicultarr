using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private string fileSearch = "";

    private Task Transfer(object media, byte[]? photo = null) => Refresh(null, media: media, photo: photo);

    private void PlantUpload(PlantImports choices, PlantTransfer? plan)
    {
        Heading("copyNewPlant");
        Text(labels["plantUploadInfo"]);
        if (choices.Truncated) Text(labels["plantUploadLimit"]);
        var source = ImportPicker("plantSource", choices.Plants, plan?.Id);
        var location = ImportPicker("plantDestination", choices.Locations, plan?.LocationId);
        var strain = ImportPicker("plantStrain", choices.Strains, plan?.StrainId);
        bool Ready() => source.SelectedIndex >= 0 && location.SelectedIndex >= 0 && strain.SelectedIndex >= 0;
        var preview = Action("plantUploadPreview", () => Transfer(new
        {
            kind = "copyNewPlant", id = choices.Plants[source.SelectedIndex].Id,
            locationId = choices.Locations[location.SelectedIndex].Id, strainId = choices.Strains[strain.SelectedIndex].Id
        }));
        preview.IsEnabled = Ready();
        foreach (var picker in new[] { source, location, strain })
            picker.SelectionChanged += (_, _) => preview.IsEnabled = Ready();
        if (plan != null && Ready())
            PlantReport(source, plan, () => Ready() && choices.Plants[source.SelectedIndex].Id == plan.Id &&
                choices.Locations[location.SelectedIndex].Id == plan.LocationId &&
                choices.Strains[strain.SelectedIndex].Id == plan.StrainId, location, strain);
    }

    private void PlantReport(ComboBox? picker, PlantTransfer plan, Func<bool>? matches = null,
        ComboBox? location = null, ComboBox? strain = null)
    {
        int start = form.Children.Count;
        bool upload = plan.LocationId != null;
        Text($"{plan.Site} · {plan.Strain}");
        if (!upload) Text(labels["plantTransferInfo"]);
        Text($"{labels["plantTransferStages"]} · {plan.Stages}");
        Text($"{labels["plantTransferIncoming"]} · {plan.Incoming}");
        Text($"{labels["transferDuplicates"]} · {plan.Duplicates}");
        if (plan.Attachments > 0)
        {
            Text($"{labels["plantAttachments"]} · {plan.Attachments}");
            Text($"{labels["plantTransferSize"]} · {(plan.FileBytes + 1023) / 1024}");
        }
        if (plan.Excluded > 0) Text($"{labels["plantAttachmentsExcluded"]} · {plan.Excluded}");
        if (plan.Completed) Text(labels["transferDone"]);
        else if (plan.Conflict) Text(labels[upload ? "plantUploadBlocked" : "plantTransferBlocked"]);
        else if (plan.Proof != null)
        {
            if (plan.CreateSite) Text(labels["transferCreate"]);
            if (!upload && plan.CreatePlant) Text(labels["plantTransferNew"]);
            TransferConfirmation(picker, false, password => Transfer(new
            {
                kind = upload ? "copyNewPlant" : "copyPlant", id = plan.Id, version = plan.Version,
                locationId = plan.LocationId, strainId = plan.StrainId, proof = plan.Proof, backupPassword = password
            }), location, strain);
        }
        if (picker != null && matches != null) RevealPreview(picker, start, matches, location, strain);
    }

    private void ShowFacts(StackPanel details, PlantFact[]? facts)
    {
        details.Children.Clear();
        foreach (var fact in facts ?? [])
        {
            var value = ConnectedStatus.FactValue(fact, labels, Timestamp);
            if (value.Length == 0) continue;
            details.Children.Add(new TextBlock
            {
                Text = labels[fact.Label] + "  ·  " + value,
                TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true
            });
        }
        details.Visibility = details.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void ShowDashboard(ConnectionState state, ConnectedOverview overview)
    {
        var content = new StackPanel { Spacing = 8 };
        ShowFacts(content, overview.Summary);
        content.Children.Add(new TextBlock { Text = labels["connectedWateringHint"], TextWrapping = TextWrapping.Wrap });
        foreach (var item in overview.Priorities)
        {
            var reason = labels[item.Reason.Label];
            var detail = ConnectedStatus.FactValue(item.Reason, labels, Timestamp);
            if (detail.Length > 0) reason += " · " + detail;
            var open = new Button
            {
                Content = new TextBlock { Text = $"{item.Label}\n{reason}", TextWrapping = TextWrapping.Wrap },
                HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Left
            };
            open.Click += (_, _) =>
            {
                plantBrowser.ResetFilters();
                plantBrowser.SelectedId = item.Id;
                Directory(state);
            };
            content.Children.Add(open);
        }
        if (overview.Remaining > 0)
            content.Children.Add(new TextBlock { Text = labels["connectedMoreDue"], TextWrapping = TextWrapping.Wrap });
        form.Children.Add(new Expander
        {
            Header = new TextBlock { Text = labels["connectedDashboard"], TextWrapping = TextWrapping.Wrap },
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Padding = new Thickness(8), Content = content
        });
    }

    private void ShowPhotos(ConnectionState state, ConnectedMedia media)
    {
        Heading("photos");
        if (ConnectedStatus.Catalog(media, labels, Timestamp) is string sync) Text(sync);
        Action<DirectoryScope>? viewPlants = null;
        if (media.Plants is { Length: > 0 } plants)
        {
            if (media.Overview is { } overview) ShowDashboard(state, overview);
            var target = plantBrowser.Selection(plants);
            viewPlants = ShowPlantBrowser(state, plants, target);
            if (target != null) ShowPlantTarget(state, target, viewPlants);
        }
        else if (media.Plants != null) Text(labels["galleryEmpty"]);
        if (media.Imports is { } options)
            PlantUpload(options, media.Transfer?.LocationId != null ? media.Transfer : null);
        if (media.Strains.Length > 0 || media.Locations.Length > 0)
        {
            Heading("catalogBrowse");
            ShowDirectoryBrowser(strainBrowser, media.Strains, media.Plants, viewPlants);
            ShowDirectoryBrowser(locationBrowser, media.Locations, media.Plants, viewPlants);
        }
        if (media.Truncated) Text(labels["galleryTruncated"]);
        ShowCareDrafts(state, media.CareDrafts);
        if (media.Uploads.Length > 0) Heading("pendingPhotos");
        foreach (var item in media.Uploads)
        {
            Text(item.Label ?? labels["photoUnavailable"]);
            Text(Timestamp(item.CreatedAt));
            if (item.Error != null) Text(labels[item.Error]);
            if (item.RetryAt is long time) Text(labels["retryAt"] + " " + Timestamp(time));
            if (!item.Paused) continue;
            if (item.Version != null)
                Action("retryPhoto", () => ConfirmTransfer(state, "retryPhoto", item));
            Action("discardPhoto", () => ConfirmTransfer(state, "discardPhoto", item));
        }
    }

    private void ShowFiles(ConnectionState state, ConnectedMedia media)
    {
        Heading("offlineFiles");
        if (media.Files.Length > 0)
        {
            if (!media.Partial) Text(labels["exportHint"]);
            foreach (var file in media.Files)
            {
                Text(file.Label);
                if (!media.Partial) Action("export", () => Transfer(new { kind = "export", id = file.Id }));
            }
            if (media.Partial) Action("resume", () => Transfer(new { kind = "resume" }));
            Action("clearFiles", () => ConfirmTransfer(state, "clearFiles"));
        }
        Library(media.Results);
    }

    private Task ConfirmTransfer(ConnectionState state, string kind, PhotoDraft? item = null)
    {
        ResetView();
        Text(labels[kind + "Warning"]);
        if (item?.Label != null) Text(item.Label);
        Action("cancel", () => { Directory(state); return Task.CompletedTask; });
        Action(kind, () => Transfer(new { kind, id = item?.Id, attempts = item?.Attempts, version = item?.Version }));
        return Task.CompletedTask;
    }

    internal async Task<byte[]?> PickAttachment(bool allowPdf)
    {
        var picker = new FileOpenPicker();
        WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
        foreach (var type in new[] { ".jpg", ".jpeg", ".png", ".webp" }) picker.FileTypeFilter.Add(type);
        if (allowPdf) picker.FileTypeFilter.Add(".pdf");
        StorageFile? file;
        pickingFile = true;
        try { file = await picker.PickSingleFileAsync(); }
        catch (OperationCanceledException) { return null; }
        finally { pickingFile = false; }
        if (file == null) return null;
        using var stream = await file.OpenReadAsync();
        if (stream.Size is 0 or > 2_097_152) throw new InvalidDataException();
        uint length = (uint)stream.Size;
        using var reader = new DataReader(stream.GetInputStreamAt(0));
        if (await reader.LoadAsync(length) != length) throw new InvalidDataException();
        var data = new byte[length];
        reader.ReadBytes(data);
        return data;
    }

    private async Task ChooseFile(object action, bool allowPdf)
    {
        try
        {
            if (await PickAttachment(allowPdf) is { } data) await Transfer(action, data);
        }
        catch (InvalidDataException)
        {
            message.Text = labels[allowPdf ? "careFileHint" : "photoHint"];
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or COMException)
        {
            message.Text = labels["storageUnavailable"];
        }
    }

    private void Library(LibraryFile[]? files)
    {
        var search = new TextBox { Header = labels["fileSearch"], MaxLength = 120, Text = fileSearch };
        search.TextChanged += (_, _) => fileSearch = search.Text;
        form.Children.Add(search);
        Action("findFiles", Refresh);
        if (files == null) return;
        Text(labels[files.Length > 0 ? "filesHint" : "filesEmpty"]);
        if (files.Length == 0) return;
        var choices = files.Select(file => new CheckBox
        {
            Content = new TextBlock { Text = file.Label, TextWrapping = TextWrapping.Wrap },
            Tag = file.Id, HorizontalAlignment = HorizontalAlignment.Stretch
        }).ToArray();
        foreach (var choice in choices) form.Children.Add(choice);
        string[] Selected() => choices.Where(box => box.IsChecked == true).Select(box => (string)box.Tag).ToArray();
        var download = Action("download", () => Transfer(new { kind = "download", ids = Selected() }));
        download.IsEnabled = false;
        void Update(object sender, RoutedEventArgs args)
        {
            int count = Selected().Length;
            download.IsEnabled = count > 0;
            foreach (var choice in choices) choice.IsEnabled = count < 4 || choice.IsChecked == true;
        }
        foreach (var choice in choices)
        {
            choice.Checked += Update;
            choice.Unchecked += Update;
        }
    }
}

internal static class FileExport
{
    internal static async Task Save(FileCopy copy, IntPtr owner, TextBlock message,
        System.Collections.Generic.IReadOnlyDictionary<string, string> labels, Action<bool>? picking = null)
    {
        try
        {
            var picker = new FileSavePicker { SuggestedFileName = Path.GetFileNameWithoutExtension(copy.Name) };
            WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
            picker.FileTypeChoices.Add(labels["export"], new[] { Path.GetExtension(copy.Name) });
            StorageFile? file;
            picking?.Invoke(true);
            try { file = await picker.PickSaveFileAsync(); }
            catch (OperationCanceledException) { return; }
            finally { picking?.Invoke(false); }
            if (file == null) return;
            await FileIO.WriteBytesAsync(file, copy.Content);
            message.Text = labels["copySaved"];
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or COMException)
        {
            message.Text = labels["storageUnavailable"];
        }
        finally { Array.Clear(copy.Content); }
    }
}
