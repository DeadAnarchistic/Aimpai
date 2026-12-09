package com.punk.aimpai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object EcoModeManager {
    private const val PREF_KEY = "eco_mode_setting" // 0 = Авто, 1 = Экономный, 2 = Максимальный

    fun getMode(context: Context): Int =
        context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).getInt(PREF_KEY, 0)

    fun setMode(context: Context, mode: Int) {
        context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
            .edit().putInt(PREF_KEY, mode.coerceIn(0, 2)).apply()
    }

    fun isEcoActive(context: Context): Boolean {
        return when (getMode(context)) {
            1 -> true
            2 -> false
            else -> isMeteredNetwork(context)
        }
    }

    fun isMeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(net) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
