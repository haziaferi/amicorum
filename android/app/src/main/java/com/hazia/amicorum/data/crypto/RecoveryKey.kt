package com.hazia.amicorum.data.crypto

/**
 * The printable recovery key: 160 random bits as 32 Crockford Base32 characters in eight groups
 * of four ("7K3M-…"). Crockford's alphabet leaves out I, L, O and U, so reading it back
 * forgives the usual mix-ups: I and L read as 1, O as 0, any case, spaces or dashes anywhere.
 */
object RecoveryKey {
    const val BYTES = 20
    private const val CHARS = BYTES * 8 / 5
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    fun generate(): ByteArray = Aead.randomBytes(BYTES)

    fun format(key: ByteArray): String {
        require(key.size == BYTES)
        val sb = StringBuilder(CHARS)
        var buffer = 0
        var bits = 0
        for (b in key) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(ALPHABET[(buffer shr bits) and 31])
            }
        }
        return sb.chunked(4).joinToString("-")
    }

    /** The key's bytes, or null when the text cannot be one (wrong length or a foreign character). */
    fun parse(text: String): ByteArray? {
        val clean = text.uppercase().filterNot { it == '-' || it.isWhitespace() }
            .map { when (it) { 'I', 'L' -> '1'; 'O' -> '0'; else -> it } }
        if (clean.size != CHARS) return null
        val out = ByteArray(BYTES)
        var buffer = 0
        var bits = 0
        var i = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[i++] = (buffer shr bits).toByte()
            }
        }
        return out
    }
}
