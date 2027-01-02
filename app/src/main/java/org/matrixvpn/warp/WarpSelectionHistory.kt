package org.matrixvpn.warp

import android.content.Context
import java.security.MessageDigest

/** Remembers every WARP profile the user has tapped; history is intentionally never cleared on select. */
class WarpSelectionHistory(context: Context) {
    private val prefs = context.getSharedPreferences("matrix_warp_selection_history", Context.MODE_PRIVATE)

    fun markSelected(profileText: String) {
        val key = fingerprint(profileText)
        if (key.isNotBlank()) prefs.edit().putBoolean(key, true).apply()
    }

    fun wasSelected(profileText: String): Boolean = prefs.getBoolean(fingerprint(profileText), false)

    fun selectedFingerprints(): Set<String> =
        prefs.all.filterValues { it == true }.keys

    private fun fingerprint(value: String): String {
        if (value.isBlank()) return ""
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.trim().toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
