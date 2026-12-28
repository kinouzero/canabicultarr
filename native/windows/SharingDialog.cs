using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Storage;
using Windows.Storage.Pickers;
using ZXing;

namespace Canabicultarr.Prototype;

internal sealed class SharingDialog : ContentDialog
{
    private readonly Dictionary<string, string> labels;
    private readonly Sites sites;
    private readonly SharingServer server;
    private readonly string siteId;
    private readonly IntPtr owner;
    private readonly StackPanel form = new() { Spacing = 10 };
    private readonly ScrollViewer scroll = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };
    private readonly TextBlock message = new() { TextWrapping = TextWrapping.Wrap };
    private readonly SelectorBar tabs = new();
    private readonly DispatcherTimer expiry = new() { Interval = TimeSpan.FromMinutes(5) };
    private readonly TextBox title = new() { MaxLength = 320 };
    private readonly TextBox body = new() { MaxLength = 4000, MinHeight = 68, TextWrapping = TextWrapping.Wrap, AcceptsReturn = true };
    private readonly NumberBox port = new() { Minimum = 1024, Maximum = 65535, Value = 8420 };
    private readonly ComboBox address = new() { HorizontalAlignment = HorizontalAlignment.Stretch };
    private string operation = Guid.NewGuid().ToString();
    private bool busy;
    private bool inviting;

    public SharingDialog(Window window, Sites sites, SharingServer server, LocalRow site, Dictionary<string, string> labels)
    {
        this.labels = labels;
        this.sites = sites;
        this.server = server;
        siteId = site.Id;
        XamlRoot = window.Content.XamlRoot;
        owner = WinRT.Interop.WindowNative.GetWindowHandle(window);
        Title = new TextBlock { Text = site.Name, TextTrimming = TextTrimming.CharacterEllipsis };
        CloseButtonText = labels["close"];
        title.Header = labels["noteTitle"];
        body.Header = labels["noteBody"];
        port.Header = labels["sharingPort"];
        address.Header = labels["sharingAddress"];
        foreach (var key in new[] { "sharingNetwork", "sharingDevices", "journal" })
            tabs.Items.Add(NativeTab.Create(key, labels[key]));
        tabs.SelectedItem = tabs.Items[0];
        tabs.SelectionChanged += async (_, _) => await Run(Refresh);
        var panel = new Grid { RowSpacing = 10 };
        scroll.Content = form;
        foreach (var item in new FrameworkElement[] { tabs, message, scroll })
        {
            Grid.SetRow(item, panel.RowDefinitions.Count);
            panel.RowDefinitions.Add(new RowDefinition { Height = item == scroll ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
            panel.Children.Add(item);
        }
        Content = panel;
        void Resize(XamlRoot root, XamlRootChangedEventArgs? args)
        {
            panel.Width = Math.Clamp(root.Size.Width - 100, 0, 480);
            panel.Height = Math.Clamp(root.Size.Height - 220, 150, 560);
        }
        Resize(XamlRoot, null);
        Opened += async (_, _) =>
        {
            XamlRoot.Changed += Resize;
            server.Stopped += ShowStopped;
            await Run(Refresh);
        };
        expiry.Tick += async (_, _) => await Run(Refresh);
        Closing += async (_, args) =>
        {
            if (busy) { args.Cancel = true; return; }
            if (!inviting) return;
            var deferral = args.GetDeferral();
            try { await Run(Refresh); }
            finally { deferral.Complete(); }
        };
        Closed += (_, _) =>
        {
            XamlRoot.Changed -= Resize;
            server.Stopped -= ShowStopped;
            expiry.Stop();
            form.Children.Clear();
        };
    }

    private async void ShowStopped()
    {
        if (!busy) await Run(Refresh);
        message.Text = labels["sharingFailed"];
    }

    private async Task Run(Func<Task> work)
    {
        if (busy) return;
        busy = true;
        tabs.IsEnabled = scroll.IsEnabled = false;
        message.Text = labels["busy"];
        try { await work(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or Win32Exception
            or TimeoutException or OperationCanceledException or COMException)
        {
            message.Text = labels["sharingFailed"];
        }
        finally
        {
            busy = false;
            tabs.IsEnabled = scroll.IsEnabled = true;
        }
    }

    private void Text(string value) =>
        form.Children.Add(new TextBlock { Text = value, TextWrapping = TextWrapping.Wrap });

    private Button Action(string key, Func<Task> command)
    {
        var button = new Button { Content = labels[key], HorizontalAlignment = HorizontalAlignment.Stretch };
        button.Click += async (_, _) => await Run(command);
        form.Children.Add(button);
        return button;
    }

    private Task Refresh() => Show(inviting ? "cancel" : "view");

    private async Task Show(string command, object? payload = null)
    {
        expiry.Stop();
        inviting = false;
        form.Children.Clear();
        scroll.ChangeView(null, 0, null, true);
        var result = await Task.Run(() => sites.ManageSite(siteId, command, payload));
        if (result.Data is not SharedJournal journal)
        {
            message.Text = labels.GetValueOrDefault(result.Error ?? "", labels["storageUnavailable"]);
            if (command == "write") JournalEditor();
            Action("refresh", Refresh);
            return;
        }
        message.Text = server.Running ? $"{labels["sharingOn"]} · {server.Origin}" : labels["sharingOff"];
        if (command == "write")
        {
            title.Text = body.Text = "";
            operation = Guid.NewGuid().ToString();
            message.Text = labels["sharingSaved"];
        }
        if (journal.Code != null && server.Running) Invite(journal.Code, journal.Plants);
        else if (tabs.SelectedItem == tabs.Items[1]) Devices(journal);
        else if (tabs.SelectedItem == tabs.Items[2]) Journal(journal);
        else Network();
    }

    private void Network()
    {
        if (server.Running)
        {
            Text(labels["sharingActiveHint"]);
            Action("sharingStop", async () =>
            {
                server.Stop();
                await Show("cancel");
            });
            Text(labels["sharingTrust"]);
            Action("sharingExport", Export);
            Text(labels["sharingPair"]);
            Text(labels["sharingPlantHint"]);
            Action("sharingJournalOnly", () => Show("invite"));
            Action("sharingWithPlants", () => Show("invitePlants"));
            return;
        }
        Text(labels["sharingHint"]);
        var previous = address.SelectedItem as string;
        var choices = SharingServer.Addresses().ToArray();
        if (choices.Length == 0)
        {
            Text(labels["sharingNoNetwork"]);
            Action("refresh", Refresh);
            return;
        }
        address.ItemsSource = choices;
        address.SelectedItem = previous != null && choices.Contains(previous) ? previous : choices[0];
        form.Children.Add(address);
        form.Children.Add(port);
        Action("sharingStart", async () =>
        {
            if (address.SelectedItem is not string ip || !double.IsInteger(port.Value))
            {
                message.Text = labels["sharingInvalid"];
                return;
            }
            var error = await server.Start(siteId, ip, (int)port.Value);
            if (error == null) await Refresh();
            else message.Text = labels.GetValueOrDefault(error, labels["sharingFailed"]);
        });
    }

    private void Invite(string code, bool plants)
    {
        inviting = true;
        expiry.Start();
        Text(labels[plants ? "sharingWithPlants" : "sharingJournalOnly"]);
        Text(labels["sharingQR"]);
        var pixels = new BarcodeWriterPixelData
        {
            Format = BarcodeFormat.QR_CODE,
            Options = new ZXing.Common.EncodingOptions { Width = 480, Height = 480, Margin = 4 }
        }.Write($"{server.Origin}/#native-pairing={code}");
        var bitmap = new WriteableBitmap(pixels.Width, pixels.Height);
        using (var buffer = bitmap.PixelBuffer.AsStream()) buffer.Write(pixels.Pixels);
        bitmap.Invalidate();
        var image = new Image { Width = 240, Height = 240, Source = bitmap };
        AutomationProperties.SetName(image, labels["sharingQRAlt"]);
        form.Children.Add(image);
        Action("sharingCloseQR", Refresh);
    }

    private async Task Export()
    {
        var picker = new FileSavePicker { SuggestedFileName = "Canabicultarr" };
        WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
        picker.FileTypeChoices.Add(labels["sharingExport"], new[] { ".cer" });
        var file = await picker.PickSaveFileAsync();
        if (file != null && server.Authority is string path)
        {
            await FileIO.WriteBytesAsync(file, await File.ReadAllBytesAsync(path));
            message.Text = labels["copySaved"];
        }
        else await Refresh();
    }

    private void Devices(SharedJournal journal)
    {
        Action(journal.Resources == null ? "refresh" : "back", Refresh);
        if (journal.Resources is { } page)
        {
            var device = journal.Devices.Single(d => d.Id == page.Id);
            var title = page.Kind switch { "plants" => "sharingHistories", "stock" => "sharingItems", _ => "sharingFiles" };
            Text($"{device.DisplayName} · {labels[title]}");
            Text(labels[page.Kind == "plants" ? "sharingHistoryHint" : "sharingResourceHint"]);
            if (page.Kind == "stock") Text(labels["sharingStockHint"]);
            Task Open(int number, SharedEntry? row = null, string? action = null)
            {
                var fields = new Dictionary<string, string> {
                    ["id"] = page.Id, ["kind"] = page.Kind, ["page"] = number.ToString()
                };
                if (row != null) fields[action ?? (row.Shared ? "remove" : "grant")] = row.Id;
                return Show("resources", fields);
            }
            if (page.Kind == "files") Action("sharingImport", async () =>
            {
                var picker = new FileOpenPicker();
                WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
                foreach (var type in new[] { ".pdf", ".jpg", ".jpeg", ".png", ".webp" }) picker.FileTypeFilter.Add(type);
                var file = await picker.PickSingleFileAsync();
                if (file == null) return;
                var result = await Task.Run(() => sites.ImportSharedDocument(file.Path));
                if (result.Status == 201) await Open(1);
                else message.Text = labels[result.Error == "invalidMedia" ? "sharingInvalidFile" : result.Error ?? "storageUnavailable"];
            });
            if (page.Entries.Length == 0) Text(labels["sharingEmptyResources"]);
            foreach (var row in page.Entries)
            {
                Text(row.Label);
                if (row.Management is bool enabled)
                {
                    var toggle = Action(enabled ? "sharingDisableStock" : "sharingEnableStock",
                        () => Open(page.Page, row, enabled ? "disable" : "enable"));
                    AutomationProperties.SetName(toggle, $"{toggle.Content} · {row.Label}");
                }
                var button = Action(row.Shared ? "sharingRemove" : "sharingAdd", () => Open(page.Page, row));
                AutomationProperties.SetName(button, $"{button.Content} · {row.Label}");
            }
            if (page.Page > 1) Action("previous", () => Open(page.Page - 1));
            if (page.More) Action("next", () => Open(page.Page + 1));
            return;
        }
        Text(labels[journal.Devices.Length == 0 ? "sharingNoDevices" : "sharingPlantHint"]);
        foreach (var device in journal.Devices)
        {
            Text($"{device.DisplayName} · {labels["expiry"]} · {device.ExpiresAt.LocalDateTime:g}");
            Text(labels[device.Workspace ? "sharingWithWorkspace" : device.Plants ? "sharingWithPlants" : "sharingJournalOnly"]);
            var rename = Action("sharingRename", () =>
            {
                form.Children.Clear();
                Text(device.DisplayName);
                var name = new TextBox { Header = labels["deviceLabel"], Text = device.Label };
                form.Children.Add(name);
                Action("cancel", Refresh);
                Action("save", () => Show("renameDevice", new { device.Id, label = name.Text }));
                name.Focus(FocusState.Programmatic);
                return Task.CompletedTask;
            });
            AutomationProperties.SetName(rename, $"{rename.Content} · {device.DisplayName}");
            if (device.Workspace)
                ConfirmDeviceAction(device, "sharingHidePlants", "sharingHidePlantsWorkspaceHint", "hidePlants");
            else
            {
                var plants = Action(device.Plants ? "sharingHidePlants" : "sharingGrantPlants",
                    () => Show(device.Plants ? "hidePlants" : "sharePlants", new { device.Id }));
                AutomationProperties.SetName(plants, $"{plants.Content} · {device.DisplayName}");
            }
            if (device.Plants)
            {
                if (device.Workspace)
                    ConfirmDeviceAction(device, "sharingHideWorkspace", "sharingHideWorkspaceHint", "hideWorkspace", "sharingConfirmHideWorkspace");
                else
                    ConfirmDeviceAction(device, "sharingGrantWorkspace", "sharingWorkspaceHint", "shareWorkspace", "sharingConfirmWorkspace");
                Action("sharingHistories", () => Show("resources", new { device.Id, kind = "plants" }));
            }
            Action("sharingItems", () => Show("resources", new { device.Id, kind = "stock" }));
            Action("sharingFiles", () => Show("resources", new { device.Id, kind = "files" }));
            ConfirmDeviceAction(device, "sharingRevoke", "sharingConfirm", "revoke");
        }
    }

    private void ConfirmDeviceAction(SharedDevice device, string key, string hint, string operation, string? confirmKey = null)
    {
        var request = Action(key, () =>
        {
            form.Children.Clear();
            scroll.ChangeView(null, 0, null, true);
            Text(device.DisplayName);
            Text(labels[hint]);
            Action("cancel", Refresh);
            Action(confirmKey ?? key, () => Show(operation, new { device.Id }));
            return Task.CompletedTask;
        });
        AutomationProperties.SetName(request, $"{request.Content} · {device.DisplayName}");
    }

    private void JournalEditor()
    {
        Text(labels["sharingEdit"]);
        form.Children.Add(title);
        form.Children.Add(body);
        Action("queueNote", () => Show("write", new { title = title.Text, body = body.Text, operationId = operation }));
    }

    private void Journal(SharedJournal journal)
    {
        JournalEditor();
        Action("refresh", Refresh);
        if (journal.Notes.Length == 0) Text(labels["emptyServerJournal"]);
        foreach (var note in journal.Notes)
        {
            Text($"{note.Title} · {DateTimeOffset.FromUnixTimeMilliseconds(note.OccurredAt).LocalDateTime:g}");
            Text(note.Body);
        }
    }
}
