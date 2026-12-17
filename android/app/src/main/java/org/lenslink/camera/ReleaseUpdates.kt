package org.lenslink.camera

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, ReleaseVersion::major, ReleaseVersion::minor, ReleaseVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        fun parse(value: String): ReleaseVersion? {
            val parts = value.split('.')
            if (parts.size != 3) return null
            val numbers = parts.map { it.toIntOrNull()?.takeIf { number -> number >= 0 } ?: return null }
            return ReleaseVersion(numbers[0], numbers[1], numbers[2]).takeIf { it.toString() == value }
        }
    }
}

internal object ReleaseUpdates {
    private const val repository = "parranoic/LensLink"
    const val releasesPage = "https://github.com/$repository/releases/latest"

    data class Release(val version: ReleaseVersion, val apk: String?)

    fun check(): Release {
        val connection = URL("https://api.github.com/repos/$repository/releases/latest")
            .openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 7000
            connection.readTimeout = 7000
            connection.setRequestProperty("User-Agent", "LensLink")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("GitHub release unavailable")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    internal fun parse(json: String): Release {
        val release = JSONObject(json)
        val tag = release.optString("tag_name")
        val version = tag.takeIf { it.startsWith('v') }?.drop(1)?.let { ReleaseVersion.parse(it) }
            ?: throw IOException("Invalid LensLink release version")
        val assets = release.optJSONArray("assets")
        val hasApk = assets != null && (0 until assets.length()).any { index ->
            val asset = assets.optJSONObject(index)
            asset != null && asset.optString("name") == "LensLink.apk" && asset.optString("state") == "uploaded"
        }
        return Release(version, if (hasApk) "https://github.com/$repository/releases/download/$tag/LensLink.apk" else null)
    }
}
