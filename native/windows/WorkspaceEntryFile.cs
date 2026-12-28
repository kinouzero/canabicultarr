using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Data.Pdf;
using Windows.Storage.Streams;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private InMemoryRandomAccessStream? entryInput;
    private PdfDocument? entryPdf;

    private void ClearEntryPreview()
    {
        entryPdf = null;
        entryInput?.Dispose();
        entryInput = null;
    }

    private async Task PreviewEntry(WorkspaceRow row, int number, CancellationToken token)
    {
        try
        {
            ImageSource? source = null;
            if (entryPdf == null)
            {
                var result = await Task.Run(() => sites.ExportDocument(row.Id, token));
                if (result.Data is not [{ File: FileCopy file }]) throw new InvalidDataException();
                try
                {
                    if (closed) return;
                    if (result.Status != 200 || result.Error != null || result.Data[0].Id != row.Id)
                        throw new InvalidDataException();
                    if (row.Detail == "application/pdf")
                    {
                        var input = entryInput = new InMemoryRandomAccessStream();
                        await input.WriteAsync(file.Content.AsBuffer()).AsTask(token);
                        if (closed) return;
                        input.Seek(0);
                        var pdf = await PdfDocument.LoadFromStreamAsync(input).AsTask(token);
                        if (closed) return;
                        entryPdf = pdf;
                    }
                    else source = await ImageToolsPanel.Preview(file.Content, 1600, 64_000_000);
                }
                finally { Array.Clear(file.Content); }
            }
            if (entryPdf is { } document)
            {
                if (number < 1 || number > document.PageCount) throw new InvalidDataException();
                using var sheet = document.GetPage((uint)(number - 1));
                var size = sheet.Size;
                var scale = 1600 / Math.Max(size.Width, size.Height);
                if (!double.IsFinite(scale) || size.Width <= 0 || size.Height <= 0) throw new InvalidDataException();
                var options = new PdfPageRenderOptions
                {
                    DestinationWidth = (uint)Math.Max(1, size.Width * scale),
                    DestinationHeight = (uint)Math.Max(1, size.Height * scale)
                };
                using var rendered = new InMemoryRandomAccessStream();
                await sheet.RenderToStreamAsync(rendered, options).AsTask(token);
                rendered.Seek(0);
                var image = new BitmapImage();
                await image.SetSourceAsync(rendered).AsTask(token);
                source = image;
            }
            if (closed) return;
            if (source == null) throw new InvalidDataException();
            Render(new WorkspacePanel("filesTab", "", [row with { Screen = "" }], [], "", false, false),
                entryPdf != null && number < entryPdf.PageCount);
            dialog.SecondaryButtonText = labels["export"];
            var preview = new Image { Source = source, Stretch = Stretch.Uniform };
            AutomationProperties.SetName(preview, row.Name);
            body.Children.Add(preview);
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception ex) when (ex is IOException or InvalidDataException or UnauthorizedAccessException or
            COMException or InvalidOperationException or NotSupportedException or ArgumentException)
        {
            ClearEntryPreview();
            if (!closed) ShowError("fileUnavailable");
        }
    }
}
