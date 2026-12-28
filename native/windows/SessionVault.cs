using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace Canabicultarr.Prototype;

// Generic credentials with local-machine persistence stay in the current user's local vault.
internal sealed class SessionVault(string target = "app.canabicultarr.prototype.native.v1")
{
    private const uint Generic = 1, LocalMachine = 2;
    private const int NotFound = 1168, MaxSize = 2560;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct Credential
    {
        public uint Flags, Type;
        public string TargetName;
        public IntPtr Comment;
        public System.Runtime.InteropServices.ComTypes.FILETIME LastWritten;
        public uint Size;
        public IntPtr Blob;
        public uint Persistence, Count;
        public IntPtr Attributes, Alias;
        public string UserName;
    }

    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CredRead(string target, uint type, uint flags, out IntPtr entry);
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CredWrite(ref Credential credential, uint flags);
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CredDelete(string target, uint type, uint flags);
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    [DllImport("advapi32.dll")]
    private static extern void CredFree(IntPtr entry);

    public bool? Read(bool verified, out string? session)
    {
        session = null;
        if (!CredRead(target, Generic, 0, out var entry))
        {
            var code = Marshal.GetLastWin32Error();
            if (code == NotFound) return null;
            throw new Win32Exception(code);
        }

        try
        {
            var item = Marshal.PtrToStructure<Credential>(entry);
            if (item.Blob == IntPtr.Zero || item.Size is < 2 or > MaxSize) throw new InvalidDataException();
            byte mode = Marshal.ReadByte(item.Blob);
            if (mode > 1) throw new InvalidDataException();
            if (mode == 0 || verified)
                session = Marshal.PtrToStringUTF8(item.Blob + 1, (int)item.Size - 1);
            return mode == 1;
        }
        finally { CredFree(entry); }
    }

    public void Save(string session, bool hello)
    {
        using var guard = new System.Threading.Mutex(false, @"Local\CanabicultarrPrototypeCredential");
        if (!guard.WaitOne(TimeSpan.FromSeconds(2))) throw new IOException();
        try
        {
            if (Read(false, out _) != null) throw new IOException();
            int size = Encoding.UTF8.GetByteCount(session);
            if (size is < 1 or >= MaxSize) throw new InvalidDataException();
            byte[] data = new byte[size + 1];
            data[0] = (byte)(hello ? 1 : 0);
            Encoding.UTF8.GetBytes(session.AsSpan(), data.AsSpan(1));
            var pinned = GCHandle.Alloc(data, GCHandleType.Pinned);
            try
            {
                var item = new Credential
                {
                    Type = Generic, TargetName = target, Persistence = LocalMachine, UserName = "connection",
                    Size = (uint)data.Length, Blob = pinned.AddrOfPinnedObject()
                };
                if (!CredWrite(ref item, 0)) throw new Win32Exception();
            }
            finally
            {
                CryptographicOperations.ZeroMemory(data);
                pinned.Free();
            }
        }
        finally { guard.ReleaseMutex(); }
    }

    public void Remove()
    {
        if (!CredDelete(target, Generic, 0) && Marshal.GetLastWin32Error() != NotFound)
            throw new Win32Exception();
    }
}
