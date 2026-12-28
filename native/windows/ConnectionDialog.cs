using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Windows.Graphics.Imaging;
using Windows.Security.Credentials.UI;
using Windows.Storage.Pickers;
using Windows.System;
using ZXing;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog : ContentDialog
{
    private readonly Sites sites;
    private readonly SitesWindow parent;
    private readonly SessionVault vault = new();
    private readonly Dictionary<string, string> labels;
    private readonly IntPtr owner;
    private readonly ScrollViewer scroll = new();
    private readonly StackPanel form = new() { Spacing = 12 };
    private readonly TextBlock message = new() { TextWrapping = TextWrapping.Wrap };
    private string? session;
    private bool busy;
    private readonly Dictionary<string, (double Signal, double Value)> references = new();
    private readonly Button tools;
    private WorkspaceView? serverView;
    private bool pickingFile;
    private bool Picking => pickingFile || Content is ImageToolsPanel { Picking: true };
    internal void SetPickingFile(bool value) => pickingFile = value;

    public ConnectionDialog(SitesWindow window, Sites sites, Dictionary<string, string> labels)
    {
        parent = window;
        this.sites = sites;
        this.labels = labels;
        owner = WinRT.Interop.WindowNative.GetWindowHandle(window);
        XamlRoot = window.Content.XamlRoot;
        Title = labels["server"];
        CloseButtonText = labels["modeServerReturn"];
        tools = parent.DeviceTools(OpenTool);
        ConfigureLayout();
        Opened += async (_, _) =>
        {
            window.Activated += WindowActivated;
            XamlRoot.Changed += Resize;
            await Run(Unlock);
        };
        Closing += (_, args) =>
        {
            if (busy || Picking) { args.Cancel = true; return; }
            if (ReferenceEquals(Content, layout)) return;
            args.Cancel = true;
            var view = serverView;
            if (view != null && !view.Close()) return;
            RestoreLayout();
            DispatcherQueue.TryEnqueue(async () =>
            {
                if (view?.Saved == true && session != null) await Run(Refresh);
                (view != null && current?.CanOpenWorkspace == true ? workspace : tools).Focus(FocusState.Programmatic);
            });
        };
        Closed += (_, _) =>
        {
            window.Activated -= WindowActivated;
            XamlRoot.Changed -= Resize;
            ClearAccount();
        };
    }

    private void RestoreLayout()
    {
        serverView = null;
        Content = layout;
        Title = labels["server"];
        CloseButtonText = labels["modeServerReturn"];
    }

    private async Task OpenWorkspace()
    {
        if (busy || !ReferenceEquals(Content, layout) || session == null || current?.CanOpenWorkspace != true) return;
        serverView = new WorkspaceView(this, parent, sites, labels, "serverHome", "");
        Title = labels["connectedWorkspace"];
        CloseButtonText = labels["back"];
        Content = serverView.Panel;
        await serverView.Open();
    }

    internal Uri? WorkspaceAddress(string? path) =>
        session != null && serverView != null ? current?.WorkspaceAddress(path) : null;

    internal async Task<LocalResult> LoadWorkspace(string screen, string id, int page, string search,
        Dictionary<string, string>? values, CancellationToken token, byte[]? photo = null,
        string exportFormat = "", string reportAsOf = "")
    {
        var credential = session;
        if (credential == null || current?.CanOpenWorkspace != true || serverView == null || token.IsCancellationRequested)
            return new(403, [], "accessDenied", false);
        var result = await Task.Run(() => sites.ConnectedWorkspace(credential, screen, id, page, search, values, photo,
            exportFormat, reportAsOf));
        if (!token.IsCancellationRequested && ConnectionState.WorkspaceAccessError(result) is { } problem)
        {
            Locked();
            message.Text = labels[problem];
        }
        return result;
    }

    // Keep the live form intact. WinUI allows only one open ContentDialog per window.
    private Task OpenTool(string key)
    {
        if (!busy && ReferenceEquals(Content, layout))
        {
            Content = parent.ToolPanel(key, this, references);
            Title = labels[key];
            CloseButtonText = labels["back"];
        }
        return Task.CompletedTask;
    }

    private void WindowActivated(object sender, WindowActivatedEventArgs args)
    {
        if (args.WindowActivationState == WindowActivationState.Deactivated && !busy && !Picking && session != null)
        {
            message.Text = "";
            Locked();
        }
    }

    private void Text(string value) =>
        form.Children.Add(new TextBlock { Text = value, TextWrapping = TextWrapping.Wrap });

    private Button Action(string key, Func<Task> click)
    {
        var button = new Button { Content = labels[key], HorizontalAlignment = HorizontalAlignment.Stretch };
        button.Click += async (_, _) => await Run(click);
        form.Children.Add(button);
        return button;
    }

    private async Task Run(Func<Task> action)
    {
        if (busy) return;
        busy = true;
        workspace.IsEnabled = tools.IsEnabled = tabs.IsEnabled = reload.IsEnabled = scroll.IsEnabled = false;
        message.Text = labels["busy"];
        try
        {
            await action();
            if (message.Text == labels["busy"]) message.Text = "";
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidDataException or IOException or
                                   UnauthorizedAccessException or COMException or InvalidOperationException)
        {
            message.Text = labels["keychainError"];
            Locked();
        }
        finally
        {
            busy = false;
            workspace.IsEnabled = tools.IsEnabled = tabs.IsEnabled = reload.IsEnabled = scroll.IsEnabled = true;
        }
    }

    private void Locked()
    {
        if (serverView != null)
        {
            serverView.Close(force: true);
            RestoreLayout();
        }
        ClearAccount();
        Action("unlock", Unlock);
        Action("forget", () => Confirm(null, true));
    }

    private async Task Unlock()
    {
        bool? hello = vault.Read(false, out var saved);
        if (!hello.HasValue)
        {
            parent.RememberServer(false);
            await Login(true);
            return;
        }
        if (hello.Value)
        {
            if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000) ||
                await UserConsentVerifierInterop.RequestVerificationForWindowAsync(owner, labels["unlockReason"])
                    != UserConsentVerificationResult.Verified)
            {
                Locked();
                message.Text = labels["unlockFailed"];
                return;
            }
            vault.Read(true, out saved);
        }
        session = saved ?? throw new InvalidDataException();
        parent.RememberServer(true);
        await Refresh();
    }

    private async Task Login(bool pairing)
    {
        ClearAccount();
        Text(labels[pairing ? "desktopPairHelp" : "serverHelp"]);
        var link = new PasswordBox { PlaceholderText = labels["link"] };
        var address = new TextBox { PlaceholderText = labels["origin"] };
        var email = new TextBox { PlaceholderText = labels["email"] };
        var password = new PasswordBox { PlaceholderText = labels["password"] };
        var name = new TextBox { PlaceholderText = labels["deviceLabel"], Text = Environment.MachineName, MaxLength = 80 };
        var preview = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var hello = new ToggleSwitch { Header = labels["requireHello"] };
        foreach (var field in new[] { address, email, name })
            AutomationProperties.SetName(field, field.PlaceholderText);
        foreach (var field in new[] { link, password })
            AutomationProperties.SetName(field, field.PlaceholderText);
        string? origin = null;
        Button? browser = null;
        if (pairing) Action("chooseQR", async () =>
        {
            try
            {
                var value = await PickCode();
                if (value != null) link.Password = value;
                if (value == "") message.Text = labels["invalidQR"];
            }
            catch (Exception ex) when (ex is IOException or ArgumentException or COMException or UnauthorizedAccessException)
            {
                link.Password = "";
                message.Text = labels["invalidQR"];
            }
        });
        form.Children.Add(pairing ? link : address);
        form.Children.Add(preview);
        if (!pairing)
        {
            browser = Action("openBrowser", async () =>
            {
                if (origin != null && !await Launcher.LaunchUriAsync(new Uri(origin + "/account/security")))
                    message.Text = labels["noBrowser"];
            });
            form.Children.Add(email);
            form.Children.Add(password);
        }
        form.Children.Add(name);
        if (OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000) &&
            await UserConsentVerifier.CheckAvailabilityAsync() == UserConsentVerifierAvailability.Available)
            form.Children.Add(hello);
        var submit = Action(pairing ? "connect" : "signIn", async () =>
        {
            object command = pairing
                ? new { operation = "connect", link = link.Password, label = name.Text }
                : new { operation = "connect", address = address.Text, email = email.Text, password = password.Password, label = name.Text };
            link.Password = password.Password = "";
            var result = await Task.Run(() => sites.Connection(command));
            if (result.Session == null) { message.Text = labels[result.Error ?? "invalidServerResponse"]; return; }
            try { vault.Save(result.Session, hello.IsOn); }
            catch (Exception ex) when (ex is Win32Exception or IOException or InvalidDataException or System.Threading.AbandonedMutexException)
            {
                var revoked = await Task.Run(() => sites.Connection(new { operation = "revokeUnstored", session = result.Session }));
                message.Text = labels[revoked.Error == null ? "keychainError" : "unsavedConnection"];
                Locked();
                return;
            }
            session = result.Session;
            parent.RememberServer(true);
            await Refresh();
        });
        Action(pairing ? "loginMode" : "pairMode", () => Login(!pairing));

        void Validate()
        {
            submit.IsEnabled = origin != null && !string.IsNullOrWhiteSpace(name.Text) &&
                (pairing || (!string.IsNullOrWhiteSpace(email.Text) && password.Password.Length is > 0 and <= 128));
        }
        void Resolve()
        {
            var input = pairing ? link.Password : address.Text;
            var result = pairing ? sites.Connection(new { operation = "resolve", link = input })
                                 : sites.Connection(new { operation = "resolve", address = input });
            origin = result.Origin;
            preview.Text = origin ?? (input.Length > 0 ? labels["invalidLink"] : "");
            if (browser != null) browser.IsEnabled = origin != null;
            Validate();
        }
        link.PasswordChanged += (_, _) => Resolve();
        address.TextChanged += (_, _) => Resolve();
        email.TextChanged += (_, _) => Validate();
        password.PasswordChanged += (_, _) => Validate();
        name.TextChanged += (_, _) => Validate();
        Resolve();
    }

    private async Task<string?> PickCode()
    {
        var picker = new FileOpenPicker();
        WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
        foreach (var type in new[] { ".jpg", ".jpeg", ".png", ".webp" }) picker.FileTypeFilter.Add(type);
        var file = await picker.PickSingleFileAsync();
        if (file == null) return null;
        using var stream = await file.OpenReadAsync();
        if (stream.Size is 0 or > 10485760) return "";
        var decoder = await BitmapDecoder.CreateAsync(stream);
        if ((ulong)decoder.PixelWidth * decoder.PixelHeight > 16777216) return "";
        var pixels = await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight,
            new BitmapTransform(), ExifOrientationMode.IgnoreExifOrientation, ColorManagementMode.DoNotColorManage);
        int width = (int)decoder.PixelWidth, height = (int)decoder.PixelHeight;
        var data = pixels.DetachPixelData();
        return await Task.Run(() =>
        {
            var reader = new BarcodeReaderGeneric { AutoRotate = true };
            reader.Options.PossibleFormats = [BarcodeFormat.QR_CODE];
            var results = reader.DecodeMultiple(new RGBLuminanceSource(data, width, height, RGBLuminanceSource.BitmapFormat.BGRA32));
            return results is { Length: 1 } ? results[0].Text : "";
        });
    }

    private async Task Refresh(object? journal, bool adding = false, object? media = null, byte[]? photo = null, object? stock = null)
    {
        var result = await Task.Run(() => sites.Connection(new { operation = "refresh", session, journal, media, stock }, photo));
        if (result.State != null)
        {
            if (result.State.Journal == null || (adding && result.State.Accepted)) ClearNote();
            if (result.State.Media is { Export: FileCopy copy } mediaState)
            {
                Directory(result.State with { Media = mediaState with { Export = null } });
                await FileExport.Save(copy, owner, message, labels);
            }
            else Directory(result.State);
        }
        else
        {
            Locked();
            message.Text = labels[result.Error ?? "invalidServerResponse"];
        }
    }

    private Task Confirm(ConnectionState? state, bool localOnly)
    {
        ResetView();
        Text(labels[localOnly ? "forgetWarning" : "disconnectWarning"]);
        if (state?.Pending != 0) Text(labels["pendingWarning"]);
        Action("cancel", () =>
        {
            if (state != null) Directory(state); else Locked();
            return Task.CompletedTask;
        });
        Action(localOnly ? "forget" : "disconnect", async () =>
        {
            if (session != null)
            {
                var result = await Task.Run(() => sites.Connection(new
                {
                    operation = "disconnect", session, localOnly, confirmPending = state?.Pending > 0
                }));
                if (result.Error != null)
                {
                    message.Text = labels[result.Error];
                    return;
                }
            }
            vault.Remove();
            parent.RememberServer(false);
            await Login(true);
        });
        return Task.CompletedTask;
    }
}
