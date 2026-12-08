package com.punk.aimpai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun ArtistsTab(
    tracks: List<LocalTrack>, isServerOnline: Boolean,
    onOpenArtistTracks: (String) -> Unit, onStartWaveByTrack: (LocalTrack) -> Unit
) {
    var q by remember { mutableStateOf("") }
    val grouped = remember(tracks, q) {
        tracks.filter { it.isPinned }.groupBy { it.artist.ifBlank { "Неизвестный" } }
            .filter { (a, l) -> q.isBlank() || a.contains(q, true) || l.any { it.title.contains(q, true) } }
            .toList().sortedByDescending { it.second.size }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        OutlinedTextField(
            value = q, onValueChange = { q = it }, singleLine = true,
            placeholder = { Text("Поиск артиста или трека...", color = TextSecondary) },
            trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = "" }) { Icon(Icons.Default.Close, null, tint = TextSecondary) } },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(10.dp)
        )
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(grouped, key = { it.first }) { (artist, list) ->
                Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth().clickable { onOpenArtistTracks(artist) }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Headphones, null, tint = AccentYellow, modifier = Modifier.size(26.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(artist, fontWeight = FontWeight.Bold, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Треков: ${list.size}", fontSize = 12.sp, color = TextSecondary)
                        }
                        if (isServerOnline && list.isNotEmpty()) {
                            IconButton(onClick = { onStartWaveByTrack(list.random()) }) { Icon(Icons.Default.Sensors, null, tint = StaticCyan) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(
    preferPcAi: Boolean, onPreferPcAiChange: (Boolean) -> Unit,
    isEngineRunning: Boolean, isEngineBusy: Boolean, onToggleEngine: (Boolean) -> Unit,
    localUrl: String, onLocalUrlChange: (String) -> Unit,
    remoteUrl: String, onRemoteUrlChange: (String) -> Unit,
    syncToken: String, onSyncTokenChange: (String) -> Unit,
    isSyncing: Boolean, syncStatus: String, onSyncNow: () -> Unit,
    audioQuality: String, onAudioQualityChange: (String) -> Unit,
    cacheMb: Int, pinnedMb: Int, maxCacheMb: Int, bulkDownloadStatus: String,
    isServerOnline: Boolean, onChangeMaxCache: (Int) -> Unit, onClearCache: () -> Unit,
    onSaveAllToCache: () -> Unit, onDownloadAllToMusic: () -> Unit,
    onResetWaveHistory: () -> Unit = {}
) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Приоритет ИИ-сервера ПК", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                    Text(if (preferPcAi) "Вкл: ИИ-волна и подборки идут через ПК" else "Выкл: телефон работает сам, ПК как архив", fontSize = 11.sp, color = if (preferPcAi) AccentYellow else StaticCyan)
                }
                Switch(checked = preferPcAi, onCheckedChange = onPreferPcAiChange)
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("ИИ-движок ПК (CLAP)", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                    Text(if (!isServerOnline) "ПК не в сети" else if (isEngineRunning) "Загружен в память ПК" else "Выгружен из памяти", fontSize = 11.sp, color = if (isEngineRunning) OnlineGreen else TextSecondary)
                }
                Switch(checked = isEngineRunning, enabled = isServerOnline && !isEngineBusy, onCheckedChange = onToggleEngine)
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Эквалайзер", fontWeight = FontWeight.Bold, color = TextPrimary)
                    Switch(checked = AudioEffectsManager.isEnabled, onCheckedChange = { AudioEffectsManager.setEnabled(ctx, it) })
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AudioEffectsManager.presets.keys.toList()) { p ->
                        FilterChip(selected = AudioEffectsManager.selectedPreset == p, enabled = AudioEffectsManager.isEnabled,
                            onClick = { AudioEffectsManager.applyPreset(ctx, p) }, label = { Text(p, fontSize = 11.sp) })
                    }
                }
                for (i in 0..4) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(AudioEffectsManager.bandFreqLabels[i], fontSize = 11.sp, color = TextSecondary, modifier = Modifier.width(50.dp))
                        Slider(value = AudioEffectsManager.bandLevels[i].toFloat(), onValueChange = { AudioEffectsManager.setBandLevel(ctx, i, it.toInt()) },
                            valueRange = -1500f..1500f, enabled = AudioEffectsManager.isEnabled, modifier = Modifier.weight(1f).height(26.dp))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Bass", fontSize = 11.sp, color = TextSecondary, modifier = Modifier.width(50.dp))
                    Slider(value = AudioEffectsManager.bassStrength.toFloat(), onValueChange = { AudioEffectsManager.setBass(ctx, it.toInt()) },
                        valueRange = 0f..1000f, enabled = AudioEffectsManager.isEnabled, modifier = Modifier.weight(1f).height(26.dp))
                }
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Качество потока (сеть)", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = audioQuality == "high", onClick = { onAudioQualityChange("high") }, label = { Text("Оригинал (320k)") })
                    FilterChip(selected = audioQuality == "eco", onClick = { onAudioQualityChange("eco") }, label = { Text("Экономия (128k)") })
                }
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Подключение к ПК", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 13.sp)
                OutlinedTextField(value = localUrl, onValueChange = onLocalUrlChange, label = { Text("Локальный Wi-Fi") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = remoteUrl, onValueChange = onRemoteUrlChange, label = { Text("Туннель") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = syncToken, onValueChange = onSyncTokenChange, label = { Text("Токен") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(enabled = !isSyncing, onClick = onSyncNow, modifier = Modifier.fillMaxWidth()) {
                    Text(if (isSyncing) "Синхронизация..." else "Синхронизировать")
                }
                if (syncStatus.isNotEmpty()) Text(syncStatus, fontSize = 12.sp, color = AccentYellow)
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Кэш: $cacheMb / $maxCacheMb МБ • Коллекция: $pinnedMb МБ", fontSize = 12.sp, color = TextSecondary)
                    Row {
                        TextButton(onClick = onResetWaveHistory) { Text("Сброс волн", fontSize = 11.sp, color = StaticCyan) }
                        TextButton(onClick = onClearCache) { Text("Очистить", fontSize = 11.sp, color = AccentYellow) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(500 to "500 МБ", 1500 to "1.5 ГБ", 3000 to "3 ГБ").forEach { (mb, lbl) ->
                        FilterChip(selected = maxCacheMb == mb, onClick = { onChangeMaxCache(mb) }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = isServerOnline, onClick = onSaveAllToCache, modifier = Modifier.weight(1f)) { Text("В кэш", color = AccentYellow, fontSize = 12.sp) }
                    OutlinedButton(onClick = onDownloadAllToMusic, modifier = Modifier.weight(1f)) { Text("В Music", color = OnlineGreen, fontSize = 12.sp) }
                }
                if (bulkDownloadStatus.isNotEmpty()) Text(bulkDownloadStatus, fontSize = 12.sp, color = AccentYellow)
            }
        }
    }
}

@Composable
fun ForYouTab(
    playlists: List<DailyPlaylistUi>,
    isLoading: Boolean,
    resetTick: Int,
    onRefresh: () -> Unit,
    onPlayPlaylist: (DailyPlaylistUi, LocalTrack?) -> Unit
) {
    var openedSlug by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(resetTick) { openedSlug = null }
    val opened = playlists.find { it.slug == openedSlug }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            if (opened != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    IconButton(onClick = { openedSlug = null }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.ArrowBack, "Назад", tint = AccentYellow)
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(opened.title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                Text("Подборки эфира", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TextPrimary)
                OutlinedButton(enabled = !isLoading, onClick = onRefresh, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Icon(Icons.Default.Refresh, null, tint = AccentYellow, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (isLoading) "Сборка..." else "Новые подборки для вас", color = AccentYellow, fontSize = 11.sp)
                }
            }
        }
        if (opened != null) {
            Button(onClick = { onPlayPlaylist(opened, null) }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Играть подборку (${opened.tracks.size})")
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(opened.tracks, key = { it.id }) { tr ->
                    Surface(shape = RoundedCornerShape(10.dp), color = CardDark, modifier = Modifier.fillMaxWidth().clickable { onPlayPlaylist(opened, tr) }) {
                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(tr.title, fontWeight = FontWeight.SemiBold, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(tr.artist, fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                            }
                            Text(if (tr.id >= 1_000_000) "ЭФИР" else "СВОЙ", fontSize = 10.sp, color = if (tr.id >= 1_000_000) StaticCyan else AccentYellow)
                        }
                    }
                }
            }
            return
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(playlists, key = { it.slug }) { pl ->
                val isDaily = pl.slug == "daily"
                Surface(shape = RoundedCornerShape(14.dp), color = if (isDaily) AshSurfaceElevated else CardDark, modifier = Modifier.fillMaxWidth().clickable { openedSlug = pl.slug }) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(pl.title, fontWeight = FontWeight.Bold, fontSize = if (isDaily) 17.sp else 15.sp, color = if (isDaily) AccentYellow else TextPrimary)
                            Text(pl.subtitle, fontSize = 12.sp, color = TextSecondary, maxLines = 2)
                            Text("Треков: ${pl.tracks.size}", fontSize = 11.sp, color = StaticCyan, modifier = Modifier.padding(top = 4.dp))
                        }
                        FilledIconButton(onClick = { onPlayPlaylist(pl, null) }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (isDaily) AccentYellow else StaticCyan)) {
                            Icon(Icons.Default.PlayArrow, "Play", tint = AshBackground)
                        }
                    }
                }
            }
        }
    }
}
