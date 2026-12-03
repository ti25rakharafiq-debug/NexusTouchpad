using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using MQTTnet;
using MQTTnet.Client;

namespace NexusTouchpadPC;

internal enum LinkKind { None, Lan, Cloud }

internal readonly record struct LinkStatus(LinkKind Kind, string Peer);

/// <summary>Direct LAN UDP listener plus MQTT rendezvous / cloud relay.</summary>
internal sealed class NetworkServer : IDisposable
{
    public const int UdpPort = 50506;

    private const string BrokerHost = "broker.emqx.io";
    private const int BrokerPort = 1883;
    private const long PresenceIntervalMs = 15_000;
    private const long LinkTimeoutMs = 15_000;

    private const byte CmdMouse = 0x01;
    private const byte CmdZoom = 0x02;
    private const byte CmdShortcut = 0x03;
    private const byte CmdText = 0x04;
    private const byte CmdPing = 0x10;
    private const byte CmdPong = 0x11;

    private readonly record struct Session(string AppId, string Pin, bool Cloud);

    private readonly InputInjector _injector = new();
    private readonly object _gate = new();
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _wake = new(0, 1);

    private Session _wanted;
    private readonly HashSet<string> _approved = new();
    private readonly HashSet<string> _denied = new();
    private string? _pendingPeer;
    private LinkKind _linkKind;
    private string _linkPeer = "";
    private long _linkTick;

    private Socket? _udp;
    private Task? _mqttTask;
    private volatile bool _brokerOnline;

    public event Action<string>? ApprovalRequested;

    public bool BrokerOnline => _brokerOnline;

    public string? UdpError { get; private set; }

    public NetworkServer(string appId, string pin)
    {
        _wanted = new Session(appId, pin, false);
    }

    public void Start()
    {
        StartUdp();
        _mqttTask = Task.Run(() => MqttLoopAsync(_cts.Token));
    }

    public void SetCredentials(string appId, string pin)
    {
        lock (_gate)
        {
            _wanted = _wanted with { AppId = appId, Pin = pin };
            ResetPeersLocked();
        }
        _injector.ReleaseAll();
        Wake();
    }

    public void SetCloudEnabled(bool enabled)
    {
        lock (_gate)
        {
            _wanted = _wanted with { Cloud = enabled };
            if (!enabled && _linkKind == LinkKind.Cloud) _linkKind = LinkKind.None;
        }
        _injector.ReleaseAll();
        Wake();
    }

    public void ResolveApproval(string peer, bool allow)
    {
        lock (_gate)
        {
            if (_pendingPeer != peer) return;
            _pendingPeer = null;
            (allow ? _approved : _denied).Add(peer);
        }
    }

    public LinkStatus PollLink()
    {
        bool expired = false;
        LinkStatus status;
        lock (_gate)
        {
            if (_linkKind != LinkKind.None && Environment.TickCount64 - _linkTick > LinkTimeoutMs)
            {
                _linkKind = LinkKind.None;
                expired = true;
            }
            status = new LinkStatus(_linkKind, _linkPeer);
        }
        if (expired) _injector.ReleaseAll();
        return status;
    }

