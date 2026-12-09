package com.punk.aimpai

import android.app.ActivityManager
import android.content.Context
import android.os.Build

object DeviceProfile {
    enum class Tier { FLAGSHIP, MID, BUDGET }

    data class Config(
        val tier: Tier,
        val deviceLabel: String,
        val onnxThreads: Int,
        val waveBatchSize: Int,
        val prefetchAhead: Int,
        val usePreviewBeforeMp3: Boolean,
        val gcAfterInference: Boolean
    )

    @Volatile private var cached: Config? = null

    fun get(context: Context): Config {
        cached?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val totalRamGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val lowModel = model.lowercase()

        val tier = when {
            lowModel.contains("poco m5") || am?.isLowRamDevice == true || totalRamGb < 5.6 -> Tier.BUDGET
            lowModel.contains("13t") || totalRamGb >= 9.5 -> Tier.FLAGSHIP
            else -> Tier.MID
        }

        val cfg = when (tier) {
            Tier.FLAGSHIP -> Config(
                tier = Tier.FLAGSHIP,
                deviceLabel = "$model (${String.format("%.1f", totalRamGb)} ГБ • Флагман)",
                onnxThreads = 4,
                waveBatchSize = 5,
                prefetchAhead = 4,
                usePreviewBeforeMp3 = false,
                gcAfterInference = false
            )
            Tier.BUDGET -> Config(
                tier = Tier.BUDGET,
                deviceLabel = "$model (${String.format("%.1f", totalRamGb)} ГБ • Эконом-ОЗУ)",
                onnxThreads = 2,
                waveBatchSize = 3,
                prefetchAhead = 2,
                usePreviewBeforeMp3 = true,
                gcAfterInference = true
            )
            Tier.MID -> Config(
                tier = Tier.MID,
                deviceLabel = "$model (${String.format("%.1f", totalRamGb)} ГБ • Стандарт)",
                onnxThreads = 3,
                waveBatchSize = 4,
                prefetchAhead = 3,
                usePreviewBeforeMp3 = false,
                gcAfterInference = false
            )
        }
        cached = cfg
        return cfg
    }
}
