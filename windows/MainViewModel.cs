using System;
using System.Buffers;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.CompilerServices;
using System.Threading;
using System.Threading.Tasks;
using System.Text.Json.Nodes;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace LensLink;

internal sealed class MainViewModel : INotifyPropertyChanged
{
    private readonly Dispatcher dispatcher;
    private readonly Settings settings = Settings.Read();
    private readonly CancellationTokenSource lifetime = new();
    private readonly SemaphoreSlim scanRequested = new(0, 1);
    private readonly Dictionary<IPAddress, long> seen = new();
    private CancellationTokenSource? connection;
    private Task? connectionTask;
    private PhoneLink? link;
    private PreviewFrame? pendingPreview;
    private VideoStats? pendingStats;
    private WriteableBitmap preview = new(1920, 1080, 96, 96, PixelFormats.Bgr32, null);
    private long lastFrame;
    private string state = "Waiting for your phone";
    private string deviceName = "No phone connected";
    private string deviceAddress = "Start streaming on your phone";
    private bool connected;
    private bool working;
    private bool hasVideo;
    private Phone? selectedPhone;
    private string information = "";
    private string resolution = "—";
    private string fps = "—";
    private string bitrate = "—";
    private string rtt = "—";
    private string decoder = "—";
    private string cameraStatus = "";
    private bool virtualCameraReady;
    private bool settingUpCamera;
    private bool closing;
    private int quarterTurns;
    private bool mirrored;
    private RemoteDevice? remoteDevice;
    private RemoteCamera? remoteCamera;
    private RemoteTelemetry? remoteTelemetry;
    private int displayedTurns;
    private bool displayedMirror;
    private string remoteStatus = "";
    private string droppedFrames = "—";
    private readonly Dictionary<string,string> decodedModes = new(StringComparer.Ordinal);

    internal MainViewModel(Dispatcher dispatcher)
    {
        this.dispatcher = dispatcher;
        AddressEntry = settings.LastPeer?.Address ?? "";
        Monitor = new PreviewAnalysis((MonitorTools)settings.MonitorTools);
        RefreshCamera(false);
    }

    internal Func<CancellationToken, Task<string?>> VerifyPairing { get; set; } = _ => Task.FromResult<string?>(null);
    public event PropertyChangedEventHandler? PropertyChanged;
    public ObservableCollection<Phone> Phones { get; } = new();
    public string AddressEntry { get; set; }
    public Phone? SelectedPhone
    {
        get => selectedPhone;
        set { if (Set(ref selectedPhone, value)) Change(nameof(CanConnectSelected)); }
    }
    public string State { get => state; private set => Set(ref state, value); }
    public string DeviceName { get => deviceName; private set => Set(ref deviceName, value); }
    public string DeviceAddress { get => deviceAddress; private set => Set(ref deviceAddress, value); }
    public bool Connected { get => connected; private set => Set(ref connected, value); }
    public bool Working
    {
        get => working;
        private set
        {
            if (!Set(ref working, value)) return;
            Change(nameof(LinkAction));
            Change(nameof(CanConnectSelected));
        }
    }
    public bool HasVideo { get => hasVideo; private set => Set(ref hasVideo, value); }
    public string LinkAction => Working ? "Disconnect" : "Connect";
    public bool CanConnectSelected => Working || SelectedPhone is not null;
    public string Information { get => information; private set => Set(ref information, value); }
    public string Resolution { get => resolution; private set => Set(ref resolution, value); }
    public string Fps { get => fps; private set => Set(ref fps, value); }
    public string Bitrate { get => bitrate; private set => Set(ref bitrate, value); }
    public string Rtt { get => rtt; private set => Set(ref rtt, value); }
    public string Decoder { get => decoder; private set => Set(ref decoder, value); }
    public string CameraStatus { get => cameraStatus; private set => Set(ref cameraStatus, value); }
    public bool CameraReady { get => virtualCameraReady; private set { Set(ref virtualCameraReady, value); Change(nameof(CameraAction)); } }
    public string CameraAction => CameraReady ? "Repair camera" : "Install camera";
    public bool SettingUpCamera { get => settingUpCamera; private set => Set(ref settingUpCamera, value); }
    public bool Mirror { get => Volatile.Read(ref mirrored); set { Volatile.Write(ref mirrored, value); Change(); } }
    public ImageSource Preview => preview;
    internal PreviewAnalysis Monitor { get; }
    internal RemoteDevice? RemoteDevice { get => remoteDevice; private set => Set(ref remoteDevice,value); }
    internal RemoteCamera? RemoteCamera { get => remoteCamera; private set => Set(ref remoteCamera,value); }
    internal RemoteTelemetry? RemoteTelemetry { get => remoteTelemetry; private set => Set(ref remoteTelemetry,value); }
    internal string RemoteStatus { get => remoteStatus; private set => Set(ref remoteStatus,value); }
    public string DroppedFrames { get => droppedFrames; private set => Set(ref droppedFrames,value); }

