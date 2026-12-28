using System;
using System.Collections.Generic;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Advertisement;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Radios;
using Windows.Storage.Streams;

namespace Canabicultarr.Prototype;

internal sealed partial class SensorPanel : UserControl
{
    private readonly Dictionary<string, string> labels;
    private readonly StackPanel rows = new() { Spacing = 10 };
    private readonly Button scan = new();
    private readonly TextBlock status = new() { TextWrapping = TextWrapping.Wrap };
    private CancellationTokenSource? active;
    private BleChannel[] channels = [];
    private bool closed;
    private readonly CheckBox repeat = new();
    private readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromMinutes(1) };
    private Probe? last;

    public SensorPanel(Dictionary<string, string> labels)
    {
        this.labels = labels;
        var panel = new StackPanel { Spacing = 12 };
        panel.Children.Add(new TextBlock { Text = labels["bleHint"], TextWrapping = TextWrapping.Wrap });
        scan.Content = labels["bleScan"];
        scan.Click += async (_, _) =>
        {
            if (active != null) active.Cancel();
            else await Run(null);
        };
        panel.Children.Add(scan);
        repeat.Content = new TextBlock { Text = labels["bleRepeat"], TextWrapping = TextWrapping.Wrap };
        repeat.Checked += (_, _) => { if (!closed && last != null) timer.Start(); };
        repeat.Unchecked += (_, _) => timer.Stop();
        timer.Tick += async (_, _) =>
        {
            timer.Stop();
            if (repeat.IsChecked == true && last != null) await Run(last);
        };
        panel.Children.Add(repeat);
        panel.Children.Add(status);
        panel.Children.Add(new ScrollViewer { Content = rows, MaxHeight = 320 });
        Content = panel;
        Unloaded += (_, _) => { closed = true; timer.Stop(); last = null; active?.Cancel(); };
    }

    private sealed record Probe(ulong Address, BluetoothAddressType Type);

    private async Task Run(Probe? probe)
    {
        if (closed || active != null) return;
        timer.Stop();
        last = null;
        using var request = new CancellationTokenSource();
        active = request;
        var reading = probe != null;
        rows.IsHitTestVisible = false;
        scan.Content = labels["cancel"];
        status.Text = labels[reading ? "bleReading" : "bleScanning"];
        try
        {
            if (channels.Length == 0) channels = BleChannel.Supported();
            if (channels.Length == 0) throw new InvalidOperationException();
            var token = request.Token;
            bool sampled = false;
            var work = probe == null ? Discover(token) : Read(probe, token, () => sampled = true);
            var result = await work.WaitAsync(TimeSpan.FromSeconds(20), token);
            token.ThrowIfCancellationRequested();
            if (!closed)
            {
                status.Text = result;
                if (probe != null && sampled)
                {
                    last = probe;
                    if (repeat.IsChecked == true) timer.Start();
                }
            }
        }
        catch (OperationCanceledException) { if (!closed) status.Text = labels["cancelled"]; }
        catch (UnauthorizedAccessException) { if (!closed) status.Text = labels["bleDenied"]; }
        catch (Exception error) when (error is COMException or InvalidOperationException or ArgumentException or
            TimeoutException or JsonException or DllNotFoundException or EntryPointNotFoundException or NotSupportedException)
        {
            if (!closed) status.Text = labels[reading ? "bleLost" : "bleUnavailable"];
        }
        finally
        {
            request.Cancel();
            active = null;
            if (!closed)
            {
                rows.IsHitTestVisible = true;
                scan.Content = labels["bleScan"];
            }
        }
    }

    private static Guid Uuid(int id) => BluetoothUuidHelper.FromShortId((ushort)id);

    private async Task<string> Discover(CancellationToken token)
    {
        rows.Children.Clear();
        var adapter = await BluetoothAdapter.GetDefaultAsync().AsTask(token);
        if (adapter == null || !adapter.IsLowEnergySupported || !adapter.IsCentralRoleSupported)
            return labels["bleMissing"];
        var radio = await adapter.GetRadioAsync().AsTask(token);
        if (radio?.State == RadioState.Off) return labels["bleOff"];
        token.ThrowIfCancellationRequested();
        var services = channels.Select(channel => Uuid(channel.Service)).ToHashSet();
        var seen = new HashSet<Probe>();
        var watcher = new BluetoothLEAdvertisementWatcher { ScanningMode = BluetoothLEScanningMode.Active };
        var done = new TaskCompletionSource<BluetoothError>(TaskCreationOptions.RunContinuationsAsynchronously);
        void Found(BluetoothLEAdvertisementWatcher sender, BluetoothLEAdvertisementReceivedEventArgs args)
        {
            if (token.IsCancellationRequested || !args.Advertisement.ServiceUuids.Any(services.Contains)) return;
            var probe = new Probe(args.BluetoothAddress, args.BluetoothAddressType);
            var name = new string(args.Advertisement.LocalName.Where(c => !char.IsControl(c)).Take(120).ToArray()).Trim();
            var signal = args.RawSignalStrengthInDBm;
            DispatcherQueue.TryEnqueue(() =>
            {
                if (closed || token.IsCancellationRequested || seen.Count == 100 || !seen.Add(probe)) return;
                var title = string.IsNullOrEmpty(name) ? labels["bleUnnamed"] : name;
                var button = new Button
                {
                    HorizontalAlignment = HorizontalAlignment.Stretch,
                    Content = new TextBlock { Text = $"{title} · {signal} dBm · {labels["bleRead"]}", TextWrapping = TextWrapping.Wrap }
                };
                button.Click += async (_, _) => await Run(probe);
                rows.Children.Add(button);
                if (seen.Count == 100) done.TrySetResult(BluetoothError.Success);
            });
        }
        void Stopped(BluetoothLEAdvertisementWatcher sender, BluetoothLEAdvertisementWatcherStoppedEventArgs args) =>
            done.TrySetResult(args.Error);

        watcher.Received += Found;
        watcher.Stopped += Stopped;
        try
        {
            watcher.Start();
            await Task.WhenAny(done.Task, Task.Delay(TimeSpan.FromSeconds(8), token));
            token.ThrowIfCancellationRequested();
            var error = done.Task.IsCompletedSuccessfully ? done.Task.Result : BluetoothError.Success;
            return labels[error switch
            {
                BluetoothError.Success => seen.Count == 0 ? "bleEmpty" : "bleChoose",
                BluetoothError.RadioNotAvailable => "bleOff",
                BluetoothError.DisabledByPolicy or BluetoothError.DisabledByUser => "bleDenied",
                _ => "bleUnavailable"
            }];
        }
        finally
        {
            watcher.Received -= Found;
            watcher.Stopped -= Stopped;
            watcher.Stop();
        }
    }

    private async Task<string> Read(Probe probe, CancellationToken token, Action sampled)
    {
        using var device = await BluetoothLEDevice.FromBluetoothAddressAsync(probe.Address, probe.Type).AsTask(token);
        if (device == null) return labels["bleLost"];
        var lines = new List<string>();
        var result = await device.GetGattServicesAsync(BluetoothCacheMode.Uncached).AsTask(token);
        if (result.Status != GattCommunicationStatus.Success) return Error(result.Status);
        try
        {
            foreach (var group in channels.GroupBy(channel => channel.Service))
            {
                var service = result.Services.FirstOrDefault(entry => entry.Uuid == Uuid(group.Key));
                if (service == null) continue;
                var items = await service.GetCharacteristicsAsync(BluetoothCacheMode.Uncached).AsTask(token);
                if (items.Status != GattCommunicationStatus.Success) return Error(items.Status);
                foreach (var channel in group)
                {
                    var item = items.Characteristics.FirstOrDefault(entry => entry.Uuid == Uuid(channel.Characteristic)
                        && entry.CharacteristicProperties.HasFlag(GattCharacteristicProperties.Read));
                    if (item == null) continue;
                    var sample = await item.ReadValueAsync(BluetoothCacheMode.Uncached).AsTask(token);
                    if (sample.Status != GattCommunicationStatus.Success) return Error(sample.Status);
                    if (sample.Value.Length is < 1 or > 2) return labels["bleInvalid"];
                    using var reader = DataReader.FromBuffer(sample.Value);
                    var bytes = new byte[sample.Value.Length];
                    reader.ReadBytes(bytes);
                    if (channel.Decode(bytes) is not double value) return labels["bleInvalid"];
                    lines.Add($"{labels[channel.Kind]}   {value:0.##} {channel.Unit}");
                }
            }
        }
        finally { foreach (var service in result.Services) service.Dispose(); }
        if (lines.Count == 0) return labels["bleUnsupported"];
        sampled();
        lines.Insert(0, string.IsNullOrWhiteSpace(device.Name) ? labels["bleUnnamed"] : device.Name);
        return string.Join(Environment.NewLine, lines);
    }

    private string Error(GattCommunicationStatus status) =>
        labels[status == GattCommunicationStatus.AccessDenied ? "bleDenied" : "bleLost"];
}
