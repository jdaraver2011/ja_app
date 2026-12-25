package com.example.ja

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.media3.common.Player
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import java.lang.ref.WeakReference
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared Media3 control defaults for embedded, native and live TV playback. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.configureJaExoControls(
    player: Player, controllerEnabled: Boolean = true, subtitleRequest: PlaybackRequest? = null
) {
    this.player = player
    useController = controllerEnabled
    setControllerAutoShow(false)
    setShowSubtitleButton(false)
    setControllerShowTimeoutMs(5_000)
    keepScreenOn = true

    findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)?.apply {
        setShowRewindButton(false)
        setShowFastForwardButton(false)
    }
    setJaExoAction(R.id.ja_exo_rewind,R.drawable.ic_ja_player_rewind,"Rewind 30 seconds",
        enabled=player.isCommandAvailable(Player.COMMAND_SEEK_BACK),
        anchorId=androidx.media3.ui.R.id.exo_duration, insertAfterAnchor=true) {
        if(player.isCommandAvailable(Player.COMMAND_SEEK_BACK))
            player.seekTo((player.currentPosition-JA_EXO_SEEK_INCREMENT_MS).coerceAtLeast(0L))
    }
    setJaExoAction(R.id.ja_exo_forward,R.drawable.ic_ja_player_forward,"Forward 30 seconds",
        enabled=player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD),
        anchorId=R.id.ja_exo_rewind, insertAfterAnchor=true) {
        if(player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)) {
            val target=player.currentPosition+JA_EXO_SEEK_INCREMENT_MS
            player.seekTo(if(player.duration>0L)target.coerceAtMost(player.duration) else target)
        }
    }
    bindJaExoSeekState(this,player)
    if (!isJaMovieController()) setJaExoVolumeSlider(player)
    setJaExoAction(R.id.ja_exo_captions, R.drawable.ic_ja_player_captions, "Subtitles") {
        showJaTrackPicker(player, androidx.media3.common.C.TRACK_TYPE_TEXT, R.id.ja_exo_captions, subtitleRequest)
    }
    findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_controller)?.let { tintJaControllerIcons(it) }
}

private fun PlayerView.isJaMovieController(): Boolean =
    findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)?.tag == "ja_movie_controller"

/** Keep Media3's original button surfaces and focus behavior, changing only the icon tint. */
private fun tintJaControllerIcons(group: ViewGroup) {
    for (i in 0 until group.childCount) {
        when (val child = group.getChildAt(i)) {
            is ImageButton -> child.imageTintList = ColorStateList.valueOf(JaDesignColors.button.toArgb())
            is ViewGroup -> tintJaControllerIcons(child)
        }
    }
}

/** Keeps Compose-only player chrome synchronized with Media3 controller visibility. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.setJaControllerVisibilityListener(onVisibilityChanged: (Boolean) -> Unit) {
    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
        onVisibilityChanged(visibility == View.VISIBLE)
    })
}

internal const val JA_EXO_SEEK_INCREMENT_MS = 30_000

private fun bindJaExoSeekState(view: PlayerView, player: Player) {
    if (view.getTag(R.id.ja_exo_controls_player) !== player) {
        val previousPlayer = view.getTag(R.id.ja_exo_controls_player) as? Player
        val previousListener = view.getTag(R.id.ja_exo_controls_listener) as? Player.Listener
        if (previousPlayer != null && previousListener != null) previousPlayer.removeListener(previousListener)
        val viewRef = WeakReference(view)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                viewRef.get()?.let { updateJaExoSeekState(it, player) }
            }
        }
        view.setTag(R.id.ja_exo_controls_player, player)
        view.setTag(R.id.ja_exo_controls_listener, listener)
        player.addListener(listener)
    }
    updateJaExoSeekState(view, player)
}

private fun updateJaExoSeekState(view: PlayerView, player: Player) {
    val canBack = player.isCommandAvailable(Player.COMMAND_SEEK_BACK)
    val canForward = player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)
    view.findViewById<ImageButton>(R.id.ja_exo_rewind)?.apply {
        isEnabled = canBack
        alpha = if (canBack) 1f else 0.42f
    }
    view.findViewById<ImageButton>(R.id.ja_exo_forward)?.apply {
        isEnabled = canForward
        alpha = if (canForward) 1f else 0.42f
    }
}

/** Use a real icon and an accessibility label for compact player actions. */
internal fun android.widget.ImageButton.styleJaExoAction(
    iconRes: Int,
    description: String,
    onClick: () -> Unit
) {
    setImageResource(iconRes)
    contentDescription = description
    isFocusable = true
    isFocusableInTouchMode = true
    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
    val density = resources.displayMetrics.density
    val inset = (8 * density).toInt()
    setPadding(inset, inset / 2, inset, inset / 2)
    imageTintList = ColorStateList.valueOf(JaDesignColors.button.toArgb())
    val selectable = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
    background = selectable.getDrawable(0)
    selectable.recycle()
    setOnClickListener { onClick() }
}

