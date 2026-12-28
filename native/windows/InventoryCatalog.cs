using System;
using System.Collections.Generic;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly TextBox inventorySearch = new() { MaxLength = 240 };
    private readonly ToggleButton addItem = new() { Content = new SymbolIcon(Symbol.Add) };
    private readonly ToggleButton lowStock = new();
    private readonly Grid inventoryTools = new() { ColumnSpacing = 12, RowSpacing = 12 };
    private readonly StackPanel inventoryActions = new() { Orientation = Orientation.Horizontal, Spacing = 8 };
    private long? displayedMovementCount;
    private readonly ContentControl stockSummary = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };

    private Grid InventoryTools()
    {
        BindSearch(inventorySearch, Section.Inventory, "stockSearch");
        AutomationProperties.SetName(addItem, labels["createItem"]);
        ToolTipService.SetToolTip(addItem, labels["createItem"]);
        addItem.Click += (_, _) =>
        {
            editor.Visibility = action.Visibility = addItem.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
            if (addItem.IsChecked == true) name.Focus(FocusState.Programmatic);
        };
        lowStock.Content = labels["lowStock"];
        lowStock.Click += (_, _) => _ = Load(1);
        inventoryActions.Children.Add(lowStock);
        void Shortcut(string key, Symbol icon, string screen)
        {
            var button = new Button();
            IconButton(button, key, icon);
            button.Click += async (_, _) => await OpenWorkspace(new WorkspaceDialog(this, sites, labels, screen, ""));
            inventoryActions.Children.Add(button);
        }
        Shortcut("storagePlaces", Symbol.MapPin, "places");
        Shortcut("stockReport", Symbol.ViewAll, "stockPeriods");
        Shortcut("stockStrains", Symbol.Library, "stockStrains");
        var reset = new Button();
        IconButton(reset, "clearFilters", Symbol.Clear);
        reset.Click += (_, _) =>
        {
            inventorySearch.Text = "";
            lowStock.IsChecked = false;
            _ = Load(1);
        };
        inventoryActions.Children.Add(reset);
        inventoryTools.ColumnDefinitions.Add(new ColumnDefinition());
        inventoryTools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        inventoryTools.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        inventoryTools.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        inventoryActions.HorizontalAlignment = HorizontalAlignment.Right;
        inventoryTools.Children.Add(inventorySearch);
        inventoryTools.Children.Add(inventoryActions);
        inventoryTools.SizeChanged += (_, e) =>
        {
            var stacked = e.NewSize.Width < 600;
            Grid.SetColumnSpan(inventorySearch, stacked ? 2 : 1);
            Grid.SetColumn(inventoryActions, stacked ? 0 : 1);
            Grid.SetColumnSpan(inventoryActions, stacked ? 2 : 1);
            Grid.SetRow(inventoryActions, stacked ? 1 : 0);
            inventoryTools.RowSpacing = stacked ? 12 : 0;
        };
        return inventoryTools;
    }

    private FrameworkElement InventoryItem(LocalRow item, bool summary = false)
    {
        string Quantity(long value) => LocalValues.Quantity(value, item, labels["stockPiece"]);
        var facts = new List<string>();
        if (item.Place is { Length: > 0 }) facts.Add($"{labels["stockPreferred"]} · {item.Place}");
        if (item.Minimum is long minimum) facts.Add($"{labels["stockMinimum"]} · {Quantity(minimum)}");
        var state = item.LowStock ? labels["lowStock"] : item.Balance == 0 ? labels["stockDepleted"] : null;
        var kind = item.Kind ?? "stockGeneral";
        var card = InventoryCards.Item(InventoryCards.TypeName(kind, labels.GetValueOrDefault(kind, labels["stockGeneral"])),
            summary ? labels["balance"] : item.Name ?? "", Quantity(item.Balance), string.Join(Environment.NewLine, facts), state, item.LowStock);
        var edit = new Button();
        IconButton(edit, "edit", Symbol.Edit);
        AutomationProperties.SetName(edit, $"{labels["edit"]} · {item.Name}");
        edit.Click += async (_, _) => await OpenWorkspace(new WorkspaceDialog(this, sites, labels, "item", item.Id));
        edit.HorizontalAlignment = HorizontalAlignment.Right;
        if (summary) card.Children.Add(edit);
        else
        {
            var move = new Button
            {
                Content = new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 8,
                    Children = { new SymbolIcon(Symbol.Switch), new TextBlock { Text = labels["serverStockMovement"] } }
                }
            };
            AutomationProperties.SetName(move, $"{labels["serverStockMovement"]} · {item.Name}");
            move.Click += (_, _) => OpenRecord(Section.Movements, item);
            move.HorizontalAlignment = HorizontalAlignment.Left;
            var actions = new Grid { Children = { move, edit } };
            card.Children.Add(actions);
        }
        return RecordCards.Frame(card);
    }

    private void DisplayStockHistory(StockSnapshot snapshot, WorkspaceRow[] rows)
    {
        displayedMovementCount = snapshot.MovementCount;
        context = snapshot.Item;
        heading.Text = context.Name;
        quantity.Header = $"{labels["quantity"]} · {(context.Unit == "piece" ? labels["stockPiece"] : context.Unit)}";
        stockSummary.Content = InventoryItem(context, summary: true);
        stockSummary.Visibility = Visibility.Visible;
        foreach (var row in rows)
        {
            var card = RecordCards.Frame(InventoryCards.Movement(row, labels.GetValueOrDefault(row.Label, row.Label)));
            card.Margin = new Thickness(0, 6, 0, 6);
            list.Items.Add(card);
        }
    }
}
