using Microsoft.Win32;
using System;
using System.ComponentModel;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace LensLink;

public partial class MainWindow : Window
{
    private readonly MainViewModel model;
    private readonly Forms.NotifyIcon tray = new();
    private readonly Forms.ToolStripMenuItem trayLink = new("Connect");
    private readonly DispatcherTimer timer;
    private readonly GridLength sidebarWidth;
    private readonly double sidebarMinWidth;
    private Icon? trayIcon;
    private bool fullscreen;
    private bool closing;
    private bool readyToClose;
    private WindowState previousWindowState;
    private WindowStyle previousWindowStyle;

    public MainWindow()
    {
        InitializeComponent();
        sidebarWidth = SidebarColumn.Width;
        sidebarMinWidth = SidebarColumn.MinWidth;
        model = new MainViewModel(Dispatcher) { VerifyPairing = Pairing };
        DataContext = model;
        ProControls.Content = new CameraControlsPanel(model);
        timer = new DispatcherTimer(TimeSpan.FromMilliseconds(32), DispatcherPriority.Render,
            (_, _) => { model.Tick(); Guides.Update(model); }, Dispatcher);
        tray.ContextMenuStrip = new Forms.ContextMenuStrip();
        tray.ContextMenuStrip.Items.Add("Restore LensLink", null, (_, _) => Restore());
        tray.ContextMenuStrip.Items.Add(trayLink);
        tray.ContextMenuStrip.Items.Add("Exit", null, (_, _) => Close());
        trayLink.Click += (_, _) => { if (!model.Working) Restore(); model.Connect(); };
        tray.DoubleClick += (_, _) => Restore();
        model.PropertyChanged += ModelChanged;
        UpdateTray();
        tray.Visible = true;
        Loaded += (_, _) => model.Start();
        StateChanged += (_, _) => { if (WindowState == WindowState.Minimized) Hide(); };
        PreviewKeyDown += (_, args) =>
        {
            if (args.Key == Key.Escape && fullscreen) { ToggleFullscreen(); args.Handled = true; }
        };
        Closing += async (_, args) =>
        {
            if (readyToClose) return;
            args.Cancel = true;
            if (closing) return;
            closing = true;
            await model.CloseAsync();
            readyToClose = true;
            _ = Dispatcher.BeginInvoke(Close);
        };
        Closed += (_, _) =>
        {
            timer.Stop();
            tray.Visible = false;
            tray.Dispose();
            trayIcon?.Dispose();
        };
    }

    private void Restore()
    {
        Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        Activate();
    }

    private void ModelChanged(object? sender, PropertyChangedEventArgs args)
    {
        if (args.PropertyName is nameof(MainViewModel.State) or nameof(MainViewModel.Working) or nameof(MainViewModel.Connected))
            UpdateTray();
    }

    [DllImport("user32.dll")] private static extern bool DestroyIcon(nint icon);

    private void UpdateTray()
    {
        tray.Text = model.Connected ? "LensLink • Connected" : "LensLink";
        trayLink.Text = model.LinkAction;
        using var bitmap = new Bitmap(32, 32);
        using var graphics = Graphics.FromImage(bitmap);
        graphics.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        using var fill = new SolidBrush(model.Connected ? Color.FromArgb(85, 206, 145) : Color.FromArgb(86, 200, 216));
        using var dark = new SolidBrush(Color.FromArgb(16, 17, 20));
        graphics.FillEllipse(dark, 0, 0, 32, 32);
        graphics.FillRectangle(fill, 6, 10, 20, 14);
        graphics.FillRectangle(fill, 11, 7, 9, 6);
        graphics.FillEllipse(dark, 11, 11, 10, 10);
        graphics.FillEllipse(fill, 14, 14, 4, 4);
        nint handle = bitmap.GetHicon();
        using var temporary = System.Drawing.Icon.FromHandle(handle);
        Icon icon = (Icon)temporary.Clone();
        DestroyIcon(handle);
        tray.Icon = icon;
        trayIcon?.Dispose();
        trayIcon = icon;
    }

    private void ConnectSelected(object sender, RoutedEventArgs args) => model.Connect();
    private void ScanPhones(object sender, RoutedEventArgs args) => model.ScanNow();
    private void ConnectDiscovered(object sender, MouseButtonEventArgs args)
    {
        if (!model.Working && model.SelectedPhone is not null) model.Connect();
    }
    private void ConnectAddress(object sender, RoutedEventArgs args) => model.Connect(useAddress: true);
    private void IpKey(object sender, KeyEventArgs args) { if (args.Key == Key.Enter) model.Connect(useAddress: true); }
    private async void SwitchCamera(object sender, RoutedEventArgs args) => await model.Control(2);
    private async void BlackScreen(object sender, RoutedEventArgs args) => await model.Control(3);
    private void Rotate(object sender, RoutedEventArgs args) => model.Rotate();
    private async void SetupCamera(object sender, RoutedEventArgs args) => await model.SetupCamera(false);
    private void Fullscreen(object sender, RoutedEventArgs args) => ToggleFullscreen();

