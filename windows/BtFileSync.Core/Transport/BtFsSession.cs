using System.Collections.Concurrent;
using System.Security.Cryptography;
using BtFileSync.Core.Protocol;
using BtFileSync.Core.Security;

namespace BtFileSync.Core.Transport;

public sealed record TransferProgress(
    string TransferId,
    string FileName,
    bool IsUpload,
    long BytesTransferred,
    long TotalBytes,
    double BytesPerSecond);

public sealed class BtFsSession : IAsyncDisposable
{
    private readonly Stream _stream;
    private readonly SandboxPathResolver _localSandbox;
    private readonly string _deviceName;
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly ConcurrentDictionary<uint, TaskCompletionSource<BtFsFrame>> _pendingRequests = new();
    private readonly ConcurrentDictionary<string, IncomingTransfer> _incomingTransfers = new();
    private readonly CancellationTokenSource _cts = new();
    private readonly Task _readLoopTask;
    private uint _nextReqId;

    public event Action<TransferProgress>? ProgressChanged;
    public event Action<string>? Disconnected;
    public event Action? RemoteDirectoryChanged;

    public HelloAckPayload? RemoteInfo { get; private set; }
    public bool IsConnected => !_cts.IsCancellationRequested;

    private sealed class IncomingTransfer : IDisposable
    {
        public required string TransferId { get; init; }
        public required string FinalPath { get; init; }
        public required string TempPath { get; init; }
        public required FileStream FileStream { get; init; }
        public required long TotalBytes { get; set; }
        public long ReceivedBytes { get; set; }
        public DateTime StartedUtc { get; init; } = DateTime.UtcNow;

        public void Dispose()
        {
            FileStream.Dispose();
        }
    }

    public BtFsSession(Stream stream, SandboxPathResolver localSandbox, string? deviceName = null)
    {
        _stream = stream;
        _localSandbox = localSandbox;
        _deviceName = string.IsNullOrWhiteSpace(deviceName) ? Environment.MachineName : deviceName;
        _readLoopTask = Task.Run(ReadLoopAsync);
        _ = Task.Run(KeepAliveLoopAsync);
    }

    private async Task KeepAliveLoopAsync()
    {
        try
        {
            while (!_cts.IsCancellationRequested)
            {
                await Task.Delay(TimeSpan.FromSeconds(20), _cts.Token).ConfigureAwait(false);
                if (_cts.IsCancellationRequested) break;
                await PingAsync(_cts.Token).ConfigureAwait(false);
            }
        }
        catch
        {
            // Session disposed or disconnected
        }
    }

    public async Task<HelloAckPayload> HandshakeAsync(CancellationToken ct = default)
    {
        var req = new HelloPayload(
            _deviceName,
            "windows",
            BtFsConstants.AppVersion,
            BtFsConstants.ProtocolVersion,
            BtFsFrame.RecommendedChunkSize);

        var resp = await SendRequestAsync(BtFsMessageType.Hello, req, ct).ConfigureAwait(false);
        var ack = resp.DeserializeHeader<HelloAckPayload>()
                  ?? throw new InvalidDataException("Invalid HELLO_ACK payload.");
        RemoteInfo = ack;
        return ack;
    }

    public async Task<ListResPayload> ListRemoteAsync(string remotePath, CancellationToken ct = default)
    {
        var resp = await SendRequestAsync(BtFsMessageType.ListReq, new PathPayload(remotePath), ct).ConfigureAwait(false);
        return resp.DeserializeHeader<ListResPayload>()
               ?? new ListResPayload(remotePath, new(), false, "Invalid LIST_RES payload");
    }

    public async Task<OpResPayload> MakeRemoteDirectoryAsync(string remotePath, CancellationToken ct = default)
    {
        var resp = await SendRequestAsync(BtFsMessageType.MkdirReq, new PathPayload(remotePath), ct).ConfigureAwait(false);
        return resp.DeserializeHeader<OpResPayload>() ?? new OpResPayload(false, "Invalid OP_RES");
    }

    public async Task<OpResPayload> DeleteRemoteAsync(string remotePath, CancellationToken ct = default)
    {
        var resp = await SendRequestAsync(BtFsMessageType.DeleteReq, new PathPayload(remotePath), ct).ConfigureAwait(false);
        return resp.DeserializeHeader<OpResPayload>() ?? new OpResPayload(false, "Invalid OP_RES");
    }

