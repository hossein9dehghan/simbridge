package dev.simbridge.ui.remote

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.text.Initials
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.theme.Sim

internal val LocalPhotos = staticCompositionLocalOf<PhotoSource> { PhotoSource.None }

/** A line under the bar of a screen: the connection, where it needs words. */
internal val LocalLine = staticCompositionLocalOf<@Composable () -> Unit> { {} }

/** Wide screens keep a readable column. */
internal val COLUMN = 720.dp

// ------------------------------------------------------------ pages

/** A page under another one, or (without [onBack]) beside the tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemotePage(
    title: @Composable () -> Unit,
    onBack: (() -> Unit)?,
    actions: @Composable () -> Unit = {},
    bottom: @Composable () -> Unit = {},
    float: @Composable () -> Unit = {},
    ground: Color = MaterialTheme.colorScheme.background,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = title, navigationIcon = { if (onBack != null) BackIcon(onBack) }, actions = { actions() }, colors = bar(ground))
                LocalLine.current()
            }
        },
        bottomBar = bottom, floatingActionButton = float, containerColor = ground, content = content,
    )
}

@Composable
internal fun RemotePage(
    title: String, onBack: (() -> Unit)?, actions: @Composable () -> Unit = {}, bottom: @Composable () -> Unit = {}, float: @Composable () -> Unit = {},
    ground: Color = MaterialTheme.colorScheme.background, content: @Composable (PaddingValues) -> Unit,
) = RemotePage({ BarTitle(title) }, onBack, actions, bottom, float, ground, content)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun bar(ground: Color) = TopAppBarDefaults.topAppBarColors(
    containerColor = ground, scrolledContainerColor = ground, titleContentColor = Sim.colors.text, actionIconContentColor = Sim.colors.text, navigationIconContentColor = Sim.colors.text,
)

@Composable
internal fun BarTitle(text: String) = Text(text, Modifier.semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
internal fun BackIcon(onBack: () -> Unit, close: Boolean = false) =
    IconButton(onBack, Modifier.size(48.dp)) { Icon(if (close) Glyphs.Close else Glyphs.Back, stringResource(if (close) R.string.r_close else R.string.back)) }

@Composable
internal fun BarButton(glyph: ImageVector, label: String, enabled: Boolean = true, color: Color = Color.Unspecified, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(48.dp), enabled) { if (color == Color.Unspecified) Icon(glyph, label) else Icon(glyph, label, tint = color) }

/** What has no place in the bar. */
@Composable
internal fun MoreMenu(label: String = stringResource(R.string.r_more), items: List<MenuItem>) {
    var open by remember { mutableStateOf(false) }
    if (items.isEmpty()) return
    Box {
        IconButton({ open = true }, Modifier.size(48.dp)) { Icon(RemoteGlyphs.More, label) }
        Menu(open, { open = false }, items)
    }
}

internal data class MenuItem(val text: String, val glyph: ImageVector? = null, val danger: Boolean = false, val enabled: Boolean = true, val onClick: () -> Unit)

@Composable
internal fun Menu(open: Boolean, onDismiss: () -> Unit, items: List<MenuItem>) = DropdownMenu(open, onDismiss, containerColor = Sim.colors.surface) {
    items.forEach { item ->
        DropdownMenuItem(
            { Text(item.text, color = if (item.danger) Sim.colors.danger else Color.Unspecified, style = MaterialTheme.typography.bodyLarge) },
            { onDismiss(); item.onClick() }, enabled = item.enabled,
            leadingIcon = item.glyph?.let { { Icon(it, null, Modifier.size(22.dp), if (item.danger) Sim.colors.danger else Sim.colors.textSecondary) } },
        )
    }
}

