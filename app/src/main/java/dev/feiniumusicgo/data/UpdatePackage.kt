package dev.feiniumusicgo.data

import android.content.pm.PackageInfo
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal class InvalidUpdatePackage : Exception()

internal fun ByteArray.sha256Hex(): String =
    MessageDigest.getInstance("SHA-256").digest(this).hex()

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal fun PackageInfo.signerSha256() =
    signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()?.sha256Hex()

internal fun verifyIdentity(
    release: Release,
    expectedPackage: String,
    expectedSigner: String,
    packageName: String,
    version: AppVersion,
    minSdk: Int?,
    signer: String?,
) {
    if (expectedPackage != packageName || release.version != version ||
        minSdk != release.minSdk || signer != expectedSigner) throw InvalidUpdatePackage()
}

// Read a bounded amount even when the response omits Content-Length.
internal fun copyVerified(
    input: InputStream,
    output: OutputStream,
    release: Release,
    progress: (Int) -> Unit,
) {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count == -1) break
        total += count
        if (total > release.fileSize) throw InvalidUpdatePackage()
        hash.update(buffer, 0, count)
        output.write(buffer, 0, count)
        progress((total * 100 / release.fileSize).toInt())
    }
    if (total != release.fileSize || hash.digest().hex() != release.sha256) throw InvalidUpdatePackage()
}
