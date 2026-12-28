// 공유기 없이 PC가 임시 Wi-Fi를 만들어 휴대폰과 직접 연결하는 서비스
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using BtFileSync.Core.Protocol;
using BtFileSync.Core.Security;
using BtFileSync.Core.Transport;
using Windows.Devices.WiFiDirect;
using Windows.Security.Credentials;

namespace BtFileSync.App.Services;

public sealed class WifiDirectService
{
    private WiFiDirectAdvertisementPublisher? _publisher;
    private WiFiDirectConnectionListener? _listener;
    private WiFiDirectDevice? _device;
    private TcpClient? _tcp;

    public BtFsSession? Session { get; private set; }

    public event Action<string>? Disconnected;

    public async Task<BtFsSession> ConnectAsync(BtFsSession control, SandboxPathResolver sandbox, string deviceName)
    {
        await StopAsync();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(90));
        try
        {
            var offer = new WifiOfferPayload(
                "DIRECT-BF-" + RandomNumberGenerator.GetHexString(6),
                RandomNumberGenerator.GetHexString(16, lowercase: true),
                RandomNumberGenerator.GetHexString(32, lowercase: true));
            await StartAccessPointAsync(offer, timeout.Token);

            var ready = await control.OfferWifiAsync(offer, timeout.Token);
            if (!ready.Ok) throw new InvalidOperationException(ready.Error ?? "휴대폰이 Wi-Fi에 연결하지 못했습니다.");

            _tcp = await ConnectTcpAsync(ready.Host, ready.Port, timeout.Token);
            var stream = _tcp.GetStream();
            await stream.WriteAsync(Encoding.ASCII.GetBytes(offer.Token), timeout.Token);

            var session = new BtFsSession(stream, sandbox, deviceName);
            Session = session;
            await session.HandshakeAsync(timeout.Token);
            session.Disconnected += _ => OnSessionLost(session);
            if (!session.IsConnected) throw new InvalidOperationException("Wi-Fi 연결이 바로 끊겼습니다.");
            return session;
        }
        catch (OperationCanceledException)
        {
            await StopAsync();
            throw new TimeoutException("시간 안에 연결되지 않았습니다. 휴대폰의 Wi-Fi가 켜져 있는지 확인해 주세요.");
        }
        catch
        {
            await StopAsync();
            throw;
        }
    }

    public async Task StopAsync()
    {
        var session = Session;
        Session = null;
        if (session is not null) await session.DisposeAsync();
        _tcp?.Dispose();
        _tcp = null;
        _device?.Dispose();
        _device = null;
        try { _publisher?.Stop(); } catch { }
        _publisher = null;
        _listener = null;
    }

    private async void OnSessionLost(BtFsSession session)
    {
        if (!ReferenceEquals(Session, session)) return;
        // Leave the read loop first: disposing the session waits for that loop to finish.
        await Task.Yield();
        await StopAsync();
        Disconnected?.Invoke("Wi-Fi 고속 연결이 끊겼습니다. 다음 전송은 블루투스를 사용합니다.");
    }

    private async Task StartAccessPointAsync(WifiOfferPayload offer, CancellationToken ct)
    {
        // Windows completes a phone's join only while someone accepts the connection request.
        _listener = new WiFiDirectConnectionListener();
        _listener.ConnectionRequested += async (_, args) =>
        {
            try
            {
                using var request = args.GetConnectionRequest();
                _device = await WiFiDirectDevice.FromIdAsync(request.DeviceInformation.Id);
            }
            catch
            {
                // The phone reports the failed join through WIFI_READY
            }
        };

        var started = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        _publisher = new WiFiDirectAdvertisementPublisher();
        _publisher.Advertisement.IsAutonomousGroupOwnerEnabled = true;
        _publisher.Advertisement.LegacySettings.IsEnabled = true;
        _publisher.Advertisement.LegacySettings.Ssid = offer.Ssid;
        _publisher.Advertisement.LegacySettings.Passphrase = new PasswordCredential { Password = offer.Passphrase };
        _publisher.StatusChanged += (_, args) =>
        {
            if (args.Status == WiFiDirectAdvertisementPublisherStatus.Started)
                started.TrySetResult();
            else if (args.Status == WiFiDirectAdvertisementPublisherStatus.Aborted)
                started.TrySetException(new InvalidOperationException($"PC에서 임시 Wi-Fi를 만들지 못했습니다. PC의 Wi-Fi가 켜져 있는지 확인해 주세요. ({args.Error})"));
        };
        _publisher.Start();
        await started.Task.WaitAsync(ct);
    }

    private static async Task<TcpClient> ConnectTcpAsync(string host, int port, CancellationToken ct)
    {
        // The PC side of the new link can take a few seconds to get its address.
        while (true)
        {
            var tcp = new TcpClient { NoDelay = true };
            try
            {
                using var attempt = CancellationTokenSource.CreateLinkedTokenSource(ct);
                attempt.CancelAfter(TimeSpan.FromSeconds(5));
                await tcp.ConnectAsync(host, port, attempt.Token);
                return tcp;
            }
            catch (Exception) when (!ct.IsCancellationRequested)
            {
                tcp.Dispose();
                await Task.Delay(500, ct);
            }
            catch
            {
                tcp.Dispose();
                throw;
            }
        }
    }
}