/** Adds or updates an icon action in Media3's shared bottom controller row. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.setJaExoAction(
    id: Int,
    iconRes: Int,
    description: String,
    visible: Boolean = true,
    enabled: Boolean = true,
    anchorId: Int? = null,
    insertAfterAnchor: Boolean = false,
    onClick: () -> Unit
) {
    val button = findViewById<ImageButton>(id) ?: run {
        val settings = findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
        val anchor = anchorId?.let { findViewById<View>(it) } ?: settings
        val row = (anchor.parent as? ViewGroup) ?: (settings.parent as? ViewGroup) ?: return
        ImageButton(context).also { created ->
            created.id = id
            val size = (48 * resources.displayMetrics.density).toInt()
            val layoutHeight = settings.layoutParams?.height?.takeIf { it > 0 } ?: size
            val anchorIndex = row.indexOfChild(anchor).takeIf { it >= 0 } ?: row.indexOfChild(settings)
            val insertionIndex = (anchorIndex + if (insertAfterAnchor) 1 else 0).coerceIn(0, row.childCount)
            row.addView(created, insertionIndex, LinearLayout.LayoutParams(size, layoutHeight))
        }
    }
    button.styleJaExoAction(iconRes, description, onClick)
    button.visibility = if (visible) View.VISIBLE else View.GONE
    button.isEnabled = enabled
    button.alpha = if (enabled) 1f else 0.42f
}

/** Reorders only JA and Media3 action buttons, leaving the rest of the controller intact. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.arrangeJaExoActionsInOrder(ids: List<Int>) {
    if (isJaMovieController()) return
    val settings = findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
    val row = settings.parent as? ViewGroup ?: return
    val actions = ids.distinct().mapNotNull { findViewById<View>(it) }
        .filter { it !== settings && it.parent === row }
    val settingsIndex = row.indexOfChild(settings)
    val alreadyOrdered = settingsIndex >= actions.size &&
        actions.indices.all { row.getChildAt(settingsIndex - actions.size + it) === actions[it] }
    if (alreadyOrdered) return
    val focused = row.findFocus()
    actions.forEach(row::removeView)
    var index = row.indexOfChild(settings).takeIf { it >= 0 } ?: row.childCount
    actions.forEach { action -> row.addView(action, index++) }
    if (focused != null && focused.isAttachedToWindow && !focused.hasFocus()) focused.requestFocus()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerView.setJaExoVolumeSlider(player: Player) {
    val settings = findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
    val row = settings.parent as? ViewGroup ?: return
    val slider = findViewById<SeekBar>(R.id.ja_exo_volume_slider) ?: run {
        JaConfirmVolumeSeekBar(context).also { created ->
            created.id = R.id.ja_exo_volume_slider
            val width = (96 * resources.displayMetrics.density).toInt()
            val height = settings.layoutParams?.height?.takeIf { it > 0 }
                ?: (48 * resources.displayMetrics.density).toInt()
            created.max = 100
            created.contentDescription = "Player volume"
            created.isFocusable = true
            created.isFocusableInTouchMode = true
            created.progressTintList = ColorStateList.valueOf(Color.rgb(24, 176, 224))
            created.thumbTintList = ColorStateList.valueOf(Color.rgb(24, 176, 224))
            row.addView(created, row.indexOfChild(settings), LinearLayout.LayoutParams(width, height))
        }
    }
    val target = (player.volume.coerceIn(0f, 1f) * 100).toInt()
    if (slider.progress != target) slider.progress = target
    if (slider.tag != player) {
        slider.tag = player
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) player.volume = progress / 100f
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
    }
}

/** A focused slider is navigable but does not change until OK explicitly activates it. */
private class JaConfirmVolumeSeekBar(context: android.content.Context) : SeekBar(context) {
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    isActivated = !isActivated
                    announceForAccessibility(if (isActivated) "Volume slider active" else "Volume slider inactive")
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!isActivated) {
                    val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) View.FOCUS_LEFT else View.FOCUS_RIGHT
                    focusSearch(direction)?.takeIf { it.isFocusable && it.visibility == View.VISIBLE }?.requestFocus()
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (isActivated) {
                    isActivated = false
                    announceForAccessibility("Volume slider inactive")
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) isActivated = false
    }
}