    private bool Set<T>(ref T field, T value, [CallerMemberName] string? name = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value)) return false;
        field = value;
        Change(name);
        return true;
    }

    private void Change([CallerMemberName] string? name = null) => PropertyChanged?.Invoke(this, new(name));

    internal void Start()
    {
        _ = Scan();
        if (settings.ConnectOnStartup && settings.LastPeer is not null) Connect(useAddress: true);
    }

    private async Task Scan()
    {
        while (!lifetime.IsCancellationRequested)
        {
            try
            {
                await Discovery.Scan(phone => dispatcher.InvokeAsync(() => Discovered(phone)),
                    scanRequested, lifetime.Token);
            }
            catch (OperationCanceledException) { return; }
            catch (Exception ex) when (ex is SocketException or NetworkInformationException or IOException)
            {
                Information = "Discovery is unavailable. Connect by local IP address.";
                try { await Task.Delay(2500, lifetime.Token); } catch (OperationCanceledException) { return; }
            }
        }
    }

    internal void ScanNow()
    {
        if (!closing && scanRequested.CurrentCount == 0) scanRequested.Release();
    }

    private void Discovered(Phone phone)
    {
        if (closing) return;
        seen[phone.Address] = Stopwatch.GetTimestamp();
        if (!Phones.Any(item => item.Address.Equals(phone.Address)))
        {
            Phones.Add(phone);
            SelectedPhone ??= phone;
        }
    }

    internal void Tick()
    {
        PreviewFrame? frame = Interlocked.Exchange(ref pendingPreview, null);
        if (frame != null)
        {
            try
            {
                if (Connected)
                {
                    var rect = new System.Windows.Int32Rect(frame.X, frame.Y, frame.Width, frame.Height);
                    if (preview.PixelWidth != rect.Width || preview.PixelHeight != rect.Height)
                    {
                        preview = new WriteableBitmap(rect.Width, rect.Height, 96, 96, PixelFormats.Bgr32, null);
                        Change(nameof(Preview));
                    }
                    preview.WritePixels(rect, frame.Pixels, 1920 * 4, 0, 0);
                    displayedTurns = frame.Rotation;
                    displayedMirror = frame.Mirror;
                    lastFrame = Stopwatch.GetTimestamp();
                    HasVideo = true;
                    if (State == "Waiting for video") State = "Connected";
                }
            }
            finally { ArrayPool<byte>.Shared.Return(frame.Pixels); }
        }
        else if (HasVideo && Stopwatch.GetElapsedTime(lastFrame).TotalSeconds > 2)
        {
            HasVideo = false;
            State = "Waiting for video";
            Resolution = Fps = Bitrate = Decoder = "—";
            RefreshCamera(false);
        }
        var stats = Interlocked.Exchange(ref pendingStats, null);
        if (Connected && stats != null)
        {
            Resolution = stats.Resolution;
            Fps = $"{stats.Fps:F1} fps";
            Bitrate = $"{stats.Mbps:F2} Mb/s";
            Decoder = stats.Decoder;
            DroppedFrames = $"{stats.Dropped} receiver drops";
            if (RemoteCamera is { Pending: null } camera &&
                stats.Resolution == $"{camera.Mode.Width} × {camera.Mode.Height}")
                decodedModes[camera.Active] = camera.Mode.Id;
            if (CameraReady) CameraStatus = stats.CameraPublishing ? "Sending video" : "Waiting for frame sharing";
        }
        Rtt = link?.Rtt is double ms && Connected ? $"{ms:F0} ms RTT" : "—";
        foreach (var phone in Phones.Where(phone => Stopwatch.GetElapsedTime(seen[phone.Address]).TotalSeconds > 8).ToList())
        {
            Phones.Remove(phone);
            seen.Remove(phone.Address);
            if (Equals(SelectedPhone, phone)) SelectedPhone = null;
        }
        SelectedPhone ??= Phones.FirstOrDefault();
    }

    internal void Connect(bool useAddress = false)
    {
        if (Working)
        {
            connection?.Cancel();
            State = "Disconnecting…";
            return;
        }
        var chosen = useAddress ? null : SelectedPhone;
        string address = chosen?.Address.ToString() ?? AddressEntry.Trim();
        if (!IPAddress.TryParse(address, out var ip) || !Discovery.IsLocal(ip))
        {
            Information = "Choose a discovered phone or enter its local IPv4 address.";
            return;
        }
        AddressEntry = address;
        Change(nameof(AddressEntry));
        connection = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        Working = true;
        Information = "";
        connectionTask = Maintain(ip, chosen?.Name, connection);
    }

    private async Task Maintain(IPAddress ip, string? name, CancellationTokenSource request)
    {
        CancellationToken stop = request.Token;
        bool linked = false;
        Peer? known = settings.LastPeer is { } saved &&
            (saved.Address == ip.ToString() || saved.Name == name) ? saved : null;
        try
        {
            while (!stop.IsCancellationRequested)
            {
                using var session = CancellationTokenSource.CreateLinkedTokenSource(stop);
                await using var phone = new PhoneLink();
                link = phone;
                DeviceName = name ?? known?.Name ?? "LensLink phone";
                DeviceAddress = ip.ToString();
                State = linked ? "Reconnecting…" : "Connecting…";
                string? decodeError = null;
                try
                {
                    known = await phone.Open(ip, known, VerifyPairing, session.Token);
                    if (closing) return;
                    settings.LastPeer = known;
                    Save();
                    DeviceName = name = known.Name;
                    Connected = linked = true;
                    State = "Waiting for video";
                    Information = "";
                    await using var pipeline = new VideoPipeline(settings.SoftwareDecoder,
                        () => Volatile.Read(ref quarterTurns), () => Mirror, PushPreview,
                        stats => Interlocked.Exchange(ref pendingStats, stats),
                        () => phone.Control(1, session.Token),
                        error =>
                        {
                            decodeError = error;
                            _ = dispatcher.InvokeAsync(() => RecoverDecoder(phone,session),DispatcherPriority.Background);
                        });
                    await phone.Receive(pipeline,
                        message => dispatcher.InvokeAsync(() => ApplyCameraMessage(phone,message),DispatcherPriority.Background),
                        session.Token);
                }
                catch (PairingFailure ex)
                {
                    Information = ex.Message;
                    break;
                }
                catch (Exception ex) when (ex is IOException or SocketException or OperationCanceledException or
                    System.Security.Authentication.AuthenticationException or Win32Exception or FormatException)
                {
                    if (stop.IsCancellationRequested) break;
                    Information = decodeError ?? (ex is OperationCanceledException ? "The phone stopped responding." : ex.Message);
                    if (!settings.Reconnect || (!linked && known is null)) break;
                }
                finally
                {
                    link = null;
                    ResetVideo();
                }
                if (!settings.Reconnect) break;
                State = "Reconnecting…";
                await Task.Delay(1800, stop);
                if (name != null)
                    ip = Phones.FirstOrDefault(item => item.Name == name)?.Address ?? ip;
            }
        }
        catch (OperationCanceledException) { }
        finally
        {
            connection = null;
            request.Dispose();
            Working = false;
            State = "Waiting for your phone";
            DeviceName = "No phone connected";
            DeviceAddress = "Start streaming on your phone";
        }
    }

    private void PushPreview(PreviewFrame frame)
    {
        Monitor.Apply(frame);
        PreviewFrame? old = Interlocked.Exchange(ref pendingPreview, frame);
        if (old != null) ArrayPool<byte>.Shared.Return(old.Pixels);
    }

    private void ResetVideo()
    {
        Connected = false;
        HasVideo = false;
        PreviewFrame? frame = Interlocked.Exchange(ref pendingPreview, null);
        if (frame != null) ArrayPool<byte>.Shared.Return(frame.Pixels);
        Interlocked.Exchange(ref pendingStats, null);
        Resolution = Fps = Bitrate = Rtt = Decoder = "—";
        DroppedFrames = "—";
        RemoteDevice = null;
        RemoteCamera = null;
        RemoteTelemetry = null;
        RemoteStatus = "";
        RefreshCamera(false);
    }

    internal async Task Control(byte command)
    {
        var current = link;
        var stop = connection;
        if (Connected && current != null && stop != null)
        {
            try { await current.Control(command, stop.Token); }
            catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException)
            { Information = "The phone is no longer responding."; }
        }
    }

    private void ApplyCameraMessage(PhoneLink origin, object message)
    {
        if (link != origin || !Connected) return;
        switch (message)
        {
            case RemoteDevice device: RemoteDevice = device; break;
            case RemoteCamera camera: RemoteCamera = camera; break;
            case RemoteTelemetry telemetry when RemoteCamera?.Epoch == telemetry.Epoch: RemoteTelemetry = telemetry; break;
            case CommandResult ack:
                RemoteStatus = ack.Ok ? "" : ack.Reason ?? "The phone rejected the camera command.";
                break;
        }
    }

    private async Task RecoverDecoder(PhoneLink origin, CancellationTokenSource session)
    {
        if (link != origin || session.IsCancellationRequested) return;
        try
        {
            if (RemoteCamera is { Pending: null } camera)
            {
                decodedModes.TryGetValue(camera.Active,out string? lastWorking);
                var compatible = camera.Modes.Where(mode => mode.Id != camera.Mode.Id && mode.Width <= 1920 &&
                    mode.Height <= 1080 && mode.Fps <= 30);
                var available = compatible.FirstOrDefault(mode => mode.Id == lastWorking) ??
                    ((camera.Mode.Width > 1920 || camera.Mode.Height > 1080 || camera.Mode.Fps > 30) ? compatible.FirstOrDefault() : null);
                if (available != null)
                {
                    await origin.CameraCommand(new JsonObject { ["op"]="mode",["mode"]=available.Id },camera.Epoch,session.Token);
                    await Task.Delay(TimeSpan.FromSeconds(2),session.Token);
                }
            }
        }
        catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException) { }
        finally
        {
            if (link == origin && !session.IsCancellationRequested) await session.CancelAsync();
        }
    }

    internal async Task CameraCommand(JsonObject values, int? expectedEpoch = null)
    {
        var current = link;
        var camera = RemoteCamera;
        var stop = connection;
        if (!Connected || current == null || stop == null || camera == null) return;
        if (expectedEpoch is int version && version != camera.Epoch) return;
        try { await current.CameraCommand(values,camera.Epoch,stop.Token); }
        catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException)
        { RemoteStatus = "Camera controls are unavailable while the phone reconnects."; }
    }

    internal Task FocusAt(double x, double y)
    {
        if (!HasVideo || RemoteCamera is not { TapFocus: true, Pending: null } camera) return Task.CompletedTask;
        if (displayedMirror) x = 1 - x;
        (double sx, double sy) = displayedTurns switch
        {
            1 => (y,1-x),
            2 => (1-x,1-y),
            3 => (1-y,x),
            _ => (x,y)
        };
        return CameraCommand(new JsonObject { ["op"] = "focus", ["x"] = sx, ["y"] = sy },camera.Epoch);
    }

    internal void UpdateMonitor(MonitorTools tools)
    {
        Monitor.Tools = tools;
        settings.MonitorTools = (int)tools;
        Save();
    }

    internal void Rotate() => Interlocked.Increment(ref quarterTurns);

    internal void RefreshCamera(bool show)
    {
        CameraReady = CameraSetup.IsReady();
        CameraStatus = CameraReady ? "LensLink Camera is installed" : "Virtual camera setup required";
        if (!show) return;
        Information = CameraReady ? "Select LensLink Camera in your video app." : "Choose Install camera to register LensLink Camera.";
    }

    internal async Task SetupCamera(bool uninstall)
    {
        if (SettingUpCamera) return;
        SettingUpCamera = true;
        try
        {
            await CameraSetup.Change(uninstall);
            RefreshCamera(!uninstall);
            if (uninstall) Information = "LensLink Camera was removed.";
        }
        catch (Exception ex) when (ex is IOException or Win32Exception or InvalidOperationException)
        {
            RefreshCamera(false);
            Information = ex is Win32Exception win && win.NativeErrorCode == 1223 ? "Camera setup was cancelled." : ex.Message;
        }
        finally { SettingUpCamera = false; }
    }

    internal Settings Preferences => settings;

    internal void Save()
    {
        try { settings.Save(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        { Information = "Could not save LensLink settings."; }
    }

    internal void Forget()
    {
        connection?.Cancel();
        settings.LastPeer = null;
        Save();
    }

    internal async Task CloseAsync()
    {
        closing = true;
        await lifetime.CancelAsync();
        if (connectionTask != null) await connectionTask;
        ResetVideo();
    }
}
