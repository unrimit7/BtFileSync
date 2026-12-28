namespace BtFileSync.Core.Protocol;

public static class BtFsConstants
{
    public static readonly Guid ServiceUuid = Guid.Parse("7E570001-B7F5-4A11-9D3E-1A2B3C4D5E6F");
    public const string ServiceName = "BtFileSync";
    public const string AppVersion = "1.0.8";
    public const int ProtocolVersion = 1;
}

public sealed record RootEntry(string Id, string Name, string Path);

public sealed record FileEntryDto(string Name, string Path, bool IsDir, long Size, string ModifiedUtc);

public sealed record HelloPayload(string DeviceName, string Os, string AppVersion, int ProtocolVersion, int MaxChunkSize);

public sealed record HelloAckPayload(string DeviceName, string Os, string AppVersion, int ProtocolVersion, List<RootEntry> Roots, bool WifiDirect = false);

public sealed record PathPayload(string Path);

public sealed record ListResPayload(string Path, List<FileEntryDto> Entries, bool Ok = true, string? Error = null);

public sealed record RenamePayload(string Path, string NewName);

public sealed record OpResPayload(bool Ok, string? Error = null);

public sealed record PutInitPayload(string TransferId, string DestPath, long FileSize, string Sha256, string Overwrite = "rename");

public sealed record PutAckPayload(string TransferId, bool Accepted, string FinalPath, string? Error = null);

public sealed record DataChunkPayload(string TransferId, long Offset);

public sealed record PutFinishPayload(string TransferId, string Sha256);

public sealed record VerifyResPayload(string TransferId, bool Ok, string ActualSha256, string FinalPath, string? Error = null);

public sealed record GetReqPayload(string TransferId, string RemotePath);

public sealed record GetMetaPayload(string TransferId, string FileName, long FileSize, string Sha256, bool Ok, string? Error = null);

public sealed record CancelPayload(string TransferId, string? Reason = null);

public sealed record PingPongPayload(long Ts);

public sealed record WifiOfferPayload(string Ssid, string Passphrase, string Token);

public sealed record WifiReadyPayload(bool Ok, string Host = "", int Port = 0, string? Error = null);
