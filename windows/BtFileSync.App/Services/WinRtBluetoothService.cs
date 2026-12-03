using System.IO;
using BtFileSync.Core.Protocol;
using BtFileSync.Core.Security;
using BtFileSync.Core.Transport;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Enumeration;
using Windows.Networking.Sockets;

namespace BtFileSync.App.Services;

public sealed record BluetoothPeerInfo(
    string Id,
    string Name,
    bool IsPaired,
    bool HasBtFileSyncService);

public sealed class WinRtBluetoothService : IAsyncDisposable
{
    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;
    private StreamSocket? _activeSocket;
    private DeviceWatcher? _watcher;

    public BtFsSession? ActiveSession { get; private set; }
    public BluetoothPeerInfo? ConnectedPeer { get; private set; }
    public bool IsListening => _listener is not null;

    public event Action<BluetoothPeerInfo>? DiscoveredPeer;
    public event Action<BtFsSession, BluetoothPeerInfo>? SessionConnected;
    public event Action<string>? SessionDisconnected;

    public async Task<List<BluetoothPeerInfo>> GetPairedDevicesAsync(CancellationToken ct = default)
    {
        var selector = BluetoothDevice.GetDeviceSelectorFromPairingState(true);
        var infos = await DeviceInformation.FindAllAsync(selector).AsTask(ct).ConfigureAwait(false);
        var results = new List<BluetoothPeerInfo>();

        foreach (var info in infos)
        {
            bool hasService = false;
            try
            {
                using var btDevice = await BluetoothDevice.FromIdAsync(info.Id).AsTask(ct).ConfigureAwait(false);
                if (btDevice is not null)
                {
                    var rfcomm = await btDevice.GetRfcommServicesForIdAsync(
                        RfcommServiceId.FromUuid(BtFsConstants.ServiceUuid),
                        BluetoothCacheMode.Uncached).AsTask(ct).ConfigureAwait(false);
                    hasService = rfcomm.Services.Count > 0;
                }
            }
            catch
            {
                // Device may be offline/unreachable during SDP query
            }

            results.Add(new BluetoothPeerInfo(info.Id, string.IsNullOrWhiteSpace(info.Name) ? info.Id : info.Name, true, hasService));
        }

        return results.OrderByDescending(p => p.HasBtFileSyncService).ThenBy(p => p.Name).ToList();
    }

    public void StartDiscovery()
    {
        StopDiscovery();
        var selector = BluetoothDevice.GetDeviceSelectorFromPairingState(false);
        _watcher = DeviceInformation.CreateWatcher(selector);
        _watcher.Added += (_, info) =>
        {
            if (!string.IsNullOrWhiteSpace(info.Name))
            {
                DiscoveredPeer?.Invoke(new BluetoothPeerInfo(info.Id, info.Name, false, false));
            }
        };
        _watcher.Start();
    }

    public void StopDiscovery()
    {
        if (_watcher is not null)
        {
            try
            {
                if (_watcher.Status is DeviceWatcherStatus.Started or DeviceWatcherStatus.EnumerationCompleted)
                    _watcher.Stop();
            }
            catch { }
            _watcher = null;
        }
    }

    public async Task StartListeningAsync(SandboxPathResolver sandbox, string deviceName)
    {
        StopListening();

        var serviceId = RfcommServiceId.FromUuid(BtFsConstants.ServiceUuid);
        _provider = await RfcommServiceProvider.CreateAsync(serviceId).AsTask().ConfigureAwait(false);
        _listener = new StreamSocketListener();
        _listener.ConnectionReceived += async (_, args) =>
        {
            try
            {
                await DisconnectSessionAsync().ConfigureAwait(false);
                _activeSocket = args.Socket;
                var stream = new WinRtSocketStream(args.Socket);
                var session = new BtFsSession(stream, sandbox, deviceName);
                AttachSessionEvents(session);

                var peerName = args.Socket.Information.RemoteHostName?.DisplayName ?? "Bluetooth Device";
                var peer = new BluetoothPeerInfo(peerName, peerName, true, true);
                ActiveSession = session;
                ConnectedPeer = peer;
                SessionConnected?.Invoke(session, peer);
            }
            catch (Exception ex)
            {
                SessionDisconnected?.Invoke($"수신 연결 실패: {ex.Message}");
            }
        };

        await _listener.BindServiceNameAsync(
            _provider.ServiceId.AsString(),
            SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication).AsTask().ConfigureAwait(false);

        _provider.StartAdvertising(_listener, radioDiscoverable: true);
    }