    private async void PreviewFocus(object sender, MouseButtonEventArgs args)
    {
        var area = Guides.VideoRect();
        var point = args.GetPosition(Guides);
        if (area.Contains(point))
            await model.FocusAt((point.X-area.X)/area.Width,(point.Y-area.Y)/area.Height);
    }

    private void MonitorMenu(object sender, RoutedEventArgs args)
    {
        var menu = new ContextMenu { PlacementTarget=(Button)sender };
        foreach (var (flag,label) in new[]
        {
            (MonitorTools.Grid,"Rule of thirds"),(MonitorTools.Center,"Center marker"),
            (MonitorTools.SafeArea,"Safe area"),(MonitorTools.Histogram,"Luminance histogram"),
            (MonitorTools.Zebras,"Highlight zebras"),(MonitorTools.FocusPeaking,"Focus peaking")
        })
        {
            var item = new MenuItem { Header=label,IsCheckable=true,IsChecked=model.Monitor.Tools.HasFlag(flag) };
            item.Click += (_,_) => model.UpdateMonitor(item.IsChecked ? model.Monitor.Tools | flag : model.Monitor.Tools & ~flag);
            menu.Items.Add(item);
        }
        menu.IsOpen=true;
    }

    private void ToggleFullscreen()
    {
        fullscreen = !fullscreen;
        if (fullscreen)
        {
            previousWindowState = WindowState;
            previousWindowStyle = WindowStyle;
            WindowStyle = WindowStyle.None;
            WindowState = WindowState.Maximized;
        }
        else
        {
            WindowStyle = previousWindowStyle;
            WindowState = previousWindowState;
        }
        Visibility panels = fullscreen ? Visibility.Collapsed : Visibility.Visible;
        TopBar.Visibility = Bottom.Visibility = Sidebar.Visibility = panels;
        Layout.Margin = fullscreen ? new Thickness(0) : new Thickness(24, 16, 24, 14);
        Layout.RowDefinitions[0].Height = new GridLength(fullscreen ? 0 : 50);
        Layout.RowDefinitions[2].Height = new GridLength(fullscreen ? 0 : 42);
        Layout.ColumnDefinitions[1].Width = new GridLength(fullscreen ? 0 : 16);
        SidebarColumn.MinWidth = fullscreen ? 0 : sidebarMinWidth;
        SidebarColumn.Width = fullscreen ? new GridLength(0) : sidebarWidth;
        FullScreenButton.Content = fullscreen ? "Exit fullscreen" : "Fullscreen";
    }

    private Task<string?> Pairing(CancellationToken stop) =>
        Dispatcher.InvokeAsync(() => ShowPairing(stop), DispatcherPriority.Normal, stop).Task;

