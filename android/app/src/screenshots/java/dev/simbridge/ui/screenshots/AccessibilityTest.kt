package dev.simbridge.ui.screenshots

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.simbridge.ui.theme.SimTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What TalkBack and a finger need, on every screen: names, sizes, headings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-ldltr-w411dp-h9000dp-notnight-hdpi")
class AccessibilityTest {
    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @Test
    fun `at normal size`() = check(1f)

    @Test
    fun `at twice the size`() = check(2f)

    private fun check(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val screens = Samples.main + Samples.states + RemoteSamples.main + RemoteSamples.states
        var name by mutableStateOf(screens.keys.first())
        rule.setContent { SimTheme(dark = false, moreContrast = false, still = true) { key(name) { screens.getValue(name)() } } }
        val problems = ArrayList<String>()
        var buttons = 0
        for (screen in screens.keys) {
            name = screen
            rule.waitForIdle()
            val density = rule.density.density
            for (node in rule.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
                buttons++
                val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
                val label = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() ?: text
                val what = "$screen: ${label ?: node.config}"
                if (label.isNullOrBlank()) problems += "$what has no name"
                // What is drawn, not only the touch area that Compose widens by itself.
                val size = node.size
                if (size.width / density < 47.5f || size.height / density < 47.5f) problems += "$what is ${size.width / density} x ${size.height / density} dp"
            }
            val headings = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).fetchSemanticsNodes()
            if (headings.isEmpty() && screen != "pair-done") problems += "$screen has no heading"
        }
        println("accessibility at $scale: ${screens.size} screens, $buttons buttons")
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
