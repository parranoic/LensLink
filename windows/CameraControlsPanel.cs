using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Text.Json.Nodes;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Threading;

namespace LensLink;

internal sealed class CameraControlsPanel : StackPanel
{
    private readonly MainViewModel model;
    private readonly List<Action<RemoteCamera>> refresh = new();
    private readonly HashSet<string> expanded = new() { "Video","Lens" };
    private readonly TextBlock device = Muted();
    private readonly TextBlock telemetry = Muted();
    private readonly TextBlock status = Muted();
    private string? layoutKey;
    private StackPanel body = new();

    internal CameraControlsPanel(MainViewModel model)
    {
        this.model = model;
        Children.Add(device);
        Children.Add(telemetry);
        Children.Add(status);
        Children.Add(body);
        model.PropertyChanged += (_,args) =>
        {
            if (args.PropertyName is nameof(MainViewModel.RemoteDevice) or nameof(MainViewModel.RemoteCamera)
                or nameof(MainViewModel.RemoteTelemetry) or nameof(MainViewModel.RemoteStatus) or nameof(MainViewModel.Connected))
                Refresh();
        };
        Refresh();
    }

    private void Refresh()
    {
        var phone = model.RemoteDevice;
        device.Text = phone == null ? model.Connected ? "Remote controls require LensLink v2 on the phone." :
            "Connect a phone to load its camera controls." : $"{phone.Model} · Android {phone.Android} (API {phone.Sdk})";
        var sample = model.RemoteTelemetry;
        telemetry.Text = sample == null ? "" : string.Join("  ·  ", new[]
        {
            sample.Battery is int percent ? $"{percent}%{(sample.Charging ? " charging" : " battery")}" : "",
            sample.BatteryC is double degrees ? $"{degrees:F1} °C battery" : "",
            sample.Thermal is int thermal ? new[] { "Thermal normal","Thermal light","Thermal moderate","Thermal severe","Thermal critical","Thermal emergency","Thermal shutdown" }[Math.Clamp(thermal,0,6)] : "",
            sample.Iso is int iso ? $"ISO {iso}" : "",
            sample.ShutterUs is long shutter ? Shutter(shutter) : "",
            sample.Rotation is >=0 and <=3 ? $"{sample.Rotation*90}° source" : ""
        }.Where(value => value.Length > 0));
        var state = model.RemoteCamera;
        status.Text = model.RemoteStatus.Length > 0 ? model.RemoteStatus : state?.Pending is string pending ?
            $"Applying {pending}…" : state?.Notice ?? "";
        string? key = state == null ? null : Key(state);
        if (key != layoutKey)
        {
            layoutKey = key;
            body.Children.Clear();
            refresh.Clear();
            if (state != null) Build(state);
        }
        if (state != null)
            foreach (var update in refresh) update(state);
    }

    private static string Key(RemoteCamera state) => string.Join("|", new[] { state.Epoch.ToString(),state.Active }
        .Concat(state.Lenses.Select(lens=>lens.Id+" "+lens.Label))
        .Concat(state.Modes.Select(mode=>mode.Id)).Concat(state.Presets)
        .Concat(state.Fields.Select(field=>$"{field.Id}/{field.Min}/{field.Max}/{field.Step}/{field.Requires}/" +
            string.Join(",",field.Options.Select(option=>option.Value+":"+option.Label)))));

    private static string? ResolutionName(int width, int height) => (width, height) switch
    {
        (3840, 2160) => "4K",
        (2560, 1440) => "2K (1440p)",
        (1920, 1080) => "1080p",
        (1280, 720) => "720p",
        (854 or 848 or 720 or 640, 480) => "480p",
        _ => null
    };

