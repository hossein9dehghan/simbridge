package dev.simbridge.ui.remote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.view.ConversationWindow
import dev.simbridge.ui.components.FixedText
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.CancellationException

internal enum class Tab(val title: Int, val glyph: ImageVector) {
    MESSAGES(R.string.r_messages, Glyphs.Message), CALLS(R.string.r_calls, Glyphs.Call), CONTACTS(R.string.r_contacts, RemoteGlyphs.Contacts),
    KEYPAD(R.string.r_keypad, RemoteGlyphs.Keypad), SETTINGS(R.string.r_settings, Glyphs.Gear),
}

/** A place in the app: a word and what it is about. */
internal data class Place(val name: String, val about: String = "") {
    override fun toString() = "$name/$about"

    companion object {
        const val THREAD = "thread"

        /** [about]: "thread/message". */
        const val FOUND = "found"
        const val NEW = "new"
        const val FORWARD = "forward"
        const val CALL = "call"
        const val CONTACT = "contact"

        /** A number that is no contact, or may be one. */
        const val NUMBER = "number"
        const val EDIT = "edit"
        const val ADD = "add"
        const val CHOOSE = "choose"

        /** [about]: "key/number". */
        const val ADD_TO = "addto"
        const val SETTING = "setting"

        fun of(text: String) = Place(text.substringBefore('/'), text.substringAfter('/', ""))
    }
}

/** The tab that is open, and what was opened in each. Back closes the last one, then goes to the first tab, then leaves the app. */
internal class RemotePages(tab: Tab = Tab.MESSAGES, stacks: Map<Tab, List<Place>> = emptyMap()) {
    var tab by mutableStateOf(tab)
        private set
    private val all = Tab.entries.associateWith { stacks[it].orEmpty().toMutableStateList() }

    fun stack(of: Tab = tab): List<Place> = all.getValue(of)
    val top: Place? get() = stack().lastOrNull()

    /** The same tab again goes back to its beginning. */
    fun go(to: Tab) {
        if (to == tab) all.getValue(to).clear() else tab = to
    }

    fun open(place: Place) {
        val stack = all.getValue(tab)
        val at = stack.indexOf(place)
        if (at >= 0) stack.removeRange(at + 1, stack.size) else stack.add(place)
    }

    /** From a list that stands beside it: it takes the place of what was there. */
    fun show(place: Place) {
        val stack = all.getValue(tab)
        stack.clear()
        stack.add(place)
    }

    /** What is opened for something that is done takes its place. */
    fun replace(place: Place) {
        back()
        open(place)
    }

    fun thread(id: Long) {
        tab = Tab.MESSAGES
        show(Place(Place.THREAD, id.toString()))
    }

    fun back() {
        val stack = all.getValue(tab)
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else tab = Tab.MESSAGES
    }

    val canGoBack get() = stack().isNotEmpty() || tab != Tab.MESSAGES

    companion object {
        val Saver = listSaver<RemotePages, String>(
            save = { pages -> listOf(pages.tab.name) + Tab.entries.map { tab -> pages.stack(tab).joinToString("\n") } },
            restore = { saved -> RemotePages(Tab.valueOf(saved[0]), Tab.entries.mapIndexed { i, tab -> tab to saved[i + 1].split("\n").filter { it.isNotEmpty() }.map(Place::of) }.toMap()) },
        )
    }
}

/** What was asked for from outside: a notification, a shortcut. */
internal sealed interface Wanted {
    data class Thread(val id: Long) : Wanted
    data class Open(val tab: Tab) : Wanted
    data class Write(val address: String) : Wanted
    data object New : Wanted

    /** A page of the settings, by its route. */
    data class Setting(val route: String) : Wanted
}

/** Something to be said for a moment. Each is another one. */
internal class Say(val text: Int, val retry: (() -> Unit)? = null)

