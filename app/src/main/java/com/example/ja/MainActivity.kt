package com.example.ja

import android.os.Bundle
import org.mozilla.geckoview.GeckoRuntime
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.app.Activity
import android.app.Dialog
import android.widget.Button
import android.widget.LinearLayout
import android.os.Message
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.room.Room
import coil.compose.AsyncImage
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val bg = JaDesignColors.background
private val accent get() = JaDesignColors.primary
private enum class JaSectionStage { MAIN, SUB, CONTENT }
private const val FILMUBOX_STARTUP_STALL_TIMEOUT_MS = 15_000L
private const val FILMUBOX_STARTUP_HARD_TIMEOUT_MS = 45_000L
private data class DetailReturnPoint(
    val title: TitleItem?, val person: TmdbPersonCredit?, val castId: Int? = null
)
/** Prewarm the SAME GeckoRuntime used by the embedded player.
 * The Firefox add-on persists across restarts; Gecko only downloads it once.
 * Never hold up the catalog UI or title selection while it initializes.
 */
private fun prewarmPlayerAdBlocker(context: Context, mode: String) {
    if (JaMemoryPolicy.isConstrainedDevice()) {
        Log.i("JA_STARTUP", "APP_EXTENSIONS_PREWARM skipped=CONSTRAINED_DEVICE")
        return
    }
    try {
        val runtime = JaGeckoRuntime.get(context)
        prepareJaPlayerExtensions(runtime) { ready ->
            Log.i("JA_STARTUP", "APP_EXTENSIONS_PREWARM ready=$ready")
        }
        JaGeckoAdBlockers.prepare(runtime, mode) { status ->
            Log.i("JA_ADBLOCK", "APP_PREWARM mode=$mode status=$status")
        }
    } catch (error: Exception) {
        Log.w("JA_ADBLOCK", "APP_PREWARM_FAILED mode=$mode", error)
        // The GeckoView player can still start with its native popup safeguards.
    }
}


/**
 * Only the enabled entries in PlaybackRegistry may be considered for playback.
 * This guard also blocks stale domain-ledger aliases and old preference IDs.
 */
private val jaActiveSourceIds = JaPlaybackSourceRules.defaultOrder()

private fun isJaPlaybackSourceEnabled(id: String): Boolean = id in jaActiveSourceIds

private fun jaAllowedSourceChoices(registered: List<PlaybackChoice>, order: List<String>): List<PlaybackChoice> {
    val normalizedOrder = JaPlaybackSourceRules.normalize(order)
    return registered.filter { it.id in normalizedOrder }
        .distinctBy { it.id }
        .sortedBy { normalizedOrder.indexOf(it.id) }
}

class MainActivity : ComponentActivity() {
    private var explicitExit = false
    private var musicOpenRequest by mutableIntStateOf(0)
    private var authCallbackUri by mutableStateOf<String?>(null)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val downPress = keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0
        if (downPress) {
            val focused = window.decorView.findFocus()
            Log.i("JA_PLAYER_SWITCH", "KEY_TARGET=activity key=DOWN focus=" +
                "${focused?.javaClass?.simpleName ?: "none"} focused=${focused?.hasFocus() ?: false} " +
                "windowFocus=${window.decorView.hasWindowFocus()} " +
                "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
        }
        val handled = super.onKeyDown(keyCode, event)
        if (downPress) Log.i("JA_PLAYER_SWITCH", "KEY_RESULT=activity key=DOWN handled=$handled " +
            "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}")
        return handled
    }