    public async Task<OpResPayload> RenameRemoteAsync(string remotePath, string newName, CancellationToken ct = default)
    {
        var resp = await SendRequestAsync(BtFsMessageType.RenameReq, new RenamePayload(remotePath, newName), ct).ConfigureAwait(false);
        return resp.DeserializeHeader<OpResPayload>() ?? new OpResPayload(false, "Invalid OP_RES");
    }

    public async Task<WifiReadyPayload> OfferWifiAsync(WifiOfferPayload offer, CancellationToken ct = default)
    {
        var resp = await SendRequestAsync(BtFsMessageType.WifiOffer, offer, ct).ConfigureAwait(false);
        return resp.DeserializeHeader<WifiReadyPayload>() ?? new WifiReadyPayload(false, Error: "Invalid WIFI_READY");
    }

    public async Task<VerifyResPayload> UploadFileAsync(
        string localPath,
        string remoteDestPath,
        string overwrite = "rename",
        bool deleteLocalOnSuccess = false,
        CancellationToken ct = default,
        bool allowArbitraryLocalSource = false)
    {
        var safeLocal = allowArbitraryLocalSource
            ? Path.GetFullPath(localPath)
            : _localSandbox.ResolveAllowedPath(localPath);
        if (!File.Exists(safeLocal))
            throw new FileNotFoundException("Local file not found.", safeLocal);

        var fileInfo = new FileInfo(safeLocal);
        var sha256 = await ComputeSha256Async(safeLocal, ct).ConfigureAwait(false);
        var transferId = Guid.NewGuid().ToString("N");

        var initResp = await SendRequestAsync(
            BtFsMessageType.PutInit,
            new PutInitPayload(transferId, remoteDestPath, fileInfo.Length, sha256, overwrite),
            ct).ConfigureAwait(false);

        var ack = initResp.DeserializeHeader<PutAckPayload>()
                  ?? throw new InvalidDataException("Invalid PUT_ACK payload.");
        if (!ack.Accepted)
            throw new IOException(ack.Error ?? "Remote rejected upload.");

        var chunkSize = BtFsFrame.RecommendedChunkSize;
        var buffer = new byte[chunkSize];
        long offset = 0;
        var started = DateTime.UtcNow;

        try
        {
            await using var fs = new FileStream(safeLocal, FileMode.Open, FileAccess.Read, FileShare.Read, chunkSize, useAsync: true);
            while (true)
            {
                ct.ThrowIfCancellationRequested();
                var read = await fs.ReadAsync(buffer.AsMemory(0, chunkSize), ct).ConfigureAwait(false);
                if (read == 0) break;

                var chunk = read == buffer.Length ? buffer.ToArray() : buffer[..read];
                await SendOneWayAsync(
                    BtFsMessageType.DataChunk,
                    new DataChunkPayload(transferId, offset),
                    chunk,
                    ct).ConfigureAwait(false);

                offset += read;
                var elapsed = Math.Max((DateTime.UtcNow - started).TotalSeconds, 0.001);
                ProgressChanged?.Invoke(new TransferProgress(transferId, fileInfo.Name, true, offset, fileInfo.Length, offset / elapsed));
            }
        }
        catch
        {
            await TrySendCancelAsync(transferId, "Cancelled by sender").ConfigureAwait(false);
            throw;
        }

        var finishResp = await SendRequestAsync(BtFsMessageType.PutFinish, new PutFinishPayload(transferId, sha256), ct).ConfigureAwait(false);
        var verify = finishResp.DeserializeHeader<VerifyResPayload>()
                     ?? throw new InvalidDataException("Invalid VERIFY_RES payload.");

        if (verify.Ok && deleteLocalOnSuccess)
        {
            File.Delete(safeLocal);
        }

        return verify;
    }

