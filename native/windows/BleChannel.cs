using System;
using System.Runtime.InteropServices;
using System.Text.Json;

namespace Canabicultarr.Prototype;

internal sealed record BleChannel(int Service, int Characteristic, string Kind, string Unit)
{
    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern IntPtr cana_v1_ble_channels();

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern double cana_v1_ble_value(int characteristic, byte[] bytes, int size);

    [DllImport("canabicultarr", CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
    private static extern void cana_v1_free(IntPtr response);

    internal static BleChannel[] Supported()
    {
        var result = cana_v1_ble_channels();
        if (result == IntPtr.Zero) throw new InvalidOperationException();
        try { return JsonSerializer.Deserialize<BleChannel[]>(Marshal.PtrToStringUTF8(result)!, JsonSerializerOptions.Web) ?? []; }
        finally { cana_v1_free(result); }
    }

    internal double? Decode(byte[] bytes)
    {
        var value = cana_v1_ble_value(Characteristic, bytes, bytes.Length);
        return double.IsFinite(value) ? value : null;
    }
}