/** Something that the user is asked first. */
internal sealed interface Question {
    data class Delete(val what: Deletion) : Question
    data class Block(val addresses: List<String>) : Question

    /** Nobody provides calls yet. */
    data object CallsLater : Question
    data class CodesLater(val code: String) : Question

    /** The number must be called on a phone itself. */
    data object Emergency : Question
}

private val RAIL = 600.dp
private val TWO_PANES = 840.dp
private val LIST = 360.dp

@Composable
internal fun RemoteApp(
    facts: RemoteFacts, actions: PhoneActions, photos: PhotoSource, wanted: Wanted? = null, onWanted: () -> Unit = {}, say: Say? = null, onSaid: () -> Unit = {}, asked: Question? = null, onAsked: () -> Unit = {},
    start: RemotePages = RemotePages(),
) {
    val pages = rememberSaveable(saver = RemotePages.Saver) { start }
    var question by remember { mutableStateOf<Question?>(null) }
    var forwarding by rememberSaveable { mutableStateOf("") }
    val snack = remember { SnackbarHostState() }
    val retryWord = stringResource(R.string.try_again)
    val text = say?.let { stringResource(it.text) }
    LaunchedEffect(say) {
        if (say == null || text == null) return@LaunchedEffect
        val answer = snack.showSnackbar(text, retryWord.takeIf { say.retry != null })
        if (answer == SnackbarResult.ActionPerformed) say.retry?.invoke()
        onSaid()
    }
    LaunchedEffect(wanted) {
        when (wanted) {
            null -> return@LaunchedEffect
            is Wanted.Thread -> pages.thread(wanted.id)
            is Wanted.Open -> if (pages.tab != wanted.tab) pages.go(wanted.tab)
            is Wanted.Write -> actions.openConversation(wanted.address) { pages.thread(it) }
            is Wanted.Setting -> {
                if (pages.tab != Tab.SETTINGS) pages.go(Tab.SETTINGS)
                pages.show(Place(Place.SETTING, wanted.route))
            }
            Wanted.New -> {
                if (pages.tab != Tab.MESSAGES) pages.go(Tab.MESSAGES)
                pages.show(Place(Place.NEW))
            }
        }
        onWanted()
    }
    val nav = remember(pages, actions) { Ways(pages, actions, ask = { question = it }, forward = { forwarding = it }) }

    CompositionLocalProvider(LocalPhotos provides photos) {
        BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val two = maxWidth >= TWO_PANES
            val rail = maxWidth >= RAIL
            if (facts.link.phones.isEmpty()) {
                RemoteHomeScreen(facts.link, actions)
            } else if (rail) {
                Row(Modifier.fillMaxSize()) {
                    Rail(pages, facts)
                    if (two && pages.tab != Tab.KEYPAD) TwoPanes(pages, facts, actions, nav, forwarding) else OnePane(pages, facts, actions, nav, forwarding, Modifier.weight(1f))
                }
            } else {
                // The keypad and the lists have the tabs; what was opened has the whole screen.
                Column(Modifier.fillMaxSize()) {
                    val bar = pages.top == null
                    OnePane(pages, facts, actions, nav, forwarding, Modifier.weight(1f).then(if (bar) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier))
                    if (bar) Bar(pages, facts)
                }
            }
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
        }
    }
    val now = asked ?: question
    if (now != null) QuestionDialog(now, facts, actions) { if (asked != null) onAsked() else question = null }
}

