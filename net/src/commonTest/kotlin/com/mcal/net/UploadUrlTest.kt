package com.mcal.net

import kotlin.test.*

class UploadUrlTest {
    @Test fun resolvesRelativeUploadLocationsWithoutChangingOrigins() {
        val base = UploadUrl.parse("https://Example.com:443/a/b/create?token=one")
        for ((location, expected) in listOf(
            "../file?token=two" to "https://Example.com:443/a/file?token=two",
            "./folder/../file" to "https://Example.com:443/a/b/file",
            "/file" to "https://Example.com:443/file",
            "?token=two" to "https://Example.com:443/a/b/create?token=two",
            "//example.COM/file" to "https://example.COM/file",
            "https://example.com/a/%2e%2e/file" to "https://example.com/file",
            "../../../../file" to "https://Example.com:443/file",
        )) assertEquals(expected, base.resolve(location).toString())
        assertEquals("http://[::1]:80/file", UploadUrl.parse("http://[::1]/a").resolve("http://[::1]:80/file").toString())
    }
    @Test fun rejectsRedirectsCredentialsAndAmbiguousAuthorities() {
        val base = UploadUrl.parse("https://example.com/create")
        for (location in listOf("http://example.com/file", "https://other.example/file", "//example.com:444/file", "https://user@example.com/file", "https://example.com\\@other.example/file", "https://%65xample.com/file", "https://example.com:/file", "javascript:alert(1)", "file#fragment", "file\r\nAuthorization:secret")) {
            assertFailsWith<IllegalArgumentException>(location) { base.resolve(location) }
        }
    }
}
