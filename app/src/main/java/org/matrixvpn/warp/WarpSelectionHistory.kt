package org.matrixvpn.warp

import android.content.Context
import java.security.MessageDigest

/** Persistent local history of WARP profiles the user has selected. */
class WarpSelectionHistory(context: Context) {
    private val prefs = context.getSharedPreferences("matrix_warp_selection_history", Context.MODE_PRIVATE)

    fun markSelected(profileText: String) {
        val key = fingerprint(profileText)
        if (key.isNotBlank()) prefs.edit().putBoolean(key, true).apply()
    }

    fun wasSelected(profileText: String): Boolean {
        val key = fingerprint(profileText)
        return key.isNotBlank() && prefs.getBoolean(key, false)
    }

    private fun fingerprint(value: String): String {
        if (value.isBlank()) return ""
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.trim().toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
