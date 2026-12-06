package com.punk.aimpai

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private val BgDark = Color(0xFF16181D)
private val CardDark = Color(0xFF21242C)
private val AccentYellow = Color(0xFFF5C518)
private val TextPrimary = Color(0xFFF0F2F5)
private val TextSecondary = Color(0xFF9AA0A6)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDark,
                    surface = CardDark,
                    primary = AccentYellow,
                    onPrimary = Color.Black,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary
                )
            ) {
                AimpMobileApp()
            }
        }
    }
}

@Composable
fun AimpMobileApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { LocalDatabase(context) }
    val syncManager = remember { SyncManager(context, db) }
    val prefs = remember { context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE) }

    var tracks by remember { mutableStateOf(db.getAllTracks()) }
    var searchQuery by remember { mutableStateOf("") }
    var currentTrack by remember { mutableStateOf<LocalTrack?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    var waveSeed by remember { mutableStateOf<LocalTrack?>(null) }
    var waveHistory by remember { mutableStateOf(mutableListOf<LocalTrack>()) }
    var waveRecentIds by remember { mutableStateOf(mutableSetOf<Int>()) }

    var showSyncDialog by remember { mutableStateOf(false) }
    var serverUrl by remember { mutableStateOf(prefs.getString("server_url", "http://192.168.1.100:8765") ?: "") }
    var syncToken by remember { mutableStateOf(prefs.getString("sync_token", "aimpai_local_secret_2026") ?: "") }
    var isSyncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("") }

    var controller by remember { mutableStateOf<MediaController?>(null) }

    fun playSingleTrack(track: LocalTrack) {
        val ctrl = controller ?: return
        val file = File(track.localPath)
        if (!file.exists()) return
        val item = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .build()
            )
            .build()
        ctrl.setMediaItem(item)
        ctrl.prepare()
        ctrl.play()
        currentTrack = track
    }

    fun playNextInWave() {
        val seed = waveSeed ?: return
        val next = WaveEngine.pickNextTrackForSeed(seed, tracks, db.getAllDisliked(), waveRecentIds)
        if (next != null) {
            waveRecentIds.add(next.id)
            waveHistory.add(next)
            playSingleTrack(next)
        }
    }

    fun startTrackWave(seed: LocalTrack) {
        waveSeed = seed
        waveHistory = mutableListOf(seed)
        waveRecentIds = mutableSetOf(seed.id)
        playSingleTrack(seed)
    }

    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            val ctrl = future.get()
            controller = ctrl
            ctrl.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) {
                        durationMs = ctrl.duration.coerceAtLeast(0L)
                    } else if (state == Player.STATE_ENDED) {
                        if (waveSeed != null) {
                            playNextInWave()
                        } else if (tracks.isNotEmpty()) {
                            val idx = tracks.indexOfFirst { it.id == currentTrack?.id }
                            val nextIdx = if (idx >= 0 && idx + 1 < tracks.size) idx + 1 else 0
                            playSingleTrack(tracks[nextIdx])
                        }
                    }
                }
            })
        }, MoreExecutors.directExecutor())

        onDispose {
            MediaController.releaseFuture(future)
        }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            positionMs = controller?.currentPosition ?: 0L
            durationMs = (controller?.duration ?: 0L).coerceAtLeast(0L)
            delay(500)
        }
    }

    val filteredTracks = remember(tracks, searchQuery) {
        if (searchQuery.isBlank()) tracks
        else tracks.filter {
            it.artist.contains(searchQuery, ignoreCase = true) ||
            it.title.contains(searchQuery, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            Column(modifier = Modifier.background(BgDark).padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "AimpAI Mobile (${tracks.size})",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = AccentYellow
                    )
                    IconButton(onClick = { showSyncDialog = true }) {
                        Icon(Icons.Default.Sync, contentDescription = "Синхронизация", tint = AccentYellow)
                    }
                }
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Поиск трека или исполнителя...", color = TextSecondary) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp)
                )
                if (waveSeed != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .background(CardDark, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "🌊 Волна: ${waveSeed!!.artist} - ${waveSeed!!.title}",
                            color = AccentYellow,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { waveSeed = null }) {
                            Text("Стоп", color = Color.Red, fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (currentTrack != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(CardDark)
                        .padding(12.dp)
                ) {
                    Text(
                        text = "${currentTrack!!.artist} — ${currentTrack!!.title}",
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (durationMs > 0) {
                        Slider(
                            value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                            onValueChange = { controller?.seekTo(it.toLong()) },
                            valueRange = 0f..durationMs.toFloat(),
                            colors = SliderDefaults.colors(thumbColor = AccentYellow, activeTrackColor = AccentYellow)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            if (waveSeed != null && waveHistory.size > 1) {
                                waveHistory.removeLastOrNull()
                                waveHistory.lastOrNull()?.let { playSingleTrack(it) }
                            } else {
                                val idx = tracks.indexOfFirst { it.id == currentTrack?.id }
                                if (idx > 0) playSingleTrack(tracks[idx - 1])
                            }
                        }) {
                            Icon(Icons.Default.SkipPrevious, contentDescription = "Назад", tint = TextPrimary)
                        }
                        IconButton(onClick = {
                            if (isPlaying) controller?.pause() else controller?.play()
                        }) {
                            Icon(
                                if (isPlaying) Icons.Default.PauseCircle else Icons.Default.PlayCircle,
                                contentDescription = "Пауза/Пуск",
                                tint = AccentYellow,
                                modifier = Modifier.size(44.dp)
                            )
                        }
                        IconButton(onClick = {
                            if (waveSeed != null) {
                                playNextInWave()
                            } else {
                                val idx = tracks.indexOfFirst { it.id == currentTrack?.id }
                                if (idx >= 0 && idx + 1 < tracks.size) playSingleTrack(tracks[idx + 1])
                            }
                        }) {
                            Icon(Icons.Default.SkipNext, contentDescription = "Вперёд", tint = TextPrimary)
                        }
                        IconButton(onClick = { currentTrack?.let { startTrackWave(it) } }) {
                            Icon(
                                Icons.Default.Waves,
                                contentDescription = "Волна по треку",
                                tint = if (waveSeed?.id == currentTrack?.id) AccentYellow else TextSecondary
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        if (filteredTracks.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Библиотека пуста.\nНажмите ↻ сверху для синхронизации с ПК.",
                    color = TextSecondary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).background(BgDark)
            ) {
                items(filteredTracks, key = { it.id }) { track ->
                    val isCurrent = track.id == currentTrack?.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                waveSeed = null
                                playSingleTrack(track)
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = track.title,
                                color = if (isCurrent) AccentYellow else TextPrimary,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = track.artist,
                                color = TextSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { startTrackWave(track) }) {
                            Icon(
                                Icons.Default.Waves,
                                contentDescription = "Волна по треку",
                                tint = if (waveSeed?.id == track.id) AccentYellow else TextSecondary
                            )
                        }
                    }
                    HorizontalDivider(color = CardDark, thickness = 1.dp)
                }
            }
        }
    }

    if (showSyncDialog) {
        AlertDialog(
            onDismissRequest = { if (!isSyncing) showSyncDialog = false },
            title = { Text("Синхронизация с ПК", color = AccentYellow) },
            text = {
                Column {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Адрес ПК (Wi-Fi или Tailscale)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = syncToken,
                        onValueChange = { syncToken = it },
                        label = { Text("Токен (X-Sync-Token)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (syncStatus.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(syncStatus, color = TextPrimary, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !isSyncing,
                    onClick = {
                        prefs.edit()
                            .putString("server_url", serverUrl)
                            .putString("sync_token", syncToken)
                            .apply()
                        isSyncing = true
                        scope.launch {
                            val res = syncManager.syncWithPc(serverUrl, syncToken) { msg ->
                                syncStatus = msg
                            }
                            syncStatus = res.getOrElse { "Ошибка: ${it.message}" }
                            tracks = db.getAllTracks()
                            isSyncing = false
                        }
                    }
                ) {
                    Text(if (isSyncing) "Загрузка..." else "Обновить")
                }
            },
            dismissButton = {
                TextButton(enabled = !isSyncing, onClick = { showSyncDialog = false }) {
                    Text("Закрыть")
                }
            }
        )
    }
}
