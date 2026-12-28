using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace Canabicultarr.Prototype;

internal sealed record SharedDevice(string Id, string Label, DateTimeOffset ExpiresAt, bool Plants = false, bool Workspace = false)
{
    internal string DisplayName => $"#{Id[..8]} · {Label}";
}
internal sealed record SharedEntry(string Id, string Label, bool Shared, bool? Management = null);
internal sealed record ResourcePage(string Id, string Kind, int Page, bool More, SharedEntry[] Entries);
internal sealed class SharedJournal
{
    public ResourcePage? Resources { get; init; }
    public required SharedDevice[] Devices { get; init; }
    public required JournalItem[] Notes { get; init; }
    public string? Code { get; init; }
    public bool Plants { get; init; }
}
internal sealed record SharingResult(int Status, SharedJournal? Data, string? Error);

// Only the owning application opens the profile. The HTTPS child exchanges
// one JSON line per request and stops when the owner closes its input pipe.
internal sealed class SharingServer(Sites sites) : IDisposable
{
    private Process? gateway;
    private FileStream? ownership;
    private bool disposed;
    private static readonly UTF8Encoding Utf8 = new(false, true);
    public string? SiteId { get; private set; }
    public string? Origin { get; private set; }
    public string? Authority { get; private set; }
    public bool Running => gateway is { HasExited: false };
    public event Action? Stopped;

    public static IEnumerable<string> Addresses() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .Where(item => item.OperationalStatus == OperationalStatus.Up && item.NetworkInterfaceType != NetworkInterfaceType.Loopback)
            .SelectMany(item => item.GetIPProperties().UnicastAddresses)
            .Select(item => item.Address)
            .Where(ip => ip.GetAddressBytes() is [10, _, _, _] or [172, >= 16 and <= 31, _, _] or [192, 168, _, _])
            .Select(ip => ip.ToString()).Distinct();

    public async Task<string?> Start(string siteId, string address, int port)
    {
        if (disposed || ownership != null || !Addresses().Contains(address) || port is < 1024 or > 65535) return "sharingInvalid";
        var profile = sites.CertificateFolder(address);
        var endpoint = $"{address}:{port}";
        var settings = new ProcessStartInfo(Path.Combine(AppContext.BaseDirectory, "desktop-lan.exe"))
        {
            CreateNoWindow = true, UseShellExecute = false,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardInputEncoding = Utf8, StandardOutputEncoding = Utf8,
            ArgumentList = { "profile", endpoint, profile }
        };
        try { ownership = sites.AcquireSharingLock(); }
        catch (IOException) { return "sharingOwned"; }
        try
        {
            var reset = await Task.Run(() => sites.ManageSite(siteId, "cancel"));
            if (disposed || ownership == null) return "sharingFailed";
            if (reset.Status != 200) return reset.Error ?? "storageUnavailable";
            var child = Process.Start(settings) ?? throw new IOException();
            gateway = child;
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            if (await child.StandardOutput.ReadLineAsync(timeout.Token) != "READY")
            {
                return await child.StandardError.ReadLineAsync(timeout.Token) switch
                {
                    "listenFailed" => "sharingPortBusy",
                    "certificateFailed" => "sharingCertificateError",
                    _ => "sharingFailed"
                };
            }
            if (gateway != child) return "sharingFailed";
            SiteId = siteId;
            Origin = "https://" + endpoint;
            Authority = Path.Combine(profile, "trust.cer");
            _ = Serve(child, siteId);
            return null;
        }
        catch (Exception ex) when (disposed && ex is IOException or InvalidOperationException)
        {
            return "sharingFailed";
        }
        finally
        {
            if (SiteId == null) Stop();
        }
    }

    private async Task Serve(Process child, string siteId)
    {
        try
        {
            while (await child.StandardOutput.ReadLineAsync() is string line && gateway == child)
            {
                var response = await Task.Run(() => sites.MobileRequest(siteId, line));
                if (gateway != child) break;
                await child.StandardInput.WriteLineAsync(response);
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidOperationException)
        {
            // The finally block also reports an unexpected exit to the window.
        }
        finally
        {
            if (gateway == child)
            {
                Stop();
                Stopped?.Invoke();
            }
        }
    }

    public void Stop()
    {
        var child = gateway;
        gateway = null;
        SiteId = Origin = Authority = null;
        try
        {
            if (child == null) return;
            using (child)
            {
                try { child.StandardInput.Close(); }
                catch (Exception ex) when (ex is IOException or InvalidOperationException)
                {
                    // The pipe may be closed or finishing a response.
                }
                if (!child.WaitForExit(1500)) child.Kill();
            }
        }
        finally
        {
            ownership?.Dispose();
            ownership = null;
        }
    }

    public void Dispose()
    {
        disposed = true;
        Stop();
    }
}
