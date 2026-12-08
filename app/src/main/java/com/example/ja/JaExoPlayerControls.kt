package com.example.ja

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.media3.common.Player
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import java.lang.ref.WeakReference
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shared Media3 control defaults for embedded, native and live TV playback. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerView.configureJaExoControls(player: Player, controllerEnabled: Boolean = true) {
    this.player = player
    useController = controllerEnabled
    setControllerAutoShow(false)
    setShowSubtitleButton(true)
    setControllerShowTimeoutMs(5_000)
    keepScreenOn = true

    findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)?.apply {
        setShowRewindButton(false)
        setShowFastForwardButton(false)
    }
    setJaExoAction(R.id.ja_exo_rewind,R.drawable.ic_ja_player_rewind,"Rewind 30 seconds",
        enabled=player.isCommandAvailable(Player.COMMAND_SEEK_BACK)) {
        if(player.isCommandAvailable(Player.COMMAND_SEEK_BACK))
            player.seekTo((player.currentPosition-JA_EXO_SEEK_INCREMENT_MS).coerceAtLeast(0L))
    }
    setJaExoAction(R.id.ja_exo_forward,R.drawable.ic_ja_player_forward,"Forward 30 seconds",
        enabled=player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)) {
        if(player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD)) {
            val target=player.currentPosition+JA_EXO_SEEK_INCREMENT_MS
            player.seekTo(if(player.duration>0L)target.coerceAtMost(player.duration) else target)
        }
    }
    bindJaExoSeekState(this,player)
    setJaExoVolumeSlider(player)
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
    imageTintList = ColorStateList.valueOf(Color.WHITE)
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
    onClick: () -> Unit
) {
    val button = findViewById<ImageButton>(id) ?: run {
        val settings = findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
        val row = settings.parent as? ViewGroup ?: return
        ImageButton(context).also { created ->
            created.id = id
            val size = (48 * resources.displayMetrics.density).toInt()
            val layoutHeight = settings.layoutParams?.height?.takeIf { it > 0 } ?: size
            row.addView(created, row.indexOfChild(settings), LinearLayout.LayoutParams(size, layoutHeight))
        }
    }
    button.styleJaExoAction(iconRes, description, onClick)
    button.visibility = if (visible) View.VISIBLE else View.GONE
    button.isEnabled = enabled
    button.alpha = if (enabled) 1f else 0.42f
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerView.setJaExoVolumeSlider(player: Player) {
    val settings = findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
    val row = settings.parent as? ViewGroup ?: return
    val slider = findViewById<SeekBar>(R.id.ja_exo_volume_slider) ?: run {
        SeekBar(context).also { created ->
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

@Composable
internal fun JaExoPlayerHeader(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth()
            .background(ComposeColor(0x99000000))
            .padding(start = 12.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                painter = painterResource(R.drawable.ic_ja_player_back),
                contentDescription = "Back",
                tint = ComposeColor.White
            )
        }
        Text(
            text = title,
            color = ComposeColor.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp)
        )
    }
}

