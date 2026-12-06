package org.kde.kdeconnect.pingora

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import org.kde.kdeconnect_tp.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Shared trust checks for public downloads and explicitly imported update bundles. */
object SignedUpdate {
    data class Staged(val file: File, val version: String, val code: Long, val digest: String)

    internal data class Release(
        val version: String,
        val code: Long,
        val name: String,
        val size: Long,
        val digest: String,
        val signer: String,
    )

    private val sha256Hex = Regex("[0-9a-fA-F]{64}")
    private val apkName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}\\.apk")

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun sha256() = MessageDigest.getInstance("SHA-256")
    private fun PackageInfo.code(): Long {
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    }

    internal fun installedVersion(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).code()

    internal fun publicKey(context: Context): String =
        context.resources.openRawResource(R.raw.pingora_update_key).bufferedReader().use { it.readText().trim() }

    internal fun readLimited(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= limit) { "Update metadata exceeded its limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    internal fun verifyRelease(
        metadata: ByteArray,
        signature: ByteArray,
        key: String,
        packageName: String,
    ): Release {
        require(key.matches(sha256Hex)) { "Invalid update trust anchor" }
        val raw = key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(raw, 0))
        verifier.update(metadata, 0, metadata.size)
        require(verifier.verifySignature(android.util.Base64.decode(signature, android.util.Base64.DEFAULT))) {
            "Update signature is invalid"
        }
        val manifest = JSONObject(metadata.toString(Charsets.UTF_8))
        require(manifest.getInt("schema") == 1) { "Unsupported update format" }
        val target = manifest.getJSONObject("targets").getJSONObject("android")
        require(target.getString("package_name") == packageName) { "This update is for another application" }
        return Release(
            version = manifest.getString("version"),
            code = manifest.getLong("version_code"),
            name = target.getString("name"),
            size = target.getLong("size"),
            digest = target.getString("sha256").lowercase(),
            signer = target.getString("signing_cert_sha256").lowercase(),
        ).also {
            require(it.name.matches(apkName)) { "Unsafe update filename" }
            require(it.size in 1..536870912) { "Invalid update size" }
            require(it.digest.matches(sha256Hex) && it.signer.matches(sha256Hex)) { "Invalid update hashes" }
        }
    }

    fun stage(context: Context, uri: Uri): Staged {
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Could not open update bundle")
            return ZipInputStream(input).use { zip ->
                fun nextEntry(name: String) {
                    val entry = zip.nextEntry ?: error("Update bundle is incomplete")
                    require(!entry.isDirectory && entry.name == name) { "Unexpected update bundle entry" }
                }

                nextEntry("pingora-update.json")
                val metadata = readLimited(zip, 65536)
                zip.closeEntry()
                nextEntry("pingora-update.sig")
                val signature = readLimited(zip, 256)
                zip.closeEntry()
                val release = verifyRelease(metadata, signature, publicKey(context), context.packageName)

                nextEntry(release.name)
                val staged = stageApk(context, release, zip)
                try {
                    zip.closeEntry()
                    require(zip.nextEntry == null) { "Unexpected extra bundle entry" }
                    staged
                } catch (exception: Exception) {
                    staged.file.delete()
                    throw exception
                }
            }
        } catch (exception: Exception) {
            throw IllegalArgumentException("Update verification failed. Check the bundle, version and signing identity.", exception)
        }
    }

    internal fun stageApk(context: Context, release: Release, input: InputStream): Staged {
        require(release.code > installedVersion(context)) { "No newer update in this release" }
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        directory.listFiles()?.filter { it.name.startsWith("verified-") && it.lastModified() < cutoff }
            ?.forEach { it.delete() }
        val file = File.createTempFile("verified-", ".apk", directory)
        try {
            val digest = sha256()
            val buffer = ByteArray(65536)
            var size = 0L
            file.outputStream().use { output ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= release.size) { "APK exceeds signed size" }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            require(size == release.size && digest.digest().hex() == release.digest) {
                "Update APK integrity verification failed"
            }
            verifyApkIdentity(context, file, release)
            return Staged(file, release.version, release.code, release.digest)
        } catch (exception: Exception) {
            file.delete()
            throw exception
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkIdentity(context: Context, file: File, release: Release) {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = context.packageManager.getPackageArchiveInfo(file.path, flags) ?: error("Invalid APK")
        require(archive.packageName == context.packageName && archive.code() == release.code) {
            "APK identity or version does not match signed metadata"
        }
        fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
        val newSigner = archive.signers()?.singleOrNull()
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        require(newSigner != null && sha256().digest(newSigner.toByteArray()).hex() == release.signer &&
            installed.signers()?.any { sha256().digest(it.toByteArray()).hex() == release.signer } == true) {
            "APK signing identity does not match this installation"
        }
    }

    internal fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    internal fun installPermissionIntent(context: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    internal fun verifiedInstallIntent(context: Context, staged: Staged): Intent {
        require(staged.code > installedVersion(context)) { "This version is already installed" }
        val digest = sha256()
        staged.file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        require(digest.digest().hex() == staged.digest) { "Staged update changed" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged.file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun install(context: Context, staged: Staged, approved: Boolean, busy: Boolean): Boolean {
        require(approved) { "Approve installation first" }
        require(!busy) { "Finish active calls or transfers first" }
        val intent = verifiedInstallIntent(context, staged)
        if (!canInstall(context)) {
            context.startActivity(installPermissionIntent(context))
            return false
        }
        context.startActivity(intent)
        return true
    }
}
