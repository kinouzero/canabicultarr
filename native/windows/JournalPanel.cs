using System;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private string? noteSite;
    private string noteTitle = "";
    private string noteBody = "";

    private void ClearNote()
    {
        noteSite = null;
        noteTitle = noteBody = "";
    }

    private static string Timestamp(long ms) => DateTimeOffset.FromUnixTimeMilliseconds(ms).LocalDateTime.ToString("g");

    private void Heading(string key) =>
        form.Children.Add(new TextBlock { Text = labels[key], FontSize = 19, TextWrapping = TextWrapping.Wrap });

    private void ShowJournal(ConnectionState state, ConnectedJournal journal)
    {
        Heading("serverJournal");
        if (journal.Offline) Text(labels["offlineJournal"]);
        Text($"{labels["lastSync"]} · {Timestamp(journal.LastSync)}");
        if (journal.LastUpload is long uploaded) Text($"{labels["lastUpload"]} · {Timestamp(uploaded)}");
        if (journal.Targets.Length > 0) Composer(journal);
        else if (!journal.Offline) Text(labels[journal.CreatingFirstSite ? "transferNoSource" : "transferNoTarget"]);
        if (journal.Drafts.Length > 0) Heading("pendingNotes");
        foreach (var item in journal.Drafts) ShowNote(state, item);
        Heading("recentNotes");
        if (journal.Entries.Length == 0) Text(labels["emptyServerJournal"]);
        foreach (var item in journal.Entries) ShowNote(state, item);
    }

    private void Composer(ConnectedJournal journal)
    {
        var targets = journal.Targets;
        var creating = journal.CreatingFirstSite;
        if (noteSite == null || (!Array.Exists(targets, t => t.Id == noteSite) && noteTitle == "" && noteBody == ""))
            noteSite = targets[0].Id;
        var picker = new ComboBox
        {
            Header = labels[creating ? "standaloneSource" : "journalSite"], HorizontalAlignment = HorizontalAlignment.Stretch,
            ItemsSource = Array.ConvertAll(targets, target => target.Name),
            SelectedIndex = Array.FindIndex(targets, target => target.Id == noteSite)
        };
        form.Children.Add(picker);
        picker.SelectionChanged += (_, _) => noteSite = picker.SelectedIndex >= 0 ? targets[picker.SelectedIndex].Id : null;
        if (creating)
        {
            ShowCopy(journal, picker);
            return;
        }
        var title = new TextBox { Header = labels["noteTitle"], Text = noteTitle, MaxLength = 320 };
        var body = new TextBox
        {
            Header = labels["noteBody"], Text = noteBody, MaxLength = 4000, MinHeight = 75,
            TextWrapping = TextWrapping.Wrap, AcceptsReturn = true
        };
        form.Children.Add(title);
        form.Children.Add(body);
        var save = Action("queueNote", () => Refresh(
            new { kind = "add", siteId = noteSite, title = noteTitle, body = noteBody }, adding: true));

        void Changed()
        {
            noteTitle = title.Text;
            noteBody = body.Text;
            save.IsEnabled = picker.SelectedIndex >= 0 &&
                !string.IsNullOrWhiteSpace(noteTitle) && !string.IsNullOrWhiteSpace(noteBody);
        }
        picker.SelectionChanged += (_, _) => Changed();
        title.TextChanged += (_, _) => Changed();
        body.TextChanged += (_, _) => Changed();
        Changed();
        if (!journal.Offline) ShowCopy(journal, picker);
    }

    private void ShowCopy(ConnectedJournal journal, ComboBox picker)
    {
        var plan = journal.Transfer;
        var targets = journal.Targets;
        var creating = journal.CreatingFirstSite;
        Heading("transferTitle");
        Text(labels[creating ? "transferInitialize" : "transferInfo"]);
        var kinds = creating ? new[] { "copyToNewSite" } : new[] { "copyToLocal", "copyToServer" };
        foreach (var kind in kinds)
        {
            var preview = Action(kind, () => Refresh(new { kind, siteId = noteSite }));
            preview.IsEnabled = picker.SelectedIndex >= 0;
            picker.SelectionChanged += (_, _) => preview.IsEnabled = picker.SelectedIndex >= 0;
        }
        if (plan == null || plan.SiteId != noteSite) return;
        var start = form.Children.Count;
        Text($"{plan.Site} · {labels[plan.Kind]}");
        Text($"{labels["transferIncoming"]} · {plan.Incoming}");
        Text($"{labels["transferDuplicates"]} · {plan.Duplicates}");
        Text($"{labels["transferConflicts"]} · {plan.Conflicts}");
        if (plan.Completed) Text(labels["transferDone"]);
        else if (plan.Conflicts > 0) Text(labels["transferBlocked"]);
        else if (plan.Proof != null)
        {
            if (plan.CreateSite && !creating) Text(labels["transferCreate"]);
            TransferConfirmation(picker, creating, password =>
                Refresh(new { kind = plan.Kind, siteId = plan.SiteId, proof = plan.Proof, backupPassword = password }));
        }
        RevealPreview(picker, start, () => targets[picker.SelectedIndex].Id == plan.SiteId);
    }

    private void RevealPreview(ComboBox picker, int start, Func<bool> matches, Control? location = null, ComboBox? strain = null)
    {
        var end = form.Children.Count;
        void Updated()
        {
            var show = picker.SelectedIndex >= 0 && matches();
            for (var index = start; index < end; index++)
                form.Children[index].Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        }
        picker.SelectionChanged += (_, _) => Updated();
        if (location is ComboBox bin) bin.SelectionChanged += (_, _) => Updated();
        if (strain != null) strain.SelectionChanged += (_, _) => Updated();
        if (location is TextBox name) name.TextChanged += (_, _) => Updated();
    }

    private void TransferConfirmation(ComboBox? picker, bool creatingSite, Func<string, Task> submit, Control? location = null, ComboBox? strain = null)
    {
        Text(labels["transferReady"]);
        var secret = new PasswordBox { Header = labels["transferPassword"], MaxLength = 256 };
        form.Children.Add(secret);
        var confirm = Action(creatingSite ? "transferConfirmSite" : "transferConfirm", () =>
        {
            var password = secret.Password;
            secret.Password = "";
            return submit(password);
        });
        confirm.IsEnabled = false;
        secret.PasswordChanged += (_, _) => confirm.IsEnabled =
            secret.Password.Length >= 12 && !string.IsNullOrWhiteSpace(secret.Password);
        if (picker != null) picker.SelectionChanged += (_, _) => secret.Password = "";
        if (location is ComboBox bin) bin.SelectionChanged += (_, _) => secret.Password = "";
        if (strain != null) strain.SelectionChanged += (_, _) => secret.Password = "";
        if (location is TextBox name) name.TextChanged += (_, _) => secret.Password = "";
    }

    private void ShowNote(ConnectionState state, JournalItem item)
    {
        form.Children.Add(new Border { Height = 1, Background = message.Foreground, Opacity = 0.2 });
        Text($"{item.Site ?? labels["siteUnavailable"]} · {Timestamp(item.OccurredAt)}");
        if (item.Site != null)
        {
            Text(item.Title);
            Text(item.Body);
            if (item.Error != null) Text(labels[item.Error]);
        }
        if (item.RetryAt is long retry) Text($"{labels["retryAt"]} {Timestamp(retry)}");
        if (!item.Paused) return;
        Task Change(string kind) => Refresh(new { kind, id = item.Id, attempts = item.Attempts });
        if (item.Site != null && item.Error != "draftDamaged") Action("retry", () => Change("retry"));
        Action("discard", () =>
        {
            ResetView();
            Text(labels["discardWarning"]);
            Action("cancel", () => { Directory(state); return Task.CompletedTask; });
            Action("discard", () => Change("discard"));
            return Task.CompletedTask;
        });
    }
}
