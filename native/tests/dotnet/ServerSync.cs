using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using Canabicultarr.Prototype;

// Each invocation uses the installed DLL and starts with an empty in-memory session.
internal static class ServerSync
{
    internal static void Run(Guid profile, string step)
    {
        if (!OperatingSystem.IsWindows()) throw new PlatformNotSupportedException();
        var library = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Programs", "Canabicultarr Native", "app", "canabicultarr.dll");
        NativeLibrary.SetDllImportResolver(typeof(Sites).Assembly, (name, _, _) =>
            name == "canabicultarr" ? NativeLibrary.Load(library) : IntPtr.Zero);
        var directory = Path.Combine(Path.GetTempPath(), $"cana-sync-{profile:D}");
        var vault = new SessionVault($"app.canabicultarr.acceptance.{profile:D}");
        var sites = new Sites(directory);
        if (step == "cleanup")
        {
            vault.Remove();
            if (Directory.Exists(directory)) Directory.Delete(directory, recursive: true);
            return;
        }
        if (step == "pair")
        {
            if (Directory.Exists(directory)) throw new IOException("Expected a fresh test profile");
            Directory.CreateDirectory(directory);
            if (sites.Create("Standalone", CancellationToken.None).Status != 201)
                throw new IOException("Local setup failed");
            var link = Console.ReadLine() ?? throw new InvalidDataException();
            var connected = sites.Connection(new { operation = "connect", link, label = "Windows acceptance" });
            vault.Save(connected.Session ?? throw new IOException(connected.Error ?? "Pairing failed"), false);
        }

        if (vault.Read(false, out var session) != false || session == null)
            throw new IOException("Missing saved session");
        ConnectionState Refresh(object? stock = null, object? journal = null)
        {
            var reply = sites.Connection(new { operation = "refresh", session, stock, journal });
            var value = reply.State ?? throw new IOException(reply.Error ?? "No connection state");
            if (value.Error != null && step != "revoked") throw new IOException(value.Error);
            return value;
        }

        void Disconnect(bool localOnly)
        {
            var reply = sites.Connection(new { operation = "disconnect", session, localOnly });
            if (localOnly)
            {
                if (reply.Error != "deviceConflict" || vault.Read(false, out _) == null)
                    throw new IOException("Missing confirmation for pending changes");
                reply = sites.Connection(new { operation = "disconnect", session, localOnly, confirmPending = true });
            }
            if (reply.Error != null) throw new IOException("Disconnect failed");
            vault.Remove();
            if (vault.Read(false, out _) != null ||
                sites.List(1, CancellationToken.None).Data is not [{ Name: "Standalone" }])
                throw new IOException("Session retained or standalone profile changed");
        }

        var state = Refresh(step == "pair" ? new { kind = "load" } : null);
        switch (step)
        {
            case "pair" when state.Sites is ["Remote"] && state.Stock?.Balances is [_]:
            case "reopen" when state.Journal is { Offline: true, Drafts: [{ Title: "Offline note" }] }
                && state.Stock?.Drafts is [{ Quantity: "2.5" }] && state.Pending == 2:
                return;
            case "queue" when state.Journal is { Offline: true, Targets: [var site] }
                && state.Stock?.Balances is [var balance]:
                var queued = Refresh(new { kind = "issue", id = balance.Id, version = balance.Version, quantity = "2.5" });
                if (queued is not { Accepted: true, Pending: 1 }) break;
                var note = Refresh(journal: new { kind = "add", siteId = site.Id, title = "Offline note", body = "Observation" });
                if (note is { Accepted: true, Pending: 2 }) return;
                break;
            case "receipt" when state.Stock?.Balances is [var item]:
                var receipt = Refresh(new { kind = "receipt", id = item.Id, version = item.Version, quantity = "7.5" });
                if (receipt is { Accepted: true, Pending: 0 }) return;
                break;
            case "conflict":
            case "confirm":
                var draft = state.Stock?.Drafts.SingleOrDefault();
                if (state.Pending != 1 || draft is not { Paused: true, Error: "stockChanged", Quantity: "2.5",
                    Previous: "100", Version: not null }) break;
                if (step == "conflict") return;
                var retry = new { kind = "retry", id = draft.Id, version = draft.Version, attempts = draft.Attempts };
                if (Refresh(retry).Pending == 1) return;
                break;
            case "synced":
            case "disconnect":
                if (state.Pending != 0 || state.Stock?.Balances is not [_] ||
                    state.Journal?.Entries.Count(entry => entry.Title == "Offline note") != 1) break;
                if (step == "synced") return;
                Disconnect(localOnly: false);
                return;
            case "revoked" when state is { Error: "sessionExpired", Pending: 2, Sites: [],
                Stock: null, Journal: null, Media: null }:
                Disconnect(localOnly: true);
                return;
        }
        throw new IOException($"Unexpected state at {step} ({state.Issue ?? state.Error ?? "no error"})");
    }
}
