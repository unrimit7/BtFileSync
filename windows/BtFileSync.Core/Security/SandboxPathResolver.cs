using BtFileSync.Core.Protocol;

namespace BtFileSync.Core.Security;

/// <summary>
/// Resolves and validates paths against configured allowed root directories
/// to prevent path traversal outside shared folders.
/// </summary>
public sealed class SandboxPathResolver
{
    private volatile IReadOnlyList<RootEntry> _roots;

    public SandboxPathResolver(IEnumerable<RootEntry> roots)
    {
        _roots = NormalizeRoots(roots);
    }

    public IReadOnlyList<RootEntry> Roots => _roots;

    public void UpdateRoots(IEnumerable<RootEntry> roots)
    {
        _roots = NormalizeRoots(roots);
    }

    private static List<RootEntry> NormalizeRoots(IEnumerable<RootEntry> roots) =>
        roots
            .Select(r => new RootEntry(r.Id, r.Name, Path.GetFullPath(r.Path)))
            .ToList();

    public string ResolveAllowedPath(string requestedPath)
    {
        if (string.IsNullOrWhiteSpace(requestedPath))
            throw new UnauthorizedAccessException("Path cannot be empty.");

        var normalized = Path.GetFullPath(requestedPath);
        foreach (var root in _roots)
        {
            var rootWithSep = root.Path.EndsWith(Path.DirectorySeparatorChar)
                ? root.Path
                : root.Path + Path.DirectorySeparatorChar;

            if (string.Equals(normalized, root.Path, StringComparison.OrdinalIgnoreCase) ||
                normalized.StartsWith(rootWithSep, StringComparison.OrdinalIgnoreCase))
            {
                return normalized;
            }
        }

        throw new UnauthorizedAccessException($"Access denied outside allowed shared roots: {requestedPath}");
    }

    public static string ResolveConflictPath(string targetPath, string policy)
    {
        if (!File.Exists(targetPath))
            return targetPath;

        return policy.ToLowerInvariant() switch
        {
            "overwrite" => targetPath,
            "skip" => throw new IOException($"Target already exists and policy is skip: {targetPath}"),
            _ => GenerateUniquePath(targetPath),
        };
    }

    public static string GenerateUniquePath(string targetPath)
    {
        var dir = Path.GetDirectoryName(targetPath) ?? string.Empty;
        var stem = Path.GetFileNameWithoutExtension(targetPath);
        var ext = Path.GetExtension(targetPath);
        var idx = 1;
        string candidate;
        do
        {
            candidate = Path.Combine(dir, $"{stem} ({idx}){ext}");
            idx++;
        } while (File.Exists(candidate));
        return candidate;
    }

    public static string ValidateSingleName(string newName)
    {
        if (string.IsNullOrWhiteSpace(newName) ||
            newName.Contains('/') ||
            newName.Contains('\\') ||
            newName is "." or "..")
        {
            throw new ArgumentException($"Invalid file or directory name: {newName}");
        }
        return newName.Trim();
    }
}
