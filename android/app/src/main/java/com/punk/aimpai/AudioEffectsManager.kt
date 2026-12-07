package com.punk.aimpai

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

object AudioEffectsManager {
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var currentSessionId: Int = 0

    var isEnabled by mutableStateOf(false)
        private set
    var selectedPreset by mutableStateOf("Flat")
        private set
    var bassStrength by mutableIntStateOf(0) // 0..1000
        private set
    val bandLevels = mutableStateListOf(0, 0, 0, 0, 0) // в миллибелах (-1500..1500)
    val bandFreqLabels = listOf("60 Гц", "230 Гц", "910 Гц", "3.6 кГц", "14 кГц")

    val presets: Map<String, List<Int>> = mapOf(
        "Flat" to listOf(0, 0, 0, 0, 0),
        "Punk / Rock" to listOf(450, 200, -150, 350, 500),
        "Cyber Bass" to listOf(650, 350, -100, 150, 400),
        "Darkwave" to listOf(350, 100, 250, 300, 150),
        "Night Radio" to listOf(-200, 150, 400, 200, -300)
    )

    fun attachToSession(context: Context, audioSessionId: Int) {
        if (audioSessionId == 0) return
        if (currentSessionId == audioSessionId && equalizer != null) return
        release()
        currentSessionId = audioSessionId
        loadPrefs(context)
        try {
            equalizer = Equalizer(0, audioSessionId).apply { enabled = isEnabled }
            bassBoost = BassBoost(0, audioSessionId).apply {
                enabled = isEnabled && bassStrength > 0
                if (strengthSupported) setStrength(bassStrength.toShort())
            }
            applyBandLevels()
        } catch (_: Exception) {
        }
    }

    fun setEnabled(context: Context, enable: Boolean) {
        isEnabled = enable
        try {
            equalizer?.enabled = enable
            bassBoost?.enabled = enable && bassStrength > 0
        } catch (_: Exception) {}
        savePrefs(context)
    }

    fun applyPreset(context: Context, name: String) {
        val levels = presets[name] ?: return
        selectedPreset = name
        for (i in 0 until minOf(5, levels.size)) {
            bandLevels[i] = levels[i]
        }
        applyBandLevels()
        savePrefs(context)
    }

    fun setBandLevel(context: Context, band: Int, levelMb: Int) {
        if (band !in 0..4) return
        selectedPreset = "Custom"
        bandLevels[band] = levelMb.coerceIn(-1500, 1500)
        applyBandLevels()
        savePrefs(context)
    }

    fun setBass(context: Context, strength: Int) {
        bassStrength = strength.coerceIn(0, 1000)
        try {
            bassBoost?.enabled = isEnabled && bassStrength > 0
            if (bassBoost?.strengthSupported == true) {
                bassBoost?.setStrength(bassStrength.toShort())
            }
        } catch (_: Exception) {}
        savePrefs(context)
    }

    private fun applyBandLevels() {
        val eq = equalizer ?: return
        try {
            val numBands = eq.numberOfBands.toInt()
            for (i in 0 until minOf(numBands, 5)) {
                eq.setBandLevel(i.toShort(), bandLevels[i].toShort())
            }
        } catch (_: Exception) {}
    }

    private fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
        isEnabled = prefs.getBoolean("eq_enabled", false)
        selectedPreset = prefs.getString("eq_preset", "Flat") ?: "Flat"
        bassStrength = prefs.getInt("eq_bass", 0)
        for (i in 0..4) {
            bandLevels[i] = prefs.getInt("eq_band_$i", 0)
        }
    }

    private fun savePrefs(context: Context) {
        val ed = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).edit()
        ed.putBoolean("eq_enabled", isEnabled)
            .putString("eq_preset", selectedPreset)
            .putInt("eq_bass", bassStrength)
        for (i in 0..4) {
            ed.putInt("eq_band_$i", bandLevels[i])
        }
        ed.apply()
    }

    fun release() {
        try { equalizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        equalizer = null
        bassBoost = null
        currentSessionId = 0
    }
}
