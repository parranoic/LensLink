using System;
using System.Diagnostics;
using System.Threading;
using System.Windows;
using System.Windows.Media;

namespace LensLink;

[Flags]
internal enum MonitorTools { None=0, Grid=1, Center=2, SafeArea=4, Histogram=8, Zebras=16, FocusPeaking=32 }

internal sealed class PreviewAnalysis(MonitorTools initial)
{
    private int tools = (int)initial;
    private long nextHistogram;
    private int[]? histogram;
    internal MonitorTools Tools { get => (MonitorTools)Volatile.Read(ref tools); set => Volatile.Write(ref tools,(int)value); }
    internal int[]? Histogram => Volatile.Read(ref histogram);

    private static int Luma(byte[] pixels,int offset) => (19*pixels[offset] + 183*pixels[offset+1] + 54*pixels[offset+2]) >> 8;

    internal void Apply(PreviewFrame frame)
    {
        var enabled = Tools;
        int stride = 1920*4;
        byte[] pixels = frame.Pixels;
        long now = Stopwatch.GetTimestamp();
        if (enabled.HasFlag(MonitorTools.Histogram) && now >= nextHistogram)
        {
            nextHistogram = now+Stopwatch.Frequency/8;
            var bins = new int[64];
            for (int y=0;y<frame.Height;y+=8)
                for (int x=0;x<frame.Width;x+=8)
                    bins[Luma(pixels,(frame.Y+y)*stride+(frame.X+x)*4) >> 2]++;
            Volatile.Write(ref histogram,bins);
        }
        bool zebra = enabled.HasFlag(MonitorTools.Zebras);
        bool peaking = enabled.HasFlag(MonitorTools.FocusPeaking);
        if (!zebra && !peaking) return;
        for (int y=0;y<frame.Height-1;y+=2)
        {
            for (int x=0;x<frame.Width-1;x+=2)
            {
                int offset = (frame.Y+y)*stride+(frame.X+x)*4;
                int measured = Luma(pixels,offset);
                bool warn = zebra && measured >= 238 && ((x+y)&12)<4;
                if (warn)
                {
                    pixels[offset] = 24;
                    pixels[offset+1] = 222;
                    pixels[offset+2] = 255;
                }
                else if (peaking && Math.Abs(measured-Luma(pixels,offset+4))+
                    Math.Abs(measured-Luma(pixels,offset+stride)) >= 55)
                {
                    pixels[offset] = 190;
                    pixels[offset+1] = 255;
                    pixels[offset+2] = 60;
                }
            }
        }
    }
}

public sealed class PreviewGuides : FrameworkElement
{
    private MonitorTools tools;
    private int[]? bins;
    private double width;
    private double height;
    private static readonly Pen Guide = new(new SolidColorBrush(Color.FromArgb(185,221,240,244)),1);
    private static readonly Pen Accent = new(new SolidColorBrush(Color.FromArgb(220,86,200,216)),1.5);
    private static readonly SolidColorBrush GraphBackground = new(Color.FromArgb(203,13,16,19));

    internal void Update(MainViewModel model)
    {
        var options = model.HasVideo ? model.Monitor.Tools : MonitorTools.None;
        int[]? values = options.HasFlag(MonitorTools.Histogram) ? model.Monitor.Histogram : null;
        if (tools == options && bins == values && width == model.Preview.Width && height == model.Preview.Height) return;
        tools = options;
        bins = values;
        width = model.Preview.Width;
        height = model.Preview.Height;
        InvalidateVisual();
    }

    internal Rect VideoRect()
    {
        if (width <= 0 || height <= 0 || ActualWidth <= 0 || ActualHeight <= 0) return Rect.Empty;
        double scale = Math.Min(ActualWidth/width,ActualHeight/height);
        double w = width*scale, h = height*scale;
        return new Rect((ActualWidth-w)/2,(ActualHeight-h)/2,w,h);
    }

    protected override void OnRender(DrawingContext dc)
    {
        var area = VideoRect();
        if (tools == MonitorTools.None || area.IsEmpty) return;
        if (tools.HasFlag(MonitorTools.Grid))
            foreach (double f in new[] { 1.0/3,2.0/3 })
            {
                double x = area.X+area.Width*f, y = area.Y+area.Height*f;
                dc.DrawLine(Guide,new Point(x,area.Top),new Point(x,area.Bottom));
                dc.DrawLine(Guide,new Point(area.Left,y),new Point(area.Right,y));
            }
        if (tools.HasFlag(MonitorTools.SafeArea))
        {
            Rect safe = area;
            safe.Inflate(-area.Width*.1,-area.Height*.1);
            dc.DrawRectangle(null,Guide,safe);
        }
        if (tools.HasFlag(MonitorTools.Center))
        {
            double x = area.X+area.Width/2, y = area.Y+area.Height/2;
            dc.DrawLine(Accent,new Point(x-9,y),new Point(x+9,y));
            dc.DrawLine(Accent,new Point(x,y-9),new Point(x,y+9));
        }
        if (bins is null || area.Width < 120 || area.Height < 100) return;
        double graphWidth = Math.Min(180,area.Width*.38), graphHeight = Math.Min(75,area.Height*.22);
        var graph = new Rect(area.Right-graphWidth-12,area.Bottom-graphHeight-12,graphWidth,graphHeight);
        dc.DrawRoundedRectangle(GraphBackground,Guide,graph,4,4);
        int max = 1;
        foreach (int value in bins) max = Math.Max(max,value);
        double spacing = (graph.Width-12)/bins.Length;
        for (int i=0;i<bins.Length;i++)
        {
            double x = graph.X+6+i*spacing, y = graph.Bottom-6;
            dc.DrawLine(Accent,new Point(x,y),new Point(x,y-(graph.Height-12)*(bins[i]/(double)max)));
        }
    }
}
