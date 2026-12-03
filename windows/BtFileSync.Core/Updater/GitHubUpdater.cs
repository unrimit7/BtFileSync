using System.Diagnostics;
using System.Net.Http.Json;
using System.Security.Cryptography;
using BtFileSync.Core.Protocol;

namespace BtFileSync.Core.Updater;

public sealed record PlatformReleaseAsset(string Version, string Url, string Sha256);

public sealed record LatestManifest(
    int ProtocolVersion,
    string ReleasedAt,
    string ReleaseNotes,
    PlatformReleaseAsset? Windows,
    PlatformReleaseAsset? Android);

public sealed record UpdateCheckResult(
    bool HasUpdate,
    string CurrentVersion,
    string LatestVersion,
    string ReleaseNotes,
    PlatformReleaseAsset? Asset);

/// <summary>
/// Checks GitHub Releases latest.json and performs portable self-replacement update on Windows.
/// </summary>
public sealed class GitHubUpdater
{
    private readonly HttpClient _http;

    public GitHubUpdater(HttpClient? httpClient = null)
    {
        _http = httpClient ?? new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
        if (!_http.DefaultRequestHeaders.UserAgent.Any())
        {
            _http.DefaultRequestHeaders.UserAgent.ParseAdd($"BtFileSync/{BtFsConstants.AppVersion}");
        }
    }

    public static void CleanupOldExecutableIfPresent()
    {
        try
        {
            var currentExe = Environment.ProcessPath;
            if (string.IsNullOrEmpty(currentExe)) return;
            var oldExe = currentExe + ".old";
            if (File.Exists(oldExe))
            {
                File.Delete(oldExe);
            }
        }
        catch
        {
            // Best-effort cleanup; ignore if still locked briefly
        }
    }

    public async Task<UpdateCheckResult> CheckWindowsUpdateAsync(
        string latestJsonUrl,
        string currentVersion = BtFsConstants.AppVersion,
        CancellationToken ct = default)
    {
        var manifest = await _http.GetFromJsonAsync<LatestManifest>(latestJsonUrl, BtFsFrame.JsonOptions, ct).ConfigureAwait(false)
                       ?? throw new InvalidDataException("Empty latest.json manifest.");

        if (manifest.Windows is null)
            return new UpdateCheckResult(false, currentVersion, currentVersion, manifest.ReleaseNotes, null);

        var hasUpdate = CompareVersions(manifest.Windows.Version, currentVersion) > 0;
        return new UpdateCheckResult(hasUpdate, currentVersion, manifest.Windows.Version, manifest.ReleaseNotes, manifest.Windows);
    }

    public async Task DownloadAndApplyWindowsSelfUpdateAsync(
        PlatformReleaseAsset asset,
        IProgress<double>? progress = null,
        CancellationToken ct = default)
    {
        var currentExe = Environment.ProcessPath
                         ?? throw new InvalidOperationException("Cannot determine current executable path.");
        if (!currentExe.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
            throw new InvalidOperationException("Self-update is only supported when running as a Windows .exe.");

        var newExe = currentExe + ".new";
        var oldExe = currentExe + ".old";

        using var response = await _http.GetAsync(asset.Url, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        response.EnsureSuccessStatusCode();

        var totalBytes = response.Content.Headers.ContentLength ?? -1L;
        await using (var remoteStream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false))
        await using (var fileStream = new FileStream(newExe, FileMode.Create, FileAccess.Write, FileShare.None, 65536, useAsync: true))
        {
            var buffer = new byte[65536];
            long received = 0;
            while (true)
            {
                var read = await remoteStream.ReadAsync(buffer, ct).ConfigureAwait(false);
                if (read == 0) break;
                await fileStream.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
                received += read;
                if (totalBytes > 0)
                    progress?.Report((double)received / totalBytes);
            }
        }

        if (!string.IsNullOrWhiteSpace(asset.Sha256))
        {
            await using var fs = new FileStream(newExe, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, useAsync: true);
            var actualHash = Convert.ToHexString(await SHA256.HashDataAsync(fs, ct).ConfigureAwait(false)).ToLowerInvariant();
            if (!string.Equals(actualHash, asset.Sha256.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                File.Delete(newExe);
                throw new InvalidDataException($"Update SHA-256 mismatch. Expected {asset.Sha256}, got {actualHash}.");
            }
        }

        if (File.Exists(oldExe))
            File.Delete(oldExe);

        // Windows permits renaming a running .exe file
        File.Move(currentExe, oldExe);
        File.Move(newExe, currentExe);

        Process.Start(new ProcessStartInfo
        {
            FileName = currentExe,
            UseShellExecute = true,
            WorkingDirectory = Path.GetDirectoryName(currentExe) ?? Environment.CurrentDirectory,
        });
    }

    public static int CompareVersions(string a, string b)
    {
        Version.TryParse(a.TrimStart('v', 'V'), out var va);
        Version.TryParse(b.TrimStart('v', 'V'), out var vb);
        va ??= new Version(0, 0, 0);
        vb ??= new Version(0, 0, 0);
        return va.CompareTo(vb);
    }
}