/** The bar while the user searches. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchBar(query: String, onQuery: (String) -> Unit, onClose: () -> Unit, focus: Boolean = true, trailing: @Composable () -> Unit = {}) {
    val requester = remember { FocusRequester() }
    if (focus) LaunchedEffect(Unit) { requester.requestFocus() }
    TopAppBar(
        title = { PlainField(query, onQuery, stringResource(R.string.r_search), Modifier.fillMaxWidth().focusRequester(requester), ImeAction.Search) },
        navigationIcon = { BackIcon(onClose) },
        actions = {
            if (query.isNotEmpty()) BarButton(Glyphs.Close, stringResource(R.string.r_clear)) { onQuery("") }
            trailing()
        },
        colors = bar(MaterialTheme.colorScheme.background),
    )
}

/** A field without a frame: the bar is its frame. */
@Composable
internal fun PlainField(value: String, onValue: (String) -> Unit, hint: String, modifier: Modifier = Modifier, ime: ImeAction = ImeAction.Default, onDone: () -> Unit = {}) = TextField(
    value, onValue, modifier.semantics { contentDescription = hint }, placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }, singleLine = true,
    // What is typed runs in its own direction: a Persian reply in an English page ends on its left.
    textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content), keyboardOptions = KeyboardOptions(imeAction = ime), keyboardActions = KeyboardActions(onAny = { onDone() }),
    colors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        focusedTextColor = Sim.colors.text, unfocusedTextColor = Sim.colors.text, focusedPlaceholderColor = Sim.colors.textTertiary, unfocusedPlaceholderColor = Sim.colors.textTertiary,
        cursorColor = Sim.colors.text,
    ),
)

/** Something that needs words at the top of a page, with the way to it. Nothing while all is well. */
@Composable
internal fun ConnectionLine(facts: RemoteFacts, onAirplaneOff: () -> Unit = {}, onClick: () -> Unit) {
    // Why nothing comes, and the way out.
    if (facts.connected && facts.controls.items[dev.simbridge.remote.sync.PhoneControls.Control.AIRPLANE_MODE]?.value == 1) return AirplaneLine(facts, onAirplaneOff)
    val headline = RemoteTexts.headline(facts.link)
    if (!facts.away || headline == R.string.remote_connected) return
    val bad = headline != R.string.remote_searching || RemoteTexts.detail(facts.link) != R.string.remote_searching_text
    Row(
        Modifier.fillMaxWidth().background(Sim.colors.surfaceMuted).clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(if (bad) Glyphs.Warning else Glyphs.Refresh, Modifier.size(20.dp), if (bad) Sim.colors.warning else Sim.colors.textSecondary)
        Spacer(Modifier.size(12.dp))
        Text(stringResource(headline), Modifier.weight(1f), Sim.colors.text, style = MaterialTheme.typography.bodyMedium)
        Glyph(Glyphs.Chevron, Modifier.size(18.dp), Sim.colors.textTertiary)
    }
}

// ------------------------------------------------------------ people

