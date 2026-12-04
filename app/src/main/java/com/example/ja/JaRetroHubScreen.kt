package com.example.ja

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ja.retro.Game
import com.example.ja.retro.GameDb
import com.example.ja.retro.Library
import com.example.ja.retro.Paths
import com.example.ja.retro.RetroArchiveClient
import com.example.ja.retro.Systems
import com.example.ja.retro.TitleScreenVerifier
import com.example.ja.retro.ArtLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private val retroBackground = Color(0xFF12171D)
private val retroSurface = Color(0xFF243746)
private val retroAccent = Color(0xFFE5A43B)

@Composable
internal fun JaRetroHubScreen(modifier: Modifier = Modifier, onExit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val systems = remember { Systems.all().filterNot { it.id in setOf("c64", "vic20", "amiga", "arcade", "segacd", "saturn", "psx", "3do") } }
    var systemId by remember { mutableStateOf(systems.firstOrNull()?.id ?: "nes") }
    val system = remember(systemId) { Systems.byId(systemId) ?: systems.first() }
    var section by remember { mutableStateOf("Library") }
    var games by remember { mutableStateOf(emptyList<Game>()) }
    var query by remember { mutableStateOf("") }
    var archiveItems by remember { mutableStateOf(emptyList<RetroArchiveClient.Item>()) }
    var selectedItem by remember { mutableStateOf<RetroArchiveClient.Item?>(null) }
    var archiveFiles by remember { mutableStateOf(emptyList<RetroArchiveClient.GameFile>()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Only checksum-verified commercial releases are shown.") }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { GameDb.get(context).cleanupTemporaryGames() }
    }
    LaunchedEffect(systemId, section, reload) {
        if (section == "Library") games = withContext(Dispatchers.IO) { GameDb.get(context).games(systemId) }
    }

    val importGames = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            status = "Importing and verifying selected games…"
            val message = withContext(Dispatchers.IO) {
                runCatching {
                    val directory = Paths.roms(context, system.id)
                    uris.forEach { uri ->
                        val name = safeName(displayName(context, uri))
                        if (!system.acceptsExt(Paths.ext(name)) || !TitleScreenVerifier.canVerifyFormat(system, File(name)))
                            error("${File(name).name} is not a supported strict-verification format for ${system.name}.")
                        val destination = uniqueImportDestination(directory, name)
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(destination).use { output -> input.copyTo(output) }
                        } ?: error("Could not open $name")
                    }
                    Library.scan(context, system, null)
                    GameDb.get(context).games(system.id).size
                }.fold({ "Import complete. ${it} verified game(s) available." }, { "Import failed: ${it.message ?: "unknown error"}" })
            }
            status = message
            busy = false
            reload++
        }
    }

    fun searchArchive() {
        scope.launch {
            busy = true; selectedItem = null; archiveFiles = emptyList(); status = "Searching Internet Archive…"
            val result = withContext(Dispatchers.IO) { runCatching { RetroArchiveClient.search(query, 1) } }
            archiveItems = result.getOrElse { emptyList() }
            status = result.fold({ "${it.size} archive item(s). A selected file downloads only when you choose it." },
                { "Archive search failed: ${it.message ?: "network error"}" })
            busy = false
        }
    }

    fun openArchiveItem(item: RetroArchiveClient.Item) {
        scope.launch {
            busy = true; selectedItem = item; archiveFiles = emptyList(); status = "Loading files for ${item.title}…"
            val result = withContext(Dispatchers.IO) { runCatching { RetroArchiveClient.files(item.id, system) } }
            archiveFiles = result.getOrElse { emptyList() }
            status = result.fold({ if (it.isEmpty()) "No directly playable ${system.name} files in this item." else "Choose one file to download and verify." },
                { "Could not read item: ${it.message ?: "metadata error"}" })
            busy = false
        }
    }

    fun downloadAndPlay(item: RetroArchiveClient.Item, file: RetroArchiveClient.GameFile) {
        scope.launch {
            busy = true; status = "Downloading selected title…"
            val downloaded = withContext(Dispatchers.IO) {
                runCatching {
                    val target = File(Paths.roms(context, system.id), ".ja-temp-${System.currentTimeMillis()}-${safeName(File(file.name).name)}")
                    RetroArchiveClient.download(item.id, file, target)
                    val verification = TitleScreenVerifier.verify(context, target, system)
                    if (!verification.commercial) {
                        target.delete()
                        error("This file could not be confirmed as an official commercial release for ${system.name}; it was deleted.")
                    }
                    val game = Game().apply {
                        this.system = system.id
                        path = target.absolutePath
                        title = verification.title ?: Library.cleanTitle(File(file.name).nameWithoutExtension)
                        matchName = title
                        sha1 = verification.sha1
                        size = target.length()
                        commercialVerified = true
                        temporaryDownload = true
                    }
                    GameDb.get(context).insert(game)
                    GameDb.get(context).markTemporaryDownload(game.id)
                    game.id
                }
            }
            busy = false
            downloaded.onSuccess { id ->
                status = "Verified commercial release. Starting game…"
                GameActivityLaunch.start(context, id)
            }.onFailure {
                status = it.message ?: "Download or verification failed."
            }
        }
    }

    Surface(modifier = modifier.fillMaxSize(), color = retroBackground) {
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onExit, colors = ButtonDefaults.buttonColors(containerColor = retroSurface)) { Text("‹ JA") }
                Spacer(Modifier.width(14.dp))
                Text("JA Retro", color = retroAccent, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text("Commercial releases only", color = Color.LightGray, fontSize = 13.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Library", "Internet Archive", "BIOS & Cores").forEach { name ->
                    Button(onClick = {
                        section = name
                        if (name != "Internet Archive") { selectedItem = null; archiveFiles = emptyList() }
                        if (name == "BIOS & Cores") context.startActivity(android.content.Intent(context, com.example.ja.retro.ManageActivity::class.java))
                    }, colors = ButtonDefaults.buttonColors(containerColor = if (section == name) retroAccent else retroSurface)) {
                        Text(name, color = if (section == name) Color.Black else Color.White)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (section == "Library") {
                    Button(onClick = { importGames.launch(arrayOf("*/*")) }, colors = ButtonDefaults.buttonColors(containerColor = retroSurface)) { Text("Import local games") }
                }
            }
            Spacer(Modifier.height(10.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(systems, key = { it.id }) { entry ->
                    Button(onClick = {
                        systemId = entry.id
                        selectedItem = null; archiveItems = emptyList(); archiveFiles = emptyList()
                    }, colors = ButtonDefaults.buttonColors(containerColor = if (entry.id == systemId) retroAccent else retroSurface)) {
                        Text(entry.name, color = if (entry.id == systemId) Color.Black else Color.White)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (section == "Internet Archive") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.weight(1f),
                        label = { Text("Search Console Living Room") }, singleLine = true)
                    Button(onClick = { searchArchive() }, enabled = !busy, colors = ButtonDefaults.buttonColors(containerColor = retroAccent)) { Text("Search", color = Color.Black) }
                    if (selectedItem != null) Button(onClick = { selectedItem = null; archiveFiles = emptyList() }, colors = ButtonDefaults.buttonColors(containerColor = retroSurface)) { Text("Results") }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = retroAccent, strokeWidth = 2.dp)
                Text(status, Modifier.padding(start = if (busy) 9.dp else 0.dp), color = Color.LightGray, fontSize = 14.sp)
            }
            Spacer(Modifier.height(8.dp))
            when (section) {
                "Library" -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (games.isEmpty()) item {
                        RetroInfoCard("No verified ${system.name} games in the library.",
                            "Import a local file or search Internet Archive. A title is downloaded only after you select its file; archive downloads must pass the commercial-release checksum check before they can start.")
                    }
                    items(games, key = { it.id }) { game ->
                        RetroGameRow(game, onClick = { (context as? Activity)?.let { com.example.ja.retro.GameActivity.start(it, game) } })
                    }
                }
                "Internet Archive" -> {
                    val files = archiveFiles
                    val item = selectedItem
                    if (item != null) LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Text(item.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp) }
                        items(files, key = { it.name }) { file ->
                            RetroChoiceRow(file.name, if (file.size > 0) android.text.format.Formatter.formatShortFileSize(context, file.size) else "") {
                                downloadAndPlay(item, file)
                            }
                        }
                        if (files.isEmpty() && !busy) item { RetroInfoCard("No directly playable files found", "This item may be a collection or use a compressed disc format. It remains unmodified; choose another item or import a supported local file.") }
                    } else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (archiveItems.isEmpty() && !busy) item { RetroInfoCard("Search the Console Living Room", "The game catalog stays as metadata until you choose an individual title file to download.") }
                        items(archiveItems, key = { it.id }) { archive -> RetroChoiceRow(archive.title, archive.id) { openArchiveItem(archive) } }
                    }
                }
                else -> LazyColumn { item { RetroInfoCard("BIOS, cores and save states", "BIOS files and emulator cores are managed in the RetroHub tools screen. Save states are kept in JA storage. Temporary Internet Archive game files are deleted when gameplay ends.") } }
            }
            Text("Artwork: libretro-thumbnails · Release data: Title Screen (CC BY 4.0)", Modifier.padding(top = 6.dp), color = Color.Gray, fontSize = 11.sp)
        }
    }
}

