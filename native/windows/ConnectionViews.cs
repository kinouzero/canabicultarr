using System;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private enum Section { Journal, Photos, Files, Inventory, Account }

    private readonly SelectorBar tabs = new() { Visibility = Visibility.Collapsed };
    private readonly Button reload = new() { Visibility = Visibility.Collapsed };
    private readonly Button workspace = new() { Visibility = Visibility.Collapsed, HorizontalAlignment = HorizontalAlignment.Stretch };
    private readonly Grid layout = new();
    private ConnectionState? current;
    private Section Selected => tabs.SelectedItem?.Tag is Section tab ? tab : Section.Journal;

    private void ConfigureLayout()
    {
        foreach (var (section, label) in new[]
        {
            (Section.Journal, "journal"), (Section.Photos, "photosTab"),
            (Section.Files, "filesTab"), (Section.Inventory, "inventory"), (Section.Account, "accountTab")
        })
            tabs.Items.Add(NativeTab.Create(label, labels[label], section));
        tabs.SelectedItem = tabs.Items[0];
        tabs.SelectionChanged += async (_, _) =>
        {
            if (busy || current == null || tabs.Visibility != Visibility.Visible) return;
            bool needsData = Selected switch
            {
                Section.Photos => current.Media?.Plants == null,
                Section.Files => current.Media?.Results == null,
                Section.Inventory => current.Stock is { Enabled: true, Balances: null },
                _ => false
            };
            if (needsData && current.Journal?.Offline == false) await Run(Refresh);
            else Directory(current);
        };

        workspace.Content = labels["connectedWorkspace"];
        workspace.Click += async (_, _) => await OpenWorkspace();
        reload.Content = new SymbolIcon(Symbol.Refresh);
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(reload, labels["refresh"]);
        ToolTipService.SetToolTip(reload, labels["refresh"]);
        reload.Click += async (_, _) => await Run(Refresh);
        var status = new Grid { ColumnSpacing = 8 };
        status.ColumnDefinitions.Add(new ColumnDefinition());
        status.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        status.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(tools, 1);
        Grid.SetColumn(reload, 2);
        message.VerticalAlignment = VerticalAlignment.Center;
        status.Children.Add(message);
        status.Children.Add(tools);
        status.Children.Add(reload);
        var header = new StackPanel { Spacing = 8, Margin = new Thickness(0, 0, 0, 12) };
        header.Children.Add(tabs);
        header.Children.Add(status);
        header.Children.Add(workspace);
        scroll.Content = form;
        scroll.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        Grid.SetRow(scroll, 1);
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        layout.RowDefinitions.Add(new RowDefinition());
        layout.Children.Add(header);
        layout.Children.Add(scroll);
        Content = layout;
        Resize(XamlRoot);
    }

    private void Resize(XamlRoot root, XamlRootChangedEventArgs? args = null)
    {
        layout.Width = Math.Clamp(root.Size.Width - 100, 0, 480);
        // Keep the tabs in place when switching between long and short forms.
        layout.Height = tabs.Visibility == Visibility.Visible
            ? Math.Clamp(root.Size.Height - 220, 150, 540) : double.NaN;
    }

    private void ResetView()
    {
        current = null;
        workspace.Visibility = tabs.Visibility = reload.Visibility = Visibility.Collapsed;
        layout.Height = double.NaN;
        form.Children.Clear();
        scroll.ChangeView(null, 0, null, true);
    }

    private void ClearAccount()
    {
        ResetView();
        session = null;
        references.Clear();
        fileSearch = "";
        plantBrowser = new();
        strainBrowser = new(false);
        locationBrowser = new(true);
        ClearNote();
        tabs.SelectedItem = tabs.Items[0];
    }

    private Task Refresh() => Selected switch
    {
        Section.Photos => Transfer(new { kind = "gallery" }),
        Section.Files => Transfer(new { kind = "findFiles", search = fileSearch }),
        Section.Inventory when current?.Stock?.Enabled == true => Refresh(null, stock: new { kind = "load" }),
        _ => Refresh(null)
    };

    private void Directory(ConnectionState state)
    {
        form.Children.Clear();
        scroll.ChangeView(null, 0, null, true);
        current = state;
        var connected = state.Error == null && state.Journal != null && state.Media != null;
        if (!connected || state.Media?.Plants is not { Length: > 0 }) plantBrowser = new();
        else
        {
            plantBrowser.RefreshScope(state.Media);
            if (Selected != Section.Photos) plantBrowser.Selection(state.Media.Plants);
        }
        if (!connected || state.Media?.Strains is not { Length: > 0 }) strainBrowser = new(false);
        else if (Selected != Section.Photos) strainBrowser.Selection(state.Media.Strains);
        if (!connected || state.Media?.Locations is not { Length: > 0 }) locationBrowser = new(true);
        else if (Selected != Section.Photos) locationBrowser.Selection(state.Media.Locations);
        tabs.Items[(int)Section.Inventory].Visibility = state.Stock == null ? Visibility.Collapsed : Visibility.Visible;
        if (state.Stock == null && Selected == Section.Inventory) tabs.SelectedItem = tabs.Items[0];
        tabs.Visibility = connected ? Visibility.Visible : Visibility.Collapsed;
        workspace.Visibility = state.CanOpenWorkspace ? Visibility.Visible : Visibility.Collapsed;
        reload.Visibility = Visibility.Visible;
        Resize(XamlRoot);
        var pending = ConnectedStatus.Pending(state, labels);
        message.Text = pending;
        if ((state.Error ?? state.Issue) is string issue)
            message.Text = connected ? $"{pending}\n{labels[issue]}" : labels[issue];

        if (connected && state.Journal!.Offline && Selected is Section.Photos or Section.Files or Section.Inventory)
            Text(labels["offlineJournal"]);
        switch (connected ? Selected : Section.Account)
        {
            case Section.Journal: ShowJournal(state, state.Journal!); break;
            case Section.Photos: ShowPhotos(state, state.Media!); break;
            case Section.Inventory: ShowStock(state, state.Stock!); break;
            case Section.Files: ShowFiles(state, state.Media!); break;
            case Section.Account:
                Text(state.Origin);
                Text($"{labels["expiry"]} · {state.ExpiresAt.LocalDateTime:g}");
                Action("disconnect", () => Confirm(state, false));
                Action("forget", () => Confirm(state, true));
                if (state.Error != null) return;
                Heading("connectedSites");
                if (state.Truncated) Text(labels["truncatedSites"]);
                if (state.Sites.Length == 0) Text(labels["serverEmpty"]);
                foreach (var site in state.Sites) Text(site);
                break;
        }
    }
}
