package com.example.ja

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

private val musicGold get() = JaDesignColors.primary
private val musicPanel = Color(0xFF233747)
private data class MusicRoute(val title: String, val kind: String = "root", val id: String = "", val path: String = "")
private data class MusicShelf(val title: String, val page: JaMusicCatalog.Page, val path: String, val kind: String)
private data class RadioSaveMatch(val kind: String, val track: JaMusicCatalog.Track? = null, val card: JaMusicCatalog.Card? = null) {
    val title: String get() = track?.title ?: card?.title.orEmpty()
    val subtitle: String get() = track?.artist ?: card?.subtitle.orEmpty()
    val art: String get() = track?.art ?: card?.art.orEmpty()
}

/** Full-screen phone/TV browse UI; Android Auto retains its host-rendered audio templates. */
@Composable
internal fun JaMusicLabScreen(modifier: Modifier = Modifier, initialSection: String = "Home", initialCard: JaMusicCatalog.Card? = null, onExit: () -> Unit = {}) {
    if (jaPhoneUi()) JaMusicLabScreenContent(modifier, initialSection, initialCard, onExit)
    else JaScaledUi { JaMusicLabScreenContent(modifier,initialSection,initialCard,onExit) }
}

@Composable
private fun JaMusicLabScreenContent(modifier: Modifier, initialSection: String, initialCard: JaMusicCatalog.Card?, onExit: () -> Unit) {
    val context = LocalContext.current
    val state by JaMusicLabService.state.collectAsState()
    val library = remember { JaMusicLibrary(context) }
    val revision by library.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val stack = remember(initialSection, initialCard) { mutableStateListOf(MusicRoute(initialSection)).apply {
        initialCard?.let { add(MusicRoute(it.title, it.kind, it.id)) }
    } }
    val route = stack.last()
    val tv = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val playerFocus = remember { FocusRequester() }
    val accountButton = remember { FocusRequester() }
    var returningFromAccount by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf("") }
    var searchKind by remember { mutableStateOf("track") }
    var libraryKind by remember { mutableStateOf("Tracks") }
    var artistKind by remember(route) { mutableStateOf("track") }
    var page by remember(route, submitted, searchKind, artistKind) { mutableStateOf(JaMusicCatalog.Page()) }
    var shelves by remember { mutableStateOf(emptyList<MusicShelf>()) }
    var detail by remember(route) { mutableStateOf<JaMusicCatalog.Card?>(null) }
    var loading by remember { mutableStateOf(false) }
    var message by remember(route) { mutableStateOf("") }
    var reload by remember { mutableStateOf(0) }
    var selectedTrack by remember { mutableStateOf<JaMusicCatalog.Track?>(null) }
    var radioMatchedTrack by remember { mutableStateOf<JaMusicCatalog.Track?>(null) }
    var radioSaveKind by remember { mutableStateOf("") }
    var radioSaveQuery by remember { mutableStateOf("") }
    var radioSaveMatches by remember { mutableStateOf<List<RadioSaveMatch>>(emptyList()) }
    var radioSaveLoading by remember { mutableStateOf(false) }
    var addTrack by remember { mutableStateOf<JaMusicCatalog.Track?>(null) }
    var nameDialog by remember { mutableStateOf<String?>(null) }
    var playlistName by remember { mutableStateOf("") }
    var deleteDialog by remember { mutableStateOf(false) }
    var signIn by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var arl by remember { mutableStateOf("") }
    var smartPlaylistBusy by remember { mutableStateOf(false) }
    var smartPlaylistMessage by remember { mutableStateOf("") }
    var selectArtistsDialog by remember { mutableStateOf(false) }
    var selectedArtistDraft by remember { mutableStateOf<Set<String>>(emptySet()) }
    var generatedPreview by remember { mutableStateOf<List<JaMusicCatalog.Track>>(emptyList()) }
    var generatedPreviewName by remember { mutableStateOf("Artist Discoveries") }
    var generatedPreviewInfo by remember { mutableStateOf("") }
    fun refreshSmartPlaylist(onlyIfDue: Boolean = false) {
        if (smartPlaylistBusy || (onlyIfDue && !library.smartPlaylistRefreshDue())) return
        val settings = library.smartPlaylistSettings()
        if (library.saved().none { it.kind == "artist" }) {
            if (!onlyIfDue) smartPlaylistMessage = "Save an artist in JA Music first, then generate a discovery playlist."
            return
        }
        smartPlaylistBusy = true
        smartPlaylistMessage = "Finding similar artists and building your playlist…"
        scope.launch {
            try {
                val result = JaMusicPlaylistMaker.generate(library, settings)
                if (result.tracks.isEmpty()) throw IllegalStateException("Deezer did not return any eligible tracks.")
                library.saveGeneratedPlaylist("saved-artists-v1", "Artist Discoveries", result.tracks)
                smartPlaylistMessage = "Updated Artist Discoveries with ${result.tracks.size} tracks from ${result.seedArtists} saved artists and ${result.similarArtists} similar artists."
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { smartPlaylistMessage = e.message?.takeIf { it.isNotBlank() } ?: "Could not build the discovery playlist. Check your connection and retry." }
            finally { smartPlaylistBusy = false }
        }
    }
    fun generatePlaylistPreview() {
        if (smartPlaylistBusy) return
        if (library.saved().none { it.kind == "artist" }) {
            smartPlaylistMessage = "Save an artist in JA Music first, then generate a discovery playlist."
            return
        }
        smartPlaylistBusy = true
        smartPlaylistMessage = "Finding similar artists and building a preview…"
        scope.launch {
            try {
                val result = JaMusicPlaylistMaker.generate(library, library.smartPlaylistSettings())
                if (result.tracks.isEmpty()) throw IllegalStateException("Deezer did not return any eligible tracks.")
                generatedPreview = result.tracks
                generatedPreviewName = "Artist Discoveries"
                generatedPreviewInfo = "${result.tracks.size} tracks · ${result.seedArtists} saved artists · ${result.similarArtists} similar artists"
                smartPlaylistMessage = "Review the tracks and name your playlist before saving."
                stack.add(MusicRoute("Playlist Preview", "playlist-preview"))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { smartPlaylistMessage = e.message?.takeIf { it.isNotBlank() } ?: "Could not build the discovery playlist. Check your connection and retry." }
            finally { smartPlaylistBusy = false }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun notifications() {
        if (Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    fun open(r: MusicRoute) { stack.add(r) }
    fun root(name: String) { stack.clear(); stack.add(MusicRoute(name)) }
    fun back() {
        if (stack.size > 1) {
            returningFromAccount = tv && route.title == "Account"
            stack.removeAt(stack.lastIndex)
        } else onExit()
    }
    fun card(c: JaMusicCatalog.Card) { open(MusicRoute(c.title, c.kind, c.id)) }
    fun play(tracks: List<JaMusicCatalog.Track>, index: Int = 0) { notifications(); JaMusicLabService.playTracks(context, tracks, index) }
    fun findRadioMatch(kind: String, queryText: String) {
        val lookup = queryText.trim().take(200)
        if (lookup.isBlank()) return
        radioSaveKind = kind
        radioSaveQuery = lookup
        radioSaveMatches = emptyList()
        radioSaveLoading = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { JaMusicCatalog.search(lookup, kind) }
                radioSaveMatches = if (kind == "track") result.tracks.take(10).map { RadioSaveMatch(kind, track = it) }
                    else result.cards.take(10).map { RadioSaveMatch(kind, card = it) }
                if (radioSaveMatches.isEmpty()) Toast.makeText(context, "No Deezer matches found.", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, "Could not search Deezer for this radio metadata.", Toast.LENGTH_LONG).show() }
            finally { radioSaveLoading = false }
        }
    }
    LaunchedEffect(state.radioStationUuid, state.title, state.artist) { radioMatchedTrack = null }
    val localPlaylist = remember(route, revision) { library.playlists().firstOrNull { it.id == route.id } }
    val tracks = when {
        route.kind == "local" -> localPlaylist?.tracks.orEmpty()
        route.title == "Liked Songs" -> library.liked()
        route.title == "Queue" -> state.queue
        else -> page.tracks
    }
    BackHandler { back() }
    LaunchedEffect(Unit) {
        if (!state.running && withContext(Dispatchers.IO) { JaMusicLabVault(context).read() } != null) JaMusicLabService.restore(context)
        refreshSmartPlaylist(onlyIfDue = true)
    }
    LaunchedEffect(route, submitted, searchKind, artistKind, reload) {
        loading = true; message = ""; page = JaMusicCatalog.Page()
        try {
            when {
                route.title == "Internet Radio" -> Unit
                route.title == "Home" && route.kind == "root" -> {
                    val specs = listOf(Triple("Top Tracks", "chart/0/tracks?limit=20", "track"),
                        Triple("Popular Albums", "chart/0/albums?limit=20", "album"), Triple("Popular Artists", "chart/0/artists?limit=20", "artist"),
                        Triple("Featured Playlists", "chart/0/playlists?limit=20", "playlist"), Triple("New Releases", "editorial/0/releases?limit=20", "album"))
                    shelves = coroutineScope { specs.map { (title, path, kind) -> async(Dispatchers.IO) {
                        runCatching { MusicShelf(title, JaMusicCatalog.page(path, kind), path.replace("limit=20", "limit=50"), kind) }.getOrNull()
                    } }.awaitAll().filterNotNull().filter { it.page.tracks.isNotEmpty() || it.page.cards.isNotEmpty() } }
                    if (shelves.isEmpty()) message = "Deezer catalogue unavailable. Try again."
                }
                route.title == "Explore" -> page = withContext(Dispatchers.IO) { JaMusicCatalog.page("genre", "genre") }
                route.title == "Search" -> if (submitted.isNotBlank()) {
                    page = withContext(Dispatchers.IO) { JaMusicCatalog.search(submitted, searchKind) }
                    library.rememberSearch(submitted, searchKind, page.cards.firstOrNull(), page.tracks.firstOrNull())
                }
                route.kind == "genre" -> {
                    page = withContext(Dispatchers.IO) { JaMusicCatalog.page("chart/${route.id}/tracks?limit=50") }
                }
                route.kind in listOf("artist", "album", "playlist") -> {
                    val d = withContext(Dispatchers.IO) { JaMusicCatalog.detail(route.id, route.kind) }
                    detail = JaMusicCatalog.Card(route.id, d.optString(if (route.kind == "artist") "name" else "title"),
                        d.optJSONObject("artist")?.optString("name") ?: d.optString("release_date"),
                        d.optString(if (route.kind == "album") "cover_medium" else "picture_medium"), route.kind)
                    val path = if (route.kind == "artist") when (artistKind) {
                        "album" -> "artist/${route.id}/albums?limit=50"
                        "artist" -> "artist/${route.id}/related?limit=50"
                        else -> "artist/${route.id}/top?limit=50"
                    } else "${route.kind}/${route.id}/tracks?limit=50"
                    page = withContext(Dispatchers.IO) { JaMusicCatalog.page(path, if (route.kind == "artist") artistKind else "track", if (route.kind == "album") d else null) }
                }
                route.kind == "page" -> page = withContext(Dispatchers.IO) { JaMusicCatalog.page(route.path, route.id) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Could not load this catalogue. Check your connection and retry." }
        finally { loading = false }
    }
    if (signIn) JaMusicSignIn(onClose = { signIn = false }, onSession = { signIn = false; notifications(); JaMusicLabService.connect(context, it) })
    if (manual) AlertDialog(properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        onDismissRequest = { manual = false; arl = "" }, title = { Text("Deezer session") },
        text = { OutlinedTextField(arl, { arl = it }, label = { Text("ARL") }, singleLine = true, visualTransformation = PasswordVisualTransformation()) },
        confirmButton = { JaTextButton(onClick = { notifications(); JaMusicLabService.connect(context, arl); arl = ""; manual = false }) { Text("Connect") } },
        dismissButton = { JaTextButton(onClick = { manual = false; arl = "" }) { Text("Cancel") } })
    if (nameDialog != null) AlertDialog(onDismissRequest = { nameDialog = null }, title = { Text(if (nameDialog == "new") "Create JA Playlist" else "Rename Playlist") },
        text = { JaEntryField(playlistName, { playlistName = it }, label = { Text("Playlist name") }) },
        confirmButton = { JaTextButton(enabled = playlistName.isNotBlank(), onClick = {
            if (nameDialog == "new") { val id = library.create(playlistName); addTrack?.let { library.add(id, it) }; addTrack = null }
            else library.rename(route.id, playlistName)
            nameDialog = null
        }) { Text("Save") } }, dismissButton = { JaTextButton(onClick = { nameDialog = null }) { Text("Cancel") } })
    if (deleteDialog) AlertDialog(onDismissRequest = { deleteDialog = false }, title = { Text("Delete this JA playlist?") },
        text = { Text("Songs remain available in the Deezer catalogue.") }, confirmButton = { JaTextButton(onClick = { library.delete(route.id); deleteDialog = false; back() }) { Text("Delete") } },
        dismissButton = { JaTextButton(onClick = { deleteDialog = false }) { Text("Cancel") } })
    selectedTrack?.let { t -> AlertDialog(onDismissRequest = { selectedTrack = null }, title = { Text(t.title) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MusicButton(if (library.liked().any { it.id == t.id }) "Remove from Liked Songs" else "Like Song", { library.toggleLike(t); selectedTrack = null })
            MusicButton("JA Playlists", { addTrack = t; selectedTrack = null })
            if (t.artistId.isNotBlank()) MusicButton("View Artist", { selectedTrack = null; open(MusicRoute(t.artist, "artist", t.artistId)) })
            if (t.albumId.isNotBlank()) MusicButton("View Album", { selectedTrack = null; open(MusicRoute(t.album, "album", t.albumId)) })
            if (route.kind == "local") {
                MusicButton("Move Earlier", { library.move(route.id, t.id, -1); selectedTrack = null })
                MusicButton("Move Later", { library.move(route.id, t.id, 1); selectedTrack = null })
                MusicButton("Remove from Playlist", { library.remove(route.id, t.id); selectedTrack = null })
            }
        }
    }, confirmButton = { JaTextButton(onClick = { selectedTrack = null }) { Text("Close") } }) }
    if (radioSaveKind.isNotBlank()) AlertDialog(
        onDismissRequest = { if (!radioSaveLoading) { radioSaveKind = ""; radioSaveMatches = emptyList() } },
        title = { Text("Match ${radioSaveKind.replaceFirstChar { it.uppercase() }} on Deezer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Radio metadata: $radioSaveQuery", color = Color.LightGray)
                if (radioSaveLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (radioSaveMatches.isEmpty()) Text("No matches found. Close this and try again when the station metadata changes.", color = Color.White)
                else LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(radioSaveMatches) { match ->
                        MusicButton("", {
                            if (match.kind == "track") match.track?.let { library.saveTrack(it); radioMatchedTrack = it }
                            else match.card?.let { library.saveCard(it) }
                            Toast.makeText(context, if (match.kind == "track") "Saved to Liked Songs." else "Saved to JA Music Library.", Toast.LENGTH_SHORT).show()
                            radioSaveKind = ""; radioSaveMatches = emptyList()
                        }, Modifier.fillMaxWidth()) {
                            AsyncImage(match.art, null, Modifier.size(42.dp).clip(jaArtworkShape))
                            Column(Modifier.weight(1f)) {
                                Text(match.title, color = LocalContentColor.current, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(match.subtitle, color = LocalContentColor.current.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { JaTextButton(onClick = { radioSaveKind = ""; radioSaveMatches = emptyList() }) { Text("Close") } })
    addTrack?.let { t -> if (nameDialog == null) AlertDialog(onDismissRequest = { addTrack = null }, title = { Text("Add to JA Playlists") }, text = {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item { MusicButton("Create New JA Playlist", { playlistName = ""; nameDialog = "new" }) }
            items(library.playlists(), key = { it.id }) { p -> MusicButton(p.name, { library.add(p.id, t); addTrack = null }) }
        }
    }, confirmButton = { JaTextButton(onClick = { addTrack = null }) { Text("Cancel") } }) }
    if (selectArtistsDialog) {
        val savedArtists = library.saved().filter { it.kind == "artist" }
        val maxSelected = library.smartPlaylistSettings().seedArtistCount
        AlertDialog(onDismissRequest = { selectArtistsDialog = false },
            title = { Text("Select Discovery Artists") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose up to $maxSelected saved artists. ${selectedArtistDraft.size} selected.", color = Color.LightGray)
                    LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(savedArtists, key = { it.id }) { artist ->
                            val checked = artist.id in selectedArtistDraft
                            val canSelect = checked || selectedArtistDraft.size < maxSelected
                            Row(Modifier.fillMaxWidth().clickable(enabled = canSelect || checked) {
                                selectedArtistDraft = if (checked) selectedArtistDraft - artist.id else selectedArtistDraft + artist.id
                            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Checkbox(checked = checked, enabled = canSelect || checked, onCheckedChange = { selected ->
                                    selectedArtistDraft = if (selected) selectedArtistDraft + artist.id else selectedArtistDraft - artist.id
                                })
                                AsyncImage(artist.art, null, Modifier.size(42.dp).clip(CircleShape))
                                Column(Modifier.weight(1f)) {
                                    Text(artist.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (artist.subtitle.isNotBlank()) Text(artist.subtitle, color = Color.LightGray, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { JaTextButton(enabled = selectedArtistDraft.isNotEmpty(), onClick = {
                val current = library.smartPlaylistSettings()
                library.setSmartPlaylistSettings(current.copy(selectedSeedArtistIds = selectedArtistDraft.take(current.seedArtistCount).toList()))
                selectArtistsDialog = false
            }) { Text("Save Selection") } },
            dismissButton = { JaTextButton(onClick = { selectArtistsDialog = false }) { Text("Cancel") } })
    }

    if (route.title == "Visualizer") {
        JaMusicVisualizer(onBack = { back() }); return
    }
    if (route.title == "Lyrics") {
        MusicLyrics(state, onBack = { back() }); return
    }
    CompositionLocalProvider(LocalMusicPlayerFocus provides if (tv && route.title != "Now Playing") playerFocus else null) {
    Column(modifier.fillMaxSize().background(JaDesignColors.background).windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val phone = jaPhoneUi()
        if (!phone && !tv) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MusicButton(if (stack.size > 1) "‹ Back" else "‹ Sections", { back() })
                Text("JA Music", color = JaDesignColors.text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                MusicButton("Account", { open(MusicRoute("Account")) })
            }
        }
        if (tv) MusicSectionBar(selected = stack.first().title, onSection = { root(it) })
        if (route.title == "Now Playing") {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val wide = maxWidth > 600.dp
                val coverSize = minOf(maxWidth - 24.dp, maxHeight * 0.46f, 320.dp).coerceAtLeast(80.dp)
                val cover = if (state.isRadio) radioMatchedTrack?.art?.takeIf { it.isNotBlank() } ?: state.artwork else state.artwork
                if (wide) Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    AsyncImage(cover, "Album artwork", Modifier.weight(1f).fillMaxHeight().padding(16.dp).clip(jaArtworkShape),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit)
                    Column(Modifier.weight(1.2f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        MusicNowPlaying(state, library, { open(MusicRoute(it)) }, { selectedTrack = it }, ::findRadioMatch, radioMatchedTrack)
                    }
                } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.Start, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AsyncImage(cover, "Album artwork", Modifier.align(Alignment.CenterHorizontally).size(coverSize).clip(jaArtworkShape),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                    MusicNowPlaying(state, library, { open(MusicRoute(it)) }, { selectedTrack = it }, ::findRadioMatch, radioMatchedTrack)
                }
            }
        } else if (route.title == "Settings") {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (phone || tv) {
                    MusicHeading("Settings")
                    MusicButton("Account", { open(MusicRoute("Account")) },
                        Modifier.fillMaxWidth().then(if (tv) Modifier.focusRequester(accountButton) else Modifier))
                    MusicButton("Visual Presets", { open(MusicRoute("Visual Presets")) }, Modifier.fillMaxWidth())
                    if (returningFromAccount) LaunchedEffect(Unit) {
                        accountButton.requestFocus()
                        returningFromAccount = false
                    }
                } else {
                    MusicHeading("JA Music Settings")
                    MusicButton("Visual Presets", { open(MusicRoute("Visual Presets")) }, Modifier.fillMaxWidth())
                }
            }
        } else if (route.title == "Visual Presets") {
            Box(Modifier.weight(1f).fillMaxWidth()) { JaCreamPresetSettings() }
        } else if (route.title == "Artist Discovery Playlist Settings") {
            val settings = library.smartPlaylistSettings()
            val generated = library.playlists().firstOrNull { it.generated && it.generatorKey == "saved-artists-v1" }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MusicHeading("Artist Discovery Playlist Settings")
                JaSettingsText("Build a Deezer-playable JA playlist from your saved artists and their similar artists. JA refreshes it when Music opens and the selected interval is due.", color = Color.LightGray)
                JaSettingsText("Refresh", color = Color.White)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("manual" to "Manual", "daily" to "Daily", "weekly" to "Weekly", "monthly" to "Monthly").forEach { (value, label) ->
                        MusicButton(label, { library.setSmartPlaylistSettings(settings.copy(refresh = value)) }, active = settings.refresh == value)
                    }
                }
                JaSettingsText("Playlist length", color = Color.White)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 20, 30, 50).forEach { count ->
                        MusicButton("$count tracks", { library.setSmartPlaylistSettings(settings.copy(playlistSize = count)) }, active = settings.playlistSize == count)
                    }
                }
                JaSettingsText("Saved artists used as starting points", color = Color.White)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(3, 5, 8).forEach { count ->
                        MusicButton("$count artists", { library.setSmartPlaylistSettings(settings.copy(seedArtistCount = count)) }, active = settings.seedArtistCount == count)
                    }
                }
                JaSettingsText("Similar artists per saved artist", color = Color.White)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0, 1, 3, 5).forEach { count ->
                        MusicButton(if (count == 0) "Off" else "$count artists", { library.setSmartPlaylistSettings(settings.copy(similarArtistCount = count, includeSimilarArtistTracks = count > 0)) }, active = settings.similarArtistCount == count)
                    }
                }
                JaSettingsText("Maximum tracks from one artist", color = Color.White)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 3, 5).forEach { count ->
                        MusicButton("$count", { library.setSmartPlaylistSettings(settings.copy(maxTracksPerArtist = count)) }, active = settings.maxTracksPerArtist == count)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    JaSettingsText("Include tracks from saved artists", color = Color.White, modifier = Modifier.weight(1f))
                    Switch(checked = settings.includeSavedArtistTracks, onCheckedChange = { library.setSmartPlaylistSettings(settings.copy(includeSavedArtistTracks = it)) })
                }
                if (generated != null) {
                    JaSettingsText("Artist Discoveries · ${generated.tracks.size} tracks", color = musicGold)
                    val last = library.smartPlaylistLastRefresh()
                    if (last > 0) JaSettingsText("Last refreshed ${DateFormat.getDateTimeInstance().format(Date(last))}", color = Color.LightGray)
                } else JaSettingsText("No discovery playlist yet.", color = Color.LightGray)
                val selectedCount = settings.selectedSeedArtistIds.size.coerceAtMost(settings.seedArtistCount)
                JaSettingsText(if (selectedCount == 0) "Using the first ${settings.seedArtistCount} saved artists" else "$selectedCount selected · up to ${settings.seedArtistCount} starting artists", color = Color.LightGray)
                if (smartPlaylistMessage.isNotBlank()) JaSettingsText(smartPlaylistMessage, color = if (smartPlaylistMessage.startsWith("Could not") || smartPlaylistMessage.startsWith("Save an artist")) Color(0xFFFFC46B) else Color.LightGray)
                MusicButton(if (smartPlaylistBusy) "Building playlist…" else "Generate Playlist",
                    { generatePlaylistPreview() }, Modifier.fillMaxWidth(), active = smartPlaylistBusy, enabled = !smartPlaylistBusy)
                MusicButton("Select Artists", {
                    val savedArtists = library.saved().filter { it.kind == "artist" }
                    if (savedArtists.isEmpty()) smartPlaylistMessage = "Save artists in JA Music before selecting discovery artists."
                    else {
                        val current = library.smartPlaylistSettings()
                        selectedArtistDraft = current.selectedSeedArtistIds.filter { id -> savedArtists.any { it.id == id } }
                            .take(current.seedArtistCount)
                            .takeIf { it.isNotEmpty() }?.toSet()
                            ?: savedArtists.take(current.seedArtistCount).map { it.id }.toSet()
                        selectArtistsDialog = true
                    }
                }, Modifier.fillMaxWidth())
                MusicButton(if (smartPlaylistBusy) "Refreshing playlist…" else "Refresh Playlist Now",
                    { refreshSmartPlaylist() }, Modifier.fillMaxWidth(), enabled = !smartPlaylistBusy)
            }
        } else if (route.kind == "playlist-preview") {
            Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MusicHeading("Review Artist Discovery Playlist")
                Text(generatedPreviewInfo, color = Color.LightGray)
                JaEntryField(generatedPreviewName, { generatedPreviewName = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("Playlist name") })
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(generatedPreview, key = { _, track -> track.id }) { index, track ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MusicButton("${index + 1}. ${track.title}\n${track.artist}", { play(generatedPreview, index) }, Modifier.weight(1f))
                            AsyncImage(track.art, null, Modifier.size(48.dp).clip(jaArtworkShape))
                        }
                    }
                }
                MusicButton("Save Playlist", {
                    val name = generatedPreviewName.trim()
                    if (name.isNotBlank() && generatedPreview.isNotEmpty()) {
                        val id = library.create(name, generatedPreview)
                        generatedPreview = emptyList()
                        back()
                        library.playlists().firstOrNull { it.id == id }?.let { open(MusicRoute(it.name, "local", it.id)) }
                    }
                }, Modifier.fillMaxWidth(), enabled = generatedPreviewName.isNotBlank() && generatedPreview.isNotEmpty())
            }
        } else if (route.title == "Account") {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MusicHeading("Deezer Account")
                JaSettingsText(state.account.ifBlank { "Sign in to your Deezer account" }, color = Color.White)
                JaSettingsText(state.message, color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                JaSettingsText("Playback availability depends on your account and region. Lyrics use Lyrica. JA playlists are stored on this device.", color = Color.LightGray)
                MusicButton("Sign in with Deezer", { signIn = true })
                MusicButton("Check Session", { JaMusicLabService.restore(context) })
                MusicButton("Use ARL", { manual = true })
                MusicButton("Sign Out", { JaMusicLabService.logout(context) })
            }
        } else if (route.title == "Internet Radio") {
            JaMusicRadioScreen(context, state, Modifier.weight(1f), requestNotifications = { notifications() })
        } else {
            if (route.title == "Search") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    JaEntryField(query, { query = it }, Modifier.weight(1f), label = { Text("Songs, Artists, Albums and Playlists") })
                    MusicButton("Search", { submitted = query.trim() })
                }
            }
            val filters: @Composable () -> Unit = {
                if (route.title == "Search") {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("track" to "Songs", "artist" to "Artists", "album" to "Albums", "playlist" to "Playlists")
                            .forEach { (kind, title) -> MusicButton(title, { searchKind = kind }, active = kind == searchKind) }
                    }
                }
                if (route.title == "Library") {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Tracks", "Artists", "Albums", "JA Playlists")
                            .forEach { name -> MusicButton(name, { libraryKind = name }, active = libraryKind == name) }
                    }
                }
            }
            if (!phone) filters()
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, color = musicGold, modifier = Modifier.weight(1f)); MusicButton("Retry", { reload++ })
            }
            var contentWidthPx by remember { mutableIntStateOf(0) }
            val density = LocalDensity.current
            val libraryColumns = with(density) { ((contentWidthPx.toDp() + 8.dp) / 152.dp).toInt().coerceAtLeast(1) }
            key(route, searchKind, submitted, artistKind, libraryKind) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth().onSizeChanged { contentWidthPx = it.width }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (route.title == "Home" && route.kind == "root") {
                        items(shelves, key = { it.title }) { shelf ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                MusicHeading(shelf.title, Modifier.weight(1f))
                                MusicButton("See All", { open(MusicRoute(shelf.title, "page", shelf.kind, shelf.path)) })
                            }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (shelf.page.tracks.isNotEmpty()) itemsIndexed(shelf.page.tracks, key = { _, t -> t.id }) { i, t ->
                                    MusicCard(t.title, t.artist, t.art, { play(shelf.page.tracks, i) },
                                        Modifier.width(160.dp).then(if (i == shelf.page.tracks.lastIndex) Modifier.musicEndToPlayer() else Modifier))
                                }
                                else itemsIndexed(shelf.page.cards, key = { _, c -> c.id }) { i, c ->
                                    MusicCard(c.title, c.subtitle, c.art, { card(c) },
                                        Modifier.width(160.dp).then(if (i == shelf.page.cards.lastIndex) Modifier.musicEndToPlayer() else Modifier), round = c.kind == "artist")
                                }
                            }
                        }
                    } else if (route.title == "Library") {
                        item { Row(verticalAlignment = Alignment.CenterVertically) {
                            MusicHeading("Your JA Library", Modifier.weight(1f))
                        } }
                        if (libraryKind == "JA Playlists") {
                            item { MusicButton("Artist Discovery Playlist Settings", { open(MusicRoute("Artist Discovery Playlist Settings")) }, Modifier.fillMaxWidth()) }
                            val localPlaylists = library.playlists()
                            if (localPlaylists.isNotEmpty()) item { MusicHeading("Saved JA Playlists") }
                            items(localPlaylists.chunked(libraryColumns), key = { "local-row:${it.first().id}" }) { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { p ->
                                        MusicCard(p.name, "${if (p.generated) "Auto · " else ""}${p.tracks.size} songs",
                                            p.tracks.firstOrNull()?.art.orEmpty(), { open(MusicRoute(p.name, "local", p.id)) }, Modifier.weight(1f))
                                    }
                                    repeat(libraryColumns - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                            val savedDeezerPlaylists = library.saved().filter { it.kind == "playlist" }
                            if (savedDeezerPlaylists.isNotEmpty()) item { MusicHeading("Saved Deezer Playlists") }
                            items(savedDeezerPlaylists.chunked(libraryColumns), key = { "deezer-row:${it.first().id}" }) { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { playlist -> MusicCard(playlist.title, "Deezer", playlist.art, { card(playlist) }, Modifier.weight(1f)) }
                                    repeat(libraryColumns - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                            item { MusicButton("Create JA Playlist", { playlistName = ""; nameDialog = "new" }, Modifier.fillMaxWidth()) }
                            if (localPlaylists.isEmpty() && savedDeezerPlaylists.isEmpty()) item { Text("No saved playlists yet. Generate one or create a JA playlist.", color = Color.LightGray) }
                        } else if (libraryKind == "Tracks") {
                            val likedTracks = library.liked()
                            val trackColumns = with(density) { ((contentWidthPx.toDp() + 8.dp) / 320.dp).toInt().coerceAtLeast(1) }
                            item { MusicButton("Liked Songs · ${likedTracks.size}", { open(MusicRoute("Liked Songs")) }, Modifier.fillMaxWidth()) }
                            itemsIndexed(likedTracks.chunked(trackColumns), key = { _, row -> row.first().id }) { rowIndex, row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEachIndexed { column, t ->
                                        MusicLibraryTrackRow(t, { play(likedTracks, rowIndex * trackColumns + column) },
                                            { selectedTrack = t }, state.queue.getOrNull(state.queueIndex)?.id == t.id, column == row.lastIndex, Modifier.weight(1f))
                                    }
                                    repeat(trackColumns - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        } else {
                            val kind = when (libraryKind) { "Artists" -> "artist"; else -> "album" }
                            val saved = library.saved().filter { it.kind == kind }
                            items(saved.chunked(libraryColumns), key = { it.first().id }) { row -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { c -> MusicCard(c.title, c.subtitle, c.art, { card(c) }, Modifier.weight(1f), round = c.kind == "artist") }
                                repeat(libraryColumns - row.size) { Spacer(Modifier.weight(1f)) }
                            } }
                            if (saved.isEmpty()) item { Text("No saved ${libraryKind.lowercase()} yet.", color = Color.LightGray) }
                        }
                        item { Text("Your JA library is saved on this device. Use song menus to like tracks and Save on artist, album and playlist pages.", color = Color.LightGray) }
                    } else {
                        if (route.title == "Search" && submitted.isBlank()) {
                            val recent = library.recentSearches()
                            item { MusicHeading("Recent Searches") }
                            if (recent.isEmpty()) item { Text("Your recent searches will appear here.", color = Color.LightGray) }
                            items(recent, key = { "recent:${it.kind}:${it.query}" }) { entry ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MusicButton("", {
                                        if (entry.kind == "artist" && entry.id.isNotBlank()) open(MusicRoute(entry.query, "artist", entry.id))
                                        else { query = entry.query; searchKind = entry.kind; submitted = entry.query }
                                    }, Modifier.weight(1f)) {
                                        AsyncImage(entry.art, null, Modifier.size(56.dp).clip(CircleShape), contentScale = ContentScale.Crop)
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(entry.query, color = LocalContentColor.current, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Text(entry.subtitle, color = LocalContentColor.current.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                    MusicButton("×", { library.removeRecentSearch(entry.query, entry.kind) })
                                }
                            }
                            if (recent.isNotEmpty()) item { MusicButton("Clear Recent Searches", { library.clearRecentSearches() }) }
                        } else item { MusicHeading(if (route.title == "Search") "${searchKind.replaceFirstChar { it.uppercase() }} Results" else localPlaylist?.name ?: route.title) }
                        detail?.let { c -> item {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                AsyncImage(c.art, null, Modifier.size(86.dp).clip(if (c.kind == "artist") CircleShape else jaArtworkShape)); Column(Modifier.weight(1f)) {
                                    Text(c.title, color = Color.White, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(c.subtitle, color = Color.LightGray, minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                MusicButton(if (library.saved().any { it.id == c.id && it.kind == c.kind }) "Unsave" else "Save", { library.toggleSave(c) })
                            }
                        } }
                        if (route.kind == "artist") item { Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("track" to "Top Songs", "album" to "Albums", "artist" to "Similar Artists").forEach { (k, t) -> MusicButton(t, { artistKind = k }, active = artistKind == k) }
                        } }
                        if (route.kind == "genre") item { Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("albums" to "Albums", "artists" to "Artists", "playlists" to "Playlists").forEach { (k, t) -> MusicButton(t, { open(MusicRoute("${route.title} · $t", "page", k.dropLast(1), "chart/${route.id}/$k?limit=50")) }) }
                        } }
                        if (route.kind == "local") item { Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MusicButton("Rename", { playlistName = localPlaylist?.name.orEmpty(); nameDialog = "rename" })
                            MusicButton("Delete", { deleteDialog = true })
                            MusicButton("Add Songs", { root("Search") })
                        } }
                        if (tracks.isNotEmpty()) item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MusicButton("Play All", { play(tracks) }); MusicButton("Shuffle", { play(tracks.shuffled()) })
                            Text("${tracks.size} songs", color = Color.LightGray, modifier = Modifier.align(Alignment.CenterVertically))
                        } }
                        itemsIndexed(tracks, key = { i, t -> "${t.id}:$i" }) { i, t ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                MusicButton("", { play(tracks, i) }, Modifier.weight(1f), active = state.queue.getOrNull(state.queueIndex)?.id == t.id) {
                                    AsyncImage(t.art, null, Modifier.size(40.dp).clip(jaArtworkShape)); Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(t.title, minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(t.artist, color = JaDesignColors.mutedText, minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text(musicTime(t.seconds * 1000))
                                }
                                MusicButton("•••", { selectedTrack = t }, Modifier.musicEndToPlayer())
                            }
                        }
                        if (page.cards.isNotEmpty()) items(page.cards.chunked(3), key = { it.first().id }) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { c -> MusicCard(c.title, c.subtitle, c.art, { card(c) }, Modifier.weight(1f), round = c.kind == "artist") }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                        if (!loading && tracks.isEmpty() && page.cards.isEmpty() && !(route.title == "Search" && submitted.isBlank())) item { Text("No music here yet.", color = Color.LightGray) }
                        if (page.next.isNotBlank()) item { MusicButton("Load More", {
                            scope.launch {
                                loading = true
                                try { val more = withContext(Dispatchers.IO) { JaMusicCatalog.page(page.next, if (route.kind == "artist") artistKind else if (route.kind == "page") route.id else if (route.title == "Search") searchKind else "track",
                                    detail?.takeIf { it.kind == "album" }?.let { org.json.JSONObject().put("id", it.id).put("title", it.title).put("cover_medium", it.art) }) }
                                    page = JaMusicCatalog.Page((page.tracks + more.tracks).distinctBy { it.id }, (page.cards + more.cards).distinctBy { it.id }, more.next)
                                } catch (e: CancellationException) { throw e } catch (_: Exception) { message = "Could not load more. Try again." } finally { loading = false }
                            }
                        }, enabled = !loading) }
                    }
                }
            }
            if (phone) filters()
        }
        if (route.title != "Now Playing" && (state.title.isNotBlank() || state.busy || !isMusicAccountIdleMessage(state.message))) {
            MusicMiniPlayer(state, { open(MusicRoute("Now Playing")) }, if (tv) playerFocus else null)
        }
        if (phone) HorizontalDivider(color = JaDesignColors.border)
        if (!tv) MusicSectionBar(selected = stack.first().title, onSection = { root(it) })
    }
    }
}

