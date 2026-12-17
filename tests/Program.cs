using System;
using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using LensLink;

bool geometryOnly = args.Length == 2 && args[1] == "--geometry";
if (args.Length != 3 && !geometryOnly)
{
    Console.Error.WriteLine("Usage: PipelineSmoke <LensLinkVideo.dll> <H264 with AUD> <software|auto> or <DLL> --geometry");
    return 2;
}

nint module = NativeLibrary.Load(Path.GetFullPath(args[0]));
NativeLibrary.SetDllImportResolver(typeof(Native).Assembly,
    (name, _, _) => name == "LensLinkVideo.dll" ? module : 0);
Marshal.ThrowExceptionForHR(Native.ll_initialize());
CheckOrientation();
if (geometryOnly) return 0;
byte[] source = File.ReadAllBytes(args[1]);
var boundaries = new List<int>();
for (int i = 0; i + 4 < source.Length; i++)
{
    int prefix = source[i] == 0 && source[i + 1] == 0 ?
        source[i + 2] == 1 ? 3 : source[i + 2] == 0 && source[i + 3] == 1 ? 4 : 0 : 0;
    if (prefix == 0) continue;
    if ((source[i + prefix] & 31) == 9) boundaries.Add(i);
    i += prefix - 1;
}
if (boundaries.Count < 60) throw new InvalidDataException("Expected 1080p H.264 with access unit delimiters.");
boundaries.Add(source.Length);
int decoded = 0, nonBlack = 0;
string? error = null;
VideoStats? last = null;
await using (var pipeline = new VideoPipeline(args[2] == "software", () => 0, () => false,
    frame =>
    {
        Interlocked.Increment(ref decoded);
        if (frame.Pixels.AsSpan(0, Native.PreviewBytes).IndexOfAnyExcept((byte)0) >= 0)
            Interlocked.Increment(ref nonBlack);
        ArrayPool<byte>.Shared.Return(frame.Pixels);
    },
    stats => { last = stats; Console.WriteLine(stats); }, () => Task.CompletedTask, problem => error = problem))
{
    for (int i = 0; i + 1 < boundaries.Count && error == null; i++)
    {
        int length = boundaries[i + 1] - boundaries[i];
        byte[] frame = ArrayPool<byte>.Shared.Rent(length + 14);
        BinaryPrimitives.WriteUInt16BigEndian(frame, 1920);
        BinaryPrimitives.WriteUInt16BigEndian(frame.AsSpan(2), 1080);
        frame[4] = 0;
        frame[5] = i % 30 == 0 ? (byte)1 : (byte)0;
        BinaryPrimitives.WriteInt64BigEndian(frame.AsSpan(6), i * 33333L);
        source.AsSpan(boundaries[i], length).CopyTo(frame.AsSpan(14));
        if (!pipeline.Offer(frame, length + 14)) ArrayPool<byte>.Shared.Return(frame);
        await Task.Delay(33);
    }
    await Task.Delay(160);
}
Console.WriteLine($"Decoded {decoded} frames. Non-black {nonBlack}. {error}");
return error == null && nonBlack >= boundaries.Count * 0.8 && last?.CameraPublishing == true ? 0 : 1;

static void CheckOrientation()
{
    const int width = 64, height = 36;
    byte[] nv12 = new byte[width * height * 3 / 2];
    nv12.AsSpan().Fill(128);
    for (int y = 0; y < height; y++)
        for (int x = 0; x < width; x++)
            nv12[y * width + x] = (byte)(y < height / 2 ? x < width / 2 ? 40 : 80 : x < width / 2 ? 120 : 180);
    byte[] preview = new byte[Native.PreviewBytes], canvas = new byte[Native.CanvasBytes];
    uint[] geometry = { width, height, width, height, 1, 2, 0, 0, 0, 0, 0 };
    var upperLeft = new int[4];
    for (int turn = 0; turn < 4; turn++)
    {
        Native.ll_present(0, nv12, geometry, turn, 0, preview, canvas);
        bool portrait = (turn & 1) != 0;
        if (geometry[10] != 1080 || geometry[9] != (portrait ? 606 : 1920))
            throw new InvalidDataException($"Incorrect oriented frame bounds for quarter turn {turn}.");
        upperLeft[turn] = preview[(geometry[8] * 1920 + geometry[7]) * 4];
    }
    if (!(upperLeft[0] < upperLeft[3] && upperLeft[3] < upperLeft[1] && upperLeft[1] < upperLeft[2]))
        throw new InvalidDataException("A video corner did not rotate correctly.");
    Console.WriteLine("All four native video rotations preserve the expected geometry and corner order.");
}
