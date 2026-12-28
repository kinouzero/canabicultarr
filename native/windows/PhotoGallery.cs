using System;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Canabicultarr.Prototype;

internal sealed partial class SitesWindow
{
    private readonly SemaphoreSlim photoDecoders = new(2);
    private int photoGeneration;
    private bool ShowingPhotos => section is Section.Library or Section.Gallery ||
        (section == Section.Files && photosOnly.IsOn);

    private void DisplayPhotos(LocalRow[] photos)
    {
        var grid = new Grid { ColumnSpacing = 12, RowSpacing = 12, Margin = new Thickness(0, 6, 0, 6) };
        AutomationProperties.SetName(grid, labels["photoLibrary"]);
        foreach (var photo in photos) grid.Children.Add(PhotoTile(photo));
        void Arrange(double width) => ArrangeColumns(grid, Math.Max(1, (int)((width + 12) / 180)));
        Arrange(list.ActualWidth);
        grid.SizeChanged += (_, e) => Arrange(e.NewSize.Width);
        list.Items.Add(grid);
    }

    private FrameworkElement PhotoTile(LocalRow item)
    {
        var generation = photoGeneration;
        var name = item.Title ?? item.Name ?? labels["photo"];
        var label = FileLabel(item) ?? name;
        var busy = new ProgressRing { Width = 24, Height = 24, IsActive = true };
        AutomationProperties.SetName(busy, labels["busy"]);
        var surface = new Grid { Children = { busy } };
        surface.SizeChanged += (_, e) =>
        {
            if (e.NewSize.Width != e.PreviousSize.Width) surface.Height = e.NewSize.Width * 0.75;
        };
        var preview = new Button
        {
            Content = surface, IsEnabled = false, Padding = new Thickness(0), BorderThickness = new Thickness(0),
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            CornerRadius = new CornerRadius(12, 12, 0, 0)
        };
        var actionName = $"{labels["filePreview"]} · {label}";
        AutomationProperties.SetName(preview, actionName);
        ToolTipService.SetToolTip(preview, actionName);
        var export = new Button { Padding = new Thickness(6) };
        IconButton(export, "export", Symbol.Save);
        AutomationProperties.SetName(export, $"{labels["export"]} · {label}");
        export.Click += async (_, _) => await Load(page, token => sites.ExportDocument(item.Id, token));
        var title = FileText(name, title: true);
        title.MaxLines = 1;
        var text = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center, Children = { title } };
        if (item.Title != null && item.Name is { } original && original != name) text.Children.Add(FileText(original));
        var date = DateTimeOffset.FromUnixTimeMilliseconds(item.CreatedAt).LocalDateTime;
        var detail = FileText($"{date:d} · {LocalValues.FileSize(item.ByteCount, labels)}");
        detail.TextWrapping = TextWrapping.Wrap;
        detail.MaxLines = 2;
        text.Children.Add(detail);
        var caption = new Grid { Padding = new Thickness(12), ColumnSpacing = 8, Children = { text, export } };
        caption.ColumnDefinitions.Add(new ColumnDefinition());
        caption.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(export, 1);

