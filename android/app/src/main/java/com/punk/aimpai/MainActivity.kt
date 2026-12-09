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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.navigationBarColor = android.graphics.Color.parseColor("#121316")
        window.statusBarColor = android.graphics.Color.parseColor("#121316")
        setContent {
            AshPlayerTheme {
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
    var selectedTab by remember { mutableIntStateOf(0) }
    var forYouResetTick by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var listFilter by remember { mutableIntStateOf(0) }
    var selectedArtist by remember { mutableStateOf<String?>(null) }
    var onlineResults by remember { mutableStateOf<List<OnlineSearchItem>>(emptyList()) }
    var isSearchingOnline by remember { mutableStateOf(false) }
    var currentTrack by remember { mutableStateOf<LocalTrack?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var shuffleEnabled by remember { mutableStateOf(false) }
    var repeatMode by remember { mutableIntStateOf(0) }

    var waveMode by remember { mutableStateOf("NONE") }
    var waveLabel by remember { mutableStateOf("Волна выключена") }
    var waveTargetVec by remember { mutableStateOf<FloatArray?>(null) }
    var waveSeedCyrillic by remember { mutableStateOf<Boolean?>(null) }
    var aiQueue by remember { mutableStateOf<List<LocalTrack>>(emptyList()) }
    var waveHistory by remember { mutableStateOf<List<LocalTrack>>(emptyList()) }
    var waveForwardStack by remember { mutableStateOf<List<LocalTrack>>(emptyList()) }
    var waveRecentIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var sessionPlayedIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var sessionLikedIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var sessionDislikedIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var isLoadingAi by remember { mutableStateOf(false) }
    var aiWaveSubMode by remember { mutableStateOf("general") }
    var aiWaveSeedId by remember { mutableStateOf<Int?>(null) }

    var showSyncDialog by remember { mutableStateOf(false) }
    var localUrl by remember { mutableStateOf(prefs.getString("server_url", "") ?: "") }
    var remoteUrl by remember { mutableStateOf(prefs.getString("remote_url", "") ?: "") }
    var syncToken by remember { mutableStateOf(prefs.getString("sync_token", "aimpai_local_secret_2026") ?: "") }
    var maxCacheMb by remember { mutableIntStateOf(prefs.getInt("max_cache_mb", 1500)) }
    var audioQuality by remember { mutableStateOf(prefs.getString("audio_quality", "high") ?: "high") }
    var preferPcAi by remember { mutableStateOf(prefs.getBoolean("prefer_pc_ai", false)) }
    var dailyPlaylists by remember { mutableStateOf(OfflinePlaylistEngine.loadOrGenerateOffline(context, tracks)) }
    var isLoadingPlaylists by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (dailyPlaylists.none { pl -> pl.tracks.any { !it.isPinned } }) {
            isLoadingPlaylists = true
            val enriched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { OfflinePlaylistEngine.generateAutonomousWithDiscoveries(context, db) }.getOrNull()
            }
            if (!enriched.isNullOrEmpty()) {
                tracks = db.getAllTracks()
                dailyPlaylists = enriched
            }
            isLoadingPlaylists = false
        }
    }
    var activeUrl by remember { mutableStateOf<String?>(null) }
    var isEngineRunning by remember { mutableStateOf(false) }
    var isEngineBusy by remember { mutableStateOf(false) }
    var bulkDownloadStatus by remember { mutableStateOf("") }
    var isPlayerSheetOpen by remember { mutableStateOf(false) }
    var isSyncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("") }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var playJob by remember { mutableStateOf<Job?>(null) }
    var isFetchingMoreQueue by remember { mutableStateOf(false) }
    var prefetchJob by remember { mutableStateOf<Job?>(null) }

    val isServerOnline = activeUrl != null
    val collectionTracks = remember(tracks) { tracks.filter { it.isPinned } }

    LaunchedEffect(Unit) {
        preferPcAi = false
        activeUrl = null
        isEngineRunning = false
    }

    fun startPlaybackFile(cand: LocalTrack, path: String, pushHistory: Boolean) {
        val ctrl = controller ?: return
        val f = File(path)
        if (!f.exists() || f.length() < 45000L) {
            db.deleteTrackById(cand.id)
            tracks = db.getAllTracks()
            return
        }
        ctrl.stop()
        ctrl.clearMediaItems()
        val item = MediaItem.Builder().setUri(Uri.fromFile(f))
            .setMediaMetadata(MediaMetadata.Builder().setTitle(cand.title).setArtist(cand.artist).build()).build()
        ctrl.setMediaItem(item); ctrl.prepare(); ctrl.play()
        db.touchTrack(cand.id); tracks = db.getAllTracks()
        currentTrack = tracks.find { it.id == cand.id } ?: cand
        waveRecentIds = waveRecentIds + cand.id
        if (pushHistory && waveHistory.lastOrNull()?.id != cand.id) waveHistory = waveHistory + cand
    }

    fun prefetchQueueHead(queueSnapshot: List<LocalTrack>) {
        val url = activeUrl ?: return
        val curId = currentTrack?.id
        val toPrefetch = queueSnapshot.filter { it.id != curId && !it.isDownloaded }.take(4)
        if (toPrefetch.isEmpty()) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            for (item in toPrefetch) {
                val fresh = db.getAllTracks().find { it.id == item.id } ?: item
                if (!fresh.isDownloaded) {
                    syncManager.downloadTrackToCache(url, syncToken, fresh, pin = fresh.isPinned, maxCacheMb = maxCacheMb)
                }
            }
            tracks = db.getAllTracks()
            val byId = tracks.associateBy { it.id }
            aiQueue = aiQueue.map { byId[it.id] ?: it }
        }
    }

    fun refillAiQueueIfNeeded(currentQueue: List<LocalTrack>) {
        if (waveMode != "AI_SERVER" || isFetchingMoreQueue || currentQueue.size > 8) return
        val url = activeUrl ?: return
        scope.launch {
            isFetchingMoreQueue = true
            val res = syncManager.fetchAiWave(url, syncToken, aiWaveSubMode, aiWaveSeedId, sessionLikedIds, sessionDislikedIds, waveRecentIds)
            res.onSuccess { (_, ids) ->
                if (ids.any { id -> tracks.none { it.id == id } }) {
                    syncManager.syncTempWaveTracks(url, syncToken)
                    tracks = db.getAllTracks()
                }
                val byId = tracks.associateBy { it.id }
                val existingIds = aiQueue.map { it.id }.toSet() + waveRecentIds
                val added = ids.mapNotNull { byId[it] }.filter { it.id !in existingIds }
                if (added.isNotEmpty()) {
                    val merged = aiQueue + added
                    aiQueue = merged
                    prefetchQueueHead(merged)
                }
            }
            isFetchingMoreQueue = false
        }
    }

    fun playTrack(cand: LocalTrack, pushHistory: Boolean = true) {
        playJob?.cancel()
        val latest = tracks.find { it.id == cand.id } ?: cand
        sessionPlayedIds = sessionPlayedIds + latest.id
        if (latest.isDownloaded && File(latest.localPath).exists()) {
            startPlaybackFile(latest, latest.localPath, pushHistory)
            prefetchQueueHead(aiQueue)
            refillAiQueueIfNeeded(aiQueue)
            return
        }
        val url = activeUrl ?: return
        currentTrack = latest
        waveRecentIds = waveRecentIds + latest.id; sessionPlayedIds = sessionPlayedIds + latest.id
        playJob = scope.launch {
            val savedPath = syncManager.downloadTrackToCache(url, syncToken, latest, pin = latest.isPinned, maxCacheMb = maxCacheMb)
            if (savedPath != null) {
                startPlaybackFile(latest, savedPath, pushHistory)
                prefetchQueueHead(aiQueue)
                refillAiQueueIfNeeded(aiQueue)
            } else {
                db.deleteTrackById(latest.id)
                tracks = db.getAllTracks()
            }
        }
    }

    fun startOfflineWave(cand: LocalTrack?) {
        ClapAnchorScorer.ensureLoaded(context)
        val pool = collectionTracks.filter { it.isDownloaded }.ifEmpty { tracks.filter { it.isDownloaded } }
        val start = cand?.takeIf { it.isDownloaded } ?: pool.randomOrNull() ?: return
        waveMode = if (cand != null) "OFFLINE_TRACK" else "OFFLINE_GENERAL"
        aiWaveSeedId = start.id
        waveSeedCyrillic = if (cand != null) WaveEngine.hasCyrillic("${cand.artist} ${cand.title}") else null
        aiQueue = emptyList(); waveForwardStack = emptyList(); waveHistory = listOf(start); waveRecentIds = setOf(start.id)
        if (currentTrack?.id != start.id) playTrack(start)
        scope.launch {
            val emb = start.embedding ?: if (start.localPath.isNotEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    OnnxAudioEmbedder.computeAndSave(context, db, start.id, start.localPath)
                }?.also { tracks = db.getAllTracks() }
            } else null
            waveTargetVec = emb?.let { WaveEngine.normalize(it) }
            val profTag = waveTargetVec?.let { ClapAnchorScorer.getFullProfile(it)?.let { p -> " [${p.genre.label} • ${p.mood.label}]" } } ?: ""
            waveLabel = if (cand != null) "Офлайн волна: ${cand.artist} — ${cand.title}$profTag" else "Офлайн волна по вкусу$profTag"
        }
    }

    fun startAiWave(mode: String, seed: LocalTrack? = null) {
        val url = if (preferPcAi) activeUrl else null
        if (url == null) {
            ClapAnchorScorer.ensureLoaded(context)
            val s = seed ?: currentTrack ?: collectionTracks.randomOrNull() ?: return
            waveMode = "AI_SERVER"; aiWaveSubMode = "track"; aiWaveSeedId = s.id
            waveLabel = "Эфир (анализ CLAP...): ${s.artist} — ${s.title}"
            waveSeedCyrillic = WaveEngine.hasCyrillic("${s.artist} ${s.title}")
            waveForwardStack = emptyList(); waveHistory = listOf(s); waveRecentIds = setOf(s.id)
            aiQueue = emptyList()
            if (currentTrack?.id != s.id) playTrack(s)
            scope.launch {
                isLoadingAi = true
                val emb = s.embedding ?: if (s.localPath.isNotEmpty()) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        OnnxAudioEmbedder.computeAndSave(context, db, s.id, s.localPath)
                    }?.also { tracks = db.getAllTracks() }
                } else null
                val seedTrack = if (emb != null) s.copy(embedding = emb) else s
                waveTargetVec = emb?.let { WaveEngine.normalize(it) }
                val profTag = waveTargetVec?.let { ClapAnchorScorer.getFullProfile(it)?.let { p -> " [${p.genre.label} • ${p.mood.label}]" } } ?: " [без CLAP]"
                waveLabel = "Эфир: ${s.artist} — ${s.title}$profTag"

                val ownPool = tracks.filter { it.isDownloaded && it.isPinned }.ifEmpty { collectionTracks.filter { it.isDownloaded } }
                val used = (waveRecentIds + sessionPlayedIds).toMutableSet()
                val ownBridge = mutableListOf<LocalTrack>()
                repeat(3) {
                    val pick = WaveEngine.pickNextTrack(waveTargetVec, ownPool, db.getAllDisliked(), used, (listOf(s.artist) + ownBridge.map { it.artist }), sessionDislikedIds, waveSeedCyrillic, emb)
                        ?: WaveEngine.pickNextTrack(waveTargetVec, ownPool, db.getAllDisliked(), setOf(s.id), listOf(s.artist), sessionDislikedIds, waveSeedCyrillic, emb)
                    if (pick != null) { ownBridge.add(pick); used.add(pick.id) }
                }
                aiQueue = ownBridge

                val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, seedTrack, waveRecentIds + sessionPlayedIds, limit = 2, targetVec = waveTargetVec)
                tracks = db.getAllTracks()
                if (batch.isNotEmpty()) {
                    val own = aiQueue.filter { it.isPinned }
                    aiQueue = own.take(2) + batch.take(2) + own.drop(2)
                }
                isLoadingAi = false
            }
            return
        }
        waveMode = "AI_SERVER"; aiWaveSubMode = mode; aiWaveSeedId = seed?.id
        waveLabel = if (seed != null) "ИИ-волна: ${seed.artist} — ${seed.title}" else "Моя ИИ-волна"
        waveForwardStack = emptyList(); waveHistory = if (seed != null) listOf(seed) else emptyList(); waveRecentIds = if (seed != null) setOf(seed.id) else emptySet(); aiQueue = emptyList()
        if (seed != null && currentTrack?.id != seed.id) playTrack(seed)
        scope.launch {
            isLoadingAi = true; isEngineRunning = true
            val res = syncManager.fetchAiWave(url, syncToken, mode, seed?.id, sessionLikedIds, sessionDislikedIds, emptySet())
            isLoadingAi = false
            res.onSuccess { (lbl, ids) ->
                waveLabel = lbl
                if (ids.any { id -> tracks.none { it.id == id } }) { syncManager.syncTempWaveTracks(url, syncToken); tracks = db.getAllTracks() }
                val byId = tracks.associateBy { it.id }
                val q = ids.mapNotNull { byId[it] }.filter { it.id != seed?.id }
                if (q.isNotEmpty()) {
                    if (seed != null) { aiQueue = q; prefetchQueueHead(q) } else { val rest = q.drop(1); aiQueue = rest; playTrack(q.first()); prefetchQueueHead(rest) }
                } else if (seed != null) {
                    val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, seed, waveRecentIds, limit = 5, targetVec = waveTargetVec)
                    tracks = db.getAllTracks()
                    if (batch.isNotEmpty()) aiQueue = batch else startOfflineWave(seed)
                }
            }.onFailure {
                val autoSeed = seed ?: currentTrack ?: collectionTracks.filter { it.isDownloaded }.randomOrNull()
                if (autoSeed != null) {
                    aiWaveSeedId = autoSeed.id
                    waveLabel = "Эфир: ${autoSeed.artist}"
                    val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, autoSeed, waveRecentIds, limit = 5, targetVec = waveTargetVec)
                    tracks = db.getAllTracks()
                    if (batch.isNotEmpty()) {
                        if (seed == null) { aiQueue = batch.drop(1); playTrack(batch.first()) } else { aiQueue = batch }
                    } else startOfflineWave(autoSeed)
                }
            }
        }
    }

    fun playNext(adaptPositive: Boolean = false) {
        val cur = currentTrack
        if (waveForwardStack.isNotEmpty()) {
            val fwd = waveForwardStack.first()
            waveForwardStack = waveForwardStack.drop(1)
            playTrack(fwd)
            return
        }
        if (cur != null && waveMode == "AI_SERVER") {
            val act = when {
                adaptPositive || (durationMs > 0L && positionMs > (durationMs * 3L) / 4L) -> "complete"
                positionMs in 2000L..19999L -> "skip"
                else -> null
            }
            if (act == "skip" && cur.embedding != null) {
                waveTargetVec = WaveEngine.repelNegative(waveTargetVec, cur.embedding, 0.24f)
            } else if (act == "complete" && cur.embedding != null) {
                waveTargetVec = WaveEngine.blendPositive(waveTargetVec, cur.embedding, 0.22f)
            }
            if (act != null) activeUrl?.let { u -> scope.launch { syncManager.sendFeedback(u, syncToken, cur.id, act) } }
        }
        if (repeatMode == 2 && cur != null) { playTrack(cur, false); return }
        if (waveMode == "PLAYLIST") {
            val pool = aiQueue
            if (pool.isEmpty()) return
            if (shuffleEnabled) {
                val cands = pool.filter { it.id != cur?.id }.ifEmpty { pool }
                playTrack(cands.random())
                return
            }
            val idx = pool.indexOfFirst { it.id == cur?.id }
            val nextIdx = if (idx >= 0 && idx + 1 < pool.size) idx + 1 else if (repeatMode == 1) 0 else -1
            if (nextIdx >= 0) playTrack(pool[nextIdx])
            return
        }
        if (waveMode == "AI_SERVER") {
            if (aiQueue.isNotEmpty()) {
                val nxt = aiQueue.first()
                val rest = aiQueue.drop(1)
                aiQueue = rest
                waveRecentIds = waveRecentIds + nxt.id
                sessionPlayedIds = (sessionPlayedIds + nxt.id).toList().takeLast(250).toSet(); prefs.edit().putString("wave_local_seen", sessionPlayedIds.joinToString(",")).apply()
                waveHistory = (waveHistory + nxt).takeLast(120)
                waveTargetVec = WaveEngine.blendPositive(waveTargetVec, nxt.embedding, 0.14f)
                playTrack(nxt)
                val seedTr = tracks.find { it.id == aiWaveSeedId } ?: nxt
                if (rest.none { !it.isPinned } && !isLoadingAi) {
                    scope.launch {
                        isLoadingAi = true
                        val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, seedTr, waveRecentIds + sessionPlayedIds, limit = 2, targetVec = waveTargetVec)
                        tracks = db.getAllTracks()
                        isLoadingAi = false
                        if (batch.isNotEmpty()) {
                            val fresh = batch.filter { it.id !in waveRecentIds && it.id !in sessionPlayedIds && aiQueue.none { q -> q.id == it.id } }.take(2)
                            aiQueue = aiQueue.take(2) + fresh + aiQueue.drop(2)
                        }
                    }
                }
                return
            }
            val url = if (preferPcAi) activeUrl else null
            if (url == null) {
                val seedTr = tracks.find { it.id == aiWaveSeedId } ?: cur
                val ownPool = collectionTracks.filter { it.isDownloaded }.ifEmpty { tracks.filter { it.isDownloaded && it.isPinned } }
                val used = (waveRecentIds + sessionPlayedIds).toMutableSet()
                val nextOwn = mutableListOf<LocalTrack>()
                repeat(3) {
                    val p = WaveEngine.pickNextTrack(waveTargetVec ?: cur?.embedding, ownPool, db.getAllDisliked(), used, (waveHistory.takeLast(10).map { it.artist } + nextOwn.map { it.artist }), sessionDislikedIds, waveSeedCyrillic, seedTr?.embedding)
                        ?: WaveEngine.pickNextTrack(waveTargetVec ?: cur?.embedding, ownPool, db.getAllDisliked(), setOfNotNull(cur?.id), emptyList(), sessionDislikedIds, waveSeedCyrillic, seedTr?.embedding)
                    if (p != null) { nextOwn.add(p); used.add(p.id) }
                }
                if (nextOwn.isNotEmpty()) {
                    val first = nextOwn.first()
                    waveRecentIds = waveRecentIds + first.id
                    sessionPlayedIds = (sessionPlayedIds + first.id).toList().takeLast(250).toSet(); prefs.edit().putString("wave_local_seen", sessionPlayedIds.joinToString(",")).apply()
                    waveHistory = (waveHistory + first).takeLast(60)
                    waveTargetVec = WaveEngine.blendPositive(waveTargetVec, first.embedding, 0.14f)
                    aiQueue = nextOwn.drop(1)
                    playTrack(first)
                }
                if (seedTr != null && !isLoadingAi) {
                    scope.launch {
                        isLoadingAi = true
                        val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, seedTr, waveRecentIds + sessionPlayedIds, limit = 2, targetVec = waveTargetVec)
                        tracks = db.getAllTracks()
                        isLoadingAi = false
                        if (batch.isNotEmpty()) {
                            val fresh = batch.filter { it.id !in waveRecentIds && it.id !in sessionPlayedIds && aiQueue.none { q -> q.id == it.id } }.take(2)
                            aiQueue = aiQueue.take(2) + fresh + aiQueue.drop(2)
                        }
                    }
                }
                return
            }
            scope.launch {
                isLoadingAi = true
                val res = syncManager.fetchAiWave(url, syncToken, aiWaveSubMode, aiWaveSeedId, sessionLikedIds, sessionDislikedIds, waveRecentIds)
                res.onSuccess { (_, ids) ->
                    if (ids.any { id -> tracks.none { it.id == id } }) { syncManager.syncTempWaveTracks(url, syncToken); tracks = db.getAllTracks() }
                    val byId = tracks.associateBy { it.id }
                    val q = ids.mapNotNull { byId[it] }.filter { it.id !in waveRecentIds }
                    if (q.isNotEmpty()) {
                        aiQueue = q.drop(1)
                        playTrack(q.first())
                    } else {
                        ClapAnchorScorer.ensureLoaded(context)
                        val seedEmb = tracks.find { it.id == aiWaveSeedId }?.embedding
                        val fb = WaveEngine.pickNextTrack(waveTargetVec, collectionTracks.ifEmpty { tracks }, db.getAllDisliked(), waveRecentIds, waveHistory.map { it.artist }, sessionDislikedIds, waveSeedCyrillic, seedEmb)
                        if (fb != null) playTrack(fb)
                    }
                }
                isLoadingAi = false
            }
            return
        }
        if (waveMode.startsWith("OFFLINE")) {
            val pool = collectionTracks.ifEmpty { tracks }
            ClapAnchorScorer.ensureLoaded(context)
            val seedEmb = tracks.find { it.id == aiWaveSeedId }?.embedding
            val nxt = WaveEngine.pickNextTrack(waveTargetVec, pool, db.getAllDisliked(), waveRecentIds, waveHistory.map { it.artist }, sessionDislikedIds, waveSeedCyrillic, seedEmb)
            if (nxt != null) { playTrack(nxt); return }
        }
        val pool = if (waveMode == "PLAYLIST" && aiQueue.isNotEmpty()) aiQueue else if (isServerOnline) collectionTracks else collectionTracks.filter { it.isDownloaded }
        if (pool.isEmpty()) return
        if (shuffleEnabled) { playTrack(pool.random()); return }
        val idx = pool.indexOfFirst { it.id == cur?.id }
        val nextIdx = if (idx >= 0 && idx + 1 < pool.size) idx + 1 else if (repeatMode == 1) 0 else -1
        if (nextIdx >= 0) playTrack(pool[nextIdx])
    }

    fun playPrev() {
        if (positionMs > 3000L) { controller?.seekTo(0L); return }
        if (waveHistory.size > 1) { currentTrack?.let { c -> waveForwardStack = listOf(c) + waveForwardStack }; val prev = waveHistory[waveHistory.size - 2]; waveHistory = waveHistory.dropLast(1); playTrack(prev, false); return }
        val pool = if (isServerOnline) collectionTracks else collectionTracks.filter { it.isDownloaded }
        val idx = pool.indexOfFirst { it.id == currentTrack?.id }
        if (idx > 0) playTrack(pool[idx - 1], false)
    }

    fun onLike() {
        val t = currentTrack ?: return
        if (t.isPinned) {
            scope.launch {
                syncManager.unlikeAndRemoveTrack(activeUrl, syncToken, t)
                tracks = db.getAllTracks()
                currentTrack = tracks.find { it.id == t.id } ?: t.copy(isPinned = false, localPath = "")
                sessionLikedIds = sessionLikedIds - t.id
            }
            return
        }
        db.adjustTrackWeight(t.id, 0.35f, pinOnLike = true); tracks = db.getAllTracks(); currentTrack = tracks.find { it.id == t.id }
        sessionLikedIds = sessionLikedIds + t.id; sessionDislikedIds = sessionDislikedIds - t.id
        waveTargetVec = WaveEngine.blendPositive(waveTargetVec, t.embedding, 0.35f)
        activeUrl?.let { url -> scope.launch {
            syncManager.sendFeedback(url, syncToken, t.id, "like")
            if (t.id >= 1_000_000) {
                syncManager.syncCatalogWithPc(url, syncToken) { }
                tracks = db.getAllTracks()
                val promoted = tracks.find { it.id < 1_000_000 && it.artist.equals(t.artist, true) && it.title.equals(t.title, true) }
                if (promoted != null) {
                    if (!promoted.isDownloaded) syncManager.downloadTrackToCache(url, syncToken, promoted, pin = true, maxCacheMb = maxCacheMb)
                    tracks = db.getAllTracks()
                    currentTrack = tracks.find { it.id == promoted.id } ?: promoted
                }
            } else if (!t.isDownloaded) {
                syncManager.downloadTrackToCache(url, syncToken, t, pin = true, maxCacheMb = maxCacheMb)
                tracks = db.getAllTracks()
                currentTrack = tracks.find { it.id == t.id }
            }
        } }
    }

    fun onDislike() {
        val t = currentTrack ?: return
        if (t.isPinned) return
        controller?.pause()
        val oldIdx = aiQueue.indexOfFirst { it.id == t.id }
        val nextFromQueue = if (oldIdx >= 0 && oldIdx + 1 < aiQueue.size) aiQueue[oldIdx + 1] else aiQueue.firstOrNull { it.id != t.id }
        db.deleteTrackById(t.id)
        tracks = db.getAllTracks()
        dailyPlaylists = dailyPlaylists.map { pl -> pl.copy(tracks = pl.tracks.filter { it.id != t.id }) }
        OfflinePlaylistEngine.saveCachedPlaylists(context, dailyPlaylists)
        sessionDislikedIds = sessionDislikedIds + t.id; sessionLikedIds = sessionLikedIds - t.id
        waveTargetVec = WaveEngine.repelNegative(waveTargetVec, t.embedding, 0.32f)
        aiQueue = aiQueue.filter { it.id != t.id }
        activeUrl?.let { url -> scope.launch { syncManager.sendFeedback(url, syncToken, t.id, "dislike") } }
        if (waveMode == "PLAYLIST") {
            if (nextFromQueue != null) playTrack(nextFromQueue) else { currentTrack = null; controller?.stop() }
        } else {
            currentTrack = null
            playNext(false)
        }
    }

    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            val ctrl = future.get(); controller = ctrl
            ctrl.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) durationMs = ctrl.duration.coerceAtLeast(0L)
                    else if (state == Player.STATE_ENDED) playNext(true)
                }
            })
        }, MoreExecutors.directExecutor()); onDispose { MediaController.releaseFuture(future) }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) { positionMs = controller?.currentPosition ?: 0L; durationMs = (controller?.duration ?: 0L).coerceAtLeast(0L); delay(400L) }
    }

    val (cacheMb, pinnedMb) = remember(tracks) { syncManager.getCacheStatsMb() }
    val saveAllToCache = { activeUrl?.let { u -> scope.launch { syncManager.saveAllCollectionToCache(u, syncToken) { bulkDownloadStatus = it }; tracks = db.getAllTracks() } } }
    val downloadAllToMusic = { scope.launch { syncManager.downloadAllToPublicMusic(activeUrl, syncToken) { bulkDownloadStatus = it } } }

    @OptIn(ExperimentalMaterial3Api::class)
    if (isPlayerSheetOpen && currentTrack != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { isPlayerSheetOpen = false }, sheetState = sheetState, containerColor = BgDark, dragHandle = null) {
            PlayerSheetContent(
                currentTrack, isPlaying, positionMs, durationMs, shuffleEnabled, repeatMode,
                if (waveMode == "NONE") null else waveLabel, isServerOnline, isLoadingAi, activeUrl, syncToken,
                { isPlayerSheetOpen = false }, { controller?.seekTo(it) },
                { shuffleEnabled = !shuffleEnabled }, { repeatMode = (repeatMode + 1) % 3 },
                { if (isPlaying) controller?.pause() else controller?.play() }, { playPrev() }, { playNext(false) },
                { onLike() }, { onDislike() }, { currentTrack?.let { startOfflineWave(it) } }, { currentTrack?.let { startAiWave("track", it) } }
            )
        }
    }

    Scaffold(
        topBar = {
            Row(Modifier.fillMaxWidth().background(BgDark).padding(horizontal = 14.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("AshFM (${collectionTracks.size})", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = AccentYellow)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val dotColor = OnlineGreen
                        val statusText = "Автономный эфир • Локальный ИИ (CLAP)" 
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                        Spacer(Modifier.width(6.dp))
                        Text(statusText, fontSize = 11.sp, color = dotColor)
                    }
                }
                IconButton(onClick = { selectedTab = if (selectedTab == 3) 0 else 3 }) { Icon(if (selectedTab == 3) Icons.Default.Close else Icons.Default.Tune, "Настройки", tint = AccentYellow) }
            }
        },
        bottomBar = {
            Column(Modifier.background(BgDark)) {
                if (currentTrack != null) {
                    val curInCol = currentTrack!!.isPinned
                    Surface(color = CardDark, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).clickable { isPlayerSheetOpen = true }) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(currentTrack!!.title, fontWeight = FontWeight.Bold, color = AccentYellow, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(currentTrack!!.artist, fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                            }
                            IconButton(onClick = { onDislike() }, enabled = !curInCol) { Icon(Icons.Default.Block, "Dislike", tint = if (curInCol) OfflineGray.copy(alpha = 0.35f) else TextSecondary) }
                            IconButton(onClick = { if (isPlaying) controller?.pause() else controller?.play() }) { Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play", tint = AccentYellow) }
                            IconButton(onClick = { playNext(false) }) { Icon(Icons.Default.SkipNext, "Next", tint = TextPrimary) }
                        }
                    }
                }
                NavigationBar(containerColor = BgDark, tonalElevation = 0.dp) {
                    NavigationBarItem(selected = selectedTab == 0, onClick = { selectedTab = 0 }, icon = { Icon(Icons.Default.Album, null) }, label = { Text("Треки", fontSize = 10.sp) })
                    NavigationBarItem(selected = selectedTab == 1, onClick = { selectedTab = 1 }, icon = { Icon(Icons.Default.Headphones, null) }, label = { Text("Артисты", fontSize = 10.sp) })
                    NavigationBarItem(selected = selectedTab == 4, onClick = { if (selectedTab == 4) forYouResetTick++; selectedTab = 4 }, icon = { Icon(Icons.Default.Radio, null) }, label = { Text("Для тебя", fontSize = 10.sp) })
                }
            }
        }
    ) { pad ->
        Box(Modifier.fillMaxSize().background(BgDark).padding(pad)) {
            when (selectedTab) {
                0 -> TracksTab(tracks, searchQuery, { searchQuery = it }, listFilter, { listFilter = it }, selectedArtist, { selectedArtist = it },
                    onlineResults, isSearchingOnline,
                    { scope.launch { isSearchingOnline = true; onlineResults = syncManager.searchOnline(if (preferPcAi) activeUrl else null, syncToken, searchQuery); isSearchingOnline = false } },
                    { item, save -> scope.launch { isSearchingOnline = true; val tid = syncManager.addAndDownloadOnlineTrack(if (preferPcAi) activeUrl else null, syncToken, item, save, maxCacheMb); tracks = db.getAllTracks(); isSearchingOnline = false; if (tid != null) { tracks.find { it.id == tid }?.let { waveMode = "NONE"; playTrack(it) }; if (save) listFilter = 0 } } },
                    currentTrack, isServerOnline, bulkDownloadStatus, { saveAllToCache() }, { downloadAllToMusic() },
                    { waveMode = "NONE"; playTrack(it) }, { startOfflineWave(it) }, { startAiWave("track", it) },
                    { tr -> scope.launch { syncManager.unlikeAndRemoveTrack(activeUrl, syncToken, tr); tracks = db.getAllTracks(); if (currentTrack?.id == tr.id) currentTrack = tracks.find { it.id == tr.id } } },
                    { tr -> scope.launch { bulkDownloadStatus = "Скачивание: ${tr.title}..."; val ok = syncManager.exportTrackToPublicMusic(activeUrl, syncToken, tr); bulkDownloadStatus = if (ok) "Скачано в Music/AimpAI: ${tr.title}" else "Не удалось скачать" } })
                4 -> ForYouTab(dailyPlaylists, isLoadingPlaylists, forYouResetTick,
                    { scope.launch { isLoadingPlaylists = true; val u = if (preferPcAi) activeUrl else null; val res = if (u != null) syncManager.fetchDailyPlaylists(u, syncToken, true) else emptyList(); tracks = db.getAllTracks(); dailyPlaylists = res.ifEmpty {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                runCatching { OfflinePlaylistEngine.generateAutonomousWithDiscoveries(context, db) }
                                    .getOrElse { OfflinePlaylistEngine.loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true) }
                            }
                        }
                        tracks = db.getAllTracks(); isLoadingPlaylists = false } },
                    { pl, startTr -> if (pl.tracks.isNotEmpty()) { waveMode = "PLAYLIST"; waveLabel = pl.title; aiQueue = pl.tracks; val first = startTr ?: pl.tracks.first(); playTrack(first); prefetchQueueHead(pl.tracks) } })
                1 -> ArtistsTab(tracks, isServerOnline,
                    { art -> selectedArtist = art; listFilter = 0; selectedTab = 0 },
                    { tr -> startAiWave("track", tr) })
                2 -> WaveTab(waveMode, waveLabel, isServerOnline, isEngineRunning, isEngineBusy,
                    { en -> activeUrl?.let { u -> scope.launch { isEngineBusy = true; isEngineRunning = en; val ok = syncManager.setAiEngineState(u, syncToken, en); isEngineRunning = ok; delay(1200L); isEngineBusy = false } } },
                    isLoadingAi, aiQueue, cacheMb, pinnedMb, maxCacheMb, bulkDownloadStatus,
                    { mb -> maxCacheMb = mb; prefs.edit().putInt("max_cache_mb", mb).apply(); syncManager.enforceCacheLimit(mb); tracks = db.getAllTracks() },
                    { syncManager.enforceCacheLimit(0); tracks = db.getAllTracks() }, { saveAllToCache() }, { downloadAllToMusic() },
                    { startAiWave("general") }, { startOfflineWave(null) },
                    { waveMode = "NONE"; waveLabel = "Волна выключена"; aiQueue = emptyList(); activeUrl?.let { u -> scope.launch { isEngineBusy = true; isEngineRunning = syncManager.setAiEngineState(u, syncToken, false); isEngineBusy = false } } })
                3 -> SettingsTab(preferPcAi, { preferPcAi = it; prefs.edit().putBoolean("prefer_pc_ai", it).apply() }, isEngineRunning, isEngineBusy, { en -> activeUrl?.let { u -> scope.launch { isEngineBusy = true; isEngineRunning = en; val ok = syncManager.setAiEngineState(u, syncToken, en); isEngineRunning = ok; delay(1200L); isEngineBusy = false } } },
                    localUrl, { localUrl = it }, remoteUrl, { remoteUrl = it }, syncToken, { syncToken = it },
                    isSyncing, syncStatus, {
                        prefs.edit().putString("server_url", localUrl).putString("remote_url", remoteUrl).putString("sync_token", syncToken).apply()
                        scope.launch {
                            isSyncing = true
                            val res = syncManager.resolveActiveUrl(localUrl, remoteUrl)
                            val wasOff = activeUrl == null; activeUrl = res?.first; if (preferPcAi && wasOff && activeUrl != null && dailyPlaylists.isEmpty()) { scope.launch { dailyPlaylists = syncManager.fetchDailyPlaylists(activeUrl!!, syncToken); tracks = db.getAllTracks() } }; isEngineRunning = res?.second ?: false
                            syncStatus = if (activeUrl == null) "Сервер недоступен" else {
                                val pend = (prefs.getString("pending_pc_imports", "") ?: "").split(";;").filter { it.isNotBlank() }
                                if (pend.isNotEmpty()) {
                                    pend.forEach { pair -> val parts = pair.split("|"); if (parts.size == 2) syncManager.addAndDownloadOnlineTrack(activeUrl!!, syncToken, OnlineSearchItem(parts[0], parts[1], ""), true, maxCacheMb) }
                                    prefs.edit().remove("pending_pc_imports").apply()
                                }
                                syncManager.syncCatalogWithPc(activeUrl!!, syncToken) { syncStatus = it }.getOrElse { "Ошибка: ${it.message}" }
                            }
                            tracks = db.getAllTracks(); isSyncing = false
                        }
                    },
                    audioQuality, { q -> audioQuality = q; prefs.edit().putString("audio_quality", q).apply() },
                    cacheMb, pinnedMb, maxCacheMb, bulkDownloadStatus, isServerOnline,
                    { mb -> maxCacheMb = mb; prefs.edit().putInt("max_cache_mb", mb).apply(); syncManager.enforceCacheLimit(mb); tracks = db.getAllTracks() },
                    { syncManager.enforceCacheLimit(0); tracks = db.getAllTracks() }, { saveAllToCache() }, { downloadAllToMusic() },
                    {
                        val wasWave = waveMode != "NONE" && waveMode != "PLAYLIST"
                        val prevMode = waveMode; val prevSub = aiWaveSubMode
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            prefs.edit().remove("cached_playlists_json").apply()
                            db.getAllTracks().filter { !it.isPinned }.forEach {
                                if (it.localPath.isNotBlank()) java.io.File(it.localPath).delete()
                                db.deleteTrackById(it.id)
                            }
                            java.io.File(context.filesDir, "music_cache").listFiles()?.filter { it.name.startsWith("standalone_") }?.forEach { it.delete() }
                            val freshTracks = db.getAllTracks()
                            val freshPlaylists = OfflinePlaylistEngine.generateAutonomousWithDiscoveries(context, db)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                sessionPlayedIds = emptySet(); sessionLikedIds = emptySet(); sessionDislikedIds = emptySet()
                                waveRecentIds = emptySet(); waveHistory = emptyList(); waveForwardStack = emptyList(); aiQueue = emptyList()
                                waveTargetVec = null; waveSeedCyrillic = null
                                waveMode = "NONE"; waveLabel = ""
                                tracks = freshTracks
                                dailyPlaylists = freshPlaylists
                                forYouResetTick += 1
                                bulkDownloadStatus = "Сброс: ${MobileAiCurator.lastDebugInfo}"
                                if (wasWave) {
                                    if (prevMode.startsWith("OFFLINE")) startOfflineWave(null) else startAiWave(prevSub, null)
                                }
                            }
                        }
                    }
                )
            }
        }
    }
}
