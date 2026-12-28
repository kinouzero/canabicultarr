using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Canabicultarr.Prototype;

// Run explicitly in an isolated guest. Trust this profile's public certificate
// only in the test client. No system trust changes or firewall exceptions.
internal static class SharingSmoke
{
    internal static async Task Run(bool pauseForSleep)
    {
        if (pauseForSleep && (!OperatingSystem.IsWindows() || !Environment.UserInteractive || Console.IsInputRedirected))
            throw new InvalidOperationException("Run the sleep test in an interactive Windows guest.");
        var profile = Directory.CreateTempSubdirectory("sharing-é-");
        try
        {
            var sites = new Sites(profile.FullName);
            var site = sites.Create("Étage", CancellationToken.None).Data.Single();
            using var server = new SharingServer(sites);
            var address = SharingServer.Addresses().First();
            using var listener = new TcpListener(IPAddress.Parse(address), 0) { ExclusiveAddressUse = true };
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            if (await server.Start(site.Id, address, port) != "sharingPortBusy" || server.Running)
                throw new Exception("Occupied port was not rejected");
            listener.Stop();
            if (await server.Start(site.Id, address, port) is string failure) throw new Exception(failure);
            using var second = new SharingServer(new Sites(profile.FullName));
            if (await second.Start(site.Id, address, port) != "sharingOwned")
                throw new Exception("Multiple sharing owners");
            using var root = X509CertificateLoader.LoadCertificateFromFile(server.Authority!);
            using var handler = new SocketsHttpHandler
            {
                UseProxy = false, AllowAutoRedirect = false,
                SslOptions = new SslClientAuthenticationOptions
                {
                    CertificateChainPolicy = new X509ChainPolicy
                    {
                        TrustMode = X509ChainTrustMode.CustomRootTrust,
                        CustomTrustStore = { root },
                        RevocationMode = X509RevocationMode.NoCheck
                    }
                }
            };
            using var mobile = new HttpClient(handler)
            {
                BaseAddress = new Uri(server.Origin + "/api/v1/native/"),
                Timeout = TimeSpan.FromSeconds(25)
            };

            async Task<JsonElement> Request(string endpoint, int expected, object? body = null)
            {
                using var request = new HttpRequestMessage(body == null ? HttpMethod.Get : HttpMethod.Post, endpoint);
                if (body != null) request.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
                using var response = await mobile.SendAsync(request);
                if ((int)response.StatusCode != expected)
                    throw new Exception($"Expected {expected}, received {(int)response.StatusCode}");
                if (!response.IsSuccessStatusCode) return default;
                using var doc = JsonDocument.Parse(await response.Content.ReadAsByteArrayAsync());
                return doc.RootElement.GetProperty("data").Clone();
            }

            var invite = new { code = sites.ManageSite(site.Id, "invite").Data!.Code, label = "Téléphone" };
            var session = await Request("redeem", 201, invite);
            await Request("redeem", 422, invite);
            mobile.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", session.GetProperty("token").GetString());
            var access = await Request("offline-sites", 200);
            if (access.GetProperty("sites").EnumerateArray().Single().GetProperty("name").GetString() != site.Name)
                throw new Exception("Incorrect shared site");
            var device = session.GetProperty("deviceId").GetString();
            var note = new
            {
                site_id = site.Id, account_id = site.Id, device_id = device, operation_id = Guid.NewGuid().ToString(),
                title = "Téléphone", body = "Première note", occurred_at = DateTimeOffset.UtcNow.ToString("O")
            };
            // Lose the first acknowledgment and retry over a fresh TLS connection.
            mobile.DefaultRequestHeaders.ConnectionClose = true;
            var first = await Request("journal-notes", 201, note);
            mobile.DefaultRequestHeaders.ConnectionClose = null;
            var pending = note with { operation_id = Guid.NewGuid().ToString(), body = "Note en attente" };
            if (pauseForSleep)
            {
                Console.WriteLine("Put the isolated guest to sleep. After waking it, press Enter to reconnect.");
                if (Console.ReadLine() == null) throw new Exception("Sleep check interrupted");
            }
            var replay = await Request("journal-notes", 200, note);
            var sent = await Request("journal-notes", 201, pending);
            var journal = sites.ManageSite(site.Id, "view").Data!;
            if (journal.Devices.Single().Id != device || journal.Notes.Length != 2 ||
                replay.GetProperty("id").GetString() != first.GetProperty("id").GetString() ||
                journal.Notes.Single(n => n.Id == replay.GetProperty("id").GetString()).Body != note.body ||
                journal.Notes.Single(n => n.Id == sent.GetProperty("id").GetString()).Body != pending.body)
                throw new Exception("Expected one copy of each phone note after reconnecting");
            sites.ManageSite(site.Id, "write", new { title = "Bureau", body = "À suivre", operationId = Guid.NewGuid().ToString() });
            server.Stop();
            if (server.Running || server.Origin != null) throw new Exception("Sharing still active");
            if (await server.Start(site.Id, address, port) is string error) throw new Exception(error);
            var feed = await Request("offline-journal?version=" + access.GetProperty("version").GetString(), 200);
            if (feed.GetProperty("changes").GetArrayLength() != 3) throw new Exception("Missing journal changes after restart");
            sites.ManageSite(site.Id, "revoke", new { id = device });
            await Request("offline-sites", 401);
            var revoked = sites.ManageSite(site.Id, "view").Data!;
            if (revoked.Devices.Length != 0 || revoked.Notes.Length != 3) throw new Exception("Invalid revocation");
            Console.WriteLine("HTTPS, site pairing, reconnect, note replay, restart and revocation passed");
        }
        finally { profile.Delete(true); }
    }
}
