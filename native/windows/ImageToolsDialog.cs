using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text.Json;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Graphics.Imaging;
using Windows.Devices.Sensors;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;

namespace Canabicultarr.Prototype;

internal sealed partial class ImageToolsPanel : UserControl
{
    private sealed record Frame(byte[] Pixels, int Width, int Height);
    private readonly Dictionary<string, string> labels;
    private readonly SelectorBar tabs = new();
    private readonly Button pick = new();
    private readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromMilliseconds(750) };
    private LightSensor? sensor;
    private readonly ProgressRing busy = new() { Height = 22, Width = 22, IsActive = false };
    private readonly TextBlock hint = new() { TextWrapping = TextWrapping.Wrap };
    private readonly Image preview = new() { Stretch = Stretch.Uniform };
    private readonly Viewbox photo = new() { Height = 240, Visibility = Visibility.Collapsed };
    private readonly Canvas marks = new() { IsHitTestVisible = false };
    private readonly ContentControl photoControls = new() { HorizontalContentAlignment = HorizontalAlignment.Stretch };
    private readonly StackPanel photos = new() { Spacing = 8 };
    private readonly ToggleSwitch markers = new() { IsOn = true, Visibility = Visibility.Collapsed };
    private readonly TextBlock legend = new() { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
    private readonly StackPanel editor = new() { Spacing = 8, Visibility = Visibility.Collapsed };
    private readonly TextBox plant = new() { MaxLength = 120 };
    private readonly TextBox note = new() { MaxLength = 500, TextWrapping = TextWrapping.Wrap };
    private readonly Button save = new() { IsEnabled = false };
    private readonly StackPanel gallery = new() { Spacing = 8 };
    private sealed record Observation(SoftwareBitmapSource Photo, int Width, int Height, ImageAssessment Report,
        string Name, string Note, DateTimeOffset Saved);
    private readonly List<Observation> saved = [];
    private readonly TextBlock results = new() { TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true, FontSize = 16 };
    private readonly InfoBar issue = new() { Severity = InfoBarSeverity.Warning, IsClosable = false };
    private readonly ContentControl calibration = new()
    {
        Visibility = Visibility.Collapsed, HorizontalContentAlignment = HorizontalAlignment.Stretch
    };
    private readonly StackPanel referenceFields = new() { Spacing = 10 };
    private readonly Action<double> updateReference;
    private Observation? current;
    private bool closed;
    private bool Heads => tabs.SelectedItem == tabs.Items[0];

    internal bool Picking { get; private set; }

    public ImageToolsPanel(Window owner, Dictionary<string, string> labels,
        Dictionary<string, (double Signal, double Value)> references, bool light)
    {
        this.labels = labels;
        tabs.Items.Add(new SelectorBarItem { Text = labels["trichomeTool"], Icon = new SymbolIcon(Symbol.Zoom) });
        tabs.Items.Add(new SelectorBarItem { Text = labels["lightTool"], Icon = new FontIcon { Glyph = "\uE706" } });
        tabs.SelectedItem = tabs.Items[0];
        hint.Text = labels["visualHint"];
        calibration.Content = referenceFields;
        referenceFields.Children.Add(new TextBlock { Text = labels["referenceHint"], TextWrapping = TextWrapping.Wrap });
        updateReference = AddReference("referencePpfd", "estimatePpfd", references);
        timer.Tick += (_, _) => ReadSensor();
        photoControls.Content = photos;
        ConfigurePhotos();
        tabs.SelectionChanged += (_, _) =>
        {
            StopSensor();
            pick.Visibility = Heads ? Visibility.Visible : Visibility.Collapsed;
            photo.Visibility = Heads && current != null ? Visibility.Visible : Visibility.Collapsed;
            photoControls.Visibility = Heads ? Visibility.Visible : Visibility.Collapsed;
            hint.Text = labels[Heads ? "visualHint" : "ambientLightHint"];
            results.Text = "";
            issue.IsOpen = false;
            if (Heads)
            {
                if (current != null) Report(current.Report);
            }
            else
            {
                results.Text = labels["ambientLightWaiting"];
                ReadSensor();
            }
        };
        pick.Content = labels["pickImage"];
        pick.Click += async (_, _) => await Analyze(owner);
        AutomationProperties.SetLiveSetting(results, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        Content = new ScrollViewer
        {
            MaxHeight = 510,
            Content = new StackPanel
            {
                Spacing = 12, Children =
                {
                    tabs, hint,
                    new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { pick, busy } },
                    photo, results, issue, photoControls, calibration
                }
            }
        };
        if (light) tabs.SelectedItem = tabs.Items[1];
        Unloaded += (_, _) =>
        {
            closed = true;
            StopSensor();
            saved.Clear();
            gallery.Children.Clear();
            current = null;
            preview.Source = null;
        };
    }

    private Action<double> AddReference(string key, string output, Dictionary<string, (double Signal, double Value)> references)
    {
        var input = new TextBox
        {
            Header = new TextBlock { Text = labels[key], TextWrapping = TextWrapping.Wrap },
            MaxLength = 32, MinWidth = 72
        };
        AutomationProperties.SetName(input, labels[key]);
        if (references.TryGetValue(key, out var saved)) input.Text = saved.Value.ToString(CultureInfo.CurrentCulture);
        var apply = new Button { Content = labels["setReference"], VerticalAlignment = VerticalAlignment.Bottom };
        var clear = new Button { Content = new SymbolIcon(Symbol.Clear), VerticalAlignment = VerticalAlignment.Bottom };
        AutomationProperties.SetName(apply, labels["setReference"] + " · " + labels[key]);
        AutomationProperties.SetName(clear, labels["clearReference"] + " · " + labels[key]);
        ToolTipService.SetToolTip(clear, labels["clearReference"]);
        var row = new Grid { ColumnSpacing = 8 };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(apply, 1);
        Grid.SetColumn(clear, 2);
        row.Children.Add(input);
        row.Children.Add(apply);
        row.Children.Add(clear);
        var value = new TextBlock { TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true };
        AutomationProperties.SetLiveSetting(value, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        referenceFields.Children.Add(new StackPanel { Spacing = 4, Children = { row, value } });
        var signal = 0d;

        void Display(double level)
        {
            signal = level;
            var validSignal = level > 0 && double.IsFinite(level);
            var hasReference = references.TryGetValue(key, out var sample);
            apply.IsEnabled = validSignal;
            clear.IsEnabled = hasReference;
            var estimate = hasReference && validSignal
                ? Sites.EstimateLight(level, sample.Signal, sample.Value) : double.NaN;
            var text = double.IsFinite(estimate) ? estimate.ToString("G5") : "—";
            value.Text = $"{labels[output]} · {text}";
        }
        apply.Click += (_, _) =>
        {
            if (!double.TryParse(input.Text.Replace(',', '.'), NumberStyles.Float, CultureInfo.InvariantCulture,
                    out var reference) || !double.IsFinite(reference) || reference <= 0)
            {
                value.Text = labels["invalidReference"];
                return;
            }
            references[key] = (signal, reference);
            Display(signal);
        };
        clear.Click += (_, _) =>
        {
            references.Remove(key);
            input.Text = "";
            Display(signal);
        };
        Display(0);
        return Display;
    }

    internal static Task<SoftwareBitmapSource?> Preview(string path, int maximum = 480) =>
        Preview(async () => await Decode(await StorageFile.GetFileFromPathAsync(path), maximum));

    internal static Task<SoftwareBitmapSource?> Preview(byte[] bytes, int maximum, ulong maxPixels) =>
        Preview(async () =>
        {
            using var input = new InMemoryRandomAccessStream();
            await input.WriteAsync(bytes.AsBuffer());
            input.Seek(0);
            return await Decode(input, maximum, maxPixels);
        });

    private static async Task<SoftwareBitmapSource?> Preview(Func<Task<Frame>> read)
    {
        try
        {
            return await DisplaySource(await Task.Run(read));
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException or
            InvalidOperationException or NotSupportedException or ArgumentException or COMException)
        {
            return null;
        }
    }

    private static async Task<SoftwareBitmapSource> DisplaySource(Frame frame)
    {
        using var bitmap = SoftwareBitmap.CreateCopyFromBuffer(frame.Pixels.AsBuffer(), BitmapPixelFormat.Rgba8,
            frame.Width, frame.Height, BitmapAlphaMode.Straight);
        using var display = SoftwareBitmap.Convert(bitmap, BitmapPixelFormat.Bgra8, BitmapAlphaMode.Premultiplied);
        var image = new SoftwareBitmapSource();
        await image.SetBitmapAsync(display);
        return image;
    }

    private static async Task<Frame> Decode(StorageFile file, int maximum = 1280)
    {
        using var input = await file.OpenReadAsync();
        return await Decode(input, maximum);
    }

    private static async Task<Frame> Decode(IRandomAccessStream input, int maximum, ulong maxPixels = 64_000_000)
    {
        if (input.Size is 0 or > 32 * 1024 * 1024) throw new InvalidDataException();
        var decoder = await BitmapDecoder.CreateAsync(input);
        var pixelCount = (ulong)decoder.PixelWidth * decoder.PixelHeight;
        if (pixelCount == 0 || pixelCount > maxPixels) throw new InvalidDataException();
        var scale = Math.Min(1, (double)maximum / Math.Max(decoder.PixelWidth, decoder.PixelHeight));
        var transform = new BitmapTransform
        {
            ScaledWidth = (uint)Math.Max(1, Math.Round(decoder.PixelWidth * scale)),
            ScaledHeight = (uint)Math.Max(1, Math.Round(decoder.PixelHeight * scale))
        };
        using var bitmap = await decoder.GetSoftwareBitmapAsync(BitmapPixelFormat.Rgba8, BitmapAlphaMode.Straight,
            transform, ExifOrientationMode.RespectExifOrientation, ColorManagementMode.ColorManageToSRgb);
        var pixels = new byte[bitmap.PixelWidth * bitmap.PixelHeight * 4];
        bitmap.CopyToBuffer(pixels.AsBuffer());
        return new Frame(pixels, bitmap.PixelWidth, bitmap.PixelHeight);
    }

    private void StopSensor()
    {
        timer.Stop();
        sensor = null;
        calibration.Visibility = Visibility.Collapsed;
        updateReference(0);
    }

    private void ReadSensor()
    {
        if (closed || Heads) return;
        try
        {
            sensor ??= LightSensor.GetDefault();
            var reading = sensor?.GetCurrentReading();
            if (reading is not null && double.IsFinite(reading.IlluminanceInLux) && reading.IlluminanceInLux >= 0)
            {
                var lux = reading.IlluminanceInLux;
                results.Text = $"{labels["ambientLightLux"]} · {lux:G6}";
                calibration.Visibility = Visibility.Visible;
                updateReference(lux);
                if (!timer.IsEnabled) timer.Start();
                return;
            }
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or UnauthorizedAccessException or
            NotSupportedException or IOException)
        {
            // Access can be revoked while the tab is visible.
        }
        StopSensor();
        results.Text = "";
        issue.Message = labels["ambientLightUnavailable"];
        issue.IsOpen = true;
    }

    private void ConfigurePhotos()
    {
        photo.Child = new Grid { Children = { preview, marks } };
        markers.Header = labels["toolMarkers"];
        markers.Toggled += (_, _) => ShowMarkers();
        legend.Text = labels["toolLegend"];
        photos.Children.Add(markers);
        photos.Children.Add(legend);
        photos.Children.Add(new TextBlock { Text = labels["toolGallery"], FontSize = 17 });
        photos.Children.Add(new TextBlock { Text = labels["toolGalleryInfo"], TextWrapping = TextWrapping.Wrap });
        plant.Header = labels["toolPlant"];
        note.Header = labels["toolNote"];
        plant.TextChanged += (_, _) => save.IsEnabled = !string.IsNullOrWhiteSpace(plant.Text);
        save.Content = labels["toolSave"];
        save.Click += (_, _) =>
        {
            if (current == null || saved.Count >= 5 || string.IsNullOrWhiteSpace(plant.Text)) return;
            current = current with { Name = plant.Text.Trim(), Note = note.Text.Trim(), Saved = DateTimeOffset.Now };
            saved.Insert(0, current);
            RefreshGallery();
        };
        editor.Children.Add(plant);
        editor.Children.Add(note);
        editor.Children.Add(save);
        photos.Children.Add(editor);
        photos.Children.Add(gallery);
    }

    private void ShowMarkers()
    {
        var visible = markers.IsOn && current?.Report.Heads.Length > 0;
        marks.Visibility = legend.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
    }

    private void Display(Observation? entry)
    {
        current = entry;
        preview.Source = entry?.Photo;
        photo.Visibility = entry == null ? Visibility.Collapsed : Visibility.Visible;
        marks.Children.Clear();
        markers.Visibility = entry?.Report.Heads.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        ShowMarkers();
        issue.IsOpen = false;
        results.Text = "";
        if (entry != null)
        {
            if (entry.Name.Length != 0) plant.Text = entry.Name;
            note.Text = entry.Note;
            preview.Width = marks.Width = entry.Width;
            preview.Height = marks.Height = entry.Height;
            var weight = Math.Max(1, Math.Max(entry.Width, entry.Height) / 300.0);
            foreach (var head in entry.Report.Heads)
            {
                var ring = new Microsoft.UI.Xaml.Shapes.Ellipse
                {
                    Width = head.Radius * 2,
                    Height = head.Radius * 2,
                    Stroke = new SolidColorBrush(DesktopPalette.Rgb(head.Rgb)),
                    StrokeThickness = weight
                };
                Canvas.SetLeft(ring, head.X - head.Radius);
                Canvas.SetTop(ring, head.Y - head.Radius);
                marks.Children.Add(ring);
            }
            Report(entry.Report);
        }
        RefreshGallery();
    }

    private void RefreshGallery()
    {
        gallery.Children.Clear();
        var editable = current != null && current.Name.Length == 0;
        editor.Visibility = editable && saved.Count < 5 ? Visibility.Visible : Visibility.Collapsed;
        if (editable && saved.Count == 5)
            gallery.Children.Add(new TextBlock { Text = labels["toolFull"], TextWrapping = TextWrapping.Wrap });
        foreach (var group in saved.GroupBy(item => item.Name))
        {
            gallery.Children.Add(new TextBlock { Text = group.Key, TextWrapping = TextWrapping.Wrap });
            foreach (var entry in group)
            {
                var thumb = new Image { Source = entry.Photo, Width = 60, Height = 60, Stretch = Stretch.Uniform };
                var stage = entry.Report.Stage.Length == 0 ? "unknownStage" : entry.Report.Stage;
                var text = new TextBlock { Text = $"{entry.Saved:g} · {labels[stage]}\n{entry.Note}",
                    TextWrapping = TextWrapping.Wrap, MaxWidth = 210 };
                var select = new Button { Content = new StackPanel
                    { Orientation = Orientation.Horizontal, Spacing = 8, Children = { thumb, text } } };
                select.Click += (_, _) => Display(entry);
                var remove = new Button { Content = labels["toolForget"] };
                remove.Click += (_, _) =>
                {
                    saved.Remove(entry);
                    if (entry == current) Display(null); else RefreshGallery();
                };
                gallery.Children.Add(select);
                gallery.Children.Add(remove);
            }
        }
    }

    private void Report(ImageAssessment report)
    {
        var stage = string.IsNullOrEmpty(report.Stage) ? "unknownStage" : report.Stage;
        results.Text = $"{labels[stage]} · {labels.GetValueOrDefault(report.Quality, labels["photoInsufficient"])}\n" +
            $"{labels["clearHeads"]} {report.Clear} · {labels["milkyHeads"]} {report.Milky}\n" +
            $"{labels["amberHeads"]} {report.Amber} · {labels["unknownHeads"]} {report.Unknown}";
        issue.Message = labels.GetValueOrDefault(report.Issue, "");
        issue.IsOpen = issue.Message.Length != 0;
    }

    private async Task Analyze(Window pickerOwner)
    {
        if (closed || busy.IsActive || !Heads) return;
        tabs.IsEnabled = pick.IsEnabled = photoControls.IsEnabled = false;
        busy.IsActive = true;
        try
        {
            var picker = new FileOpenPicker();
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(pickerOwner));
            foreach (var type in new[] { ".jpg", ".jpeg", ".png", ".webp" }) picker.FileTypeFilter.Add(type);
            StorageFile? file;
            Picking = true;
            try { file = await picker.PickSingleFileAsync(); }
            finally { Picking = false; }
            if (file == null || closed) return;
            results.Text = "";
            issue.IsOpen = false;
            var loaded = await Task.Run(() => Decode(file));
            if (closed) return;
            var image = await DisplaySource(loaded);
            if (closed) return;
            var report = await Task.Run(() => Sites.AnalyzeImage(loaded.Pixels, loaded.Width, loaded.Height, true));
            if (closed) return;
            Display(new Observation(image, loaded.Width, loaded.Height, report, "", "", DateTimeOffset.Now));
            AutomationProperties.SetName(preview, labels["photo"]);
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException or COMException or InvalidOperationException or
            ArgumentException or UnauthorizedAccessException or NotSupportedException or JsonException or DllNotFoundException or
            EntryPointNotFoundException or BadImageFormatException)
        {
            if (closed) return;
            Display(null);
            results.Text = "";
            issue.Message = labels["photoError"];
            issue.IsOpen = true;
        }
        finally
        {
            if (!closed)
            {
                busy.IsActive = false;
                tabs.IsEnabled = pick.IsEnabled = photoControls.IsEnabled = true;
            }
        }
    }
}
