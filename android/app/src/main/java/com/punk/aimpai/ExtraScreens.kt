package com.punk.aimpai

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
    var showLogPage by remember { mutableStateOf(false) }
    if (showLogPage) {
        AiLogPage(onBack = { showLogPage = false })
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = { showLogPage = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(Icons.Default.Terminal, null, tint = StaticCyan, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Журнал логов ИИ и сети (${AiDiagLog.version})", color = TextPrimary, fontSize = 13.sp)
        }
        var ecoMode by remember { mutableStateOf(EcoModeManager.getMode(ctx)) }
        Surface(color = CardDark, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Экономия трафика и ресурсов", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = TextPrimary)
                Text(
                    when (ecoMode) {
                        1 -> "Всегда экономный: 30с превью перед MP3, обложки 250px (POCO M5 / LTE)"
                        2 -> "Максимальный: полные треки и HD-обложки без ограничений"
                        else -> "Авто: максимум на Wi-Fi, экономия на мобильном интернете"
                    },
                    fontSize = 11.sp, color = TextSecondary
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "Авто", 1 to "Эконом", 2 to "Макс").forEach { (m, lbl) ->
                        val sel = ecoMode == m
                        FilterChip(
                            selected = sel,
                            onClick = { ecoMode = m; EcoModeManager.setMode(ctx, m) },
                            label = { Text(lbl, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
        var resetDone by remember { mutableStateOf(false) }
        LaunchedEffect(resetDone) { if (resetDone) { kotlinx.coroutines.delay(2500L); resetDone = false } }
        OutlinedButton(
            onClick = { onResetWaveHistory(); resetDone = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(if (resetDone) Icons.Default.Check else Icons.Default.Refresh, null, tint = if (resetDone) OnlineGreen else StaticCyan, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (resetDone) "Волна и кэш эфира очищены" else "Сбросить волну и удалить временные треки эфира", color = if (resetDone) OnlineGreen else StaticCyan, fontSize = 12.sp)
        }
        val auditScope = rememberCoroutineScope()
        var clapJob by remember { mutableStateOf<Job?>(null) }
        var clapStatus by remember { mutableStateOf("") }
        var clapStats by remember { mutableStateOf("Проверка базы...") }
        LaunchedEffect(Unit) {
            val all = LocalDatabase(ctx).getAllTracks().filter { it.isDownloaded }
            val ready = all.count { it.embedding != null && it.embedding.isNotEmpty() }
            clapStats = "Оцифровано нейросетью CLAP: $ready из ${all.size} треков"
        }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Нейро-индексация коллекции (CLAP)", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                Text("Строит звуковой слепок для каждого трека на телефоне, чтобы волна точнее попадала в дух и темп", fontSize = 11.sp, color = TextSecondary)
                Text(clapStats, fontSize = 12.sp, color = OnlineGreen)
                OutlinedButton(
                    onClick = {
                        if (clapJob?.isActive == true) {
                            clapJob?.cancel()
                            clapJob = null
                            clapStatus = "Индексация поставлена на паузу"
                        } else {
                            clapStatus = "Подготовка модели CLAP..."
                            clapJob = auditScope.launch {
                                val dbLocal = LocalDatabase(ctx)
                                val added = OnnxAudioEmbedder.indexMissingCollection(ctx, dbLocal) { cur, tot, name ->
                                    clapStatus = "Анализ $cur / $tot: $name"
                                }
                                val all = dbLocal.getAllTracks().filter { it.isDownloaded }
                                val ready = all.count { it.embedding != null && it.embedding.isNotEmpty() }
                                clapStats = "Оцифровано нейросетью CLAP: $ready из ${all.size} треков"
                                clapStatus = when {
                                    added > 0 -> "Готово! Добавлено векторов: $added"
                                    OnnxAudioEmbedder.lastError != null -> "Ошибка CLAP: ${OnnxAudioEmbedder.lastError}"
                                    ready == all.size -> "Все треки уже оцифрованы!"
                                    else -> "Не удалось оцифровать (проверь формат аудио)"
                                }
                                clapJob = null
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (clapJob?.isActive == true) "Пауза" else "Запустить нейро-индексацию", color = AccentYellow, fontSize = 12.sp)
                }
                if (clapJob?.isActive != true) {
                    TextButton(
                        onClick = {
                            clapStatus = "Сброс старых слепков и пересчёт..."
                            clapJob = auditScope.launch {
                                val dbLocal = LocalDatabase(ctx)
                                dbLocal.writableDatabase.execSQL("UPDATE tracks SET embedding = NULL")
                                val added = OnnxAudioEmbedder.indexMissingCollection(ctx, dbLocal) { cur, tot, name ->
                                    clapStatus = "Пересчёт $cur / $tot: $name"
                                }
                                val all = dbLocal.getAllTracks().filter { it.isDownloaded }
                                val ready = all.count { it.embedding != null && it.embedding.isNotEmpty() }
                                clapStats = "Оцифровано нейросетью CLAP: $ready из ${all.size} треков"
                                clapStatus = when {
                                    added > 0 -> "Переоцифровано заново: $added треков"
                                    OnnxAudioEmbedder.lastError != null -> "Ошибка CLAP: ${OnnxAudioEmbedder.lastError}"
                                    else -> "Нет доступных треков для пересчёта"
                                }
                                clapJob = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Переоцифровать всю коллекцию заново", color = TextSecondary, fontSize = 11.sp)
                    }
                }
                if (clapStatus.isNotEmpty()) {
                    Text(clapStatus, fontSize = 11.sp, color = AccentYellow, maxLines = 2)
                }
            }
        }
        var isAuditing by remember { mutableStateOf(false) }
        var isRepairing by remember { mutableStateOf(false) }
        var auditStatus by remember { mutableStateOf("") }
        var auditIssues by remember { mutableStateOf<List<AuditIssue>>(emptyList()) }
        Surface(shape = RoundedCornerShape(12.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Проверка целостности файлов", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                Text("Проверяет битрейт, лайвы/каверы, чужие ID3-теги и сверяет длительность с оригиналом", fontSize = 11.sp, color = TextSecondary)
                OutlinedButton(
                    enabled = !isAuditing && !isRepairing,
                    onClick = {
                        isAuditing = true
                        auditStatus = "Запуск сканирования..."
                        auditScope.launch {
                            val dbLocal = LocalDatabase(ctx)
                            val found = CollectionAuditor.scanCollection(dbLocal.getAllTracks()) { cur, tot ->
                                auditStatus = "Сканирование: $cur / $tot..."
                            }
                            auditIssues = found
                            auditStatus = if (found.isEmpty()) "Проверка завершена: все треки в порядке!" else "Найдено проблемных треков: ${found.size}"
                            isAuditing = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isAuditing) "Проверка..." else "Проверить коллекцию на телефоне", color = AccentYellow, fontSize = 12.sp)
                }
                if (auditStatus.isNotEmpty()) {
                    Text(auditStatus, fontSize = 12.sp, color = if (auditIssues.isEmpty() && !isAuditing) OnlineGreen else AccentYellow)
                }
                if (auditIssues.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        auditIssues.take(8).forEach { iss ->
                            Text("• ${iss.track.artist} — ${iss.track.title}: ${iss.reason}", fontSize = 11.sp, color = TextSecondary, maxLines = 2)
                        }
                        if (auditIssues.size > 8) {
                            Text("...и ещё ${auditIssues.size - 8} треков", fontSize = 11.sp, color = TextSecondary)
                        }
                    }
                    Button(
                        enabled = !isRepairing && !isAuditing,
                        onClick = {
                            isRepairing = true
                            auditScope.launch {
                                val dbLocal = LocalDatabase(ctx)
                                val fixed = CollectionAuditor.repairIssues(ctx, dbLocal, auditIssues) { cur, tot, ok ->
                                    auditStatus = "Исправление: $cur / $tot (заменено: $ok)..."
                                }
                                auditStatus = "Готово! Исправлено треков: $fixed из ${auditIssues.size}"
                                auditIssues = emptyList()
                                isRepairing = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isRepairing) "Перекачка..." else "Исправить найденные (${auditIssues.size})", fontSize = 12.sp)
                    }
                }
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
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Кэш: $cacheMb / $maxCacheMb МБ • Коллекция: $pinnedMb МБ", fontSize = 12.sp, color = TextSecondary)
                    TextButton(onClick = onClearCache) { Text("Очистить кэш", fontSize = 12.sp, color = AccentYellow) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(500 to "500 МБ", 1500 to "1.5 ГБ", 3000 to "3 ГБ").forEach { (mb, lbl) ->
                        FilterChip(selected = maxCacheMb == mb, onClick = { onChangeMaxCache(mb) }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                OutlinedButton(onClick = onDownloadAllToMusic, modifier = Modifier.fillMaxWidth()) { Text("Экспортировать коллекцию в Music", color = OnlineGreen, fontSize = 12.sp) }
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

@Composable
fun AiLogPage(onBack: () -> Unit) {
    val clipMgr = androidx.compose.ui.platform.LocalClipboardManager.current
    val ctx = LocalContext.current
    val devCfg = remember { DeviceProfile.get(ctx) }
    val logTick = AiDiagLog.version
    var manualTick by remember { mutableIntStateOf(0) }
    var activeFilter by remember { mutableStateOf("ВСЕ") }
    var copiedNotice by remember { mutableStateOf(false) }
    LaunchedEffect(copiedNotice) {
        if (copiedNotice) {
            kotlinx.coroutines.delay(1500L)
            copiedNotice = false
        }
    }
    val entries = remember(logTick, manualTick, activeFilter) { AiDiagLog.getFiltered(activeFilter) }
    val filters = listOf("ВСЕ", "ОНЛАЙН", "ОФЛАЙН", "ПЛЕЙЛИСТЫ", "ОШИБКИ")

    @Composable
    fun CompactActionChip(label: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = AshSurfaceElevated,
            modifier = Modifier.height(30.dp).clickable { onClick() }
        ) {
            Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                Text(label, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.ArrowBack, "Назад", tint = AccentYellow, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(4.dp))
                Column {
                    Text("Журнал ИИ (${entries.size})", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AccentYellow, maxLines = 1)
                    Text(devCfg.deviceLabel, fontSize = 10.sp, color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CompactActionChip("Обновить", StaticCyan) { manualTick++ }
                CompactActionChip("Сброс", AccentYellow) { AiDiagLog.clear(); manualTick++ }
                CompactActionChip(if (copiedNotice) "OK!" else "Копия", OnlineGreen) {
                    clipMgr.setText(androidx.compose.ui.text.AnnotatedString(AiDiagLog.dump(activeFilter)))
                    copiedNotice = true
                }
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filters) { f ->
                val selected = activeFilter == f
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) AccentYellow else CardDark,
                    modifier = Modifier.height(28.dp).clickable { activeFilter = f }
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(
                            f,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) AshBackground else if (f == "ОШИБКИ") androidx.compose.ui.graphics.Color(0xFFFF6B6B) else TextSecondary,
                            maxLines = 1
                        )
                    }
                }
            }
        }
        Surface(color = CardDark, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (entries.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    Text("Записей по фильтру [$activeFilter] пока нет", fontSize = 12.sp, color = TextSecondary)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    items(entries) { item ->
                        val tagColor = when {
                            item.isError -> androidx.compose.ui.graphics.Color(0xFFFF6B6B)
                            item.category == "ОНЛАЙН" -> StaticCyan
                            item.category == "ОФЛАЙН" -> OnlineGreen
                            item.category == "ПЛЕЙЛИСТЫ" -> AccentYellow
                            else -> TextSecondary
                        }
                        Column {
                            Text(
                                "[${item.time}] [${item.category}] ${item.tag}",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = tagColor,
                                maxLines = 1
                            )
                            Text(
                                item.message,
                                fontSize = 11.sp,
                                color = if (item.isError) androidx.compose.ui.graphics.Color(0xFFFF9E9E) else TextPrimary,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