    private fun handleMusicVoiceSearch(intent: Intent) {
        if (intent.action == "android.media.action.MEDIA_PLAY_FROM_SEARCH") {
            musicOpenRequest++
            JaMusicLabService.playSearch(this, intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.dataString?.let { authCallbackUri = it }
        if (intent.getBooleanExtra(JaMusicService.OPEN_MUSIC, false)) musicOpenRequest++
        handleMusicVoiceSearch(intent)
    }

    fun consumeAuthCallback() { authCallbackUri = null }

    fun closeFromDoubleBack() {
        if (explicitExit) return
        explicitExit = true
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Home, app switching and configuration changes never take this path.
        if (explicitExit) {
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val terminate = Runnable { android.os.Process.killProcess(android.os.Process.myPid()) }
            main.postDelayed(terminate, 5000L)
            JaGeckoRuntime.shutdownForExit { main.post(terminate) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (JaSessionHlsFixture.launch(this, intent)) return
        if (JaGeckoCrossOriginFixture.launch(this, intent)) return
        if (JaGeckoCookieFixture.launch(this, intent)) return
        JaDesignColors.load(applicationContext)
        JaMemoryPolicy.install(applicationContext)
        Log.i("JA_STARTUP", "APP_BUILD versionName=${BuildConfig.VERSION_NAME} versionCode=${BuildConfig.VERSION_CODE}")
        JaLiveTvUpdates.schedule(applicationContext)
        val db = Room.databaseBuilder(applicationContext, AppDatabase::class.java, "ja.db").build()
        if (intent.getBooleanExtra(JaMusicService.OPEN_MUSIC, false)) musicOpenRequest++
        intent.dataString?.let { authCallbackUri = it }
        handleMusicVoiceSearch(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = accent,
                onPrimary = JaDesignColors.onPrimary,
                secondary = JaDesignColors.secondary,
                background = bg,
                surface = JaDesignColors.surface,
                onBackground = JaDesignColors.text,
                onSurface = JaDesignColors.text,
                onSurfaceVariant = JaDesignColors.mutedText,
                outline = JaDesignColors.border
            )) {
                StreamingApp(db.dao(), musicOpenRequest, authCallbackUri)
            }
        }
        // Start extension setup as soon as JA opens, rather than waiting for the
        // first Play press. Posting lets Compose draw the initial screen first.
        window.decorView.post {
            val mode = PlayerControlSettings(applicationContext).adBlockerMode
            prewarmPlayerAdBlocker(applicationContext, mode)
            // One-time, read-only device capability report. Does NOT force a
            // decoder, change the TV display mode, or run during playback.
            val app = applicationContext
            @Suppress("DEPRECATION")
            val output = windowManager.defaultDisplay
            Thread({ JaTvMediaDiagnostics.logIfTelevision(app, output) }, "JA-TV-Codec-Info").start()
        }
    }
}

@Composable fun StreamingApp(dao: WatchDao, openMusicRequest: Int = 0, authCallbackUri: String? = null) {
    val appContext = LocalContext.current.applicationContext
    val mainActivity = LocalContext.current as? MainActivity
    val account = remember { JaAccountSync(appContext, dao) }
    val testAccessPrefs = remember(appContext) { appContext.getSharedPreferences("ja_test_access", Context.MODE_PRIVATE) }
    val testAccessVersion = BuildConfig.VERSION_CODE
    var testUnlocked by remember { mutableStateOf(testAccessPrefs.getInt("unlocked_version", -1) == testAccessVersion) }
    var signedIn by remember { mutableStateOf(account.session() != null || testUnlocked) }
    if (signedIn) {
        StreamingAppContent(dao, openMusicRequest, onSignedOut = { signedIn = testUnlocked })
    } else {
        JaRequiredAccountGate(dao, authCallbackUri,
            onConsumeAuthCallback = { mainActivity?.consumeAuthCallback() },
            onTestUnlock = {
                testAccessPrefs.edit().putInt("unlocked_version", testAccessVersion).apply()
                testUnlocked = true
                signedIn = true
            },
            onAuthenticated = { signedIn = true })
    }
}

@Composable private fun StreamingAppContent(dao: WatchDao, openMusicRequest: Int, onSignedOut: () -> Unit) {
    val activity = LocalContext.current as? MainActivity
    val appContext = LocalContext.current.applicationContext
    val titleReturnFocus = remember { JaTitleReturnFocus() }
    val homeBrowseState = remember { JaHomeBrowseState() }
    val animeBrowseStates = remember { mutableMapOf<String, JaAnimeBrowseState>() }
    val exitGate = remember { JaDoubleBackExit() }
    var exiting by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) exitGate.reset()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    remember { WatchedStore.initialize(appContext); true }
    val watched by WatchedStore.watched.collectAsState()
    remember { JaVidSrcCatalog.initialize(appContext); true }
    val vidSrcSnapshot by JaVidSrcCatalog.snapshot.collectAsState()
    val dailyVidSrcDownloads by JaVidSrcCatalog.dailyDownloads.collectAsState()
    val vidSrcQuality by JaVidSrcCatalog.quality.collectAsState()
    val vidSrcPromotions by JaVidSrcCatalog.promotions.collectAsState()
    val sourceDataVersion = vidSrcSnapshot.generation to vidSrcPromotions
    fun sourcesCurrent(version: Pair<Long,Long>) =
        JaVidSrcCatalog.snapshot.value.generation == version.first && JaVidSrcCatalog.promotions.value == version.second
    fun marked(item: TitleItem) = item.copy(watched = WatchedStore.key(item.id, item.type) in watched)
    var pendingEpisodeFocus by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var pendingPlayFocus by remember { mutableStateOf(false) }
    var playbackReturnToPlay by remember { mutableStateOf(true) }
    var playbackEpisodeTarget by remember { mutableStateOf<Pair<Int,Int>?>(null) }
    var pendingCastFocus by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val catalogueRefresh = remember { JaCatalogRefresh(java.time.LocalDate.now()) }
    var catalogueDate by remember { mutableStateOf(catalogueRefresh.day()) }
    var catalogueGeneration by remember { mutableLongStateOf(catalogueRefresh.generation()) }
    var appResumeGeneration by remember { mutableIntStateOf(0) }
    // A real background return refreshes same-day TMDB corrections as well as dates.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> { catalogueRefresh.background(); JaVidSrcCatalog.foreground(false) }
                Lifecycle.Event.ON_START -> {
                    JaVidSrcCatalog.foreground(true)
                    catalogueRefresh.foreground(java.time.LocalDate.now())
                    catalogueDate = catalogueRefresh.day()
                    catalogueGeneration = catalogueRefresh.generation()
                }
                Lifecycle.Event.ON_RESUME -> appResumeGeneration++
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            catalogueRefresh.tick(java.time.LocalDate.now())
            catalogueDate = catalogueRefresh.day()
            catalogueGeneration = catalogueRefresh.generation()
        }
    }
    val repo = remember(catalogueDate, catalogueGeneration) { TmdbRepository() }
    val movieCatalogueRepo = remember(catalogueDate, catalogueGeneration, sourceDataVersion) { TmdbRepository() }
    val detailsRepo = remember { TmdbDetailsRepository() }
    val peopleRepo = remember { TmdbPersonRepository() }
    val searchRepo = remember { TmdbSearchRepository() }
    val provider = remember { PlaybackRegistry() }
    val serverDomainLedger = remember { ServerDomainLedger(appContext) }
    val serverPlaybackHistory = remember { ServerPlaybackHistory(appContext) }
    // User-triggered reset layer; leaves JA's existing history database untouched.
    val preferredSourceReset = remember { PreferredSourceReset(appContext) }
    val scope = rememberCoroutineScope()
    val accountSync = remember { JaAccountSync(appContext, dao) }
    val cloudApplyGeneration by JaAccountSync.cloudAppliedGeneration.collectAsState()
    DisposableEffect(lifecycleOwner, accountSync) {
        val syncPrefs = listOf(
            "ja_music_library", "ja_radio", "ja_live_favorites", "ja_favorite_display_order_v1", "ja_watched_v1",
            "ja_player_controls", "ja_weather", "ja_playback_server_history_v1",
            "ja_source_preferences_reset", "ja_iptv_security", JaSearchHistory.PREFS, "ja_music_lab_session"
        )
        val registered = mutableListOf<Pair<android.content.SharedPreferences, android.content.SharedPreferences.OnSharedPreferenceChangeListener>>()
        syncPrefs.forEach { name ->
            val prefs = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
                val key = changedKey.orEmpty()
                val included = when (name) {
                    "ja_weather" -> key in setOf("weatherstar", "weatherstar-sound", "weatherstar-volume", "music-choice", "custom-music", "zip")
                    "ja_radio" -> key in setOf("favorites", "recent", "favorite_events", "recent_events")
                    "ja_live_favorites" -> key == "ids" || key == "favorite-events" || key == "order" || key.startsWith("group-order:") || key.startsWith("source-group-order:") || key.startsWith("epg-source:") || key.startsWith("epg-offset:")
                    "ja_favorite_display_order_v1" -> key == "movie-ids" || key == "tv-ids"
                    else -> true
                }
                if (included && !JaAccountSync.shouldSuppressAutoSync()) JaAccountSyncWorker.enqueue(appContext)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            registered += prefs to listener
        }
        val rowsJob = scope.launch {
            dao.observeAll().drop(1).collect {
                if (!JaAccountSync.shouldSuppressAutoSync()) JaAccountSyncWorker.enqueue(appContext)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START && accountSync.session() != null) {
                scope.launch {
                    val outcome = runCatching { accountSync.sync() }
                    if (outcome.exceptionOrNull()?.message?.contains("awaiting administrator approval") == true) {
                        accountSync.signOut()
                        onSignedOut()
                    }
                }
            } else if (event == Lifecycle.Event.ON_STOP) {
                JaAccountSyncWorker.enqueue(appContext, delayMs = 0L)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            registered.forEach { (prefs, listener) -> prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            rowsJob.cancel()
        }
    }
    val settings = remember { PlayerControlSettings(context = appContext) }
    val playbackSourceOrderPrefs = remember(appContext) {
        appContext.getSharedPreferences("ja_playback_source_order_v1", Context.MODE_PRIVATE)
    }
    var playbackSourceOrder by remember(playbackSourceOrderPrefs) {
        val saved = playbackSourceOrderPrefs.getString("order", null)?.split(",")
        mutableStateOf(JaPlaybackSourceRules.normalize(saved))
    }
    val updatePlaybackSourceOrder: (List<String>) -> Unit = { requestedOrder ->
        val normalized = JaPlaybackSourceRules.normalize(requestedOrder)
        playbackSourceOrderPrefs.edit().putString("order", normalized.joinToString(",")).apply()
        playbackSourceOrder = normalized
    }
    // Persist the order in which titles were favorited separately from the
    // watch-history timestamp, which changes whenever an episode is played.
    val favoritesOrder = remember { FavoritesDisplayOrder(appContext) }
    var showMusicTab by remember { mutableStateOf(settings.showMusicTab) }
    var showIptvTab by remember { mutableStateOf(settings.showIptvTab) }
    var showAnimeTab by remember { mutableStateOf(settings.showAnimeTab) }
    var musicDesktopMode by remember { mutableStateOf(settings.musicDesktopMode) }
    var showBack by remember { mutableStateOf(settings.showBack) }
    var delayTvEpisodes by remember { mutableStateOf(settings.delayTvEpisodes) }
    var episodeAutoplayDelay by remember { mutableStateOf(settings.episodeAutoplayDelay) }
    var showOverlayAtWatched by remember { mutableStateOf(settings.showOverlayAtWatched) }
    var showRestore by remember { mutableStateOf(settings.showRestore) }
    var showPlayerDiagnostics by remember { mutableStateOf(settings.showPlayerDiagnostics) }
    var useExoForEmbeddedStreams by remember { mutableStateOf(settings.useExoForEmbeddedStreams) }
    var allowGeckoFallback by remember { mutableStateOf(settings.allowGeckoFallback) }
    var exoMasterQueryFallback by remember { mutableStateOf(settings.exoMasterQueryFallback) }
    var parallelProviderDiscovery by remember { mutableStateOf(settings.parallelProviderDiscovery) }
    var exoResizeMode by remember { mutableStateOf(settings.exoResizeMode) }
    var exoAdaptiveBandwidth by remember { mutableStateOf(settings.exoAdaptiveBandwidth) }
    var exoPreferredAudioLanguage by remember { mutableStateOf(settings.exoPreferredAudioLanguage) }
    var showAudioLanguageEditor by remember { mutableStateOf(false) }
    // Match frame rate by default on televisions; phones remain disabled.
    // Explicit prior choices persist. Both matching options default on for TV.
    var matchTvFrameRate by remember { mutableStateOf(settings.matchTvFrameRate) }
    var iptvBuffer by remember { mutableStateOf(settings.iptvBuffer) }
    var iptvLiveOffset by remember { mutableStateOf(settings.iptvLiveOffset) }
    var matchTvResolution by remember { mutableStateOf(settings.matchTvResolution) }
    var matchStreamQuality by remember { mutableStateOf(settings.matchStreamQuality) }
    var adBlockerMode by remember { mutableStateOf(settings.adBlockerMode) }
    val blockerStatus by JaGeckoAdBlockers.status.collectAsState()
    var blockerTools by remember { mutableStateOf<JaGeckoAdBlockers.ManagementPages?>(null) }
    var blockerToolsError by remember { mutableStateOf<String?>(null) }
    var confirmPreferredSourceReset by remember { mutableStateOf(false) }
    var preferredSourceResetStatus by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf("Home") }
    var focusHomeTitles by remember { mutableStateOf(false) }
    val phone = jaPhoneUi()
    var sectionStage by remember { mutableStateOf(if (phone) JaSectionStage.CONTENT else JaSectionStage.MAIN) }
    var menuCategory by remember { mutableStateOf("Home") }
    var musicSection by remember { mutableStateOf("Home") }
    var homeMusicCard by remember { mutableStateOf<JaMusicCatalog.Card?>(null) }
    val lastSections = remember { mutableStateMapOf<String, String>() }
    var animeView by remember { mutableStateOf("Popular") }
    var settingsSection by remember { mutableStateOf<String?>(null) }
    var settingsReturnSection by remember { mutableStateOf<String?>(null) }
    var settingsLogoTaps by remember { mutableIntStateOf(0) }
    var showAdultGroupCodePrompt by remember { mutableStateOf(false) }
    var adultGroupCode by remember { mutableStateOf("") }
    var adultGroupCodeError by remember { mutableStateOf("") }
    val settingsGroups = remember { listOf("Account", "Ad Blocking", "Colors", "Player", "Tabs", "Sources") }
    val settingsGroupFocus = remember { settingsGroups.associateWith { FocusRequester() } }
    val settingsBackFocus = remember { FocusRequester() }
    val mainTabs = remember(showIptvTab, showMusicTab, showAnimeTab) { jaMainTabNames(showIptvTab, showMusicTab, showAnimeTab) }
    LaunchedEffect(showMusicTab, showIptvTab, showAnimeTab) {
        if ((!showMusicTab && tab == "Music") || (!showIptvTab && tab == "IPTV") || (!showAnimeTab && tab == "Anime")) tab = "Home"
        if (menuCategory !in mainTabs) { menuCategory = "Home"; sectionStage = JaSectionStage.MAIN }
    }
    LaunchedEffect(settingsSection) {
        withFrameNanos { }
        if (settingsSection == null) {
            settingsReturnSection?.let { section -> runCatching { settingsGroupFocus[section]?.requestFocus() } }
            settingsReturnSection = null
        } else runCatching { settingsBackFocus.requestFocus() }
    }
    LaunchedEffect(tab, settingsSection) {
        if (tab != "Settings" || settingsSection != null) settingsLogoTaps = 0
    }
    // Keep independent vertical and horizontal scroll positions for Movies and TV.
    val sectionScrollStates = remember { mutableMapOf<String, LazyListState>() }
    val genreScrollStates = remember { mutableMapOf<String, LazyListState>() }
    val genreJumpStates = remember { mutableMapOf<String, JaRowJumpState>() }
    val continueMovieGridState = rememberLazyGridState()
    val continueTvGridState = rememberLazyGridState()
    var genreRows by remember { mutableStateOf(emptyList<GenreRow>()) }
    var genresLoading by remember { mutableStateOf(false) }
    val genreRowLoading = remember { mutableStateMapOf<String,Boolean>() }
    val genreRowErrors = remember { mutableStateMapOf<String,String>() }
    // Movies can switch between the existing genre rows and a paged popular grid.
    var moviesView by remember { mutableStateOf("Popular") }
    val popularGridState = rememberLazyGridState()
    var popularTitles by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf(emptyList<TitleItem>()) }
    var popularPage by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableIntStateOf(0) }
    var popularTotalPages by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableIntStateOf(1) }
    var popularLoading by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf(false) }
    var popularError by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf<String?>(null) }
    val otherGridState = key(catalogueDate, catalogueGeneration, sourceDataVersion) { rememberLazyGridState() }
    var otherTitles by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf(emptyList<TitleItem>()) }
    var otherPage by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableIntStateOf(0) }
    var otherTotalPages by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableIntStateOf(1) }
    var otherLoading by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf(false) }
    var otherError by remember(catalogueDate, catalogueGeneration, sourceDataVersion) { mutableStateOf<String?>(null) }
    val otherDisplayTitles = remember(otherTitles,vidSrcQuality.cams) {
        (vidSrcQuality.cams.values.sortedBy { it.title } + otherTitles).distinctBy { it.id }
    }
    val otherMovieIds = remember(otherDisplayTitles) { otherDisplayTitles.map { it.id }.toSet() }
    val outsideOther = remember(otherMovieIds,vidSrcSnapshot,sourceDataVersion) { { titles:List<TitleItem> -> titles.filter {
        JaMovieReleaseRules.includeOutsideOther(it.type,it.id,otherMovieIds) && (it.type!="movie"||JaVidSrcCatalog.includeMovie(it.id))
    } } }
    // TV has its own Popular/Genres toggle, paged results and scroll state.
    // Keep the original TV genre rows and all Movies/Search state intact.
    var tvView by remember { mutableStateOf("Popular") }
    val networksRepo = remember(catalogueDate, catalogueGeneration) { TmdbNetworksRepository(appContext) }
    val networksState = remember(networksRepo) { JaNetworksBrowseState() }
    val tvPopularGridState = rememberLazyGridState()
    var tvPopularTitles by remember { mutableStateOf(emptyList<TitleItem>()) }
    var tvPopularPage by remember { mutableIntStateOf(0) }
    var tvPopularTotalPages by remember { mutableIntStateOf(1) }
    var tvPopularLoading by remember { mutableStateOf(false) }
    var tvPopularError by remember { mutableStateOf<String?>(null) }
    var moviePopularStartupResetDone by remember { mutableStateOf(false) }
    var tvPopularStartupResetDone by remember { mutableStateOf(false) }
    // Favorites are one existing database collection, presented by media type.
    // Remember each subsection's scroll offset while browsing title details.
    val favoriteMovieGridState = rememberLazyGridState()
    val favoriteTvGridState = rememberLazyGridState()
    var movieFavoriteIds by remember { mutableStateOf(emptyList<Int>()) }
    var tvFavoriteIds by remember { mutableStateOf(emptyList<Int>()) }
    var results by remember { mutableStateOf(emptyList<TitleItem>()) }
    var selected by remember { mutableStateOf<TitleItem?>(null) }
    var selectedPerson by remember { mutableStateOf<TmdbPersonCredit?>(null) }
    val detailsBackStack = remember { mutableStateListOf<DetailReturnPoint>() }
    var playback by remember { mutableStateOf<PlaybackSource?>(null) }
    val liveTv = remember { JaLiveTvState(appContext, JaLiveTvRepository(appContext), scope) }
    val liveActive = tab == "IPTV" && (liveTv.playerAttached || liveTv.previewChannel?.id==JA_WEATHER_CHANNEL)
    LaunchedEffect(tab) {
        if (tab == "IPTV" && JaMemoryPolicy.isConstrainedDevice()) {
            withFrameNanos { }
            JaGeckoRuntime.prewarmForIptv(appContext)
        }
        if (tab != "IPTV") {
            liveTv.fullscreen = false
            liveTv.finishMove(false)
        }
    }
    val weather = rememberJaWeather(active = playback == null && (!liveTv.fullscreen || liveTv.previewChannel?.id==JA_WEATHER_CHANNEL) && !exiting)
    val navigationRowState = androidx.compose.foundation.lazy.rememberLazyListState()
    val subRequester = remember { FocusRequester() }
    var navigationLevel by remember { mutableIntStateOf(0) }
    var initialNavigationFocused by remember { mutableStateOf(false) }
    if (openMusicRequest == 0) ReportDrawnWhen { initialNavigationFocused }
    fun focusMain() {
        exitGate.reset()
        if (phone) {
            tab = "Home"
            menuCategory = tab
            sectionStage = JaSectionStage.CONTENT
        } else sectionStage = JaSectionStage.MAIN
    }
    fun focusSub() { if (phone) { focusMain(); return }; exitGate.reset(); menuCategory = tab; sectionStage = if (tab in setOf("Home", "Music", "IPTV", "Search")) JaSectionStage.MAIN else JaSectionStage.SUB }
    SideEffect {
        weather.returnToNavigation = { menuCategory = "Settings"; focusMain() }
    }
    var weatherOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var weatherReturnFocus by remember { mutableStateOf(false) }
    LaunchedEffect(weatherOpen, weatherReturnFocus) {
        if (!weatherOpen && weatherReturnFocus) {
            withFrameNanos { }
            runCatching { weather.cardFocus.requestFocus() }
            weatherReturnFocus = false
        }
    }
    var request by remember { mutableStateOf<PlaybackRequest?>(null) }
    // Ordered media candidates for the current title; never switch on a mere delay.
    var playbackChoices by remember { mutableStateOf(emptyList<PlaybackChoice>()) }
    var playbackChoiceIndex by remember { mutableIntStateOf(0) }
    // A session generation ensures fallback gets fresh GeckoView and display matching.
    var playbackSessionId by remember { mutableIntStateOf(0) }
    LaunchedEffect(openMusicRequest) {
        if (openMusicRequest > 0) {
            selected = null; selectedPerson = null; playback = null
            detailsBackStack.clear(); tab = if (showMusicTab) "Music" else "Settings"
            musicSection = "Home"; menuCategory = tab; sectionStage = JaSectionStage.CONTENT
        }
    }
    var history by remember { mutableStateOf(emptyList<WatchItem>()) }
    val tvContinueCandidates = remember(history) {
        history.filter { it.mediaType == "tv" && it.positionMs > 0L && it.episode > 0 }
            .sortedByDescending { it.updatedAt }
            .distinctBy { it.mediaId }
    }
    var verifiedNonAnimeContinueIds by remember { mutableStateOf(emptySet<Int>()) }
    var tvContinueClassificationComplete by remember { mutableStateOf(false) }
    var tvContinueClassificationFailed by remember { mutableStateOf(false) }
    var tvContinueClassificationRetry by remember { mutableIntStateOf(0) }
    LaunchedEffect(tab, tvView, tvContinueCandidates.map { it.mediaId }, tvContinueClassificationRetry, repo) {
        if (!(tab == "TV" && tvView == "Continue") && tab != "Home") {
            tvContinueClassificationComplete = false
            tvContinueClassificationFailed = false
            verifiedNonAnimeContinueIds = emptySet()
            return@LaunchedEffect
        }
        tvContinueClassificationComplete = false
        tvContinueClassificationFailed = false
        verifiedNonAnimeContinueIds = emptySet()
        val verified = mutableSetOf<Int>()
        for (batch in tvContinueCandidates.chunked(4)) {
            val checks = coroutineScope {
                batch.map { candidate ->
                    async {
                        try {
                            candidate.mediaId to repo.isAnime("tv", candidate.mediaId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            candidate.mediaId to null
                        }
                    }
                }.awaitAll()
            }
            checks.forEach { (id, isAnime) ->
                if (isAnime == false) verified.add(id)
                if (isAnime == null) tvContinueClassificationFailed = true
            }
            verifiedNonAnimeContinueIds = verified.toSet()
        }
        tvContinueClassificationComplete = true
    }
    // Search state lives above the details routes so Back restores the query and results.
    var search by remember { mutableStateOf("") }
    var searchMode by remember { mutableStateOf(JaSearchMode.ALL) }
    val searchHistoryStore = remember { JaSearchHistory(appContext) }
    var recentSearches by remember { mutableStateOf(searchHistoryStore.all()) }
    val searchGridState = rememberLazyGridState() // Keep search position while viewing title/person details.
    // A new activity starts at the beginning. Returning from details keeps in-session positions.
    LaunchedEffect(Unit) {
        navigationRowState.scrollToItem(0);titleReturnFocus.clear()
        if(openMusicRequest==0){weatherOpen=false;weatherReturnFocus=false}
        withFrameNanos{};withFrameNanos{};initialNavigationFocused = true
        withFrameNanos {}
        listOf(continueMovieGridState,continueTvGridState,popularGridState,otherGridState,tvPopularGridState,
            favoriteMovieGridState,favoriteTvGridState,searchGridState).forEach{it.scrollToItem(0)}
        sectionScrollStates.values.forEach{it.scrollToItem(0)};genreScrollStates.values.forEach{it.scrollToItem(0)}
        networksState.listState.scrollToItem(0);networksState.rowStates.values.forEach{it.scrollToItem(0)}
        liveTv.list.scrollToItem(0);liveTv.groupList.scrollToItem(0);liveTv.timeline.scrollTo(0)
        Log.i("JA_STARTUP","LISTS_RESET main=Home index=0")
    }
    // Lazy grids can restore a saved index before async Popular results arrive.
    // Reset once after each list first becomes available on this activity startup.
    LaunchedEffect(popularTitles.isNotEmpty()) {
        if (popularTitles.isNotEmpty() && !moviePopularStartupResetDone) {
            withFrameNanos { }
            popularGridState.scrollToItem(0)
            moviePopularStartupResetDone = true
        }
    }
    // Re-entering the Movies Popular page starts at the first title; keeping
    // the grid's saved index across a tab switch can otherwise reopen mid-list.
    LaunchedEffect(tab, moviesView) {
        if (tab == "Movies" && moviesView == "Popular") {
            withFrameNanos { }
            popularGridState.scrollToItem(0)
        }
    }
    LaunchedEffect(tvPopularTitles.isNotEmpty()) {
        if (tvPopularTitles.isNotEmpty() && !tvPopularStartupResetDone) {
            withFrameNanos { }
            tvPopularGridState.scrollToItem(0)
            tvPopularStartupResetDone = true
        }
    }
    var searchReturnBookmark by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var pendingSearchRestore by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var genreDirectoryBookmark by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    // Keep scroll positions and filmography pages independent for each TMDB person/title.
    val personScrollBookmarks = remember { mutableMapOf<Int, Pair<Int, Int>>() }
    val personFilmographyPages = remember { mutableStateMapOf<Int, Int>() }
    val titleScrollBookmarks = remember { mutableMapOf<String, Int>() }
    var searchResponse by remember { mutableStateOf(JaSearchResponse()) }
    var searchLoading by remember { mutableStateOf(false) }
    var searchHasSearched by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchRevision by remember { mutableIntStateOf(0) }
    var submittedSearchQuery by remember { mutableStateOf("") }
    var peopleLoadingMore by remember { mutableStateOf(false) }
    var peoplePageError by remember { mutableStateOf<String?>(null) }
    var searchGenreSources by remember { mutableStateOf(sourceDataVersion) }
    var searchGenreDataGeneration by remember { mutableLongStateOf(-1L) }
    var searchGenre by remember { mutableStateOf<JaSearchGenre?>(null) }
    var searchGenreTitles by remember { mutableStateOf(emptyList<TitleItem>()) }
    var searchGenreLoading by remember { mutableStateOf(false) }
    var searchGenrePage by remember { mutableIntStateOf(0) }
    var searchGenreTotalPages by remember { mutableIntStateOf(1) }
    var searchGenreLoadingMore by remember { mutableStateOf(false) }
    var searchGenrePageError by remember { mutableStateOf<String?>(null) }
    var genreSearchRevision by remember { mutableIntStateOf(0) }
    var searchWasActive by remember { mutableStateOf(false) }
    LaunchedEffect(tab) {
        if (tab == "Search") {
            searchWasActive = true
        } else if (searchWasActive) {
            searchWasActive = false
            // Invalidate in-flight results before clearing the search session.
            searchRevision += 1
            genreSearchRevision += 1
            search = ""
            submittedSearchQuery = ""
            searchResponse = JaSearchResponse()
            searchLoading = false
            searchHasSearched = false
            searchError = null
            peopleLoadingMore = false
            peoplePageError = null
            searchGenre = null
            searchGenreTitles = emptyList()
            searchGenreLoading = false
            searchGenreLoadingMore = false
            searchGenrePageError = null
            searchGenrePage = 0
            searchGenreTotalPages = 1
            searchReturnBookmark = null
            pendingSearchRestore = null
            genreDirectoryBookmark = null
        }
    }
    var detailsResumeEpisode by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var seasons by remember { mutableStateOf(emptyList<Int>()) }
    var season by remember { mutableIntStateOf(1) }
    var episodes by remember { mutableStateOf(emptyList<EpisodeItem>()) }
    var episodesLoading by remember { mutableStateOf(false) }
    var episodesError by remember { mutableStateOf<String?>(null) }
    var episodeReload by remember { mutableIntStateOf(0) }
    val visibleEpisodes = remember(episodes, delayTvEpisodes, catalogueDate) {
        episodes.filter { JaEpisodeReleaseRules.visible(it.airDate, catalogueDate, delayTvEpisodes) }
    }
    // Reload metadata on a new local day or foreground refresh. Keep unfiltered
    // dates in the cache so disabling the setting restores the full list.
    LaunchedEffect(selected?.id, selected?.type, season, seasons, catalogueDate, catalogueGeneration, episodeReload) {
        val title = selected
        if (title?.type != "tv" || season !in seasons) return@LaunchedEffect
        episodesLoading = true
        episodesError = null
        episodes = emptyList()
        try { episodes = repo.episodes(title.id, season) }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (problem: Exception) { episodesError = "Episodes unavailable. Select the season to retry." }
        finally { episodesLoading = false }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var playbackLoading by remember { mutableStateOf(false) }
    val historyRefreshJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val historyRefreshPending = remember { booleanArrayOf(false) }
    fun refreshHistory() {
        historyRefreshPending[0] = true
        if (historyRefreshJob[0]?.isActive == true) return
        historyRefreshJob[0] = scope.launch {
            do {
            historyRefreshPending[0] = false
            val (current, order) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                PlaybackProgress.clearWatchedResume(dao)
                val current = dao.all()
                current to (favoritesOrder.reconcile("movie", current) to favoritesOrder.reconcile("tv", current))
            }
            movieFavoriteIds = order.first
            tvFavoriteIds = order.second
            history = current
            selected?.takeIf { it.type == "tv" }?.let { title ->
                val progress = current.firstOrNull {
                    it.mediaId == title.id && it.mediaType == "tv" && it.season > 0 && it.episode > 0 &&
                        it.positionMs > 0 && WatchedStore.key(title.id, "tv", it.season, it.episode) !in watched
                }?.let { it.season to it.episode }
                if (progress != null && progress != detailsResumeEpisode) {
                    detailsResumeEpisode = progress
                    if (progress.first in seasons) season = progress.first
                }
            }
            } while (historyRefreshPending[0])
        }
    }
    LaunchedEffect(cloudApplyGeneration) {
        if (cloudApplyGeneration > 0) {
            refreshHistory()
            liveTv.reloadPersonalFavorites()
            JaMusicLibrary.notifyCloudRestore()
            recentSearches = searchHistoryStore.all()
            showMusicTab = settings.showMusicTab
            showAnimeTab = settings.showAnimeTab
            musicDesktopMode = settings.musicDesktopMode
            showBack = settings.showBack
            delayTvEpisodes = settings.delayTvEpisodes
            showRestore = settings.showRestore
            showPlayerDiagnostics = settings.showPlayerDiagnostics
            useExoForEmbeddedStreams = settings.useExoForEmbeddedStreams
            allowGeckoFallback = settings.allowGeckoFallback
            exoMasterQueryFallback = settings.exoMasterQueryFallback
            exoResizeMode = settings.exoResizeMode
            exoAdaptiveBandwidth = settings.exoAdaptiveBandwidth
            matchTvFrameRate = settings.matchTvFrameRate
            matchTvResolution = settings.matchTvResolution
            matchStreamQuality = settings.matchStreamQuality
            adBlockerMode = settings.adBlockerMode
            weather.reloadPreferences()
        }
    }
    fun runSearch(text: String, desiredMode: JaSearchMode) {
        submittedSearchQuery = text.trim()
        if (text.isNotBlank()) recentSearches = searchHistoryStore.record(text, desiredMode)
        titleReturnFocus.clear()
        searchRevision += 1
        searchReturnBookmark = null
        pendingSearchRestore = null
        val revision = searchRevision
        peopleLoadingMore = false
        peoplePageError = null
        genreSearchRevision += 1
        searchGenre = null
        searchGenreLoading = false
        searchGenreLoadingMore = false
        searchGenreTitles = emptyList()
        searchGenrePage = 0
        searchGenreTotalPages = 1
        searchGenrePageError = null
        searchError = null
        searchHasSearched = true
        // Clear results from the previous search mode while the new query loads.
        searchResponse = JaSearchResponse()
        scope.launch { searchGridState.scrollToItem(0) }
        Log.i("JA_SEARCH", "QUERY mode=${desiredMode.label} chars=${text.trim().length}")
        if (text.isBlank() && desiredMode != JaSearchMode.GENRES) {
            searchResponse = JaSearchResponse()
            searchLoading = false
            return
        }
        searchLoading = true
        scope.launch {
            try {
                val found = searchRepo.search(text, desiredMode)
                if (searchRevision == revision) {
                    searchResponse = found
                    Log.i("JA_SEARCH", "RESULT mode=${desiredMode.label} titles=${found.titles.size} people=${found.people.size} genres=${found.genres.size}")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) {
                if (searchRevision == revision) {
                    searchResponse = JaSearchResponse()
                    searchError = ex.message ?: "Search failed"
                    Log.e("JA_SEARCH", "QUERY_FAILED mode=${desiredMode.label}", ex)
                }
            } finally {
                if (searchRevision == revision) searchLoading = false
            }
        }
    }
    fun loadMorePeople() {
        val nextPage = searchResponse.peoplePage + 1
        if (peopleLoadingMore || searchResponse.peoplePage == 0 || nextPage > searchResponse.peopleTotalPages) return
        val revision = searchRevision
        val query = submittedSearchQuery
        peopleLoadingMore = true
        peoplePageError = null
        scope.launch {
            try {
                val page = searchRepo.searchPeople(query, nextPage)
                if (revision == searchRevision) {
                    searchResponse = searchResponse.copy(
                        people = (searchResponse.people + page.people).distinctBy { it.credit.id },
                        peoplePage = page.page, peopleTotalPages = page.totalPages)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                if (revision == searchRevision) peoplePageError = "Could not load more people. Please retry."
            } finally { if (revision == searchRevision) peopleLoadingMore = false }
        }
    }
    fun browseGenre(genre: JaSearchGenre, refreshing: Boolean = false) {
        searchGenreSources = sourceDataVersion
        searchGenreDataGeneration = catalogueGeneration
        val requestGeneration = catalogueGeneration
        val requestSources = sourceDataVersion
        genreSearchRevision += 1
        val revision = genreSearchRevision
        if (!refreshing) {
            genreDirectoryBookmark = searchGridState.firstVisibleItemIndex to searchGridState.firstVisibleItemScrollOffset
            scope.launch { searchGridState.scrollToItem(0) }
        }
        searchGenre = genre
        Log.i("JA_SEARCH", "GENRE_OPEN id=${genre.id} type=${genre.type} name=${genre.name}")
        searchGenreTitles = emptyList()
        searchGenrePage = 0
        searchGenreTotalPages = 1
        searchGenreLoadingMore = false
        searchGenrePageError = null
        searchError = null
        searchGenreLoading = true
        if (genre.type == "movie" && !vidSrcSnapshot.ready) { searchGenreLoading = false; return }
        scope.launch {
            try {
                val found = searchRepo.genreTitlesPage(genre, 1)
                if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources))) {
                    searchGenreTitles = found.titles
                    searchGenrePage = found.page
                    searchGenreTotalPages = found.totalPages
                    Log.i("JA_SEARCH", "GENRE_PAGE id=${genre.id} page=${found.page} count=${found.titles.size}")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) { if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources))) searchError = ex.message }
            finally { if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources))) searchGenreLoading = false }
        }
    }
    fun loadMoreGenre() {
        val genre = searchGenre ?: return
        if (genre.type == "movie" && !vidSrcSnapshot.ready) return
        if (searchGenreLoading || searchGenreLoadingMore || searchGenrePage == 0 ||
            searchGenrePage >= searchGenreTotalPages || searchGenrePage >= 500) return
        val revision = genreSearchRevision
        val requestGeneration = catalogueGeneration
        val requestSources = sourceDataVersion
        val nextPage = searchGenrePage + 1
        searchGenreLoadingMore = true
        searchGenrePageError = null
        scope.launch {
            try {
                val found = searchRepo.genreTitlesPage(genre, nextPage)
                if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources)) && searchGenre == genre) {
                    searchGenreTitles = (searchGenreTitles + found.titles).distinctBy { it.type to it.id }
                    searchGenrePage = found.page
                    searchGenreTotalPages = found.totalPages
                    Log.i("JA_SEARCH", "GENRE_MORE id=${genre.id} page=${found.page} total=${searchGenreTitles.size}")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) {
                if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources))) searchGenrePageError = "Couldn't load more titles: ${ex.message}"
            } finally {
                if (genreSearchRevision == revision && catalogueGeneration == requestGeneration && (genre.type != "movie" || sourcesCurrent(requestSources))) searchGenreLoadingMore = false
            }
        }
    }
    fun exitGenre() {
        genreSearchRevision++
        searchGenre = null
        searchGenreLoading = false
        searchGenreLoadingMore = false
        pendingSearchRestore = genreDirectoryBookmark
    }
    fun loadMoreGenreRow(type: String, row: GenreRow) {
        val key="$type:${row.genreId}"
        if(genresLoading || genreRowLoading[key]==true || !row.hasMore)return
        val requestSources=sourceDataVersion
        val requestDate=catalogueDate
        val requestGeneration=catalogueGeneration
        val genreRepo=if(type=="movie")movieCatalogueRepo else repo
        genreRowLoading[key]=true;genreRowErrors.remove(key)
        scope.launch {
            try {
                val next=genreRepo.moreGenre(type,row)
                if(java.time.LocalDate.now()!=requestDate || catalogueGeneration!=requestGeneration || !sourcesCurrent(requestSources))return@launch
                val currentType=if(tab=="Movies")"movie" else if(tab=="TV")"tv" else ""
                val currentView=if(tab=="Movies")moviesView else tvView
                if(currentType==type && currentView=="Genres") {
                    genreRows=genreRows.map { if(it.genreId==row.genreId)next else it }
                    val previousIds=row.titles.map { it.id }.toSet()
                    val visible=outsideOther(next.titles)
                    val firstNew=visible.indexOfFirst { it.id !in previousIds }
                    if(firstNew>=0) {
                        genreScrollStates["$tab:${row.name}"]?.scrollToItem(firstNew)
                        val title=visible[firstNew]
                        titleReturnFocus.focus("$tab:Genres:${row.name}:${title.type}:${title.id}")
                    }
                }
            }catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(ex:Exception){genreRowErrors[key]="Couldn't load this genre. Select Retry."}
            finally{genreRowLoading[key]=false}
        }
    }
    fun loadMorePopular() {
        if (!vidSrcSnapshot.ready) return
        if (popularLoading || popularPage >= popularTotalPages || popularPage >= 500) return
        val requestSources = sourceDataVersion
        val requestDate = catalogueDate
        val requestGeneration = catalogueGeneration
        popularLoading = true
        popularError = null
        var fetchPage=popularPage+1
        scope.launch {
            try {
                val batch=JaCatalogBatch(popularPage,popularTotalPages,5)
                while(batch.hasNext()) {
                    fetchPage=batch.nextPage
                    val found = searchRepo.popularMoviesPage(fetchPage)
                    if (java.time.LocalDate.now() != requestDate || catalogueGeneration != requestGeneration || !sourcesCurrent(requestSources)) return@launch
                    batch.accept(found.page,found.totalPages)
                    popularTitles = (popularTitles + found.titles).distinctBy { it.type to it.id }
                    popularPage = batch.lastPage
                    popularTotalPages = batch.totalPages
                    found.titles.forEach { JaVidSrcCatalog.observe(it) }
                    Log.i("JA_MOVIES", "POPULAR_PAGE page=${found.page} total=${popularTitles.size} batchPages=5")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) {
                if (java.time.LocalDate.now() == requestDate && catalogueGeneration == requestGeneration && sourcesCurrent(requestSources)) popularError = "Couldn't load popular movies: ${ex.message}"
                Log.w("JA_MOVIES", "POPULAR_LOAD_FAILED page=$fetchPage", ex)
            } finally { if (java.time.LocalDate.now() == requestDate && catalogueGeneration == requestGeneration && sourcesCurrent(requestSources)) popularLoading = false }
        }
    }
    fun loadMoreOther() {
        if (otherLoading || otherPage >= otherTotalPages || otherPage >= 500) return
        val nextPage = otherPage + 1
        val requestSources = sourceDataVersion
        val requestDate = catalogueDate
        val requestGeneration = catalogueGeneration
        otherLoading = true; otherError = null
        scope.launch {
            try {
                val found = searchRepo.otherMoviesPage(nextPage)
                if (java.time.LocalDate.now() != requestDate || catalogueGeneration != requestGeneration || !sourcesCurrent(requestSources)) return@launch
                otherTitles = (otherTitles + found.titles).distinctBy { it.id }
                otherPage = found.page
                // A filtered batch may be empty while later source pages still match.
                otherTotalPages = found.totalPages
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) { if (java.time.LocalDate.now() == requestDate && catalogueGeneration == requestGeneration && sourcesCurrent(requestSources)) otherError = "Couldn't load Other movies: ${ex.message}" }
            finally { if (java.time.LocalDate.now() == requestDate && catalogueGeneration == requestGeneration && sourcesCurrent(requestSources)) otherLoading = false }
        }
    }
    fun loadMorePopularTV() {
        if (tvPopularLoading || tvPopularPage >= tvPopularTotalPages || tvPopularPage >= 500) return
        tvPopularLoading = true
        tvPopularError = null
        var fetchPage = tvPopularPage + 1
        scope.launch {
            try {
                val batch = JaCatalogBatch(tvPopularPage,tvPopularTotalPages,5)
                while (batch.hasNext()) {
                    fetchPage = batch.nextPage
                    val found = searchRepo.popularShowsPage(fetchPage)
                    val totalPages = if (found.titles.isEmpty()) found.page else found.totalPages
                    batch.accept(found.page,totalPages)
                    tvPopularTitles = (tvPopularTitles + found.titles).distinctBy { it.type to it.id }
                    tvPopularPage = batch.lastPage
                    tvPopularTotalPages = batch.totalPages
                    Log.i("JA_TV", "POPULAR_PAGE page=${found.page} total=${tvPopularTitles.size} batchPages=5")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) {
                tvPopularError = "Couldn't load popular TV shows: ${ex.message}"
                Log.w("JA_TV", "POPULAR_LOAD_FAILED page=$fetchPage", ex)
            } finally { tvPopularLoading = false }
        }
    }
    val musicPlayback = remember {
        JaMusicLabService.state.map { it.running && it.queue.isNotEmpty() }.distinctUntilChanged()
    }
    val musicActive by musicPlayback.collectAsState(initial = false)
    val musicLabState by JaMusicLabService.state.collectAsState()
    val deezerState by JaMusicService.state.collectAsState()
    val musicAudioActive =
        (musicLabState.running && (musicLabState.playing || musicLabState.busy)) ||
            (deezerState.running && (deezerState.playing || deezerState.loading))
    val keepPlayerScreenAwake = playback != null || playbackLoading || liveActive || musicAudioActive ||
        (weatherOpen && weather.weatherStar && weather.sound)
    val playerWindow = (LocalContext.current as? Activity)?.window
    DisposableEffect(playerWindow, keepPlayerScreenAwake) {
        if (keepPlayerScreenAwake) {
            playerWindow?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            playerWindow?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (keepPlayerScreenAwake) {
                playerWindow?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
    val playbackBusy = playback != null || playbackLoading || liveActive || musicActive || weatherOpen
    val idleCheckChannels = liveTv.channels
    val idleChecksAllowed = !playbackBusy && !exiting && (tab != "IPTV" || liveTv.previewChannel == null)
    LaunchedEffect(lifecycleOwner, idleChecksAllowed, idleCheckChannels) {
        if (idleChecksAllowed && idleCheckChannels.any { it.urls.isNotEmpty() }) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(15_000)
                while (isActive) {
                    liveTv.repository.checkIdleSources(idleCheckChannels)
                    delay(45_000)
                }
            }
        }
    }
    LaunchedEffect(playbackBusy, catalogueGeneration, catalogueDate) {
        JaVidSrcCatalog.playbackBusy(playbackBusy)
        if (!playbackBusy) {
            delay(1500)
            JaVidSrcCatalog.refreshOverdue()
        }
    }
    LaunchedEffect(playback,playbackLoading,liveActive,weatherOpen,weather.sound) {
        val videoActive = playback != null || playbackLoading || liveActive || (weatherOpen&&weather.weatherStar&&weather.sound)
        JaMusicService.setVideoActive(videoActive)
        JaMemoryPolicy.setVideoPlaybackActive(playback != null || liveActive)
    }
    val catalogueVisible = sectionStage == JaSectionStage.CONTENT && !liveTv.fullscreen && selected == null && selectedPerson == null && playback == null && !playbackLoading && !exiting
    // Compose retains LazyGridState and may restore focus to a poster several
    // rows down when Android resumes JA from Home or the lock screen. Return the
    // Movie Popular view to its first row and put focus back on its view tab.
    LaunchedEffect(appResumeGeneration, tab, moviesView, catalogueVisible) {
        if (appResumeGeneration > 0 && tab == "Movies" && moviesView == "Popular" && catalogueVisible) {
            withFrameNanos { }
            withFrameNanos { }
            popularGridState.scrollToItem(0)
            runCatching { subRequester.requestFocus() }
            Log.i("JA_STARTUP", "MOVIE_POPULAR_RESET reason=app-resume index=0")
        }
    }
    // Invalidate promptly, but defer catalogue requests until playback/details are closed.
    LaunchedEffect(catalogueGeneration, catalogueDate, catalogueVisible, tab, searchGenre, sourceDataVersion) {
        val genre = searchGenre
        if (catalogueVisible && tab == "Search" && genre != null &&
            (searchGenreDataGeneration != catalogueGeneration || (genre.type == "movie" && searchGenreSources != sourceDataVersion)) &&
            (genre.type != "movie" || vidSrcSnapshot.ready)) browseGenre(genre, refreshing = true)
    }
    LaunchedEffect(tab, if (tab == "Movies") moviesView else tvView, catalogueDate, catalogueGeneration, catalogueVisible, sourceDataVersion, vidSrcSnapshot.ready) {
        if (!catalogueVisible) return@LaunchedEffect
        when (tab) {
            "Home" -> {
                if (popularPage == 0 && !popularLoading && vidSrcSnapshot.ready) loadMorePopular()
                if (tvPopularPage == 0 && !tvPopularLoading) loadMorePopularTV()
            }
            "Movies" -> if (moviesView == "Popular" && popularPage == 0 && !popularLoading) {
                loadMorePopular()
            } else if (moviesView == "Other" && otherPage == 0 && !otherLoading) {
                loadMoreOther()
            }
            "TV" -> if (tvView == "Popular" && tvPopularPage == 0 && !tvPopularLoading) {
                loadMorePopularTV()
            }
        }
    }
    // Fetch the existing genre rows only when the corresponding Genres view is selected.
    // Popular switching keeps the previously fetched pages and individual grid scroll positions.
    LaunchedEffect(tab, if (tab == "Movies") moviesView else tvView, catalogueDate, catalogueGeneration, catalogueVisible, sourceDataVersion) {
        if (!catalogueVisible) return@LaunchedEffect
        if (tab != "IPTV") refreshHistory()
        when (tab) {
            "Movies", "TV" -> {
                val activeView = if (tab == "Movies") moviesView else tvView
                if (activeView == "Genres") {
                    results = emptyList()
                    val genreType = if (tab == "Movies") "movie" else "tv"
                    if (genreType == "movie" && !vidSrcSnapshot.ready) {
                        genreRows = emptyList(); genresLoading = true; return@LaunchedEffect
                    }
                    val genreRepo = if (genreType == "movie") movieCatalogueRepo else repo
                    genreRows = genreRepo.cachedGenreRows(genreType).orEmpty()
                    genresLoading = genreRows.isEmpty()
                    error = null
                    try { genreRows = genreRepo.genreRows(genreType) { partial ->
                        genreRows = partial
                    } }
                    catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (e: Exception) { error = e.message }
                    finally { genresLoading = false }
                }
            }
            "Search" -> { error = null }
            // Favorite posters derive directly from the current history state;
            // a freshly added/removed favorite should never show stale results.
            "Favorites" -> Unit
            "Continue" -> Unit // Derive cards directly from current history below.
        }
    }
    // DETAILS_NAV v1.1.4b: retain every title/person route so Back returns to its caller.
    LaunchedEffect(Unit) { Log.i("JA_DETAILS_NAV", "v1.1.4b navigation patch active") }
    fun showTitle(item: TitleItem, resumeEpisode: Pair<Int, Int>? = null) {
        pendingCastFocus = null
        pendingEpisodeFocus = null
        pendingPlayFocus = true
        titleScrollBookmarks.remove("${item.type}:${item.id}")
        selected = item; episodes = emptyList(); seasons = emptyList()
        detailsResumeEpisode = if (item.type == "tv") {
            val candidate = resumeEpisode ?: history.firstOrNull {
                it.mediaId == item.id && it.mediaType == "tv" && it.season > 0 && it.episode > 0 &&
                    it.positionMs > 0 && WatchedStore.key(item.id, "tv", it.season, it.episode) !in watched
            }?.let { it.season to it.episode }
            candidate?.takeIf { it.first > 0 && it.second > 0 &&
                WatchedStore.key(item.id, "tv", it.first, it.second) !in watched }
        } else null
        episodesLoading = item.type == "tv"; episodesError = null
        JaVidSrcCatalog.observe(item)
        // Details load TMDB metadata only; no provider HTTP or hidden-video tests.
        Log.i("JA_SERVERS", "DETAILS_NO_PROBES type=${item.type} tmdb=${item.id}")
        if (item.type == "tv") scope.launch {
            try {
                val loadedSeasons = repo.seasons(item.id)
                val target = try {
                    JaDetailsEpisodeResolver.resolve(item.id, loadedSeasons, resumeEpisode, history, watched,
                        delayTvEpisodes) { s -> repo.episodes(item.id, s) }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                  catch (problem: Exception) {
                    Log.w("JA_DETAILS_NAV", "Episode target unavailable for ${item.id}", problem)
                    null
                }
                val savedEpisode = target?.episode
                val selectedSeason = target?.season ?: detailsResumeEpisode?.first?.takeIf { it in loadedSeasons }
                    ?: loadedSeasons.firstOrNull() ?: 1
                // Ignore an old response if the user has already navigated away.
                if (selected?.id == item.id && selected?.type == item.type) {
                    detailsResumeEpisode = savedEpisode
                    if (resumeEpisode != null && savedEpisode != null) {
                        pendingEpisodeFocus = savedEpisode
                        pendingPlayFocus = false
                    }
                    seasons = loadedSeasons; season = selectedSeason
                    if (loadedSeasons.isEmpty()) episodesLoading = false
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) { if (selected?.id == item.id) {
                error = e.message; episodesError = "Seasons unavailable. Reopen this title to retry."; episodesLoading = false
            } }
        }
    }
    fun open(item: TitleItem, fromDetails: Boolean = false, resumeEpisode: Pair<Int, Int>? = null) {
        if (!fromDetails && tab == "Search" && selected == null && selectedPerson == null) {
            searchReturnBookmark = searchGridState.firstVisibleItemIndex to searchGridState.firstVisibleItemScrollOffset
        }
        val previousTitle = selected
        if (fromDetails && (previousTitle != null || selectedPerson != null)) {
            detailsBackStack.add(DetailReturnPoint(previousTitle, selectedPerson))
        } else if (!fromDetails) {
            detailsBackStack.clear()
        }
        Log.i("JA_DETAILS_NAV", "OPEN_TITLE id=${item.id} type=${item.type} viaDetails=$fromDetails depth=${detailsBackStack.size}")
        selectedPerson = null
        showTitle(item, resumeEpisode)
    }
    fun openPerson(person: TmdbPersonCredit) {
        pendingEpisodeFocus = null
        pendingPlayFocus = false
        pendingCastFocus = null
        if (tab == "Search" && selected == null && selectedPerson == null) {
            searchReturnBookmark = searchGridState.firstVisibleItemIndex to searchGridState.firstVisibleItemScrollOffset
        }
        // From title details, remember the title. From Search, return straight to Search.
        if (selected != null || selectedPerson != null) {
            detailsBackStack.add(DetailReturnPoint(selected, selectedPerson,
                castId = if (selectedPerson == null && selected != null) person.id else null))
        } else {
            detailsBackStack.clear()
        }
        selectedPerson = person
        Log.i("JA_DETAILS_NAV", "OPEN_PERSON id=${person.id} name=${person.name} depth=${detailsBackStack.size}")
    }
    fun backFromDetails() {
        if (detailsBackStack.isNotEmpty()) {
            val previous = detailsBackStack.removeAt(detailsBackStack.lastIndex)
            selectedPerson = previous.person
            if (previous.title == null) {
                selected = null
                episodes = emptyList()
                seasons = emptyList()
            } else if (selected?.id != previous.title.id || selected?.type != previous.title.type) {
                showTitle(previous.title)
            }
            if (previous.person == null && previous.title != null && previous.castId != null) {
                pendingPlayFocus = false
                pendingCastFocus = "${previous.title.type}:${previous.title.id}" to previous.castId
            }
            Log.i("JA_DETAILS_NAV", "BACK_TO_${if (previous.person == null) "TITLE" else "PERSON"} id=${previous.title?.id ?: 0} depth=${detailsBackStack.size}")
        } else {
            selectedPerson = null
            selected = null
            titleReturnFocus.returned()
            Log.i("JA_DETAILS_NAV", "BACK_TO_CATALOG depth=0")
        }
        if (tab == "Search" && selected == null && selectedPerson == null) {
            pendingSearchRestore = searchReturnBookmark
        }
    }
    var resumePrompt by remember { mutableStateOf<PlaybackRequest?>(null) }
    var resumePositionMs by remember { mutableStateOf(0L) }
    var restartFromBeginning by remember { mutableStateOf(false) }
    var resumeLookupBusy by remember { mutableStateOf(false) }
    var nextEpisodeCandidate by remember { mutableStateOf<Pair<Int, EpisodeItem>?>(null) }
    fun episodeAllowed(item: TitleItem, s: Int, e: Int): Boolean {
        if (item.type != "tv" || !delayTvEpisodes) return true
        val ep = if (selected?.id == item.id && selected?.type == "tv")
            episodes.firstOrNull { it.season == s && it.episode == e } else null
        val resolved = nextEpisodeCandidate?.takeIf { it.first == item.id }?.second
            ?.takeIf { it.season == s && it.episode == e }
        val releaseEpisode = ep ?: resolved
        val allowed = releaseEpisode != null && JaEpisodeReleaseRules.visible(releaseEpisode.airDate, java.time.LocalDate.now(), true)
        if (!allowed) error = "This episode is not available under the release-date filter."
        return allowed
    }
    fun startPlayback(item: TitleItem, s: Int = 0, e: Int = 0, startAtMs: Long = 0L,
        restart: Boolean = false, titleDetails: TmdbTitleDetails? = null) {
        if (!episodeAllowed(item, s, e)) return
        JaMusicService.setVideoActive(true)
        // Direct playback: no HTTP preflight, no detached verification, and no
        // HTTP ranking. TV seasons can reuse a locally learned working source.
        playbackEpisodeTarget = if(item.type=="tv")s to e else null
        pendingEpisodeFocus = null
        pendingPlayFocus = false
        resumePositionMs = startAtMs
        restartFromBeginning = restart
        playbackSessionId += 1
        error = null
        playback = null
        playbackChoices = emptyList()
        playbackChoiceIndex = 0
        playbackLoading = true
        Log.d("JA_PLAYBACK", "Play clicked: ${item.title} (${item.type}, TMDB ${item.id})")
        scope.launch {
            try {
                val r = PlaybackRequest(item, s, e, titleDetails = titleDetails)
                request = r
                // The registry is synchronous: no network wait before GeckoView.
                val registered = provider.choices(r)
                val enabledCandidates = jaAllowedSourceChoices(registered, playbackSourceOrder)
                // Apply verified provider-domain migrations after the normal
                // source allowlist so redirects never enable a provider the
                // user has disabled. Pending redirects remain additional
                // choices until playback on the replacement is confirmed.
                val candidates = serverDomainLedger.apply(enabledCandidates)
                Log.i("JA_SERVERS", "SOURCE_ALLOWLIST type=${r.media.type} tmdb=${r.media.id} " +
                    "registered=${registered.size} enabled=${enabledCandidates.size} " +
                    "redirectChoices=${candidates.size - enabledCandidates.size} " +
                    "order=${candidates.joinToString(",") { it.id }}")
                // Movies keep the default allowlist order. A TV episode may
                // promote only the working provider learned for its own season.
                // This is a local preference lookup, never an HTTP preflight.
                val choices = preferredSourceReset.rankTvSeason(r, candidates)
                Log.i("JA_SERVERS", "SOURCE_START_ORDER " +
                    "type=${r.media.type} tmdb=${r.media.id} season=${r.season} " +
                    "order=${choices.joinToString(",") { it.id }} " +
                    "preference=tv-season-only")
                if (choices.isEmpty()) {
                    error = "No configured playback source for this TMDB title."
                    return@launch
                }
                playbackChoices = choices
                playbackChoiceIndex = 0
                playback = choices.first().source
                Log.i("JA_SOURCES", "SOURCE_START id=${choices.first().id} count=${choices.size} " +
                    "type=${item.type} tmdb=${item.id} scan=disabled")
                val old = dao.find(item.id, item.type, s, e)
                dao.save(WatchItem(item.id, item.type, s, e, item.title, item.poster, old?.favorite ?: false, old?.positionMs ?: 0))
                refreshHistory()
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (ex: Exception) {
                error = "Playback lookup failed: ${ex.message ?: "Unknown error"}"
                Log.e("JA_PLAYBACK", "Playback lookup failed", ex)
            } finally {
                playbackLoading = false
            }
        }
    }
    fun play(item: TitleItem, s: Int = 0, e: Int = 0, titleDetails: TmdbTitleDetails? = null) {
        if (!episodeAllowed(item, s, e)) return
        if (resumeLookupBusy) return
        resumeLookupBusy = true
        scope.launch {
            try {
                val saved = dao.find(item.id, item.type, s, e)
                if (saved != null && saved.positionMs >= 5_000L && WatchedStore.key(item.id, item.type, s, e) !in watched) {
                    resumePositionMs = saved.positionMs
                    resumePrompt = PlaybackRequest(item, s, e, titleDetails = titleDetails)
                } else startPlayback(item, s, e, titleDetails = titleDetails)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (problem: Exception) { error = "Could not load saved progress. Please try again." }
            finally { resumeLookupBusy = false }
        }
    }
    resumePrompt?.let { pending ->
        JaCompactContent {
        AlertDialog(
            onDismissRequest = { resumePrompt = null },
            title = { Text("Continue watching?") },
            text = { Text("Resume ${pending.media.title} at ${resumePositionMs / 60_000}:${((resumePositionMs / 1000) % 60).toString().padStart(2, '0')}?") },
            confirmButton = { JaTextButton(onClick = {
                resumePrompt = null
                startPlayback(pending.media, pending.season, pending.episode, resumePositionMs,
                    titleDetails = pending.titleDetails)
            }) { Text("Resume") } },
            dismissButton = { JaTextButton(onClick = {
                resumePrompt = null
                scope.launch {
                    try {
                        dao.updateProgress(pending.media.id, pending.media.type, pending.season, pending.episode, 0L, System.currentTimeMillis())
                    startPlayback(pending.media, pending.season, pending.episode, 0L, restart = true,
                        titleDetails = pending.titleDetails)
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (problem: Exception) { error = "Could not reset saved progress. Please try again." }
                }
            }) { Text("Start over") } }
        )
        }
    }
    fun nextPlaybackSource(reason: String, recordFailure: Boolean = true) {
        // No HTTP checks here either. All enabled sources are known from the
        // registry; actual GeckoView failures decide when to try the next one.
        val failed = playbackChoices.getOrNull(playbackChoiceIndex) ?: return
        if (recordFailure) request?.let { current ->
            serverPlaybackHistory.recordExplicitFailure(current, failed.id, reason)
            preferredSourceReset.recordTvSeasonFailure(current, failed.id)
        }
        val next = playbackChoiceIndex + 1
        if (next >= playbackChoices.size) {
            Log.w("JA_SOURCES", "SOURCES_EXHAUSTED reason=$reason")
            return
        }
        val target = playbackChoices[next]
        Log.w("JA_SOURCES", "SOURCE_FALLBACK from=${failed.id} to=${target.id} " +
            "reason=$reason scan=disabled")
        playbackChoiceIndex = next
        playback = target.source
    }
    fun closePlayback() {
        playback = null
        pendingPlayFocus = playbackReturnToPlay
        pendingEpisodeFocus = playbackEpisodeTarget
        refreshHistory()
    }
    val weatherHeader = remember(tab, moviesView, tvView, selected?.id, selectedPerson?.id) { JaWeatherHeaderState() }
    LaunchedEffect(tab, selected?.id, selectedPerson?.id, playback, searchGenre, blockerTools) {
        exitGate.reset()
    }
    BackHandler {
        if (exiting) return@BackHandler
        when {
            weatherOpen -> { weatherOpen = false; weatherReturnFocus = true }
            playback != null -> {
                Log.i("JA_SOURCES", "PLAYER_CLOSED reason=ANDROID_BACK")
                closePlayback()
            }
            selected != null || selectedPerson != null -> backFromDetails()
            phone && tab == "Settings" && settingsSection != null -> settingsSection = null
            sectionStage == JaSectionStage.SUB -> focusMain()
            sectionStage == JaSectionStage.MAIN || (phone && tab == "Home") -> {
                if (exitGate.press(android.os.SystemClock.elapsedRealtime())) {
                    exiting = true
                    liveTv.stopPlayback(); JaMusicLabService.stop(appContext); JaMusicService.stop(appContext)
                    scope.launch {
                        try { kotlinx.coroutines.withTimeoutOrNull(2_000L) { PlaybackProgress.flush() } }
                        finally { activity?.closeFromDoubleBack() }
                    }
                } else android.widget.Toast.makeText(appContext, "Press Back again to exit", android.widget.Toast.LENGTH_SHORT).show()
            }
            tab == "IPTV" && liveTv.fullscreen -> { liveTv.fullscreen = false }
            tab == "IPTV" -> focusSub()
            tab == "Music" && JaMusicService.back() -> exitGate.reset()
            tab == "Search" && searchGenre != null -> exitGenre()
            else -> focusSub()
        }
    }
    if (exiting) {
        Box(Modifier.fillMaxSize().background(bg), contentAlignment = Alignment.Center) {
            Text("Closing JA…", color = Color.White)
        }
        return
    }
    if (weatherOpen) {
        JaWeatherPage(weather, onClose = { weatherOpen = false; weatherReturnFocus = true },
            onSettings = { weatherOpen = false; tab = "Settings"; menuCategory = tab; settingsSection = "Tabs"; sectionStage = if (phone) JaSectionStage.CONTENT else JaSectionStage.SUB; selected = null; selectedPerson = null; detailsBackStack.clear() },
            onWeatherChannel = { weatherOpen=false;tab="IPTV";menuCategory=tab;sectionStage=JaSectionStage.CONTENT;selected=null;selectedPerson=null;detailsBackStack.clear();liveTv.tune(jaWeatherChannel(),true) })
        return
    }
    blockerTools?.let { pages ->
        JaBlockerTools(pages = pages, onClose = { blockerTools = null })
        return
    }
    // Playback occupies the entire activity instead of the catalog's padded column.
    if (playback != null) {
        val activeRequest = request
        var playbackEnded by remember(activeRequest) { mutableStateOf(false) }
        var overlayVisible by remember(activeRequest) { mutableStateOf(false) }
        var thresholdShown by remember(activeRequest) { mutableStateOf(false) }
        var relatedShows by remember(activeRequest) { mutableStateOf(emptyList<TitleItem>()) }
        LaunchedEffect(activeRequest) {
            if (activeRequest != null && activeRequest.media.type in listOf("tv", "movie")) {
                try { relatedShows = if (activeRequest.media.type == "tv") repo.relatedTvShows(activeRequest.media.id)
                    else repo.relatedMovies(activeRequest.media.id) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (problem: Exception) { Log.w("JA_EPISODES", "RELATED_SHOWS_LOOKUP_FAILED", problem) }
            }
        }
        LaunchedEffect(activeRequest, delayTvEpisodes) {
            nextEpisodeCandidate = null
            if (activeRequest?.media?.type == "tv" && activeRequest.season > 0 && activeRequest.episode > 0) {
                try {
                    val next = resolveNextEpisode(repo, activeRequest, delayTvEpisodes)
                    if (next != null) nextEpisodeCandidate = activeRequest.media.id to next
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (problem: Exception) { Log.w("JA_EPISODES", "NEXT_EPISODE_LOOKUP_FAILED", problem) }
            }
        }
        // Each fallback must own a fresh Compose player generation. Dispose
        // the previous GeckoSession and its frame-rate matcher rather than
        // inheriting frame statistics or display decisions from that server.
        // The source index is included because the preferred-source order may
        // differ after learning/reset and the URL need not be the only key.
        val playingSourceId = playbackChoices.getOrNull(playbackChoiceIndex)?.id ?: "unknown"
        key(playbackSessionId, playbackChoiceIndex, playingSourceId) {
        PlayerScreen(
            source = playback!!, request = request, dao = dao,
            resumePositionMs = resumePositionMs,
            restartFromBeginning = restartFromBeginning,
            onRetry = { playbackSessionId += 1 },
            onDisableBlockerAndRetry = {
                adBlockerMode = JaGeckoAdBlockers.OFF
                settings.adBlockerMode = JaGeckoAdBlockers.OFF
                playbackSessionId += 1
            },
            onPositionChanged = { resumePositionMs = it; restartFromBeginning = false },
            onPlaybackProgress = { position, duration ->
                if (showOverlayAtWatched && !thresholdShown && !playbackEnded && activeRequest != null &&
                    JaWatchRules.isWatched(activeRequest.media.type, position, duration)) {
                    thresholdShown = true
                    overlayVisible = true
                }
            },
            onEpisodeEnded = {
                if (activeRequest != null) {
                    playbackEnded = true
                    overlayVisible = true
                    scope.launch {
                        PlaybackProgress.flush()
                        PlaybackProgress.setWatched(dao, activeRequest.media.id, activeRequest.media.type,
                            activeRequest.season, activeRequest.episode, true)
                    }
                }
            },
            showBack = showBack, showRestore = showRestore,
            showDiagnostics = showPlayerDiagnostics,
            matchTvFrameRate = matchTvFrameRate,
            matchTvResolution = matchTvResolution,
            matchStreamQuality = matchStreamQuality,
            useExoForEmbeddedStreams = useExoForEmbeddedStreams,
            parallelProviderDiscovery = parallelProviderDiscovery,
            allowGeckoFallback = allowGeckoFallback,
            exoMasterQueryFallback = exoMasterQueryFallback,
            exoResizeMode = exoResizeMode,
            onExoResizeModeSelected = { mode -> exoResizeMode = mode; settings.exoResizeMode = mode },
            exoAdaptiveBandwidth = exoAdaptiveBandwidth,
            adBlockerMode = adBlockerMode,
            currentSourceLabel = playbackChoices.getOrNull(playbackChoiceIndex)?.label ?: "Source",
            currentSourceId = playingSourceId,
            providerChoices = playbackChoices,
            onSelectProvider = { choice ->
                val selectedIndex = playbackChoices.indexOfFirst { it.id == choice.id }
                if (selectedIndex >= 0 && selectedIndex != playbackChoiceIndex) {
                    Log.i("JA_SOURCES", "MANUAL_PROVIDER_SELECTED from=$playingSourceId to=${choice.id}")
                    playbackChoiceIndex = selectedIndex
                    playback = playbackChoices[selectedIndex].source
                    playbackSessionId += 1
                }
            },
            favoriteInitially = request?.let { active ->
                history.any { it.mediaId == active.media.id && it.mediaType == active.media.type && it.favorite }
            } ?: false,
            onToggleFavorite = {
                request?.let { active -> scope.launch {
                    try {
                        val old = dao.find(active.media.id, active.media.type, 0, 0)
                        dao.save(WatchItem(active.media.id, active.media.type, title = active.media.title,
                            poster = active.media.poster, favorite = !(old?.favorite ?: false),
                            positionMs = old?.positionMs ?: 0L))
                        refreshHistory()
                    } catch (problem: Exception) {
                        error = "Could not save favorite. Please try again."
                    }
                } }
            },
            hasNextSource = playbackChoiceIndex < playbackChoices.lastIndex,
            discoveryChoices = playbackChoices.drop(playbackChoiceIndex + 1),
            onTryNextSource = { nextPlaybackSource("MANUAL_NEXT_SERVER", recordFailure = false) },
            onSourceStarted = { startedSource ->
                val current = playbackChoices.firstOrNull { it.source == startedSource }
                val activeRequest = request
                if (current != null && activeRequest != null) {
                    // Alias hosts are only promoted after foreground video
                    // activity, never just an HTTP 301 or a headless probe.
                    // Keep CineJoy's stable ID in playback history.
                    val canonicalId = if (current.id == "cinejoy") {
                        "cinejoy"
                    } else {
                        serverDomainLedger.onMediaStarted(
                            current, provider.choices(activeRequest)
                                .filter { isJaPlaybackSourceEnabled(it.id) }
                        )
                    }
                    serverPlaybackHistory.recordVideoStarted(activeRequest, canonicalId)
                    // Relearn only successes observed AFTER the global reset.
                    preferredSourceReset.recordVideoStarted(activeRequest, canonicalId)
                    // Learn the enabled provider actually used, not an alias host.
                    preferredSourceReset.recordTvSeasonStarted(activeRequest, current.id)
                    Log.i("JA_SERVERS", "VIDEO_STARTED_RECORDED provider=$canonicalId " +
                        "series=${activeRequest.media.type == "tv"} tmdb=${activeRequest.media.id} " +
                        "season=${activeRequest.season} episode=${activeRequest.episode}")
                }
            },
            onTopLevelRedirect = { target ->
                val active = playbackChoices.getOrNull(playbackChoiceIndex)
                val playingRequest = request
                if (active != null && playingRequest != null && active.id != "cinejoy") {
                    serverDomainLedger.observeNavigationRedirect(
                        active, target, provider.choices(playingRequest)
                            .filter { isJaPlaybackSourceEnabled(it.id) }
                    )
                }
            },
            onSourceFailure = { failedSource, reason ->
                // Ignore delayed reports emitted after a different player opened.
                if (playback == failedSource) {
                    request?.let {
                        serverPlaybackHistory.recordExplicitFailure(it, playingSourceId, reason)
                        preferredSourceReset.recordTvSeasonFailure(it, playingSourceId)
                    }
                    if (playbackChoiceIndex < playbackChoices.lastIndex) {
                        Log.i("JA_SOURCES", "SOURCE_AUTO_ADVANCE reason=$reason from=$playingSourceId " +
                            "next=${playbackChoices.getOrNull(playbackChoiceIndex + 1)?.id ?: "none"}")
                        // The failure has already been recorded above.
                        nextPlaybackSource(reason, recordFailure = false)
                    }
                }
            },
            onClose = {
                Log.i("JA_SOURCES", "PLAYER_CLOSED reason=PLAYER_BACK_BUTTON")
                closePlayback()
            }
        )
        }
        val next = nextEpisodeCandidate?.takeIf { it.first == activeRequest?.media?.id }?.second
        if (overlayVisible && activeRequest != null && (activeRequest.media.type == "movie" || next != null || relatedShows.isNotEmpty())) {
            JaNextEpisodeOverlay(activeRequest.media, next, relatedShows,
                if (playbackEnded) episodeAutoplayDelay else JaEpisodeAutoplayDelay.OFF,
                allowContinue = !playbackEnded, onDismiss = { overlayVisible = false; if (playbackEnded) closePlayback() }, onPlay = {
                overlayVisible = false
                if (next != null) play(activeRequest.media, next.season, next.episode, activeRequest.titleDetails)
            }, onShow = { show ->
                overlayVisible = false
                closePlayback()
                open(show, fromDetails = true)
            })
        }
        return
    }
    val sections = when (menuCategory) {
            "Home" -> emptyList()
            "Movies" -> listOf("Popular", "Genres", "Other", "Favorites", "Continue")
            "TV" -> listOf("Popular", "Genres", "Networks", "Favorites", "Continue")
            "Anime" -> listOf("Movies", "TV", "Popular", "New Series", "Favorites", "Continue")
            "IPTV" -> emptyList()
            "Music" -> emptyList()
            "Search" -> emptyList()
            "Settings" -> settingsGroups
            else -> emptyList()
        }
    val current = when (menuCategory) {
            "Movies" -> moviesView
            "TV" -> tvView
            "Anime" -> animeView
            "IPTV" -> liveTv.source
            "Music" -> musicSection
            "Search" -> searchMode.label
            "Settings" -> settingsSection ?: lastSections["Settings"]
            else -> "Dashboard"
        }
    fun openSection(section: String, preserveReturnFocus: Boolean = false) {
                homeMusicCard = null
                if (!preserveReturnFocus) titleReturnFocus.clear()
                exitGate.reset()
                tab = menuCategory; selected = null; selectedPerson = null; detailsBackStack.clear()
                lastSections[menuCategory] = section
                navigationLevel = 0
                when (menuCategory) {
                    "Movies" -> moviesView = section
                    "TV" -> tvView = section
                    "Anime" -> animeView = section
                    "IPTV" -> {
                        liveTv.lockAdultOnly(); liveTv.finishMove(false)
                        if (liveTv.source != section) { liveTv.source = section; liveTv.query = ""; liveTv.returnChannel = null }
                        liveTv.sidebarOpen = false
                    }
                    "Music" -> musicSection = section
                    "Search" -> {
                        val newMode = JaSearchMode.entries.first { it.label == section }
                        if (searchMode != newMode) {
                            searchMode = newMode
                            if (search.isNotBlank()) runSearch(search, newMode)
                        }
                    }
                    "Settings" -> settingsSection = section
                }
                sectionStage = JaSectionStage.CONTENT
    }
    fun openHomeMusic(card: JaMusicCatalog.Card? = null) {
        menuCategory = "Music"
        openSection("Home")
        homeMusicCard = card
    }
    val renderSettingsSection: @Composable (String, Boolean) -> Unit = { section, compact ->
        val content: @Composable () -> Unit = {
        Column(
            Modifier.widthIn(max = 620.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (section) {
                            "Account" -> {
                                JaAccountSyncSettings(dao, onCloudDataApplied = {
                                    liveTv.reloadPersonalFavorites()
                                    refreshHistory()
                                    JaMusicLibrary.notifyCloudRestore()
                                    recentSearches = searchHistoryStore.all()
                                    weather.reloadPreferences()
                                }, onSignedOut = onSignedOut)
                                JaUpdateSettings()
                                JaSettingsText("This product uses the TMDB API but is not endorsed or certified by TMDB.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                            }
                            "Ad Blocking" -> {
                                JaSettingsText("Embedded player ad blocking", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Choose one Firefox ad blocker. GeckoView initializes it when JA opens, and downloads the Mozilla-signed add-on only if needed. For a white-screen test, select Off to disable both uBlock and AdGuard. Popup windows and JS prompts remain blocked. Restart playback after changing this setting.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                    listOf(JaGeckoAdBlockers.UBLOCK to "uBlock Origin", JaGeckoAdBlockers.ADGUARD to "AdGuard",
                                        JaGeckoAdBlockers.OFF to "Off").forEach { (mode, name) ->
                                        TvFocusButton(onClick = {
                                            adBlockerMode = mode; settings.adBlockerMode = mode
                                            prewarmPlayerAdBlocker(appContext, mode)
                                        }, colors = jaButtonColors(adBlockerMode == mode)) {
                                            JaSettingsText(name)
                                        }
                                    }
                                }
                                JaSettingsText("Status: ${blockerStatus.message}", color =
                                    if (blockerStatus.phase == JaGeckoAdBlockers.Phase.FAILED ||
                                        blockerStatus.phase == JaGeckoAdBlockers.Phase.WARNING) Color(0xFFFFC48A) else Color.LightGray,
                                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                JaSettingsText("Enabled means Gecko started the extension; it does not verify its filter engine. Switching to Off waits for both filtering extensions to be disabled.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                if (adBlockerMode == JaGeckoAdBlockers.UBLOCK) {
                                    TvFocusButton(onClick = {
                                        blockerToolsError = null
                                        JaGeckoAdBlockers.managementPages(appContext) { pages, problem ->
                                            blockerTools = pages; blockerToolsError = problem
                                        }
                                    }, enabled = blockerStatus.mode == JaGeckoAdBlockers.UBLOCK &&
                                        blockerStatus.phase != JaGeckoAdBlockers.Phase.STARTING) { JaSettingsText("Open uBlock dashboard / logger") }
                                }
                                blockerToolsError?.let { JaSettingsText(it, color = Color(0xFFFFC48A), textAlign = TextAlign.Center) }
                            }
                            "Colors" -> JaColorSettings()
                            "Player" -> {
                                JaSettingsText("Watched overlays", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Show the next episode or similar movies when playback reaches the watched mark. When off, show the overlay at the end.",
                                    color = Color.LightGray, textAlign = TextAlign.Center)
                                TvSettingsToggle("Show overlay when marked watched", showOverlayAtWatched) {
                                    showOverlayAtWatched = it; settings.showOverlayAtWatched = it
                                }
                                JaSettingsText("Next episode autoplay", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Automatically play the next episode when its countdown finishes. Choose Off to select it manually.",
                                    color = Color.LightGray, textAlign = TextAlign.Center)
                                JaEpisodeAutoplayDelay.entries.forEach { option ->
                                    TvSettingsToggle(option.label, episodeAutoplayDelay == option) { selected ->
                                        if (selected) {
                                            episodeAutoplayDelay = option
                                            settings.episodeAutoplayDelay = option
                                        }
                                    }
                                }
                                JaSettingsText("IPTV buffer size", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Applies the next time you open an IPTV stream. Larger buffers and live offsets use more memory and add delay behind live.",
                                    color = Color.LightGray, textAlign = TextAlign.Center)
                                JaIptvBuffer.entries.forEach { option ->
                                    TvSettingsToggle(option.label, iptvBuffer == option) { selected ->
                                        if (selected) {
                                            iptvBuffer = option
                                            settings.iptvBuffer = option
                                        }
                                    }
                                }
                                JaSettingsText("Live stream delay", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("More delay keeps playback farther behind the live edge, giving slow segment downloads more time to recover. The playlist's available live window limits the result.",
                                    color = Color.LightGray, textAlign = TextAlign.Center)
                                JaIptvLiveOffset.entries.forEach { option ->
                                    TvSettingsToggle(option.label, iptvLiveOffset == option) { selected ->
                                        if (selected) {
                                            iptvLiveOffset = option
                                            settings.iptvLiveOffset = option
                                        }
                                    }
                                }
                                JaSettingsText("Player controls", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Choose which controls appear over GeckoView. Android's system Back action still exits playback.",
                                    color = Color.LightGray, textAlign = TextAlign.Center)
                                TvSettingsToggle("Show Back button", showBack) { showBack = it; settings.showBack = it }
                                TvSettingsToggle("Show Restore Episode button", showRestore) { showRestore = it; settings.showRestore = it }
                                JaSettingsText("Player diagnostics", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Show player diagnostics overlay", showPlayerDiagnostics) {
                                    showPlayerDiagnostics = it; settings.showPlayerDiagnostics = it
                                }
                                JaSettingsText("Shows provider, loading, media and navigation diagnostics over GeckoView. For DaddyLive and NTV Phoenix, open Inspect handoff to view the on-device network and playlist report.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                if (BuildConfig.JA_EXO_HANDOFF_ENABLED) {
                                    JaSettingsText("Embedded stream playback", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                    TvSettingsToggle("Play embedded streams with ExoPlayer", useExoForEmbeddedStreams) {
                                        useExoForEmbeddedStreams = it
                                        settings.useExoForEmbeddedStreams = it
                                    }
                                    JaSettingsText("When on, JA captures a stream request from GeckoView and opens it in ExoPlayer automatically. Applies to Movies, TV and embedded IPTV channels. If no supported stream is exposed, playback stays in GeckoView. Applies to the next playback.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    TvSettingsToggle("Parallel provider discovery", parallelProviderDiscovery) {
                                        parallelProviderDiscovery = it
                                        settings.parallelProviderDiscovery = it
                                    }
                                    JaSettingsText("Off by default: providers are inspected one at a time. When on, JA may inspect up to two providers simultaneously on higher-memory devices. This controls background discovery sessions; it does not change ExoPlayer playback or IPTV single-stream handling. Applies to the next playback.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    JaSettingsText("Preferred audio language", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                    TvFocusButton(onClick = {
                                        showAudioLanguageEditor = true
                                    }, colors = jaButtonColors(true)) {
                                        JaSettingsText("Preferred: $exoPreferredAudioLanguage • Change")
                                    }
                                    JaSettingsText("English (en) is preferred by default, regardless of device language. Enter another BCP 47 tag such as es-MX to prefer a different language. Applies to the next ExoPlayer playback; if there is no matching track, ExoPlayer uses its normal track selection.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    if (showAudioLanguageEditor) {
                                        AlertDialog(
                                            onDismissRequest = { showAudioLanguageEditor = false },
                                            title = { JaSettingsText("Preferred audio language") },
                                            text = {
                                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    JaSettingsText("Enter a BCP 47 tag, such as en, en-US, or es-MX. Leave blank to restore English (en).")
                                                    OutlinedTextField(
                                                        value = exoPreferredAudioLanguage,
                                                        onValueChange = { exoPreferredAudioLanguage = it.take(35) },
                                                        label = { JaSettingsText("Language tag") },
                                                        singleLine = true,
                                                        keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii)
                                                    )
                                                }
                                            },
                                            confirmButton = {
                                                TvFocusButton(onClick = {
                                                    val normalized = JaExoAudioLanguage.normalize(exoPreferredAudioLanguage)
                                                    exoPreferredAudioLanguage = normalized
                                                    settings.exoPreferredAudioLanguage = normalized
                                                    showAudioLanguageEditor = false
                                                }) { JaSettingsText("Apply") }
                                            },
                                            dismissButton = {
                                                TvFocusButton(onClick = { showAudioLanguageEditor = false }) { JaSettingsText("Cancel") }
                                            }
                                        )
                                    }
                                    TvSettingsToggle(
                                        if (BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP) "Adaptive ExoPlayer bandwidth (disabled for this test)" else "Adaptive ExoPlayer bandwidth",
                                        checked = exoAdaptiveBandwidth && !BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP,
                                        enabled = !BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP
                                    ) {
                                        exoAdaptiveBandwidth = it
                                        settings.exoAdaptiveBandwidth = it
                                    }
                                    JaSettingsText(
                                        if (BuildConfig.JA_EXO_FIXED_QUALITY_STARTUP)
                                            "This diagnostic build locks one supported rendition near the display resolution before playback. Adaptive rendition switching is disabled. Applies to the next playback."
                                        else
                                            "Off by default: selects one fixed stream rendition closest to the display resolution, rounding up when a higher matching resolution is available. If none reach the display target, it uses the highest available. On lets ExoPlayer change quality based on measured bandwidth. Applies to the next playback.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    TvSettingsToggle("Return to GeckoView if ExoPlayer fails", allowGeckoFallback) {
                                        allowGeckoFallback = it
                                        settings.allowGeckoFallback = it
                                    }
                                    JaSettingsText("For Movies and TV Shows, off by default: if ExoPlayer cannot start, JA tries the next available source. When on, JA resumes GeckoView after an ExoPlayer error. IPTV always allows GeckoView fallback.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    TvSettingsToggle("Propagate same-origin HLS query parameters", exoMasterQueryFallback) {
                                        exoMasterQueryFallback = it
                                        settings.exoMasterQueryFallback = it
                                    }
                                    JaSettingsText("On by default: adds missing master-playlist query parameters to same-origin HLS child, segment and key requests. Existing child parameters are preserved; other origins are untouched. Applies to the next playback.",
                                        color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                }
                                JaSettingsText("ExoPlayer video sizing", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Fit shows the complete frame with bars when needed. Fill stretches the picture to the screen. Zoom fills the screen while cropping the edges. Applies to the next playback.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                JaExoResizeMode.entries.forEach { option ->
                                    TvSettingsToggle(option.label, exoResizeMode == option) { selected ->
                                        if (selected) {
                                            exoResizeMode = option
                                            settings.exoResizeMode = option
                                        }
                                    }
                                }
                                JaSettingsText("Android TV display performance", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Match TV frame rate during playback", matchTvFrameRate) {
                                    matchTvFrameRate = it; settings.matchTvFrameRate = it
                                }
                                JaSettingsText("Enabled by default on Android TV; disabled on phones. JA measures video frames to request a compatible display refresh rate. A mode change may briefly blank the screen. Your previous display preference is restored when playback closes.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                TvSettingsToggle("Match TV output resolution to video (experimental)", matchTvResolution,
                                    enabled = matchTvFrameRate) { matchTvResolution = it; settings.matchTvResolution = it }
                                JaSettingsText("A 1080-class video can request 1080p at its matching frame rate instead of keeping the TV's 4K output. Frame-rate matching takes priority. The prior display preference is restored on exit.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                TvSettingsToggle("Match stream quality to TV output (experimental)", matchStreamQuality,
                                    enabled = matchTvFrameRate && matchTvResolution) { matchStreamQuality = it; settings.matchStreamQuality = it }
                                JaSettingsText("Selects matching quality on supported players after the TV mode is applied. Uses the best available quality below the output resolution when an exact match is missing. Restart playback after changing this setting.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                            }
                            "Tabs" -> {
                                JaSettingsText("Tabs and dashboard", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Show IPTV tab", showIptvTab) {
                                    showIptvTab = it; settings.showIptvTab = it
                                    if (!it && tab == "IPTV") tab = "Home"
                                }
                                TvSettingsToggle("Show Music tab", showMusicTab) {
                                    showMusicTab = it; settings.showMusicTab = it
                                    Log.i("JA_MUSIC", "TAB_VISIBILITY visible=$it")
                                }
                                TvSettingsToggle("Show Anime tab", showAnimeTab) {
                                    showAnimeTab = it; settings.showAnimeTab = it
                                    if (!it && tab == "Anime") tab = "Home"
                                }
                                JaSettingsText("Hiding a tab does not stop active playback or music.", color = Color.LightGray,
                                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                JaSettingsText("Music", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Use desktop site for Music", musicDesktopMode) {
                                    musicDesktopMode = it; settings.musicDesktopMode = it
                                    Log.i("JA_MUSIC", "DESKTOP_SITE_PREFERENCE enabled=$it")
                                }
                                JaSettingsText("Requests Deezer's desktop website. After changing this, Stop Music and reopen it. Saved Deezer login data is kept.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                JaMusicDiagnosticsSettings()
                                Spacer(Modifier.height(8.dp))
                                JaWeatherSettings(weather)
                            }
                            "Sources" -> {
                                JaSettingsText("Playback source priority", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                JaSettingsText("Move sources up or down to change their load order. TV episodes may still try the last working source for that series and season first. Each season learns independently.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                playbackSourceOrder.forEachIndexed { index, sourceId ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        JaSettingsText("${index + 1}. ${JaPlaybackSourceRules.label(sourceId)}",
                                            modifier = Modifier.weight(1f), color = Color.White,
                                            style = MaterialTheme.typography.bodyLarge)
                                        TvFocusButton(onClick = {
                                            updatePlaybackSourceOrder(JaPlaybackSourceRules.move(playbackSourceOrder, index, -1))
                                        }, enabled = index > 0,
                                            colors = jaButtonColors()) { JaSettingsText("↑") }
                                        TvFocusButton(onClick = {
                                            updatePlaybackSourceOrder(JaPlaybackSourceRules.move(playbackSourceOrder, index, 1))
                                        }, enabled = index < playbackSourceOrder.lastIndex,
                                            colors = jaButtonColors()) { JaSettingsText("↓") }
                                    }
                                }
                                TvFocusButton(onClick = { updatePlaybackSourceOrder(JaPlaybackSourceRules.defaultOrder()) },
                                        colors = jaButtonColors()) {
                                    JaSettingsText("Restore default source order")
                                }
            JaSettingsText("Default: " + JaPlaybackSourceRules.defaultOrder().joinToString(", ", postfix = ".") { JaPlaybackSourceRules.label(it) },
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                TvFocusButton(onClick = { confirmPreferredSourceReset = true },
                                    colors = jaButtonColors()) { JaSettingsText("Clear learned TV-season preferences") }
                                preferredSourceResetStatus?.let { JaSettingsText(it, color = Color.LightGray, textAlign = TextAlign.Center) }
                                Spacer(Modifier.height(8.dp))
                                JaSettingsText("VidSrc catalogue downloads", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Download VidSrc ID lists daily", dailyVidSrcDownloads) { JaVidSrcCatalog.setDailyDownloads(it) }
                                JaSettingsText("When off, JA keeps using saved IDs and skips automatic downloads on launch or return. Turning this on checks whether the lists are overdue.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                if (vidSrcSnapshot.busy || (!vidSrcSnapshot.ready && dailyVidSrcDownloads)) JaSettingsText(
                                    if (vidSrcSnapshot.ready) "Updating VidSrc catalogue…" else "Preparing VidSrc catalogue…",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                vidSrcSnapshot.error?.let {
                                    JaSettingsText(it, color = Color(0xFFFFA8A8), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                    if (!vidSrcSnapshot.busy) TvFocusButton(onClick = { JaVidSrcCatalog.refreshOverdue(force = true) }) { JaSettingsText("Retry source refresh") }
                                }
                                if (!vidSrcSnapshot.ready && !dailyVidSrcDownloads) JaSettingsText(
                                    "No saved ID lists. Download once below to populate available movie listings.",
                                    color = Color(0xFFFFC48A), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                TvFocusButton(onClick = { JaVidSrcCatalog.refreshOverdue(force = true) },
                                    enabled = !vidSrcSnapshot.busy) { JaSettingsText("Download ID lists now") }
                                Spacer(Modifier.height(8.dp))
                                JaSettingsText("TV episode release dates", style = MaterialTheme.typography.titleLarge, color = Color.White)
                                TvSettingsToggle("Show TV episodes one day after release", delayTvEpisodes) {
                                    delayTvEpisodes = it; settings.delayTvEpisodes = it
                                }
                                JaSettingsText("When enabled, only episodes dated yesterday or earlier appear. Today's, future and missing dates are hidden. Uses this device's local calendar date. Turn off to show all episodes.",
                                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                JaSettingsText("Settings and source preferences are saved on this device.", color = Color.LightGray,
                                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                            }
                        }
                        if (!phone || section != "Account") JaSettingsText("The TMDB API provides metadata; JA is not endorsed or certified by TMDB.",
                            color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        }
        if (compact) JaScaledUi(scale = 0.85f) { JaSettingsViewport { content() } } else content()
    }

    if (!phone && (sectionStage != JaSectionStage.CONTENT || menuCategory == "Settings") && selected == null && selectedPerson == null) {
        // Home focus uses the same release-filtered Popular catalogues as the dashboard.
        if (menuCategory == "Home") {
            LaunchedEffect(vidSrcSnapshot.ready, sourceDataVersion, catalogueDate, catalogueGeneration) {
                if (popularPage == 0 && !popularLoading && vidSrcSnapshot.ready) loadMorePopular()
                if (tvPopularPage == 0 && !tvPopularLoading) loadMorePopularTV()
            }
        }
        val previewMusicLibrary = remember(appContext) { JaMusicLibrary(appContext) }
        suspend fun loadNavigationPreview(category: String, section: String?): List<JaNavigationPreviewItem> {
            fun titles(items: List<TitleItem>) = items.take(20).map {
                JaNavigationPreviewItem(it.title, image = it.posterUrl)
            }
            fun names(items: List<String>) = items.map { JaNavigationPreviewItem(it) }
            if (category in setOf("Movies", "TV", "Anime")) {
                val type = if (category == "TV") "tv" else "movie"
                if (section == "Genres") return names(navigationGenreNames(type))
                if (section == "Networks") {
                    val directory = networksState.directory ?: networksRepo.directory()
                    return names(directory.networks.map { it.name })
                }
                if (section == "Other") return titles(otherDisplayTitles)
                if (section == "Favorites" || section == "Continue") {
                    val saved = if (section == "Favorites") {
                        val lookup = history.filter { it.favorite }.associateBy { it.mediaType to it.mediaId }
                        val movie = movieFavoriteIds.mapNotNull { lookup["movie" to it] }
                        val tv = tvFavoriteIds.mapNotNull { lookup["tv" to it] }
                        when (category) { "Movies" -> movie; "TV" -> tv; else -> movie + tv }
                    } else history.filter {
                        it.positionMs > 0 && (it.mediaType == "movie" || it.mediaType == "tv" && it.episode > 0)
                    }.sortedByDescending { it.updatedAt }.distinctBy { it.mediaType to it.mediaId }
                        .filter { category == "Anime" || it.mediaType == type }
                    val classified = if (category == "Movies") saved else {
                        val matches = coroutineScope {
                            saved.take(20).map { item -> async {
                                val anime = try { repo.isAnime(item.mediaType, item.mediaId) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { null }
                                item to anime
                            } }.awaitAll()
                        }
                        matches.filter { (_, anime) -> anime == (category == "Anime") }.map { it.first }
                    }
                    return titles(classified.map { TitleItem(it.mediaId, it.title, "", it.poster, null, it.mediaType) })
                }
                if (category == "Anime") {
                    val items = when (section) {
                        "Movies" -> repo.anime("movie", 1)
                        "TV" -> repo.anime("tv", 1)
                        "New Series" -> repo.anime("tv", 1, newest = true)
                        else -> (repo.anime("movie", 1).take(10) + repo.anime("tv", 1).take(10))
                    }
                    return titles(items)
                }
                return titles(if (category == "Movies") outsideOther(popularTitles.ifEmpty { repo.movies() })
                    else tvPopularTitles.ifEmpty { repo.shows() })
            }
            if (category == "IPTV" && section != null) {
                return liveTv.channels.asSequence()
                    .filter { !it.categories.contains("ntv-adult-only") && !JaLiveTvRules.isNtvAdultOnly(it.name, it.categories) }
                    .filter { if (section == "Favorites") it.id in liveTv.favorites else JaLiveTvRules.sourceMatches(section, it.categories) }
                    .map { JaNavigationPreviewItem(it.name, image = it.logo.takeIf(String::isNotBlank)) }.take(20).toList()
            }
            if (category == "Music") {
                return when (section) {
                    "Library" -> previewMusicLibrary.saved().map { JaNavigationPreviewItem(it.title, it.subtitle, it.art.takeIf(String::isNotBlank)) } +
                        previewMusicLibrary.playlists().map { JaNavigationPreviewItem(it.name, "Playlist") }
                    "Now Playing" -> JaMusicLabService.state.value.let { state ->
                        if (state.title.isBlank()) emptyList()
                        else listOf(JaNavigationPreviewItem(state.title, state.artist, state.artwork.takeIf(String::isNotBlank)))
                    }
                    "Search" -> previewMusicLibrary.recentSearches().map { JaNavigationPreviewItem(it.query, it.kind) }
                    else -> previewMusicLibrary.liked().map { JaNavigationPreviewItem(it.title, it.artist, it.art.takeIf(String::isNotBlank)) }
                }
            }
            if (category == "Search") return recentSearches.map { JaNavigationPreviewItem(it.query, it.mode.label) }
            if (category == "Settings") return names(when (section) {
                "Account" -> listOf("Account sync", "App updates")
                "Ad Blocking" -> listOf("uBlock Origin", "AdGuard", "Off")
                "Colors" -> listOf("Selected color", "Button color")
                "Player" -> listOf("IPTV buffer size", "Live stream delay", "Player controls", "Player diagnostics", "Embedded stream playback")
                "Tabs" -> listOf("IPTV", "Music", "Anime")
                "Sources" -> listOf("Source priority")
                else -> emptyList()
            })
            return emptyList()
        }
        JaSectionNavigation(mainTabs, menuCategory, sections, sectionStage == JaSectionStage.MAIN,
            current, onCategory = { menuCategory = it }, onCategoryClick = {
                menuCategory = it
                if (it == "Home") { focusHomeTitles = true; openSection("Dashboard") }
                else if (it == "Music") openSection("Home")
                else if (it == "IPTV") openSection(liveTv.source)
                else if (it == "Search") openSection("All")
            }, onMain = { focusMain() }, onSubFocus = { sectionStage = JaSectionStage.SUB }, weather = weather,
            onWeather = { weatherOpen = true }, onSection = { section ->
                if (menuCategory == "Settings") {
                    settingsSection = section
                    lastSections["Settings"] = section
                } else openSection(section)
            },
            homeDashboard = {
                JaHomeScreen(
                    repo = repo,
                    filterFeaturedMovies = outsideOther,
                    movies = outsideOther(popularTitles).map { marked(it) },
                    shows = tvPopularTitles.map { marked(it) },
                    continueWatching = emptyList(),
                    loading = popularLoading || tvPopularLoading ||
                        (popularPage == 0 && popularError == null && vidSrcSnapshot.ready) ||
                        (tvPopularPage == 0 && tvPopularError == null),
                    returnFocus = titleReturnFocus,
                    firstFocusRequester = remember { FocusRequester() },
                    onOpenTitle = { item -> menuCategory = "Home"; openSection("Dashboard", preserveReturnFocus = true); open(item) },
                    onBrowseMovies = { menuCategory = "Movies"; openSection("Popular") },
                    onBrowseTv = { menuCategory = "TV"; openSection("Popular") },
                    onBrowseAnime = { menuCategory = "Anime"; openSection("Popular") },
                    onOpenMusic = { openHomeMusic(it) },
                    onBrowseSavedArtists = { menuCategory = "Music"; openSection("Library") },
                    preview = true
                )
            },
            settingsContent = { section -> renderSettingsSection(section, true) },
            catalogueContent = { category, section, back ->
                JaCatalogueSectionPreview(category, section,
                    if (category == "Movies") movieCatalogueRepo else repo, networksRepo,
                    titleReturnFocus, outsideOther, { marked(it) },
                    onOpen = { item -> menuCategory = category; openSection(section, preserveReturnFocus = true); open(item) },
                    onEnter = { menuCategory = category; openSection(section) },
                    onBackToNavigation = back)
            },
            loadPreview = { category, section -> loadNavigationPreview(category, section) })
        if (menuCategory == "Settings" && confirmPreferredSourceReset) AlertDialog(
            onDismissRequest = { confirmPreferredSourceReset = false },
            title = { Text("Clear learned source preferences?") },
            text = { Text("Clear saved TV-season source preferences. Your source order and watch progress will be preserved.") },
            confirmButton = {
                TvFocusButton(onClick = {
                    val saved = preferredSourceReset.resetAll()
                    preferredSourceResetStatus = if (saved) "Learned TV-season preferences cleared. Your configured source order was preserved."
                        else "Reset could not be saved. Please retry."
                    confirmPreferredSourceReset = false
                }, colors = jaButtonColors(true)) { Text("Clear learned preferences") }
            },
            dismissButton = {
                TvFocusButton(onClick = { confirmPreferredSourceReset = false },
                    colors = jaButtonColors()) { Text("Cancel") }
            }
        )
        return
    }
    if (showIptvTab && tab == "IPTV" && selected == null && selectedPerson == null) {
            JaLiveTvScreen(liveTv, weather,
            onMainMenu = { focusMain() },
            showDiagnostics = showPlayerDiagnostics,
            matchTvFrameRate = matchTvFrameRate,
            matchTvResolution = matchTvResolution,
            matchStreamQuality = matchStreamQuality,
            useExoForEmbeddedStreams = useExoForEmbeddedStreams,
            exoMasterQueryFallback = exoMasterQueryFallback,
            iptvBuffer = iptvBuffer,
            iptvLiveOffset = iptvLiveOffset,
            exoResizeMode = exoResizeMode,
            exoAdaptiveBandwidth = exoAdaptiveBandwidth,
            onExoResizeModeSelected = { mode -> exoResizeMode = mode; settings.exoResizeMode = mode },
            modifier = Modifier.fillMaxSize())
        return
    }
    if (showMusicTab && tab == "Music" && selected == null && selectedPerson == null) {
        JaMusicLabScreen(Modifier.fillMaxSize(), initialSection = musicSection, initialCard = homeMusicCard, onExit = { focusMain() })
        return
    }
    val weatherFocus = remember { FocusRequester() }
    val compactCatalogue = jaLandscapeCatalogue()
    JaPhoneFrame(phone && selected == null && selectedPerson == null, mainTabs, tab,
        sections, current, onSection = { menuCategory = tab; openSection(it) },
        onTab = { destination ->
            menuCategory = destination
            when (destination) {
                "Settings" -> {
                    settingsSection = null
                    tab = destination
                    sectionStage = JaSectionStage.CONTENT
                }
                "IPTV" -> openSection(liveTv.source)
                "Music" -> openSection("Home")
                "Search" -> openSection("All")
                "Home" -> openSection("Dashboard")
                else -> openSection("Popular")
            }
        }) {
    JaTvCatalogueFrame(
        enabled = selected == null && selectedPerson == null && tab in setOf("Home", "Movies", "TV", "Anime"),
        categories = mainTabs, category = tab, sections = sections, selectedSection = current,
        onMain = { menuCategory = it; focusMain() },
        onSection = { menuCategory = tab; openSection(it) },
        focusHomeTitles = focusHomeTitles, onHomeFocusHandled = { focusHomeTitles = false }
    ) {
    val catalogueNavigation = LocalJaCatalogueNavigation.current
    Box(Modifier.fillMaxSize().background(bg).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
    JaWeatherHeaderFrame(weatherHeader, weather, navigationRowState,
        onOpen = { exitGate.reset(); weatherOpen = true }) { sideWeather ->
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(R.mipmap.ic_launcher_foreground),
                contentDescription = "JA main areas",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(56.dp).clickable {
                    if (selected != null || selectedPerson != null) backFromDetails() else focusMain()
                }
            )
            Spacer(Modifier.width(8.dp))
            JaNavigationWeather(weather, weatherFocus) { weatherOpen = true }
            Spacer(Modifier.weight(1f))
            JaHeaderClock()
        }
        Spacer(Modifier.height(if (compactCatalogue) 2.dp else 8.dp))
        if (showMusicTab && tab == "Music" && selected == null && selectedPerson == null) {
            JaMusicLabScreen(Modifier.fillMaxWidth().weight(1f))
        } else Column(Modifier.fillMaxWidth().weight(1f)) { JaCompactContent {
        Box(Modifier.fillMaxSize()) {
        val posterHeight = 190.dp
        CompositionLocalProvider(LocalJaCataloguePosterHeight provides posterHeight) {
        val popularFeatured = selected == null && selectedPerson == null &&
            ((tab == "Movies" && moviesView == "Popular") || (tab == "TV" && tvView == "Popular"))
        Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().weight(1f)) {
        if (playbackLoading) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Opening selected source…") }
        error?.let { Text(it, modifier = Modifier.jaWeatherIntroWidth(), color = Color(0xFFFFA8A8)) }
        if (selected == null && selectedPerson == null && (tab == "Movies" || (tab == "Search" && searchGenre?.type == "movie"))) {
            if (vidSrcSnapshot.busy || (!vidSrcSnapshot.ready && dailyVidSrcDownloads)) Text(
                if (vidSrcSnapshot.ready) "Updating VidSrc catalogue…" else "Preparing VidSrc catalogue…",
                modifier = Modifier.jaWeatherIntroWidth(), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
            vidSrcSnapshot.error?.let {
                Text(it, modifier = Modifier.jaWeatherIntroWidth(), color = Color(0xFFFFA8A8), style = MaterialTheme.typography.bodySmall)
                if (!vidSrcSnapshot.busy) TvSecondaryButton("Retry source refresh", false) { JaVidSrcCatalog.refreshOverdue(force = true) }
            }
        }
        if (tab == "Home" && selected == null && selectedPerson == null) {
            val homeContinue = remember(history, tvContinueCandidates, verifiedNonAnimeContinueIds,
                tvContinueClassificationComplete) {
                val moviesInProgress = history.asSequence()
                    .filter { it.mediaType == "movie" && it.positionMs > 0L }
                    .sortedByDescending { it.updatedAt }
                    .distinctBy { it.mediaId }
                    .map { TitleItem(it.mediaId, it.title, "", it.poster, null, "movie") }
                    .toList()
                val showsInProgress = if (tvContinueClassificationComplete) {
                    tvContinueCandidates.asSequence()
                        .filter { it.mediaId in verifiedNonAnimeContinueIds }
                        .map { TitleItem(it.mediaId, it.title, "", it.poster, null, "tv") }
                        .toList()
                } else emptyList()
                (moviesInProgress + showsInProgress).distinctBy { "${it.type}:${it.id}" }
            }
            JaHomeScreen(
                repo = repo,
                filterFeaturedMovies = outsideOther,
                movies = outsideOther(popularTitles).map { marked(it) },
                shows = tvPopularTitles.map { marked(it) },
                continueWatching = homeContinue,
                loading = popularLoading || tvPopularLoading,
                returnFocus = titleReturnFocus,
                firstFocusRequester = subRequester,
                onOpenTitle = { open(it) },
                onBrowseMovies = { moviesView = "Popular"; tab = "Movies"; menuCategory = tab },
                onBrowseTv = { tvView = "Popular"; tab = "TV"; menuCategory = tab },
                onBrowseAnime = { menuCategory = "Anime"; openSection("Popular") },
                onOpenMusic = { openHomeMusic(it) },
                onBrowseSavedArtists = { menuCategory = "Music"; openSection("Library") },
                weatherFocus = weatherFocus,
                browseState = homeBrowseState,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        } else if (tab == "Settings" && selected == null) {
            if (settingsSection == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(Modifier.widthIn(max = 620.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                        Text("Settings", style = MaterialTheme.typography.headlineSmall, color = Color.White)
                        settingsGroups.forEach { group ->
                            TvFocusButton(onClick = { settingsReturnSection = group; settingsSection = group },
                                modifier = (if (phone) Modifier.fillMaxWidth().heightIn(min = 52.dp) else Modifier.width(220.dp).height(40.dp)).focusRequester(settingsGroupFocus.getValue(group)),
                                colors = jaButtonColors()) {
                                Text(group, textAlign = TextAlign.Center, maxLines = 1)
                            }
                        }
                        JaButton(
                            onClick = {
                                settingsLogoTaps += 1
                                if (settingsLogoTaps == 10) {
                                    settingsLogoTaps = 0
                                    adultGroupCode = ""
                                    adultGroupCodeError = ""
                                    showAdultGroupCodePrompt = true
                                }
                            },
                            modifier = Modifier.size(96.dp),
                            shape = androidx.compose.foundation.shape.CircleShape,
                            border = null,
                            contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.Transparent,
                                contentColor = Color.White
                            )
                        ) {
                            androidx.compose.foundation.Image(
                                painter = androidx.compose.ui.res.painterResource(R.mipmap.ic_launcher_foreground),
                                contentDescription = "JA logo",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.size(80.dp)
                            )
                        }
                    }
                }
            } else {
                JaSettingsViewport {
                    TvFocusButton(onClick = { settingsReturnSection = settingsSection; settingsSection = null; if (!phone) focusSub() },
                        modifier = (if (phone) Modifier.fillMaxWidth().heightIn(min = 52.dp) else Modifier.width(220.dp).height(40.dp)).focusRequester(settingsBackFocus),
                        colors = jaButtonColors()) {
                        Text("← Settings", textAlign = TextAlign.Center, maxLines = 1)
                    }
                    Text(settingsSection.orEmpty(), modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth(),
                        style = MaterialTheme.typography.headlineSmall, color = Color.White, textAlign = TextAlign.Center)
                    renderSettingsSection(settingsSection.orEmpty(), false)
                }
                if (confirmPreferredSourceReset) AlertDialog(
                    onDismissRequest = { confirmPreferredSourceReset = false },
                    title = { Text("Clear learned source preferences?") },
                    text = { Text("Clear saved TV-season source preferences. Your source order and watch progress will be preserved.") },
                    confirmButton = {
                        TvFocusButton(onClick = {
                            val saved = preferredSourceReset.resetAll()
                            preferredSourceResetStatus = if (saved) "Learned TV-season preferences cleared. Your configured source order was preserved."
                                else "Reset could not be saved. Please retry."
                            confirmPreferredSourceReset = false
                        }, colors = jaButtonColors(true)) { Text("Clear learned preferences") }
                    },
                    dismissButton = {
                        TvFocusButton(onClick = { confirmPreferredSourceReset = false },
                            colors = jaButtonColors()) { Text("Cancel") }
                    }
                )
            }
        } else if (selectedPerson != null) {
            val activePerson = selectedPerson!!
            key("person:${activePerson.id}") {
            TmdbPersonScreen(
                person = activePerson,
                repository = peopleRepo,
                onOpenTitle = { creditTitle -> open(creditTitle, fromDetails = true) },
                filmographyPage = personFilmographyPages[activePerson.id] ?: 0,
                onFilmographyPageChange = { page -> personFilmographyPages[activePerson.id] = page },
                restoreScrollPosition = personScrollBookmarks[activePerson.id],
                onSaveScrollPosition = { index, offset ->
                    personScrollBookmarks[activePerson.id] = index to offset
                }
            )
            }
        } else if (selected != null) {
            val item = selected!!
            key("title:${item.type}:${item.id}") {
            TitleDetailsScreen(
                item = item,
                repo = detailsRepo,
                watchedKeys = watched,
                preferredEpisode = detailsResumeEpisode,
                episodeResumePositions = remember(history, item.id, item.type) {
                    history.filter { it.mediaId == item.id && it.mediaType == "tv" && it.episode > 0 }
                        .associate { (it.season to it.episode) to it.positionMs }
                },
                pendingCastFocusId = pendingCastFocus?.takeIf { it.first == "${item.type}:${item.id}" }?.second,
                onCastFocusRestored = { pendingCastFocus = null },
                pendingEpisodeFocus = pendingEpisodeFocus,
                pendingPlayFocus = pendingPlayFocus,
                onPlayFocusRestored = { pendingPlayFocus=false;pendingEpisodeFocus=null },
                onEpisodeFocusRestored = { pendingEpisodeFocus = null;pendingPlayFocus=false },
                onSetWatched = { s, e, value ->
                    scope.launch {
                        try {
                            PlaybackProgress.setWatched(dao, item.id, item.type, s, e, value)
                            refreshHistory()
                        } catch (problem: Exception) { error = "Could not save watched status. Please retry." }
                    }
                },
                isFavorite = history.any { it.mediaId == item.id && it.mediaType == item.type && it.favorite },
                onPlay = { target, titleDetails ->
                    playbackReturnToPlay = true
                    if (item.type == "movie") play(item, titleDetails = titleDetails)
                    else target?.let { play(item, it.season, it.episode, titleDetails) }
                },
                onToggleFavorite = {
                    scope.launch {
                        val old = dao.find(item.id, item.type, 0, 0)
                        dao.save(WatchItem(item.id, item.type, title = item.title, poster = item.poster,
                            favorite = !(old?.favorite ?: false), positionMs = old?.positionMs ?: 0))
                        refreshHistory()
                    }
                },
                onOpenRecommendation = { suggested -> open(suggested, fromDetails = true) },
                onOpenPerson = { person -> openPerson(person) },
                seasons = seasons,
                season = season,
                episodes = visibleEpisodes,
                episodesLoading = episodesLoading,
                episodesError = episodesError,
                onSeasonSelected = { chosen ->
                    pendingEpisodeFocus = null
                    season = chosen
                    episodes = emptyList()
                    episodesLoading = true
                    episodesError = null
                    // Retry even when the selected season is clicked again.
                    episodeReload += 1

                },
                onEpisodePlay = { ep, titleDetails ->
                    playbackReturnToPlay = false
                    play(item, ep.season, ep.episode, titleDetails)
                },
                restoreScrollY = if (pendingPlayFocus) null else titleScrollBookmarks["${item.type}:${item.id}"],
                onSaveScrollY = { offset -> titleScrollBookmarks["${item.type}:${item.id}"] = offset }
            )
            }
        } else {
            if (tab == "Search") {
                JaSearchScreen(
                    subRowFocus = subRequester,
                    returnFocus = titleReturnFocus,
                    query = search, onQueryChange = { search = it },
                    recentSearches = recentSearches,
                    onRunRecentSearch = { entry ->
                        search = entry.query
                        searchMode = entry.mode
                        runSearch(entry.query, entry.mode)
                    },
                    onClearRecentSearches = { recentSearches = searchHistoryStore.clear() },
                    gridState = searchGridState,
                    mode = searchMode,
                    onModeChange = { newMode ->
                        searchMode = newMode
                        runSearch(search, newMode)
                    },
                    onSearch = { runSearch(search, searchMode) },
                    peopleLoadingMore = peopleLoadingMore, peoplePageError = peoplePageError,
                    onLoadMorePeople = { loadMorePeople() },
                    loading = searchLoading,
                    hasSearched = searchHasSearched,
                    error = searchError,
                    results = searchResponse.copy(titles = searchResponse.titles.map { marked(it) }),
                    selectedGenre = searchGenre,
                    genreTitles = outsideOther(searchGenreTitles).map { marked(it) },
                    genreLoading = searchGenreLoading || (searchGenre?.type == "movie" && !vidSrcSnapshot.ready),
                    genreLoadingMore = searchGenreLoadingMore,
                    genreHasMore = searchGenrePage in 1 until searchGenreTotalPages,
                    genrePageError = searchGenrePageError,
                    onLoadMoreGenre = { loadMoreGenre() },
                    onOpenGenre = { browseGenre(it) },
                    onCloseGenre = { exitGenre() },
                    onOpenTitle = { open(it) },
                    onOpenPerson = { openPerson(it) },
                    restorePosition = pendingSearchRestore,
                    onPositionRestored = { pendingSearchRestore = null }
                )
            } else if (tab == "IPTV") {
                JaLiveTvScreen(liveTv, weather, onMainMenu = { focusSub() },
                    showDiagnostics = showPlayerDiagnostics,
                    matchTvFrameRate = matchTvFrameRate,
                    matchTvResolution = matchTvResolution,
                    matchStreamQuality = matchStreamQuality,
                    useExoForEmbeddedStreams = useExoForEmbeddedStreams,
                    iptvBuffer = iptvBuffer,
                    iptvLiveOffset = iptvLiveOffset,
                    exoResizeMode = exoResizeMode,
                    onExoResizeModeSelected = { mode -> exoResizeMode = mode; settings.exoResizeMode = mode },
                    exoAdaptiveBandwidth = exoAdaptiveBandwidth,
                    modifier = Modifier.fillMaxWidth().weight(1f))
            } else if (tab == "Anime") {
                JaAnimeCatalogue(repo, subRequester, titleReturnFocus, animeView, { animeView = it },
                    browseStates = animeBrowseStates,
                    history = history, movieFavoriteIds = movieFavoriteIds, tvFavoriteIds = tvFavoriteIds,
                    onFocusLevel = { navigationLevel = it }, mark = { marked(it) }, onOpen = { open(it) },
                    onContinue = { title, saved -> open(title, resumeEpisode = (saved.season to saved.episode)
                        .takeIf { title.type == "tv" && saved.episode > 0 }) })
            } else if (tab == "Movies" || tab == "TV") {
                val isMovieTab = tab == "Movies"
                val activeView = if (isMovieTab) moviesView else tvView
                Text("$tab · $activeView", color = JaDesignColors.mutedText, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(if (popularFeatured) 4.dp else 10.dp))
                if (activeView == "Favorites") {
                    val favoriteType = if (isMovieTab) "movie" else "tv"
                    val orderedIds = if (favoriteType == "movie") movieFavoriteIds else tvFavoriteIds
                    val favoriteById = history.asSequence()
                        .filter { it.favorite && it.mediaType == favoriteType }
                        .distinctBy { it.mediaId }
                        .associateBy { it.mediaId }
                    val favoriteTitles = orderedIds.mapNotNull { favoriteById[it] }
                        .map { TitleItem(it.mediaId, it.title, "", it.poster, null, it.mediaType) }
                    Text(if (isMovieTab) "Favorite Movies" else "Favorite TV", style = MaterialTheme.typography.titleLarge, color = Color.White)
                    Spacer(Modifier.height(14.dp))
                    if (favoriteTitles.isEmpty()) {
                        Text("No favorite ${if (favoriteType == "movie") "movies" else "TV shows"} yet.", color = Color.LightGray)
                    } else {
                        val gridState = if (favoriteType == "movie") favoriteMovieGridState else favoriteTvGridState
                        val catalogueFocus = JaFirstGridTitleFocus(gridState, favoriteTitles.isNotEmpty())
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 152.dp),
                                state = gridState,
                                modifier = Modifier.fillMaxSize().onFocusChanged { if(it.hasFocus) navigationLevel=2 }.focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                contentPadding = PaddingValues(bottom = 24.dp)
                            ) {
                                gridItems(favoriteTitles, key = { "favorite-${it.type}-${it.id}" }, contentType = { "poster" }) { item ->
                                    JaSearchTitleCard(marked(item), compact = compactCatalogue, returnFocus = titleReturnFocus,
                                        modifier = Modifier.jaGridTitleNavigation(catalogueFocus, gridState,
                                            "favorite-${item.type}-${item.id}", item == favoriteTitles.firstOrNull()),
                                        returnKey = "$tab:Favorites:${item.type}:${item.id}") { open(item) }
                                }
                            }
                        }
                    }
                } else if (activeView == "Continue") {
                    val continueType = if (isMovieTab) "movie" else "tv"
                    val continueItems = remember(history, continueType, verifiedNonAnimeContinueIds,
                        tvContinueClassificationComplete) {
                        if (continueType == "movie") history.filter { it.mediaType == "movie" && it.positionMs > 0L }
                            .sortedByDescending { it.updatedAt }.distinctBy { it.mediaId }
                        else if (!tvContinueClassificationComplete) emptyList()
                        else tvContinueCandidates.filter { it.mediaId in verifiedNonAnimeContinueIds }
                    }
                    Text(if (isMovieTab) "Continue Movies" else "Continue TV", style = MaterialTheme.typography.titleLarge, color = Color.White)
                    Spacer(Modifier.height(14.dp))
                    if (continueType == "tv" && tvContinueClassificationFailed) {
                        Text("Some shows could not be checked for Anime classification. Verified TV continues are shown below.",
                            color = Color.LightGray)
                        TvFocusButton(onClick = { tvContinueClassificationRetry++ }) { Text("Retry") }
                    } else if (continueType == "tv" && !tvContinueClassificationComplete) {
                        Text("Checking saved shows…", color = Color.LightGray)
                    }
                    if (continueItems.isEmpty() && (continueType == "movie" ||
                            tvContinueClassificationComplete && !tvContinueClassificationFailed)) {
                        Text("No ${if (continueType == "movie") "movies" else "TV shows"} to continue yet.", color = Color.LightGray)
                    } else if (continueType == "tv" && tvContinueClassificationComplete && tvContinueClassificationFailed && continueItems.isEmpty()) {
                        Text("No verified TV continues are available until classification succeeds.", color = Color.LightGray)
                    }
                    if (continueItems.isNotEmpty()) {
                        val gridState = if (continueType == "movie") continueMovieGridState else continueTvGridState
                        val catalogueFocus = JaFirstGridTitleFocus(gridState, continueItems.isNotEmpty())
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 152.dp), state = gridState,
                                modifier = Modifier.fillMaxSize().onFocusChanged { if(it.hasFocus) navigationLevel=2 }.focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                contentPadding = PaddingValues(bottom = 24.dp)
                            ) {
                                gridItems(continueItems, key = { "continue-${it.mediaType}-${it.mediaId}" }, contentType = { "poster" }) { saved ->
                                    val title = TitleItem(saved.mediaId, saved.title, "", saved.poster, null, saved.mediaType)
                                    JaSearchTitleCard(marked(title), compact = compactCatalogue,
                                        modifier = Modifier.jaGridTitleNavigation(catalogueFocus, gridState,
                                            "continue-${saved.mediaType}-${saved.mediaId}", saved == continueItems.firstOrNull()),
                                        badge = JaResumeLabels.continueLabel(saved.mediaType, saved.season,
                                            saved.episode, saved.positionMs),
                                        returnFocus = titleReturnFocus,
                                        returnKey = "$tab:Continue:${title.type}:${title.id}"
                                    ) { open(title, resumeEpisode = (saved.season to saved.episode)
                                        .takeIf { saved.mediaType == "tv" && saved.episode > 0 }) }
                                }
                            }
                        }
                    }
                } else if (!isMovieTab && activeView == "Networks") {
                    JaNetworksScreen(
                        repo = networksRepo, state = networksState, returnFocus = titleReturnFocus,
                        marked = { marked(it) }, onOpen = { open(it) },
                        onBackToNavigation = { catalogueNavigation?.invoke() ?: focusSub() },
                        modifier = Modifier.fillMaxWidth().weight(1f).onFocusChanged { if(it.hasFocus) navigationLevel=2 }.focusGroup()
                    )
                } else if (activeView == "Popular" || activeView == "Other") {
                    val isOther = isMovieTab && activeView == "Other"
                    // The TV and Movies Popular lists share layout only, not data or scroll state.
                    val titles = remember(isOther,isMovieTab,otherDisplayTitles,popularTitles,tvPopularTitles,outsideOther) { if (isOther) otherDisplayTitles else if (isMovieTab) outsideOther(popularTitles) else tvPopularTitles }
                    val gridState = if (isOther) otherGridState else if (isMovieTab) popularGridState else tvPopularGridState
                    val loading = if (isOther) otherLoading else if (isMovieTab) popularLoading || !vidSrcSnapshot.ready else tvPopularLoading
                    val loadedPage = if (isOther) otherPage else if (isMovieTab) popularPage else tvPopularPage
                    val totalPages = if (isOther) otherTotalPages else if (isMovieTab) popularTotalPages else tvPopularTotalPages
                    val pageError = if (isOther) otherError else if (isMovieTab) popularError else tvPopularError
                    var pageFocusId by remember(tab, activeView) { mutableStateOf<Int?>(null) }
                    LaunchedEffect(pageFocusId) {
                        val id = pageFocusId ?: return@LaunchedEffect
                        val index = titles.indexOfFirst { it.id == id }
                        if (index >= 0) gridState.scrollToItem(index)
                    }
                    if (isOther) {
                        Column(Modifier.jaWeatherIntroWidth()) {
                                Text("Upcoming & CAM Movies",
                                    style = MaterialTheme.typography.titleLarge, color = Color.White)
                                Text("${titles.size} titles loaded", color = Color.LightGray)

                                if (isOther && titles.isEmpty() && !loading && loadedPage > 0 && pageError == null) {
                                    Text(if (loadedPage < totalPages) "No upcoming matches on this page. Load More to keep browsing."
                                        else "No upcoming or confirmed CAM movies found.", color = Color.LightGray)
                                }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    val catalogueFocus = JaFirstGridTitleFocus(gridState, titles.isNotEmpty())
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 152.dp),
                        state = gridState,
                        modifier = Modifier.fillMaxSize().jaWeatherContentStart().onFocusChanged { if(it.hasFocus) navigationLevel=2 }.focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        gridItems(titles, key = { "popular-${it.type}-${it.id}" }, contentType={"poster"}) { item ->
                            JaSearchTitleCard(marked(item), compact = compactCatalogue,
                                modifier = Modifier.jaGridTitleNavigation(catalogueFocus, gridState,
                                    "popular-${item.type}-${item.id}", item == titles.firstOrNull()),
                                badge = if (isOther) { if (item.id in vidSrcQuality.cams) "CAM" else "Upcoming" } else null,
                                returnFocus = titleReturnFocus, returnKey = "$tab:$activeView:${item.type}:${item.id}",
                                restoreFocus = pageFocusId == item.id,
                                onFocusRestored = { pageFocusId = null }
                            ) { open(item) }
                        }
                        if (pageError != null) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "popular-error") {
                                Text(pageError ?: "", color = Color(0xFFFFA8A8))
                            }
                        }
                        if (loading) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "popular-loading") {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        if (loadedPage == 0 || loadedPage < totalPages) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "popular-more") {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                    TvFocusButton(
                                        onClick = {
                                            if (!loading) {
                                                val index = lastLoadedRowIndex(gridState, titles.size, 0)
                                                pageFocusId = titles.getOrNull(index)?.id
                                                if (isOther) loadMoreOther() else if (isMovieTab) loadMorePopular() else loadMorePopularTV()
                                            }
                                        },
                                        colors = jaButtonColors(true)
                                    ) { Text(if (loading) "Loading…" else if (loadedPage == 0) "Retry" else "Load More") }
                                }
                            }
                        }
                    }
                } else {
                    if (!compactCatalogue) Text(if(isMovieTab) "Movie Genres" else "TV Genres", modifier=Modifier.jaWeatherIntroWidth(), style=MaterialTheme.typography.titleLarge, color=Color.White)
                    JaGenreRows(
                        tab = tab, rows = genreRows, loading = genresLoading,
                        sectionState = sectionScrollStates.getOrPut(tab) { LazyListState() },
                        rowStates = genreScrollStates, rowLoading = genreRowLoading, rowErrors = genreRowErrors,
                        returnFocus = titleReturnFocus,
                        jump = genreJumpStates.getOrPut(tab) { JaRowJumpState("$tab:Genres") },
                        visibleTitles = outsideOther, marked = { marked(it) },
                        onOpen = { open(it) },
                        onLoadMore = { row -> loadMoreGenreRow(if (isMovieTab) "movie" else "tv", row) },
                        onBackToNavigation = { catalogueNavigation?.invoke() ?: focusSub() },
                        modifier = Modifier.fillMaxWidth().weight(1f).onFocusChanged { if(it.hasFocus) navigationLevel=2 }.focusGroup()
                    )
                }
            }
        }
        if (showAdultGroupCodePrompt && tab == "Settings" && settingsSection == null) {
            AlertDialog(
                onDismissRequest = { showAdultGroupCodePrompt = false },
                title = { Text("Unlock Adult Only group") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Enter the JA access password to show Adult Only under NTV.")
                        OutlinedTextField(
                            value = adultGroupCode,
                            onValueChange = { adultGroupCode = it.filter(Char::isDigit).take(6); adultGroupCodeError = "" },
                            label = { Text("Password") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
                        )
                        if (adultGroupCodeError.isNotBlank()) Text(adultGroupCodeError, color = Color(0xFFFF8A80))
                    }
                },
                confirmButton = {
                    TvFocusButton(onClick = {
                        if (adultGroupCode == JA_TEST_UNLOCK_CODE) {
                            liveTv.enableAdultOnlyGroup()
                            showAdultGroupCodePrompt = false
                            adultGroupCode = ""
                        } else adultGroupCodeError = "That password is not correct."
                    }, colors = jaButtonColors(true)) {
                        Text("Show Adult Only group")
                    }
                },
                dismissButton = {
                    TvFocusButton(onClick = { showAdultGroupCodePrompt = false; adultGroupCode = "" },
                        colors = jaButtonColors()) { Text("Cancel") }
                }
            )
        }
        }
        }
        }
        }
        }
        }
    }
    }
    }
    }
    }
}

// Compact second-level navigation for Movies/TV catalog, Favorites, and Continue views.
@Composable
internal fun TvSecondaryButton(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    JaButton(
        onClick = onClick,
        modifier = modifier
            .height(40.dp)
            .onFocusChanged { focused = it.isFocused },
        border = when {
            focused -> BorderStroke(2.dp, Color.White)
            selected -> BorderStroke(1.dp, JaDesignColors.primary)
            else -> BorderStroke(1.dp, JaDesignColors.border)
        },
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        colors = jaButtonColors(selected)
    ) {
        Text(text, fontSize = 12.sp, maxLines = 1)
    }
}

// The remote focus ring is intentionally white and only visible while focused.
@Composable
internal fun TvFocusButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    colors: ButtonColors = jaButtonColors(),
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    JaButton(
        onClick = onClick,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused },
        border = jaButtonFocusBorder(focused),
        colors = colors,
        enabled = enabled,
        content = content
    )
}

@Composable
private fun TvFocusTextButton(onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    var focused by remember { mutableStateOf(false) }
    JaTextButton(
        onClick = onClick,
        modifier = Modifier.onFocusChanged { focused = it.isFocused },
        border = jaButtonFocusBorder(focused),
        content = content
    )
}

@Composable internal fun PosterTile(item: TitleItem, returnFocus: JaTitleReturnFocus,
    returnKey: String, modifier: Modifier = Modifier, preview: Boolean = false,
    compact: Boolean = false, onClick: () -> Unit) {
    val requester = rememberTitleReturnRequester(if (preview) null else returnFocus, if (preview) null else returnKey)
    if (!preview) LaunchedEffect(item.id,item.type) { JaVidSrcCatalog.observe(item) }
    var focused by remember { mutableStateOf(false) }
    val posterHeight = LocalJaCataloguePosterHeight.current
    val readableLandscape = jaPhoneLandscapeCatalogue()
    val portraitPhone = jaPhoneUi() && !readableLandscape
    Column(
        modifier.width(if (preview) 108.dp else 140.dp)
            .then(if (preview) Modifier.focusProperties { canFocus = false } else Modifier)
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) returnFocus.restored(returnKey) }
            .then(if (focused) Modifier.border(3.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
            .clickable { returnFocus.opened(returnKey); onClick() }
            .padding(3.dp)
    ) {
        AsyncImage(item.posterUrl, item.title, Modifier.fillMaxWidth().height(if (preview) 150.dp else if (compact) posterHeight else 190.dp).clip(jaArtworkShape), contentScale = ContentScale.Crop)
        Text((if (item.watched) "✓ " else "") + item.title, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), minLines = 2,
            maxLines = if (readableLandscape && !preview) Int.MAX_VALUE else if (portraitPhone) 3 else 2,
            fontSize = if (readableLandscape && !preview) 16.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, color = Color.White)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable fun PlayerScreen(
    source: PlaybackSource,
    request: PlaybackRequest?,
    dao: WatchDao,
    showBack: Boolean,
    showRestore: Boolean,
    showDiagnostics: Boolean = false,
    matchTvFrameRate: Boolean = false,
    matchTvResolution: Boolean = false,
    matchStreamQuality: Boolean = false,
    useExoForEmbeddedStreams: Boolean = false,
    parallelProviderDiscovery: Boolean = false,
    allowGeckoFallback: Boolean = false,
    exoMasterQueryFallback: Boolean = true,
    exoResizeMode: JaExoResizeMode = JaExoResizeMode.FIT,
    onExoResizeModeSelected: (JaExoResizeMode) -> Unit = {},
    exoAdaptiveBandwidth: Boolean = false,
    adBlockerMode: String = JaGeckoAdBlockers.UBLOCK,
    currentSourceLabel: String = "Source",
    currentSourceId: String = "unknown",
    providerChoices: List<PlaybackChoice> = emptyList(),
    onSelectProvider: (PlaybackChoice) -> Unit = {},
    favoriteInitially: Boolean = false,
    onToggleFavorite: () -> Unit = {},
    hasNextSource: Boolean = false,
    discoveryChoices: List<PlaybackChoice> = emptyList(),
    onTryNextSource: () -> Unit = {},
    onRetry: () -> Unit = {},
    onDisableBlockerAndRetry: () -> Unit = {},
    onPositionChanged: (Long) -> Unit = {},
    resumePositionMs: Long = 0L,
    restartFromBeginning: Boolean = false,
    onSourceStarted: (PlaybackSource) -> Unit = { _ -> },
    onTopLevelRedirect: (String) -> Unit = {},
    onSourceFailure: (PlaybackSource, String) -> Unit = { _, _ -> },
    onEpisodeEnded: () -> Unit = {},
    onPlaybackProgress: (Long, Long) -> Unit = { _, _ -> },
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var providerPickerOpen by remember(source, currentSourceId) { mutableStateOf(false) }
    var playerFavorite by remember(request?.media?.id, request?.media?.type) { mutableStateOf(favoriteInitially) }
    LaunchedEffect(favoriteInitially, request?.media?.id, request?.media?.type) {
        playerFavorite = favoriteInitially
    }
    val togglePlayerFavorite = {
        playerFavorite = !playerFavorite
        onToggleFavorite()
    }
    val playbackActivity = context as? Activity
    val frameMatcher = remember(source, playbackActivity, matchTvFrameRate, matchTvResolution) {
        if (matchTvFrameRate && playbackActivity != null) {
            JaTvFrameRateMatcher(playbackActivity, preferSourceResolution = matchTvResolution)
        } else null
    }
    DisposableEffect(frameMatcher, currentSourceId, source, matchTvFrameRate, matchTvResolution) {
        Log.i("JA_FRAME_RATE", "MATCHER_SOURCE_ATTACH source=$currentSourceId " +
            "enabled=${frameMatcher != null} setting=$matchTvFrameRate " +
            "resolution=$matchTvResolution matcher=${frameMatcher?.let { System.identityHashCode(it) } ?: 0}")
        onDispose {
            Log.i("JA_FRAME_RATE", "MATCHER_SOURCE_RELEASE source=$currentSourceId " +
                "enabled=${frameMatcher != null} matcher=${frameMatcher?.let { System.identityHashCode(it) } ?: 0}")
            frameMatcher?.close()
        }
    }
    var playerError by remember(source) { mutableStateOf<String?>(null) }
    var recoveryReason by remember(source) { mutableStateOf<String?>(null) }
    var confirmedPlayback by remember(source) { mutableStateOf(false) }
    // A running media session is evidence that the embed is active, even if
    // the nested video frame never emits VIDEO_STARTED. Do not mistake it for
    // proof that the requested title is available (ads may also play media).
    var geckoMediaActivity by remember(source) { mutableStateOf(false) }
    // The 15-second media-start clock begins ONLY once Gecko has registered
    // its monitors and is about to issue loadUri() for the selected source.
    // Cold-start extension setup must not consume the playback timeout.
    var embedLoadRequested by remember(source) { mutableStateOf(false) }
    // Suppress a second failure after an explicit fatal error (including the
    // last-provider case where the player remains visible after exhaustion).
    var startupFailureReported by remember(source) { mutableStateOf(false) }
    // A white page may finish its top-level navigation without ever starting
    // video or emitting a fatal error. Independently watch for *any* genuine
    // playback activity (not just an HTML video element / PageStop). This
    // preserves the legacy behavior for embeds that play successfully but do
    // not expose VIDEO_STARTED to the source-status extension.
    var webStatus by remember(source) { mutableStateOf<String?>(null) }
    var resetCount by remember(source) { mutableIntStateOf(0) }
    var videoStatus by remember(source) { mutableStateOf("Video status: not inspected") }
    var lastConsoleError by remember(source) { mutableStateOf<String?>(null) }
    var iframeStatus by remember(source) { mutableStateOf("Frames: not inspected") }
    var fullscreenStatus by remember(source) { mutableStateOf("Fullscreen: not requested") }
    var loadCompleted by remember(source) { mutableStateOf(false) }
    var pendingNavigation by remember(source) { mutableStateOf<String?>(null) }
    var navigationApproval by remember(source) { mutableStateOf<String?>(null) }
    var currentMainHost by remember(source) { mutableStateOf<String?>(null) }
    var navigationNote by remember(source) { mutableStateOf("No external navigation detected") }
    val approvedHosts = remember(source) { mutableStateListOf<String>() }
    var originalReloadCount by remember(source) { mutableIntStateOf(0) }
    var compatibilityMode by remember(source) { mutableStateOf(true) }
    var pageProgress by remember(source) { mutableIntStateOf(0) }
    playerError?.let { Text(it, color = Color(0xFFFFA8A8)) }
    webStatus?.let { Text(it, color = Color.LightGray) }
    when (source) {
        is PlaybackSource.Native -> {
            JaNativePlaybackSurface(source, source, request, dao, exoResizeMode, resumePositionMs,
                restartFromBeginning, onPositionChanged, onSourceStarted, onSourceFailure, onClose,
                onPlayerError = { message -> playerError = message; recoveryReason = "The native player could not play this source." },
                onResizeModeSelected = onExoResizeModeSelected,
                onEnded = onEpisodeEnded,
                onPlaybackProgress = onPlaybackProgress,
                showProviderButton = providerChoices.size > 1,
                isFavorite = playerFavorite,
                onOpenProviders = { providerPickerOpen = true },
                onToggleFavorite = togglePlayerFavorite)
        }
        is PlaybackSource.Filmubox -> {
            var renditions by remember(source) { mutableStateOf(emptyList<FilmuboxResolver.Rendition>()) }
            var renditionIndex by remember(source) { mutableIntStateOf(0) }
            var qualitySwitchPosition by remember(source, request) { mutableStateOf<Long?>(null) }
            var resolving by remember(source) { mutableStateOf(true) }
            LaunchedEffect(source) {
                resolving = true
                playerError = null
                try {
                    val options = FilmuboxResolver.resolve(source.apiUrl)
                    renditionIndex = JaFilmuboxAudioProbe.select(
                        context, options, PlayerControlSettings(context).exoPreferredAudioLanguage
                    )
                    renditions = options
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    playerError = "Filmubox could not provide a playable stream."
                    recoveryReason = "Filmubox source lookup failed. Retry or choose another source."
                    Log.w("JA_FILMUBOX", "SOURCE_RESOLVE_FAILED type=${request?.media?.type ?: "unknown"}", error)
                    onSourceFailure(source, "FILMUBOX_RESOLVE_ERROR")
                } finally {
                    resolving = false
                }
            }
            val stream = renditions.getOrNull(renditionIndex)?.source
            if (stream != null) {
                JaNativePlaybackSurface(
                    stream, source, request, dao, exoResizeMode, qualitySwitchPosition ?: resumePositionMs,
                    qualitySwitchPosition == null && restartFromBeginning,
                    onPositionChanged, onSourceStarted, onSourceFailure, onClose,
                    onPlayerError = { message -> playerError = message; recoveryReason = "Filmubox playback failed." },
                    onResizeModeSelected = onExoResizeModeSelected,
                    onEnded = onEpisodeEnded,
                    onPlaybackProgress = onPlaybackProgress,
                    filmuboxMode = true,
                    qualityLabels = renditions.map { it.label },
                    selectedQuality = renditionIndex,
                    showProviderButton = providerChoices.size > 1,
                    isFavorite = playerFavorite,
                    onOpenProviders = { providerPickerOpen = true },
                    onToggleFavorite = togglePlayerFavorite,
                    onQualitySelected = { index, position ->
                        if (index in renditions.indices && index != renditionIndex) {
                            qualitySwitchPosition = position
                            renditionIndex = index
                        }
                    }
                )
            } else if (resolving) {
                JaExoLoadingScreen(request?.media, request?.titleDetails, player = null)
            }
        }
        is PlaybackSource.Embed -> {
            val embedUrl = remember(source) { JaVidFastBridge.resumeUrl(source.url,resumePositionMs) }
            // GeckoView is the sole embedded player for website-based sources.
            // No Chrome Custom Tabs, external browser, or Android WebView controls.
            // The effect is bound to the active source and composed player.
            // Changing sources, leaving the player, or pressing Back cancels it.
            // A page that fires PageStop but never plays media must not stay
            // on a white screen indefinitely. Do not treat hasVideo/iframe
            // connection alone as playback success.
            LaunchedEffect(source, request, embedLoadRequested, confirmedPlayback, geckoMediaActivity) {
                if (!embedLoadRequested) {
                    delay(95_000L)
                    if (!embedLoadRequested) recoveryReason = "Player initialization is taking too long."
                } else if (!confirmedPlayback) {
                    delay(15_000L)
                    if (!confirmedPlayback) {
                        JaGeckoAdBlockers.reportPlaybackProblem(adBlockerMode, "VIDEO_START_TIMEOUT")
                        if (hasNextSource && !geckoMediaActivity && !startupFailureReported) {
                            startupFailureReported = true
                            Log.w("JA_SOURCES", "VIDEO_START_TIMEOUT_AUTO_ADVANCE source=$currentSourceId " +
                                "timeoutMs=15000 mediaActivity=false")
                            onSourceFailure(source, "VIDEO_START_TIMEOUT")
                        } else {
                            recoveryReason = "Playback has not started. Retry or choose another server."
                            Log.w("JA_SOURCES", "VIDEO_START_TIMEOUT blocker=$adBlockerMode " +
                                "filterHealth=UNVERIFIED mediaActivity=$geckoMediaActivity")
                        }
                    }
                }
            }
            Box(Modifier.fillMaxSize()) {
                GeckoExperimentalPlayer(
                    url = embedUrl,
                    subtitleRequest = request,
                    loadingTitle = request?.media,
                    loadingDetails = request?.titleDetails,
                    resumePositionMs = resumePositionMs,
                    restartFromBeginning = restartFromBeginning,
                    onProgress = { position, duration ->
                        onPositionChanged(position)
                        onPlaybackProgress(position, duration)
                        PlaybackProgress.save(dao, request, position, duration)
                    },
                    onMediaEnded = onEpisodeEnded,
                    onPlaybackStalled = {
                        recoveryReason = "Playback stopped advancing. Retry or choose another server."
                    },
                    showRestore = showRestore,
                    showDiagnostics = showDiagnostics,
                    adBlockerMode = adBlockerMode,
                    diagnosticsLabel = currentSourceLabel,
                    providerId = currentSourceId,
                    matchStreamQuality = matchStreamQuality && matchTvFrameRate && matchTvResolution,
                    enableExoHandoff = useExoForEmbeddedStreams,
                    parallelProviderDiscovery = parallelProviderDiscovery,
                    allowGeckoFallback = allowGeckoFallback,
                    propagateSameOriginMasterQuery = exoMasterQueryFallback,
                    exoResizeMode = exoResizeMode,
                    onExoResizeModeSelected = onExoResizeModeSelected,
                    exoAdaptiveBandwidth = exoAdaptiveBandwidth,
                    exoFullscreenPresentation = true,
                    discoveryChoices = discoveryChoices,
                    showProviderButton = providerChoices.size > 1,
                    isFavorite = playerFavorite,
                    onOpenProviders = { providerPickerOpen = true },
                    onToggleFavorite = togglePlayerFavorite,
                    onClose = onClose,
                    onEmbedLoadRequested = {
                        if (!embedLoadRequested) {
                            embedLoadRequested = true
                            Log.i("JA_SOURCES", "VIDEO_START_WATCHDOG_LOAD_READY source=$currentSourceId")
                        }
                    },
                    onMediaStarted = {
                        if (!confirmedPlayback) onSourceStarted(source)
                        confirmedPlayback = true
                        recoveryReason = null
                        Log.i("JA_SOURCES", "SOURCE_PLAYING source=$currentSourceLabel")
                    },
                    onHandoffMediaStarted = { startedSource ->
                        if (!confirmedPlayback) onSourceStarted(startedSource)
                        confirmedPlayback = true
                        recoveryReason = null
                        val startedLabel = discoveryChoices.firstOrNull { it.source == startedSource }?.label
                            ?: currentSourceLabel
                        Log.i("JA_SOURCES", "SOURCE_PLAYING source=$startedLabel")
                    },
                    // Stats are delivered directly to the current frame matcher
                    // from this GeckoView generation, after VIDEO_STARTED.
                    // This avoids a second activity-level callback whose
                    // lifecycle could diverge from the active GeckoSession.
                    frameRateMatcher = frameMatcher,
                    onMediaActivity = {
                        if (!geckoMediaActivity) {
                            geckoMediaActivity = true
                            Log.i("JA_SOURCES", "SOURCE_MEDIA_ACTIVITY source=$currentSourceLabel")
                        }
                        // Actual fatal errors still trigger the configured fallback.
                    },
                    onTopLevelRedirect = onTopLevelRedirect,
                    onFatalError = { reason ->
                        if (!confirmedPlayback && !startupFailureReported) {
                            startupFailureReported = true
                            recoveryReason = "This source could not start playback."
                            JaGeckoAdBlockers.reportPlaybackProblem(adBlockerMode, reason)
                            onSourceFailure(source, reason)
                        } else if (confirmedPlayback) {
                            // Playback once succeeded; later errors are not proof the
                            // entire title is unavailable on this source.
                            recoveryReason = "Playback was interrupted."
                            Log.w("JA_SOURCES", "SOURCE_INTERRUPTED source=$currentSourceLabel reason=$reason")
                        }
                    }
                )
                if (showBack) {
                    TvFocusButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart)) { Text("Back") }
                }
                // Useful when the remote provider renders an opaque white or
                // TLS error screen which GeckoView cannot report from an iframe.
                // Shown only with diagnostics enabled to avoid permanently
                // overlaying working player controls or distracting TV users.
                if (showDiagnostics && hasNextSource) {
                    TvFocusButton(
                        onClick = onTryNextSource,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                        colors = jaButtonColors()
                    ) { Text("Next Server", fontSize = 12.sp) }
                }
            }
        }
    }
    recoveryReason?.let { reason ->
        AlertDialog(
            onDismissRequest = { recoveryReason = null },
            title = { Text("Playback needs attention") },
            text = { Text(reason) },
            confirmButton = {
                Column {
                    JaTextButton(onClick = onRetry) { Text("Retry") }
                    if (adBlockerMode != JaGeckoAdBlockers.OFF) {
                        JaTextButton(onClick = onDisableBlockerAndRetry) { Text("Turn ad blocking Off and retry") }
                    }
                }
            },
            dismissButton = {
                Row {
                    if (hasNextSource) JaTextButton(onClick = onTryNextSource) { Text("Next Server") }
                    JaTextButton(onClick = onClose) { Text("Back") }
                }
            }
        )
    }
    if (providerPickerOpen) {
        val playingIndex = providerChoices.indexOfFirst { it.id == currentSourceId }.coerceAtLeast(0)
        val listState = androidx.compose.foundation.lazy.rememberLazyListState(playingIndex)
        val sourceFocus = remember { FocusRequester() }
        val closeFocus = remember { FocusRequester() }
        LaunchedEffect(playingIndex, providerChoices.size) {
            if (providerChoices.isNotEmpty()) {
                listState.scrollToItem(playingIndex)
                withFrameNanos { }
                runCatching { sourceFocus.requestFocus() }
            }
        }
        AlertDialog(
            onDismissRequest = { providerPickerOpen = false },
            title = { Text("Playback source") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp), state = listState) {
                    items(providerChoices.size) { index ->
                        val choice = providerChoices[index]
                        TvFocusButton(
                            onClick = {
                                providerPickerOpen = false
                                if (choice.id != currentSourceId) onSelectProvider(choice)
                            },
                            modifier = Modifier.fillMaxWidth()
                                .then(if (index == playingIndex) Modifier.focusRequester(sourceFocus) else Modifier)
                                .focusProperties { left = closeFocus; right = closeFocus }
                        ) {
                            Text(if (choice.id == currentSourceId) "✓ ${choice.label} · Playing" else choice.label)
                        }
                    }
                }
            },
            confirmButton = {
                JaTextButton(onClick = { providerPickerOpen = false },
                    modifier = Modifier.focusRequester(closeFocus)) { Text("Close") }
            }
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun JaNativePlaybackSurface(
    source: PlaybackSource.Native,
    callbackSource: PlaybackSource,
    request: PlaybackRequest?,
    dao: WatchDao,
    resizeMode: JaExoResizeMode,
    resumePositionMs: Long,
    restartFromBeginning: Boolean,
    onPositionChanged: (Long) -> Unit,
    onSourceStarted: (PlaybackSource) -> Unit,
    onSourceFailure: (PlaybackSource, String) -> Unit,
    onClose: () -> Unit,
    onPlayerError: (String) -> Unit,
    filmuboxMode: Boolean = false,
    qualityLabels: List<String> = emptyList(),
    selectedQuality: Int = 0,
    showProviderButton: Boolean = false,
    isFavorite: Boolean = false,
    onOpenProviders: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onResizeModeSelected: (JaExoResizeMode) -> Unit = {},
    onQualitySelected: (Int, Long) -> Unit = { _, _ -> },
    onEnded: () -> Unit = {},
    onPlaybackProgress: (Long, Long) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val latestOnEnded by rememberUpdatedState(onEnded)
    val preferredAudioLanguage = PlayerControlSettings(context).exoPreferredAudioLanguage
    val playbackLogTag = if (filmuboxMode) "JA_FILMUBOX_EXO" else "JA_PLAYBACK"
    val preferFilmuboxAudioAtStartup = filmuboxMode && JaExoMediaSourceFactory.isHls(source.url, source.mimeType)
    var pidAwareTsTracks by remember(source, preferFilmuboxAudioAtStartup) {
        mutableStateOf(preferFilmuboxAudioAtStartup)
    }
    val trackSelector = remember(source.url, source.headers, source.mimeType, preferredAudioLanguage, filmuboxMode, pidAwareTsTracks) {
        DefaultTrackSelector(context).apply {
            JaExoAudioLanguage.apply(this, preferredAudioLanguage, playbackLogTag, "native")
        }
    }
    val displayQualityPolicy = remember(trackSelector) {
        JaExoDisplayQualityPolicy(context, trackSelector, logTag = "JA_PLAYBACK")
    }
    val player = remember(source.url, source.headers, source.mimeType, preferredAudioLanguage, filmuboxMode, pidAwareTsTracks) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(source.headers)
        val isHls = JaExoMediaSourceFactory.isHls(source.url, source.mimeType)
        val extractorName = if (pidAwareTsTracks) "pid-aware-ts" else "stock-hls"
        if (filmuboxMode) {
            Log.i("JA_FILMUBOX_EXO", "PLAYER_CONFIG extractor=$extractorName " +
                "allowChunklessPreparation=false adaptive=false audioPreference=$preferredAudioLanguage " +
                "reason=${if (preferFilmuboxAudioAtStartup) "preferred-audio-at-startup" else "initial-stock-attempt"}")
        }
        val mediaSourceFactory = JaExoMediaSourceFactory.create(
            dataSourceFactory = if (filmuboxMode && isHls) {
                filmuboxDiagnosticDataSource(httpFactory, extractorName)
            } else httpFactory,
            uri = source.url,
            mimeType = source.mimeType,
            allowChunklessPreparation = if (filmuboxMode && isHls) false else true,
            pidAwareTsTracks = pidAwareTsTracks,
            logTsPmt = filmuboxMode && pidAwareTsTracks,
            preferredTsAudioLanguage = preferredAudioLanguage.takeIf { filmuboxMode && pidAwareTsTracks }
        )
        ExoPlayer.Builder(context)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
            val item = MediaItem.Builder().setUri(source.url).apply {
                source.mimeType?.let { setMimeType(it) }
                request?.let { playbackRequest ->
                    JaOpenSubtitles.cachedConfiguration(context, playbackRequest)?.let {
                        setSubtitleConfigurations(listOf(it))
                    }
                }
            }.build()
            setMediaItem(item)
            playWhenReady = false
        }
    }
    var fixedQualityConfirmed by remember(player) { mutableStateOf(false) }
    var exoControlsVisible by remember(player) { mutableStateOf(false) }
    var playerReady by remember(player) { mutableStateOf(false) }
    var observedTracks by remember(player) { mutableStateOf(player.currentTracks) }
    var startupProgressElapsedMs by remember(player) { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    var startupTimeoutReported by remember(player) { mutableStateOf(false) }
    DisposableEffect(player, displayQualityPolicy) {
        val qualityListener = object : Player.Listener {
            private fun startWhenEligible(trigger: String) {
                val qualityRequirementMet = filmuboxMode || fixedQualityConfirmed
                if (qualityRequirementMet && playerReady && !player.playWhenReady) {
                    val tag = if (filmuboxMode) "JA_FILMUBOX_EXO" else "JA_PLAYBACK"
                    Log.i(tag, "START_GATE trigger=$trigger qualityConfirmed=$fixedQualityConfirmed " +
                        "qualityRequired=${!filmuboxMode} adaptive=false targetHeight=${displayQualityPolicy.targetHeightForLog}")
                    player.playWhenReady = true
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                observedTracks = tracks
                JaExoAudioLanguage.logTracks(tracks, preferredAudioLanguage, playbackLogTag, "native")
                fixedQualityConfirmed = displayQualityPolicy.apply(tracks)
                startWhenEligible("tracks-changed")
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                playerReady = playbackState == Player.STATE_READY
                if (playbackState == Player.STATE_ENDED) latestOnEnded()
                if (filmuboxMode) {
                    val stateName = when (playbackState) {
                        Player.STATE_BUFFERING -> "buffering"
                        Player.STATE_READY -> "ready"
                        Player.STATE_ENDED -> "ended"
                        else -> "idle"
                    }
                    Log.i("JA_FILMUBOX_EXO", "PLAYER_STATE state=$stateName playWhenReady=${player.playWhenReady}")
                }
                if (playerReady) startWhenEligible("ready")
            }
        }
        player.addListener(qualityListener)
        qualityListener.onTracksChanged(player.currentTracks)
        qualityListener.onPlaybackStateChanged(player.playbackState)
        onDispose { player.removeListener(qualityListener) }
    }
    LaunchedEffect(player, observedTracks, playerReady, pidAwareTsTracks) {
        if (pidAwareTsTracks || !JaExoMediaSourceFactory.isHls(source.url, source.mimeType)) return@LaunchedEffect
        val hasAudioGroup = observedTracks.groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.length > 0 }
        val hasAnyMediaGroup = observedTracks.groups.any {
            (it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO || it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) && it.length > 0
        }
        val eligibleForInspection = hasAnyMediaGroup && (hasAudioGroup || playerReady)
        if (!eligibleForInspection || JaExoAudioLanguage.hasTrackForLanguage(observedTracks, preferredAudioLanguage)) return@LaunchedEffect

        delay(1_000L)
        val latestTracks = player.currentTracks
        val latestHasAudio = latestTracks.groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.length > 0 }
        val latestHasMedia = latestTracks.groups.any {
            (it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO || it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) && it.length > 0
        }
        if (latestHasMedia && (latestHasAudio || player.playbackState == Player.STATE_READY) &&
            !JaExoAudioLanguage.hasTrackForLanguage(latestTracks, preferredAudioLanguage)) {
            Log.w(playbackLogTag, "EXO_AUDIO_PID_RETRY reason=preferred-audio-not-exposed " +
                "preferred=${JaExoAudioLanguage.normalize(preferredAudioLanguage)} " +
                "audioGroups=${latestTracks.groups.count { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }} " +
                "videoGroups=${latestTracks.groups.count { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }} " +
                "attempt=1 action=recreate-with-pid-aware-ts")
            pidAwareTsTracks = true
        }
    }
    var startedReported by remember(player, callbackSource) { mutableStateOf(false) }
    var firstFrameRendered by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val extractor = if (pidAwareTsTracks) "pid-aware-ts" else "stock-hls"
        val frameListener = object : AnalyticsListener {
            private var audioAdvanced = false

            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (filmuboxMode && !audioAdvanced) {
                    audioAdvanced = true
                    Log.i(playbackLogTag, "FIRST_AUDIO_POSITION_ADVANCE extractor=$extractor")
                }
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                firstFrameRendered = true
                if (filmuboxMode) {
                    Log.i("JA_FILMUBOX_EXO", "FIRST_FRAME positionMs=${player.currentPosition.coerceAtLeast(0)} " +
                        "state=${player.playbackState} output=${output.javaClass.simpleName}")
                }
            }

            override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData) {
                if (!filmuboxMode) return
                val uri = loadEventInfo.dataSpec.uri
                Log.i("JA_FILMUBOX_EXO", "LOAD_START kind=${JaStreamHandoffLog.requestKind(uri)} " +
                    "host=${uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(uri)} dataType=${mediaLoadData.dataType}")
            }

            override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData) {
                if (!filmuboxMode) return
                val uri = loadEventInfo.uri
                val headers = loadEventInfo.responseHeaders
                fun responseHeader(name: String): String = headers.entries
                    .firstOrNull { it.key.equals(name, ignoreCase = true) }
                    ?.value?.firstOrNull()?.take(96).orEmpty()
                if (mediaLoadData.dataType == androidx.media3.common.C.DATA_TYPE_MEDIA) {
                    startupProgressElapsedMs = android.os.SystemClock.elapsedRealtime()
                }
                Log.i("JA_FILMUBOX_EXO", "LOAD_COMPLETE kind=${JaStreamHandoffLog.requestKind(uri)} " +
                    "host=${uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(uri)} dataType=${mediaLoadData.dataType} " +
                    "bytes=${loadEventInfo.bytesLoaded} elapsedMs=${loadEventInfo.loadDurationMs} " +
                    "contentType=${responseHeader("content-type")} contentLength=${responseHeader("content-length")} " +
                    "contentRange=${responseHeader("content-range")}")
            }

            override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
                if (!filmuboxMode) return
                val uri = loadEventInfo.dataSpec.uri
                var cause: Throwable? = error
                var httpCode = -1
                while (cause != null) {
                    if (cause is HttpDataSource.InvalidResponseCodeException) {
                        httpCode = cause.responseCode
                        break
                    }
                    cause = cause.cause
                }
                Log.e("JA_FILMUBOX_EXO", "LOAD_ERROR kind=${JaStreamHandoffLog.requestKind(uri)} " +
                    "host=${uri.host ?: "unknown"} route=${JaStreamHandoffLog.routeId(uri)} dataType=${mediaLoadData.dataType} " +
                    "trackType=${mediaLoadData.trackType} httpCode=$httpCode cancelled=$wasCanceled " +
                    "error=${error.javaClass.simpleName}")
            }
        }
        player.addAnalyticsListener(frameListener)
        onDispose { player.removeAnalyticsListener(frameListener) }
    }
    LaunchedEffect(player, firstFrameRendered) {
        if (!filmuboxMode || firstFrameRendered) return@LaunchedEffect
        val startedAt = android.os.SystemClock.elapsedRealtime()
        while (isActive && !firstFrameRendered) {
            delay(1_000L)
            if (firstFrameRendered) return@LaunchedEffect
            val now = android.os.SystemClock.elapsedRealtime()
            val stalledForMs = now - startupProgressElapsedMs
            val totalWaitMs = now - startedAt
            if (stalledForMs >= FILMUBOX_STARTUP_STALL_TIMEOUT_MS || totalWaitMs >= FILMUBOX_STARTUP_HARD_TIMEOUT_MS) {
                if (!startupTimeoutReported) {
                    startupTimeoutReported = true
                    Log.e("JA_FILMUBOX_EXO", "NATIVE_VIDEO_START_TIMEOUT " +
                        "stalledForMs=$stalledForMs totalWaitMs=$totalWaitMs " +
                        "state=${player.playbackState} isPlaying=${player.isPlaying} " +
                        "pidAwareTs=$pidAwareTsTracks action=advance-source")
                    onPlayerError("Filmubox did not render a video frame before the startup timeout.")
                    player.stop()
                    onSourceFailure(callbackSource, "NATIVE_VIDEO_START_TIMEOUT")
                }
                return@LaunchedEffect
            }
        }
    }
    DisposableEffect(player, callbackSource) {
        val listener = object : Player.Listener {
            private fun reportStarted() {
                if (!startedReported && player.isPlaying) {
                    startedReported = true
                    onSourceStarted(callbackSource)
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) = reportStarted()
            override fun onPlaybackStateChanged(playbackState: Int) = reportStarted()
            override fun onPlayerError(error: PlaybackException) {
                onPlayerError("Native player failed: ${error.message ?: "Unknown media error"}")
                Log.e("JA_PLAYBACK", "Native playback error", error)
                onSourceFailure(callbackSource, "NATIVE_PLAYBACK_ERROR")
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player, request) {
        val r = request ?: return@LaunchedEffect
        if (restartFromBeginning || resumePositionMs > 0) player.seekTo(resumePositionMs)
        while (true) {
            delay(5_000L)
            val position = player.currentPosition.coerceAtLeast(0)
            onPositionChanged(position)
            onPlaybackProgress(position, player.duration)
            PlaybackProgress.save(dao, r, position, player.duration)
        }
    }
    LaunchedEffect(player) {
        // Compose disposes the previous player before starting the new attempt.
        player.prepare()
    }
    DisposableEffect(player, request) {
        onDispose {
            PlaybackProgress.save(dao, request, player.currentPosition.coerceAtLeast(0), player.duration)
            player.release()
        }
    }
    var muted by remember(callbackSource) { mutableStateOf(false) }
    var showQualityMenu by remember(callbackSource) { mutableStateOf(false) }
    var showAudioMenu by remember(player) { mutableStateOf(false) }
    val audioTrackType = androidx.media3.common.C.TRACK_TYPE_AUDIO
    val audioChoices = remember(observedTracks) {
        observedTracks.groups.filter { it.type == audioTrackType }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
    }
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { withJaMoviePlayerAttributes(it) { attrs -> PlayerView(it, attrs) }.apply {
            configureJaExoControls(player, subtitleRequest = request)
            setJaControllerVisibilityListener { exoControlsVisible = it }
            this.resizeMode = resizeMode.toMedia3ResizeMode()
            setBackgroundColor(android.graphics.Color.BLACK)
            setShutterBackgroundColor(android.graphics.Color.BLACK)
            hideController()
        } }, update = { view ->
            view.configureJaExoControls(player, subtitleRequest = request)
            view.setJaControllerVisibilityListener { exoControlsVisible = it }
            view.resizeMode = resizeMode.toMedia3ResizeMode()
            view.setJaExoAction(R.id.ja_exo_quality, R.drawable.ic_ja_player_quality,
                "Playback quality${qualityLabels.getOrNull(selectedQuality)?.let { ", $it" }.orEmpty()}",
                visible = qualityLabels.size > 1) { showQualityMenu = true }
            view.setJaExoAction(R.id.ja_exo_audio, R.drawable.ic_ja_player_audio,
                "Audio tracks") { view.showJaTrackPicker(player, androidx.media3.common.C.TRACK_TYPE_AUDIO, R.id.ja_exo_audio) }
            view.setJaExoAction(R.id.ja_exo_mute,
                if (muted) R.drawable.ic_ja_player_volume_off else R.drawable.ic_ja_player_volume,
                if (muted) "Unmute" else "Mute") { muted = !muted }
            view.setJaExoAction(R.id.ja_exo_provider, R.drawable.ic_ja_player_provider,
                "Playback sources", visible = showProviderButton, onClick = onOpenProviders)
            view.setJaExoAction(R.id.ja_exo_favorite,
                if (isFavorite) R.drawable.ic_ja_player_favorite_on else R.drawable.ic_ja_player_favorite,
                if (isFavorite) "Remove from favorites" else "Add to favorites", onClick = onToggleFavorite)
            view.setJaExoAction(R.id.ja_exo_fullscreen_exit,R.drawable.ic_ja_player_fullscreen_exit,
                "Exit fullscreen",visible=callbackSource !is PlaybackSource.Filmubox,onClick=onClose)
            view.setJaExoAction(R.id.ja_exo_resize,R.drawable.ic_ja_player_display,
                "Picture size: ${resizeMode.label}") { view.cycleJaPictureSize(resizeMode, onResizeModeSelected) }
            view.arrangeJaExoActionsInOrder(listOf(
                R.id.ja_exo_captions,
                R.id.ja_exo_favorite,
                R.id.ja_exo_mute,
                R.id.ja_exo_provider,
                R.id.ja_exo_resize,
                R.id.ja_exo_fullscreen_exit,
                R.id.ja_exo_audio,
                R.id.ja_exo_quality,
                androidx.media3.ui.R.id.exo_settings
            ))
        }, modifier = Modifier.fillMaxSize())
        if (!firstFrameRendered || (!filmuboxMode && !fixedQualityConfirmed)) {
            JaExoLoadingScreen(request?.media, request?.titleDetails, player = player)
        }
        if (callbackSource !is PlaybackSource.Filmubox && exoControlsVisible) {
            JaExoPlayerHeader(request?.titleDetails?.title ?: request?.media?.title ?: "JA Player",
                modifier = Modifier.align(Alignment.TopStart))
        }
    }
    if (showQualityMenu) {
        AlertDialog(
            onDismissRequest = { showQualityMenu = false },
            title = { Text("Playback quality") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(qualityLabels.size) { index ->
                        TvFocusButton(onClick = {
                            showQualityMenu = false
                            if (index != selectedQuality) {
                                onQualitySelected(index, player.currentPosition.coerceAtLeast(0L))
                            }
                        }) {
                            Text(if (index == selectedQuality) "${qualityLabels[index]} (selected)" else qualityLabels[index])
                        }
                    }
                }
            },
            confirmButton = { JaTextButton(onClick = { showQualityMenu = false }) { Text("Close") } }
        )
    }
    if (showAudioMenu) {
        AlertDialog(
            onDismissRequest = { showAudioMenu = false },
            title = { Text("Audio track") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    item {
                        TvFocusButton(onClick = {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                .clearOverridesOfType(audioTrackType)
                                .build()
                            showAudioMenu = false
                        }) { Text("Automatic") }
                    }
                    items(audioChoices.size) { choice ->
                        val (group, index) = audioChoices[choice]
                        val format = group.getTrackFormat(index)
                        val language = format.language?.takeUnless { it.isBlank() || it == "und" }
                            ?.let { java.util.Locale.forLanguageTag(it).displayLanguage }
                            ?.takeIf { it.isNotBlank() } ?: "Unknown language"
                        val label = format.label?.takeIf { it.isNotBlank() } ?: language
                        val channels = if (format.channelCount > 0) " · ${format.channelCount} ch" else ""
                        val selected = if (group.isTrackSelected(index)) " (selected)" else ""
                        TvFocusButton(onClick = {
                            if (player.currentTracks.groups.any { it.mediaTrackGroup == group.mediaTrackGroup && it.isTrackSupported(index) }) {
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index)))
                                    .build()
                            }
                            showAudioMenu = false
                        }) { Text("${choice + 1}. $label$channels$selected") }
                    }
                }
            },
            confirmButton = { JaTextButton(onClick = { showAudioMenu = false }) { Text("Close") } }
        )
    }
}

