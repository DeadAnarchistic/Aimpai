package com.punk.aimpai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AiDiagLog {
    data class Entry(
        val time: String,
        val category: String,
        val tag: String,
        val message: String,
        val isError: Boolean
    )

    private val entries = ArrayDeque<Entry>(320)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    var version by mutableIntStateOf(0)

    private fun detectCategory(tag: String, isErr: Boolean): String {
        val t = tag.uppercase()
        return when {
            isErr || t.contains("ERR") || t.contains("ОШИБ") -> "ОШИБКИ"
            t.contains("ОФЛАЙН") -> "ОФЛАЙН"
            t.contains("ОНЛАЙН") || t.contains("MP3") || t.contains("СЕТЬ") -> "ОНЛАЙН"
            t.contains("ПЛЕЙЛИСТ") -> "ПЛЕЙЛИСТЫ"
            else -> "СИСТЕМА"
        }
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        val isErr = tag.contains("ERR", true) || tag.contains("ОШИБ", true) || msg.startsWith("Ошибка", true)
        val entry = Entry(fmt.format(Date()), detectCategory(tag, isErr), tag, msg, isErr)
        if (entries.size >= 300) entries.removeFirst()
        entries.addLast(entry)
        version++
    }

    @Synchronized
    fun error(tag: String, msg: String, err: Throwable? = null) {
        val trace = err?.let { " | ${it.javaClass.simpleName}: ${it.message ?: "без текста"}" } ?: ""
        val entry = Entry(fmt.format(Date()), "ОШИБКИ", "$tag/ERR", "$msg$trace", true)
        if (entries.size >= 300) entries.removeFirst()
        entries.addLast(entry)
        version++
    }

    @Synchronized
    fun getFiltered(filter: String): List<Entry> {
        return when (filter) {
            "ВСЕ" -> entries.toList()
            "ОШИБКИ" -> entries.filter { it.isError }
            else -> entries.filter { it.category == filter || it.isError }
        }
    }

    @Synchronized
    fun dump(filter: String = "ВСЕ"): String {
        val list = getFiltered(filter)
        if (list.isEmpty()) return "Лог пуст для фильтра [$filter]. Запусти волну или сборку подборок."
        return list.joinToString("\n") { "[${it.time}] [${it.category}] ${it.tag}: ${it.message}" }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        version++
    }
}
