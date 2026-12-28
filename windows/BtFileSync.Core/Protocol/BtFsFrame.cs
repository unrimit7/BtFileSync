using System.Buffers.Binary;
using System.Text;
using System.Text.Json;

namespace BtFileSync.Core.Protocol;

public enum BtFsMessageType : byte
{
    Hello = 0x01,
    HelloAck = 0x02,
    ListReq = 0x10,
    ListRes = 0x11,
    MkdirReq = 0x12,
    DeleteReq = 0x13,
    RenameReq = 0x14,
    OpRes = 0x1F,
    PutInit = 0x20,
    PutAck = 0x21,
    DataChunk = 0x22,
    PutFinish = 0x23,
    VerifyRes = 0x24,
    GetReq = 0x30,
    GetMeta = 0x31,
    Cancel = 0x40,
    Ping = 0x50,
    Pong = 0x51,
    WifiOffer = 0x60,
    WifiReady = 0x61,
}

[Flags]
public enum BtFsFlags : byte
{
    None = 0,
    Error = 0x01,
    Eof = 0x02,
}

public sealed record BtFsFrame(
    BtFsMessageType Type,
    uint ReqId,
    string HeaderJson,
    byte[] Payload,
    BtFsFlags Flags = BtFsFlags.None,
    byte Version = BtFsFrame.CurrentVersion)
{
    public const byte CurrentVersion = 0x01;
    public const int FixedHeaderSize = 15;
    public const int MaxHeaderLength = ushort.MaxValue;
    public const int MaxPayloadLength = 1024 * 1024;
    public const int RecommendedChunkSize = 64 * 1024;

    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
    };

    public static BtFsFrame Create<T>(BtFsMessageType type, uint reqId, T header, byte[]? payload = null, BtFsFlags flags = BtFsFlags.None)
    {
        var json = JsonSerializer.Serialize(header, JsonOptions);
        return new BtFsFrame(type, reqId, json, payload ?? Array.Empty<byte>(), flags);
    }

    public T? DeserializeHeader<T>() =>
        string.IsNullOrWhiteSpace(HeaderJson) ? default : JsonSerializer.Deserialize<T>(HeaderJson, JsonOptions);

    public byte[] ToBytes()
    {
        var headerBytes = Encoding.UTF8.GetBytes(HeaderJson);
        if (headerBytes.Length > MaxHeaderLength)
            throw new InvalidOperationException($"Header length {headerBytes.Length} exceeds {MaxHeaderLength}.");
        if (Payload.Length > MaxPayloadLength)
            throw new InvalidOperationException($"Payload length {Payload.Length} exceeds {MaxPayloadLength}.");

        var buffer = new byte[FixedHeaderSize + headerBytes.Length + Payload.Length];
        buffer[0] = (byte)'B';
        buffer[1] = (byte)'F';
        buffer[2] = Version;
        buffer[3] = (byte)Type;
        buffer[4] = (byte)Flags;
        BinaryPrimitives.WriteUInt32BigEndian(buffer.AsSpan(5, 4), ReqId);
        BinaryPrimitives.WriteUInt16BigEndian(buffer.AsSpan(9, 2), (ushort)headerBytes.Length);
        BinaryPrimitives.WriteUInt32BigEndian(buffer.AsSpan(11, 4), (uint)Payload.Length);

        if (headerBytes.Length > 0)
            Buffer.BlockCopy(headerBytes, 0, buffer, FixedHeaderSize, headerBytes.Length);
        if (Payload.Length > 0)
            Buffer.BlockCopy(Payload, 0, buffer, FixedHeaderSize + headerBytes.Length, Payload.Length);

        return buffer;
    }

    public static async Task<BtFsFrame?> ReadAsync(Stream stream, CancellationToken ct = default)
    {
        var prefix = new byte[FixedHeaderSize];
        var read = await ReadExactAsync(stream, prefix, ct).ConfigureAwait(false);
        if (read == 0) return null; // Graceful EOF

        if (prefix[0] != (byte)'B' || prefix[1] != (byte)'F')
            throw new InvalidDataException("Invalid BT-FS frame magic bytes.");

        var version = prefix[2];
        var type = (BtFsMessageType)prefix[3];
        var flags = (BtFsFlags)prefix[4];
        var reqId = BinaryPrimitives.ReadUInt32BigEndian(prefix.AsSpan(5, 4));
        var headerLen = BinaryPrimitives.ReadUInt16BigEndian(prefix.AsSpan(9, 2));
        var payloadLen = BinaryPrimitives.ReadUInt32BigEndian(prefix.AsSpan(11, 4));

        if (headerLen > MaxHeaderLength)
            throw new InvalidDataException($"Header length {headerLen} exceeds max {MaxHeaderLength}.");
        if (payloadLen > MaxPayloadLength)
            throw new InvalidDataException($"Payload length {payloadLen} exceeds max {MaxPayloadLength}.");

        var headerBytes = headerLen > 0 ? new byte[headerLen] : Array.Empty<byte>();
        if (headerLen > 0 && await ReadExactAsync(stream, headerBytes, ct).ConfigureAwait(false) != headerLen)
            throw new EndOfStreamException("Unexpected EOF while reading BT-FS header.");

        var payload = payloadLen > 0 ? new byte[payloadLen] : Array.Empty<byte>();
        if (payloadLen > 0 && await ReadExactAsync(stream, payload, ct).ConfigureAwait(false) != payloadLen)
            throw new EndOfStreamException("Unexpected EOF while reading BT-FS payload.");

        var headerJson = headerBytes.Length > 0 ? Encoding.UTF8.GetString(headerBytes) : "{}";
        return new BtFsFrame(type, reqId, headerJson, payload, flags, version);
    }

    private static async Task<int> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        var total = 0;
        while (total < buffer.Length)
        {
            var n = await stream.ReadAsync(buffer.AsMemory(total, buffer.Length - total), ct).ConfigureAwait(false);
            if (n == 0)
            {
                if (total == 0) return 0;
                throw new EndOfStreamException($"Expected {buffer.Length} bytes, got {total}.");
            }
            total += n;
        }
        return total;
    }
}
