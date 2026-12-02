package com.audipp.server

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class SyncCursorExpired : RuntimeException()

internal data class SyncCursor(
    val owner: UUID,
    val after: Long,
    val upper: Long?,
    val full: Boolean,
    val expiresAt: Long,
)

internal class SyncCursorCodec(private val now: () -> Instant = Instant::now) {
    private val random = SecureRandom()
    private val key = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun expiration(): Long = now().plus(Duration.ofHours(24)).epochSecond

    fun encode(cursor: SyncCursor): String {
        val bytes = ByteBuffer.allocate(CURSOR_BYTES)
            .putLong(cursor.owner.mostSignificantBits)
            .putLong(cursor.owner.leastSignificantBits)
            .putLong(cursor.after)
            .putLong(cursor.upper ?: -1L)
            .putLong(cursor.expiresAt)
            .put(if (cursor.full) 1.toByte() else 0.toByte())
            .array()
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        return encoder.encodeToString(nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(bytes))
    }

    fun decode(token: String): SyncCursor {
        require(token.length == TOKEN_CHARS)
        val bytes = decoder.decode(token)
        require(encoder.encodeToString(bytes) == token)
        val nonce = bytes.copyOf(NONCE_BYTES)
        val clear = try {
            cipher(Cipher.DECRYPT_MODE, nonce).doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES)
        } catch (_: AEADBadTagException) {
            throw SyncCursorExpired()
        }
        val data = ByteBuffer.wrap(clear)
        val owner = UUID(data.long, data.long)
        val after = data.long
        val upper = data.long.takeUnless { it == -1L }
        val expiresAt = data.long
        return SyncCursor(owner, after, upper, data.get() == 1.toByte(), expiresAt)
    }

    fun checkExpiration(cursor: SyncCursor) {
        if (now().epochSecond >= cursor.expiresAt) throw SyncCursorExpired()
    }

    private fun cipher(mode: Int, nonce: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
    }

    private companion object {
        const val NONCE_BYTES = 12
        const val CURSOR_BYTES = 5 * Long.SIZE_BYTES + 1
        // Unpadded base64url length of the nonce, cursor and 128-bit tag.
        const val TOKEN_CHARS = ((NONCE_BYTES + CURSOR_BYTES + 16) * 8 + 5) / 6
    }
}