    private void Build(RemoteCamera state)
    {
        var groups = state.Fields.GroupBy(field=>field.Group).ToDictionary(group=>group.Key,group=>group.ToArray());
        foreach (string group in new[] {"Video","Lens","Exposure","White balance","Focus","Lighting","Processing","Presets"})
        {
            if (!groups.ContainsKey(group) && group is not ("Video" or "Lens" or "Presets")) continue;
            var elements = Section(group);
            if (group == "Video")
            {
                var resolutions = state.Modes.GroupBy(mode => (mode.Width, mode.Height))
                    .OrderByDescending(set => set.Key.Width * (long)set.Key.Height)
                    .Select(set => (Name: ResolutionName(set.Key.Width, set.Key.Height), Modes: set))
                    .Where(choice => choice.Name is not null)
                    .DistinctBy(choice => choice.Name).ToArray();
                var resolution = Choice("Resolution", () =>
                {
                    if (model.RemoteCamera is not { } current) return Array.Empty<MenuChoice>();
                    return resolutions.Select(choice => new MenuChoice(choice.Name!,
                        () => SetMode(choice.Modes.FirstOrDefault(mode => mode.Fps == current.Mode.Fps)
                            ?? choice.Modes.First()))).ToArray();
                });
                var fps = Choice("Frame rate", () =>
                {
                    if (model.RemoteCamera is not { } current) return Array.Empty<MenuChoice>();
                    return current.Modes.Where(mode=>mode.Width==current.Mode.Width && mode.Height==current.Mode.Height)
                        .OrderBy(mode=>mode.Fps).Select(mode=>new MenuChoice(Rate(mode),()=>SetMode(mode))).ToArray();
                });
                elements.Children.Add(resolution);
                elements.Children.Add(fps);
                refresh.Add(current =>
                {
                    resolution.Content = ResolutionName(current.Mode.Width, current.Mode.Height)
                        ?? $"{current.Mode.Width} × {current.Mode.Height}";
                    fps.Content = Rate(current.Mode);
                    resolution.IsEnabled = current.Pending is null && resolutions.Length > 0;
                    fps.IsEnabled = current.Pending is null && current.Modes.Length > 0;
                });
            }
            if (group == "Lens")
            {
                var lens = Choice("Camera lens",()=> (model.RemoteCamera?.Lenses ?? Array.Empty<RemoteLens>())
                    .Select(entry=> new MenuChoice(entry.Label,()=>model.CameraCommand(new JsonObject
                        { ["op"]="lens",["camera"]=entry.Id }))).ToArray());
                elements.Children.Add(lens);
                refresh.Add(current =>
                {
                    lens.Content = current.Lenses.FirstOrDefault(entry=>entry.Id==current.Active)?.Label ?? "Camera lens";
                    lens.IsEnabled = current.Pending is null;
                });
                if (state.Fields.Any(field=>field.Id=="zoom"))
                    elements.Children.Add(ButtonFor("Reset zoom to 1×",()=>SetValue("zoom",1)));
            }
            if (group == "Focus" && state.SingleFocus)
                elements.Children.Add(ButtonFor("Focus now",()=>model.CameraCommand(new JsonObject { ["op"]="focus" })));
            if (group == "Presets")
            {
                elements.Children.Add(ButtonFor("Create preset",async () =>
                {
                    if (AskName("New preset") is string name) await Preset("create",name);
                }));
                if (state.Presets.Length > 0)
                    elements.Children.Add(Choice("Manage presets",()=> (model.RemoteCamera?.Presets ?? Array.Empty<string>())
                        .Select(name=>new MenuChoice(name,()=> Manage(name))).ToArray()));
                elements.Children.Add(ButtonFor("Restore camera defaults",()=>model.CameraCommand(new JsonObject { ["op"]="reset" })));
            }
            if (groups.TryGetValue(group,out var fields))
                foreach (var field in fields) elements.Children.Add(Editor(field));
        }
    }

    private StackPanel Section(string name)
    {
        var content = new StackPanel { Margin = new Thickness(10,6,10,8) };
        var section = new Expander
        {
            Header = name, Content = content, IsExpanded = expanded.Contains(name),
            Margin = new Thickness(0,4,0,0), Padding = new Thickness(0,2,0,4)
        };
        section.SetResourceReference(HeaderedContentControl.HeaderTemplateProperty, "ProSectionHeader");
        section.Expanded += (_,_)=> expanded.Add(name);
        section.Collapsed += (_,_)=> expanded.Remove(name);
        body.Children.Add(section);
        return content;
    }

