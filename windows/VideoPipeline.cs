using System;
using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;

namespace LensLink;

internal static class Native
{
    internal const int PreviewBytes = 1920 * 1080 * 4;
    internal const int CanvasBytes = 1920 * 1080 * 3 / 2;

    [DllImport("ole32.dll")] internal static extern int CoInitializeEx(nint reserved, uint flags);
    [DllImport("ole32.dll")] internal static extern void CoUninitialize();
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_initialize();
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_mf_camera_change(int remove);
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_mf_camera_present();
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_decoder_create(uint w, uint h, uint fps, int gpu, out nint decoder);
    [DllImport("LensLinkVideo.dll")] internal static extern void ll_decoder_destroy(nint decoder);
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_decoder_flush(nint decoder);
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_decoder_read(nint decoder, [Out] byte[] payload, uint capacity, [Out] uint[] geometry);
    [DllImport("LensLinkVideo.dll")] internal static extern int ll_decoder_push(nint decoder, nint payload, uint bytes, long time, int key);
    [DllImport("LensLinkVideo.dll")] internal static extern nint ll_camera_open();
    [DllImport("LensLinkVideo.dll")] internal static extern void ll_camera_close(nint camera);
    [DllImport("LensLinkVideo.dll")] internal static extern void ll_present(nint camera, byte[] nv12, [In, Out] uint[] geometry,
        int rotation, int mirror, [Out] byte[] preview, [Out] byte[] canvas);
}

internal sealed record VideoStats(string Resolution, double Fps, double Mbps, string Decoder, bool CameraPublishing, long Dropped);
internal sealed record PreviewFrame(byte[] Pixels, int X, int Y, int Width, int Height, int Rotation, bool Mirror);

internal sealed class VideoPipeline : IAsyncDisposable
{
    private readonly object gate = new();
    private readonly Queue<Packet> frames = new(3);
    private readonly Task worker;
    private readonly Action<VideoStats> stats;
    private readonly Action<PreviewFrame> present;
    private readonly Func<Task> requestKey;
    private readonly Action<string> failure;
    private readonly Func<int> rotation;
    private readonly Func<bool> mirror;
    private readonly bool software;
    private long received;
    private long inputFrames, inputKeys;
    private string? lastDecoderError;
    internal string InputDiagnostics =>
        $"received {Interlocked.Read(ref inputFrames)} access units, {Interlocked.Read(ref inputKeys)} keyframes; {Volatile.Read(ref lastDecoderError) ?? "no decoder error"}";
    private long dropped;
    private int frameRate = 30;
    private long keyRequested;
    private bool closed;
    private bool waitingKey = true;
    private bool reset;

    private readonly record struct Packet(byte[] Bytes, int Length, uint Width, uint Height, uint Rate, int Rotation, bool Key, long Time);
    private const int NotAccepting = unchecked((int)0xc00d36b5);

