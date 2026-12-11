package com.hazia.amicorum.data

import android.content.Context
import java.security.SecureRandom

/**
 * A short random tag made once per install and kept in this device's own preferences, so two
 * devices sharing a sync folder never write the same backup file name on the same day (SPEC §2
 * "Backup export and import"). Not a device identifier: it is random, never leaves the device
 * except inside a file name, and a new install (or a new phone, which data_extraction_rules.xml
 * keeps from inheriting it) gets a new one.
 */
object InstallTag {
    private const val PREFS = com.hazia.amicorum.DevicePrefs.INSTALL
    private const val KEY = "tag"
    private const val ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789" // no 0/o or 1/l
    const val LENGTH = 4

    fun of(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it }
        return generate().also { prefs.edit().putString(KEY, it).apply() }
    }

    fun generate(random: SecureRandom = SecureRandom()): String =
        String(CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })
}