    private FrameworkElement Editor(RemoteField field)
    {
        bool Enabled(RemoteCamera camera) => camera.Pending == null && (field.Requires == null ||
            camera.Values.TryGetValue(field.Requires,out var value) && value == field.RequiresValue);
        if (field.Options.Length > 0)
        {
            var choice = Choice(field.Label,()=>field.Options.Select(option =>
                new MenuChoice(option.Label,()=>SetValue(field.Id,option.Value))).ToArray());
            refresh.Add(current =>
            {
                var selected = current.Values.GetValueOrDefault(field.Id,field.Initial);
                choice.Content = $"{field.Label} · {field.Options.FirstOrDefault(option=>option.Value==selected)?.Label}";
                choice.IsEnabled = Enabled(current);
            });
            return choice;
        }

        bool logarithmic = field.Style == "shutter" && field.Min > 0 && field.Max > field.Min;
        double Map(double value) => logarithmic ? Math.Log(value) : value;
        double Quantize(double value)
        {
            if (logarithmic) value = Math.Exp(value);
            if (field.Step > 0) value = field.Min + Math.Round((value-field.Min)/field.Step)*field.Step;
            return Math.Clamp(value,field.Min,field.Max);
        }
        var parent = new StackPanel { Margin = new Thickness(1,5,1,7) };
        var name = new TextBlock { Text=field.Label };
        var slider = new Slider
        {
            Minimum=Map(field.Min),Maximum=Map(field.Max),Value=Map(field.Initial),
            SmallChange=(Map(field.Max)-Map(field.Min))/120,LargeChange=(Map(field.Max)-Map(field.Min))/12,
            Margin=new Thickness(0,3,0,0),ToolTip=field.Label
        };
        System.Windows.Automation.AutomationProperties.SetName(slider,field.Label);
        bool fromPhone = false;
        int epoch = model.RemoteCamera?.Epoch ?? -1;
        DispatcherTimer timer = new(DispatcherPriority.Background) { Interval = TimeSpan.FromMilliseconds(170) };
        timer.Tick += async (_,_) =>
        {
            timer.Stop();
            if (model.RemoteCamera?.Epoch == epoch && model.RemoteCamera is { } current && Enabled(current))
                await SetValue(field.Id,Quantize(slider.Value),epoch);
        };
        slider.ValueChanged += (_,_) =>
        {
            name.Text = $"{field.Label} · {Format(field,Quantize(slider.Value))}";
            if (fromPhone) return;
            timer.Stop();
            timer.Start();
        };
        refresh.Add(current =>
        {
            slider.IsEnabled = Enabled(current);
            if (slider.IsMouseCaptureWithin || timer.IsEnabled) return;
            fromPhone = true;
            double applied = current.Values.GetValueOrDefault(field.Id,field.Initial);
            slider.Value = Map(Math.Clamp(applied,field.Min,field.Max));
            name.Text = $"{field.Label} · {Format(field,applied)}";
            fromPhone = false;
        });
        parent.Children.Add(name);
        parent.Children.Add(slider);
        return parent;
    }

    private static string Rate(RemoteMode mode) => mode.Fps == mode.MinFps ? $"{mode.Fps} fps" : $"Up to {mode.Fps} fps";
    private static string Shutter(double value) => value >= 1e6 ? $"{value/1e6:F2} s" : $"1/{Math.Round(1e6/Math.Max(1,value)):F0}";
    private static string Format(RemoteField field,double value) => field.Style switch
    {
        "shutter" => Shutter(value), "ev" => value.ToString("+0.00;-0.00;0.00",CultureInfo.CurrentCulture)+" EV",
        "zoom" => $"{value:F2}×", "distance" => value > 0 ? $"{1/value:F2} m" : "∞",
        "kelvin" => $"{value:F0} K", _ => $"{value:F0}"
    };

