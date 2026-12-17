using System;
using System.Buffers;
using System.Collections.Concurrent;
using System.IO;
using System.Linq;
using System.Net;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using LensLink;

if (args.Length < 3)
{
    Console.Error.WriteLine("WireSmoke <phone-ip> <LensLinkVideo.dll> <existing settings.json or -> [--v1]");
    return 2;
}

nint module = NativeLibrary.Load(Path.GetFullPath(args[1]));
NativeLibrary.SetDllImportResolver(typeof(Native).Assembly,(name,_,_)=>name=="LensLinkVideo.dll"?module:0);
Marshal.ThrowExceptionForHR(Native.ll_initialize());
using var timeout = new CancellationTokenSource(TimeSpan.FromMinutes(3));
var stop = timeout.Token;
Peer? known = args[2] == "-" ? null : JsonSerializer.Deserialize<Settings>(File.ReadAllText(args[2]))?.LastPeer;
RemoteCamera? state = null;
RemoteTelemetry? telemetry = null;
VideoStats? stats = null;
string? decodeError = null;
var acknowledgements = new BlockingCollection<CommandResult>(10);
int presented = 0;
Task? receiving = null;
await using var phone = new PhoneLink();
try
{
    var peer = await phone.Open(IPAddress.Parse(args[0]),known,async ct =>
    {
        Console.WriteLine("Enter the phone’s pairing code after approving the PC on the phone.");
        return await Console.In.ReadLineAsync(ct);
    },stop);
    Console.WriteLine($"Authenticated {peer.Name}");
    if (Environment.GetEnvironmentVariable("LENSLINK_TEST_TRUST") is { Length: > 0 } trustPath)
        File.WriteAllText(trustPath,JsonSerializer.Serialize(new Settings { LastPeer = peer }));
    await using var pipeline = new VideoPipeline(false,()=>0,()=>false, frame=>
    {
        Interlocked.Increment(ref presented);
        ArrayPool<byte>.Shared.Return(frame.Pixels);
    }, inspected=>Interlocked.Exchange(ref stats,inspected),()=>phone.Control(1,stop),error=>decodeError=error);
    Task receive = phone.Receive(pipeline,message=>
    {
        switch (message)
        {
            case RemoteCamera camera: Interlocked.Exchange(ref state,camera); break;
            case RemoteTelemetry metrics: Interlocked.Exchange(ref telemetry,metrics); break;
            case CommandResult ack: acknowledgements.TryAdd(ack); break;
        }
    },stop);
    receiving = receive;
    try
    {
        var targetModeId = args.FirstOrDefault(arg=>arg.StartsWith("--mode=",StringComparison.Ordinal))?[7..];
        if (targetModeId != null)
        {
            await Wait(()=>State() is { Pending: null },"initial camera capabilities");
            var mode = State()!.Modes.FirstOrDefault(value=>value.Id==targetModeId)
                ?? throw new IOException("The phone did not advertise the requested smoke-test mode.");
            await Command(new JsonObject { ["op"]="mode",["mode"]=mode.Id },true);
            await Wait(()=>State()?.Mode.Id==mode.Id && State()?.Pending is null &&
                Volatile.Read(ref stats)?.Resolution==$"{mode.Width} × {mode.Height}","requested mode decoded");
        }
        await Wait(()=>Volatile.Read(ref presented)>=40,"live video");
        Console.WriteLine($"Live video: {stats}");
        if (args.Contains("--video-only")) return 0;
        if (args.Contains("--v1"))
        {
            if (phone.CameraControls) throw new InvalidDataException("Expected a v1 phone.");
            return 0;
        }
        await Wait(()=>State()?.Pending is null && State()!=null,"capabilities and active mode");
        var initial = State()!;
        string marker = $"Smoke {DateTime.UtcNow:HHmmss}";
        await Command(new JsonObject { ["op"]="preset",["action"]="create",["name"]=marker },true);
        try
        {
            await Command(new JsonObject { ["op"]="mode",["mode"]="9999x9999:240-240" },false);
            if (initial.Fields.Any(field=>field.Id=="zoom"))
                await Command(new JsonObject { ["op"]="set",["values"]=new JsonObject { ["zoom"]=999.0 } },false);
            await Command(new JsonObject { ["op"]="reset" },false,initial.Epoch-1);

            if (initial.Fields.FirstOrDefault(field=>field.Id=="ev") is {} ev)
            {
                double target = ev.Max > 0 ? Math.Min(ev.Step,ev.Max) : ev.Min;
                await Set("ev",target);
                await Wait(()=>Math.Abs(State()!.Values["ev"]-target)<.01,"EV applied by phone");
            }
            if (initial.Fields.Any(field=>field.Id=="exposure"))
            {
                await Set("exposure",1);
                await Wait(()=>State()!.Values["exposure"]==1 && Volatile.Read(ref telemetry)?.Iso!=null,
                    "manual exposure and measured ISO");
                Console.WriteLine($"Manual capture measured ISO {telemetry?.Iso}; shutter {telemetry?.ShutterUs} µs.");
                await Set("exposure",0);
                await Wait(()=>State()!.Values["exposure"]==0,"automatic exposure restored");
            }
            if (initial.Fields.FirstOrDefault(field=>field.Id=="wb")?.Options.FirstOrDefault(option=>option.Value==5) is {})
            {
                await Set("wb",5);
                await Wait(()=>State()!.Values["wb"]==5,"daylight white balance");
            }
            if (initial.TapFocus)
                await Command(new JsonObject { ["op"]="focus",["x"]=.51,["y"]=.48 },true);
            var alternative = initial.Modes.FirstOrDefault(mode=>mode.Width==1280 && mode.Height==720 && mode.Id!=initial.Mode.Id)
                ?? initial.Modes.FirstOrDefault(mode=>mode.Id!=initial.Mode.Id && mode.Width<=1920 && mode.Height<=1080);
            if (alternative != null)
            {
                await Command(new JsonObject { ["op"]="mode",["mode"]=alternative.Id },true);
                await Wait(()=>State()?.Mode.Id==alternative.Id && State()?.Pending is null &&
                    Volatile.Read(ref stats)?.Resolution==$"{alternative.Width} × {alternative.Height}","alternate mode decoded");
                Console.WriteLine($"Active mode: {State()?.Mode.Label}; desktop {stats}");
            }
            await Command(new JsonObject { ["op"]="preset",["action"]="apply",["name"]=marker },true);
            await Wait(()=>State()?.Mode.Id==initial.Mode.Id && State()?.Pending is null,"preset restored");
            Console.WriteLine($"Restored {initial.Mode.Label}");
        }
        finally
        {
            await Command(new JsonObject { ["op"]="preset",["action"]="delete",["name"]=marker },true);
        }
        if (decodeError!=null) throw new IOException(decodeError);
    }
    finally
    {
        Console.WriteLine(pipeline.InputDiagnostics);
        Console.WriteLine($"Decoded frames: {Volatile.Read(ref presented)}; mode: {State()?.Mode.Label}; phone: {State()?.Notice}");
        await timeout.CancelAsync();
        try { await receive; } catch (Exception ex) when (ex is IOException or OperationCanceledException) { }
    }
    return 0;
}
catch (Exception error)
{
    Console.Error.WriteLine(error.Message);
    return 1;
}

RemoteCamera? State() => Volatile.Read(ref state);

Task Set(string field,double value) => Command(new JsonObject { ["op"]="set",["values"]=new JsonObject { [field]=value } },true);

async Task Command(JsonObject command,bool expected,int? epoch=null)
{
    await phone.CameraCommand(command,epoch ?? State()!.Epoch,stop);
    CommandResult? ack = null;
    await Wait(()=>acknowledgements.TryTake(out ack),command["op"]?.ToString() ?? "camera command");
    if (ack == null || ack.Ok != expected) throw new IOException(ack?.Reason ?? "Unexpected camera acknowledgement.");
    Console.WriteLine($"{command["op"]}: {(ack.Ok?"accepted":ack.Reason)}");
}

async Task Wait(Func<bool> match,string description)
{
    var until = DateTime.UtcNow.AddSeconds(15);
    while (!match())
    {
        if (receiving?.IsCompleted == true)
        {
            await receiving;
            throw new IOException("The receiver closed before the test completed.");
        }
        if (decodeError!=null) throw new IOException(decodeError);
        if (DateTime.UtcNow>until) throw new TimeoutException($"Timed out waiting for {description}.");
        await Task.Delay(70,stop);
    }
}
