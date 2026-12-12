package com.tightline.cam

import android.content.Context

data class Profile(val res: String, val fps: Int, val bitrateMbps: Int)

/** Settings saved on this phone. Each phone keeps its own. */
class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("tightline", Context.MODE_PRIVATE)

    fun str(key: String, def: String): String = sp.getString(key, def) ?: def
    fun put(key: String, value: String) { sp.edit().putString(key, value).apply() }
    fun bool(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)
    fun putBool(key: String, value: Boolean) { sp.edit().putBoolean(key, value).apply() }

    /** auto | landscape | portrait */
    val orient get() = str("orient", "auto")
    /** black (screen stays on, black) | off (press power button, screen fully off) */
    val standby get() = str("standby", "black")
    /** hot (camera always on) | eco (camera wakes on press) */
    val mode get() = str("mode", "hot")
    /** Seconds of footage kept from before the press (Hot mode only). 0 = off. */
    val prerollSec get() = str("preroll", "10").toIntOrNull() ?: 0
    val maxMin get() = str("maxMin", "20").toIntOrNull() ?: 20
    val beep get() = bool("beep", true)
    val vibrate get() = bool("vibrate", true)

    fun profile(portrait: Boolean): Profile =
        if (portrait) Profile(str("pRes", "FHD"), str("pFps", "30").toIntOrNull() ?: 30, str("pBr", "0").toIntOrNull() ?: 0)
        else Profile(str("lRes", "UHD"), str("lFps", "30").toIntOrNull() ?: 30, str("lBr", "0").toIntOrNull() ?: 0)
}