/** A picture, letters (a person, a sender such as "MyBank"), or a silhouette. Decoration: the name stands beside it. */
@Composable
internal fun Avatar(contact: Contact?, name: String, size: Dp = 48.dp, group: Boolean = false) {
    val photos = LocalPhotos.current
    val key = contact?.key?.takeIf { contact.hasPhoto }
    var photo by remember(key) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(key) { if (key != null) photo = photos.contact(key) }
    val letters = if (group) "" else contact?.let { Initials.of(it.name) } ?: if (name.any(Char::isLetter)) Initials.of(name) else ""
    Box(Modifier.size(size).clip(CircleShape).background(if (Sim.colors.dark) Color(0xFF5C5C5C) else Color(0xFF6E6E6E)).clearAndSetSemantics {}, Alignment.Center) {
        photo.let { picture ->
            when {
                picture != null -> Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                letters.isEmpty() -> Icon(if (group) RemoteGlyphs.People else RemoteGlyphs.PersonFilled, null, Modifier.size(size * 0.54f), Color.White)
                // As large as the circle allows, whatever the size of the text is.
                else -> Text(letters, color = Color.White, fontSize = with(LocalDensity.current) { (size * 0.38f).toSp() }, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun Avatar(directory: Directory, address: String, size: Dp = 48.dp) = Avatar(directory.of(address), address, size)

@Composable
internal fun Avatar(directory: Directory, c: Conversation, size: Dp = 48.dp) =
    if (c.members.isEmpty()) Avatar(directory, c.address, size) else Avatar(null, "", size, group = true)

/** 1 or 2 in a little card. Nothing where there is only one SIM. */
@Composable
internal fun SimBadge(slot: Int?, color: Color = Sim.colors.textSecondary) {
    if (slot == null) return
    val label = stringResource(R.string.r_sim_number, slot)
    Box(
        Modifier.border(1.dp, color, RoundedCornerShape(4.dp)).heightIn(min = 17.dp).widthIn(min = 15.dp).padding(horizontal = 4.dp).semantics { contentDescription = label },
        Alignment.Center,
    ) {
        SmallNumber(String.format(appLocale, "%d", slot), color)
    }
}

/** Digits in a little frame: centered in it, and Persian ones larger, because they are drawn smaller. */
@Composable
internal fun SmallNumber(text: String, color: Color) {
    val persian = appLocale.language == "fa"
    Text(
        text, Modifier.clearAndSetSemantics {}, color, fontSize = if (persian) 15.sp else 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, textAlign = TextAlign.Center,
        style = MaterialTheme.typography.labelSmall.copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both), platformStyle = PlatformTextStyle(includeFontPadding = false)),
        overflow = TextOverflow.Visible,
    )
}

/** Phone numbers are read and typed from the left in every language. */
@Composable
internal fun LeftToRight(content: @Composable () -> Unit) = CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

// ------------------------------------------------------------ lists

/** Nothing is here, and why. */
@Composable
internal fun EmptyState(glyph: ImageVector, title: String, text: String, modifier: Modifier = Modifier, button: String? = null, onClick: () -> Unit = {}) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Glyph(glyph, Modifier.size(48.dp), Sim.colors.textTertiary)
        Text(title, Modifier.padding(top = 16.dp).semantics { heading() }, Sim.colors.text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleLarge)
        Text(text, Modifier.padding(top = 8.dp).widthIn(max = 420.dp), Sim.colors.textSecondary, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        if (button != null) FilledTonalButton(onClick, Modifier.padding(top = 20.dp).heightIn(min = 48.dp)) { Text(button) }
    }
}

/** A heading between rows. */
@Composable
internal fun RowHeading(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp).semantics { heading() }, Sim.colors.textSecondary,
    style = MaterialTheme.typography.titleSmall,
)

/** A row that does one thing. */
@Composable
internal fun ActionRow(text: String, glyph: ImageVector, modifier: Modifier = Modifier, detail: String? = null, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) Sim.colors.danger else Sim.colors.text
    Row(modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(glyph, Modifier.size(24.dp), if (danger) color else Sim.colors.textSecondary)
        Spacer(Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(text, color = color, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** A hint that can be put away, or has a way to go. */
@Composable
internal fun NoteCard(title: String, text: String, button: String? = null, onClick: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(16.dp).clip(MaterialTheme.shapes.large).background(if (Sim.colors.dark) Sim.colors.surface else Sim.colors.background).padding(16.dp)) {
        Text(title, color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        Text(text, Modifier.padding(top = 4.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        if (button != null) FilledTonalButton(onClick, Modifier.padding(top = 12.dp).heightIn(min = 48.dp)) { Text(button) }
    }
}

/** One of several things that a person's page offers. */
@Composable
internal fun BigAction(glyph: ImageVector, text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(MaterialTheme.shapes.large).background(if (Sim.colors.dark) Sim.colors.surface else Sim.colors.background).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 72.dp).padding(vertical = 12.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Glyph(glyph, Modifier.size(24.dp), Sim.colors.text)
        Text(text, Modifier.padding(top = 4.dp), Sim.colors.text, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
    }
}

/** Big text: what stands side by side goes one below the other. */
@Composable
internal fun SideBySide(modifier: Modifier = Modifier, vararg buttons: @Composable (Modifier) -> Unit) {
    if (largeText) Column(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { buttons.forEach { it(Modifier.fillMaxWidth()) } }
    else Row(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { buttons.forEach { it(Modifier.weight(1f)) } }
}

/** What the user wrote or got goes its own way, whatever the language of the app is. */
internal val natural = TextStyle(textDirection = TextDirection.Content)
