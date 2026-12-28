using System;
using System.IO;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private static readonly string StartServer = Path.Combine(ProfileDirectory, "open-server");
    private readonly TextBlock activeHost = new() { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
    private readonly TextBlock preferenceError = new() { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
    private readonly Button backup = new();
    private bool hosting;

    internal void RememberServer(bool connected)
    {
        try
        {
            if (connected && !File.Exists(StartServer))
            {
                Directory.CreateDirectory(ProfileDirectory);
                using var marker = new FileStream(StartServer, FileMode.CreateNew, FileAccess.Write);
            }
            else if (!connected && File.Exists(StartServer)) File.Delete(StartServer);
            preferenceError.Visibility = Visibility.Collapsed;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            preferenceError.Visibility = Visibility.Visible;
        }
    }

    private static Image BrandIcon(double size)
    {
        var image = new Image { Width = size, Height = size, VerticalAlignment = VerticalAlignment.Center };
        void Update()
        {
            var asset = image.ActualTheme == ElementTheme.Dark ? "app-192.png" : "app-192-light.png";
            image.Source = new BitmapImage(new Uri("ms-appx:///branding/" + asset));
        }
        image.Loaded += (_, _) => Update();
        image.ActualThemeChanged += (_, _) => Update();
        return image;
    }

    private void ConfigureModes(Grid local)
    {
        var panel = new StackPanel { Padding = new Thickness(20), Spacing = 16, MaxWidth = 620 };
        panel.Children.Add(BrandIcon(64));
        panel.Children.Add(new TextBlock
        {
            Text = labels["modeTitle"], FontSize = 26, TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap
        });
        var picker = new ScrollViewer { Content = panel, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        // A theme resource follows both the user's app preference and Windows high contrast.
        var shell = (Grid)Microsoft.UI.Xaml.Markup.XamlReader.Load(
            "<Grid xmlns='http://schemas.microsoft.com/winfx/2006/xaml/presentation' Background='{ThemeResource ApplicationPageBackgroundThemeBrush}'/>");
        shell.RequestedTheme = PreferredTheme;
        if (preferences.Language.InitialIndex != 0) shell.Language = System.Globalization.CultureInfo.CurrentCulture.Name;
        if (preferences.Theme.ReadError || preferences.Language.ReadError || preferences.Palette.ReadError)
            preferenceError.Visibility = Visibility.Visible;
        shell.Children.Add(local);
        shell.Children.Add(picker);

        void Choose(bool choosing)
        {
            local.Visibility = choosing ? Visibility.Collapsed : Visibility.Visible;
            picker.Visibility = choosing ? Visibility.Visible : Visibility.Collapsed;
        }

        void OpenLocal(bool host)
        {
            RememberServer(false);
            hosting = host;
            Choose(false);
            if (host && section != Section.Sites)
                rootTabs.SelectedItem = rootTabs.Items[0];
            else
                Navigate(section, null, page);
        }

        void Option(Symbol symbol, string title, string help, RoutedEventHandler click)
        {
            var text = new StackPanel { Spacing = 6 };
            text.Children.Add(new TextBlock { Text = labels[title], FontSize = 19, TextWrapping = TextWrapping.Wrap });
            text.Children.Add(new TextBlock { Text = labels[help], TextWrapping = TextWrapping.Wrap, Opacity = 0.85 });
            var content = new Grid { ColumnSpacing = 16 };
            content.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            content.ColumnDefinitions.Add(new ColumnDefinition());
            content.Children.Add(new SymbolIcon(symbol));
            Grid.SetColumn(text, 1);
            content.Children.Add(text);
            var button = new Button
            {
                Content = content, Padding = new Thickness(16), HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Stretch
            };
            AutomationProperties.SetName(button, labels[title]);
            AutomationProperties.SetHelpText(button, labels[help]);
            button.Click += click;
            panel.Children.Add(button);
        }

        settings.Click += (_, _) => Choose(true);
        Option(Symbol.Home, "modeLocal", "modeLocalHelp", (_, _) => OpenLocal(false));
        Option(Symbol.Link, "server", "modeServerHelp", async (_, _) => await ShowDialog(new ConnectionDialog(this, sites, labels)));
        Option(Symbol.Share, "modeHost", "modeHostHelp", async (_, _) =>
        {
            if (sharing.Running) await ShowSharing(sharedSite);
            else OpenLocal(true);
        });
        panel.Children.Add(activeHost);
        backup.Content = labels["backupOpen"];
        backup.Click += async (_, _) => await ShowDialog(new BackupDialog(this, sites, labels));
        panel.Children.Add(new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 12, Children = { backup, DeviceTools(ShowTool) }
        });
        panel.Children.Add(new TextBlock { Text = labels["modeHint"], TextWrapping = TextWrapping.Wrap, Opacity = 0.8 });
        preferenceError.Text = labels["modeWriteError"];
        panel.Children.Add(preferenceError);

        var remote = File.Exists(StartServer);
        var choose = remote || !File.Exists(Path.Combine(ProfileDirectory, "profile.sqlite"));
        Choose(choose);
        if (remote)
        {
            async void Restore(object sender, RoutedEventArgs args)
            {
                shell.Loaded -= Restore;
                await ShowDialog(new ConnectionDialog(this, sites, labels));
            }
            shell.Loaded += Restore;
        }
        Content = shell;
        if (!choose) Navigate(Section.Sites, null, 1);
    }
}
