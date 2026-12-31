import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseVersion = "0.1.1"
require(releaseVersion.matches(Regex("""(0|[1-9]\d{0,5})(\.(0|[1-9]\d?)){2}""")))
val (major, minor, patch) = releaseVersion.split('.').map { it.toLong() }
val releaseCode = major * 10_000 + minor * 100 + patch
require(releaseCode in 1..2_100_000_000L)

val updateOrigin = providers.gradleProperty("updateOrigin")
    .orElse(providers.environmentVariable("UPDATE_ORIGIN")).orElse("https://fn-music.787877.xyz").get().removeSuffix("/")
if (updateOrigin.isNotEmpty()) {
    val uri = URI(updateOrigin)
    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
        uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null &&
        uri.port != 0 && uri.port <= 65535) { "updateOrigin must be a bare HTTPS origin" }
}
val updateUrl = if (updateOrigin.isEmpty()) "" else "$updateOrigin/updates/feiniu-music-go/latest.json"
// Public SHA-256 of the 0.1.0 signing certificate. Forks can explicitly set their own.
val updateCert = providers.gradleProperty("updateCertSha256")
    .orElse("81df4bd01d589d3ca5c1dfdfbe5a7cc4a0e65568fc1166b81d847459f16af42b").get().lowercase()
require(updateCert.matches(Regex("[0-9a-f]{64}")))

// Public CI builds unsigned. Only opt in on a trusted offline development machine.
val signLocally = providers.gradleProperty("signLocally").orNull == "true"

android {
    namespace = "dev.feiniumusicgo"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.feiniumusicgo"
        minSdk = 28
        targetSdk = 35
        versionCode = releaseCode.toInt()
        versionName = releaseVersion
        buildConfigField("String", "UPDATE_URL", "\"$updateUrl\"")
        buildConfigField("String", "UPDATE_CERT_SHA256", "\"$updateCert\"")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    if (signLocally) {
        val keys = Properties().apply {
            rootProject.file("keystore.properties").inputStream().use { load(it) }
        }
        val local = signingConfigs.create("localRelease") {
            storeFile = rootProject.file(keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
        }
        buildTypes.getByName("release").signingConfig = local
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.guava:guava:33.3.1-android")
}
