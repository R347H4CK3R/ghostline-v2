package dev.dell.rsv

import org.junit.Test
import org.junit.Assert.*

class ConnectionPolicyTest {
    @Test fun privateDirectEndpointsOnly() {
        listOf("http://100.64.0.1:8000", "http://100.127.255.255:8000/", "http://127.0.0.1:8000").forEach { assertTrue(it, ConnectionPolicy.validBase(it)) }
        listOf("http://100.63.1.2:8000", "http://100.128.0.1:8000", "http://192.168.1.2:8000", "http://example.com:8000", "http://100.64.1.1", "http://user@100.64.1.1:8000", "http://100.64.1.1:8000/path", "http://100.64.1.1:8000?x=1", "http://100.64.1.1:0").forEach { assertFalse(it, ConnectionPolicy.validBase(it)) }
    }
    @Test fun tokenAndVideo() {
        assertTrue(ConnectionPolicy.validToken("test-token_1"))
        listOf("", " ", "a b", "a\nb", "x\u0000").forEach { assertFalse(ConnectionPolicy.validToken(it)) }
        assertTrue(ConnectionPolicy.validVideo("https://youtu.be/abcdefghijk"))
        assertTrue(ConnectionPolicy.validVideo("https://www.youtube.com/watch?v=abcdefghijk"))
        assertFalse(ConnectionPolicy.validVideo("https://youtube.com/shorts/abcdefghijk/extra"))
        assertFalse(ConnectionPolicy.validVideo("https://user@youtube.com/watch?v=abcdefghijk"))
        assertFalse(ConnectionPolicy.validVideo("https://youtube.com:443/watch?v=abcdefghijk"))
    }
}