/** Where everything leads. */
private class Ways(private val pages: RemotePages, private val actions: PhoneActions, private val ask: (Question) -> Unit, private val forward: (String) -> Unit) {
    val conversation = object : ConversationWays {
        override fun back() = pages.back()
        override fun person(address: String) = pages.open(Place(Place.NUMBER, address))
        override fun add(number: String) = pages.open(Place(Place.ADD, number))
        override fun forward(text: String) {
            this@Ways.forward(text)
            pages.open(Place(Place.FORWARD))
        }

        override fun message(address: String) = write(address)
        override fun block(addresses: List<String>) = ask(Question.Block(addresses))
        override fun delete(what: Deletion) {
            ask(Question.Delete(what))
        }
    }
    val calls = object : CallWays {
        override fun details(id: Long) = pages.show(Place(Place.CALL, id.toString()))
        override fun person(address: String) = pages.open(Place(Place.NUMBER, address))
        override fun message(address: String) = write(address)
        override fun add(number: String) = pages.open(Place(Place.ADD, number))
        override fun block(addresses: List<String>) = ask(Question.Block(addresses))
        override fun delete(what: Deletion) = ask(Question.Delete(what))
        override fun keypad() = pages.go(Tab.KEYPAD)
    }
    val contacts = object : ContactWays {
        override fun open(key: String) = pages.show(Place(Place.CONTACT, key))
        override fun edit(key: String) = pages.open(Place(Place.EDIT, key))
        override fun add(number: String?) = pages.open(Place(Place.ADD, number.orEmpty()))
        override fun addTo(number: String, key: String) = if (key.isEmpty()) pages.open(Place(Place.CHOOSE, number)) else pages.replace(Place(Place.ADD_TO, "$number\t$key"))
        override fun message(address: String) = write(address)
        override fun block(addresses: List<String>) = ask(Question.Block(addresses))
    }

    fun write(address: String) = actions.openConversation(address) { pages.thread(it) }
    fun ask(question: Question) = ask.invoke(question)
}

@Composable
private fun OnePane(pages: RemotePages, facts: RemoteFacts, actions: PhoneActions, nav: Ways, forwarding: String, modifier: Modifier) {
    var pull by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(pages.canGoBack) { progress ->
        try {
            progress.collect { pull = it.progress }
            pages.back()
        } catch (e: CancellationException) {
            throw e
        } finally {
            pull = 0f
        }
    }
    val saved = rememberSaveableStateHolder()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val still = Sim.still
    val here = pages.tab to pages.top
    Box(modifier) {
        AnimatedContent(
            here,
            Modifier.graphicsLayer {
                val scale = 1f - 0.08f * pull
                scaleX = scale
                scaleY = scale
                shape = RoundedCornerShape(28.dp * pull)
                clip = pull > 0f
            },
            transitionSpec = {
                val (tab, place) = initialState
                val (newTab, newPlace) = targetState
                when {
                    still -> EnterTransition.None togetherWith ExitTransition.None
                    tab != newTab -> fadeIn(tween(160)) togetherWith fadeOut(tween(90))
                    else -> {
                        val deeper = place == null || (newPlace != null && newPlace in pages.stack(newTab) && pages.stack(newTab).lastOrNull() == newPlace && place in pages.stack(newTab))
                        val sign = (if (deeper) 1 else -1) * (if (rtl) -1 else 1)
                        (fadeIn(tween(220)) + slideInHorizontally(tween(260)) { sign * it / 12 }) togetherWith fadeOut(tween(120))
                    }
                }
            },
            label = "page",
        ) { (tab, place) ->
            CompositionLocalProvider(LocalLine provides { ConnectionLine(facts, { actions.control(dev.simbridge.remote.sync.PhoneControls.Control.AIRPLANE_MODE, 0) }) { pages.go(Tab.SETTINGS); pages.show(Place(Place.SETTING, RemoteSettings.CONNECTION)) } }) {
                saved.SaveableStateProvider("$tab $place") {
                    if (place == null) RootPage(tab, pages, facts, actions, nav, null) else PlacePage(place, pages, facts, actions, nav, forwarding, showsBack = true)
                }
            }
        }
    }
}