    private System.Threading.Tasks.Task SetMode(RemoteMode mode) =>
        model.CameraCommand(new JsonObject { ["op"]="mode",["mode"]=mode.Id });

    private System.Threading.Tasks.Task SetValue(string id,double value,int? epoch=null) =>
        model.CameraCommand(new JsonObject { ["op"]="set",["values"]=new JsonObject { [id]=value } },epoch);

    private System.Threading.Tasks.Task Preset(string action,string name,string? next=null) =>
        model.CameraCommand(new JsonObject { ["op"]="preset",["action"]=action,["name"]=name,["newName"]=next });

    private System.Threading.Tasks.Task Manage(string name)
    {
        var owner = Window.GetWindow(this);
        var dialog = Dialog(name,owner);
        var list = new StackPanel { Margin=new Thickness(18) };
        dialog.Content = list;
        void Add(string label,Func<System.Threading.Tasks.Task> execute)
        {
            list.Children.Add(ButtonFor(label,async ()=> { dialog.Close(); await execute(); }));
        }
        Add("Apply",()=>Preset("apply",name));
        Add("Update from applied settings",()=>Preset("update",name));
        Add("Rename",async ()=> { if (AskName("Rename preset",name) is string next) await Preset("rename",name,next); });
        Add("Duplicate",async ()=> { if (AskName("Duplicate preset") is string next) await Preset("duplicate",name,next); });
        Add("Delete",async ()=>
        {
            if (MessageBox.Show(owner,$"Delete preset “{name}”?","LensLink",MessageBoxButton.YesNo)==MessageBoxResult.Yes)
                await Preset("delete",name);
        });
        dialog.ShowDialog();
        return System.Threading.Tasks.Task.CompletedTask;
    }

    private string? AskName(string title,string original="")
    {
        var dialog = Dialog(title,Window.GetWindow(this));
        var input = new TextBox { Text=original,MaxLength=36 };
        var confirm = new Button { Content="Save",IsDefault=true,Margin=new Thickness(0,9,0,0) };
        confirm.Click += (_,_) => { if (!string.IsNullOrWhiteSpace(input.Text)) dialog.DialogResult=true; };
        dialog.Loaded += (_,_)=> { input.Focus(); input.SelectAll(); };
        dialog.Content = new StackPanel { Margin=new Thickness(18),Children={input,confirm} };
        return dialog.ShowDialog()==true ? input.Text.Trim() : null;
    }

    private static Window Dialog(string name,Window? owner) => new()
    {
        Title=name,Owner=owner,Width=320,SizeToContent=SizeToContent.Height,WindowStartupLocation=WindowStartupLocation.CenterOwner,
        ResizeMode=ResizeMode.NoResize,ShowInTaskbar=false,Style=(Style)Application.Current.FindResource(typeof(Window))
    };

    private sealed record MenuChoice(string Label,Func<System.Threading.Tasks.Task> Action);

    private static Button Choice(string label,Func<MenuChoice[]> entries)
    {
        var button = new Button { Content=label,Margin=new Thickness(0,2,0,2),HorizontalContentAlignment=HorizontalAlignment.Left };
        button.Click += (_,_) =>
        {
            var entriesNow = entries();
            if (entriesNow.Length == 0) return;
            var menu = new ContextMenu { PlacementTarget=button,Placement=PlacementMode.Bottom,MaxHeight=370 };
            foreach (var choice in entriesNow)
            {
                var item = new MenuItem { Header=choice.Label };
                item.Click += async (_,_)=> await choice.Action();
                menu.Items.Add(item);
            }
            menu.IsOpen=true;
        };
        return button;
    }

    private static Button ButtonFor(string label,Func<System.Threading.Tasks.Task> action)
    {
        var button = new Button { Content=label,Margin=new Thickness(0,2,0,2),HorizontalContentAlignment=HorizontalAlignment.Left };
        button.Click += async (_,_)=> await action();
        return button;
    }

    private static TextBlock Muted()
    {
        var text = new TextBlock { TextWrapping=TextWrapping.Wrap,Margin=new Thickness(0,2,0,2) };
        text.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
        return text;
    }
}

