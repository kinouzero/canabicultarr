using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private void ShowStock(ConnectionState state, ConnectedStock stock)
    {
        var reported = stock.Availability?.Items.Select(row => row.Id).ToHashSet();
        var remaining = stock.SharedStock.Where(row => reported?.Contains(row.Id) != true).ToArray();
        if (remaining.Length > 0) Heading("sharedBalances");
        foreach (var item in remaining)
            form.Children.Add(RecordCards.Frame(InventoryCards.Item(labels["plantReadOnly"], item.Name, "", selectable: true)));
        if (stock.Availability != null)
            ShowAvailability(stock.Availability, stock.SharedStock.Select(row => row.Id).ToHashSet());
        if (stock.Enabled)
        {
            Heading("serverStock");
            if (stock.Balances == null) Action("loadStock", Refresh);
            else if (stock.Balances.Length == 0) form.Children.Add(RecordCards.Empty(labels["emptyBalances"]));
            else
            {
                StockComposer(stock.Balances, stock.CanCopy, stock.CanUpload,
                    stock.Transfer?.Kind == "copyNewStock" ? null : stock.Transfer);
            }
            if (stock.Transfer is { Kind: "copyNewStock", Completed: true }) Text(labels["transferDone"]);
            if (stock.LocalItems.Length > 0) StockImport(stock);
            if (stock.Truncated) Text(labels["stockLimit"]);
        }
        if (stock.Drafts.Length > 0) Heading("pendingStock");
        foreach (var draft in stock.Drafts)
        {
            StockSummary(draft);
            if (draft.Error != null) Text(labels[draft.Error]);
            if (!draft.Paused) continue;
            if (draft.Version != null) Action("retryStock", () => ConfirmStock(state, draft, true));
            Action("discardStock", () => ConfirmStock(state, draft, false));
        }
    }

    private void ShowAvailability(StockAvailabilityReport report, HashSet<string> readOnly)
    {
        var search = new TextBox { Header = labels["stockSearch"], MaxLength = 240 };
        var depleted = new ToggleButton { Content = $"{labels["stockDepleted"]} · {report.DepletedCount}" };
        var summary = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var results = new StackPanel { Spacing = 12 };
        var previous = new Button { Content = labels["previous"] };
        var next = new Button { Content = labels["next"] };
        var navigation = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { previous, next } };
        var page = 1;

        void Render(int requested)
        {
            var term = search.Text.Trim();
            var rows = report.Items.Where(row => (depleted.IsChecked != true || row.Depleted) &&
                (row.Title.Contains(term, StringComparison.OrdinalIgnoreCase) ||
                 row.Breakdown.Contains(term, StringComparison.OrdinalIgnoreCase))).ToArray();
            var pages = Math.Max(1, (rows.Length + 9) / 10);
            page = Math.Clamp(requested, 1, pages);
            summary.Visibility = rows.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            summary.Text = labels["connectedMatches"]
                .Replace("{count}", rows.Length.ToString()).Replace("{page}", page.ToString())
                .Replace("{pages}", pages.ToString());
            navigation.Visibility = pages > 1 ? Visibility.Visible : Visibility.Collapsed;
            previous.IsEnabled = page > 1;
            next.IsEnabled = page < pages;
            results.Children.Clear();
            if (rows.Length == 0) results.Children.Add(RecordCards.Empty(labels["emptyWorkspace"]));
            foreach (var row in rows.Skip((page - 1) * 10).Take(10))
            {
                var shared = readOnly.Contains(row.Id);
                var (name, amount) = shared ? (row.Title, "") : LocalValues.StockCaption(row.Title);
                var card = InventoryCards.Item(shared ? labels["plantReadOnly"] : labels["balance"], name,
                    amount, row.Breakdown, row.Depleted ? labels["stockDepleted"] : null, row.Depleted, selectable: true);
                results.Children.Add(RecordCards.Frame(card));
            }
        }

        search.TextChanged += (_, _) => Render(1);
        depleted.Click += (_, _) => Render(1);
        previous.Click += (_, _) => Render(page - 1);
        next.Click += (_, _) => Render(page + 1);
        var section = new Expander
        {
            Header = labels["stockReport"], Padding = new Thickness(8),
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Content = new StackPanel
            {
                Spacing = 8,
                Children =
                {
                    new TextBlock { Text = labels["stockVisibleScope"], TextWrapping = TextWrapping.Wrap, Opacity = 0.8 },
                    new TextBlock
                    {
                        Text = $"{labels["stockVisibleItems"]} · {report.Items.Length}   {labels["storagePlaces"]} · {report.LocationCount}",
                        TextWrapping = TextWrapping.Wrap
                    },
                    depleted, search, summary, navigation, results
                }
            }
        };
        section.Expanding += (_, _) => Render(page);
        form.Children.Add(section);
    }

    private void StockSummary(StockDraft draft)
    {
        if (draft.Label == null) return;
        var card = InventoryCards.Item(labels[draft.Kind == "issue" ? "stockOut" : "stockIn"], draft.Label,
            draft.Quantity ?? "", $"{labels["stockPrevious"]} · {draft.Previous}");
        form.Children.Add(RecordCards.Frame(card));
    }

    private ComboBox ImportPicker(string label, StockChoice[] choices, string? id)
    {
        var picker = new ComboBox
        {
            Header = labels[label], HorizontalAlignment = HorizontalAlignment.Stretch,
            ItemsSource = Array.ConvertAll(choices, choice => choice.Name),
            SelectedIndex = Array.FindIndex(choices, choice => choice.Id == id)
        };
        form.Children.Add(picker);
        return picker;
    }

    private void StockImport(ConnectedStock stock)
    {
        Heading("copyNewStock");
        var first = stock.ImportLocations.Length == 0;
        Text(labels[first ? "stockImportFirst" : "stockImportInfo"]);
        if (stock.ImportsTruncated) Text(labels["stockImportLimit"]);
        var plan = stock.Transfer?.Kind == "copyNewStock" ? stock.Transfer : null;
        var item = ImportPicker("stockImportSource", stock.LocalItems, plan?.Id);
        var name = new TextBox { Header = labels["stockImportLocation"], Text = plan?.LocationName ?? "", MaxLength = 240 };
        var location = first ? null : ImportPicker("stockImportLocation", stock.ImportLocations, plan?.LocationId);
        if (first) form.Children.Add(name);
        string? LocationId() => location != null && location.SelectedIndex >= 0
            ? stock.ImportLocations[location.SelectedIndex].Id : null;
        bool Ready() => item.SelectedIndex >= 0 && (first ? !string.IsNullOrWhiteSpace(name.Text) : LocationId() != null);
        var preview = Action("stockUploadPreview", () => Refresh(null, stock: new
        {
            kind = "copyNewStock", id = stock.LocalItems[item.SelectedIndex].Id,
            locationId = LocationId(), locationName = first ? name.Text : null
        }));
        preview.IsEnabled = Ready();
        item.SelectionChanged += (_, _) => preview.IsEnabled = Ready();
        if (location != null) location.SelectionChanged += (_, _) => preview.IsEnabled = Ready();
        else name.TextChanged += (_, _) => preview.IsEnabled = Ready();
        if (plan == null || !Ready()) return;
        StockReport(item, plan, () => Ready() && stock.LocalItems[item.SelectedIndex].Id == plan.Id &&
            (first ? name.Text.Trim() == plan.LocationName : LocationId() == plan.LocationId),
            first ? name : location);
    }

    private void StockComposer(StockBalance[] balances, bool canCopy, bool canUpload, StockTransfer? plan)
    {
        var picker = new ComboBox
        {
            Header = labels["stockTarget"], HorizontalAlignment = HorizontalAlignment.Stretch,
            ItemsSource = Array.ConvertAll(balances, item => item.Label),
            SelectedIndex = Array.FindIndex(balances, row => row.Id == plan?.Id)
        };
        var quantity = new TextBox { Header = labels["quantity"], MaxLength = 13 };
        form.Children.Add(picker);
        Text(labels["stockHint"]);
        form.Children.Add(quantity);

        Task Move(string kind)
        {
            var balance = balances[picker.SelectedIndex];
            return Refresh(null, stock: new { kind, id = balance.Id, version = balance.Version, quantity = quantity.Text });
        }

        var issue = Action("stockOut", () => Move("issue"));
        var receipt = Action("stockIn", () => Move("receipt"));
        void Changed()
        {
            issue.IsEnabled = receipt.IsEnabled = picker.SelectedIndex >= 0 && !string.IsNullOrWhiteSpace(quantity.Text);
        }
        picker.SelectionChanged += (_, _) => Changed();
        quantity.TextChanged += (_, _) => Changed();
        Changed();
        if (!canCopy) return;
        Heading("stockTransferTitle");
        void Preview(string kind, string info, string title)
        {
            Text(labels[info]);
            var preview = Action(title, () =>
            {
                var target = balances[picker.SelectedIndex];
                return Refresh(null, stock: new { kind, id = target.Id, version = target.Version });
            });
            preview.IsEnabled = picker.SelectedIndex >= 0;
            picker.SelectionChanged += (_, _) => preview.IsEnabled = picker.SelectedIndex >= 0;
        }
        Preview("copyToLocal", "stockTransferInfo", "stockTransferPreview");
        if (canUpload) Preview("copyToServer", "stockUploadInfo", "stockUploadPreview");
        if (plan == null || picker.SelectedIndex < 0) return;
        StockReport(picker, plan, () => balances[picker.SelectedIndex].Id == plan.Id);
    }

    private void StockReport(ComboBox picker, StockTransfer plan, Func<bool> matches, Control? location = null)
    {
        var start = form.Children.Count;
        var upload = plan.Kind == "copyToServer";
        if (location == null) Heading(plan.Kind);
        if (plan.Projection != null) Text($"{labels["balance"]} · {plan.Projection}");
        Text($"{labels["stockTransferIncoming"]} · {plan.Incoming}");
        Text($"{labels["stockTransferDuplicates"]} · {plan.Duplicates}");
        if (plan.Completed) Text(labels["transferDone"]);
        else if (plan.Conflict) Text(labels[location != null ? "stockImportConflict" : upload ? "stockUploadBlocked" : "stockTransferBlocked"]);
        else if (plan.Proof == null) Text(labels[upload ? "stockTransferMatched" : "stockTransferCurrent"]);
        else
        {
            if (plan.CreateItem && location == null) Text(labels["stockTransferNew"]);
            TransferConfirmation(picker, false, password => Refresh(null, stock: new
            {
                kind = plan.Kind, id = plan.Id, version = plan.Version, proof = plan.Proof,
                backupPassword = password, locationId = plan.LocationId, locationName = plan.LocationName
            }), location);
        }
        RevealPreview(picker, start, matches, location);
    }

    private Task ConfirmStock(ConnectionState state, StockDraft draft, bool retry)
    {
        ResetView();
        var key = retry ? "retryStock" : "discardStock";
        Text(labels[key + "Warning"]);
        StockSummary(draft);
        Action("cancel", () => { Directory(state); return Task.CompletedTask; });
        Action(key, () => Refresh(null, stock: new
        {
            kind = retry ? "retry" : "discard", id = draft.Id, version = draft.Version, attempts = draft.Attempts
        }));
        return Task.CompletedTask;
    }
}
