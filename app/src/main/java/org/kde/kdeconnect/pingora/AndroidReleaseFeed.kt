/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.content.Context
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

private const val REPOSITORY = "wrestle-R/Pingly"
private const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"
private val stableTag = Regex("v[0-9]{1,4}\\.[0-9]{1,3}\\.[0-9]{1,3}")

/** Uses public stable releases. The GitHub response selects a tag; signed metadata controls the offer. */
internal class AndroidReleaseFeed(private val read: (String, Int) -> ByteArray = ::readReleaseAsset) {
    fun check(packageName: String, installedVersion: Long, publicKey: String): SignedUpdate.Release? {
        val latest = JSONObject(read(LATEST, 512 * 1024).toString(Charsets.UTF_8))
        val tag = latest.getString("tag_name")
        require(stableTag.matches(tag) && !latest.getBoolean("draft") && !latest.getBoolean("prerelease"))
        val release = SignedUpdate.verifyRelease(
            read(assetUrl(tag, "pingora-update.json"), 65536),
            read(assetUrl(tag, "pingora-update.sig"), 256),
            publicKey,
            packageName,
        )
        require(tag == "v${release.version}")
        return release.takeIf { it.code > installedVersion }
    }

    fun download(context: Context, release: SignedUpdate.Release): SignedUpdate.Staged =
        openReleaseAsset(assetUrl("v${release.version}", release.name)) { stream ->
            SignedUpdate.stageApk(context, release, stream)
        }

    private fun assetUrl(tag: String, name: String): String =
        "https://github.com/$REPOSITORY/releases/download/$tag/$name"
}

private fun readReleaseAsset(url: String, limit: Int): ByteArray = openReleaseAsset(url) { input ->
    SignedUpdate.readLimited(input, limit)
}

private fun <T> openReleaseAsset(address: String, read: (InputStream) -> T): T {
    var url = URL(address)
    repeat(5) {
        require(url.protocol == "https" && url.userInfo == null && url.port in setOf(-1, 443))
        require(url.host in setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"))
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", "Pingly-Android")
            val status = connection.responseCode
            if (status in setOf(301, 302, 303, 307, 308)) {
                url = URL(url, requireNotNull(connection.getHeaderField("Location")))
            } else {
                check(status == HttpURLConnection.HTTP_OK) { "Release download failed" }
                return connection.inputStream.use(read)
            }
        } finally {
            connection.disconnect()
        }
    }
    error("Too many release redirects")
}
