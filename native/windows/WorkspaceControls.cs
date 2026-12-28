using System;
using System.Collections.Generic;
using System.Linq;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private readonly List<(WorkspaceField Field, Control Editor, Func<string> Read)> inputs = [];

    private string RecordDetails(StackPanel panel, WorkspaceRow row, WorkspaceCard card)
    {
        var id = row.Id[(row.Id.IndexOf(':') + 1)..];
        var summary = new List<string>();
        panel.Children.Add(RecordCards.Title(row.Name, id));
        void Line(string? value, bool emphasis = false)
        {
            if (string.IsNullOrWhiteSpace(value)) return;
            panel.Children.Add(new TextBlock
            {
                Text = value, TextWrapping = TextWrapping.Wrap, FontWeight = emphasis ? FontWeights.SemiBold : FontWeights.Normal
            });
            summary.Add(value);
        }
        void Fact(string key, string? value)
        {
            if (!string.IsNullOrWhiteSpace(value)) Line($"{labels[key]} · {value}");
        }
        if (row.Screen == "serverLocation")
        {
            Line(string.Join(" · ", new[] { Label(row.Label), row.Detail }.Where(value => value.Length > 0)));
            Fact("plants", card.PlantCount?.ToString("N0"));
            if (row.Label == "serverSite") Fact("serverRooms", card.RoomCount?.ToString("N0"));
            if (row.Label != "serverZone") Fact("serverZones", card.ZoneCount?.ToString("N0"));
        }
        else
        {
            if (card.Strain != row.Name) Line(card.Strain);
            summary.Add(RecordCards.Traits(panel, labels, card.Traits.Select(key => key["trait_".Length..])));
            if (row.Screen == "serverStrain")
            {
                Line(Label(row.Badge), true);
                Fact("thc", card.Thc);
                Fact("cbd", card.Cbd);
                Fact("theoreticalYield", card.Yield);
                Fact("stockForStrain", card.SeedStock);
            }
            else
            {
                Line(card.Location ?? row.Detail);
                var stage = string.IsNullOrWhiteSpace(card.StageName) ? Label(row.Badge) : card.StageName;
                summary.Add(RecordCards.Stage(panel, labels, row.Badge, stage, card.Since, card.Due ?? row.At,
                    card.LastWatering, card.Day));
                if (card.WateringDue == true) Line(labels["connectedWatering"], true);
            }
        }
        return string.Join(" · ", summary.Where(value => value.Length > 0));
    }

    private int ShowStockSummary(WorkspaceRow[] rows)
    {
        if (current.Screen != "serverItem" || rows is not [
            { Label: "serverItemType", Screen: "" } kind,
            { Label: "serverStockUnit", Screen: "" } unit,
            { Label: "serverStockQuantity", Screen: "" } quantity, ..]) return 0;

        var facts = $"{Label(unit.Label)} · {Label(unit.Badge)}";
        var count = 3;
        if (rows.Length > count && rows[count] is { Label: "serverStockThreshold", Screen: "" } threshold)
        {
            facts += $"{Environment.NewLine}{Label(threshold.Label)} · {threshold.Detail}";
            count++;
        }
        var state = Label(quantity.Badge);
        if (quantity.Warning)
            state = state.Length == 0 ? labels["lowStock"] : $"{state} · {labels["lowStock"]}";
        body.Children.Add(RecordCards.Frame(InventoryCards.Item(
            InventoryCards.TypeName(kind.Badge, Label(kind.Badge)), labels["balance"], quantity.Detail,
            facts, state, quantity.Warning)));
        return count;
    }

    private FrameworkElement Row(WorkspaceRow row)
    {
        if (row.Screen == "serverItem" && row.Label.StartsWith("serverType", StringComparison.Ordinal))
        {
            var (sku, amount) = LocalValues.StockCaption(row.Detail);
            var card = InventoryCards.Item(InventoryCards.TypeName(row.Label, Label(row.Label)), row.Name, amount,
                sku.Length == 0 ? null : $"{labels["serverSku"]} · {sku}", Label(row.Badge), row.Warning);
            return RowButton(row, card, Label(row.Label), row.Name, row.Detail, Label(row.Badge));
        }
        if (row.At is long timestamp && (row.Screen == "serverStockMovement" ||
            current.Screen == "stockMovements" && row.Label is "stockIn" or "stockOut"))
        {
            var movement = InventoryCards.Movement(row, Label(row.Label));
            if (row.Screen.Length == 0) return RecordCards.Frame(movement);
            return RowButton(row, movement, Label(row.Label), row.Name, row.Detail,
                DateTimeOffset.FromUnixTimeMilliseconds(timestamp).LocalDateTime.ToString("g"));
        }
        var name = row.ActiveStrainCount?.ToString("N0") ?? row.Name;
        var title = row.DailyActivity?.LocalizedDay ??
            string.Join(" · ", new[] { Label(row.Label), name }.Where(text => text.Length > 0));
        var detail = row.LocalizedDetail(labels);
        var date = row.At is long millis ? DateTimeOffset.FromUnixTimeMilliseconds(millis).LocalDateTime.ToString("g") : "";
        var record = row.Screen is "serverPlant" or "serverStrain" or "serverLocation" ? row.Card : null;
        var details = new StackPanel { Spacing = record == null ? 3 : 8 };
        var thumbnail = connection != null && row.Thumbnail is { Length: > 0 and <= 32_768 } data ? data : null;
        if (record != null && thumbnail != null) details.Children.Add(Thumbnail(thumbnail, cover: true));
        if (record == null && title.Length > 0 && row.DailyActivity == null)
            details.Children.Add(new TextBlock { Text = title, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap });
        if (record != null)
        {
            detail = RecordDetails(details, row, record);
            date = "";
        }
        else if (row.StockComparison is { } stock)
        {
            void StockBar(string key, string amount, double fraction)
            {
                var text = $"{labels[key]} · {amount}";
                details.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap });
                var bar = new ProgressBar { Maximum = 1, Value = fraction };
                AutomationProperties.SetAccessibilityView(bar, Microsoft.UI.Xaml.Automation.Peers.AccessibilityView.Raw);
                details.Children.Add(bar);
            }
            StockBar("stockPeriodWithdrawn", detail, stock.WithdrawnBar);
            StockBar("stockCurrentBalance", stock.Balance, stock.BalanceBar);
            detail = $"{labels["stockPeriodWithdrawn"]} · {detail} · {labels["stockCurrentBalance"]} · {stock.Balance}";
        }
        else if (detail.Length > 0)
            details.Children.Add(new TextBlock { Text = detail, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = row.Screen.Length == 0 });
        if (row.ReadingTrend is { Length: > 0 and <= 32 } trend)
            details.Children.Add(ReadingTrend(trend));
        if (row.ActivePlantShare is { Total: > 0 } share)
        {
            var progress = new ProgressBar
            {
                Maximum = share.Total, Value = share.Active, Margin = new Thickness(0, 4, 0, 0)
            };
            AutomationProperties.SetName(progress, $"{title} · {detail}");
            details.Children.Add(progress);
        }
        var summary = "";
        if (row.LocationCounts is { } counts)
            details.Children.Add(CountSummary(out summary,
                ("plants", counts.Total, false), ("filterActive", counts.Active, false),
                ("planned", counts.Planned, false), ("locationDue", counts.Due, counts.Due > 0)));
        else if (row.DeadlineCounts is { } deadlines)
            details.Children.Add(CountSummary(out summary,
                ("overdue", deadlines.Overdue, deadlines.Overdue > 0), ("connectedWeek", deadlines.Upcoming, false)));
        else if (row.StageDistribution is { Length: > 0 } stages)
            details.Children.Add(StageSummary(stages, out summary));
        else if (row.DailyActivity is { } day)
            details.Children.Add(ActivitySummary(day, title, out summary));
        var overdue = row.Warning && row.Screen == "plant" && row.At != null;
        var warningLabel = row.Warning ? labels[overdue ? "overdue" : "warning"] : "";
        if (date.Length > 0)
            details.Children.Add(new TextBlock
            {
                Text = overdue ? $"{warningLabel} · {date}" : date, FontSize = 12, Opacity = 0.8, TextWrapping = TextWrapping.Wrap
            });
        var content = new Grid { ColumnSpacing = 8 };
        void Part(FrameworkElement child, bool expand = false)
        {
            Grid.SetColumn(child, content.ColumnDefinitions.Count);
            content.ColumnDefinitions.Add(new ColumnDefinition { Width = expand ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
            content.Children.Add(child);
        }
        var purge = connection == null && row.Screen == "purgeLocalReadings";
        if (purge || row.Warning)
        {
            var warning = new FontIcon { Glyph = purge ? "\uE74D" : "\uE7BA", FontSize = 18 };
            var label = purge ? labels["purgeLocalReadings"] : warningLabel;
            AutomationProperties.SetName(warning, label);
            ToolTipService.SetToolTip(warning, label);
            Part(warning);
        }
        if (record == null && thumbnail != null)
            Part(Thumbnail(thumbnail));
        Part(details, true);
        if (record == null && row.Badge.Length > 0)
            Part(new TextBlock
            {
                Text = Label(row.Badge), FontWeight = FontWeights.SemiBold, MaxWidth = 110, FontSize = 12,
                VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap
            });
        if (row.Screen.Length == 0)
            return new Border { Child = content, Padding = new Thickness(4, 6, 4, 6) };
        if (record == null) Part(new FontIcon { Glyph = "\uE76C", FontSize = 12 });
        return RowButton(row, content, warningLabel, title, detail, summary, date, record == null ? Label(row.Badge) : "");
    }

    private Button RowButton(WorkspaceRow row, FrameworkElement content, params string[] parts)
    {
        var button = new Button
        {
            Content = content, Padding = new Thickness(12, 10, 12, 10), CornerRadius = new CornerRadius(8),
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        AutomationProperties.SetName(button, string.Join(" · ", parts.Where(text => text.Length > 0)));
        button.Click += async (_, _) =>
        {
            if (active != null || debounce.IsEnabled) return;
            if (connection == null && row.Screen is "sitePhotos" or "roomPhotos" or "zonePhotos")
            {
                PhotoGallery = new LocalRow { Id = row.Id, Name = subject.Text, Operation = row.Screen };
                dialog.Hide();
                return;
            }
            var draft = inputs.Select(input => (input.Field, Value: input.Read()))
                .Where(input => input.Field.Value != input.Value)
                .ToDictionary(input => input.Field.Key, input => input.Value);
            var route = new Route(row.Screen, row.Id);
            if (row.Screen == "entryFile")
            {
                if (!LocalValues.LocalEntryFile(connection != null, current.Screen, row))
                {
                    ShowError("fileUnavailable", keepReport: true);
                    return;
                }
                route = route with { EntryFile = row };
            }
            if (current.Screen == "findWateringProduct" && row.Screen == "newWateringProduct" &&
                parents.TryPeek(out var add) && add.Draft?.TryGetValue("dose", out var dose) == true)
                route = route with { Draft = new() { ["dose"] = dose } };
            parents.Push(current with { Draft = equipment == null ? draft : null });
            await Load(route);
        };
        return button;
    }

    private string FieldTitle(WorkspaceField field) =>
        string.IsNullOrEmpty(field.Subject) ? Label(field.Label) : $"{field.Subject} · {Label(field.Label)}";

    private void ResetEquipmentConfirmation()
    {
        if (equipment != null && inputs.FirstOrDefault(input => input.Field.Key == "confirm").Editor is ToggleSwitch confirm)
            confirm.IsOn = false;
    }

    private void BindEquipmentSelection(EquipmentSelection selection, int index)
    {
        var choices = inputs.Where(input => input.Editor is ToggleSwitch && input.Field.Key != "confirm")
            .Select(input => (input.Field.Key, Toggle: (ToggleSwitch)input.Editor)).ToArray();
        var count = new TextBlock { TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
        var pageChoice = new CheckBox { Content = labels["selectPage"], IsEnabled = choices.Length > 0 };
        var clear = new Button { Content = labels["clearEquipmentSelection"] };
        var actions = new Grid { ColumnSpacing = 8 };
        actions.ColumnDefinitions.Add(new ColumnDefinition());
        actions.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(clear, 1);
        actions.Children.Add(pageChoice);
        actions.Children.Add(clear);
        body.Children.Insert(index, new StackPanel { Spacing = 4, Children = { count, actions } });

        var refreshing = false;
        void Refresh(bool accepted)
        {
            refreshing = true;
            ResetEquipmentConfirmation();
            foreach (var (key, toggle) in choices) toggle.IsOn = selection.Contains(key);
            pageChoice.IsChecked = selection.PageSelected;
            clear.IsEnabled = selection.Count > 0;
            count.Text = $"{labels["selectedEquipment"]} · {selection.Count}/50" +
                (selection.Hidden > 0 ? $" · {labels["equipmentHiddenSelection"]} · {selection.Hidden}" : "");
            if (!accepted) error.Message = labels["equipmentSelectionLimit"];
            error.IsOpen = !accepted;
            dialog.IsPrimaryButtonEnabled = CanSubmit;
            refreshing = false;
        }

        foreach (var choice in choices)
            choice.Toggle.Toggled += (_, _) =>
            {
                if (!refreshing)
                    Refresh(selection.TrySetPage(choices.Where(item => item.Toggle.IsOn).Select(item => item.Key)));
            };
        pageChoice.Click += (_, _) => Refresh(selection.TrySetPage(pageChoice.IsChecked == true
            ? choices.Select(item => item.Key) : []));
        clear.Click += (_, _) => { selection.Clear(); Refresh(true); };
        Refresh(true);
    }

    private void BindHarvestWeight()
    {
        if (inputs.SingleOrDefault(input => input.Field.Key == "harvestWeightGrams").Editor is not TextBox weight ||
            inputs.SingleOrDefault(input => input.Field.Key == "stage").Editor is not ComboBox picker) return;

        void Update()
        {
            var required = picker.SelectedItem is ComboBoxItem { Tag: "maturation" };
            weight.Visibility = required ? Visibility.Visible : Visibility.Collapsed;
            if (!required) weight.Text = "";
        }
        picker.SelectionChanged += (_, _) => Update();
        Update();
    }

    private void AddField(WorkspaceField field, string initial)
    {
        if ((current.Screen is "lifecycle" or "guestTransition") && field.Key == "harvestWeightGrams")
            field = field with { Required = true };
        var title = FieldTitle(field);
        var header = title + (field.Required ? " *" : "");
        Control editor;
        Func<string> read;
        switch (field.Kind)
        {
            case "password":
                var password = new PasswordBox { Header = header, MaxLength = 2048 };
                editor = password;
                read = () => password.Password;
                break;
            case "photo":
                if (connection == null || current.Screen != "serverUploadImage") return;
                editor = PhotoPicker(header);
                read = () => "";
                break;
            case "sections":
                (editor, read) = SectionPicker(field, initial);
                break;
            case "toggle":
                var toggle = new ToggleSwitch { Header = header, IsOn = initial == "true" };
                if (LocalValues.IsConfirmation(field.Key) || IsStrainBatch || (connection != null && field.Key.StartsWith("plant_", StringComparison.Ordinal)))
                    toggle.Toggled += (_, _) =>
                    {
                        if (IsStrainBatch) dialog.PrimaryButtonText = StrainBatchLabel();
                        dialog.IsPrimaryButtonEnabled = CanSubmit;
                    };
                editor = toggle;
                read = () => toggle.IsOn ? "true" : "false";
                break;
            case "choice":
                var empty = labels[current.Screen == "repot" && field.Key is "stage" or "pot" ? "keepValue" : "unspecified"];
                var picker = new ComboBox { Header = header, PlaceholderText = empty };
                if (!field.Required && !field.Options.Any(option => option.Value == ""))
                    picker.Items.Add(new ComboBoxItem { Content = empty, Tag = "" });
                foreach (var option in field.Options)
                    picker.Items.Add(new ComboBoxItem { Content = option.Caption(labels), Tag = option.Value });
                picker.SelectedItem = picker.Items.Cast<ComboBoxItem>().FirstOrDefault(item => (string)item.Tag == initial);
                if (IsStrainBatch || field is { Key: "previous", Required: true })
                    picker.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = CanSubmit;
                editor = picker;
                read = () => (picker.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
                break;
            default:
                var notes = field.Kind == "notes";
                var text = new TextBox
                {
                    Header = header, Text = initial, AcceptsReturn = notes,
                    TextWrapping = notes ? TextWrapping.Wrap : TextWrapping.NoWrap
                };
                if (field.Kind == "number") text.InputScope = SitesWindow.NumberScope(field.UsesDigits());
                if (notes) text.MinHeight = 88;
                if (IsStrainBatch) text.TextChanged += (_, _) => dialog.IsPrimaryButtonEnabled = CanSubmit;
                editor = text;
                read = () => text.Text;
                break;
        }
        editor.HorizontalAlignment = HorizontalAlignment.Stretch;
        AutomationProperties.SetName(editor, title);
        AutomationProperties.SetIsRequiredForForm(editor, field.Required);
        inputs.Add((field, editor, read));
        body.Children.Add(editor);
    }

    private Dictionary<string, string>? ReadFields()
    {
        var values = new Dictionary<string, string>();
        foreach (var (field, editor, read) in inputs)
        {
            var value = IsStrainBatch ? read().Trim() : read();
            var missing = field.Kind == "photo" ? photo == null :
                field.Required && editor.Visibility == Visibility.Visible && string.IsNullOrWhiteSpace(value);
            if (missing || field.Kind == "number" && !LocalValues.TryWorkspaceNumber(value, out value, field.UsesDigits()))
            {
                error.Message = FieldTitle(field) + " · " + labels[missing ? "required" : "invalidRequest"];
                error.IsOpen = true;
                editor.Focus(FocusState.Programmatic);
                editor.StartBringIntoView();
                return null;
            }
            values.Add(field.Key, value);
        }
        equipment?.IncludeHidden(values);
        return values;
    }
}
