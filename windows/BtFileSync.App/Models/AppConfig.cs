using System.IO;
using System.Text.Json;
using BtFileSync.Core.Protocol;

namespace BtFileSync.App.Models;

public sealed class AppConfig
{
    public string DeviceName { get; set; } = Environment.MachineName;
    public List<string> SharedFolders { get; set; } = new();
    public string LatestManifestUrl { get; set; } = "https://github.com/unrimit7/BtFileSync/releases/latest/download/latest.json";
    public string ConflictPolicy { get; set; } = "rename"; // rename | overwrite | skip
    public bool AutoListenOnStartup { get; set; } = true;

    private static string ConfigDir =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "BtFileSync");

    private static string ConfigPath => Path.Combine(ConfigDir, "config.json");

    public static AppConfig Load()
    {
        try
        {
            if (File.Exists(ConfigPath))
            {
                var json = File.ReadAllText(ConfigPath);
                var loaded = JsonSerializer.Deserialize<AppConfig>(json, BtFsFrame.JsonOptions);
                if (loaded is not null)
                {
                    loaded.EnsureDefaultFolder();
                    return loaded;
                }
            }
        }
        catch
        {
            // Fall back to default config on corruption
        }

        var cfg = new AppConfig();
        cfg.EnsureDefaultFolder();
        cfg.Save();
        return cfg;
    }

    public void EnsureDefaultFolder()
    {
        SharedFolders = SharedFolders
            .Where(p => !string.IsNullOrWhiteSpace(p))
            .Select(Path.GetFullPath)
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();

        if (SharedFolders.Count == 0)
        {
            var downloads = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                "Downloads",
                "BtFileSync");
            Directory.CreateDirectory(downloads);
            SharedFolders.Add(downloads);
        }
        else
        {
            foreach (var dir in SharedFolders)
            {
                if (!Directory.Exists(dir))
                    Directory.CreateDirectory(dir);
            }
        }
    }

    public List<RootEntry> ToRootEntries() =>
        SharedFolders.Select((path, i) => new RootEntry(
            $"root-{i}",
            Path.GetFileName(path.TrimEnd(Path.DirectorySeparatorChar)) is { Length: > 0 } name ? name : path,
            path)).ToList();

    public void Save()
    {
        Directory.CreateDirectory(ConfigDir);
        var json = JsonSerializer.Serialize(this, new JsonSerializerOptions(BtFsFrame.JsonOptions) { WriteIndented = true });
        File.WriteAllText(ConfigPath, json);
    }
}