@Composable
private fun RetroGameRow(game: Game, onClick: () -> Unit) {
    val context = LocalContext.current
    val artworkKey = "${game.system}/${game.artName()}"
    Surface(Modifier.fillMaxWidth().clickable(onClick = onClick), color = retroSurface, shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val system = Systems.byId(game.system)
            AndroidView(
                factory = { viewContext -> ImageView(viewContext).apply { scaleType = ImageView.ScaleType.CENTER_CROP } },
                update = { image ->
                    if (image.tag != artworkKey && system != null) ArtLoader.get(context).load(image, game)
                },
                modifier = Modifier.size(width = 54.dp, height = 68.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(game.title ?: "Untitled game", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${game.system.uppercase()}  ·  commercial release verified", color = Color.LightGray, fontSize = 13.sp)
            }
            Text("PLAY", color = retroAccent, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun RetroChoiceRow(title: String, subtitle: String, onClick: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clickable(onClick = onClick), color = retroSurface, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                if (subtitle.isNotBlank()) Text(subtitle, color = Color.LightGray, fontSize = 12.sp)
            }
            Text("›", color = retroAccent, fontSize = 24.sp)
        }
    }
}

@Composable
private fun RetroInfoCard(title: String, body: String) {
    Surface(Modifier.fillMaxWidth(), color = retroSurface, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(18.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.height(5.dp))
            Text(body, color = Color.LightGray, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private object GameActivityLaunch {
    fun start(context: Context, gameId: Long) {
        val intent = android.content.Intent(context, com.example.ja.retro.GameActivity::class.java)
            .putExtra(com.example.ja.retro.GameActivity.EXTRA_GAME_ID, gameId)
        context.startActivity(intent)
    }
}

private fun displayName(context: Context, uri: Uri): String =
    com.example.ja.retro.Ui.displayName(context, uri)

private fun safeName(name: String): String = File(name).name.replace(Regex("[^A-Za-z0-9._ -]"), "_")

private fun uniqueImportDestination(directory: File, name: String): File {
    val original = File(directory, name)
    if (!original.exists()) return original
    val extension = Paths.ext(name)
    val base = if (extension.isEmpty()) name else name.dropLast(extension.length + 1)
    var suffix = 2
    while (true) {
        val candidate = File(directory, if (extension.isEmpty()) "$base ($suffix)" else "$base ($suffix).$extension")
        if (!candidate.exists()) return candidate
        suffix++
    }
}
