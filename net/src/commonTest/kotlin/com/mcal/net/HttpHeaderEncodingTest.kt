package com.mcal.net

import kotlin.test.*

class HttpHeaderEncodingTest {
    @Test fun explicitUtf8AndLegacyBytesRemainDistinct() {
        val text = "café-你好-😀"
        val headers = HttpHeaders().plusUtf8("X-Test", text).plus("X-Test", "\u00e9")
        assertContentEquals(text.encodeToByteArray(), headerValueBytes(headers.getAll("x-test")[0]))
        assertEquals(text, headers.getUtf8("x-test"))
        assertContentEquals(byteArrayOf(-23), headerValueBytes(headers.getAll("x-test")[1]))
        assertFailsWith<HttpHeaderEncodingException> { headers.getAllUtf8("x-test") }
        assertEquals("\u00e9", headerValueFromBytes(byteArrayOf(-23)))
        assertEquals(null, headers.getUtf8("absent"))
    }
    @Test fun invalidInputAndMalformedUtf8AreNeverReplaced() {
        assertFailsWith<IllegalArgumentException> { utf8HeaderValue("safe\r\nInjected: yes") }
        assertFailsWith<IllegalArgumentException> { utf8HeaderValue("\u0085") }
        assertFailsWith<HttpHeaderEncodingException> { utf8HeaderValue("\uD800") }
        assertFailsWith<HttpHeaderEncodingException> { decodeUtf8HeaderValue("\u00c3(") }
        assertFailsWith<IllegalArgumentException> { headerValueFromBytes(byteArrayOf(13, 10)) }
        assertFailsWith<IllegalArgumentException> { HttpHeaders().plusUtf8("X-Test", "界".repeat(21846)) }
    }
    @Test fun filenameUsesRfc8187Utf8PercentEncoding() {
        assertEquals("filename*=UTF-8''%E6%96%87%E4%BB%B6%20%27%2F.txt", rfc8187FilenameParameter("文件 '/.txt"))
        assertEquals("filename*=UTF-8''safe-name.txt", rfc8187FilenameParameter("safe-name.txt"))
        assertFailsWith<IllegalArgumentException> { rfc8187FilenameParameter("x\nInjected") }
    }
}
