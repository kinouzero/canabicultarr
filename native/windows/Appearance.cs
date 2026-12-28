using System;
using System.Collections.Generic;
using System.Reflection;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly DisplayPreferences preferences;
    private readonly DesktopPalette palette;
    private readonly Button about = new();
    private Task<AppUpdate>? updateCheck;

    private ElementTheme PreferredTheme => preferences.Theme.Value switch
    {
        "dark" => ElementTheme.Dark, "light" => ElementTheme.Light, _ => ElementTheme.Default
    };

    private async Task<ContentDialogResult> ShowDialog(ContentDialog dialog)
    {
        var shell = (FrameworkElement)Content;
        dialog.RequestedTheme = shell.RequestedTheme;
        if (preferences.Language.InitialIndex != 0) dialog.Language = shell.Language;
        return await dialog.ShowAsync();
    }

    private async Task<bool> ConfirmAction(string key, string message, string? details)
    {
        var confirm = new ContentDialog
        {
            XamlRoot = Content.XamlRoot, Title = labels[key],
            Content = new TextBlock { Text = $"{message}\n{details}", TextWrapping = TextWrapping.Wrap },
            PrimaryButtonText = labels[key], CloseButtonText = labels["cancel"],
            DefaultButton = ContentDialogButton.Close
        };
        return await ShowDialog(confirm) == ContentDialogResult.Primary;
    }

    internal Button DeviceTools(Func<string, Task> open)
    {
        var menu = new MenuFlyout();
        foreach (var (key, icon) in new (string, IconElement)[]
        {
            ("trichomeTool", new SymbolIcon(Symbol.Zoom)), ("lightTool", new FontIcon { Glyph = "\uE706" }),
            ("bleTitle", new SymbolIcon(Symbol.Find)), ("aboutNative", new SymbolIcon(Symbol.Help))
        })
        {
            var item = new MenuFlyoutItem { Text = labels[key], Icon = icon };
            item.Click += async (_, _) => await open(key);
            menu.Items.Add(item);
        }
        var button = new Button { Flyout = menu, Content = labels["nativeTools"] };
        return button;
    }

    private async Task ShowTool(string key)
    {
        var dialog = new ContentDialog
        {
            XamlRoot = Content.XamlRoot, Title = labels[key], CloseButtonText = labels["close"]
        };
        dialog.Content = ToolPanel(key, dialog, lightReferences);
        await ShowDialog(dialog);
    }

    internal FrameworkElement ToolPanel(string key, ContentDialog dialog,
        Dictionary<string, (double Signal, double Value)> references) => key switch
    {
        "bleTitle" => new SensorPanel(labels),
        "aboutNative" => AboutPanel(dialog),
        _ => new ImageToolsPanel(this, labels, references, key == "lightTool")
    };

    private FrameworkElement AboutPanel(ContentDialog dialog)
    {
        var shell = (FrameworkElement)Content;
        var version = typeof(App).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        var info = AppUpdate.Installed(version);
        if (info.Length == 0) info = labels["nativePreview"];
        var releases = new HyperlinkButton
        {
            Content = labels["nativeReleases"], Padding = new Thickness(0, 4, 0, 4),
            NavigateUri = new Uri("https://github.com/kinouzero/canabicultarr/releases")
        };
        var check = new Button
        {
            Content = new TextBlock { Text = labels["nativeCheckUpdate"], TextWrapping = TextWrapping.Wrap }
        };
        AutomationProperties.SetName(check, labels["nativeCheckUpdate"]);
        var result = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        AutomationProperties.SetLiveSetting(result, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        check.Click += async (_, _) =>
        {
            check.IsEnabled = false;
            result.Visibility = Visibility.Visible;
            result.Text = labels["nativeCheckingUpdate"];
            // The user can close and reopen About while the engine is still checking.
            if (updateCheck is not { IsCompleted: false }) updateCheck = Task.Run(() => Sites.CheckUpdate(version));
            var update = await updateCheck;
            if (closed || !check.IsLoaded) return;
            result.Text = labels[update.Status];
            if (!string.IsNullOrEmpty(update.Latest))
                result.Text += $"\n{labels["serverAboutLatest"]} · {update.Latest}";
            check.IsEnabled = true;
        };
        Grid.SetColumn(releases, 1);
        var error = new InfoBar { Severity = InfoBarSeverity.Error, Message = labels["modeWriteError"], IsClosable = false };
        ComboBox Picker(string key, DisplayPreferences.IChoice choice, string[] options, Action apply)
        {
            var picker = new ComboBox
            {
                Header = labels[key], HorizontalAlignment = HorizontalAlignment.Stretch,
                ItemsSource = Array.ConvertAll(options, name => labels[name]), SelectedIndex = choice.Index
            };
            AutomationProperties.SetName(picker, labels[key]);
            picker.SelectionChanged += (_, _) =>
            {
                if (picker.SelectedIndex < 0 || picker.SelectedIndex == choice.Index) return;
                error.IsOpen = !choice.Save(picker.SelectedIndex);
                if (error.IsOpen) picker.SelectedIndex = choice.Index;
                else apply();
            };
            return picker;
        }
        var restart = new TextBlock { Text = labels["appLanguageRestart"], TextWrapping = TextWrapping.Wrap };
        void ShowRestart() => restart.Visibility = preferences.Language.Index == preferences.Language.InitialIndex
            ? Visibility.Collapsed : Visibility.Visible;
        ShowRestart();
        var presets = Picker("appPalette", preferences.Palette,
            ["paletteBotanical", "paletteOcean", "paletteTerracotta", "paletteSlate", "paletteCustom"],
            () => palette.Apply(preferences.Palette));
        var edit = new Button { Content = labels["paletteEdit"] };
        var content = new StackPanel
        {
            Spacing = 12,
            Children =
            {
                new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 12, Children =
                    {
                        BrandIcon(44),
                        new StackPanel { Children =
                        {
                            new TextBlock { Text = Title, FontSize = 18 },
                            new TextBlock { Text = labels["nativeVersion"] + " · " + info, TextWrapping = TextWrapping.Wrap }
                        } }
                    }
                },
                new TextBlock { Text = labels["nativeComponents"] },
                new TextBlock { Text = "WinUI 3 · Kotlin Multiplatform · SQLDelight · SQLite",
                    TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true },
                new TextBlock { Text = labels["nativeUpdateHint"], TextWrapping = TextWrapping.Wrap },
                new Grid
                {
                    ColumnSpacing = 12,
                    ColumnDefinitions = { new ColumnDefinition(), new ColumnDefinition { Width = GridLength.Auto } },
                    Children = { check, releases }
                },
                result,
                Picker("appLanguage", preferences.Language, ["appLanguageSystem", "appLanguageEnglish", "appLanguageFrench"], ShowRestart),
                restart,
                Picker("appearance", preferences.Theme, ["themeSystem", "themeLight", "themeDark"],
                    () => dialog.RequestedTheme = shell.RequestedTheme = PreferredTheme),
                presets, edit, error
            }
        };
        var viewer = new ScrollViewer { Content = content, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        edit.Click += (_, _) =>
        {
            error.IsOpen = false;
            viewer.Content = PaletteEditor(() =>
            {
                presets.SelectedIndex = preferences.Palette.Index;
                viewer.Content = content;
                edit.Focus(FocusState.Programmatic);
            });
            viewer.ChangeView(null, 0, null, true);
        };
        return viewer;
    }
}
