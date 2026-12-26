package com.example.ja

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val radioGold get() = JaDesignColors.primary
private val radioPanel = Color(0xFF233747)
private val radioModes = listOf("Nearby", "Countries", "Genres", "Search", "Favorites", "Recent")

@Composable
internal fun JaMusicRadioScreen(
    context: Context,
    playerState: JaMusicLabService.Companion.State,
    modifier: Modifier = Modifier,
    requestNotifications: () -> Unit = {}
) {
    val appContext = context.applicationContext
    val repository = remember { JaRadioBrowser(appContext) }
    val scope = rememberCoroutineScope()
    val zip = remember { JaWeatherRepository(appContext).savedZip() }
    var mode by remember { mutableStateOf("Nearby") }
    var search by remember { mutableStateOf("") }
    var submittedSearch by remember { mutableStateOf("") }
    var selectedCountry by remember { mutableStateOf<JaRadioFacet?>(null) }
    var selectedGenre by remember { mutableStateOf<JaRadioFacet?>(null) }
    var locality by remember { mutableStateOf<JaRadioLocality?>(null) }
    var stations by remember { mutableStateOf(emptyList<JaRadioStation>()) }
    var popular by remember { mutableStateOf(emptyList<JaRadioStation>()) }
    var facets by remember { mutableStateOf(emptyList<JaRadioFacet>()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var reload by remember { mutableIntStateOf(0) }
    var favoriteUuids by remember { mutableStateOf(repository.favorites().map { it.stationUuid }.toSet()) }
    val currentUuid = playerState.radioStationUuid

    fun playStation(station: JaRadioStation) {
        requestNotifications()
        error = "Connecting to ${station.name}…"
        scope.launch {
            try {
                val url = withContext(Dispatchers.IO) { repository.click(station) }
                repository.remember(station)
                JaMusicLabService.playRadio(appContext, station, url)
                favoriteUuids = repository.favorites().map { it.stationUuid }.toSet()
                revision++
                error = ""
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "Could not open ${station.name}. Try another station." }
        }
    }

    LaunchedEffect(mode, reload, submittedSearch, selectedCountry, selectedGenre, zip, revision) {
        loading = true
        error = ""
        try {
            when (mode) {
                "Nearby" -> {
                    if (zip.matches(Regex("[0-9]{5}"))) {
                        val result = withContext(Dispatchers.IO) { repository.localStations(zip) }
                        locality = result.first
                        stations = result.second
                    } else {
                        locality = null
                        stations = emptyList()
                    }
                    popular = withContext(Dispatchers.IO) { repository.popular() }
                }
                "Countries" -> {
                    if (selectedCountry == null) facets = withContext(Dispatchers.IO) { repository.countries() }
                    else stations = withContext(Dispatchers.IO) { repository.stationsForCountry(selectedCountry!!.code) }
                }
                "Genres" -> {
                    if (selectedGenre == null) facets = withContext(Dispatchers.IO) { repository.genres() }
                    else stations = withContext(Dispatchers.IO) { repository.stationsForTag(selectedGenre!!.name) }
                }
                "Search" -> stations = if (submittedSearch.isBlank()) emptyList()
                    else withContext(Dispatchers.IO) { repository.search(submittedSearch) }
                "Favorites" -> stations = repository.favorites()
                "Recent" -> stations = repository.recent()
            }
            favoriteUuids = repository.favorites().map { it.stationUuid }.toSet()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            error = "Radio directory is unavailable. Showing saved stations where possible."
            stations = when (mode) { "Favorites" -> repository.favorites(); "Recent" -> repository.recent(); else -> emptyList() }
        } finally { loading = false }
    }

    Column(modifier.fillMaxSize().background(JaDesignColors.background).padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val phone = jaPhoneUi()
        val modeButtons: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                radioModes.forEach { label ->
                    RadioButton(label, { mode = label; selectedCountry = null; selectedGenre = null }, active = mode == label)
                }
            }
        }
        if (!phone) modeButtons()
        when (mode) {
            "Search" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JaEntryField(search, { search = it }, Modifier.weight(1f), label = { Text("Station name") }, singleLine = true)
                RadioButton("Search", { submittedSearch = search.trim() }, enabled = search.isNotBlank())
            }
            "Countries" -> selectedCountry?.let { facet ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadioButton("‹ Countries", { selectedCountry = null })
                    Text("${facet.name} · ${facet.count} stations", color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
            "Genres" -> selectedGenre?.let { facet ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadioButton("‹ Genres", { selectedGenre = null })
                    Text(facet.name, color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = radioGold)
        if (error.isNotBlank()) Text(error, color = radioGold, style = MaterialTheme.typography.bodySmall)
        if (mode == "Nearby" && !zip.matches(Regex("[0-9]{5}"))) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Set your Weather ZIP code to find nearby radio stations.", color = Color.White,
                    style = MaterialTheme.typography.titleMedium)
                Text("JA Radio uses the ZIP saved on this device. It does not request device location.", color = Color.LightGray,
                    style = MaterialTheme.typography.bodySmall)
            }
        } else if (mode == "Countries" && selectedCountry == null) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { RadioHeading("Explore the world") }
                items(facets, key = { it.code }) { facet ->
                    RadioButton("${facet.name}  ·  ${facet.count}", { selectedCountry = facet }, Modifier.fillMaxWidth())
                }
            }
        } else if (mode == "Genres" && selectedGenre == null) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { RadioHeading("Browse by genre") }
                items(facets, key = { it.name }) { facet ->
                    RadioButton("${facet.name}  ·  ${facet.count}", { selectedGenre = facet }, Modifier.fillMaxWidth())
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (mode == "Nearby") {
                    item {
                        RadioHeading(if (locality != null) "Near ${locality!!.label}" else "Nearby stations")
                        Text("Stations are sorted by distance when the directory provides location data.",
                            color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                    }
                } else if (mode == "Search") item { RadioHeading(if (submittedSearch.isBlank()) "Search stations around the world" else "Results for “$submittedSearch”") }
                else if (mode == "Favorites") item { RadioHeading("Your favorite stations") }
                else if (mode == "Recent") item { RadioHeading("Recently played") }
                if (stations.isEmpty() && !loading) item {
                    Text(when (mode) {
                        "Nearby" -> "No local stations found for this ZIP yet. Try Countries or Search."
                        "Favorites" -> "Favorite a station to keep it here."
                        "Recent" -> "Stations you play will appear here."
                        "Search" -> if (submittedSearch.isBlank()) "Search by station name." else "No stations found."
                        else -> "No stations found."
                    }, color = Color.LightGray, modifier = Modifier.padding(vertical = 12.dp))
                }
                items(stations, key = { it.stationUuid }) { station ->
                    RadioStationRow(station, isFavorite = station.stationUuid in favoriteUuids,
                        isPlaying = currentUuid == station.stationUuid,
                        onPlay = { playStation(station) }, onFavorite = {
                            repository.toggleFavorite(station)
                            favoriteUuids = repository.favorites().map { it.stationUuid }.toSet()
                            revision++
                        })
                }
                if (mode == "Nearby" && popular.isNotEmpty()) {
                    item { Spacer(Modifier.height(8.dp)); RadioHeading("Popular worldwide") }
                    items(popular.take(12), key = { "popular:${it.stationUuid}" }) { station ->
                        RadioStationRow(station, station.stationUuid in favoriteUuids,
                            currentUuid == station.stationUuid, { playStation(station) }, {
                                repository.toggleFavorite(station); favoriteUuids = repository.favorites().map { it.stationUuid }.toSet(); revision++
                            })
                    }
                }
                item { RadioButton("Refresh", { reload++ }, modifier = Modifier.fillMaxWidth(), enabled = !loading) }
            }
        }
        if (phone) modeButtons()
    }
}

