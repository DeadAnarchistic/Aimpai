package com.punk.aimpai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
    currentTrack: LocalTrack?, isServerOnline: Boolean,
    onPlayTrack: (LocalTrack) -> Unit, onOfflineWave: (LocalTrack) -> Unit, onAiWave: (LocalTrack) -> Unit
) {
    val filtered = remember(tracks, searchQuery) {
        if (searchQuery.isBlank()) tracks
        else tracks.filter { it.artist.contains(searchQuery, true) || it.title.contains(searchQuery, true) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        OutlinedTextField(
            value = searchQuery, onValueChange = onSearchChange, singleLine = true,
            placeholder = { Text("Поиск трека или исполнителя...", color = TextSecondary) },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(10.dp)
        )
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { it.id }) { tr ->
                val isCur = currentTrack?.id == tr.id
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { onPlayTrack(tr) },
                    shape = RoundedCornerShape(10.dp), color = if (isCur) Color(0xFF2C313C) else CardDark
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr.title, fontWeight = FontWeight.SemiBold, color = if (isCur) AccentYellow else TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                                if (tr.tasteWeight >= 1.25f) Icon(Icons.Default.ThumbUp, null, tint = AccentYellow, modifier = Modifier.padding(start = 6.dp).size(14.dp))
                                else if (tr.tasteWeight <= 0.75f) Icon(Icons.Default.ThumbDown, null, tint = TextSecondary, modifier = Modifier.padding(start = 6.dp).size(14.dp))
                            }
                            Text(tr.artist, fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                        }
                        IconButton(onClick = { onOfflineWave(tr) }) { Icon(Icons.Default.Waves, "Offline", tint = AccentYellow) }
                        IconButton(enabled = isServerOnline, onClick = { onAiWave(tr) }) {
                            Icon(Icons.Default.AutoAwesome, "AI", tint = if (isServerOnline) OnlineGreen else OfflineGray)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WaveTab(
    waveMode: String, waveLabel: String, isServerOnline: Boolean, isLoadingAi: Boolean,
    aiQueue: List<LocalTrack>, onStartGeneralAi: () -> Unit, onStartGeneralOffline: () -> Unit, onStopWave: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Текущий режим волны", fontSize = 12.sp, color = TextSecondary)
                Text(waveLabel, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AccentYellow)
                if (waveMode != "NONE") {
                    OutlinedButton(onClick = onStopWave, modifier = Modifier.padding(top = 4.dp)) {
                        Text("Остановить волну", color = TextPrimary)
                    }
                }
            }
        }
        Button(
            enabled = isServerOnline && !isLoadingAi, onClick = onStartGeneralAi,
            modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = OnlineGreen, contentColor = Color.Black)
        ) {
            Icon(Icons.Default.AutoAwesome, null)
            Spacer(Modifier.width(8.dp))
            Text(if (isServerOnline) "Моя ИИ-волна по всей библиотеке" else "ИИ-волна (ПК офлайн)", fontWeight = FontWeight.Bold)
        }
        OutlinedButton(onClick = onStartGeneralOffline, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(12.dp)) {
            Icon(Icons.Default.Waves, null, tint = AccentYellow)
            Spacer(Modifier.width(8.dp))
            Text("Офлайн CLAP-волна по вкусу", color = AccentYellow, fontWeight = FontWeight.SemiBold)
        }
        if (aiQueue.isNotEmpty()) {
            Text("Далее в ИИ-очереди (${aiQueue.size}):", fontSize = 13.sp, color = TextSecondary)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(aiQueue.take(15)) { tr -> Text("• ${tr.artist} — ${tr.title}", fontSize = 13.sp, color = TextPrimary, maxLines = 1) }
            }
        }
    }
}

@Composable
fun PlayerTab(
    currentTrack: LocalTrack?, isPlaying: Boolean, positionMs: Long, durationMs: Long,
    shuffleEnabled: Boolean, repeatMode: Int, waveLabel: String?,
    onSeek: (Long) -> Unit, onToggleShuffle: () -> Unit, onToggleRepeat: () -> Unit,
    onPlayPause: () -> Unit, onPrev: () -> Unit, onNext: () -> Unit, onLike: () -> Unit, onDislike: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
        if (waveLabel != null) {
            Surface(shape = RoundedCornerShape(20.dp), color = CardDark) {
                Text(waveLabel, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), fontSize = 12.sp, color = AccentYellow)
            }
        } else Spacer(Modifier.height(16.dp))

        Surface(modifier = Modifier.size(200.dp), shape = RoundedCornerShape(24.dp), color = CardDark) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(84.dp), tint = AccentYellow) }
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
            IconButton(onClick = onNext) { Icon(Icons.Default.SkipNext, "Next", modifier = Modifier.size(34.dp), tint = TextPrimary) }
            IconButton(onClick = onToggleRepeat) {
                Icon(if (repeatMode == 2) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat", tint = if (repeatMode > 0) AccentYellow else TextSecondary)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
            OutlinedButton(onClick = onDislike, enabled = currentTrack != null) { Icon(Icons.Default.ThumbDown, null, tint = TextSecondary); Spacer(Modifier.width(6.dp)); Text("Не в тему", color = TextPrimary) }
            OutlinedButton(onClick = onLike, enabled = currentTrack != null) { Icon(Icons.Default.ThumbUp, null, tint = AccentYellow); Spacer(Modifier.width(6.dp)); Text("Нравится", color = AccentYellow) }
        }
    }
}