/** Persist player overlay preferences between JA launches. */
private fun jaMainTabNames(showIptv: Boolean, showMusic: Boolean, showAnime: Boolean): List<String> =
    listOf("Home", "Movies", "TV") + (if (showAnime) listOf("Anime") else emptyList()) + (if (showIptv) listOf("IPTV") else emptyList()) +
        (if (showMusic) listOf("Music") else emptyList()) + listOf("Search", "Settings")

internal class PlayerControlSettings(context: Context) {
    var showOverlayAtWatched: Boolean
        get() = prefs.getBoolean("overlay_at_watched", false)
        set(value) { prefs.edit().putBoolean("overlay_at_watched", value).apply() }
    var episodeAutoplayDelay: JaEpisodeAutoplayDelay
        get() = JaEpisodeAutoplayDelay.fromStored(prefs.getInt("episode_autoplay_seconds", 0))
        set(value) { prefs.edit().putInt("episode_autoplay_seconds", value.seconds).apply() }
    private val prefs = context.getSharedPreferences("ja_player_controls", Context.MODE_PRIVATE)
    private val isTelevision =
        (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    var delayTvEpisodes: Boolean
        get() = prefs.getBoolean("tv_episode_release_delay", true)
        set(value) { prefs.edit().putBoolean("tv_episode_release_delay", value).apply() }
    var musicDesktopMode: Boolean
        get() = prefs.getBoolean("music_desktop_site", false)
        set(value) { prefs.edit().putBoolean("music_desktop_site", value).apply() }
    var showMusicTab: Boolean
        get() = prefs.getBoolean("show_music_tab", false)
        set(value) { prefs.edit().putBoolean("show_music_tab", value).apply() }
    var showIptvTab: Boolean
        get() = prefs.getBoolean("show_iptv_tab", true)
        set(value) { prefs.edit().putBoolean("show_iptv_tab", value).apply() }
    var showAnimeTab: Boolean
        get() = prefs.getBoolean("show_anime_tab", true)
        set(value) { prefs.edit().putBoolean("show_anime_tab", value).apply() }
    var iptvBuffer: JaIptvBuffer
        get() {
            val saved = prefs.getString("iptv_buffer", null)
            return JaIptvBuffer.entries.firstOrNull { it.name == saved } ?: JaIptvBuffer.DEFAULT
        }
        set(value) { prefs.edit().putString("iptv_buffer", value.name).apply() }
    var iptvLiveOffset: JaIptvLiveOffset
        get() {
            val saved = prefs.getString("iptv_live_offset", null)
            return JaIptvLiveOffset.entries.firstOrNull { it.name == saved } ?: JaIptvLiveOffset.EXTRA_BUFFER
        }
        set(value) { prefs.edit().putString("iptv_live_offset", value.name).apply() }
    var showBack: Boolean
        get() = prefs.getBoolean("back", false)
        set(value) { prefs.edit().putBoolean("back", value).apply() }
    var showRestore: Boolean
        get() = prefs.getBoolean("restore", false)
        set(value) { prefs.edit().putBoolean("restore", value).apply() }
    var showPlayerDiagnostics: Boolean
        get() = prefs.getBoolean("show_player_diagnostics", false)
        set(value) { prefs.edit().putBoolean("show_player_diagnostics", value).apply() }
    var useExoForEmbeddedStreams: Boolean
        get() = prefs.getBoolean("use_exo_for_embedded_streams", true)
        set(value) { prefs.edit().putBoolean("use_exo_for_embedded_streams", value).apply() }
    var parallelProviderDiscovery: Boolean
        get() = prefs.getBoolean("parallel_provider_discovery", false)
        set(value) { prefs.edit().putBoolean("parallel_provider_discovery", value).apply() }
    var allowGeckoFallback: Boolean
        get() = prefs.getBoolean("allow_gecko_fallback", false)
        set(value) { prefs.edit().putBoolean("allow_gecko_fallback", value).apply() }
    var exoMasterQueryFallback: Boolean
        get() = prefs.getBoolean("exo_master_query_fallback", true)
        set(value) { prefs.edit().putBoolean("exo_master_query_fallback", value).apply() }
    var exoResizeMode: JaExoResizeMode
        get() = JaExoResizeMode.fromStored(prefs.getString("exo_resize_mode", null))
        set(value) { prefs.edit().putString("exo_resize_mode", value.name).apply() }
    var exoAdaptiveBandwidth: Boolean
        get() = prefs.getBoolean("exo_adaptive_bandwidth", false)
        set(value) { prefs.edit().putBoolean("exo_adaptive_bandwidth", value).apply() }
    var exoPreferredAudioLanguage: String
        get() = JaExoAudioLanguage.normalize(prefs.getString("exo_preferred_audio_language", JaExoAudioLanguage.DEFAULT_TAG))
        set(value) { prefs.edit().putString("exo_preferred_audio_language", JaExoAudioLanguage.normalize(value)).apply() }
    var matchTvFrameRate: Boolean
        get() = isTelevision && prefs.getBoolean("tv_match_frame_rate", true)
        set(value) { prefs.edit().putBoolean("tv_match_frame_rate", value).apply() }
    var matchTvResolution: Boolean
        get() = isTelevision && prefs.getBoolean("tv_match_resolution", true)
        set(value) { prefs.edit().putBoolean("tv_match_resolution", value).apply() }
    var matchStreamQuality: Boolean
        get() = isTelevision && prefs.getBoolean("tv_match_stream_quality", false)
        set(value) { prefs.edit().putBoolean("tv_match_stream_quality", value).apply() }
    var adBlockerMode: String
        get() = JaGeckoAdBlockers.normalized(prefs.getString("ad_blocker_mode", JaGeckoAdBlockers.UBLOCK) ?: JaGeckoAdBlockers.UBLOCK)
        set(value) { prefs.edit().putString("ad_blocker_mode", JaGeckoAdBlockers.normalized(value)).apply() }
}

@Composable
internal fun TvSettingsToggle(label: String, checked: Boolean, enabled: Boolean = true,
    onChanged: (Boolean) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth()
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier)
        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChanged)
        .padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, color = if (enabled) Color.White else Color.Gray, modifier = Modifier.padding(start = 8.dp), textAlign = TextAlign.Center)
    }
}