    public void StopListening()
    {
        try { _provider?.StopAdvertising(); } catch { }
        try { _listener?.Dispose(); } catch { }
        _provider = null;
        _listener = null;
    }

    public async Task<BtFsSession> ConnectAsync(
        BluetoothPeerInfo peer,
        SandboxPathResolver sandbox,
        string localDeviceName,
        CancellationToken ct = default)
    {
        await DisconnectSessionAsync().ConfigureAwait(false);

        using var btDevice = await BluetoothDevice.FromIdAsync(peer.Id).AsTask(ct).ConfigureAwait(false)
                             ?? throw new InvalidOperationException("블루투스 기기를 열 수 없습니다.");

        if (!btDevice.DeviceInformation.Pairing.IsPaired)
        {
            var pairResult = await btDevice.DeviceInformation.Pairing.PairAsync().AsTask(ct).ConfigureAwait(false);
            if (pairResult.Status is not DevicePairingResultStatus.Paired and not DevicePairingResultStatus.AlreadyPaired)
            {
                throw new InvalidOperationException($"페어링 실패: {pairResult.Status}");
            }
        }

        var rfcommResult = await btDevice.GetRfcommServicesForIdAsync(
            RfcommServiceId.FromUuid(BtFsConstants.ServiceUuid),
            BluetoothCacheMode.Uncached).AsTask(ct).ConfigureAwait(false);

        var service = rfcommResult.Services.FirstOrDefault()
                      ?? throw new InvalidOperationException("상대 기기에서 BtFileSync 앱이 수신 대기 중인지 확인해 주세요.");

        var socket = new StreamSocket();
        await socket.ConnectAsync(
            service.ConnectionHostName,
            service.ConnectionServiceName,
            SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication).AsTask(ct).ConfigureAwait(false);

        _activeSocket = socket;
        var stream = new WinRtSocketStream(socket);
        var session = new BtFsSession(stream, sandbox, localDeviceName);
        AttachSessionEvents(session);

        var ack = await session.HandshakeAsync(ct).ConfigureAwait(false);
        var connectedInfo = peer with { Name = ack.DeviceName, IsPaired = true, HasBtFileSyncService = true };

        ActiveSession = session;
        ConnectedPeer = connectedInfo;
        SessionConnected?.Invoke(session, connectedInfo);
        return session;
    }

    private void AttachSessionEvents(BtFsSession session)
    {
        session.Disconnected += reason =>
        {
            if (ReferenceEquals(ActiveSession, session))
            {
                ActiveSession = null;
                ConnectedPeer = null;
                SessionDisconnected?.Invoke(reason);
            }
        };
    }

    public async Task DisconnectSessionAsync()
    {
        var session = ActiveSession;
        ActiveSession = null;
        ConnectedPeer = null;
        if (session is not null)
        {
            await session.DisposeAsync().ConfigureAwait(false);
        }
        try { _activeSocket?.Dispose(); } catch { }
        _activeSocket = null;
    }

    public async ValueTask DisposeAsync()
    {
        StopDiscovery();
        StopListening();
        await DisconnectSessionAsync().ConfigureAwait(false);
    }

    private sealed class WinRtSocketStream : Stream
    {
        private readonly Stream _input;
        private readonly Stream _output;

        public WinRtSocketStream(StreamSocket socket)
        {
            _input = socket.InputStream.AsStreamForRead();
            _output = socket.OutputStream.AsStreamForWrite();
        }

        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => true;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() => _output.Flush();
        public override Task FlushAsync(CancellationToken ct) => _output.FlushAsync(ct);
        public override int Read(byte[] buffer, int offset, int count) => _input.Read(buffer, offset, count);
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) => _input.ReadAsync(buffer, ct);
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => _output.Write(buffer, offset, count);
        public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default) => _output.WriteAsync(buffer, ct);

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                _input.Dispose();
                _output.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
