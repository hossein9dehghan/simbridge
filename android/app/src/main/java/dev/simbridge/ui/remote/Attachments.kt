package dev.simbridge.ui.remote

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.simbridge.R
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.theme.Sim

/** Pictures as pictures, everything else as a file that can be saved. Nothing is opened by itself. */
@Composable
internal fun Attachments(m: Message, mms: MmsContent, facts: RemoteFacts, actions: PhoneActions, out: Boolean, enabled: Boolean) {
    var looking by remember { mutableStateOf<MmsAttachment?>(null) }
    Column(Modifier.padding(start = if (out) 48.dp else 0.dp, end = if (out) 0.dp else 48.dp, bottom = 2.dp), Arrangement.spacedBy(4.dp), if (out) Alignment.End else Alignment.Start) {
        mms.attachments.forEach { part ->
            if (part.isPicture) PictureTile(mms, part, facts, enabled) { looking = part }
            else FileTile(part, facts.fetches[mms.key(part)], enabled) { actions.save(mms, part) }
        }
    }
    looking?.let { part -> PictureDialog(mms, part, facts, { actions.save(mms, part) }) { looking = null } }
}

@Composable
private fun PictureTile(mms: MmsContent, part: MmsAttachment, facts: RemoteFacts, enabled: Boolean, onClick: () -> Unit) {
    val photos = LocalPhotos.current
    // A new connection may bring what was missing.
    var thumbnail by remember(mms.key(part)) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(mms.key(part), facts.link.state.activeSession) { if (thumbnail == null) thumbnail = photos.thumbnail(mms, part) }
    val label = stringResource(R.string.r_picture)
    Box(
        Modifier.widthIn(max = 240.dp).clip(MaterialTheme.shapes.large).background(Sim.colors.surfaceMuted)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).semantics { contentDescription = label },
        Alignment.Center,
    ) {
        val picture = thumbnail
        if (picture != null) Image(picture, null, Modifier.widthIn(min = 120.dp, max = 240.dp).heightIn(max = 300.dp).fillMaxWidth(), contentScale = ContentScale.FillWidth)
        else Box(Modifier.size(160.dp, 120.dp), Alignment.Center) { Glyph(RemoteGlyphs.Picture, Modifier.size(36.dp), Sim.colors.textTertiary) }
    }
}

@Composable
private fun FileTile(part: MmsAttachment, fetch: MmsMedia.Fetch?, enabled: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val title = part.name.ifEmpty { stringResource(if (part.isMovie) R.string.r_mms_movie else if (part.isSound) R.string.r_mms_sound else R.string.r_mms_file) }
    Row(
        Modifier.widthIn(max = 320.dp).clip(MaterialTheme.shapes.large).background(Sim.colors.surfaceMuted)
            .then(if (enabled) Modifier.clickable(onClickLabel = stringResource(R.string.r_save), role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (fetch is MmsMedia.Fetch.Loading && !Sim.still) CircularProgressIndicator(Modifier.size(24.dp), Sim.colors.textSecondary, 2.dp)
        else Glyph(if (part.isSound) Glyphs.Sound else RemoteGlyphs.Download, Modifier.size(24.dp), Sim.colors.text)
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f, fill = false)) {
            Text(title, color = Sim.colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(fetch?.let { fetchText(it) } ?: Formatter.formatShortFileSize(context, part.size), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun fetchText(fetch: MmsMedia.Fetch): String = when (fetch) {
    is MmsMedia.Fetch.Loading -> fetch.percent?.let { stringResource(R.string.r_loading_percent, it) } ?: stringResource(R.string.loading)
    MmsMedia.Fetch.NeedsWifi -> stringResource(R.string.r_needs_wifi)
    MmsMedia.Fetch.Gone -> stringResource(R.string.r_file_gone)
    MmsMedia.Fetch.TooLarge -> stringResource(R.string.r_file_too_large)
    MmsMedia.Fetch.Failed -> stringResource(R.string.r_file_failed)
}

/** The whole picture, on black; two fingers make it larger. */
@Composable
private fun PictureDialog(mms: MmsContent, part: MmsAttachment, facts: RemoteFacts, onSave: () -> Unit, onDismiss: () -> Unit) = Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
    val photos = LocalPhotos.current
    val small by produceState<ImageBitmap?>(null) { value = photos.thumbnail(mms, part) }
    val whole by produceState<ImageBitmap?>(null) { value = photos.picture(mms, part) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val label = stringResource(R.string.r_picture)
        (whole ?: small)?.let {
            Image(
                it, label, Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentScale = ContentScale.Fit,
            )
        }
        Row(Modifier.fillMaxWidth().safeDrawingPadding().padding(4.dp), Arrangement.SpaceBetween) {
            IconButton(onDismiss, Modifier.size(48.dp)) { Icon(Glyphs.Close, stringResource(R.string.r_close), tint = Color.White) }
            IconButton(onSave, Modifier.size(48.dp)) { Icon(RemoteGlyphs.Download, stringResource(R.string.r_save), tint = Color.White) }
        }
        if (whole == null) facts.fetches[mms.key(part)]?.let {
            Text(fetchText(it), Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(24.dp), Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
