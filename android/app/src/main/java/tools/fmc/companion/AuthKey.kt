package tools.fmc.companion

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tools.fmc.companion.wire.UploadError
import tools.fmc.companion.wire.WireError

private const val GUIDE = "https://gadgetbridge.org/basics/pairing/nothing-cmf-server/"

private sealed interface KeyState {
    data object None : KeyState
    data object Reading : KeyState
    class Ready(val key: String) : KeyState
    class Failed(val message: String) : KeyState
}

/**
 * The authkey of the user's own watch, to enter in Gadgetbridge (issue #26). It is only shown after the watch has taken
 * it just now: the saved one is stale once Nothing X binds again. Without a good one it asks before it binds, since
 * that takes the watch from Nothing X. The key is never logged, and leaves the app only by Copy.
 */
@Composable
fun AuthKeyScreen(store: SecureStore, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // not saveable: a key must not end up in the saved state on disk
    var state by remember { mutableStateOf<KeyState>(KeyState.None) }
    var asking by remember { mutableStateOf(false) }

    fun read(bind: Boolean) = scope.launch {
        state = KeyState.Reading
        state = try {
            KeyState.Ready(readAuthKey(context, store, bind))
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            if (!bind && (e is UploadError.AuthFailed || e is WireError.Timeout)) {
                asking = true
                KeyState.None
            } else KeyState.Failed(e.message.toString())
        }
    }
    val start = withBluetooth { read(bind = false) }

    if (asking) PairDialog(R.string.auth_key_pair_title, R.string.auth_key_pair_text, { asking = false }) { asking = false; read(bind = true) }
    Column {
        Bar(stringResource(R.string.auth_key_title), back)
        LazyColumn {
            item { Hero(hero(state)) }
            when (val s = state) {
                KeyState.None -> item { Buttons { PrimaryButton(stringResource(R.string.auth_key_get), onClick = start) } }
                KeyState.Reading -> {}
                is KeyState.Failed -> item { Buttons { PrimaryButton(stringResource(R.string.try_again), onClick = start) } }
                is KeyState.Ready -> {
                    item { KeyCard(s.key) }
                    item { Steps() }
                }
            }
        }
    }
}

/** Asks before a bind. The buttons are in the text's colour: the accent is too light to read on a white dialog. */
@Composable
fun PairDialog(title: Int, text: Int, dismiss: () -> Unit, pair: () -> Unit) {
    val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(text)) },
        confirmButton = { TextButton(pair, colors = colors) { Text(stringResource(R.string.auth_key_pair)) } },
        dismissButton = { TextButton(dismiss, colors = colors) { Text(stringResource(R.string.cancel)) } },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

/** The watch with how it stands on its screen, as on the firmware page. Its screen is black in both themes: bright colours. */
@Composable
private fun hero(state: KeyState) = when (state) {
    KeyState.None -> HeroContent(Panel.Symbol(Icons.Default.Lock, MaterialTheme.colorScheme.primary),
        stringResource(R.string.auth_key_none), stringResource(R.string.auth_key_none_detail))
    KeyState.Reading -> HeroContent(Panel.Spinner, stringResource(R.string.auth_key_reading), stringResource(R.string.auth_key_reading_detail))
    is KeyState.Ready -> HeroContent(Panel.Symbol(Icons.Default.Check, Color(0xFF34D399)),
        stringResource(R.string.auth_key_ready), stringResource(R.string.auth_key_ready_detail))
    is KeyState.Failed -> HeroContent(Panel.Symbol(Icons.Default.Close, Color(0xFFF87171)), stringResource(R.string.auth_key_failed), state.message)
}

@Composable
private fun Buttons(content: @Composable () -> Unit) =
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }

@Composable
private fun KeyCard(key: String) {
    val context = LocalContext.current
    var shown by remember(key) { mutableStateOf(false) }
    var copied by remember(key) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(2000); copied = false } }
    // hidden again once the app is in the background
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { shown = false }
    Section(footer = stringResource(R.string.auth_key_private)) {
        // two lines of four groups: it can be typed on another phone, and dots and digits take the same room
        Text((if (shown) key else "•".repeat(key.length)).chunked(4).chunked(4).joinToString("\n") { it.joinToString("  ") },
            Modifier.fillMaxWidth().padding(vertical = 10.dp), textAlign = TextAlign.Center,
            fontFamily = FontFamily.Monospace, fontSize = 20.sp, lineHeight = 34.sp)
    }
    Buttons {
        PrimaryButton(stringResource(if (copied) R.string.auth_key_copied else R.string.auth_key_copy)) { copyKey(context, key); copied = true }
        SecondaryButton(stringResource(if (shown) R.string.auth_key_hide else R.string.auth_key_show)) { shown = !shown }
    }
}

/** What to do with it, as Gadgetbridge's own guide has it. */
@Composable
private fun Steps() {
    val context = LocalContext.current
    Section(stringResource(R.string.auth_key_next), footer = stringResource(R.string.auth_key_changes)) {
        listOf(
            R.string.auth_key_step_close to R.string.auth_key_step_close_detail,
            R.string.auth_key_step_forget to R.string.auth_key_step_forget_detail,
            R.string.auth_key_step_find to R.string.auth_key_step_find_detail,
            R.string.auth_key_step_paste to R.string.auth_key_step_paste_detail,
        ).forEachIndexed { i, (title, detail) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Badge(30.dp, filled = false) { Text("${i + 1}", fontWeight = FontWeight.SemiBold) }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(title))
                    Text(stringResource(detail), style = MaterialTheme.typography.bodyMedium, color = Fmc.secondary)
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().clickable { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GUIDE))) },
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.auth_key_guide), Modifier.weight(1f))
            Icon(painterResource(R.drawable.ic_open_in_new), null, tint = Fmc.secondary)
        }
    }
}

/** Marked as a secret: Android 13 and later hide it in the preview of what was copied. */
private fun copyKey(context: Context, key: String) {
    val clip = ClipData.newPlainText("key", key)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