private val LocalMusicPlayerFocus = compositionLocalOf<FocusRequester?> { null }

@Composable
internal fun Modifier.musicEndToPlayer(): Modifier {
    val requester = LocalMusicPlayerFocus.current ?: return this
    return onPreviewKeyEvent { event ->
        if (event.key != Key.DirectionRight || event.type != KeyEventType.KeyDown) false
        else runCatching { requester.requestFocus(); true }.getOrDefault(false)
    }
}

private fun isMusicAccountIdleMessage(message: String): Boolean = message == "Signed in. Choose a track to play." ||
    message == "Sign in to Deezer to play music."

/** Compact, accessible section navigation for touch and D-pad input. */
@Composable private fun MusicSectionBar(selected: String, onSection: (String) -> Unit) {
    val sections = listOf("Home", "Explore", "Search", "Library", "Internet Radio", "Now Playing", "Settings")
    if ((LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION) {
        val initialFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { initialFocus.requestFocus() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            sections.forEach { section ->
                val active = section == selected
                var focused by remember { mutableStateOf(false) }
                val shape = RoundedCornerShape(8.dp)
                val tint = if (active || focused) JaDesignColors.primary else JaDesignColors.text
                Column(Modifier.weight(1f)
                    .then(if (active) Modifier.focusRequester(initialFocus) else Modifier)
                    .onFocusChanged { focused = it.isFocused }
                    .background(if (active) tint.copy(alpha = 0.14f) else Color.Transparent, shape)
                    .then(if (focused) Modifier.border(2.dp, Color.White, shape) else Modifier)
                    .selectable(active, role = Role.Tab) { onSection(section) }
                    .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Icon(androidx.compose.ui.res.painterResource(jaNavigationIcon(section)), null,
                        Modifier.size(22.dp), tint = tint)
                    Text(section, color = tint, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
        return
    }
    if (jaPhoneUi()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cellWidth = maxOf(60.dp, maxWidth / sections.size)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                sections.forEach { section ->
                    val active = section == selected
                    val tint = if (active) JaDesignColors.primary else JaDesignColors.text
                    val label = when (section) {
                        "Internet Radio" -> "Radio"
                        "Now Playing" -> "Player"
                        else -> section
                    }
                    Column(Modifier.width(cellWidth).heightIn(min = 60.dp)
                        .background(if (active) tint.copy(alpha = 0.14f) else Color.Transparent, RoundedCornerShape(12.dp))
                        .selectable(active, role = Role.Tab) { onSection(section) }
                        .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                        Icon(androidx.compose.ui.res.painterResource(jaNavigationIcon(section)), null,
                            Modifier.size(22.dp), tint = tint)
                        Text(label, color = tint, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        sections.forEach { section ->
            JaNavigationRow(section, section == selected, Modifier.weight(1f).heightIn(min = 48.dp), iconOnly = true) {
                onSection(section)
            }
        }
    }
}

@Composable private fun MusicHeading(text: String, modifier: Modifier = Modifier) { Text(text, modifier, color = Color.White, style = MaterialTheme.typography.titleLarge) }
/** Music controls keep secondary actions quiet and reserve the accent for playback and selection. */
@Composable internal fun MusicButton(text: String, click: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false, enabled: Boolean = true, content: (@Composable RowScope.() -> Unit)? = null) {
    var focused by remember { mutableStateOf(false) }
    val playAll = text == "Play All"
    val primary = text == "Play" || text == "Pause"
    val accent = JaDesignColors.primary
    val shape = RoundedCornerShape(10.dp)
    val fill = when {
        primary -> accent
        focused -> accent.copy(alpha = 0.23f).compositeOver(JaDesignColors.background)
        active || playAll -> JaDesignColors.actionSurface(true)
        else -> JaDesignColors.actionSurface(false)
    }
    val ink = if (primary) JaDesignColors.onPrimary else JaDesignColors.actionText(active || focused || playAll)
    JaButton(onClick = click, enabled = enabled,
        modifier = modifier.heightIn(min = 44.dp).onFocusChanged { focused = it.isFocused },
        shape = shape, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        border = BorderStroke(if (focused) 2.dp else 1.dp, if (focused || active || primary || playAll) accent else JaDesignColors.border),
        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = ink,
            disabledContainerColor = JaDesignColors.surface, disabledContentColor = JaDesignColors.mutedText.copy(alpha = 0.55f))) {
        if (content != null) content() else Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
@Composable private fun MusicLibraryTrackRow(track: JaMusicCatalog.Track, play: () -> Unit, options: () -> Unit,
    active: Boolean, endOfRow: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        MusicButton("", play, Modifier.weight(1f), active = active) {
            AsyncImage(track.art, null, Modifier.size(40.dp).clip(jaArtworkShape), contentScale = ContentScale.Crop)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(track.artist, color = JaDesignColors.mutedText, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        MusicButton("•••", options, if (endOfRow) Modifier.musicEndToPlayer() else Modifier)
    }
}
@Composable private fun MusicCard(title: String, subtitle: String, art: String, click: () -> Unit, modifier: Modifier = Modifier.width(160.dp), round: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier.clip(RoundedCornerShape(8.dp)).onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.dp, JaDesignColors.primary, RoundedCornerShape(8.dp)) else Modifier)
        .clickable(role = Role.Button, onClick = click).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(shape = if (round) CircleShape else jaArtworkShape, color = JaDesignColors.surface) {
            AsyncImage(art, null, Modifier.fillMaxWidth().aspectRatio(1f), contentScale = ContentScale.Crop)
        }
        Text(title, color = if (focused) JaDesignColors.primary else JaDesignColors.text, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
        if (subtitle.isNotBlank()) Text(subtitle, color = Color.LightGray, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }
}
private fun musicTime(ms: Long) = "%d:%02d".format(ms / 60000, (ms / 1000) % 60)
@Composable private fun MusicMiniPlayer(state: JaMusicLabService.Companion.State, open: () -> Unit, focus: FocusRequester? = null) {
    Surface(color = JaDesignColors.surface, shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(6.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.title.isBlank()) {
                if (focus != null) MusicButton("Now Playing", open, Modifier.focusRequester(focus))
                else Text(state.message, color = musicGold, maxLines = 2, style = MaterialTheme.typography.bodySmall)
            }
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AsyncImage(state.artwork, null, Modifier.size(44.dp).clip(jaArtworkShape))
                MusicButton("", open, Modifier.weight(1f).then(if (focus != null) Modifier.focusRequester(focus) else Modifier)) {
                    Column(Modifier.weight(1f)) {
                        if (state.isRadio) Text("LIVE RADIO", color = LocalContentColor.current, style = MaterialTheme.typography.labelSmall)
                        Text(state.title, color = LocalContentColor.current, minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(state.artist, color = LocalContentColor.current.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                MusicTransportButton(if (state.playing) R.drawable.ja_music_pause else R.drawable.ja_music_play, if (state.playing) "Pause" else "Play", { JaMusicLabService.playPause() }, primary = true)
                if (!state.isRadio) MusicTransportButton(R.drawable.ja_music_next, "Next", { JaMusicLabService.next() }, enabled = state.queue.isNotEmpty())
            }
        }
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun MusicNowPlaying(state: JaMusicLabService.Companion.State, library: JaMusicLibrary, open: (String) -> Unit,
    options: (JaMusicCatalog.Track) -> Unit, saveRadio: (String, String) -> Unit, matchedRadioTrack: JaMusicCatalog.Track?) {
    val context = LocalContext.current
    val current = state.queue.getOrNull(state.queueIndex)
    var drag by remember { mutableStateOf<Float?>(null) }
    val displayTitle = if (state.isRadio) matchedRadioTrack?.title?.takeIf { it.isNotBlank() } ?: state.title else state.title
    val displayArtist = if (state.isRadio) state.artist.ifBlank { matchedRadioTrack?.artist.orEmpty() } else state.artist
    if (state.isRadio) Text("LIVE RADIO", color = musicGold, style = MaterialTheme.typography.labelLarge)
    Text(displayTitle.ifBlank { "Choose a song" }, color = Color.White, minLines = 1, maxLines = 2,
        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.headlineMedium)
    Text(displayArtist, color = Color.LightGray, maxLines = 2, overflow = TextOverflow.Ellipsis)
    (if (state.isRadio) state.album.ifBlank { matchedRadioTrack?.album.orEmpty() } else current?.album.orEmpty())
        .takeIf { it.isNotBlank() }?.let { Text(it, color = Color.LightGray, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    if (state.isRadio && state.radioStationName.isNotBlank()) {
        Text("${state.radioStationName}${state.radioCountry.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
            color = Color.LightGray, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
    Text(state.message, color = musicGold, style = MaterialTheme.typography.bodySmall)
    if (!state.isRadio) {
        Slider(value = drag ?: state.position.toFloat().coerceIn(0f, state.duration.toFloat().coerceAtLeast(1f)), onValueChange = { drag = it },
            valueRange = 0f..state.duration.toFloat().coerceAtLeast(1f), onValueChangeFinished = { drag?.let { JaMusicLabService.seekTo(it.toLong()) }; drag = null }, enabled = state.duration > 0)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(musicTime(state.position), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
            Text(musicTime(state.duration), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
        }
    }
    val liked = current != null && library.liked().any { it.id == current.id }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 340.dp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (state.isRadio) Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally) else Arrangement.SpaceEvenly) {
            if (!state.isRadio) MusicOutlineButton(R.drawable.ic_ja_music_shuffle, if (state.shuffle) "Shuffle on" else "Shuffle off",
                highlighted = state.shuffle, compact = compact) { JaMusicLabService.toggleShuffle() }
            if (!state.isRadio) MusicOutlineButton(R.drawable.ja_music_previous, "Previous", compact = compact) { JaMusicLabService.previous() }
            MusicOutlineButton(R.drawable.ic_ja_music_stop, "Stop", prominent = true, primary = false, compact = compact) {
                JaMusicLabService.stop(context)
            }
            MusicOutlineButton(if (state.playing) R.drawable.ja_music_pause else R.drawable.ja_music_play,
                if (state.playing) "Pause" else "Play", prominent = true, compact = compact) { JaMusicLabService.playPause() }
            if (!state.isRadio) MusicOutlineButton(R.drawable.ja_music_next, "Next", compact = compact) { JaMusicLabService.next() }
            if (!state.isRadio) MusicOutlineButton(if (state.repeat == 1) R.drawable.ic_ja_music_repeat_one else R.drawable.ic_ja_music_repeat,
                "Repeat ${listOf("off", "one", "all").getOrElse(state.repeat) { "off" }}",
                highlighted = state.repeat != 0, compact = compact) { JaMusicLabService.cycleRepeat() }
        }
    }
    MusicCenteredWrap {
        MusicCompactActionButton("Share", {
            val shareText = listOf(displayArtist, displayTitle).filter { it.isNotBlank() }.joinToString(" · ")
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText)
            runCatching { context.startActivity(Intent.createChooser(intent, "Share track")) }
        }, enabled = displayTitle.isNotBlank())
        if (current != null) MusicCompactActionButton(if (liked) "Unlike" else "Like", {
            library.toggleLike(current)
        }, active = liked)
        if (!state.isRadio) MusicCompactActionButton("Queue", { open("Queue") })
        MusicCompactActionButton("Cast Screen", {
            try {
                context.startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, "Open Quick Settings > Cast to choose a TV.", Toast.LENGTH_LONG).show()
            }
        })
        if (!state.isRadio) {
            MusicCompactActionButton("Lyrics", { open("Lyrics") }, enabled = current != null)
        }
        MusicCompactActionButton("Visualizer", { open("Visualizer") }, enabled = state.playing && state.title.isNotBlank())
        if (current != null) {
            MusicCompactActionButton("•••", { options(current) })
        }
        if (state.isRadio) {
            if (state.title.isNotBlank() && !state.title.equals(state.radioStationName, true)) MusicCompactActionButton("Save Track", { saveRadio("track", listOf(state.artist, state.title).filter { it.isNotBlank() }.joinToString(" ")) })
            val artist = state.artist.ifBlank { matchedRadioTrack?.artist.orEmpty() }
            val album = state.album.ifBlank { matchedRadioTrack?.album.orEmpty() }
            if (artist.isNotBlank()) MusicCompactActionButton("Save Artist", { saveRadio("artist", artist) })
            if (album.isNotBlank()) MusicCompactActionButton("Save Album", { saveRadio("album", listOf(artist, album).filter { it.isNotBlank() }.joinToString(" ")) })
        }
    }
}

/** Wrap player actions into centered rows using their measured widths. */
@Composable private fun MusicCenteredWrap(content: @Composable () -> Unit) {
    Layout(content = content, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 5.4.dp.roundToPx()
        val children = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val rows = mutableListOf<MutableList<androidx.compose.ui.layout.Placeable>>()
        var rowWidth = 0
        for (child in children) {
            if (rows.isEmpty() || rows.last().isNotEmpty() && rowWidth + gap + child.width > constraints.maxWidth) {
                rows.add(mutableListOf())
                rowWidth = 0
            }
            if (rows.last().isNotEmpty()) rowWidth += gap
            rows.last().add(child)
            rowWidth += child.width
        }
        val heights = rows.map { row -> row.maxOf { it.height } }
        val height = (heights.sum() + gap * (rows.size - 1).coerceAtLeast(0))
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        val width = constraints.maxWidth
        layout(width, height) {
            var y = 0
            rows.forEachIndexed { index, row ->
                val used = row.sumOf { it.width } + gap * (row.size - 1)
                var x = (width - used) / 2
                for (child in row) {
                    child.placeRelative(x, y + (heights[index] - child.height) / 2)
                    x += child.width + gap
                }
                y += heights[index] + gap
            }
        }
    }
}

@Composable private fun MusicCompactActionButton(label: String, onClick: () -> Unit, enabled: Boolean = true, active: Boolean = false) {
    MusicButton(label, onClick, enabled = enabled, active = active)
}
@Composable private fun MusicOutlineButton(icon: Int, label: String, enabled: Boolean = true, prominent: Boolean = false,
    highlighted: Boolean = false, compact: Boolean = false, primary: Boolean = prominent, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val transport = label == "Play" || label == "Pause"
    val ink = if (highlighted || focused || transport) JaDesignColors.primary else Color.White
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(if (prominent) { if (compact) 48.dp else 56.dp } else { if (compact) 38.dp else 44.dp }).onFocusChanged { focused = it.isFocused }
            .background(if (primary && !transport) JaDesignColors.primary else if (focused || highlighted || transport) JaDesignColors.actionSurface(true) else JaDesignColors.surface, CircleShape)
            .then(if (focused || transport) Modifier.border(2.dp, JaDesignColors.primary, CircleShape) else Modifier)) {
        Icon(painterResource(if (transport) {
            if (label == "Play") R.drawable.ja_music_play_outline else R.drawable.ja_music_pause_outline
        } else icon), contentDescription = label, tint = if (!enabled) Color.Gray else if (primary && !transport) JaDesignColors.onPrimary else ink,
            modifier = Modifier.size(if (prominent) 28.dp else if (compact) 21.dp else 23.dp))
    }
}
@Composable private fun MusicTransportButton(icon: Int, label: String, onClick: () -> Unit, enabled: Boolean = true, primary: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    val transport = label == "Play" || label == "Pause"
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).onFocusChanged { focused = it.isFocused }
        .background(if (focused || transport) JaDesignColors.actionSurface(true) else JaDesignColors.surface, CircleShape)
        .then(if (focused || transport) Modifier.border(2.dp, JaDesignColors.primary, CircleShape) else Modifier)) {
        Icon(painterResource(if (transport) {
            if (label == "Play") R.drawable.ja_music_play_outline else R.drawable.ja_music_pause_outline
        } else icon), contentDescription = label, tint = if (focused || transport || primary) JaDesignColors.primary else JaDesignColors.text)
    }
}
@Composable private fun MusicLyrics(state: JaMusicLabService.Companion.State, onBack: () -> Unit) {
    val context = LocalContext.current
    val track = state.queue.getOrNull(state.queueIndex)
    val id = track?.id
    val title = track?.title.orEmpty()
    val artist = track?.artist.orEmpty()
    var base by remember { mutableStateOf(JaLyricaLyrics.base(context)) }
    var automatic by remember { mutableStateOf(JaLyricaLyrics.automatic(context)) }
    var serviceDialog by remember { mutableStateOf(false) }
    var draftBase by remember { mutableStateOf(base) }
    var draftAuto by remember { mutableStateOf(automatic) }
    var baseError by remember { mutableStateOf(false) }
    var searchTitle by remember(id) { mutableStateOf(title) }
    var searchArtist by remember(id) { mutableStateOf(artist) }
    var searchDialog by remember { mutableStateOf(false) }
    var draftTitle by remember { mutableStateOf("") }
    var draftArtist by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var lyrics by remember(id, base, automatic, searchTitle, searchArtist) { mutableStateOf<JaLyricaLyrics.Lyrics?>(null) }
    var message by remember(id, base, automatic, searchTitle, searchArtist) { mutableStateOf("Loading lyrics…") }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(id, searchTitle, searchArtist, base, automatic, retry) {
        if (id == null || searchTitle.isBlank() || searchArtist.isBlank()) {
            message = "Choose a song with an artist first."
            return@LaunchedEffect
        }
        message = "Loading lyrics…"
        try {
            lyrics = JaLyricaLyrics.lookup(base, automatic, searchArtist, searchTitle)
            message = if (lyrics == null) "No lyrics found. Try editing the search terms or switching servers." else ""
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Could not reach the lyrics service. Check its address or retry." }
    }
    val active = lyrics?.lines?.indexOfLast { it.milliseconds <= state.position } ?: -1
    LaunchedEffect(active, follow) { if (follow && active >= 0) scroll.animateScrollToItem(active) }
    Column(Modifier.fillMaxSize().background(JaDesignColors.background)
        .windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) { MusicButton("‹ Player", onBack); Spacer(Modifier.width(12.dp)); MusicHeading("Lyrics", Modifier.weight(1f)); MusicButton(if (follow) "Follow On" else "Follow Off", { follow = !follow }) }
        Text("${state.title} · ${state.artist}", color = musicGold)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MusicButton("Lyrics service", { draftBase = base; draftAuto = automatic; baseError = false; serviceDialog = true })
            MusicButton("Search terms", { draftTitle = searchTitle; draftArtist = searchArtist; searchDialog = true }, enabled = id != null)
            if (message.isNotBlank() && id != null) MusicButton("Retry", { retry++ })
        }
        if (serviceDialog) AlertDialog(
            onDismissRequest = { serviceDialog = false },
            title = { Text("Lyrica service") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Automatic sends song and artist names to both public servers. Choose one server or enter your own HTTPS address.")
                    MusicButton("Automatic · both public servers", { draftAuto = true; draftBase = JaLyricaLyrics.DEFAULT_BASE; baseError = false }, active = draftAuto)
                    MusicButton("Render only", { draftAuto = false; draftBase = JaLyricaLyrics.DEFAULT_BASE; baseError = false }, active = !draftAuto && draftBase.trimEnd('/') == JaLyricaLyrics.DEFAULT_BASE)
                    MusicButton("Hugging Face only", { draftAuto = false; draftBase = JaLyricaLyrics.HF_BASE; baseError = false }, active = !draftAuto && draftBase.trimEnd('/') == JaLyricaLyrics.HF_BASE)
                    JaEntryField(draftBase, { draftBase = it; draftAuto = false; baseError = false }, Modifier.fillMaxWidth(),
                        label = { Text("Server address") })
                    if (baseError) Text("Enter a valid HTTPS address without credentials or query parameters.")
                }
            },
            confirmButton = {
                JaTextButton(onClick = {
                    if (JaLyricaLyrics.saveBase(context, draftBase, draftAuto)) {
                        base = JaLyricaLyrics.base(context)
                        automatic = JaLyricaLyrics.automatic(context)
                        retry++
                        serviceDialog = false
                    } else baseError = true
                }) { Text("Save") }
            },
            dismissButton = { JaTextButton(onClick = { serviceDialog = false }) { Text("Cancel") } }
        )
        if (searchDialog) AlertDialog(
            onDismissRequest = { searchDialog = false },
            title = { Text("Search lyrics") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    JaEntryField(draftArtist, { draftArtist = it }, Modifier.fillMaxWidth(), label = { Text("Artist") })
                    JaEntryField(draftTitle, { draftTitle = it }, Modifier.fillMaxWidth(), label = { Text("Song") })
                    MusicButton("Use track information", { draftArtist = artist; draftTitle = title })
                }
            },
            confirmButton = {
                JaTextButton(enabled = draftArtist.isNotBlank() && draftTitle.isNotBlank(), onClick = {
                    searchArtist = draftArtist.trim(); searchTitle = draftTitle.trim()
                    retry++; searchDialog = false
                }) { Text("Search") }
            },
            dismissButton = { JaTextButton(onClick = { searchDialog = false }) { Text("Cancel") } }
        )
        if (message.isNotBlank()) Text(message, color = Color.White)
        LazyColumn(Modifier.weight(1f), state = scroll, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            val data = lyrics
            if (data != null && data.lines.isNotEmpty()) itemsIndexed(data.lines) { i, line -> Text(line.text.ifBlank { "♪" }, color = if (i == active) musicGold else Color.White,
                style = MaterialTheme.typography.headlineSmall, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
            else if (data != null) item { Text(data.text, color = Color.White, style = MaterialTheme.typography.headlineSmall) }
        }
        lyrics?.credits?.takeIf { it.isNotBlank() }?.let { Text(it, color = Color.LightGray, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MusicButton(if (state.playing) "Pause" else "Play", { JaMusicLabService.playPause() }); MusicButton("Next", { JaMusicLabService.next() })
        }
    }
}
