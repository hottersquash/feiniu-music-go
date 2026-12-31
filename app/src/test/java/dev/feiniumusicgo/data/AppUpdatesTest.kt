package dev.feiniumusicgo.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class AppUpdatesTest {
    private val current = AppVersion(101L, "0.1.1")
    private val apk = "test apk".toByteArray()
    private val digest = apk.sha256Hex()
    private val json = """
        {"enabled":true,"blockedVersions":[],"lastSuccessAt":1000,"expiresAt":87400,
         "versionName":"0.1.2","versionCode":102,"minSdk":28,"fileSize":${apk.size},
         "fileName":"FeiniuMusicGo-0.1.2.apk","sha256":"$digest",
         "downloadUrl":"https://updates.example.org/apk/FeiniuMusicGo-0.1.2.apk",
         "changelog":["支持检查更新"],"releaseDate":"2026-12-30"}
    """.trimIndent()

    private fun parse(text: String = json, installed: AppVersion = current) =
        parseUpdate(text, installed, 34, 2000L)

    @Test fun disabledAndUnconfiguredNeverCallServer() {
        assertEquals(UpdateStatus.DISABLED, checkForUpdate(false) { error("request") }.status)
        assertEquals(UpdateStatus.NOT_CONFIGURED, checkForUpdate(true, null).status)
        assertEquals(UpdateStatus.AVAILABLE, checkForUpdate(true) { parse() }.status)
    }

    @Test fun numericComparisonNeverDowngrades() {
        assertEquals(AppVersion(102, "0.1.2"), parse().release!!.version)
        assertEquals(UpdateStatus.CURRENT, parse(installed = AppVersion(102, "0.1.2")).status)
        assertEquals(UpdateStatus.CURRENT, parse(installed = AppVersion(10000, "1.0.0")).status)
        assertEquals(UpdateStatus.INCOMPATIBLE, parseUpdate(json, current, 27, 2000).status)
    }

    @Test fun emptyPausedExpiredAndWithdrawnAreDistinct() {
        val empty = """{"enabled":true,"blockedVersions":[],"lastSuccessAt":1000,"expiresAt":87400,"versionCode":null}"""
        assertEquals(UpdateStatus.EMPTY, parse(empty).status)
        assertEquals(UpdateStatus.PAUSED, parse(empty.replace("true", "false")).status)
        assertEquals(UpdateStatus.EXPIRED, parseUpdate(json, current, 34, 87400L).status)
        assertEquals(UpdateStatus.REVOKED, parse(empty.replace("[]", "[101]")).status)
        val repair = parse(json.replace("[]", "[101]"))
        assertEquals(true, repair.revoked)
        assertEquals(UpdateStatus.AVAILABLE, repair.status)
        assertEquals(UpdateStatus.REVOKED, parse(json.replace("[]", "[103]"), AppVersion(103, "0.1.3")).status)
    }

    @Test fun badMetadataCannotBeOffered() {
        listOf(
            "no json", json + "{}", json.replace("[]", "[102]"),
            json.replace("https:", "http:"), json.replace("https://", "https://user@"),
            json.replace("87400", "87401"), json.replace(digest, "bad"),
            json.replace("102", "101"), json.replace("102", "\"102\""), json.replace("0.1.2", "0.1.100"),
            json.replace("2026-12-30", "2026-13-31"), json.replace("true", "\"true\""),
        ).forEach { value -> assertThrows(Exception::class.java) { parse(value) } }
    }

    @Test fun sizeHashAndProgressAreCheckedOnActualBytes() {
        val release = parse().release!!
        var progress = 0
        fun copy(content: ByteArray) = copyVerified(content.inputStream(), ByteArrayOutputStream(), release) {
            progress = it
        }
        copy(apk)
        assertEquals(100, progress)
        for (content in listOf(apk + 1.toByte(), apk.copyOf(2), ByteArray(apk.size))) {
            assertThrows(InvalidUpdatePackage::class.java) { copy(content) }
        }
    }

    @Test fun wrongPackageVersionSdkOrCertificateCannotBeInstalled() {
        val release = parse().release!!
        fun verify(pkg: String = "app", version: AppVersion = release.version, sdk: Int = 28, cert: String? = "cert") =
            verifyIdentity(release, "app", "cert", pkg, version, sdk, cert)

        verify()
        assertThrows(InvalidUpdatePackage::class.java) { verify(pkg = "other") }
        assertThrows(InvalidUpdatePackage::class.java) { verify(version = current) }
        assertThrows(InvalidUpdatePackage::class.java) { verify(sdk = 29) }
        assertThrows(InvalidUpdatePackage::class.java) { verify(cert = null) }
        assertThrows(InvalidUpdatePackage::class.java) { verify(cert = "wrong") }
    }
}
