using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.Web.WebView2.Core;
using Windows.Storage.Streams;

namespace Canabicultarr.Prototype;

internal sealed partial class WorkspaceView
{
    private bool chooseOverviewDays;

    private void ChooseExport()
    {
        var menu = new MenuFlyout();
        var route = current;
        void Add(string label, string format, string? days = null)
        {
            var text = days == null ? labels[label] : $"{labels[label]} · {labels["stockLast" + days]}";
            var choice = new MenuFlyoutItem { Text = text };
            choice.Click += async (_, _) =>
            {
                if (current != route || !Ready) return;
                var period = days == null ? route.Period : LocalValues.ActivityDays(days, DateTime.Today);
                await Load(route with { ExportFormat = format, Period = period }, export: true);
            };
            menu.Items.Add(choice);
        }
        string?[] periods = chooseOverviewDays ? ["7", "30"] : [null];
        foreach (var size in periods)
        {
            Add("exportCsv", "csv", size);
            Add("exportPdf", "pdf", size);
        }
        menu.ShowAt(FocusManager.GetFocusedElement(dialog.XamlRoot) as FrameworkElement ?? scroll);
    }

    private async Task SaveExport(Route route, CancellationToken token)
    {
        var report = connection == null
            ? await Task.Run(() => route.EntryFile != null ? sites.ExportDocument(route.Id, token) :
                sites.ExportReport(route.Screen, route.Id, route.Search, token, route.Period, route.ExportFormat))
            : await connection.LoadWorkspace(route.Screen, route.Id, 1, "", null, token,
                exportFormat: route.ExportFormat, reportAsOf: route.ReportAsOf!);
        if (closed)
        {
            if (report.Data is [{ File: FileCopy discarded }]) Array.Clear(discarded.Content);
            return;
        }
        if (report is not { Status: 200, Error: null })
        {
            ShowError(report.Error, keepReport: true);
            return;
        }
        FileCopy file;
        if (route.ExportFormat == "pdf" && (connection == null || route.ReportAsOf == "refresh"))
        {
            if (report.OverviewPdf is not { } document)
            {
                ShowError("pdfUnavailable", keepReport: true);
                return;
            }
            try
            {
                file = await PrintReport(document, token);
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { return; }
            catch (Exception ex) when (ex is COMException or InvalidOperationException or IOException or
                UnauthorizedAccessException or TimeoutException or NotSupportedException or DllNotFoundException)
            {
                if (!closed) ShowError("pdfUnavailable", keepReport: true);
                return;
            }
        }
        else if (report.Data is [{ File: FileCopy copy }]) file = copy;
        else
        {
            ShowError("storageUnavailable", keepReport: true);
            return;
        }
        if (closed) { Array.Clear(file.Content); return; }
        exportStatus.Text = "";
        await FileExport.Save(file, WinRT.Interop.WindowNative.GetWindowHandle(owner), exportStatus, labels,
            connection == null ? null : connection.SetPickingFile);
        if (!closed && exportStatus.Text.Length > 0) exportStatus.Visibility = Visibility.Visible;
    }

    private async Task<FileCopy> PrintReport(OverviewPdf document, CancellationToken token)
    {
        var html = document.Html(labels);
        var cache = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Canabicultarr", "WebView2");
        var environment = await CoreWebView2Environment.CreateWithOptionsAsync(null, cache, null).AsTask(token);
        token.ThrowIfCancellationRequested();
        var host = Panel;
        var view = new WebView2 { Width = 1, Height = 1, Opacity = 0, IsTabStop = false, IsHitTestVisible = false };
        host.Children.Add(view);
        try
        {
            await view.EnsureCoreWebView2Async(environment).AsTask(token);
            var core = view.CoreWebView2;
            core.Settings.IsScriptEnabled = false;
            core.Settings.IsWebMessageEnabled = false;
            core.Settings.AreDevToolsEnabled = false;
            core.NavigationStarting += (_, args) => args.Cancel = args.Uri != "about:blank" &&
                !args.Uri.StartsWith("data:text/html", StringComparison.OrdinalIgnoreCase);
            core.NewWindowRequested += (_, args) => args.Handled = true;
            var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            core.NavigationCompleted += (_, args) => ready.TrySetResult(args.IsSuccess);
            core.NavigateToString(html);
            if (!await ready.Task.WaitAsync(TimeSpan.FromSeconds(15), token)) throw new IOException();

            var settings = environment.CreatePrintSettings();
            settings.PageWidth = OverviewPdf.Width / 72;
            settings.PageHeight = OverviewPdf.Height / 72;
            settings.MarginTop = settings.MarginBottom = settings.MarginLeft = settings.MarginRight = 0;
            settings.ShouldPrintBackgrounds = true;
            settings.ShouldPrintHeaderAndFooter = false;
            using var stream = await core.PrintToPdfStreamAsync(settings).AsTask(token);
            if (stream == null || stream.Size is 0 or > 32 * 1024 * 1024) throw new IOException();
            using var reader = new DataReader(stream.GetInputStreamAt(0));
            var length = (uint)stream.Size;
            if (await reader.LoadAsync(length).AsTask(token) != length) throw new IOException();
            var bytes = new byte[length];
            reader.ReadBytes(bytes);
            return new FileCopy(document.Filename, bytes);
        }
        finally
        {
            view.Close();
            host.Children.Remove(view);
        }
    }
}
