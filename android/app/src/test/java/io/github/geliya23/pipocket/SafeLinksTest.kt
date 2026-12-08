package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class SafeLinksTest {
    @Test fun acceptsOnlyAbsoluteHttpAndHttpsWithCanonicalTargetHost() {
        assertEquals("example.com", SafeLinks.parse("https://EXAMPLE.com/path?q=a#b")?.hostname)
        assertEquals("http://example.com/", SafeLinks.parse("http://example.com")?.url)
        assertEquals("xn--bcher-kva.example", SafeLinks.parse("https://bücher.example/")?.hostname)
        assertNotNull(SafeLinks.parse("https://[::1]/"))
    }
    @Test fun refusesUnsafeAmbiguousOrCredentialedTargets() {
        val invalid = listOf("/relative", "//example.com", "javascript:alert(1)", "intent://example.com", "data:image/png,xyz",
            "https://user@example.com", "https://user:secret@example.com", "https://@example.com", "https://example.com\\@evil.test",
            "https://example.com\n", "https://example.com/a b", "https://example.com/%0a", "https://example.com/%7F", "https://example.com/%5c",
            "https://example.com/%zz", "https://%65xample.com/", "https:///example.com", "https://", " https://example.com",
            "https://example.com/\u202eevil")
        invalid.forEach { assertNull("Must refuse $it", SafeLinks.parse(it)) }
    }
}