/** A list and what was chosen in it. */
@Composable
private fun TwoPanes(pages: RemotePages, facts: RemoteFacts, actions: PhoneActions, nav: Ways, forwarding: String) {
    BackHandler(pages.stack().size > 1 || pages.tab != Tab.MESSAGES, onBack = pages::back)
    val saved = rememberSaveableStateHolder()
    val place = pages.top
    Row(Modifier.fillMaxSize()) {
        Box(Modifier.width(LIST).fillMaxHeight()) {
            CompositionLocalProvider(LocalLine provides { ConnectionLine(facts, { actions.control(dev.simbridge.remote.sync.PhoneControls.Control.AIRPLANE_MODE, 0) }) { pages.go(Tab.SETTINGS); pages.show(Place(Place.SETTING, RemoteSettings.CONNECTION)) } }) {
                saved.SaveableStateProvider("${pages.tab}") { RootPage(pages.tab, pages, facts, actions, nav, pages.stack().firstOrNull()) }
            }
        }
        VerticalDivider(color = Sim.colors.stroke)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (place == null) Box(Modifier.fillMaxSize(), Alignment.Center) { Glyph(pages.tab.glyph, color = Sim.colors.textTertiary) }
            else saved.SaveableStateProvider("${pages.tab} $place") { PlacePage(place, pages, facts, actions, nav, forwarding, showsBack = pages.stack().size > 1) }
        }
    }
}

@Composable
private fun RootPage(tab: Tab, pages: RemotePages, facts: RemoteFacts, actions: PhoneActions, nav: Ways, beside: Place?) {
    val about = beside?.about
    when (tab) {
        Tab.MESSAGES -> MessagesScreen(
            facts, actions, about?.substringBefore('/')?.toLongOrNull(), { thread, message -> pages.show(if (message == null) Place(Place.THREAD, "$thread") else Place(Place.FOUND, "$thread/$message")) },
            { pages.open(Place(Place.NEW)) }, { nav.ask(Question.Delete(it)) }, { nav.ask(Question.Block(it)) },
        )
        Tab.CALLS -> CallsScreen(facts, actions, nav.calls, about?.toLongOrNull())
        Tab.CONTACTS -> ContactsScreen(facts, actions, nav.contacts, about)
        Tab.KEYPAD -> KeypadScreen(facts, actions, onAdd = { pages.open(Place(Place.ADD, it)) }, onMessage = nav::write)
        Tab.SETTINGS -> SettingsScreen(facts, actions, about) { pages.show(Place(Place.SETTING, it)) }
    }
}

@Composable
private fun PlacePage(place: Place, pages: RemotePages, facts: RemoteFacts, actions: PhoneActions, nav: Ways, forwarding: String, showsBack: Boolean) {
    val back: (() -> Unit)? = if (showsBack) pages::back else null
    when (place.name) {
        Place.THREAD, Place.FOUND -> ThreadPage(place.about.substringBefore('/').toLongOrNull() ?: 0, place.about.substringAfter('/', "").toLongOrNull(), facts, actions, nav, showsBack)
        Place.NEW -> NewMessageScreen(facts, false, pages::back) { nav.write(it) }
        Place.FORWARD -> NewMessageScreen(facts, true, pages::back) { address -> actions.openConversation(address, forwarding) { pages.thread(it) } }
        Place.CALL -> CallDetailScreen(place.about.toLongOrNull() ?: 0, facts, actions, nav.calls, back)
        Place.CONTACT -> facts.directory.contact(place.about).let { if (it == null) RemotePage("", back) {} else ContactScreen(it, it.numbers.firstOrNull()?.number.orEmpty(), facts, actions, nav.contacts, back) }
        Place.NUMBER -> ContactScreen(facts.directory.of(place.about), place.about, facts, actions, nav.contacts, back)
        Place.EDIT -> facts.directory.contact(place.about).let { if (it == null) RemotePage("", pages::back) {} else ContactEditorScreen(it, null, facts, actions, pages::back) }
        Place.ADD -> ContactEditorScreen(null, place.about.ifEmpty { null }, facts, actions, pages::back)
        Place.CHOOSE -> ContactsScreen(facts, actions, nav.contacts, choosing = place.about, onBack = pages::back)
        Place.ADD_TO -> ContactEditorScreen(facts.directory.contact(place.about.substringAfter('\t')), place.about.substringBefore('\t'), facts, actions, pages::back)
        Place.SETTING -> RemoteSettings.entries.firstOrNull { it.route == place.about }?.let { it.page(SettingsScope(facts, actions, { route -> pages.open(Place(Place.SETTING, route)) }, pages::thread, back)) }
        else -> Unit
    }
}

