package com.hazia.amicorum.data.crypto

import java.text.Normalizer

/**
 * What a new passphrase must be (docs/setup-flow-2026-12-11.md, owner's yes 2026-12-11). Follows
 * NIST SP 800-63B-4 for a password that is the only factor: at least 15 characters, no rules about
 * kinds of characters, spaces and paste allowed, and a check of the whole passphrase against a
 * short list of guessable ones. The list is modest on purpose: Argon2id slows offline guessing,
 * and length does the rest.
 */
object PassphraseRules {
    const val MIN_LENGTH = 15

    sealed interface Problem {
        val message: String

        data class TooShort(val length: Int) : Problem {
            override val message get() = "Use at least $MIN_LENGTH characters — $length so far. A few words with spaces work well."
        }

        data object Guessable : Problem {
            override val message get() = "That one is among the first an attacker would try. Add a word or two of your own."
        }

        data object Mismatch : Problem {
            override val message get() = "The two entries don’t match."
        }
    }

    /** Length in characters as a person counts them: after NFC, in code points (an emoji is one). */
    fun length(passphrase: CharArray): Int {
        val s = Normalizer.normalize(String(passphrase), Normalizer.Form.NFC)
        return s.codePointCount(0, s.length)
    }

    /** The first problem with [passphrase], or null when it can be used. [repeat] null skips the match. */
    fun check(passphrase: CharArray, repeat: CharArray? = null): Problem? {
        val n = length(passphrase)
        if (n < MIN_LENGTH) return Problem.TooShort(n)
        if (guessable(passphrase)) return Problem.Guessable
        if (repeat != null && !passphrase.contentEquals(repeat)) return Problem.Mismatch
        return null
    }

    /**
     * The whole passphrase, lower-cased with spaces dropped, compared with the list; plus one
     * character repeated, and runs along the alphabet, digits or a keyboard row. Substrings are not
     * checked (NIST compares the entire secret).
     */
    internal fun guessable(passphrase: CharArray): Boolean {
        val s = Normalizer.normalize(String(passphrase), Normalizer.Form.NFC).lowercase().filterNot { it.isWhitespace() }
        if (s.isEmpty()) return true
        if (s in BLOCKED) return true
        if (s.all { it == s[0] }) return true
        if (SEQUENCES.any { seq -> isRunOf(s, seq) }) return true
        // The app's own names, repeated or followed by digits: "amicorumamicorum", "amicorum2026…".
        val bare = s.trimEnd { it.isDigit() || !it.isLetterOrDigit() }
        if (bare.isNotEmpty() && NAMES.any { name -> bare.chunked(name.length).all { it == name } }) return true
        return false
    }

    /** [s] lies wholly along [seq] (repeated if needed), forwards or backwards. */
    private fun isRunOf(s: String, seq: String): Boolean {
        val long = seq.repeat(s.length / seq.length + 2)
        return long.contains(s) || long.reversed().contains(s)
    }

    private val SEQUENCES = listOf("abcdefghijklmnopqrstuvwxyz", "0123456789", "qwertyuiop", "asdfghjkl", "zxcvbnm", "qwertzuiop", "azertyuiop", "1qaz2wsx3edc4rfv5tgb")
    private val NAMES = listOf("amicorum", "forgetmenot", "syncthing", "password", "passphrase")

    /** Common long passwords and phrases, spaces removed. */
    private val BLOCKED = setOf(
        "passwordpassword", "password12345678", "password1234567", "passwordpassword1", "iloveyouiloveyou",
        "correcthorsebatterystaple", "thequickbrownfoxjumpsoverthelazydog", "letmeinletmein", "trustno1trustno1",
        "welcometoamicorum", "mypasswordismypassword", "thisismypassword", "thisismypassphrase", "changemechangeme",
        "administrator123", "qwertyqwertyqwerty", "1q2w3e4r5t6y7u8i", "123456789012345", "1234567890123456",
        "12345678901234567890", "000000000000000", "111111111111111", "abc123abc123abc123", "iloveyouforever",
        "onetwothreefourfive", "mysecretpassword", "supersecretpassword", "opensesameopensesame",
    )
}
