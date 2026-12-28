using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;

namespace Canabicultarr.Prototype;

// Each edit replaces the selection. A pending write keeps the exact manifest it started with.
internal sealed class EntryAttachments
{
    internal sealed record Item(string Path, int Size, DateTime ModifiedUtc)
    {
        public string Name => System.IO.Path.GetFileName(Path);
    }

    internal const int MaxCount = 10;
    internal const int MaxBytes = 10 * 1024 * 1024;
    internal static readonly string[] Extensions = [".jpg", ".jpeg", ".png", ".webp", ".pdf"];
    internal static readonly EntryAttachments Empty = new([]);
    internal IReadOnlyList<Item> Items { get; }
    internal int Size { get; }

    private EntryAttachments(Item[] items)
    {
        Items = Array.AsReadOnly(items);
        Size = items.Sum(item => item.Size);
    }

    internal EntryAttachments Remove(int index) => new([.. Items.Where((_, i) => i != index)]);

    internal (EntryAttachments Selection, string? Error) Append(IReadOnlyList<string> paths)
    {
        if (paths.Count > MaxCount - Items.Count) return (this, "entryFilesLimit");
        var files = new List<Item>(Items);
        var remaining = MaxBytes - Size;
        try
        {
            foreach (var path in paths)
            {
                if (!Path.IsPathFullyQualified(path) ||
                    !Extensions.Contains(Path.GetExtension(path), StringComparer.OrdinalIgnoreCase))
                    return (this, "entryFilesInvalid");
                var info = new FileInfo(path);
                if (info.Name.EnumerateRunes().Count() > 160 || info.Name.Any(char.IsControl) ||
                    info.Name.Contains('\\') || info.Length < 1)
                    return (this, "entryFilesInvalid");
                if (info.Length > remaining) return (this, "entryFilesLimit");
                remaining -= (int)info.Length;
                files.Add(new Item(path, (int)info.Length, info.LastWriteTimeUtc));
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            return (this, "entryFilesInvalid");
        }
        return (new EntryAttachments([.. files]), null);
    }

    internal byte[]? Read(CancellationToken token)
    {
        var streams = new List<FileStream>(Items.Count);
        try
        {
            // Recheck every selection before reading, even if an earlier file is still valid.
            foreach (var item in Items)
            {
                if (token.IsCancellationRequested) return null;
                var stream = File.OpenRead(item.Path);
                streams.Add(stream);
                if (stream.Length != item.Size || File.GetLastWriteTimeUtc(stream.SafeFileHandle) != item.ModifiedUtc)
                    return null;
            }
            var bytes = new byte[Size];
            var offset = 0;
            for (var i = 0; i < streams.Count; i++)
            {
                if (token.IsCancellationRequested) return null;
                streams[i].ReadExactly(bytes.AsSpan(offset, Items[i].Size));
                offset += Items[i].Size;
            }
            return bytes;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return null;
        }
        finally
        {
            foreach (var stream in streams) stream.Dispose();
        }
    }
}
