using System;
using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;

namespace LensLink;

internal sealed record Phone(string Name, IPAddress Address)
{
    public override string ToString() => $"{Name}   {Address}";
}

internal static class Discovery
{
    internal const int VideoPort = 47826;
    private const int DiscoveryPort = 47827;
    private const string Reply = "LENSLINK/1 HERE ";

    private static IEnumerable<UnicastIPAddressInformation> Addresses() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .Where(item => item.OperationalStatus == OperationalStatus.Up &&
                item.NetworkInterfaceType is NetworkInterfaceType.Ethernet or NetworkInterfaceType.Wireless80211
                or NetworkInterfaceType.GigabitEthernet or NetworkInterfaceType.FastEthernetT or NetworkInterfaceType.FastEthernetFx)
            .SelectMany(item => item.GetIPProperties().UnicastAddresses)
            .Where(item => item.Address.AddressFamily == AddressFamily.InterNetwork);

    internal static bool IsLocal(IPAddress address) => address.AddressFamily == AddressFamily.InterNetwork &&
         Addresses().Any(local =>
         {
             var a = local.Address.GetAddressBytes();
             var b = address.GetAddressBytes();
             var m = local.IPv4Mask.GetAddressBytes();
             return a.Select((value, i) => (value & m[i]) == (b[i] & m[i])).All(value => value) &&
                 b[0] is > 0 and < 224 && b[0] != 127 && b[3] != 255;
         });

    internal static async Task Scan(Action<Phone> found, SemaphoreSlim scanRequested, CancellationToken stop)
    {
        using var udp = new UdpClient(AddressFamily.InterNetwork) { EnableBroadcast = true };
        udp.Client.Bind(new IPEndPoint(IPAddress.Any, 0));
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(stop);
        Task listen = Task.Run(async () =>
        {
            while (true)
            {
                var response = await udp.ReceiveAsync(lifetime.Token).ConfigureAwait(false);
                if (response.Buffer.Length > 300 || !IsLocal(response.RemoteEndPoint.Address)) continue;
                string message = Encoding.UTF8.GetString(response.Buffer);
                if (message.StartsWith(Reply, StringComparison.Ordinal))
                {
                    string name = new(message[Reply.Length..].Where(c => !char.IsControl(c)).Take(64).ToArray());
                    if (name.Length > 0) found(new Phone(name, response.RemoteEndPoint.Address));
                }
            }
        }, lifetime.Token);
        byte[] query = "LENSLINK/1 FIND"u8.ToArray();
        try
        {
            while (true)
            {
                foreach (var binding in Addresses())
                {
                    byte[] address = binding.Address.GetAddressBytes();
                    byte[] mask = binding.IPv4Mask.GetAddressBytes();
                    for (int i = 0; i < 4; i++) address[i] |= (byte)~mask[i];
                    try { await udp.SendAsync(query.AsMemory(), new IPEndPoint(new IPAddress(address), DiscoveryPort), stop).ConfigureAwait(false); }
                    catch (SocketException) { }
                }
                await scanRequested.WaitAsync(TimeSpan.FromSeconds(2), stop).ConfigureAwait(false);
            }
        }
        finally
        {
            await lifetime.CancelAsync().ConfigureAwait(false);
            try { await listen.ConfigureAwait(false); } catch (OperationCanceledException) { }
        }
    }
}

internal sealed class PhoneLink : IAsyncDisposable
{
    private readonly TcpClient client = new(AddressFamily.InterNetwork) { NoDelay = true };
    private readonly SemaphoreSlim writer = new(1, 1);
    private SslStream? channel;
    private long rttTicks;
    private int commandId;
    internal bool CameraControls { get; private set; }
    internal double? Rtt => Interlocked.Read(ref rttTicks) is long ticks && ticks > 0 ?
        ticks * 1000.0 / Stopwatch.Frequency : null;

