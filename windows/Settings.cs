using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json;

namespace LensLink;

internal sealed record Peer(string Name, string Address, string Fingerprint, string ProtectedToken);

internal sealed class Settings
{
    internal static string DataPath { get; } = ResolvePath();
    public bool Reconnect { get; set; } = true;
    public bool ConnectOnStartup { get; set; }
    public bool SoftwareDecoder { get; set; }
    public int MonitorTools { get; set; }
    public Peer? LastPeer { get; set; }

    internal static Settings Read()
    {
        try { return JsonSerializer.Deserialize<Settings>(File.ReadAllText(Path.Combine(DataPath, "settings.json"))) ?? new(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException) { return new(); }
    }

    internal void Save()
    {
        string path = Path.Combine(DataPath, "settings.json");
        string temp = path + ".tmp";
        File.WriteAllText(temp, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
        File.Move(temp, path, true);
    }

    private static string ResolvePath()
    {
        string local = Path.Combine(AppContext.BaseDirectory, "data");
        try
        {
            Directory.CreateDirectory(local);
            using (File.Create(Path.Combine(local, ".write-test"), 1, FileOptions.DeleteOnClose)) { }
            return local;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return Directory.CreateDirectory(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "LensLink")).FullName;
        }
    }

    internal static string Protect(byte[] bytes) => Convert.ToBase64String(Transform(bytes, true));
    internal static byte[] Unprotect(string token) => Transform(Convert.FromBase64String(token), false);

    [StructLayout(LayoutKind.Sequential)]
    private struct Blob { internal int Length; internal IntPtr Data; }

    [DllImport("crypt32.dll", SetLastError = true)]
    private static extern bool CryptProtectData(ref Blob input, IntPtr description, IntPtr entropy,
        IntPtr reserved, IntPtr prompt, uint flags, out Blob output);

    [DllImport("crypt32.dll", SetLastError = true)]
    private static extern bool CryptUnprotectData(ref Blob input, IntPtr description, IntPtr entropy,
        IntPtr reserved, IntPtr prompt, uint flags, out Blob output);

    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr pointer);

    private static byte[] Transform(byte[] bytes, bool protect)
    {
        var handle = GCHandle.Alloc(bytes, GCHandleType.Pinned);
        try
        {
            var input = new Blob { Length = bytes.Length, Data = handle.AddrOfPinnedObject() };
            Blob output;
            bool ok = protect ? CryptProtectData(ref input, 0, 0, 0, 0, 1, out output) :
                CryptUnprotectData(ref input, 0, 0, 0, 0, 1, out output);
            if (!ok) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
            try
            {
                byte[] result = new byte[output.Length];
                Marshal.Copy(output.Data, result, 0, result.Length);
                return result;
            }
            finally { LocalFree(output.Data); }
        }
        finally { handle.Free(); }
    }
}
