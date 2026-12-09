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
    var aiDiscoveryPool by remember { mutableStateOf<List<LocalTrack>>(emptyList()) }
    var ownSinceAi by remember { mutableIntStateOf(0) }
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
    var playlistJob by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(Unit) {
        waveMode = "NONE"; waveLabel = "Волна выключена"
        aiQueue = emptyList(); aiDiscoveryPool = emptyList(); ownSinceAi = 0
        waveHistory = emptyList(); waveForwardStack = emptyList(); waveRecentIds = emptySet()
        waveTargetVec = null; waveSeedCyrillic = null
        AiDiagLog.log("СИСТЕМА", "Старт v1.5.0 (${DeviceProfile.get(context).deviceLabel})")
        MidnightPlaylistWorker.scheduleNextMidnightMsk(context)
        if (OfflinePlaylistEngine.shouldRefreshDailyMsk(context)) {
            playlistJob = scope.launch {
                kotlinx.coroutines.delay(1500L)
                if (waveMode != "NONE") return@launch
                isLoadingPlaylists = true
                val enriched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { OfflinePlaylistEngine.generateAutonomousWithDiscoveries(context, db) }.getOrNull()
                }
                if (!enriched.isNullOrEmpty() && waveMode == "NONE") {
                    tracks = db.getAllTracks()
                    dailyPlaylists = enriched
                }
                isLoadingPlaylists = false
            }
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
    var waveJob by remember { mutableStateOf<Job?>(null) }
    var isFetchingMoreQueue by remember { mutableStateOf(false) }
    var prefetchJob by remember { mutableStateOf<Job?>(null) }

    val isServerOnline = activeUrl != null
    val collectionTracks = remember(tracks) { tracks.filter { it.isPinned } }

    LaunchedEffect(Unit) {
        if (!prefs.getBoolean("migrated_v140", false)) {
            prefs.edit().remove("cached_playlists_json").putBoolean("migrated_v140", true).apply()
            dailyPlaylists = emptyList()
        }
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
        val ratio = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0.1f, 1f) else 1f
        OfflinePlaylistEngine.recordPlay(context, db, cand.id, ratio)
        if (cand.isPinned) db.adjustTrackWeight(cand.id, 0.04f, pinOnLike = false)
        tracks = db.getAllTracks()
        val resolved = tracks.find { it.id == cand.id } ?: cand
        currentTrack = resolved
        if (waveMode != "NONE" && !resolved.isPinned) {
            waveLabel = "✨ ИИ-находка: ${resolved.artist} — ${resolved.title}"
        }
        waveRecentIds = waveRecentIds + cand.id
        if (pushHistory && waveMode != "NONE" && waveHistory.lastOrNull()?.id != cand.id) waveHistory = waveHistory + cand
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
        if (waveMode != "AI_SERVER" || isFetchingMoreQueue || isLoadingAi || aiDiscoveryPool.size >= 2) return
        val url = if (preferPcAi) activeUrl else null
        if (url == null) {
            scope.launch {
                isFetchingMoreQueue = true
                try {
                    val seed = tracks.find { it.id == aiWaveSeedId } ?: waveHistory.firstOrNull() ?: currentTrack
                    if (seed != null) {
                        val freshTracks = db.getAllTracks()
                        tracks = freshTracks
                        val ownPool = freshTracks.filter { it.isDownloaded && it.isPinned }.ifEmpty { freshTracks.filter { it.isDownloaded } }
                        val used = (waveRecentIds + sessionPlayedIds + aiQueue.map { it.id }).toMutableSet()
                        val ownNext = mutableListOf<LocalTrack>()
                        repeat(3) {
                            val pk = WaveEngine.pickNextTrack(waveTargetVec, ownPool, db.getAllDisliked(), used, (listOf(seed.artist) + ownNext.map { it.artist }), sessionDislikedIds, waveSeedCyrillic, waveTargetVec)
                            if (pk != null) { ownNext.add(pk); used.add(pk.id) }
                        }
                        val batch = MobileAiCurator.buildAutonomousWaveBatch(context, okhttp3.OkHttpClient(), db, seed, used, limit = 3, targetVec = waveTargetVec, logSource = "ВОЛНА-ОНЛАЙН")
                        tracks = db.getAllTracks()
                        val merged = (aiQueue + ownNext.take(2) + batch + ownNext.drop(2)).distinctBy { it.id }
                        if (merged.size > aiQueue.size) aiQueue = merged
                    }
                } catch (_: Throwable) {}
                isFetchingMoreQueue = false
            }
            return
        }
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
        val url = if (preferPcAi) activeUrl else null
        if (url == null) {
            currentTrack = latest
            waveRecentIds = waveRecentIds + latest.id; sessionPlayedIds = sessionPlayedIds + latest.id
            playJob = scope.launch {
                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val client = okhttp3.OkHttpClient()
                    val found = StandaloneFetcher.searchStandalone(client, "${latest.artist} ${latest.title}").firstOrNull()
                    if (found != null) StandaloneFetcher.downloadStandalone(context, client, db, found, saveToMain = latest.isPinned) else null
                }
                tracks = db.getAllTracks()
                val dl = res?.let { id -> tracks.find { it.id == id } } ?: tracks.find { it.artist.equals(latest.artist, true) && it.title.equals(latest.title, true) && it.isDownloaded }
                if (dl != null && File(dl.localPath).exists()) {
                    startPlaybackFile(dl, dl.localPath, pushHistory)
                    prefetchQueueHead(aiQueue)
                    refillAiQueueIfNeeded(aiQueue)
                }
            }
            return
        }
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

    fun resetWaveRuntime() {
        waveJob?.cancel()
        isLoadingAi = false
        isFetchingMoreQueue = false
        aiQueue = emptyList()
        aiDiscoveryPool = emptyList()
        ownSinceAi = 0
        waveForwardStack = emptyList()
        waveHistory = emptyList()
        waveRecentIds = emptySet()
        waveTargetVec = null
        waveSeedCyrillic = null
    }

    fun startOfflineWave(cand: LocalTrack?) {
        resetWaveRuntime()
        ClapAnchorScorer.ensureLoaded(context)
        tracks = db.getAllTracks()
        val pool = tracks.filter { it.isDownloaded && it.isPinned }.ifEmpty { tracks.filter { it.isDownloaded } }
        val start = cand?.takeIf { it.isDownloaded }
            ?: pool.filter { it.tasteWeight > 1.05f || it.playCount > 0 }.shuffled().firstOrNull()
            ?: pool.randomOrNull() ?: return
        waveMode = if (cand != null) "OFFLINE_TRACK" else "OFFLINE_GENERAL"
        aiWaveSeedId = start.id
        waveSeedCyrillic = if (cand != null) WaveEngine.hasCyrillic("${cand.artist} ${cand.title}") else null
        waveHistory = listOf(start); waveRecentIds = setOf(start.id)
        AiDiagLog.log("ВОЛНА-ОФЛАЙН", "Запуск по коллекции (${pool.size} треков), старт: ${start.artist} — ${start.title}")
        if (currentTrack?.id != start.id) playTrack(start)
        waveJob = scope.launch {
            val emb = start.embedding ?: if (start.localPath.isNotEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    OnnxAudioEmbedder.computeAndSave(context, db, start.id, start.localPath)
                }?.also { tracks = db.getAllTracks() }
            } else null
            waveTargetVec = emb?.let { WaveEngine.normalize(it) }
            val profTag = waveTargetVec?.let { ClapAnchorScorer.getFullProfile(it)?.let { p -> " [${p.genre.label} • ${p.mood.label}]" } } ?: ""
            waveLabel = if (cand != null) "Офлайн волна: ${cand.artist} — ${cand.title}$profTag" else "Офлайн волна по коллекции$profTag"
            AiDiagLog.log("ВОЛНА-ОФЛАЙН", "Эталон CLAP готов$profTag, подбираем следующий трек...")
            val prePick = WaveEngine.pickNextTrack(waveTargetVec, pool, db.getAllDisliked(), waveRecentIds, listOf(start.artist), sessionDislikedIds, waveSeedCyrillic, emb, 1)
            if (prePick != null) aiQueue = listOf(prePick)
        }
    }

    fun startAiWave(mode: String, seed: LocalTrack? = null) {
        resetWaveRuntime(); ClapAnchorScorer.ensureLoaded(context)
        val devCfg = DeviceProfile.get(context); tracks = db.getAllTracks()
        val ownAll = tracks.filter { it.isDownloaded && it.isPinned }.ifEmpty { tracks.filter { it.isDownloaded } }
        val st = seed ?: currentTrack ?: ownAll.randomOrNull() ?: return
        MobileAiCurator.pauseForLiveWave = true
        waveMode = "AI_SERVER"; aiWaveSubMode = "track"; aiWaveSeedId = st.id
        waveLabel = "Эфир (РУ-поиск...): ${st.artist} — ${st.title}"
        waveSeedCyrillic = WaveEngine.hasCyrillic("${st.artist} ${st.title}")
        waveHistory = listOf(st); waveRecentIds = setOf(st.id)
        AiDiagLog.log("ВОЛНА-ОНЛАЙН", "Старт чистого эфира по: ${st.artist} — ${st.title}")
        if (currentTrack?.id != st.id) playTrack(st)
        waveJob = scope.launch {
            isLoadingAi = true
            val emb = st.embedding ?: if (st.localPath.isNotEmpty() && File(st.localPath).exists()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { OnnxAudioEmbedder.computeAndSave(context, db, st.id, st.localPath) }?.also { tracks = db.getAllTracks() }
            } else null
            val seedTr = if (emb != null) st.copy(embedding = emb) else st
            val baseVec = emb?.let { WaveEngine.normalize(it) }; waveTargetVec = baseVec
            val tag = baseVec?.let { ClapAnchorScorer.getFullProfile(it)?.let { pr -> " [${pr.genre.label} • ${pr.mood.label}]" } } ?: ""
            waveLabel = "Эфир: ${st.artist} — ${st.title}$tag"
            val cl = okhttp3.OkHttpClient(); val used = (waveRecentIds + sessionPlayedIds).toMutableSet()
            val ru = MobileAiCurator.buildFastRuWaveBatch(context, cl, db, seedTr, used, devCfg.waveBatchSize, waveTargetVec, "ВОЛНА-ОНЛАЙН")
            tracks = db.getAllTracks()
            if (ru.isNotEmpty()) aiDiscoveryPool = (aiDiscoveryPool + ru).distinctBy { it.id }
            if (aiDiscoveryPool.size < 5) {
                val more = MobileAiCurator.buildFastRuWaveBatch(context, cl, db, seedTr, used + aiDiscoveryPool.map { it.id }, 5 - aiDiscoveryPool.size, waveTargetVec, "ВОЛНА-ОНЛАЙН")
                tracks = db.getAllTracks(); if (more.isNotEmpty()) aiDiscoveryPool = (aiDiscoveryPool + more).distinctBy { it.id }
            }
            if (aiDiscoveryPool.size >= 5) {
                val ext = MobileAiCurator.enrichWithForeignSources(context, cl, db, seedTr, used + aiDiscoveryPool.map { it.id }, 3, waveTargetVec, "ВОЛНА-ОНЛАЙН")
                tracks = db.getAllTracks(); if (ext.isNotEmpty()) aiDiscoveryPool = (aiDiscoveryPool + ext).distinctBy { it.id }
            }
            isLoadingAi = false
            MobileAiCurator.pauseForLiveWave = false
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
            } else if (act == "complete") {
                db.adjustTrackWeight(cur.id, 0.12f, pinOnLike = false)
                if (cur.embedding != null) waveTargetVec = WaveEngine.blendPositive(waveTargetVec, cur.embedding, 0.25f)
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
            val seedTr = tracks.find { it.id == aiWaveSeedId } ?: waveHistory.firstOrNull() ?: cur
            if (aiDiscoveryPool.isNotEmpty()) {
                val pick = aiDiscoveryPool.first(); aiDiscoveryPool = aiDiscoveryPool.drop(1)
                waveRecentIds = waveRecentIds + pick.id; sessionPlayedIds = (sessionPlayedIds + pick.id).toList().takeLast(300).toSet()
                waveHistory = (waveHistory + pick).takeLast(120); playTrack(pick)
                if (seedTr != null && aiDiscoveryPool.size <= 3 && !isLoadingAi) {
                    val devCfg = DeviceProfile.get(context)
                    waveJob = scope.launch {
                        isLoadingAi = true; val cl = okhttp3.OkHttpClient()
                        val used = waveRecentIds + sessionPlayedIds + aiDiscoveryPool.map { it.id }
                        val ru = MobileAiCurator.buildFastRuWaveBatch(context, cl, db, seedTr, used, devCfg.waveBatchSize, waveTargetVec, "ВОЛНА-ОНЛАЙН")
                        tracks = db.getAllTracks(); if (ru.isNotEmpty()) aiDiscoveryPool = (aiDiscoveryPool + ru).distinctBy { it.id }
                        if (aiDiscoveryPool.size >= 5) {
                            val ext = MobileAiCurator.enrichWithForeignSources(context, cl, db, seedTr, used + aiDiscoveryPool.map { it.id }, 3, waveTargetVec, "ВОЛНА-ОНЛАЙН")
                            tracks = db.getAllTracks(); if (ext.isNotEmpty()) aiDiscoveryPool = (aiDiscoveryPool + ext).distinctBy { it.id }
                        }
                        isLoadingAi = false
                    }
                }
                return
            }
            if (seedTr != null && !isLoadingAi) {
                waveJob = scope.launch {
                    isLoadingAi = true
                    val b = MobileAiCurator.buildFastRuWaveBatch(context, okhttp3.OkHttpClient(), db, seedTr, waveRecentIds + sessionPlayedIds, 3, waveTargetVec, "ВОЛНА-ОНЛАЙН")
                    tracks = db.getAllTracks(); isLoadingAi = false
                    if (b.isNotEmpty()) { val f = b.first(); aiDiscoveryPool = b.drop(1); waveRecentIds = waveRecentIds + f.id; waveHistory = (waveHistory + f).takeLast(120); playTrack(f) }
                }
            }
            return
        }
        if (waveMode.startsWith("OFFLINE")) {
            if (waveForwardStack.isNotEmpty()) { val fwd = waveForwardStack.first(); waveForwardStack = waveForwardStack.drop(1); playTrack(fwd, true); return }
            val fresh = db.getAllTracks(); tracks = fresh
            val pool = fresh.filter { it.isDownloaded && it.isPinned }.ifEmpty { fresh.filter { it.isDownloaded } }
            ClapAnchorScorer.ensureLoaded(context)
            val seedEmb = tracks.find { it.id == aiWaveSeedId }?.embedding
            val ready = aiQueue.firstOrNull { it.id !in waveRecentIds && it.id !in sessionDislikedIds }
            val nxt = ready ?: WaveEngine.pickNextTrack(waveTargetVec, pool, db.getAllDisliked(), waveRecentIds, waveHistory.map { it.artist }, sessionDislikedIds, waveSeedCyrillic, seedEmb, waveHistory.size)
            if (nxt != null) {
                playTrack(nxt)
                val future = WaveEngine.pickNextTrack(waveTargetVec, pool, db.getAllDisliked(), waveRecentIds + nxt.id, (waveHistory + nxt).map { it.artist }, sessionDislikedIds, waveSeedCyrillic, seedEmb, waveHistory.size + 1)
                aiQueue = if (future != null) listOf(future) else emptyList()
                return
            }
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
        if (waveMode != "NONE" && waveHistory.size > 1) {
            val curId = currentTrack?.id
            val cleanHist = if (waveHistory.lastOrNull()?.id == curId) waveHistory.dropLast(1) else waveHistory
            if (cleanHist.isNotEmpty()) {
                currentTrack?.let { c -> waveForwardStack = listOf(c) + waveForwardStack }
                val prev = cleanHist.last()
                waveHistory = cleanHist
                playTrack(prev, false)
                return
            }
        }
        val pool = if (waveMode == "PLAYLIST" && aiQueue.isNotEmpty()) aiQueue else if (isServerOnline) collectionTracks else collectionTracks.filter { it.isDownloaded }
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
                { onLike() }, { onDislike() }, { currentTrack?.let { startOfflineWave(it) } }, { currentTrack?.let { startAiWave("track", it) } },
                canPrev = !(waveMode != "NONE" && waveHistory.size <= 1),
                canNext = !(waveMode == "AI_SERVER" && aiDiscoveryPool.isEmpty() && waveForwardStack.isEmpty())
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
                                Text(if (!curInCol) "✨ ${currentTrack!!.title}" else currentTrack!!.title, fontWeight = FontWeight.Bold, color = if (!curInCol) StaticCyan else AccentYellow, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    { item, save -> scope.launch { isSearchingOnline = true; val tid = syncManager.addAndDownloadOnlineTrack(if (preferPcAi) activeUrl else null, syncToken, item, save, maxCacheMb); tracks = db.getAllTracks(); isSearchingOnline = false; if (tid != null) { tracks.find { it.id == tid }?.let { waveMode = "NONE"; waveHistory = emptyList(); waveForwardStack = emptyList(); playTrack(it) }; if (save) listFilter = 0 } } },
                    currentTrack, isServerOnline, bulkDownloadStatus, { saveAllToCache() }, { downloadAllToMusic() },
                    { waveMode = "NONE"; waveHistory = emptyList(); waveForwardStack = emptyList(); playTrack(it) }, { startOfflineWave(it) }, { startAiWave("track", it) },
                    { tr -> scope.launch { syncManager.unlikeAndRemoveTrack(activeUrl, syncToken, tr); tracks = db.getAllTracks(); if (currentTrack?.id == tr.id) currentTrack = tracks.find { it.id == tr.id } } },
                    { tr -> scope.launch { bulkDownloadStatus = "Скачивание: ${tr.title}..."; val ok = syncManager.exportTrackToPublicMusic(activeUrl, syncToken, tr); bulkDownloadStatus = if (ok) "Скачано в Music/AimpAI: ${tr.title}" else "Не удалось скачать" } })
                4 -> ForYouTab(dailyPlaylists, isLoadingPlaylists, forYouResetTick,
                    { playlistJob?.cancel(); playlistJob = scope.launch { isLoadingPlaylists = true; val u = if (preferPcAi) activeUrl else null; val res = if (u != null) (kotlinx.coroutines.withTimeoutOrNull(3500L) { syncManager.fetchDailyPlaylists(u, syncToken, true) } ?: emptyList()) else emptyList(); tracks = db.getAllTracks(); dailyPlaylists = res.ifEmpty {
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
                                resetWaveRuntime()
                                waveMode = "NONE"; waveLabel = "Волна выключена"
                                sessionPlayedIds = emptySet(); sessionLikedIds = emptySet(); sessionDislikedIds = emptySet()
                                prefs.edit().remove("seen_wave_keys").remove("wave_local_seen").remove("last_pl_msk_date").remove("cached_playlists_v140_json").apply()
                                db.resetAllTasteWeights()
                                WaveEngine.resetMemory()
                                MobileAiCurator.resetMemory()
                                tracks = db.getAllTracks()
                                AiDiagLog.log("СИСТЕМА", "Полный сброс логики волны: tasteWeight=1.0, playCount=0, история и кэши очищены")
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
