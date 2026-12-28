using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.Windows.AppNotifications;
using Microsoft.Windows.AppNotifications.Builder;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly string alertPreference = Path.Combine(ProfileDirectory, "local-reminders");
    private readonly ToggleSwitch alertSwitch = new();
    private readonly TextBlock alertHint = new() { TextWrapping = TextWrapping.Wrap, Opacity = 0.75 };
    private readonly DispatcherTimer alertTimer = new() { Interval = TimeSpan.FromSeconds(15) };
    private AppNotificationManager? notifications;
    private readonly ReminderClock reminderClock = new();
    private int alertRevision;

    private void ConfigureAlerts()
    {
        alertHint.Text = labels["localAlertsDesktop"];
        alertSwitch.Header = labels["localAlerts"];
        alertSwitch.IsOn = File.Exists(alertPreference);
        alertSwitch.Toggled += SaveAlerts;
        alertTimer.Tick += (_, _) =>
        {
            if (reminderClock.ReadFailed || DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() >= reminderClock.Next)
                RefreshAlerts();
        };
        Closed += (_, _) => StopAlerts();
        if (alertSwitch.IsOn) StartAlerts();
    }

    private void SaveAlerts(object sender, RoutedEventArgs args)
    {
        try
        {
            if (alertSwitch.IsOn)
            {
                Directory.CreateDirectory(ProfileDirectory);
                using var marker = new FileStream(alertPreference, FileMode.OpenOrCreate, FileAccess.Write);
                StartAlerts();
            }
            else
            {
                File.Delete(alertPreference);
                StopAlerts();
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            alertSwitch.Toggled -= SaveAlerts;
            alertSwitch.IsOn = File.Exists(alertPreference);
            alertSwitch.Toggled += SaveAlerts;
            alertHint.Text = labels["modeWriteError"];
        }
    }

    private void StartAlerts()
    {
        try
        {
            if (!AppNotificationManager.IsSupported())
            {
                alertHint.Text = labels["localAlertsDenied"];
                return;
            }
            notifications = AppNotificationManager.Default;
            notifications.NotificationInvoked += OnReminder;
            notifications.Register();
            RefreshAlerts();
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or UnauthorizedAccessException)
        {
            StopAlerts();
            alertHint.Text = labels["localAlertsError"];
        }
    }

    private void OnReminder(AppNotificationManager sender, AppNotificationActivatedEventArgs args) =>
        DispatcherQueue.TryEnqueue(OpenReminder);

    private void OpenReminder()
    {
        if (closed || notifications == null || !alertSwitch.IsOn) return;
        Activate();
        // Switching tabs clears the editor. Leave drafts, dialogs and other profiles untouched.
        if (localView.Visibility != Visibility.Visible || active != null || hosting ||
            section is not (Section.Sites or Section.Agenda or Section.Inventory) ||
            localView.XamlRoot == null || VisualTreeHelper.GetOpenPopupsForXamlRoot(localView.XamlRoot).Count > 0)
            return;

        if (section != Section.Agenda && name.Text.Length > 0) return;
        if (section == Section.Inventory && (unit.SelectedIndex != 0 || precision.SelectedIndex != 0 ||
            (!string.IsNullOrEmpty(unit.Text) && unit.Text != labels["stockPiece"]))) return;
        // Open the planned list in one request even when a historical day was selected.
        resettingAgenda = true;
        agendaMode.SelectedItem = agendaMode.Items[0];
        day.Date = null;
        resettingAgenda = false;
        if (section == Section.Agenda && context == null) _ = Load(1);
        else
        {
            rootTabs.SelectedItem = rootTabs.Items.Single(item => item.Tag is "agenda");
            // A site schedule hides the root tabs, so selecting one will not navigate.
            if (context != null)
            {
                parents.Clear();
                Navigate(Section.Agenda, null, 1);
            }
        }
    }

    private void StopAlerts()
    {
        alertTimer.Stop();
        alertRevision++;
        reminderClock.Reset();
        alertHint.Text = labels["localAlertsDesktop"];
        if (notifications == null) return;
        try
        {
            notifications.NotificationInvoked -= OnReminder;
            notifications.Unregister();
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or UnauthorizedAccessException)
        {
            alertHint.Text = labels["localAlertsError"];
        }
        notifications = null;
    }

    private void RetryAlertRead()
    {
        alertHint.Text = labels["localAlertsError"];
        if (reminderClock.RetryDelay() is not { } delay) return;
        alertTimer.Interval = delay;
        alertTimer.Start();
    }

    internal async void RefreshAlerts()
    {
        if (notifications == null || closed) return;
        alertTimer.Stop();
        var revision = ++alertRevision;
        try
        {
            var from = reminderClock.BeginRead(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            var result = await Task.Run(() => sites.NotificationAgenda(from, CancellationToken.None));
            if (closed || notifications == null || revision != alertRevision) return;
            if (result.Error == "storageUnavailable") { RetryAlertRead(); return; }
            if (result.Error != null) { alertHint.Text = labels["localAlertsError"]; return; }
            // Windows can reject either the settings check or Show. Arm the next timer first.
            var due = reminderClock.ShouldNotify(result, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            if (reminderClock.Next.HasValue)
            {
                alertTimer.Interval = TimeSpan.FromSeconds(15);
                alertTimer.Start();
            }
            var allowed = notifications.Setting == AppNotificationSetting.Enabled;
            alertHint.Text = labels[allowed ? "localAlertsDesktop" : "localAlertsDenied"];
            if (due && allowed)
            {
                var notice = new AppNotificationBuilder().AddText(labels["agenda"])
                    .AddText(labels["localAlertBody"]).SetTag("schedule").BuildNotification();
                notifications.Show(notice);
            }
        }
        catch (IOException)
        {
            if (!closed && revision == alertRevision) RetryAlertRead();
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or JsonException or COMException
            or InvalidOperationException or DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            if (!closed && revision == alertRevision) alertHint.Text = labels["localAlertsError"];
        }
    }
}
