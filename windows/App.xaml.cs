using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows;

namespace LensLink;

public partial class App : Application
{
    private Mutex? mutex;
    private nint decoder;

    protected override void OnStartup(StartupEventArgs args)
    {
        base.OnStartup(args);
        if (args.Args.Length == 1 && args.Args[0] is "--camera-install" or "--camera-remove")
        {
            Shutdown(CameraSetup.RunRegistration(args.Args[0] == "--camera-remove"));
            return;
        }

        mutex = new Mutex(true, @"Local\LensLink.Desktop.1", out bool first);
        if (!first)
        {
            MessageBox.Show("LensLink is already running. Check its icon in the system tray.", "LensLink",
                MessageBoxButton.OK, MessageBoxImage.Information);
            Shutdown();
            return;
        }
        try
        {
            if (!File.Exists(CameraSetup.Component(true)) || !File.Exists(CameraSetup.Component(false)) ||
                !File.Exists(CameraSetup.MediaComponent))
                throw new FileNotFoundException("Camera files are missing. Extract the entire LensLink ZIP.");
            decoder = NativeLibrary.Load(Path.Combine(AppContext.BaseDirectory, "LensLinkVideo.dll"));
            int media = Native.ll_initialize();
            if (media < 0) throw new InvalidOperationException($"Windows Media Foundation could not start (0x{media:X8}).");
            MainWindow = new MainWindow();
            MainWindow.Show();
        }
        catch (Exception ex) when (ex is IOException or BadImageFormatException or DllNotFoundException or
            EntryPointNotFoundException or InvalidOperationException or UnauthorizedAccessException)
        {
            MessageBox.Show(ex.Message, "LensLink could not start", MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        mutex?.Dispose();
        if (decoder != 0) NativeLibrary.Free(decoder);
        base.OnExit(e);
    }
}
