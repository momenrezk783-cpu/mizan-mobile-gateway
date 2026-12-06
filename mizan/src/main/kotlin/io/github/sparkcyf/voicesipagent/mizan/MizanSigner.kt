package io.github.sparkcyf.voicesipagent.mizan

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Wire-identical to the Worker verifier:
 * mizan-device-v1\nMETHOD\nPATH\nTIMESTAMP\nNONCE\nSHA256(body)
 */
object MizanSigner {
    private val random = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    fun newNonce(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    fun bodyHash(body: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

    fun sign(secret: String, method: String, path: String, timestampSeconds: Long, nonce: String, body: ByteArray): String {
        val message = "mizan-device-v1\n${method.uppercase()}\n$path\n$timestampSeconds\n$nonce\n${bodyHash(body)}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return urlEncoder.encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }
}