        void Unavailable(string key)
        {
            busy.IsActive = false;
            export.IsEnabled = item.Path != null;
            AutomationProperties.SetName(preview, $"{labels[key]} · {label}");
            ToolTipService.SetToolTip(preview, labels[key]);
            surface.Children.Clear();
            surface.Children.Add(new StackPanel
            {
                VerticalAlignment = VerticalAlignment.Center, Spacing = 8, Margin = new Thickness(8),
                Children =
                {
                    BrandIcon(32),
                    new TextBlock { Text = labels["missingFile"], TextAlignment = TextAlignment.Center,
                        TextWrapping = TextWrapping.Wrap, FontSize = 12 }
                }
            });
        }
        async void LoadTile(object sender, RoutedEventArgs args)
        {
            surface.Loaded -= LoadTile;
            if (item.Path == null) { Unavailable("missingFile"); return; }
            // Bound concurrent decodes, including when a search replaces the page mid-load.
            if (closed || generation != photoGeneration) return;
            await photoDecoders.WaitAsync();
            try
            {
                if (closed || generation != photoGeneration) return;
                var source = await ImageToolsPanel.Preview(item.Path, maximum: 384);
                if (closed || generation != photoGeneration) return;
                if (source == null) { Unavailable("photoDamaged"); return; }
                busy.IsActive = false;
                var zoom = RecordCards.Frame(new SymbolIcon(Symbol.ZoomIn));
                zoom.HorizontalAlignment = HorizontalAlignment.Right;
                zoom.VerticalAlignment = VerticalAlignment.Top;
                zoom.Margin = new Thickness(8);
                zoom.Padding = new Thickness(6);
                surface.Children.Clear();
                surface.Children.Add(new Image { Source = source, Stretch = Stretch.Uniform });
                surface.Children.Add(zoom);
                preview.IsEnabled = true;
                preview.Click += async (_, _) =>
                {
                    if (generation == photoGeneration) await ShowPhoto(item.Path, label, item.Id);
                };
            }
            finally { photoDecoders.Release(); }
        }
        surface.Loaded += LoadTile;
        var tile = RecordCards.Frame(new StackPanel { Children = { preview, caption } });
        tile.Padding = new Thickness(0);
        return tile;
    }

    private FrameworkElement JournalPhoto(string? path)
    {
        var generation = photoGeneration;
        var fallback = new SymbolIcon(Symbol.Pictures);
        ToolTipService.SetToolTip(fallback, labels["missingFile"]);
        AutomationProperties.SetName(fallback, labels["missingFile"]);
        var frame = new Grid { Height = 52, Width = 52, CornerRadius = new CornerRadius(8), Children = { fallback } };
        if (path == null) return frame;
        var image = new Image { Stretch = Stretch.UniformToFill };
        AutomationProperties.SetName(image, labels["photo"]);
        async void LoadPreview(object sender, RoutedEventArgs args)
        {
            image.Loaded -= LoadPreview;
            await photoDecoders.WaitAsync();
            try
            {
                if (closed || generation != photoGeneration) return;
                var preview = await ImageToolsPanel.Preview(path, 156);
                if (closed || generation != photoGeneration || preview == null) return;
                fallback.Visibility = Visibility.Collapsed;
                image.Source = preview;
            }
            finally { photoDecoders.Release(); }
        }
        image.Loaded += LoadPreview;
        frame.Children.Add(image);
        return frame;
    }

    private async Task ShowPhoto(string path, string name, string documentId)
    {
        if (closed || active != null || searchTimer.IsEnabled || !ShowingPhotos) return;
        var targetId = section == Section.Library ? context?.Id : null;
        var strain = PickingStrainPhoto;
        var location = GalleryLocation;
        var image = new Image { Stretch = Stretch.Uniform };
        AutomationProperties.SetName(image, name);
        var title = new TextBlock { Text = name, MaxLines = 2, TextWrapping = TextWrapping.Wrap,
            TextTrimming = TextTrimming.CharacterEllipsis, IsTextSelectionEnabled = true };
        ToolTipService.SetToolTip(title, name);
        var busy = new ProgressRing { IsActive = true, Height = 32, Width = 32 };
        AutomationProperties.SetName(busy, labels["busy"]);
        var content = new Grid { Children = { image, busy } };
        var dialog = new ContentDialog
        {
            XamlRoot = Content.XamlRoot, Title = title, Content = content,
            CloseButtonText = labels["close"], DefaultButton = ContentDialogButton.Close
        };
        if (targetId != null)
        {
            dialog.PrimaryButtonText = labels[location != null ? "linkLocationPhoto" : strain ? "linkStrainPhoto" : "linkPhoto"];
            dialog.IsPrimaryButtonEnabled = false;
        }
        void Resize(XamlRoot root, XamlRootChangedEventArgs? args)
        {
            content.Width = Math.Clamp(root.Size.Width - 100, 0, 480);
            content.Height = Math.Clamp(root.Size.Height - 220, 0, 660);
        }
        Resize(dialog.XamlRoot, null);
        var dismissed = false;
        dialog.Opened += async (_, _) =>
        {
            dialog.XamlRoot.Changed += Resize;
            var preview = await ImageToolsPanel.Preview(path, maximum: 1600);
            if (dismissed || closed) return;
            busy.IsActive = false;
            if (preview == null) dialog.Content = labels["missingFile"];
            else
            {
                image.Source = preview;
                dialog.IsPrimaryButtonEnabled = targetId != null;
            }
        };
        dialog.Closing += (_, _) =>
        {
            dismissed = true;
            dialog.XamlRoot.Changed -= Resize;
        };
        if (await ShowDialog(dialog) == ContentDialogResult.Primary && targetId != null && !closed &&
            section == Section.Library && context?.Id == targetId && !searchTimer.IsEnabled)
            await Load(1, token => sites.AttachPhoto(targetId, documentId, token, strain, location), notice: "photoLinked");
    }
}
