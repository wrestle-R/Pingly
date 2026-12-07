/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.Application
import java.util.Base64
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [23])
class AndroidReleaseFeedTest {
    private val packageName = "io.github.wrestle_r.pingora"
    private val testKey = Ed25519PrivateKeyParameters(ByteArray(32) { 7 }, 0)
    private val publicKey = testKey.generatePublicKey().encoded.joinToString("") { "%02x".format(it) }
    private val signedManifest = """
        {"schema":1,"version":"0.1.18","version_code":1018,"targets":{"android":{
          "name":"pingly-0.1.18.apk","package_name":"$packageName","size":42,
          "sha256":"${"1".repeat(64)}","signing_cert_sha256":"${"2".repeat(64)}"
        }}}
    """.trimIndent()

    @Test fun offersOnlyNewerSignedReleases() {
        val feed = feed()
        val offer = requireNotNull(feed.check(packageName, 1017, publicKey))
        assertEquals("0.1.18", offer.version)
        assertEquals("pingly-0.1.18.apk", offer.name)
        assertNull(feed.check(packageName, 1018, publicKey))
        assertNull(feed.check(packageName, 1019, publicKey))
    }

    @Test fun rejectsTamperedMetadataAndAReleaseForAnotherPackage() {
        val tampered = feed(publishedManifest = signedManifest.replace("1018", "1019"))
        assertThrows(IllegalArgumentException::class.java) { tampered.check(packageName, 1017, publicKey) }
        assertThrows(IllegalArgumentException::class.java) { feed().check("other.pingly", 1017, publicKey) }
    }

    @Test fun rejectsAMismatchedTagAndPrereleases() {
        assertThrows(IllegalArgumentException::class.java) { feed(tag = "v0.1.19").check(packageName, 1017, publicKey) }
        assertThrows(IllegalArgumentException::class.java) { feed(prerelease = true).check(packageName, 1017, publicKey) }
    }

    private fun feed(
        tag: String = "v0.1.18",
        prerelease: Boolean = false,
        publishedManifest: String = signedManifest,
    ): AndroidReleaseFeed {
        val metadata = signedManifest.toByteArray()
        val signer = Ed25519Signer().apply {
            init(true, testKey)
            update(metadata, 0, metadata.size)
        }
        val signature = Base64.getEncoder().encode(signer.generateSignature())
        return AndroidReleaseFeed { url, _ ->
            when {
                url.endsWith("/releases/latest") ->
                    """{"tag_name":"$tag","draft":false,"prerelease":$prerelease}""".toByteArray()
                url.endsWith("/$tag/pingora-update.json") -> publishedManifest.toByteArray()
                url.endsWith("/$tag/pingora-update.sig") -> signature
                else -> error("Unexpected release asset request")
            }
        }
    }
}
