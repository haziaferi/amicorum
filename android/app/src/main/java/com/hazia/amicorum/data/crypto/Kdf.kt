package com.hazia.amicorum.data.crypto

import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.nio.CharBuffer
import java.text.Normalizer

/**
 * How the passphrase key was derived; stored in the clear in the vault header, so a later build
 * can raise the cost for new vaults and still open old ones.
 */
@Serializable
data class KdfParams(
    val alg: String = ARGON2ID,
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
    /** Base64, 16 random bytes, new on every passphrase change. */
    val salt: String,
) {
    companion object {
        const val ARGON2ID = "argon2id"
    }
}

object Kdf {
    /**
     * RFC 9106's second recommended setting (64 MiB, 3 passes), one lane: Bouncy Castle runs
     * lanes one after another, so more lanes would cost time without adding strength here.
     * The passphrase is typed only on a new device or after a reset; daily unlock does not
     * run this.
     */
    const val DEFAULT_MEMORY_KIB = 64 * 1024
    const val DEFAULT_ITERATIONS = 3
    const val DEFAULT_PARALLELISM = 1
    private const val SALT_BYTES = 16

    /**
     * Settings a header may carry. The header is plain text in a shared folder, so a damaged or
     * hostile one could ask for gigabytes (an OutOfMemoryError on every unlock) or endless passes
     * (an unlock that never ends). Out of range reads as a header this build does not know.
     * 256 MiB is four times the default; tests use 256 KiB and 1 pass.
     */
    fun withinLimits(p: KdfParams): Boolean =
        p.alg == KdfParams.ARGON2ID && p.parallelism in 1..4 && p.iterations in 1..10 &&
            p.memoryKiB in (8 * p.parallelism)..(256 * 1024) && unb64(p.salt)?.size in 8..64

    fun newParams(
        memoryKiB: Int = DEFAULT_MEMORY_KIB,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM,
    ) = KdfParams(KdfParams.ARGON2ID, memoryKiB, iterations, parallelism, b64(Aead.randomBytes(SALT_BYTES)))

    /**
     * A 32-byte key from [passphrase]. The text is NFC-normalised first, so "é" typed as one
     * character on one keyboard and as e + accent on another gives the same key.
     */
    fun derive(passphrase: CharArray, params: KdfParams): ByteArray {
        require(params.alg == KdfParams.ARGON2ID) { "unknown key derivation \"${params.alg}\"" }
        val salt = requireNotNull(unb64(params.salt)) { "salt is not Base64" }
        val normalized = Normalizer.normalize(CharBuffer.wrap(passphrase), Normalizer.Form.NFC)
        val secret = normalized.toByteArray(Charsets.UTF_8)
        try {
            val gen = Argon2BytesGenerator()
            gen.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(params.memoryKiB)
                    .withIterations(params.iterations)
                    .withParallelism(params.parallelism)
                    .withSalt(salt)
                    .build(),
            )
            val out = ByteArray(Aead.KEY_BYTES)
            gen.generateBytes(secret, out)
            return out
        } finally {
            secret.fill(0)
        }
    }
}
