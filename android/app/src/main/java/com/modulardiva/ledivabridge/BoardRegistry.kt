package com.modulardiva.ledivabridge

import android.content.Context

/** A board the user has added to this phone. id = "D63D", mac = Bluetooth address. */
data class SavedBoard(val id: String, val mac: String)

/** Stores the user's list of boards, so the app only ever connects to boards they picked. */
class BoardRegistry(context: Context) {
    private val prefs = context.getSharedPreferences("lediva_boards", Context.MODE_PRIVATE)

    fun load(): List<SavedBoard> =
        prefs.getStringSet(KEY, emptySet()).orEmpty()
            .mapNotNull { entry ->
                val parts = entry.split("|")
                if (parts.size == 2) SavedBoard(parts[0], parts[1]) else null
            }
            .sortedBy { it.id }

    fun save(boards: List<SavedBoard>) {
        prefs.edit().putStringSet(KEY, boards.map { "${it.id}|${it.mac}" }.toSet()).apply()
    }

    private companion object { const val KEY = "boards" }
}
