using System;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private static Image Thumbnail(string encoded, bool cover = false)
    {
        var image = new Image
        {
            Width = cover ? double.NaN : 56, Height = cover ? 144 : 56,
            Stretch = cover ? Stretch.Uniform : Stretch.UniformToFill
        };
        image.Loaded += async (_, _) =>
        {
            if (image.Source != null) return;
            try
            {
                image.Source = await ImageToolsPanel.Preview(Convert.FromBase64String(encoded), 160, 160 * 160);
                if (image.Source == null) image.Visibility = Visibility.Collapsed;
            }
            catch (FormatException) { image.Visibility = Visibility.Collapsed; }
        };
        return image;
    }

    private Button PhotoPicker(string title)
    {
        var preview = new Image { Height = 210, Stretch = Stretch.Uniform, Visibility = Visibility.Collapsed };
        body.Children.Add(preview);
        body.Children.Add(new TextBlock { Text = labels["serverPhotoHint"], TextWrapping = TextWrapping.Wrap });
        var pick = new Button { Content = title };
        pick.Click += async (_, _) =>
        {
            if (connection == null || !Ready || readingPhoto) return;
            readingPhoto = true;
            pick.IsEnabled = back.IsEnabled = dialog.IsPrimaryButtonEnabled = false;
            try
            {
                var data = await connection.PickAttachment(allowPdf: false);
                if (closed || data == null) return;
                error.IsOpen = false;
                var source = await ImageToolsPanel.Preview(data, 640, 16_000_000);
                if (closed) return;
                if (source == null) throw new InvalidDataException();
                preview.Source = source;
                preview.Visibility = Visibility.Visible;
                photo = data;
            }
            catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException or COMException)
            {
                if (closed) return;
                photo = null;
                preview.Source = null;
                preview.Visibility = Visibility.Collapsed;
                error.Message = labels[ex is InvalidDataException ? "serverPhotoHint" : "storageUnavailable"];
                error.IsOpen = true;
            }
            finally
            {
                readingPhoto = false;
                if (!closed)
                {
                    pick.IsEnabled = back.IsEnabled = true;
                    dialog.IsPrimaryButtonEnabled = CanSubmit;
                }
            }
        };
        return pick;
    }
}