/** Small translucent menu shown above the monitor icon in the player control row. */
@Composable
internal fun JaExoResizeOptionsOverlay(
    selected: JaExoResizeMode,
    onSelect: (JaExoResizeMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.border(1.dp, ComposeColor(0x66FFFFFF), RoundedCornerShape(18.dp)),
        color = ComposeColor(0xE61A2733),
        contentColor = ComposeColor.White,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = 12.dp
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text("Picture size", Modifier.padding(start = 12.dp, top = 4.dp, bottom = 2.dp),
                color = ComposeColor(0xFFFFB43B), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            JaExoResizeMode.entries.forEach { option ->
                JaButton(
                    onClick = { onSelect(option) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = jaButtonColors(option == selected)
                ) {
                    Text(if (option == selected) "✓  ${option.label}" else option.label,
                        modifier = Modifier.fillMaxWidth(), fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
internal fun JaExoPlayerHeader(title: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth()
            .background(ComposeColor(0x99000000))
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = ComposeColor.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


/** Present the tracks exposed by the current media item, with an explicit off option for captions. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.showJaTrackPicker(
    player: Player, type: Int, anchorId: Int, subtitleRequest: PlaybackRequest? = null
) {
    val anchor = findViewById<View>(anchorId)
    val tracks = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
    }
    val captions = type == androidx.media3.common.C.TRACK_TYPE_TEXT
    val labels = mutableListOf(if (captions) "Off" else "Automatic")
    tracks.forEachIndexed { number, (group, index) ->
        val format = group.getTrackFormat(index)
        val language = format.language?.takeUnless { it.isBlank() || it == "und" }
            ?.let { java.util.Locale.forLanguageTag(it.replace('_', '-')).displayLanguage }
            ?.takeIf { it.isNotBlank() }
        val name = listOfNotNull(language, format.label?.takeIf { it.isNotBlank() && it != language })
            .joinToString(" · ").ifBlank { "Track ${number + 1}" }
        labels += "${number + 1}. $name"
    }
    val selected = tracks.indexOfFirst { (group, index) -> group.isTrackSelected(index) }
        .let { if (it < 0) 0 else it + 1 }
    val dialog = android.app.AlertDialog.Builder(context)
        .setTitle(if (captions) {
            if (tracks.isEmpty()) "Subtitles · No tracks available" else "Subtitles"
        } else "Audio track")
        .setSingleChoiceItems(labels.toTypedArray(), selected) { dlg, which ->
            val builder = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(type)
                .setTrackTypeDisabled(type, captions && which == 0)
            if (which > 0) {
                val (group, index) = tracks[which - 1]
                if (player.currentTracks.groups.any { it.mediaTrackGroup == group.mediaTrackGroup && it.isTrackSupported(index) }) {
                    builder.setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, listOf(index)))
                }
            }
            player.trackSelectionParameters = builder.build()
            dlg.dismiss()
        }
        .setNegativeButton("Close", null)
        .apply {
            if (captions && tracks.isEmpty() && subtitleRequest != null) {
                setNeutralButton("Find online") { _, _ ->
                    JaOpenSubtitles.show(context, player, subtitleRequest, anchor ?: this@showJaTrackPicker)
                }
            }
        }
        .create()
    dialog.setOnDismissListener {
        showController()
        anchor?.post { if (anchor.isShown) anchor.requestFocus() }
    }
    dialog.show()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.cycleJaPictureSize(mode: JaExoResizeMode, onSelected: (JaExoResizeMode) -> Unit) {
    val next = mode.next()
    resizeMode = next.toMedia3ResizeMode()
    onSelected(next)
    android.widget.Toast.makeText(context, "Picture size: ${next.label}", android.widget.Toast.LENGTH_SHORT).show()
}
