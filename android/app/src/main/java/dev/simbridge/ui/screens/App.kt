package dev.simbridge.ui.screens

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.ui.Route
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.isFirstStart
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.CancellationException

/** The pages that were opened, the first is always Home. Back closes the last one; on Home it leaves the app. */
internal class Pages(initial: List<String> = listOf(Route.HOME)) {
    val stack = initial.toMutableStateList()
    val top: String get() = stack.last()

    /** A page is never in the stack twice: going to one that is open closes what is above it. */
    fun open(route: String) {
        val at = stack.indexOf(route)
        if (at >= 0) stack.removeRange(at + 1, stack.size) else stack.add(route)
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    companion object {
        val Saver = listSaver<Pages, String>(save = { it.stack.toList() }, restore = { Pages(it) })
    }
}

@Composable
internal fun App(facts: Facts, actions: Actions, asked: String?, onAsked: () -> Unit, welcomed: Boolean, onWelcomed: () -> Unit) {
    val pages = rememberSaveable(saver = Pages.Saver) { Pages() }
    var seen by rememberSaveable { mutableStateOf(welcomed) }
    LaunchedEffect(asked) {
        if (asked != null) {
            pages.open(asked)
            onAsked()
        }
    }
    val welcome = !seen && asked == null && pages.top == Route.HOME && isFirstStart(facts)
    var pull by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(pages.stack.size > 1) { progress ->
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
    Box(Modifier.fillMaxSize().background(Sim.colors.background)) {
        AnimatedContent(
            // Nothing yet: whether this is the first start is known when the list of iPhones has been read.
            if (welcome) WELCOME else if (!seen && asked == null && facts.phones is Facts.Phones.Loading && pages.top == Route.HOME) NOTHING else pages.top,
            Modifier.graphicsLayer {
                val scale = 1f - 0.08f * pull
                scaleX = scale
                scaleY = scale
                shape = RoundedCornerShape(28.dp * pull)
                clip = pull > 0f
            },
            transitionSpec = {
                if (still || initialState == NOTHING) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val deeper = targetState != Route.HOME && initialState in listOf(Route.HOME, WELCOME) || targetState.startsWith(Route.LICENCE) || targetState in LEAVES
                    val sign = (if (deeper) 1 else -1) * (if (rtl) -1 else 1)
                    (fadeIn(tween(220)) + slideInHorizontally(tween(260)) { sign * it / 12 }) togetherWith fadeOut(tween(120))
                }
            },
            label = "page",
        ) { route ->
            saved.SaveableStateProvider(route) {
                val back = pages::back
                when {
                    route == NOTHING -> Box(Modifier.fillMaxSize())
                    route == WELCOME -> WelcomeScreen {
                        seen = true
                        onWelcomed()
                        pages.open(Route.SETUP)
                    }
                    route == Route.SETUP -> SetupScreen(facts, actions, pages::open, back)
                    route == Route.PERMISSIONS -> PermissionsScreen(facts, actions, pages::open, back)
                    route == Route.IPHONES -> IphonesScreen(facts, actions, pages::open, back)
                    route == Route.SOUND -> SoundScreen(facts, actions, pages::open, back)
                    route == Route.GUIDE -> GuideScreen(facts, actions, pages::open, back)
                    route == Route.SHARING -> SharingScreen(facts, actions, pages::open, back)
                    route == Route.CHECKUP -> CheckupScreen(facts, actions, pages::open, back)
                    route == Route.SLEEP -> SleepScreen(facts, actions, back)
                    route == Route.HISTORY -> HistoryScreen(facts.history, actions, back)
                    route == Route.RENEW -> GuideScreen(facts, actions, pages::open, back, renew = true)
                    route == Route.FILES -> FilesScreen(facts, actions, back)
                    route == Route.MIRROR -> MirrorScreen(facts, actions, back)
                    route == Route.CONTROLS -> ControlsScreen(facts, actions, back)
                    route == Route.ROWS -> RowsScreen(facts, actions, back)
                    route == Route.RULES -> RulesScreen(facts, actions, back)
                    route == Route.PRIVACY -> PrivacyScreen(facts, actions, back)
                    route == Route.SOUND_TEST -> SoundTestScreen(facts, actions, back)
                    route == Route.REPORT -> ReportScreen(facts.report, facts.reportAllowed, actions, back)
                    route == Route.ABOUT -> AboutScreen(actions, pages::open, back)
                    route.startsWith(Route.LICENCE) -> LicenceScreen(route.removePrefix(Route.LICENCE), back)
                    else -> HomeScreen(facts, actions, pages::open)
                }
            }
        }
    }
}

private const val WELCOME = "welcome"
private const val NOTHING = "nothing"

/** Pages that lead nowhere further, whoever opened them. */
private val LEAVES = listOf(Route.GUIDE, Route.RENEW, Route.SLEEP, Route.HISTORY, Route.FILES, Route.MIRROR, Route.RULES, Route.CONTROLS, Route.ROWS, Route.PRIVACY, Route.SOUND_TEST, Route.REPORT)
