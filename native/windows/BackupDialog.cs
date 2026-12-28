using System;
using System.Collections.Generic;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage.Pickers;

namespace Canabicultarr.Prototype;

internal sealed class BackupDialog : ContentDialog
{
    private readonly PasswordBox password = new();
    private readonly TextBlock message = new() { TextWrapping = TextWrapping.Wrap };
    private readonly ScrollViewer scroll = new() { MaxHeight = 460 };
    private readonly StackPanel inputs = new() { Spacing = 12 };
    private readonly StackPanel schedule = new() { Spacing = 8 };
    private readonly SitesWindow parent;
    private readonly Sites sites;
    private readonly Dictionary<string, string> labels;
    private CancellationTokenSource? active;

    public BackupDialog(SitesWindow parent, Sites sites, Dictionary<string, string> labels)
    {
        this.parent = parent;
        this.sites = sites;
        this.labels = labels;
        XamlRoot = parent.Content.XamlRoot;
        Title = labels["backupTitle"];
        CloseButtonText = labels["close"];
        password.Header = labels["backupPassword"];
        void Text(string key) => inputs.Children.Add(new TextBlock { Text = labels[key], TextWrapping = TextWrapping.Wrap });
        Text("backupInfo");
        inputs.Children.Add(password);
        Text("backupHint");
        Text("backupWarning");
        foreach (var key in new[] { "backupExport", "backupPrevious", "backupVerify", "backupRestore" })
        {
            if (key == "backupPrevious" && !sites.HasTransferBackup) continue;
            if (key == "backupVerify")
            {
                Text("serverBackupSchedule");
                Text("backupScheduleHelp");
                inputs.Children.Add(schedule);
                Text("backupVerifyHint");
            }
            var button = new Button { Content = labels[key] };
            button.Click += async (_, _) => await Run(key);
            inputs.Children.Add(button);
        }
        AutomationProperties.SetLiveSetting(message, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var body = new Grid { RowSpacing = 12 };
        body.RowDefinitions.Add(new RowDefinition());
        body.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        scroll.Content = inputs;
        body.Children.Add(scroll);
        Grid.SetRow(message, 1);
        body.Children.Add(message);
        Content = body;
        Closing += (_, args) =>
        {
            if (active == null) return;
            args.Cancel = true;
            active.Cancel();
        };
        Opened += async (_, _) => await Run("scheduleStatus");
        Closed += (_, _) => password.Password = "";
    }

    private void ShowSchedule(BackupSchedule state)
    {
        schedule.Children.Clear();
        void Action(string title, string action, long? date = null)
        {
            var button = new Button { Content = title };
            button.Click += async (_, _) => await Run(action, date);
            schedule.Children.Add(button);
        }
        if (state.Days == 0)
        {
            Action(labels["serverBackupDaily"], "scheduleDaily");
            Action(labels["serverBackupWeekly"], "scheduleWeekly");
        }
        else
        {
            schedule.Children.Add(new TextBlock { Text = labels[state.Days == 1 ? "serverBackupDaily" : "serverBackupWeekly"] });
            if (state.Due)
            {
                schedule.Children.Add(new TextBlock { Text = labels["backupScheduleDue"], TextWrapping = TextWrapping.Wrap });
                Action(labels["backupScheduleRetry"], "scheduleTick");
            }
            Action(labels["backupScheduleStop"], "scheduleOff");
        }
        foreach (var date in state.Archives)
        {
            var time = DateTimeOffset.FromUnixTimeMilliseconds(date).LocalDateTime.ToString("g");
            Action(labels["backupScheduleCopy"] + " · " + time, "scheduledExport", date);
        }
    }

    private async Task Run(string action, long? date = null)
    {
        if (active != null) return;
        using var cancellation = new CancellationTokenSource();
        active = cancellation;
        scroll.IsEnabled = false;
        CloseButtonText = labels["cancel"];
        message.Text = labels["busy"];
        try
        {
            var owner = WinRT.Interop.WindowNative.GetWindowHandle(parent);
            var secret = password.Password;
            BackupTotals? verified = null;
            string? error;
            if (action is "scheduleStatus" or "scheduleOff" or "scheduleDaily" or "scheduleWeekly" or "scheduleTick")
            {
                var result = await Task.Run(() => sites.ScheduledBackup(action, cancellation.Token, secret));
                if (result.Error != null || result.State == null)
                {
                    message.Text = labels.GetValueOrDefault(result.Error ?? "storageUnavailable", labels["storageUnavailable"]);
                    return;
                }
                ShowSchedule(result.State);
                if (action != "scheduleStatus") password.Password = "";
                message.Text = action switch
                {
                    "scheduleStatus" => "",
                    "scheduleOff" => labels["backupScheduleStopped"],
                    "scheduleTick" => labels["backupSaved"],
                    _ => labels["backupScheduleEnabled"]
                };
                return;
            }
            if (action is "backupRestore" or "backupVerify")
            {
                var picker = new FileOpenPicker();
                picker.FileTypeFilter.Add(action == "backupVerify" ? ".cana" : "*");
                WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
                var file = await picker.PickSingleFileAsync();
                if (file == null) { message.Text = ""; return; }
                var path = file.Path;
                if (string.IsNullOrEmpty(path)) throw new IOException();
                if (action == "backupVerify")
                {
                    (error, verified) = await Task.Run(() => sites.VerifyBackup(path, secret, cancellation.Token));
                }
                else
                {
                    error = await Task.Run(() => sites.Backup(path, true, secret, cancellation.Token));
                    if (error == null)
                    {
                        parent.RememberServer(false);
                        parent.RefreshAlerts();
                    }
                }
            }
            else
            {
                error = await Export(owner, secret, cancellation.Token, action == "backupPrevious", date);
            }
            if (error != null)
            {
                message.Text = labels.GetValueOrDefault(error, labels["storageUnavailable"]);
                return;
            }
            password.Password = "";
            message.Text = verified == null ? labels[action == "backupRestore" ? "backupRestored" : "backupSaved"] :
                $"{labels["backupVerified"]}{Environment.NewLine}" +
                $"{labels["backupStatsSites"]} · {verified.Sites:N0}    " +
                $"{labels["backupStatsPlants"]} · {verified.Plants:N0}    " +
                $"{labels["backupStatsDocuments"]} · {verified.Documents:N0}";
        }
        catch (System.ComponentModel.Win32Exception)
        {
            message.Text = labels["backupScheduleVault"];
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException or COMException
            or JsonException or DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            message.Text = labels["storageUnavailable"];
        }
        finally
        {
            active = null;
            CloseButtonText = labels["close"];
            scroll.IsEnabled = true;
        }
    }

    private async Task<string?> Export(IntPtr owner, string secret, CancellationToken token, bool previous, long? date)
    {
        var folder = Directory.CreateTempSubdirectory("canabicultarr-");
        try
        {
            var path = Path.Combine(folder.FullName, "backup.cana");
            var error = await Task.Run(() => date == null ? sites.Backup(path, false, secret, token, previous) :
                sites.ScheduledBackup("scheduleCopy:" + date.Value.ToString(System.Globalization.CultureInfo.InvariantCulture),
                    token, destination: path).Error);
            if (error != null) return error;
            if (token.IsCancellationRequested) return "cancelled";
            var picker = new FileSavePicker { SuggestedFileName = "Canabicultarr" };
            picker.FileTypeChoices.Add(labels["backupTitle"], new[] { ".cana" });
            WinRT.Interop.InitializeWithWindow.Initialize(picker, owner);
            var file = await picker.PickSaveFileAsync();
            if (file == null || token.IsCancellationRequested) return "cancelled";
            var destination = file.Path;
            if (string.IsNullOrEmpty(destination)) throw new IOException();
            if (new FileInfo(destination).Length != 0) return "backupFileExists";
            await Task.Run(() => File.Copy(path, destination, true));
            return null;
        }
        finally
        {
            folder.Delete(recursive: true);
        }
    }
}
