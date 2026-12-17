using Microsoft.Win32;
using System;
using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Runtime.InteropServices;
using System.Threading.Tasks;

namespace LensLink;

internal static class CameraSetup
{
    private const string Id = "{94FBCD63-6BB2-4BDD-9E5B-833AB993957D}";
    private const string Category = "{860BB310-5D01-11D0-BD3B-00A0C911CE86}";
    private const string MediaId = "{F0DB6C14-8FE1-4D0F-B6DF-60117B01C7A4}";
    private static bool MediaFoundation => OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000);
    internal static string MediaComponent => Path.Combine(AppContext.BaseDirectory, "camera", "x64", "LensLinkMediaSource.dll");
    private static string InstallRoot => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "LensLink");
    private static string MediaInstallation => Path.Combine(InstallRoot, "Camera", "x64", "LensLinkMediaSource.dll");
    private static string Frames => Path.Combine(InstallRoot, "frames.bin");

    internal static string Component(bool x64) => Path.Combine(AppContext.BaseDirectory, "camera", x64 ? "x64" : "x86", "LensLinkCamera.dll");

    private static string Installation(bool x64) => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "LensLink", "Camera",
        x64 ? "x64" : "x86", "LensLinkCamera.dll");

    private static string? RegisteredPath(bool x64)
    {
        using var root = RegistryKey.OpenBaseKey(RegistryHive.LocalMachine, x64 ? RegistryView.Registry64 : RegistryView.Registry32);
        using var key = root.OpenSubKey($@"Software\Classes\CLSID\{Id}\InprocServer32");
        using var device = root.OpenSubKey($@"Software\Classes\CLSID\{Category}\Instance\{Id}");
        if (device?.GetValue("FriendlyName") as string != "LensLink Camera") return null;
        return key?.GetValue(null) as string;
    }

    internal static bool IsReady()
    {
        if (!MediaFoundation) return IsReady(true) && IsReady(false);
        using var key = Registry.LocalMachine.OpenSubKey($@"Software\Classes\CLSID\{MediaId}\InprocServer32");
        return string.Equals(key?.GetValue(null) as string, MediaInstallation, StringComparison.OrdinalIgnoreCase) &&
            File.Exists(MediaInstallation) && File.Exists(Frames) && Native.ll_mf_camera_present() != 0;
    }
    private static bool IsReady(bool x64)
    {
        string? path = RegisteredPath(x64);
        return string.Equals(path, Installation(x64), StringComparison.OrdinalIgnoreCase) && File.Exists(path);
    }

    internal static async Task Change(bool uninstall)
    {
        using var process = Process.Start(new ProcessStartInfo
        {
            FileName = Environment.ProcessPath ?? throw new InvalidOperationException("Launcher path is unavailable."),
            UseShellExecute = true, Verb = "runas",
            Arguments = uninstall ? "--camera-remove" : "--camera-install",
            WindowStyle = ProcessWindowStyle.Hidden
        }) ?? throw new InvalidOperationException("The camera setup did not start.");
        await process.WaitForExitAsync();
        if (process.ExitCode != 0) throw new IOException("Windows could not update the virtual camera. Close apps using LensLink Camera and try again.");
        if (!uninstall && !IsReady()) throw new IOException("Windows did not report both camera registrations.");
        if (uninstall && (IsReady() || RegisteredPath(true) != null || RegisteredPath(false) != null))
            throw new IOException("Windows still reports a LensLink camera registration.");
    }

    internal static int RunRegistration(bool uninstall)
    {
        try
        {
            if (MediaFoundation)
            {
                UpdateMediaFoundation(uninstall);
                foreach (bool x64 in new[] { true, false })
                    if (File.Exists(Installation(x64)))
                    {
                        Register(Installation(x64), x64, uninstall: true);
                        File.Delete(Installation(x64));
                    }
                return 0;
            }
            foreach (bool x64 in new[] { true, false })
            {
                string path = Installation(x64);
                if (uninstall)
                {
                    if (File.Exists(path))
                    {
                        Register(path, x64, uninstall: true);
                        File.Delete(path);
                    }
                }
                else
                {
                    string source = Component(x64);
                    CopyComponent(source, path);
                    Register(path, x64, uninstall: false);
                }
            }
            return 0;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.ComponentModel.Win32Exception or COMException)
        {
            Console.Error.WriteLine(ex.Message);
            return 1;
        }
    }

    private static void UpdateMediaFoundation(bool uninstall)
    {
        string registryPath = $@"Software\Classes\CLSID\{MediaId}";
        Marshal.ThrowExceptionForHR(Native.ll_initialize());
        if (uninstall)
        {
            using var registered = Registry.LocalMachine.OpenSubKey(registryPath);
            if (registered != null) Marshal.ThrowExceptionForHR(Native.ll_mf_camera_change(1));
            Registry.LocalMachine.DeleteSubKeyTree(registryPath, false);
            RemoveUnlockedFile(MediaInstallation);
            RemoveUnlockedFile(Frames);
            return;
        }

        CopyComponent(MediaComponent, MediaInstallation);
        if (!File.Exists(Frames))
        {
            using var backing = new FileStream(Frames, FileMode.CreateNew, FileAccess.Write, FileShare.None);
            backing.SetLength(96 + 3L * (1920 * 1080 * 3 / 2 + 32));
        }
        var permissions = new FileSecurity();
        permissions.SetAccessRuleProtection(true, false);
        var user = WindowsIdentity.GetCurrent().User ?? throw new IOException("Could not identify the installing user.");
        void Grant(SecurityIdentifier identity, FileSystemRights rights) =>
            permissions.AddAccessRule(new FileSystemAccessRule(identity, rights, AccessControlType.Allow));
        Grant(user, FileSystemRights.Modify);
        Grant(new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null), FileSystemRights.FullControl);
        Grant(new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null), FileSystemRights.FullControl);
        Grant(new SecurityIdentifier(WellKnownSidType.LocalServiceSid, null), FileSystemRights.Read);
        new FileInfo(Frames).SetAccessControl(permissions);
        using var key = Registry.LocalMachine.CreateSubKey(registryPath + @"\InprocServer32");
        key.SetValue(null, MediaInstallation);
        key.SetValue("ThreadingModel", "Both");
        Marshal.ThrowExceptionForHR(Native.ll_mf_camera_change(0));
    }

    private static void CopyComponent(string source, string destination)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(destination)!);
        if (File.Exists(destination) && CryptographicOperations.FixedTimeEquals(Hash(source), Hash(destination))) return;
        string temp = destination + ".new";
        File.Copy(source, temp, true);
        File.Move(temp, destination, true);
    }

    private static void RemoveUnlockedFile(string path)
    {
        try { File.Delete(path); }
        catch (IOException ex) when ((ex.HResult & 0xFFFF) is 32 or 33)
        {
            // Frame Server can retain mapped files after removing the registered device.
            // A later repair or removal can reuse or remove those files.
        }
    }

    private static byte[] Hash(string path)
    {
        using var file = File.OpenRead(path);
        return SHA256.HashData(file);
    }

    private static void Register(string path, bool x64, bool uninstall)
    {
        string windows = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
        string tool = Path.Combine(windows, x64 ? "System32" : "SysWOW64", "regsvr32.exe");
        var launch = new ProcessStartInfo { FileName = tool, UseShellExecute = false, CreateNoWindow = true };
        launch.ArgumentList.Add("/s");
        if (uninstall) launch.ArgumentList.Add("/u");
        launch.ArgumentList.Add(path);
        using var process = Process.Start(launch) ?? throw new IOException("Could not start camera registration.");
        process.WaitForExit();
        if (process.ExitCode != 0) throw new IOException($"Camera registration returned error {process.ExitCode}.");
    }
}
