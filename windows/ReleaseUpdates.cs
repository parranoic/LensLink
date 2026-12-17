using System;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Threading;
using System.Threading.Tasks;

namespace LensLink;

internal sealed record ReleaseUpdate(Version Version, Uri? WindowsZip, Uri? AndroidApk);

internal static class ReleaseUpdates
{
    private const string Repository = "parranoic/LensLink";
    internal static readonly Uri ReleasesPage = new($"https://github.com/{Repository}/releases/latest");
    private static readonly Uri LatestRelease = new($"https://api.github.com/repos/{Repository}/releases/latest");
    private static readonly HttpClient Client = new(new HttpClientHandler { AllowAutoRedirect = false })
    {
        Timeout = TimeSpan.FromSeconds(10),
        MaxResponseContentBufferSize = 1024 * 1024
    };

    internal static async Task<ReleaseUpdate> CheckAsync(CancellationToken cancellation)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, LatestRelease);
        request.Headers.UserAgent.ParseAdd("LensLink");
        request.Headers.Accept.ParseAdd("application/vnd.github+json");
        using var response = await Client.SendAsync(request, cancellation).ConfigureAwait(false);
        response.EnsureSuccessStatusCode();
        return Parse(await response.Content.ReadAsStringAsync(cancellation).ConfigureAwait(false));
    }

    internal static ReleaseUpdate Parse(string json)
    {
        var release = JsonSerializer.Deserialize<ReleaseResponse>(json);
        var tag = release?.Tag;
        if (tag is null || !tag.StartsWith('v') || !Version.TryParse(tag[1..], out var version) ||
            version.Build < 0 || version.Revision >= 0 || tag != $"v{version}")
            throw new InvalidDataException("GitHub did not return a LensLink release version.");

        Uri? Asset(string file) => release!.Assets?.Any(asset => asset is { State: "uploaded" } && asset.Name == file) == true
            ? new Uri($"https://github.com/{Repository}/releases/download/{tag}/{file}")
            : null;

        return new ReleaseUpdate(version, Asset("LensLink-Windows-x64.zip"), Asset("LensLink.apk"));
    }

    private sealed record ReleaseResponse(
        [property: JsonPropertyName("tag_name")] string? Tag,
        [property: JsonPropertyName("assets")] AssetResponse[]? Assets);

    private sealed record AssetResponse(
        [property: JsonPropertyName("name")] string? Name,
        [property: JsonPropertyName("state")] string? State);
}
