package com.punk.aimpai

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val BgDark = Color(0xFF16181D)
val CardDark = Color(0xFF21242C)
val AccentYellow = Color(0xFFF5C518)
val TextPrimary = Color(0xFFF0F2F5)
val TextSecondary = Color(0xFF9AA0A6)
val OnlineGreen = Color(0xFF4CAF50)
val OfflineGray = Color(0xFF757575)

fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0L)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun TracksTab(
    tracks: List<LocalTrack>, searchQuery: String, onSearchChange: (String) -> Unit,
    listFilter: Int, onChangeFilter: (Int) -> Unit,
    onlineResults: List<OnlineSearchItem>, isSearchingOnline: Boolean,
    onSearchOnline: () -> Unit, onPickOnlineItem: (OnlineSearchItem, Boolean) -> Unit,
    currentTrack: LocalTrack?, isServerOnline: Boolean, bulkDownloadStatus: String,
    onDownloadAllOffline: () -> Unit,
    onPlayTrack: (LocalTrack) -> Unit, onOfflineWave: (LocalTrack) -> Unit,
    onAiWave: (LocalTrack) -> Unit, onTogglePin: (LocalTrack) -> Unit
) {
    val filtered = remember(tracks, searchQuery, listFilter) {
        tracks.filter { tr ->
            (listFilter != 1 || tr.isDownloaded) &&
            (searchQuery.isBlank() || tr.artist.contains(searchQuery, true) || tr.title.contains(searchQuery, true))
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        OutlinedTextField(
            value = searchQuery, onValueChange = onSearchChange, singleLine = true,
            placeholder = { Text("Поиск трека или исполнителя...", color = TextSecondary) },
            trailingIcon = { if (listFilter == 2) IconButton(onClick = onSearchOnline) { Icon(Icons.Default.Search, "Search", tint = AccentYellow) } },
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)
        )
        Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = listFilter == 0, onClick = { onChangeFilter(0) }, label = { Text("Все (${tracks.size})") })
            FilterChip(selected = listFilter == 1, onClick = { onChangeFilter(1) }, label = { Text("Офлайн (${tracks.count { it.isDownloaded }})") })
            FilterChip(selected = listFilter == 2, enabled = isServerOnline, onClick = { onChangeFilter(2); if (searchQuery.isNotBlank()) onSearchOnline() }, label = { Text("🌐 В сети") })
        }
        if (listFilter == 1 && isServerOnline) {
            OutlinedButton(onClick = onDownloadAllOffline, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Icon(Icons.Default.DownloadForOffline, null, tint = AccentYellow); Spacer(Modifier.width(8.dp))
                Text(bulkDownloadStatus.ifEmpty { "⬇ Сохранить всю коллекцию в офлайн" }, color = AccentYellow, fontSize = 13.sp)
            }
        }
        if (listFilter == 2) {
            if (isSearchingOnline) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp), color = AccentYellow, trackColor = CardDark)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(onlineResults) { item ->
                    Surface(modifier = Modifier.fillMaxWidth().clickable { onPickOnlineItem(item, false) }, shape = RoundedCornerShape(10.dp), color = CardDark) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.title, fontWeight = FontWeight.SemiBold, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${item.artist} ${if (item.duration.isNotEmpty()) "• ${item.duration}" else ""}", fontSize = 12.sp, color = TextSecondary)
                            }
                            IconButton(onClick = { onPickOnlineItem(item, true) }) { Icon(Icons.Default.Download, "Save", tint = OnlineGreen) }
                        }
                    }
                }
            }
            return
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { it.id }) { tr ->
                var menuOpen by remember { mutableStateOf(false) }
                val isCur = currentTrack?.id == tr.id
                val canPlay = tr.isDownloaded || isServerOnline
                Surface(modifier = Modifier.fillMaxWidth().clickable(enabled = canPlay) { onPlayTrack(tr) }, shape = RoundedCornerShape(10.dp), color = if (isCur) Color(0xFF2C313C) else CardDark) {
                    Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr.title, fontWeight = FontWeight.SemiBold, color = if (isCur) AccentYellow else if (canPlay) TextPrimary else TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                                if (tr.isPinned) Icon(Icons.Default.Favorite, null, tint = AccentYellow, modifier = Modifier.padding(start = 6.dp).size(13.dp))
                                else if (tr.isDownloaded) Icon(Icons.Default.DownloadDone, null, tint = OnlineGreen, modifier = Modifier.padding(start = 6.dp).size(13.dp))
                            }
                            Text(tr.artist, fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, "Menu", tint = TextSecondary) }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(text = { Text("✨ ИИ-волна от трека") }, enabled = isServerOnline, onClick = { menuOpen = false; onAiWave(tr) })
                                DropdownMenuItem(text = { Text("🌊 Офлайн-волна от трека") }, enabled = tr.isDownloaded, onClick = { menuOpen = false; onOfflineWave(tr) })
                                DropdownMenuItem(text = { Text(if (tr.isDownloaded) "🗑 Удалить из памяти" else "⬇ Сохранить офлайн") }, enabled = tr.isDownloaded || isServerOnline, onClick = { menuOpen = false; onTogglePin(tr) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WaveTab(
    waveMode: String, waveLabel: String, isServerOnline: Boolean,
    isEngineRunning: Boolean, isEngineBusy: Boolean, onToggleEngine: (Boolean) -> Unit,
    isLoadingAi: Boolean, aiQueue: List<LocalTrack>,
    cacheMb: Int, pinnedMb: Int, maxCacheMb: Int, bulkDownloadStatus: String,
    onChangeMaxCache: (Int) -> Unit, onClearCache: () -> Unit, onDownloadAllOffline: () -> Unit,
    onStartGeneralAi: () -> Unit, onStartGeneralOffline: () -> Unit, onStopWave: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("ИИ-движок ПК (CLAP)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                        Text(if (isEngineBusy) "Переключение..." else if (isEngineRunning) "Запущен в памяти ПК" else "Выгружен из памяти", fontSize = 11.sp, color = if (isEngineRunning) OnlineGreen else TextSecondary)
                    }
                    Switch(checked = isEngineRunning, enabled = isServerOnline && !isEngineBusy, onCheckedChange = onToggleEngine)
                }
                HorizontalDivider(color = Color(0xFF2E323D))
                Text("Активная волна: $waveLabel", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AccentYellow)
                if (waveMode != "NONE") OutlinedButton(onClick = onStopWave) { Text("Остановить волну", color = TextPrimary) }
            }
        }
        Button(
            enabled = isServerOnline && !isLoadingAi, onClick = onStartGeneralAi,
            modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = OnlineGreen, contentColor = Color.Black)
        ) {
            Icon(Icons.Default.AutoAwesome, null); Spacer(Modifier.width(8.dp))
            Text(if (isServerOnline) "Моя ИИ-волна (ПК)" else "ИИ-волна (ПК офлайн)", fontWeight = FontWeight.Bold)
        }
        OutlinedButton(onClick = onStartGeneralOffline, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
            Icon(Icons.Default.Waves, null, tint = AccentYellow); Spacer(Modifier.width(8.dp))
            Text("Офлайн CLAP-волна", color = AccentYellow, fontWeight = FontWeight.SemiBold)
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Автокэш: $cacheMb / $maxCacheMb МБ • Офлайн: $pinnedMb МБ", fontSize = 12.sp, color = TextSecondary)
                    TextButton(onClick = onClearCache) { Text("Очистить", fontSize = 12.sp, color = AccentYellow) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(500 to "500 МБ", 1500 to "1.5 ГБ", 3000 to "3 ГБ").forEach { (mb, lbl) ->
                        FilterChip(selected = maxCacheMb == mb, onClick = { onChangeMaxCache(mb) }, label = { Text(lbl, fontSize = 12.sp) })
                    }
                }
                OutlinedButton(enabled = isServerOnline, onClick = onDownloadAllOffline, modifier = Modifier.fillMaxWidth()) {
                    Text(bulkDownloadStatus.ifEmpty { "⬇ Сохранить всю коллекцию в офлайн" }, color = AccentYellow, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
fun PlayerSheetContent(
    currentTrack: LocalTrack?, isPlaying: Boolean, positionMs: Long, durationMs: Long,
    shuffleEnabled: Boolean, repeatMode: Int, waveLabel: String?, isServerOnline: Boolean, isLoadingAi: Boolean,
    activeUrl: String?, syncToken: String, onCollapse: () -> Unit,
    onSeek: (Long) -> Unit, onToggleShuffle: () -> Unit, onToggleRepeat: () -> Unit,
    onPlayPause: () -> Unit, onPrev: () -> Unit, onNext: () -> Unit,
    onLike: () -> Unit, onDislike: () -> Unit,
    onOfflineWaveByTrack: () -> Unit, onAiWaveByTrack: () -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCollapse) { Icon(Icons.Default.KeyboardArrowDown, "Collapse", modifier = Modifier.size(32.dp), tint = TextPrimary) }
            Text(waveLabel ?: "Сейчас играет", modifier = Modifier.weight(1f), fontSize = 12.sp, color = AccentYellow, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val ctx = LocalContext.current
        var coverBmp by remember(currentTrack?.id) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(currentTrack?.id, activeUrl) { coverBmp = currentTrack?.let { CoverLoader.loadTrackCover(ctx, it, activeUrl, syncToken) } }
        Surface(modifier = Modifier.size(230.dp), shape = RoundedCornerShape(24.dp), color = CardDark) {
            if (coverBmp != null) Image(bitmap = coverBmp!!.asImageBitmap(), contentDescription = "Cover", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Box(contentAlignment = Alignment.Center) { Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(88.dp), tint = AccentYellow) }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(currentTrack?.title ?: "Выберите трек", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(currentTrack?.artist ?: "AimpAI Mobile", fontSize = 14.sp, color = TextSecondary, maxLines = 1)
        }
        Column(Modifier.fillMaxWidth()) {
            val prog = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            Slider(value = prog, onValueChange = { if (durationMs > 0L) onSeek((it * durationMs).toLong()) })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTime(positionMs), fontSize = 12.sp, color = TextSecondary)
                Text(formatTime(durationMs), fontSize = 12.sp, color = TextSecondary)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onToggleShuffle) { Icon(Icons.Default.Shuffle, "Shuffle", tint = if (shuffleEnabled) AccentYellow else TextSecondary) }
            IconButton(onClick = onPrev) { Icon(Icons.Default.SkipPrevious, "Prev", modifier = Modifier.size(34.dp), tint = TextPrimary) }
            FilledIconButton(onClick = onPlayPause, modifier = Modifier.size(64.dp), colors = IconButtonDefaults.filledIconButtonColors(containerColor = AccentYellow, contentColor = Color.Black)) {
                Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play", modifier = Modifier.size(36.dp))
            }
            IconButton(onClick = onNext, enabled = !isLoadingAi) { Icon(Icons.Default.SkipNext, "Next", modifier = Modifier.size(34.dp), tint = if (isLoadingAi) OfflineGray else TextPrimary) }
            IconButton(onClick = onToggleRepeat) { Icon(if (repeatMode == 2) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat", tint = if (repeatMode > 0) AccentYellow else TextSecondary) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(onClick = onDislike, enabled = currentTrack != null) { Icon(Icons.Default.ThumbDown, "Dislike", tint = TextSecondary) }
            FilledTonalIconButton(onClick = onOfflineWaveByTrack, enabled = currentTrack != null && currentTrack.isDownloaded) { Icon(Icons.Default.Waves, "Offline Wave", tint = AccentYellow) }
            FilledTonalIconButton(onClick = onAiWaveByTrack, enabled = currentTrack != null && isServerOnline) { Icon(Icons.Default.AutoAwesome, "AI Wave", tint = if (isServerOnline) OnlineGreen else OfflineGray) }
            FilledTonalIconButton(onClick = onLike, enabled = currentTrack != null) { Icon(Icons.Default.ThumbUp, "Like", tint = if (currentTrack?.isPinned == true) AccentYellow else TextPrimary) }
        }
    }
}
