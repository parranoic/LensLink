using System;
using System.Collections.Generic;
using System.Text.Json;

namespace LensLink;

internal sealed record RemoteDevice(string Model, string Manufacturer, string Android, int Sdk, int Protocol, bool CameraControls);
internal sealed record RemoteLens(string Id, string Label, bool Front, double? Ratio);
internal sealed record RemoteMode(string Id, string Label, int Width, int Height, int Fps, int MinFps);
internal sealed record RemoteOption(double Value, string Label);
internal sealed record RemoteField(string Id, string Group, string Label, double Initial, RemoteOption[] Options,
    double Min, double Max, double Step, string Style, string? Requires, double RequiresValue);
internal sealed record RemoteCamera(int Epoch, string Active, RemoteLens[] Lenses, RemoteMode Mode, RemoteMode[] Modes,
    RemoteField[] Fields, Dictionary<string,double> Values, string[] Presets, bool TapFocus, bool SingleFocus,
    string Notice, string? Pending);
internal sealed record RemoteTelemetry(int Epoch, int? Battery, bool Charging, double? BatteryC, int? Thermal, int Bitrate,
    int? Iso, long? ShutterUs, double? FocusDiopters, int? FocusState, int? AutoExposureState,
    int? WhiteBalanceState, int? RequestedFps, int Rotation);
internal sealed record CommandResult(int Id, bool Ok, string? Reason);

internal static class CameraProtocol
{
    internal static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web) { MaxDepth = 16 };

    internal static object Parse(ReadOnlyMemory<byte> bytes)
    {
        using var document = JsonDocument.Parse(bytes, new JsonDocumentOptions { MaxDepth = 16 });
        var root = document.RootElement;
        if (!root.TryGetProperty("kind",out var kind))
            throw new JsonException("Missing camera message kind.");
        return kind.GetString() switch
        {
            "device" => root.Deserialize<RemoteDevice>(Json) ?? throw new JsonException(),
            "camera" => Validate(root.Deserialize<RemoteCamera>(Json)),
            "telemetry" => root.Deserialize<RemoteTelemetry>(Json) ?? throw new JsonException(),
            "ack" => root.Deserialize<CommandResult>(Json) ?? throw new JsonException(),
            _ => throw new JsonException("Unknown camera message.")
        };
    }

    private static RemoteCamera Validate(RemoteCamera? state)
    {
        if (state is null || state.Epoch < 0 || state.Mode is null || state.Lenses is null || state.Lenses.Length > 64 ||
            state.Modes is null || state.Modes.Length > 400 || state.Fields is null || state.Fields.Length > 64 ||
            state.Values is null || state.Values.Count > 64 || state.Presets is null || state.Presets.Length > 24)
            throw new JsonException("Invalid camera capability shape.");
        foreach (var field in state.Fields)
            if (field is null || string.IsNullOrEmpty(field.Id) || field.Options is null || field.Options.Length > 64 ||
                !double.IsFinite(field.Min) || !double.IsFinite(field.Max) || field.Max < field.Min ||
                !double.IsFinite(field.Initial) || !double.IsFinite(field.Step))
                throw new JsonException("Invalid camera control range.");
        return state;
    }
}