    internal async Task<Peer> Open(IPAddress address, Peer? known, Func<CancellationToken, Task<string?>> verify,
        CancellationToken stop)
    {
        if (!Discovery.IsLocal(address)) throw new PairingFailure("Enter an IPv4 address on a local network.");
        using var networkTimeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
        networkTimeout.CancelAfter(TimeSpan.FromSeconds(7));
        await client.ConnectAsync(address, Discovery.VideoPort, networkTimeout.Token).ConfigureAwait(false);
        byte[]? fingerprint = null;
        channel = new SslStream(client.GetStream(), false, (_, cert, _, _) =>
        {
            if (cert is null) return false;
            fingerprint = SHA256.HashData(cert.GetRawCertData());
            return known is null || string.Equals(known.Fingerprint, Convert.ToHexString(fingerprint), StringComparison.Ordinal);
        });
        try
        {
            await channel.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
            {
                TargetHost = "LensLink",
                EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13
            }, networkTimeout.Token).ConfigureAwait(false);
        }
        catch (AuthenticationException) when (known != null)
        {
            throw new PairingFailure("Phone identity changed. Verify its address, then forget the old pairing if you reset the phone.");
        }
        if (fingerprint == null) throw new PairingFailure("The phone did not present a TLS identity.");
        byte[] token = known is null ? new byte[32] : Settings.Unprotect(known.ProtectedToken);
        if (token.Length != 32 || (known != null && token.All(value => value == 0)))
            throw new PairingFailure("The saved pairing is invalid. Forget this phone and pair again.");
        byte[] name = Encoding.UTF8.GetBytes(Environment.MachineName);
        await Send(1, new byte[] { 1 }.Concat(token).Concat(name).Concat(new byte[] { 0, 2 }).ToArray(),
            networkTimeout.Token).ConfigureAwait(false);
        using var pairingTimeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
        pairingTimeout.CancelAfter(TimeSpan.FromSeconds(70));
        var input = new BufferedStream(channel, 128 * 1024);
        // Keep one buffered reader for handshake and streaming. Writes go directly to the TLS stream.
        reader = input;
        if (known is null)
        {
            byte[] commitment = await Expect(2, 32, networkTimeout.Token).ConfigureAwait(false);
            byte[] nonce = RandomNumberGenerator.GetBytes(32);
            await Send(3, nonce, networkTimeout.Token).ConfigureAwait(false);
            byte[] secret = await Expect(4, 32, networkTimeout.Token).ConfigureAwait(false);
            if (commitment.Length != 32 || secret.Length != 32 ||
                !CryptographicOperations.FixedTimeEquals(commitment, Digest("LensLink pairing commitment v1", fingerprint, secret)))
                throw new PairingFailure("The phone's pairing confirmation was invalid.");
            uint digits = BinaryPrimitives.ReadUInt32BigEndian(Digest("LensLink pairing code v1", fingerprint, secret, nonce))
                % 100_000_000;
            string? code = await verify(pairingTimeout.Token).ConfigureAwait(false);
            if (code is null) throw new PairingFailure("Pairing cancelled.");
            if (!string.Equals(code.Replace(" ", ""), digits.ToString("D8", System.Globalization.CultureInfo.InvariantCulture), StringComparison.Ordinal))
                throw new PairingFailure("The pairing codes differ. Check the phone and try again.");
            await Send(5, Array.Empty<byte>(), pairingTimeout.Token).ConfigureAwait(false);
        }
        byte[] result = await Expect(6, 300, pairingTimeout.Token).ConfigureAwait(false);
        if (result.Length <= 32 || result.AsSpan(0, 32).IndexOfAnyExcept((byte)0) < 0 ||
            (known != null && !CryptographicOperations.FixedTimeEquals(result.AsSpan(0, 32), token)))
            throw new PairingFailure("The phone returned an invalid pairing receipt.");
        string model = new(Encoding.UTF8.GetString(result.AsSpan(32)).Where(c => !char.IsControl(c)).Take(64).ToArray());
        return new Peer(model, address.ToString(), Convert.ToHexString(fingerprint), Settings.Protect(result[..32]));
    }

    private Stream? reader;

    private async Task<byte[]> Expect(byte type, int max, CancellationToken stop)
    {
        byte[] header = new byte[5];
        await reader!.ReadExactlyAsync(header, stop).ConfigureAwait(false);
        int length = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(1));
        if (length < 0 || length > (header[0] == 8 ? 512 : max)) throw new IOException("Invalid response length.");
        byte[] body = new byte[length];
        await reader.ReadExactlyAsync(body, stop).ConfigureAwait(false);
        if (header[0] == 8) throw new PairingFailure(Encoding.UTF8.GetString(body));
        if (header[0] != type) throw new IOException("Unexpected response from the phone.");
        return body;
    }

    private static byte[] Digest(string domain, params byte[][] items)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        hash.AppendData(Encoding.UTF8.GetBytes(domain));
        foreach (byte[] part in items) hash.AppendData(part);
        return hash.GetHashAndReset();
    }

    private async Task Send(byte kind, ReadOnlyMemory<byte> bytes, CancellationToken stop)
    {
        byte[] packet = new byte[bytes.Length + 5];
        packet[0] = kind;
        BinaryPrimitives.WriteInt32BigEndian(packet.AsSpan(1), bytes.Length);
        bytes.CopyTo(packet.AsMemory(5));
        await writer.WaitAsync(stop).ConfigureAwait(false);
        try { await channel!.WriteAsync(packet, stop).ConfigureAwait(false); }
        finally { writer.Release(); }
    }

    internal Task Control(byte command, CancellationToken stop) => Send(20, new[] { command }, stop);

    internal Task CameraCommand(JsonObject command, int epoch, CancellationToken stop)
    {
        if (!CameraControls) throw new IOException("This phone does not support remote camera controls.");
        command["id"] = Interlocked.Increment(ref commandId);
        command["epoch"] = epoch;
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes(command,CameraProtocol.Json);
        if (bytes.Length > 4096) throw new IOException("Camera command is too large.");
        return Send(24,bytes,stop);
    }

    internal async Task Receive(VideoPipeline pipeline, Action<object> cameraMessage, CancellationToken stop)
    {
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(stop);
        Task ping = Ping(lifetime.Token);
        var header = new byte[5];
        try
        {
            while (true)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                timeout.CancelAfter(TimeSpan.FromSeconds(7));
                await reader!.ReadExactlyAsync(header, timeout.Token).ConfigureAwait(false);
                int length = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(1));
                if (header[0] == 23 && length is > 0 and <= 256 * 1024)
                {
                    byte[] message = new byte[length];
                    await reader.ReadExactlyAsync(message,timeout.Token).ConfigureAwait(false);
                    try
                    {
                        object parsed = CameraProtocol.Parse(message);
                        if (parsed is RemoteDevice info) CameraControls = info.Protocol == 2 && info.CameraControls;
                        if (CameraControls)
                        {
                            if (parsed is RemoteCamera { Pending: null } camera) pipeline.SetFrameRate(camera.Mode.Fps);
                            cameraMessage(parsed);
                        }
                    }
                    catch (JsonException ex)
                    {
                        // Malformed optional metadata must not interrupt authenticated video.
                        Trace.TraceWarning("Ignored invalid LensLink camera metadata: {0}",ex.GetType().Name);
                    }
                    continue;
                }
                if (header[0] == 22 && length == 8)
                {
                    byte[] value = new byte[8];
                    await reader.ReadExactlyAsync(value, timeout.Token).ConfigureAwait(false);
                    long delta = Stopwatch.GetTimestamp() - BinaryPrimitives.ReadInt64BigEndian(value);
                    if (delta > 0 && delta < Stopwatch.Frequency * 8) Interlocked.Exchange(ref rttTicks, delta);
                    continue;
                }
                if (header[0] != 16 || length is <= 14 or > 4 * 1024 * 1024)
                    throw new IOException("The phone sent an invalid video message.");
                byte[] buffer = ArrayPool<byte>.Shared.Rent(length);
                bool owned = true;
                try
                {
                    await reader.ReadExactlyAsync(buffer.AsMemory(0, length), timeout.Token).ConfigureAwait(false);
                    if (pipeline.Offer(buffer, length))
                        owned = false;
                    else
                        pipeline.RequestKey();
                }
                finally { if (owned) ArrayPool<byte>.Shared.Return(buffer); }
            }
        }
        finally
        {
            await lifetime.CancelAsync().ConfigureAwait(false);
            try { await ping.ConfigureAwait(false); } catch (Exception ex) when (ex is IOException or OperationCanceledException) { }
        }
    }

    private async Task Ping(CancellationToken stop)
    {
        byte[] value = new byte[8];
        while (true)
        {
            BinaryPrimitives.WriteInt64BigEndian(value, Stopwatch.GetTimestamp());
            await Send(21, value, stop).ConfigureAwait(false);
            await Task.Delay(1500, stop).ConfigureAwait(false);
        }
    }

    public async ValueTask DisposeAsync()
    {
        client.Dispose();
        if (channel is not null) await channel.DisposeAsync().ConfigureAwait(false);
    }
}

internal sealed class PairingFailure(string message) : IOException(message);