    public async Task<string> DownloadFileAsync(
        string remotePath,
        string localDestPath,
        string overwrite = "rename",
        bool deleteRemoteOnSuccess = false,
        CancellationToken ct = default,
        bool allowArbitraryLocalDest = false)
    {
        var safeLocalDest = allowArbitraryLocalDest
            ? Path.GetFullPath(localDestPath)
            : _localSandbox.ResolveAllowedPath(localDestPath);
        var transferId = Guid.NewGuid().ToString("N");

        var finalPath = SandboxPathResolver.ResolveConflictPath(safeLocalDest, overwrite);
        var parentDir = Path.GetDirectoryName(finalPath);
        if (!string.IsNullOrEmpty(parentDir))
            Directory.CreateDirectory(parentDir);

        var tempPath = finalPath + ".btpart";
        var fs = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, BtFsFrame.RecommendedChunkSize, useAsync: true);
        var incoming = new IncomingTransfer
        {
            TransferId = transferId,
            FinalPath = finalPath,
            TempPath = tempPath,
            FileStream = fs,
            TotalBytes = 0,
        };
        _incomingTransfers[transferId] = incoming;

        // Wait until remote completes streaming and sends VerifyRes or error
        // Actually for GET, remote streams chunks and sends PutFinish; HandleIncomingPutFinish finalizes it.
        // We register a completion waiter keyed by a special reqId or poll via TaskCompletionSource:
        var tcs = new TaskCompletionSource<VerifyResPayload>(TaskCreationOptions.RunContinuationsAsynchronously);
        _getCompletions[transferId] = tcs;

        // Chunks can arrive right behind GET_META, so the transfer must be registered before asking for it.
        try
        {
            var metaResp = await SendRequestAsync(BtFsMessageType.GetReq, new GetReqPayload(transferId, remotePath), ct).ConfigureAwait(false);
            var meta = metaResp.DeserializeHeader<GetMetaPayload>()
                       ?? throw new InvalidDataException("Invalid GET_META payload.");
            if (!meta.Ok)
                throw new IOException(meta.Error ?? "Remote failed to read file.");
            incoming.TotalBytes = meta.FileSize;
        }
        catch
        {
            _getCompletions.TryRemove(transferId, out _);
            if (_incomingTransfers.TryRemove(transferId, out _))
            {
                incoming.Dispose();
                TryDeleteFile(tempPath);
            }
            throw;
        }

        using var reg = ct.Register(() =>
        {
            tcs.TrySetCanceled(ct);
            _ = TrySendCancelAsync(transferId, "Cancelled by receiver");
        });

        var verify = await tcs.Task.ConfigureAwait(false);
        if (!verify.Ok)
            throw new IOException(verify.Error ?? "Downloaded file hash mismatch.");

        if (deleteRemoteOnSuccess)
        {
            var del = await DeleteRemoteAsync(remotePath, ct).ConfigureAwait(false);
            if (!del.Ok)
                throw new IOException($"Copied successfully, but failed to delete remote source: {del.Error}");
        }

