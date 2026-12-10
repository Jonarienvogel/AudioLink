package app.audiolink

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    fun of(c: Context): SharedPreferences = c.getSharedPreferences("audiolink", Context.MODE_PRIVATE)
}
