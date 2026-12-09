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


fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0L)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun TracksTab(
    tracks: List<LocalTrack>, searchQuery: String, onSearchChange: (String) -> Unit,
    listFilter: Int, onChangeFilter: (Int) -> Unit,
    selectedArtist: String?, onSelectArtist: (String?) -> Unit,
    onlineResults: List<OnlineSearchItem>, isSearchingOnline: Boolean,
    onSearchOnline: () -> Unit, onPickOnlineItem: (OnlineSearchItem, Boolean) -> Unit,
    currentTrack: LocalTrack?, isServerOnline: Boolean, bulkDownloadStatus: String,
    onSaveAllToCache: () -> Unit, onDownloadAllToMusic: () -> Unit,
    onPlayTrack: (LocalTrack) -> Unit, onOfflineWave: (LocalTrack) -> Unit,
    onAiWave: (LocalTrack) -> Unit, onUnlikeTrack: (LocalTrack) -> Unit,
    onExportTrackToMusic: (LocalTrack) -> Unit,
    onCacheTrack: (LocalTrack) -> Unit = {}
) {
    val collection = remember(tracks) {
        tracks.filter { it.isPinned }.distinctBy { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }
    }
    val artistsWithCount = remember(collection) {
        collection.groupBy { it.artist.trim().ifEmpty { "Неизвестный" } }
            .map { (art, list) -> art to list.size }
            .sortedBy { it.first.lowercase() }
    }
    val filtered = remember(collection, searchQuery, selectedArtist) {
        collection.filter { tr ->
            (selectedArtist == null || tr.artist.equals(selectedArtist, ignoreCase = true)) &&
            (searchQuery.isBlank() || tr.artist.contains(searchQuery, true) || tr.title.contains(searchQuery, true))
        }
    }
    var artistMenuOpen by remember { mutableStateOf(false) }
    var actionsMenuOpen by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        OutlinedTextField(
            value = searchQuery, onValueChange = onSearchChange, singleLine = true,
            placeholder = { Text(if (listFilter == 1) "Поиск в сети..." else "Поиск в коллекции...", color = TextSecondary) },
            trailingIcon = {
                if (listFilter == 1) IconButton(onClick = onSearchOnline) { Icon(Icons.Default.Search, "Search", tint = AccentYellow) }
                else if (searchQuery.isNotEmpty()) IconButton(onClick = { onSearchChange("") }) { Icon(Icons.Default.Close, "Clear", tint = TextSecondary) }
            },
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)
        )
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = listFilter == 0, onClick = { onChangeFilter(0) }, label = { Text("Моя коллекция (${collection.size})") })
            FilterChip(selected = listFilter == 1, enabled = true, onClick = { onChangeFilter(1); if (searchQuery.isNotBlank()) onSearchOnline() }, leadingIcon = { Icon(Icons.Default.Language, null, tint = StaticCyan, modifier = Modifier.size(16.dp)) }, label = { Text("В сети") })
            Spacer(Modifier.weight(1f))
            if (listFilter == 0) {
                Box {
                    IconButton(onClick = { actionsMenuOpen = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.MoreVert, "Действия", tint = AccentYellow)
                    }
                    DropdownMenu(expanded = actionsMenuOpen, onDismissRequest = { actionsMenuOpen = false }) {
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Default.CloudDownload, null, tint = AccentYellow) }, text = { Text("Сохранить все (в кэш)") }, enabled = isServerOnline, onClick = { actionsMenuOpen = false; onSaveAllToCache() })
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Default.Download, null, tint = OnlineGreen) }, text = { Text("Скачать все (в Music)") }, onClick = { actionsMenuOpen = false; onDownloadAllToMusic() })
                    }
                }
            }
        }
        if (listFilter == 0 && selectedArtist != null) {
            InputChip(selected = true, onClick = { onSelectArtist(null) }, label = { Text("Исполнитель: $selectedArtist") }, trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(16.dp)) }, modifier = Modifier.padding(bottom = 4.dp))
        }
        if (listFilter == 0 && bulkDownloadStatus.isNotEmpty()) {
            Text(bulkDownloadStatus, fontSize = 12.sp, color = AccentYellow, modifier = Modifier.padding(bottom = 6.dp))
        }
        if (listFilter == 1) {
            if (isSearchingOnline) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp), color = AccentYellow, trackColor = CardDark)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(onlineResults) { item ->
                    Surface(modifier = Modifier.fillMaxWidth().clickable { onPickOnlineItem(item, false) }, shape = RoundedCornerShape(10.dp), color = CardDark) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.title, fontWeight = FontWeight.SemiBold, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${item.artist} ${if (item.duration.isNotEmpty()) "• ${item.duration}" else ""}", fontSize = 12.sp, color = TextSecondary)
                            }
                            IconButton(onClick = { onPickOnlineItem(item, true) }) { Icon(Icons.Default.FavoriteBorder, "В коллекцию", tint = AccentYellow) }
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
                Surface(modifier = Modifier.fillMaxWidth().clickable(enabled = canPlay) { onPlayTrack(tr) }, shape = RoundedCornerShape(10.dp), color = if (isCur) AshSurfaceElevated else CardDark) {
                    Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr.title, fontWeight = FontWeight.SemiBold, color = if (isCur) AccentYellow else if (canPlay) TextPrimary else TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                                if (tr.isDownloaded) Icon(Icons.Default.DownloadDone, null, tint = OnlineGreen, modifier = Modifier.padding(start = 6.dp).size(13.dp))
                            }
                            Text(tr.artist, fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, "Menu", tint = TextSecondary) }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Default.GraphicEq, null, tint = AccentYellow, modifier = Modifier.size(18.dp)) }, text = { Text("Волна от трека") }, enabled = tr.isDownloaded, onClick = { menuOpen = false; onOfflineWave(tr) })
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Default.CloudDownload, null, tint = AccentYellow, modifier = Modifier.size(18.dp)) }, text = { Text("Сохранить в кэш") }, enabled = !tr.isDownloaded && isServerOnline, onClick = { menuOpen = false; onCacheTrack(tr) })
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Default.Download, null, tint = StaticCyan, modifier = Modifier.size(18.dp)) }, text = { Text("Скачать в Music") }, enabled = tr.isDownloaded || isServerOnline, onClick = { menuOpen = false; onExportTrackToMusic(tr) })
                                DropdownMenuItem(leadingIcon = { Icon(Icons.Default.HeartBroken, null, tint = DangerRust, modifier = Modifier.size(18.dp)) }, text = { Text("Убрать из коллекции") }, onClick = { menuOpen = false; onUnlikeTrack(tr) })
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
    onChangeMaxCache: (Int) -> Unit, onClearCache: () -> Unit,
    onSaveAllToCache: () -> Unit, onDownloadAllToMusic: () -> Unit,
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
                HorizontalDivider(color = AshBorder)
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
            Icon(Icons.Default.Sensors, null, tint = AccentYellow); Spacer(Modifier.width(8.dp))
            Text("Офлайн CLAP-волна", color = AccentYellow, fontWeight = FontWeight.SemiBold)
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Автокэш: $cacheMb / $maxCacheMb МБ • Коллекция: $pinnedMb МБ", fontSize = 12.sp, color = TextSecondary)
                    TextButton(onClick = onClearCache) { Text("Очистить", fontSize = 12.sp, color = AccentYellow) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(500 to "500 МБ", 1500 to "1.5 ГБ", 3000 to "3 ГБ").forEach { (mb, lbl) ->
                        FilterChip(selected = maxCacheMb == mb, onClick = { onChangeMaxCache(mb) }, label = { Text(lbl, fontSize = 12.sp) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(enabled = isServerOnline, onClick = onSaveAllToCache, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.CloudDownload, null, tint = AccentYellow, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp))
                        Text("Сохранить все", color = AccentYellow, fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(onClick = onDownloadAllToMusic, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Download, null, tint = OnlineGreen, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp))
                        Text("Скачать все", color = OnlineGreen, fontSize = 12.sp, maxLines = 1)
                    }
                }
                if (bulkDownloadStatus.isNotEmpty()) Text(bulkDownloadStatus, fontSize = 12.sp, color = AccentYellow)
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
    onOfflineWaveByTrack: () -> Unit, onAiWaveByTrack: () -> Unit,
    canPrev: Boolean = true,
    canNext: Boolean = true
) {
    val isInCollection = currentTrack?.isPinned == true
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCollapse) { Icon(Icons.Default.KeyboardArrowDown, "Collapse", modifier = Modifier.size(32.dp), tint = TextPrimary) }
            Column(Modifier.weight(1f)) {
                Text(waveLabel ?: "Сейчас играет", fontSize = 12.sp, color = AccentYellow, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (currentTrack != null) {
                    val isDisc = currentTrack.id >= 1_000_000 && !currentTrack.isPinned
                    Text(if (isDisc) "НАХОДКА ЭФИРА" else "КОЛЛЕКЦИЯ", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = if (isDisc) StaticCyan else TextSecondary)
                }
            }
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
            Text(currentTrack?.artist ?: "AshFM", fontSize = 14.sp, color = TextSecondary, maxLines = 1)
        }
        Column(Modifier.fillMaxWidth()) {
            var dragProg by remember(currentTrack?.id) { mutableStateOf<Float?>(null) }
            val prog = dragProg ?: if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            val shownPosMs = if (dragProg != null && durationMs > 0L) (dragProg!! * durationMs).toLong() else positionMs
            Slider(
                value = prog,
                onValueChange = { if (durationMs > 0L) dragProg = it },
                onValueChangeFinished = { dragProg?.let { if (durationMs > 0L) onSeek((it * durationMs).toLong()) }; dragProg = null }
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTime(shownPosMs), fontSize = 12.sp, color = TextSecondary)
                Text(formatTime(durationMs), fontSize = 12.sp, color = TextSecondary)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onToggleShuffle) { Icon(Icons.Default.Shuffle, "Shuffle", tint = if (shuffleEnabled) AccentYellow else TextSecondary) }
            IconButton(onClick = onPrev, enabled = canPrev) { Icon(Icons.Default.SkipPrevious, "Prev", modifier = Modifier.size(34.dp), tint = if (canPrev) TextPrimary else OfflineGray.copy(alpha = 0.35f)) }
            FilledIconButton(onClick = onPlayPause, modifier = Modifier.size(64.dp), colors = IconButtonDefaults.filledIconButtonColors(containerColor = AccentYellow, contentColor = Color.Black)) {
                Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play", modifier = Modifier.size(36.dp))
            }
            IconButton(onClick = onNext, enabled = canNext) { Icon(Icons.Default.SkipNext, "Next", modifier = Modifier.size(34.dp), tint = if (canNext) TextPrimary else OfflineGray.copy(alpha = 0.35f)) }
            IconButton(onClick = onToggleRepeat) { Icon(if (repeatMode == 2) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat", tint = if (repeatMode > 0) AccentYellow else TextSecondary) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(onClick = onDislike, enabled = currentTrack != null && !isInCollection) {
                Icon(Icons.Default.Block, "Dislike", tint = if (isInCollection) OfflineGray.copy(alpha = 0.35f) else TextSecondary)
            }
            FilledTonalIconButton(onClick = onOfflineWaveByTrack, enabled = currentTrack != null && currentTrack.isDownloaded) { Icon(Icons.Default.GraphicEq, "Offline Wave", tint = AccentYellow) }
            FilledTonalIconButton(onClick = onAiWaveByTrack, enabled = currentTrack != null) { Icon(Icons.Default.Sensors, "AI Wave", tint = OnlineGreen) }
            FilledTonalIconButton(onClick = onLike, enabled = currentTrack != null) {
                Icon(if (isInCollection) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "Like", tint = if (isInCollection) AccentYellow else TextPrimary)
            }
        }
    }
}
