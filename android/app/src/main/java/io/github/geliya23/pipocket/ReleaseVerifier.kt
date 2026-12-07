package io.github.geliya23.pipocket

import kotlinx.serialization.Serializable
import java.net.URI
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@Serializable data class ReleaseAsset(val kind: String, val platform: String, val name: String, val url: String, val size: Long, val sha256: String)
@Serializable data class ReleaseManifest(
    val schemaVersion: Int, val channel: String, val repository: String, val version: String, val versionCode: Long,
    val protocolVersion: Int, val minServerVersion: String, val minPiVersion: String, val minAndroidSdk: Int,
    val publishedAt: String, val apkSigningCertSha256: String, val assets: List<ReleaseAsset>
)
object ReleaseVerifier {
    const val REPOSITORY = "geliya23/pi-pocket"
    const val PACKAGE = "io.github.geliya23.pipocket"
    private val hex = Regex("^[0-9a-f]{64}$")
    fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    fun signature(bytes: ByteArray, signature: ByteArray, pem: String): Boolean = try {
        val der = Base64.getMimeDecoder().decode(pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", ""))
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(bytes); verify(signature) }
    } catch (_: Exception) { false }
    fun artifactUrl(version: String, name: String) = "https://github.com/$REPOSITORY/releases/download/v$version/$name"
    fun allowedRedirect(url: String): Boolean = try {
        val u = URI(url)
        u.scheme == "https" && u.rawUserInfo == null && u.port in setOf(-1, 443) && u.host in setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")
    } catch (_: Exception) { false }
    fun validate(m: ReleaseManifest, installedCode: Long, sdk: Int, installedCert: String, server: String, pi: String): ReleaseAsset {
        require(m.schemaVersion == 1 && m.channel == "stable" && m.repository == REPOSITORY) { "Untrusted manifest scope" }
        Versions.compare(m.version, "0.0.0")
        require(m.versionCode > installedCode && m.versionCode <= Int.MAX_VALUE) { "Release is not newer" }
        require(m.protocolVersion == 1 && m.minAndroidSdk in 26..sdk) { "Incompatible protocol or Android SDK" }
        require(server.isNotBlank() && pi.isNotBlank()) { "Connect to server to verify server/Pi compatibility before updating" }
        require(Versions.compare(server, m.minServerVersion) >= 0 && Versions.compare(pi, m.minPiVersion) >= 0) { "Update requires a newer server or Pi" }
        require(hex.matches(m.apkSigningCertSha256) && m.apkSigningCertSha256 == installedCert) { "Release signing certificate differs from installed app" }
        val asset = m.assets.single { it.kind == "android-apk" && it.platform == "android" }
        require(asset.name == "pi-pocket-${m.version}.apk" && asset.url == artifactUrl(m.version, asset.name)) { "Unexpected APK path" }
        require(asset.size in 1..(200L * 1024 * 1024) && hex.matches(asset.sha256)) { "Invalid artifact size/hash" }
        return asset
    }
    fun verifyArchive(packageId: String?, archiveCode: Long, archiveName: String?, archiveMinSdk: Int, installedCode: Long, sdk: Int, certs: Set<String>, installedCerts: Set<String>, m: ReleaseManifest) {
        require(packageId == PACKAGE) { "APK package mismatch" }
        require(archiveCode == m.versionCode && archiveCode > installedCode && archiveName == m.version) { "APK version mismatch or downgrade" }
        require(archiveMinSdk <= sdk) { "APK requires a newer Android SDK" }
        require(certs.size == 1 && certs == installedCerts && certs.single() == m.apkSigningCertSha256) { "APK signing certificate mismatch" }
    }
}
