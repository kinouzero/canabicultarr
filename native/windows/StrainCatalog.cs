using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private static readonly (string Value, string Key)[] strainOrders =
        [("name", "sortName"), ("recent", "sortNewest"), ("oldest", "sortOldest")];
    private readonly StackPanel strainTools = new() { Spacing = 8 };
    private readonly TextBox strainSearch = new() { MaxLength = 120 };
    private readonly ComboBox strainOrder = new();
    private readonly TextBlock strainTotal = new();
    private readonly Button allStrains = new();
    private readonly Grid strainFilter = new() { ColumnSpacing = 8, Visibility = Visibility.Collapsed };
    private readonly TextBlock filteredStrain = new()
    {
        VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis
    };
    private (string Id, string Name)? strainScope;
    private readonly Button openStrain = new();
    private readonly HyperlinkButton strainLink = new()
    {
        Padding = new Thickness(0), HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Left
    };
    private readonly ContentPresenter plantTraits = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };

    private StackPanel StrainTools()
    {
        AutomationProperties.SetName(strainOrder, labels["sortStrains"]);
        strainOrder.ItemsSource = strainOrders.Select(order => labels[order.Key]).ToArray();
        strainOrder.SelectedIndex = 0;
        strainOrder.SelectionChanged += (_, _) =>
        {
            if (section == Section.Strains && strainOrder.SelectedIndex >= 0) _ = Load(1);
        };
        strainTools.Children.Add(Pair(strainSearch, strainOrder));
        strainTools.Children.Add(strainTotal);
        return strainTools;
    }

    private void SetStrainScope((string Id, string Name)? strain = null)
    {
        strainScope = strain;
        strainFilter.Visibility = strain == null ? Visibility.Collapsed : Visibility.Visible;
        filteredStrain.Text = strain?.Name ?? "";
        ToolTipService.SetToolTip(filteredStrain, strain?.Name);
    }

    private Grid StrainPicker(TextBox strain)
    {
        var search = new TextBox { MaxLength = 120, PlaceholderText = labels["searchStrains"] };
        AutomationProperties.SetName(search, labels["searchStrains"]);
        var results = new ListView { MaxHeight = 220, SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = true };
        AutomationProperties.SetName(results, labels["strains"]);
        var summary = new TextBlock { TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
        var previous = new Button();
        var next = new Button();
        IconButton(previous, "previous", Symbol.Back);
        IconButton(next, "next", Symbol.Forward);
        var paging = new Grid { ColumnSpacing = 8 };
        paging.ColumnDefinitions.Add(new ColumnDefinition());
        paging.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        paging.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(previous, 1);
        Grid.SetColumn(next, 2);
        paging.Children.Add(summary);
        paging.Children.Add(previous);
        paging.Children.Add(next);
        var picker = new Flyout { Content = new StackPanel { Spacing = 8, Width = 280, Children = { search, results, paging } } };
        var choose = new Button { Flyout = picker, VerticalAlignment = VerticalAlignment.Bottom };
        IconButton(choose, "searchStrains", Symbol.Find);
        var number = 1;
        CancellationTokenSource? activeSearch = null;
        async Task Query(int requested, bool typing = false)
        {
            activeSearch?.Cancel();
            using var request = new CancellationTokenSource();
            activeSearch = request;
            var terms = search.Text.Trim();
            results.ItemsSource = null;
            previous.IsEnabled = next.IsEnabled = false;
            summary.Text = labels["busy"];
            try
            {
                if (typing) await Task.Delay(240, request.Token);
                var result = await Task.Run(() => sites.Strains(requested, terms, request.Token));
                if (closed || request.IsCancellationRequested) return;
                if (result.Error != null)
                {
                    summary.Text = labels.GetValueOrDefault(result.Error, labels["storageUnavailable"]);
                    return;
                }
                number = requested;
                results.ItemsSource = result.Data.Select(row => row.Name).ToArray();
                previous.IsEnabled = number > 1;
                next.IsEnabled = result.HasNext;
                summary.Text = result.Data.Length == 0 ? labels["emptyStrains"] : $"{labels["strains"]} · {result.StrainCount:N0}";
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or
                DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
            {
                if (!closed && !request.IsCancellationRequested) summary.Text = labels["storageUnavailable"];
            }
            finally { if (activeSearch == request) activeSearch = null; }
        }
        picker.Opened += async (_, _) =>
        {
            search.Focus(FocusState.Keyboard);
            search.SelectAll();
            await Query(1);
        };
        picker.Closed += (_, _) => activeSearch?.Cancel();
        search.TextChanged += async (_, _) => await Query(1, typing: true);
        previous.Click += async (_, _) => await Query(number - 1);
        next.Click += async (_, _) => await Query(number + 1);
        results.ItemClick += (_, args) =>
        {
            if (args.ClickedItem is not string name) return;
            strain.Text = name;
            picker.Hide();
        };
        var row = new Grid { ColumnSpacing = 8 };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.Children.Add(strain);
        Grid.SetColumn(choose, 1);
        row.Children.Add(choose);
        return row;
    }

    private async Task OpenStrain(string? selectedId = null)
    {
        if (closed || active != null) return;
        if (section == Section.Plants)
        {
            parents.Push((section, context, page));
            Navigate(Section.Strains, context, 1);
            return;
        }
        // Reopening a stale editor must always use the latest revision, even on an older search page.
        var id = selectedId ?? context?.StrainId;
        if (id == null) return;
        using var request = new CancellationTokenSource();
        active = request;
        SetBusy(true);
        LocalResult result;
        try
        {
            result = await Task.Run(() => sites.Strain(id, request.Token));
            if (closed || Failed(result)) return;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or
            DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            if (!closed) Error("storageUnavailable");
            return;
        }
        finally
        {
            active = null;
            if (!closed) SetBusy(false);
        }
        await EditStrain(result.Data.Single());
    }

    private static string? LocalYield(string? text) =>
        decimal.TryParse(text, NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var value)
            ? value.ToString("0.##", CultureInfo.CurrentCulture) : text;

    private void AddTraits(StackPanel card, StrainTraits traits)
    {
        RecordCards.Traits(card, labels, [traits.Classification, traits.IsF1 ? "f1" : null,
            traits.IsTriploid ? "triploid" : null, traits.SeedType]);
        if (section != Section.Strains) return;
        var numbers = new List<string>();
        if (traits.Thc != null) numbers.Add($"{labels["thc"]} {traits.Thc}");
        if (traits.Cbd != null) numbers.Add($"{labels["cbd"]} {traits.Cbd}");
        if (traits.TheoreticalYield != null) numbers.Add($"{LocalYield(traits.TheoreticalYield)} g/m²");
        if (numbers.Count > 0)
            card.Children.Add(new TextBlock { Text = string.Join(" · ", numbers), TextWrapping = TextWrapping.Wrap });
        if (traits.Lineage != null)
            card.Children.Add(new TextBlock { Text = $"{labels["lineage"]} · {traits.Lineage}", TextTrimming = TextTrimming.CharacterEllipsis, Opacity = 0.8 });
    }

    private async Task EditStrain(LocalRow? current, Dictionary<string, long>? versions = null)
    {
        if (active != null || closed) return;
        var batch = versions != null;
        var saved = current?.Traits ?? new StrainTraits();
        TextBox Field(string key, string? value, int limit = 2000, bool multiline = false) => new()
        {
            Header = labels[key], Text = value ?? "", MaxLength = limit, AcceptsReturn = multiline,
            MinHeight = multiline ? 80 : 32, MaxHeight = multiline ? 180 : double.PositiveInfinity,
            TextWrapping = multiline ? TextWrapping.Wrap : TextWrapping.NoWrap
        };
        ComboBox Choice(string key, string? value, params string[] choices)
        {
            var field = new ComboBox { Header = labels[key], HorizontalAlignment = HorizontalAlignment.Stretch };
            if (batch) field.Items.Add(new ComboBoxItem { Content = labels["keepValue"] });
            field.Items.Add(new ComboBoxItem { Content = labels[batch ? "clearValue" : "unspecified"], Tag = batch ? "" : null });
            foreach (var choice in choices)
                field.Items.Add(new ComboBoxItem { Content = labels["trait_" + choice], Tag = choice });
            field.SelectedIndex = Array.IndexOf(choices, value) + 1;
            return field;
        }
        ComboBox Flag(string key) => new()
        {
            Header = labels[key], HorizontalAlignment = HorizontalAlignment.Stretch,
            Items = { labels["keepValue"], labels["yes"], labels["no"] }, SelectedIndex = 0
        };
        var name = Field("strain", current?.Name, 120);
        var classification = Choice("classification", saved.Classification, "indica", "sativa", "hybrid");
        var seed = Choice("seedType", saved.SeedType, "feminized", "regular", "auto");
        var f1 = new ToggleSwitch { Header = labels["trait_f1"], IsOn = saved.IsF1 };
        var triploid = new ToggleSwitch { Header = labels["trait_triploid"], IsOn = saved.IsTriploid };
        var batchTriploid = Flag("trait_triploid");
        var batchF1 = Flag("trait_f1");
        var thc = Field("thc", saved.Thc, 120);
        var cbd = Field("cbd", saved.Cbd, 120);
        var harvest = Field("theoreticalYield", LocalYield(saved.TheoreticalYield), 11);
        var lineage = Field("lineage", saved.Lineage);
        var aroma = Field("aroma", saved.Aroma, multiline: true);
        var effects = Field("reportedEffects", saved.ReportedEffects, multiline: true);
        var notes = Field("notes", saved.Notes, multiline: true);
        var link = Field("sourceUrl", saved.SourceUrl);

        var tabs = new SelectorBar();
        var summary = new SelectorBarItem { Text = labels["overview"], Icon = new SymbolIcon(Symbol.Library) };
        var details = new SelectorBarItem { Text = labels["notes"], Icon = new SymbolIcon(Symbol.Read) };
        tabs.Items.Add(summary);
        tabs.Items.Add(details);
        tabs.SelectedItem = summary;
        var basics = new StackPanel
        {
            Spacing = 10, Children = { Pair(classification, seed, 340),
                batch ? Pair(batchTriploid, batchF1, 340) : Pair(triploid, f1, 300), Pair(thc, cbd, 300), harvest }
        };
        var extra = new StackPanel
        {
            Spacing = 10, Visibility = Visibility.Collapsed, Children = { lineage, aroma, effects, link }
        };
        tabs.SelectionChanged += (_, _) =>
        {
            basics.Visibility = tabs.SelectedItem == summary ? Visibility.Visible : Visibility.Collapsed;
            extra.Visibility = tabs.SelectedItem == details ? Visibility.Visible : Visibility.Collapsed;
        };
        var fields = new StackPanel { Spacing = 10, Children = { tabs, basics, extra } };
        if (versions != null)
        {
            fields.Children.Insert(0, new TextBlock { Text = labels["strainBatchHint"], TextWrapping = TextWrapping.Wrap });
            var choices = new Dictionary<string, ComboBox>
            {
                ["classification"] = classification, ["seedType"] = seed, ["isTriploid"] = batchTriploid, ["isF1"] = batchF1
            };
            var texts = new Dictionary<string, TextBox>
            {
                ["thc"] = thc, ["cbd"] = cbd, ["theoreticalYield"] = harvest, ["lineage"] = lineage,
                ["aroma"] = aroma, ["reportedEffects"] = effects, ["sourceUrl"] = link
            };
            await EditSelectedStrains(fields, versions, choices, texts);
            return;
        }
        basics.Children.Insert(0, name);
        extra.Children.Insert(3, notes);
        (string Name, StrainTraits Traits) Draft() => (name.Text, new StrainTraits(
            (classification.SelectedItem as ComboBoxItem)?.Tag as string,
            (seed.SelectedItem as ComboBoxItem)?.Tag as string,
            triploid.IsOn, f1.IsOn, thc.Text, cbd.Text, harvest.Text, lineage.Text, aroma.Text, effects.Text, notes.Text, link.Text));
        Task<LocalResult> Save()
        {
            var draft = Draft();
            return Task.Run(() => sites.SaveStrain(current, draft.Name, draft.Traits, CancellationToken.None));
        }
        (string Label, Func<bool> HasChanges, Action Open)? shortcut = null;
        if (current?.Name is { } strainName && parents.TryPeek(out var source) &&
            source.Section == Section.Plants && source.Context != null)
        {
            var initial = Draft();
            shortcut = (labels["catalogViewPlants"], () => Draft() != initial, () =>
            {
                parents.Pop();
                galleryDetail = null;
                SetFilters();
                SetStrainScope((current.Id, strainName));
                Navigate(Section.Plants, source.Context, 1);
            });
        }
        if (!await SaveDialog(current == null ? "addStrain" : "editStrain", fields, Save, shortcut: shortcut)) return;
        if (current != null && current.Id == strainScope?.Id) SetStrainScope((current.Id, name.Text.Trim()));
        if (current == null)
        {
            strainSearch.Text = "";
            searchTimer.Stop();
        }
        await Load(current == null ? 1 : page);
    }

    private async Task EditSelectedStrains(StackPanel fields, Dictionary<string, long> versions,
        Dictionary<string, ComboBox> choices, Dictionary<string, TextBox> texts)
    {
        var conflict = false;
        Action? refreshSave = null;
        void Validate(Action<bool> enable)
        {
            void Refresh() => enable(!conflict && (choices.Values.Any(box => box.SelectedIndex > 0) ||
                texts.Values.Any(box => !string.IsNullOrWhiteSpace(box.Text))));
            refreshSave = Refresh;
            foreach (var box in choices.Values) box.SelectionChanged += (_, _) => Refresh();
            foreach (var box in texts.Values) box.TextChanged += (_, _) => Refresh();
            Refresh();
        }
        async Task<LocalResult> Save()
        {
            var changes = new Dictionary<string, object>();
            foreach (var (key, box) in choices)
            {
                if (box.SelectedIndex <= 0) continue;
                changes[key] = box.SelectedItem is ComboBoxItem choice ? choice.Tag : box.SelectedIndex == 1;
            }
            foreach (var (key, box) in texts)
                if (box.Text.Trim() is { Length: > 0 } value) changes[key] = value;
            var result = await Task.Run(() => sites.BatchStrains(versions, changes, CancellationToken.None));
            conflict = result.Error == "strainBatchConflict";
            refreshSave?.Invoke();
            return result;
        }
        if (await SaveDialog("editStrains", fields, Save, versions.Count, Validate))
            await Load(page, notice: "strainsSaved");
        else if (conflict && !closed) await Load(page);
    }
}