@Composable
private fun ThreadPage(id: Long, message: Long?, facts: RemoteFacts, actions: PhoneActions, nav: Ways, showsBack: Boolean) {
    val scope = rememberCoroutineScope()
    val window = remember(id, message, facts.loaded, facts.link.state.phone) { actions.window(scope, id, message) }
    val state = window?.state?.collectAsState()?.value ?: ConversationWindow.State()
    DisposableEffect(id) {
        actions.reading(id)
        onDispose { actions.reading(null) }
    }
    // It was deleted.
    var had by remember(id) { mutableStateOf(false) }
    LaunchedEffect(state.messages.isEmpty(), state.loaded) {
        if (state.messages.isNotEmpty()) had = true else if (had && state.loaded) nav.conversation.back()
    }
    ConversationScreen(facts, state, actions, nav.conversation, showsBack, message, onOlder = { window?.older() })
}

// ------------------------------------------------------------ tabs

private fun badge(tab: Tab, facts: RemoteFacts): Int = when (tab) {
    Tab.MESSAGES -> facts.unread
    Tab.CALLS -> facts.missed
    else -> 0
}

@Composable
private fun TabIcon(tab: Tab, facts: RemoteFacts, selected: Boolean) {
    val count = badge(tab, facts)
    val words = when (tab) {
        Tab.CALLS -> pluralStringResource(R.plurals.r_missed_calls, count, count)
        else -> unreadWords(count)
    }
    FixedText(1.15f) {
        BadgedBox({
            if (count > 0) Badge(Modifier.semantics { contentDescription = words }, containerColor = if (selected) Sim.colors.onInk else Sim.colors.ink) { SmallNumber(if (count > 99) "99+" else numeral(count), if (selected) Sim.colors.ink else Sim.colors.onInk) }
        }) { Icon(tab.glyph, null) }
    }
}

@Composable
private fun TabLabel(tab: Tab) = FixedText(1.1f) { Text(stringResource(tab.title), maxLines = 1, overflow = TextOverflow.Ellipsis) }

@Composable
private fun Bar(pages: RemotePages, facts: RemoteFacts) = NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
    Tab.entries.forEach { tab ->
        NavigationBarItem(
            pages.tab == tab, { pages.go(tab) }, { TabIcon(tab, facts, pages.tab == tab) }, label = { TabLabel(tab) },
            colors = NavigationBarItemDefaults.colors(
                indicatorColor = Sim.colors.ink, selectedIconColor = Sim.colors.onInk, selectedTextColor = Sim.colors.text, unselectedIconColor = Sim.colors.textSecondary, unselectedTextColor = Sim.colors.textSecondary,
            ),
        )
    }
}

@Composable
private fun Rail(pages: RemotePages, facts: RemoteFacts) = NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
    Tab.entries.forEach { tab ->
        NavigationRailItem(
            pages.tab == tab, { pages.go(tab) }, { TabIcon(tab, facts, pages.tab == tab) }, label = { TabLabel(tab) },
            colors = NavigationRailItemDefaults.colors(
                indicatorColor = Sim.colors.ink, selectedIconColor = Sim.colors.onInk, selectedTextColor = Sim.colors.text, unselectedIconColor = Sim.colors.textSecondary, unselectedTextColor = Sim.colors.textSecondary,
            ),
        )
    }
}
