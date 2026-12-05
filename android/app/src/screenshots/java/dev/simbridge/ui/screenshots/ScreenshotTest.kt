package dev.simbridge.ui.screenshots

import android.app.Application
import androidx.compose.runtime.Composable
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import dev.simbridge.ui.theme.SimTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Not a comparison: draws every screen for a person to look at. `-Pscreenshots`, into `build/screenshots`. A name ends in the
 * language, the mode, and `xl` for font scale 2.0; `long` is the whole page instead of one screen.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class ScreenshotTest {
    private val folder = File(System.getProperty("simbridge.screenshots")!!)
    private val only = System.getProperty("simbridge.only").orEmpty()

    @Test
    fun main() {
        for ((name, screen) in Samples.main + RemoteSamples.main) {
            for (language in listOf("en", "fa")) for (dark in listOf(false, true)) shoot(name, language, dark, false, 1f, screen)
            for (language in listOf("en", "fa")) shoot(name, language, language == "fa", true, 1f, screen)
        }
    }

    @Test
    fun largeText() {
        for ((name, screen) in Samples.main + RemoteSamples.main) for (language in listOf("en", "fa")) shoot(name, language, language == "fa", true, 2f, screen)
    }

    @Test
    fun states() {
        for ((name, screen) in Samples.states) for (language in listOf("en", "fa")) shoot(name, language, language == "fa" && name.hashCode() % 2 == 0, name.endsWith("-long"), 1f, screen)
        // The second phone's in both modes, for its contact sheets (docs/design/review/second-phone).
        for ((name, screen) in RemoteSamples.states) for (language in listOf("en", "fa")) for (dark in listOf(false, true)) shoot(name, language, dark, name.endsWith("-long"), 1f, screen)
    }

    /** A tablet, and a phone on its side. */
    @Test
    fun wide() {
        for ((name, screen) in RemoteSamples.wide) for (language in listOf("en", "fa")) shoot(name, language, language == "fa", false, 1f, screen, 1000, 700)
        for (language in listOf("en", "fa")) shoot("r-side-keypad", language, language == "en", false, 1f, RemoteSamples.wide.getValue("r-wide-keypad"), 891, 411)
    }

    private fun shoot(name: String, language: String, dark: Boolean, long: Boolean, scale: Float, screen: @Composable () -> Unit, width: Int = 411, tall: Int = 891) {
        val file = listOfNotNull(name, language, if (dark) "dark" else "light", "xl".takeIf { scale > 1f }, "long".takeIf { long && !name.endsWith("-long") }).joinToString("-")
        if (only.isNotEmpty() && only.split(',').none { it in file }) return
        val height = if (!long) tall else if (scale > 1f) 3600 else 2300
        val locale = if (language == "fa") "fa-rIR-ldrtl" else "en-rUS-ldltr"
        RuntimeEnvironment.setQualifiers("$locale-w${width}dp-h${height}dp-${if (dark) "night" else "notnight"}-hdpi")
        RuntimeEnvironment.setFontScale(scale)
        captureRoboImage(File(folder, "$file.png")) { SimTheme(dark = dark, moreContrast = false, still = true, content = screen) }
    }
}