@Composable
private fun RadioHeading(text: String) {
    Text(text, color = Color.White, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
}

@Composable
private fun RadioButton(text: String, click: () -> Unit, modifier: Modifier = Modifier,
    active: Boolean = false, enabled: Boolean = true, content: (@Composable RowScope.() -> Unit)? = null) {
    MusicButton(text, click, modifier, active, enabled, content)
}

@Composable
private fun RadioStationRow(station: JaRadioStation, isFavorite: Boolean, isPlaying: Boolean,
    onPlay: () -> Unit, onFavorite: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (isPlaying) JaDesignColors.surface else Color.Transparent)
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.dp, JaDesignColors.primary, RoundedCornerShape(8.dp)) else Modifier)
        .padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton("", onPlay, Modifier.weight(1f), active = isPlaying) {
            AsyncImage(station.favicon.takeIf { it.startsWith("https://") }, null,
                Modifier.size(46.dp).clip(RoundedCornerShape(6.dp)).background(radioPanel))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(station.name, color = LocalContentColor.current, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val details = listOf(station.country, station.state, station.codec.takeIf { it.isNotBlank() },
                    station.bitrate.takeIf { it > 0 }?.let { "${it} kbps" }).filterNotNull().filter { it.isNotBlank() }.distinct().joinToString(" · ")
                Text(details.ifBlank { station.language.ifBlank { "Internet radio" } }, color = LocalContentColor.current.copy(alpha = 0.8f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                if (station.tags.isNotBlank()) Text(station.tags.split(',').take(3).joinToString(" · "), color = LocalContentColor.current.copy(alpha = 0.8f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp)
            }
        }
        RadioButton(if (isFavorite) "♥" else "♡", onFavorite,
            modifier = Modifier.defaultMinSize(minWidth = 48.dp).musicEndToPlayer(), active = isFavorite)
    }
}