    private string? ShowPairing(CancellationToken stop)
    {
        Restore();
        var body = new StackPanel { Margin = new Thickness(22) };
        body.Children.Add(new TextBlock
        {
            Text = "Enter the 8-digit code shown on your phone. Tap Allow on the phone to finish pairing.",
            TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 12)
        });
        var code = new TextBox { MaxLength = 9, FontSize = 20 };
        body.Children.Add(code);
        var confirm = new Button { Content = "Pair", IsDefault = true, Margin = new Thickness(0, 12, 0, 0) };
        confirm.Style = (Style)FindResource("PrimaryButton");
        body.Children.Add(confirm);
        var dialog = Dialog("Pair with phone", body);
        confirm.Click += (_, _) => { dialog.DialogResult = true; };
        dialog.Loaded += (_, _) => code.Focus();
        using var registration = stop.Register(() => Dispatcher.BeginInvoke(() => { if (dialog.IsVisible) dialog.Close(); }));
        return dialog.ShowDialog() == true ? code.Text.Trim() : null;
    }

    private Window Dialog(string title, StackPanel body) => new()
    {
        Owner = this, Title = title, Width = 430, SizeToContent = SizeToContent.Height,
        WindowStartupLocation = WindowStartupLocation.CenterOwner,
        ResizeMode = ResizeMode.NoResize, ShowInTaskbar = false, Content = body,
        Style = (Style)FindResource(typeof(Window))
    };

    private void OpenSettings(object sender, RoutedEventArgs args)
    {
        var settings = model.Preferences;
        var body = new StackPanel { Margin = new Thickness(22) };
        var reconnect = new CheckBox { Content = "Automatically reconnect", IsChecked = settings.Reconnect,
            ToolTip = "Try to reconnect if the phone's stream drops." };
        var startupConnect = new CheckBox { Content = "Connect to the last phone at startup", IsChecked = settings.ConnectOnStartup,
            ToolTip = "Try the last saved phone when LensLink opens. Start streaming on the phone first." };
        var software = new CheckBox { Content = "Use software decoder on the next connection", IsChecked = settings.SoftwareDecoder,
            ToolTip = "Decode video on the CPU on the next connection. Try it if the video stutters or flickers." };
        const string startupPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
        bool starts;
        using (var startupKey = Registry.CurrentUser.OpenSubKey(startupPath))
            starts = startupKey?.GetValue("LensLink") is string;
        var startup = new CheckBox { Content = "Launch with Windows", IsChecked = starts };
        body.Children.Add(reconnect);
        body.Children.Add(startupConnect);
        body.Children.Add(startup);
        body.Children.Add(software);
        var forget = new Button { Content = "Forget the last phone", IsEnabled = settings.LastPeer != null, Margin = new Thickness(0, 10, 0, 0),
            ToolTip = "Remove the saved pairing from this PC. Pair again on the next connection." };
        var remove = new Button { Content = "Uninstall virtual camera", Margin = new Thickness(0, 6, 0, 0),
            ToolTip = "Remove LensLink Camera from Windows. This requires administrator approval." };
        var updates = new Button { Content = "Check for updates", Margin = new Thickness(0, 6, 0, 0),
            ToolTip = "Check GitHub for the latest Windows and Android downloads." };
        var done = new Button { Content = "Save settings", IsDefault = true, Margin = new Thickness(0, 12, 0, 0) };
        done.Style = (Style)FindResource("PrimaryButton");
        body.Children.Add(forget);
        body.Children.Add(remove);
        body.Children.Add(updates);
        body.Children.Add(done);
        var dialog = Dialog("LensLink settings", body);
        forget.Click += (_, _) => { model.Forget(); forget.IsEnabled = false; };
        remove.Click += async (_, _) => { dialog.Close(); await model.SetupCamera(true); };
        updates.Click += (_, _) => ShowUpdates(dialog);
        done.Click += (_, _) =>
        {
            try
            {
                if (starts != (startup.IsChecked == true))
                {
                    using var key = Registry.CurrentUser.CreateSubKey(startupPath);
                    if (startup.IsChecked == true) key.SetValue("LensLink", $"\"{Environment.ProcessPath}\"");
                    else key.DeleteValue("LensLink", false);
                }
                settings.Reconnect = reconnect.IsChecked == true;
                settings.ConnectOnStartup = startupConnect.IsChecked == true;
                settings.SoftwareDecoder = software.IsChecked == true;
                model.Save();
                dialog.DialogResult = true;
            }
            catch (Exception ex) when (ex is UnauthorizedAccessException or System.IO.IOException)
            {
                MessageBox.Show(dialog, ex.Message, "LensLink settings", MessageBoxButton.OK, MessageBoxImage.Error);
            }
        };
        dialog.ShowDialog();
    }

    private void ShowUpdates(Window owner)
    {
        var installed = new Version(typeof(MainWindow).Assembly.GetName().Version!.ToString(3));
        var body = new StackPanel { Margin = new Thickness(22) };
        var status = new TextBlock { Text = $"Windows version {installed}. Checking GitHub…", TextWrapping = TextWrapping.Wrap };
        var dialog = Dialog("LensLink updates", body);
        dialog.Owner = owner;
        using var stop = new CancellationTokenSource();

        Button DownloadButton(string label, Uri? address)
        {
            var button = new Button { Content = label, Margin = new Thickness(0, 8, 0, 0), IsEnabled = address is not null };
            if (address is not null) button.Click += (_, _) => OpenReleaseLink(address);
            return button;
        }

        void OpenReleaseLink(Uri address)
        {
            try
            {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(address.AbsoluteUri)
                    { UseShellExecute = true })?.Dispose();
            }
            catch (Exception ex) when (ex is Win32Exception or InvalidOperationException)
            {
                status.Text = "Could not open your browser. Visit github.com/parranoic/LensLink/releases.";
            }
        }

        body.Children.Add(status);
        var downloads = new StackPanel();
        body.Children.Add(downloads);
        body.Children.Add(DownloadButton("Open GitHub releases", ReleaseUpdates.ReleasesPage));
        var close = new Button { Content = "Close", IsCancel = true, Margin = new Thickness(0, 12, 0, 0) };
        body.Children.Add(close);
        dialog.Closed += (_, _) => stop.Cancel();
        dialog.Loaded += async (_, _) =>
        {
            try
            {
                var release = await ReleaseUpdates.CheckAsync(stop.Token);
                if (stop.IsCancellationRequested) return;
                status.Text = release.Version.CompareTo(installed) switch
                {
                    > 0 => $"Windows update available. You have {installed}. GitHub has {release.Version}.",
                    0 => $"Windows is up to date at {installed}.",
                    _ => $"Your Windows build {installed} is newer than GitHub release {release.Version}."
                };
                if (release.WindowsZip is { } zip && release.Version >= installed)
                    downloads.Children.Add(DownloadButton("Download Windows ZIP", zip));
                if (release.AndroidApk is { } apk)
                    downloads.Children.Add(DownloadButton("Download Android APK", apk));
            }
            catch (Exception ex) when (ex is System.Net.Http.HttpRequestException or
                System.Text.Json.JsonException or System.IO.IOException or OperationCanceledException)
            {
                if (!stop.IsCancellationRequested)
                    status.Text = $"Windows version {installed}. Could not check GitHub. Try again or open the releases page.";
            }
        };
        dialog.ShowDialog();
    }
}
