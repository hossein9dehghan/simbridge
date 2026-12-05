package dev.simbridge.ui.screens

import android.icu.text.DateFormat
import android.icu.util.ULocale
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.simbridge.R
import dev.simbridge.ui.model.Asleep
import dev.simbridge.ui.model.Sound
import dev.simbridge.ui.soundText
import java.util.Date

/** In the calendar of the language: Persian dates in Persian. */
@Composable
internal fun dateText(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val calendar = ULocale.Builder().setLocale(ULocale.forLocale(locale)).apply { if (locale.language == "fa") setUnicodeLocaleKeyword("ca", "persian") }
    return DateFormat.getDateInstance(DateFormat.MEDIUM, calendar.build()).format(Date(ms))
}

/** The time of day, as this phone is set: 24 hours or 12. */
@Composable
internal fun timeText(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val skeleton = if (android.text.format.DateFormat.is24HourFormat(LocalContext.current)) "Hm" else "hm"
    return DateFormat.getInstanceForSkeleton(skeleton, locale).format(Date(ms))
}

@Composable
internal fun soundWord(sound: Sound): String = stringResource(
    when (sound) {
        Sound.Off -> R.string.sound_off
        Sound.Starting -> R.string.sound_starting
        Sound.Ready -> R.string.sound_ready
        Sound.Stopping -> R.string.sound_stopping
        Sound.NotThere -> R.string.sound_not_there
        is Sound.Problem -> R.string.sound_problem
    },
)

@Composable
internal fun soundSentence(sound: Sound): String = stringResource(soundText(sound))

/** Samsung's settings differ from Android's. */
internal val samsung: Boolean get() = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

@Composable
internal fun asleepWord(asleep: Asleep): String = stringResource(
    when (asleep) {
        Asleep.RUNS -> R.string.perm_granted
        Asleep.NOT_ASKED -> R.string.perm_missing
        Asleep.ASKED -> R.string.sleep_asked
        Asleep.RESTRICTED -> R.string.sleep_restricted
    },
)

/** The button that helps. */
internal fun fixWord(sound: Sound): Int = when ((sound as? Sound.Problem)?.reason) {
    Sound.Reason.NO_WIFI -> R.string.open_wifi
    Sound.Reason.WIRELESS_DEBUGGING_OFF, Sound.Reason.SWITCHED_OFF, Sound.Reason.OTHER_WIFI, Sound.Reason.NOT_HERE -> R.string.open_developer_options
    Sound.Reason.DEVELOPER_OFF -> R.string.see_how
    Sound.Reason.NOT_PAIRED -> R.string.sound_pair_again
    else -> R.string.try_again
}
