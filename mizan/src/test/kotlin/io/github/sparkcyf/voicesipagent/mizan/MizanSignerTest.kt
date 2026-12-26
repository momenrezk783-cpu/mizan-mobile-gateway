package io.github.sparkcyf.voicesipagent.mizan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MizanSignerTest {

    private val secret = "device-secret-for-tests"

    @Test
    fun `body hash is plain lowercase hex sha-256`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            MizanSigner.bodyHash(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            MizanSigner.bodyHash("abc".toByteArray()),
        )
    }

    @Test
    fun `signature is url-safe base64 without padding`() {
        val signature = MizanSigner.sign(secret, "post", "/api/voice/ticket", 1_700_000_000, "nonce", "{}".toByteArray())
        assertTrue(signature, signature.matches(Regex("[A-Za-z0-9_-]+")))
    }

    @Test
    fun `the method is uppercased into the signed message`() {
        val lower = MizanSigner.sign(secret, "post", "/p", 1, "n", ByteArray(0))
        val upper = MizanSigner.sign(secret, "POST", "/p", 1, "n", ByteArray(0))
        assertEquals(lower, upper)
    }

    @Test
    fun `every signed field changes the signature`() {
        val base = MizanSigner.sign(secret, "POST", "/p", 1, "n", "body".toByteArray())
        assertNotEquals(base, MizanSigner.sign("other", "POST", "/p", 1, "n", "body".toByteArray()))
        assertNotEquals(base, MizanSigner.sign(secret, "POST", "/q", 1, "n", "body".toByteArray()))
        assertNotEquals(base, MizanSigner.sign(secret, "POST", "/p", 2, "n", "body".toByteArray()))
        assertNotEquals(base, MizanSigner.sign(secret, "POST", "/p", 1, "m", "body".toByteArray()))
        assertNotEquals(base, MizanSigner.sign(secret, "POST", "/p", 1, "n", "other".toByteArray()))
    }

    @Test
    fun `nonces are unique and url-safe`() {
        val nonces = List(100) { MizanSigner.newNonce() }
        assertEquals(100, nonces.toSet().size)
        assertTrue(nonces.all { it.matches(Regex("[A-Za-z0-9_-]+")) })
    }
}
