package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class ReleaseVerifierTest {
    private val cert = "a".repeat(64)
    private fun manifest() = ReleaseManifest(1, "stable", "geliya23/pi-pocket", "0.2.0", 2, 1, "0.1.0", "1.8.0", 26, "2026-01-01T00:00:00Z", cert, listOf(ReleaseAsset("android-apk", "android", "pi-pocket-0.2.0.apk", ReleaseVerifier.artifactUrl("0.2.0", "pi-pocket-0.2.0.apk"), 42, "b".repeat(64))))
    private fun validate(m: ReleaseManifest = manifest(), code: Long = 1, sdk: Int = 35, certificate: String = cert) = ReleaseVerifier.validate(m, code, sdk, certificate, "0.1.0", "1.8.0")
    private fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) {} }
    @Test fun comparesStableSemverNumerically() {
        assertTrue(Versions.compare("1.10.0", "1.9.9") > 0)
        assertEquals(0, Versions.compare("0.1.0", "0.1.0"))
        assertTrue(Versions.compare("2.0.0", "10.0.0") < 0)
        listOf("v1.0.0", "1.0", "01.0.0", "1.0.0-rc1", "1.0.0+build", "foo").forEach { rejects { Versions.compare(it, "0.1.0") } }
    }
    @Test fun validatesExpectedArtifact() { assertEquals("pi-pocket-0.2.0.apk", validate().name) }
    @Test fun rejectsDowngradeAndSameCode() { rejects { validate(code = 2) }; rejects { validate(code = 9) }; rejects { validate(manifest().copy(versionCode = 0)) } }
    @Test fun checksScopeCompatibilityAndCertificate() {
        rejects { validate(manifest().copy(repository = "attacker/pi-pocket")) }
        rejects { validate(manifest().copy(channel = "beta")) }
        rejects { validate(manifest().copy(protocolVersion = 2)) }
        rejects { validate(manifest().copy(schemaVersion = 2)) }
        rejects { validate(manifest().copy(minAndroidSdk = 36)) }
        rejects { validate(manifest().copy(minServerVersion = "1.0.0")) }
        rejects { validate(manifest().copy(minPiVersion = "2.0.0")) }
        rejects { validate(certificate = "c".repeat(64)) }
        rejects { ReleaseVerifier.validate(manifest(), 1, 35, cert, "", "") }
    }
    @Test fun rejectsUnsafeArtifactMetadata() {
        val original = manifest(); val a = original.assets.single()
        listOf(a.copy(url = "https://evil.example/apk"), a.copy(url = a.url.replace("https:", "http:")), a.copy(name = "../bad.apk"), a.copy(size = 0), a.copy(size = 300L * 1024 * 1024), a.copy(sha256 = "xyz")).forEach { rejects { validate(original.copy(assets = listOf(it))) } }
    }
    @Test fun restrictsRedirectHostsAndTransport() {
        assertTrue(ReleaseVerifier.allowedRedirect("https://release-assets.githubusercontent.com/path?signature=x"))
        listOf("http://github.com/foo", "https://github.com.evil.example/foo", "https://evil.example/", "https://user:pw@github.com/foo", "https://github.com:444/foo", "file:///tmp/a.apk").forEach { assertFalse(it, ReleaseVerifier.allowedRedirect(it)) }
    }
    @Test fun checksArchiveAgainstInstalledIdentityNotOnlyManifest() {
        val m = manifest()
        fun archive(pkg: String = ReleaseVerifier.PACKAGE, code: Long = 2, name: String = "0.2.0", sdk: Int = 26, certificates: Set<String> = setOf(cert), installed: Set<String> = setOf(cert)) = ReleaseVerifier.verifyArchive(pkg, code, name, sdk, 1, 35, certificates, installed, m)
        archive()
        rejects { archive(pkg = "evil.package") }; rejects { archive(code = 1) }; rejects { archive(code = 3) }; rejects { archive(name = "9.9.9") }; rejects { archive(sdk = 40) }
        rejects { archive(certificates = setOf("c".repeat(64))) }
        rejects { archive(installed = setOf("c".repeat(64))) }
        rejects { archive(certificates = emptySet()) }
        rejects { archive(certificates = setOf(cert, "c".repeat(64))) }
    }
    @Test fun authenticatesExactManifestBytes() {
        // Ephemeral test fixture only, never used as an application trust anchor.
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(pair.public.encoded) + "\n-----END PUBLIC KEY-----"
        val bytes = "{\"version\":\"0.2.0\"}".toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(bytes); sign() }
        assertTrue(ReleaseVerifier.signature(bytes, sig, pem))
        assertFalse(ReleaseVerifier.signature(bytes + 32.toByte(), sig, pem))
        assertFalse(ReleaseVerifier.signature(bytes, byteArrayOf(1, 2, 3), pem))
        assertFalse(ReleaseVerifier.signature(bytes, sig, "invalid pem"))
    }
    @Test fun hashesKnownBytes() { assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", ReleaseVerifier.sha256(byteArrayOf())) }
}