        return verify.FinalPath;
    }

    private readonly ConcurrentDictionary<string, TaskCompletionSource<VerifyResPayload>> _getCompletions = new();

    public async Task<bool> PingAsync(CancellationToken ct = default)
    {
        try
        {
            var resp = await SendRequestAsync(BtFsMessageType.Ping, new PingPongPayload(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()), ct).ConfigureAwait(false);
            return resp.Type == BtFsMessageType.Pong;
        }
        catch
        {
            return false;
        }
    }

    private async Task<BtFsFrame> SendRequestAsync<T>(BtFsMessageType type, T header, CancellationToken ct)
    {
        var reqId = Interlocked.Increment(ref _nextReqId);
        var tcs = new TaskCompletionSource<BtFsFrame>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pendingRequests[reqId] = tcs;

        using var reg = ct.Register(() =>
        {
            if (_pendingRequests.TryRemove(reqId, out var pending))
                pending.TrySetCanceled(ct);
        });

        try
        {
            var frame = BtFsFrame.Create(type, reqId, header);
            await WriteFrameAsync(frame, ct).ConfigureAwait(false);
            return await tcs.Task.ConfigureAwait(false);
        }
        catch
        {
            _pendingRequests.TryRemove(reqId, out _);
            throw;
        }
    }

    private Task SendOneWayAsync<T>(BtFsMessageType type, T header, byte[]? payload = null, CancellationToken ct = default)
    {
        var reqId = Interlocked.Increment(ref _nextReqId);
        var frame = BtFsFrame.Create(type, reqId, header, payload);
        return WriteFrameAsync(frame, ct);
    }

    private Task SendReplyAsync<T>(uint reqId, BtFsMessageType type, T header, BtFsFlags flags = BtFsFlags.None)
    {
        var frame = BtFsFrame.Create(type, reqId, header, null, flags);
        return WriteFrameAsync(frame, _cts.Token);
    }

    private async Task WriteFrameAsync(BtFsFrame frame, CancellationToken ct)
    {
        var bytes = frame.ToBytes();
        await _writeLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await _stream.WriteAsync(bytes, ct).ConfigureAwait(false);
            await _stream.FlushAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private async Task TrySendCancelAsync(string transferId, string reason)
    {
        try
        {
            await SendOneWayAsync(BtFsMessageType.Cancel, new CancelPayload(transferId, reason), null, CancellationToken.None).ConfigureAwait(false);
        }
        catch
        {
            // Ignore errors while sending best-effort cancel
        }
    }

    private async Task ReadLoopAsync()
    {
        var disconnectReason = "Connection closed.";
        try
        {
            while (!_cts.IsCancellationRequested)
            {
                var frame = await BtFsFrame.ReadAsync(_stream, _cts.Token).ConfigureAwait(false);
                if (frame is null) break;

                if (IsResponseType(frame.Type))
                {
                    if (_pendingRequests.TryRemove(frame.ReqId, out var tcs))
                    {
                        tcs.TrySetResult(frame);
                    }
                    continue;
                }

                // Dispatch incoming requests concurrently? No, keep sequential per-stream or Task.Run for non-blocking GetReq
                await HandleIncomingRequestAsync(frame).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            disconnectReason = "Disconnected.";
        }
        catch (Exception ex)
        {
            disconnectReason = ex.Message;
        }
        finally
        {
            CleanupAllState(disconnectReason);
            Disconnected?.Invoke(disconnectReason);
        }
    }

    private static bool IsResponseType(BtFsMessageType type) => type is
        BtFsMessageType.HelloAck or
        BtFsMessageType.ListRes or
        BtFsMessageType.OpRes or
        BtFsMessageType.PutAck or
        BtFsMessageType.VerifyRes or
        BtFsMessageType.GetMeta or
        BtFsMessageType.Pong or
        BtFsMessageType.WifiReady;

    private async Task HandleIncomingRequestAsync(BtFsFrame frame)
    {
        switch (frame.Type)
        {
            case BtFsMessageType.Hello:
                var helloAck = new HelloAckPayload(
                    _deviceName,
                    "windows",
                    BtFsConstants.AppVersion,
                    BtFsConstants.ProtocolVersion,
                    _localSandbox.Roots.ToList());
                await SendReplyAsync(frame.ReqId, BtFsMessageType.HelloAck, helloAck).ConfigureAwait(false);
                break;

            case BtFsMessageType.Ping:
                var ping = frame.DeserializeHeader<PingPongPayload>() ?? new PingPongPayload(0);
                await SendReplyAsync(frame.ReqId, BtFsMessageType.Pong, ping).ConfigureAwait(false);
                break;

            case BtFsMessageType.ListReq:
                await HandleListReqAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.MkdirReq:
                await HandleMkdirReqAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.DeleteReq:
                await HandleDeleteReqAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.RenameReq:
                await HandleRenameReqAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.PutInit:
                await HandlePutInitAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.DataChunk:
                await HandleDataChunkAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.PutFinish:
                await HandlePutFinishAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.GetReq:
                await HandleGetReqAsync(frame).ConfigureAwait(false);
                break;

            case BtFsMessageType.Cancel:
                HandleCancel(frame);
                break;
        }
    }

    private Task HandleListReqAsync(BtFsFrame frame)
    {
        var req = frame.DeserializeHeader<PathPayload>();
        try
        {
            var requested = string.IsNullOrWhiteSpace(req?.Path)
                ? (_localSandbox.Roots.FirstOrDefault()?.Path ?? throw new InvalidOperationException("No shared roots configured."))
                : req.Path;
            var safePath = _localSandbox.ResolveAllowedPath(requested);
            if (!Directory.Exists(safePath))
                return SendReplyAsync(frame.ReqId, BtFsMessageType.ListRes, new ListResPayload(safePath, new(), false, "Directory not found."));

            var dirInfo = new DirectoryInfo(safePath);
            var entries = dirInfo.EnumerateFileSystemInfos()
                .OrderByDescending(e => (e.Attributes & FileAttributes.Directory) != 0)
                .ThenBy(e => e.Name, StringComparer.OrdinalIgnoreCase)
                .Select(e =>
                {
                    var isDir = (e.Attributes & FileAttributes.Directory) != 0;
                    var size = isDir ? 0L : ((FileInfo)e).Length;
                    return new FileEntryDto(e.Name, e.FullName, isDir, size, e.LastWriteTimeUtc.ToString("O"));
                })
                .ToList();

            return SendReplyAsync(frame.ReqId, BtFsMessageType.ListRes, new ListResPayload(safePath, entries));
        }
        catch (Exception ex)
        {
            return SendReplyAsync(frame.ReqId, BtFsMessageType.ListRes, new ListResPayload(req?.Path ?? string.Empty, new(), false, ex.Message), BtFsFlags.Error);
        }
    }

    private Task HandleMkdirReqAsync(BtFsFrame frame)
    {
        try
        {
            var req = frame.DeserializeHeader<PathPayload>() ?? throw new InvalidDataException("Missing path.");
            var safe = _localSandbox.ResolveAllowedPath(req.Path);
            Directory.CreateDirectory(safe);
            RemoteDirectoryChanged?.Invoke();
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(true));
        }
        catch (Exception ex)
        {
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(false, ex.Message), BtFsFlags.Error);
        }
    }

    private Task HandleDeleteReqAsync(BtFsFrame frame)
    {
        try
        {
            var req = frame.DeserializeHeader<PathPayload>() ?? throw new InvalidDataException("Missing path.");
            var safe = _localSandbox.ResolveAllowedPath(req.Path);
            if (_localSandbox.Roots.Any(r => string.Equals(r.Path, safe, StringComparison.OrdinalIgnoreCase)))
                throw new UnauthorizedAccessException("Cannot delete a shared root folder.");

            if (Directory.Exists(safe))
                Directory.Delete(safe, recursive: true);
            else if (File.Exists(safe))
                File.Delete(safe);
            else
                throw new FileNotFoundException("Target not found.", safe);

            RemoteDirectoryChanged?.Invoke();
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(true));
        }
        catch (Exception ex)
        {
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(false, ex.Message), BtFsFlags.Error);
        }
    }

    private Task HandleRenameReqAsync(BtFsFrame frame)
    {
        try
        {
            var req = frame.DeserializeHeader<RenamePayload>() ?? throw new InvalidDataException("Missing rename payload.");
            var safe = _localSandbox.ResolveAllowedPath(req.Path);
            var cleanName = SandboxPathResolver.ValidateSingleName(req.NewName);
            var parent = Path.GetDirectoryName(safe) ?? throw new InvalidOperationException("No parent directory.");
            var dest = _localSandbox.ResolveAllowedPath(Path.Combine(parent, cleanName));

            if (string.Equals(safe, dest, StringComparison.OrdinalIgnoreCase))
            {
                if (string.Equals(safe, dest, StringComparison.Ordinal))
                    return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(true));

                var temp = Path.Combine(parent, $".bt_tmp_{Guid.NewGuid():N}");
                if (Directory.Exists(safe)) { Directory.Move(safe, temp); Directory.Move(temp, dest); }
                else if (File.Exists(safe)) { File.Move(safe, temp); File.Move(temp, dest); }
                else throw new FileNotFoundException("Target not found.", safe);
            }
            else if (Directory.Exists(safe))
                Directory.Move(safe, dest);
            else if (File.Exists(safe))
                File.Move(safe, dest);
            else
                throw new FileNotFoundException("Target not found.", safe);

            RemoteDirectoryChanged?.Invoke();
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(true));
        }
        catch (Exception ex)
        {
            return SendReplyAsync(frame.ReqId, BtFsMessageType.OpRes, new OpResPayload(false, ex.Message), BtFsFlags.Error);
        }
    }

    private Task HandlePutInitAsync(BtFsFrame frame)
    {
        try
        {
            var req = frame.DeserializeHeader<PutInitPayload>() ?? throw new InvalidDataException("Missing PUT_INIT payload.");
            var safeDest = _localSandbox.ResolveAllowedPath(req.DestPath);
            var finalPath = SandboxPathResolver.ResolveConflictPath(safeDest, req.Overwrite);
            var parentDir = Path.GetDirectoryName(finalPath);
            if (!string.IsNullOrEmpty(parentDir))
                Directory.CreateDirectory(parentDir);

            var tempPath = finalPath + ".btpart";
            var fs = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, BtFsFrame.RecommendedChunkSize, useAsync: true);
            _incomingTransfers[req.TransferId] = new IncomingTransfer
            {
                TransferId = req.TransferId,
                FinalPath = finalPath,
                TempPath = tempPath,
                FileStream = fs,
                TotalBytes = req.FileSize,
            };

            return SendReplyAsync(frame.ReqId, BtFsMessageType.PutAck, new PutAckPayload(req.TransferId, true, finalPath));
        }
        catch (Exception ex)
        {
            return SendReplyAsync(frame.ReqId, BtFsMessageType.PutAck, new PutAckPayload(string.Empty, false, string.Empty, ex.Message), BtFsFlags.Error);
        }
    }

    private async Task HandleDataChunkAsync(BtFsFrame frame)
    {
        var chunkMeta = frame.DeserializeHeader<DataChunkPayload>();
        if (chunkMeta is null || !_incomingTransfers.TryGetValue(chunkMeta.TransferId, out var transfer))
            return;

        await transfer.FileStream.WriteAsync(frame.Payload, _cts.Token).ConfigureAwait(false);
        transfer.ReceivedBytes += frame.Payload.Length;

        var elapsed = Math.Max((DateTime.UtcNow - transfer.StartedUtc).TotalSeconds, 0.001);
        ProgressChanged?.Invoke(new TransferProgress(
            transfer.TransferId,
            Path.GetFileName(transfer.FinalPath),
            false,
            transfer.ReceivedBytes,
            transfer.TotalBytes,
            transfer.ReceivedBytes / elapsed));
    }

    private async Task HandlePutFinishAsync(BtFsFrame frame)
    {
        var finish = frame.DeserializeHeader<PutFinishPayload>();
        if (finish is null || !_incomingTransfers.TryRemove(finish.TransferId, out var transfer))
        {
            var errRes = new VerifyResPayload(finish?.TransferId ?? string.Empty, false, string.Empty, string.Empty, "Unknown transferId.");
            await SendReplyAsync(frame.ReqId, BtFsMessageType.VerifyRes, errRes, BtFsFlags.Error).ConfigureAwait(false);
            return;
        }

        string actualHash = string.Empty;
        try
        {
            await transfer.FileStream.FlushAsync(_cts.Token).ConfigureAwait(false);
            transfer.Dispose();

            actualHash = await ComputeSha256Async(transfer.TempPath, _cts.Token).ConfigureAwait(false);
            if (!string.Equals(actualHash, finish.Sha256, StringComparison.OrdinalIgnoreCase))
            {
                TryDeleteFile(transfer.TempPath);
                var failRes = new VerifyResPayload(finish.TransferId, false, actualHash, transfer.FinalPath, "SHA-256 verification failed.");
                if (_getCompletions.TryRemove(finish.TransferId, out var getWaiter))
                    getWaiter.TrySetResult(failRes);
                await SendReplyAsync(frame.ReqId, BtFsMessageType.VerifyRes, failRes, BtFsFlags.Error).ConfigureAwait(false);
                return;
            }

            if (File.Exists(transfer.FinalPath))
                File.Delete(transfer.FinalPath);
            File.Move(transfer.TempPath, transfer.FinalPath);

            var okRes = new VerifyResPayload(finish.TransferId, true, actualHash, transfer.FinalPath);
            RemoteDirectoryChanged?.Invoke();
            if (_getCompletions.TryRemove(finish.TransferId, out var okWaiter))
                okWaiter.TrySetResult(okRes);
            await SendReplyAsync(frame.ReqId, BtFsMessageType.VerifyRes, okRes).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            transfer.Dispose();
            TryDeleteFile(transfer.TempPath);
            var exRes = new VerifyResPayload(finish.TransferId, false, actualHash, transfer.FinalPath, ex.Message);
            if (_getCompletions.TryRemove(finish.TransferId, out var errWaiter))
                errWaiter.TrySetResult(exRes);
            await SendReplyAsync(frame.ReqId, BtFsMessageType.VerifyRes, exRes, BtFsFlags.Error).ConfigureAwait(false);
        }
    }

    private async Task HandleGetReqAsync(BtFsFrame frame)
    {
        var req = frame.DeserializeHeader<GetReqPayload>();
        if (req is null)
        {
            await SendReplyAsync(frame.ReqId, BtFsMessageType.GetMeta, new GetMetaPayload(string.Empty, string.Empty, 0, string.Empty, false, "Missing GET_REQ payload."), BtFsFlags.Error).ConfigureAwait(false);
            return;
        }

        string safePath;
        long size;
        string sha256;
        try
        {
            safePath = _localSandbox.ResolveAllowedPath(req.RemotePath);
            if (!File.Exists(safePath))
                throw new FileNotFoundException("Remote file not found.", safePath);
            size = new FileInfo(safePath).Length;
            sha256 = await ComputeSha256Async(safePath, _cts.Token).ConfigureAwait(false);
            await SendReplyAsync(frame.ReqId, BtFsMessageType.GetMeta, new GetMetaPayload(req.TransferId, Path.GetFileName(safePath), size, sha256, true)).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            await SendReplyAsync(frame.ReqId, BtFsMessageType.GetMeta, new GetMetaPayload(req.TransferId, string.Empty, 0, string.Empty, false, ex.Message), BtFsFlags.Error).ConfigureAwait(false);
            return;
        }

        // Stream chunks in background so the read loop can continue processing incoming frames (e.g. Cancel, VerifyRes)
        _ = Task.Run(async () =>
        {
            var chunkSize = BtFsFrame.RecommendedChunkSize;
            var buffer = new byte[chunkSize];
            long offset = 0;
            try
            {
                await using var fs = new FileStream(safePath, FileMode.Open, FileAccess.Read, FileShare.Read, chunkSize, useAsync: true);
                while (!_cts.IsCancellationRequested)
                {
                    var read = await fs.ReadAsync(buffer.AsMemory(0, chunkSize), _cts.Token).ConfigureAwait(false);
                    if (read == 0) break;
                    var chunk = read == buffer.Length ? buffer.ToArray() : buffer[..read];
                    await SendOneWayAsync(BtFsMessageType.DataChunk, new DataChunkPayload(req.TransferId, offset), chunk, _cts.Token).ConfigureAwait(false);
                    offset += read;
                }
                await SendRequestAsync(BtFsMessageType.PutFinish, new PutFinishPayload(req.TransferId, sha256), _cts.Token).ConfigureAwait(false);
            }
            catch
            {
                await TrySendCancelAsync(req.TransferId, "Upload stream aborted").ConfigureAwait(false);
            }
        });
    }

    private void HandleCancel(BtFsFrame frame)
    {
        var cancel = frame.DeserializeHeader<CancelPayload>();
        if (cancel is null) return;

        if (_incomingTransfers.TryRemove(cancel.TransferId, out var transfer))
        {
            transfer.Dispose();
            TryDeleteFile(transfer.TempPath);
        }
        if (_getCompletions.TryRemove(cancel.TransferId, out var waiter))
        {
            waiter.TrySetCanceled();
        }
    }

    private void CleanupAllState(string reason)
    {
        foreach (var kv in _pendingRequests)
        {
            if (_pendingRequests.TryRemove(kv.Key, out var tcs))
                tcs.TrySetException(new IOException(reason));
        }
        foreach (var kv in _incomingTransfers)
        {
            if (_incomingTransfers.TryRemove(kv.Key, out var transfer))
            {
                transfer.Dispose();
                TryDeleteFile(transfer.TempPath);
            }
        }
        foreach (var kv in _getCompletions)
        {
            if (_getCompletions.TryRemove(kv.Key, out var tcs))
                tcs.TrySetException(new IOException(reason));
        }
    }

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path)) File.Delete(path);
        }
        catch
        {
            // Ignore cleanup failure
        }
    }

    public static async Task<string> ComputeSha256Async(string filePath, CancellationToken ct = default)
    {
        await using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, useAsync: true);
        var hash = await SHA256.HashDataAsync(fs, ct).ConfigureAwait(false);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public async ValueTask DisposeAsync()
    {
        if (!_cts.IsCancellationRequested)
        {
            _cts.Cancel();
        }
        try
        {
            await _stream.DisposeAsync().ConfigureAwait(false);
        }
        catch { }
        try
        {
            await _readLoopTask.ConfigureAwait(false);
        }
        catch { }
        _writeLock.Dispose();
        _cts.Dispose();
    }
}