    internal VideoPipeline(bool software, Func<int> rotation, Func<bool> mirror, Action<PreviewFrame> present,
        Action<VideoStats> stats, Func<Task> requestKey, Action<string> failure)
    {
        this.software = software;
        this.rotation = rotation;
        this.mirror = mirror;
        this.present = present;
        this.stats = stats;
        this.requestKey = requestKey;
        this.failure = failure;
        worker = Task.Factory.StartNew(Decode, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
    }

    internal bool Offer(byte[] bytes, int length)
    {
        uint w = BinaryPrimitives.ReadUInt16BigEndian(bytes);
        uint h = BinaryPrimitives.ReadUInt16BigEndian(bytes.AsSpan(2));
        if (w is < 2 or > 3840 || h is < 2 or > 2160 || ((w | h) & 1) != 0 || bytes[4] > 3 || bytes[5] > 1)
            throw new System.IO.IOException("Unsupported frame geometry.");
        long time = BinaryPrimitives.ReadInt64BigEndian(bytes.AsSpan(6));
        if (time < 0 || time > long.MaxValue / 10) throw new System.IO.IOException("Invalid camera timestamp.");
        Interlocked.Add(ref received, length);
        Interlocked.Increment(ref inputFrames);
        if (bytes[5] == 1) Interlocked.Increment(ref inputKeys);
        var packet = new Packet(bytes, length, w, h, (uint)Volatile.Read(ref frameRate), bytes[4], bytes[5] == 1, time * 10);
        lock (gate)
        {
            if (closed) return false;
            if (frames.Count >= 3)
            {
                Interlocked.Add(ref dropped,frames.Count);
                Clear();
                reset = true;
                waitingKey = true;
            }
            if (waitingKey && !packet.Key)
            {
                Interlocked.Increment(ref dropped);
                return false;
            }
            waitingKey = false;
            frames.Enqueue(packet);
            Monitor.Pulse(gate);
            return true;
        }
    }

    internal void SetFrameRate(int fps) => Volatile.Write(ref frameRate,Math.Clamp(fps,15,60));

    internal void RequestKey()
    {
        long now = Stopwatch.GetTimestamp();
        long last = Interlocked.Read(ref keyRequested);
        if (Stopwatch.GetElapsedTime(last, now).TotalMilliseconds < 450 ||
            Interlocked.CompareExchange(ref keyRequested, now, last) != last) return;
        _ = SendKey();
    }

    private async Task SendKey()
    {
        try { await requestKey().ConfigureAwait(false); }
        catch (Exception ex) when (ex is System.IO.IOException or OperationCanceledException or ObjectDisposedException) { }
    }

    private void Clear()
    {
        while (frames.TryDequeue(out var frame)) ArrayPool<byte>.Shared.Return(frame.Bytes);
    }

    private void Decode()
    {
        nint decoder = 0, camera = 0;
        bool gpu = !software;
        bool co = false;
        uint width = 0, height = 0, rate = 0;
        byte[] raw = new byte[4096 * 4096 * 3 / 2];
        byte[] canvas = new byte[Native.CanvasBytes];
        uint[] geometry = new uint[11];
        var samplePeriod = Stopwatch.StartNew();
        var cameraRetry = Stopwatch.StartNew();
        int count = 0;
        string mode = "";
        bool gpuFrames = false;
        int errors = 0;
        try
        {
            Marshal.ThrowExceptionForHR(Native.CoInitializeEx(0, 0));
            co = true;
            camera = Native.ll_camera_open();
            while (true)
            {
                Packet frame;
                bool restart;
                lock (gate)
                {
                    while (!closed && frames.Count == 0) Monitor.Wait(gate);
                    if (closed) break;
                    frame = frames.Dequeue();
                    restart = reset;
                    reset = false;
                }
                try
                {
                    if (decoder == 0 || frame.Width != width || frame.Height != height ||
                        (frame.Rate != rate && frame.Key))
                    {
                        if (decoder != 0) Native.ll_decoder_destroy(decoder);
                        decoder = 0;
                        if (!frame.Key) { Resync(); continue; }
                        width = frame.Width;
                        height = frame.Height;
                        rate = frame.Rate;
                        int status = Native.ll_decoder_create(width, height,rate,gpu ? 1 : 0, out decoder);
                        if (status < 0 && gpu)
                        {
                            gpu = false;
                            status = Native.ll_decoder_create(width,height,rate,0,out decoder);
                        }
                        Marshal.ThrowExceptionForHR(status);
                    }
                    else if (restart)
                    {
                        Marshal.ThrowExceptionForHR(Native.ll_decoder_flush(decoder));
                    }
                    var pin = GCHandle.Alloc(frame.Bytes, GCHandleType.Pinned);
                    try
                    {
                        nint address = pin.AddrOfPinnedObject() + 14;
                        int result = Native.ll_decoder_push(decoder, address, (uint)(frame.Length - 14), frame.Time, frame.Key ? 1 : 0);
                        if (result == NotAccepting)
                        {
                            Drain(frame);
                            result = Native.ll_decoder_push(decoder, address, (uint)(frame.Length - 14), frame.Time, frame.Key ? 1 : 0);
                        }
                        Marshal.ThrowExceptionForHR(result);
                    }
                    finally { pin.Free(); }
                    Drain(frame);
                }
                catch (COMException ex)
                {
                    Volatile.Write(ref lastDecoderError,$"decoder HRESULT 0x{ex.HResult:X8}");
                    Interlocked.Increment(ref dropped);
                    if (decoder != 0) Native.ll_decoder_destroy(decoder);
                    decoder = 0;
                    if (gpu) { gpu = false; errors = 0; }
                    else if (++errors >= 8) throw;
                    Resync();
                }
                finally { ArrayPool<byte>.Shared.Return(frame.Bytes); }
            }
        }
        catch (Exception ex) when (ex is COMException or DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            failure($"Video decoder failed (0x{ex.HResult:X8}).");
        }
        finally
        {
            if (decoder != 0) Native.ll_decoder_destroy(decoder);
            if (camera != 0) Native.ll_camera_close(camera);
            if (co) Native.CoUninitialize();
            lock (gate) { closed = true; Clear(); }
        }

        void Drain(Packet frame)
        {
            for (int i = 0; i < 8; i++)
            {
                int result = Native.ll_decoder_read(decoder, raw, (uint)raw.Length, geometry);
                if (result == 1) return;
                Marshal.ThrowExceptionForHR(result);
                errors = 0;
                if (camera == 0 && cameraRetry.ElapsedMilliseconds >= 350)
                {
                    camera = Native.ll_camera_open();
                    cameraRetry.Restart();
                }
                byte[] preview = ArrayPool<byte>.Shared.Rent(Native.PreviewBytes);
                int turns = (frame.Rotation + rotation()) & 3;
                bool mirrored = mirror();
                Native.ll_present(camera, raw, geometry, turns, mirrored ? 1 : 0, preview, canvas);
                present(new PreviewFrame(preview,(int)geometry[7],(int)geometry[8],(int)geometry[9],(int)geometry[10],turns,mirrored));
                mode = $"{geometry[2]} × {geometry[3]}";
                gpuFrames = geometry[6] != 0;
                count++;
                double seconds = samplePeriod.Elapsed.TotalSeconds;
                if (seconds >= 1)
                {
                    long bytes = Interlocked.Exchange(ref received, 0);
                    stats(new VideoStats(mode, count / seconds, bytes * 8 / 1_000_000.0 / seconds,
                        gpuFrames ? "D3D11 surface" : "Software", camera != 0,Interlocked.Read(ref dropped)));
                    count = 0;
                    samplePeriod.Restart();
                }
            }
        }
    }

    private void Resync()
    {
        lock (gate)
        {
            while (frames.TryPeek(out var frame) && !frame.Key)
            {
                ArrayPool<byte>.Shared.Return(frames.Dequeue().Bytes);
                Interlocked.Increment(ref dropped);
            }
            waitingKey = frames.Count == 0;
            reset = true;
        }
        RequestKey();
    }

    public async ValueTask DisposeAsync()
    {
        lock (gate) { closed = true; Monitor.PulseAll(gate); }
        await worker.ConfigureAwait(false);
    }
}