    public static string[] GetLocalIPv4()
    {
        try
        {
            return NetworkInterface.GetAllNetworkInterfaces()
                .Where(n => n.OperationalStatus == OperationalStatus.Up
                            && n.NetworkInterfaceType != NetworkInterfaceType.Loopback
                            && n.NetworkInterfaceType != NetworkInterfaceType.Tunnel)
                .Select(n => n.GetIPProperties())
                .OrderByDescending(p => p.GatewayAddresses.Any(g =>
                    g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)))
                .SelectMany(p => p.UnicastAddresses)
                .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
                .Select(a => a.Address.ToString())
                .Where(ip => !ip.StartsWith("169.254.", StringComparison.Ordinal))
                .Distinct()
                .ToArray();
        }
        catch (NetworkInformationException)
        {
            return Array.Empty<string>();
        }
    }

    public void Dispose()
    {
        if (_cts.IsCancellationRequested) return;
        _cts.Cancel();
        _udp?.Dispose();
        try { _mqttTask?.Wait(3000); }
        catch (AggregateException) { }
        _injector.ReleaseAll();
    }

    private void StartUdp()
    {
        Socket? socket = null;
        try
        {
            socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            const int SioUdpConnReset = unchecked((int)0x9800000C);
            socket.IOControl(SioUdpConnReset, new byte[4], null);
            socket.Bind(new IPEndPoint(IPAddress.Any, UdpPort));
        }
        catch (SocketException ex)
        {
            socket?.Dispose();
            UdpError = ex.SocketErrorCode.ToString();
            return;
        }

        _udp = socket;
        new Thread(() => UdpLoop(socket))
        {
            IsBackground = true,
            Name = "NexusUdp",
            Priority = ThreadPriority.AboveNormal,
        }.Start();
    }

    private void UdpLoop(Socket socket)
    {
        var buffer = new byte[2048];
        while (!_cts.IsCancellationRequested)
        {
            try
            {
                EndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                int length = socket.ReceiveFrom(buffer, ref remote);
                var packet = buffer.AsSpan(0, length).ToArray();
                if (!IsNexusPacket(packet)) continue;

                string peer = ((IPEndPoint)remote).Address.ToString();
                bool approved = CheckPeer(peer);

                if (TryBuildPong(packet, out var pong))
                    socket.SendTo(pong, remote);
                else if (approved)
                    Dispatch(packet);

                if (approved) MarkLink(LinkKind.Lan, peer);
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException)
            {
                if (_cts.IsCancellationRequested) break;
                Thread.Sleep(10);
            }
        }
    }

    private bool CheckPeer(string peer)
    {
        bool ask = false;
        lock (_gate)
        {
            if (_approved.Contains(peer)) return true;
            if (_pendingPeer == null && !_denied.Contains(peer) && _denied.Count < 64)
            {
                _pendingPeer = peer;
                ask = true;
            }
        }
        if (ask) ApprovalRequested?.Invoke(peer);
        return false;
    }

    private void ResetPeersLocked()
    {
        _approved.Clear();
        _denied.Clear();
        _pendingPeer = null;
        _linkKind = LinkKind.None;
    }

    private static bool IsNexusPacket(byte[] p) => p.Length >= 3 && p[0] == 0x4E && p[1] == 0x54;

    private static bool TryBuildPong(byte[] p, out byte[] pong)
    {
        pong = Array.Empty<byte>();
        if (p[2] != CmdPing || p.Length < 10) return false;
        pong = p.AsSpan(0, Math.Min(p.Length, 11)).ToArray();
        pong[2] = CmdPong;
        return true;
    }

    private void Dispatch(byte[] p)
    {
        switch (p[2])
        {
            case CmdMouse when p.Length >= 8:
                _injector.ApplyMouse(p[3], (sbyte)p[4], (sbyte)p[5], (sbyte)p[7], (sbyte)p[6]);
                break;
            case CmdZoom when p.Length >= 5:
                _injector.Zoom((sbyte)p[3]);
                break;
            case CmdShortcut when p.Length >= 4:
                _injector.Shortcut(p[3]);
                break;
            case CmdText when p.Length >= 4 && p.Length >= 4 + p[3]:
                _injector.TypeText(Encoding.UTF8.GetString(p, 4, p[3]));
                break;
        }
    }

    private void MarkLink(LinkKind kind, string peer)
    {
        lock (_gate)
        {
            _linkKind = kind;
            _linkPeer = peer;
            _linkTick = Environment.TickCount64;
        }
    }

    private static string HostTopic(string appId) => $"nexustouchpad/v1/host/{appId}";
    private static string CmdTopic(Session s) => $"nexustouchpad/v1/cmd/{s.AppId}/{s.Pin}";
    private static string AckTopic(Session s) => $"nexustouchpad/v1/ack/{s.AppId}/{s.Pin}";

    private Session Wanted()
    {
        lock (_gate) return _wanted;
    }

    private void Wake()
    {
        try { _wake.Release(); }
        catch (SemaphoreFullException) { }
    }

    private async Task MqttLoopAsync(CancellationToken ct)
    {
        var factory = new MqttFactory();
        using var client = factory.CreateMqttClient();
        client.ApplicationMessageReceivedAsync += e => OnMqttMessageAsync(client, e.ApplicationMessage, ct);

        Session? active = null;
        string? ownedAppId = null;
        long lastPresence = 0;

        while (!ct.IsCancellationRequested)
        {
            try
            {
                var wanted = Wanted();

                if (client.IsConnected && active != wanted)
                {
                    if (ownedAppId != null && ownedAppId != wanted.AppId)
                    {
                        await PublishAsync(client, HostTopic(ownedAppId), Array.Empty<byte>(), true, ct);
                        ownedAppId = null;
                    }
                    await client.DisconnectAsync();
                }

                if (!client.IsConnected)
                {
                    _brokerOnline = false;
                    active = null;

                    var options = new MqttClientOptionsBuilder()
                        .WithTcpServer(BrokerHost, BrokerPort)
                        .WithClientId("ntpc-" + Guid.NewGuid().ToString("N"))
                        .WithCleanSession()
                        .WithKeepAlivePeriod(TimeSpan.FromSeconds(30))
                        .WithWillTopic(HostTopic(wanted.AppId))
                        .WithWillPayload(Array.Empty<byte>())
                        .WithWillRetain(true)
                        .Build();

                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    timeout.CancelAfter(TimeSpan.FromSeconds(10));
                    await client.ConnectAsync(options, timeout.Token);

                    if (wanted.Cloud)
                    {
                        var subscribe = factory.CreateSubscribeOptionsBuilder()
                            .WithTopicFilter(f => f.WithTopic(CmdTopic(wanted)))
                            .Build();
                        await client.SubscribeAsync(subscribe, timeout.Token);
                    }

                    active = wanted;
                    lastPresence = 0;
                }

                _brokerOnline = true;

                if (lastPresence == 0 || Environment.TickCount64 - lastPresence >= PresenceIntervalMs)
                {
                    var json = JsonSerializer.SerializeToUtf8Bytes(new
                    {
                        pin = wanted.Pin,
                        host = Environment.MachineName,
                        ips = GetLocalIPv4(),
                        udpPort = UdpPort,
                        ts = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
                    });
                    await PublishAsync(client, HostTopic(wanted.AppId), json, true, ct);
                    ownedAppId = wanted.AppId;
                    lastPresence = Environment.TickCount64;
                }

                await _wake.WaitAsync(500, ct);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception)
            {
                _brokerOnline = false;
                try { await Task.Delay(3000, ct); }
                catch (OperationCanceledException) { break; }
            }
        }

        try
        {
            if (client.IsConnected)
            {
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                if (ownedAppId != null)
                    await PublishAsync(client, HostTopic(ownedAppId), Array.Empty<byte>(), true, timeout.Token);
                await client.DisconnectAsync();
            }
        }
        catch (Exception)
        {
            // Shutting down.
        }
        _brokerOnline = false;
    }

    private async Task OnMqttMessageAsync(IMqttClient client, MqttApplicationMessage message, CancellationToken ct)
    {
        try
        {
            if (message.Retain) return;

            var session = Wanted();
            if (!session.Cloud || message.Topic != CmdTopic(session)) return;

            var packet = message.PayloadSegment.ToArray();
            if (!IsNexusPacket(packet)) return;

            if (TryBuildPong(packet, out var pong))
                await PublishAsync(client, AckTopic(session), pong, false, ct);
            else
                Dispatch(packet);

            MarkLink(LinkKind.Cloud, BrokerHost);
        }
        catch (Exception)
        {
            // Ignore malformed packets.
        }
    }

    private static async Task PublishAsync(IMqttClient client, string topic, byte[] payload, bool retain,
        CancellationToken ct)
    {
        var message = new MqttApplicationMessageBuilder()
            .WithTopic(topic)
            .WithPayload(payload)
            .WithRetainFlag(retain)
            .Build();
        await client.PublishAsync(message, ct);
    }
}
