package dev.simbridge.ui.remote

import android.content.Context
import android.icu.text.DateFormat
import android.icu.util.ULocale
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.simbridge.R
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.text.Bidi
import dev.simbridge.remote.view.When
import dev.simbridge.ui.screens.timeText
import java.util.Date
import java.util.Locale

/** Words that screens and notifications share. */
internal object RemoteWords {
    /** A number keeps its order in right-to-left text, in the digits of the language. */
    fun number(number: String, locale: Locale): String = Bidi.ltr(if (locale.language == "fa") Bidi.persianDigits(number) else number)

    fun name(context: Context, directory: Directory, address: String): String = name(directory, address, context.resources.configuration.locales[0], context.getString(R.string.r_unknown))

    fun name(directory: Directory, address: String, locale: Locale, unknown: String): String = when {
        address.isEmpty() -> unknown
        else -> directory.of(address)?.name ?: if (address.any(Char::isLetter)) address else number(address, locale)
    }

    fun mms(kind: MmsKind): Int = when (kind) {
        MmsKind.PICTURES -> R.string.r_mms_picture
        MmsKind.MOVIE -> R.string.r_mms_movie
        MmsKind.SOUND -> R.string.r_mms_sound
        MmsKind.FILE -> R.string.r_mms_file
        MmsKind.NOT_DOWNLOADED -> R.string.r_mms_not_downloaded
        MmsKind.EMPTY -> R.string.r_mms_message
    }

    fun call(kind: CallKind): Int = when (kind) {
        CallKind.INCOMING -> R.string.r_call_incoming
        CallKind.OUTGOING -> R.string.r_call_outgoing
        CallKind.MISSED -> R.string.r_call_missed
        CallKind.REJECTED -> R.string.r_call_rejected
        CallKind.BLOCKED -> R.string.r_call_blocked
        CallKind.UNKNOWN -> R.string.r_call_unknown
    }

    /** Null: nothing has to be said. */
    fun deletion(outcome: RowSync.Outcome): Int? = when (outcome) {
        RowSync.Outcome.Done -> null
        is RowSync.Outcome.Kept -> R.string.r_delete_kept
        RowSync.Outcome.Pending -> R.string.r_delete_pending
        RowSync.Outcome.NotConnected -> R.string.r_delete_not_connected
        RowSync.Outcome.NotAllowed -> R.string.r_delete_not_allowed
        RowSync.Outcome.Changed -> R.string.r_delete_changed
        RowSync.Outcome.Busy -> R.string.r_delete_busy
        RowSync.Outcome.Failed -> R.string.r_delete_failed
    }

    fun schedule(problem: ScheduledTexts.Problem): Int = when (problem) {
        ScheduledTexts.Problem.NOT_CONNECTED -> R.string.r_later_not_connected
        ScheduledTexts.Problem.TOO_MANY -> R.string.r_later_too_many
        ScheduledTexts.Problem.INVALID -> R.string.r_later_invalid
        ScheduledTexts.Problem.NOT_ALLOWED -> R.string.r_later_not_allowed
        ScheduledTexts.Problem.NEEDS_UPDATE -> R.string.r_needs_update
        ScheduledTexts.Problem.GONE -> R.string.r_later_gone
        ScheduledTexts.Problem.TOO_LATE -> R.string.r_later_too_late
    }
}

internal val appLocale: Locale
    @Composable get() = LocalConfiguration.current.locales[0]

/** The name of a contact, or the number. */
@Composable
internal fun nameText(directory: Directory, address: String): String = RemoteWords.name(directory, address, appLocale, stringResource(R.string.r_unknown))

@Composable
internal fun numberText(number: String): String = RemoteWords.number(number, appLocale)

@Composable
internal fun titleText(directory: Directory, c: Conversation): String =
    if (c.members.isEmpty()) nameText(directory, c.address) else c.members.map { directory.of(it)?.name?.substringBefore(' ') ?: nameText(directory, it) }.joinToString(stringResource(R.string.r_list_separator))

/** In the calendar of the language: Persian dates in Persian. */
private fun format(skeleton: String, locale: Locale, ms: Long): String {
    val calendar = ULocale.Builder().setLocale(ULocale.forLocale(locale)).apply { if (locale.language == "fa") setUnicodeLocaleKeyword("ca", "persian") }.build()
    return DateFormat.getInstanceForSkeleton(skeleton, calendar).format(Date(ms))
}

/** Time today, then "Yesterday", the weekday, the date. */
@Composable
internal fun listDate(ms: Long, now: Long): String = when (When.of(ms, now)) {
    When.TODAY -> timeText(ms)
    When.YESTERDAY -> stringResource(R.string.yesterday)
    When.WEEK -> format("EEEE", appLocale, ms)
    When.OLDER -> format("dMMM", appLocale, ms)
}

@Composable
internal fun dayText(ms: Long, now: Long): String = when (When.of(ms, now)) {
    When.TODAY -> stringResource(R.string.today)
    When.YESTERDAY -> stringResource(R.string.yesterday)
    else -> format("EEEEdMMMM", appLocale, ms)
}

/** Also of days to come. */
@Composable
internal fun fullDay(ms: Long): String = format("EEEEdMMMM", appLocale, ms)

@Composable
internal fun dayAndTime(ms: Long, now: Long): String = stringResource(R.string.r_day_time, dayText(ms, now), timeText(ms))

/** Of what is still to come. */
@Composable
internal fun laterText(ms: Long, now: Long): String {
    val day = when (When.of(now, ms)) {
        When.TODAY -> stringResource(R.string.today)
        When.YESTERDAY -> stringResource(R.string.r_tomorrow)
        else -> fullDay(ms)
    }
    return stringResource(R.string.r_day_time, day, timeText(ms))
}

@Composable
internal fun durationText(seconds: Int): String = when {
    seconds < 60 -> pluralStringResource(R.plurals.r_seconds, seconds, seconds)
    seconds < 3600 -> pluralStringResource(R.plurals.r_minutes, seconds / 60, seconds / 60)
    else -> stringResource(R.string.r_hours_minutes, seconds / 3600, seconds % 3600 / 60)
}

@Composable
internal fun labelText(n: ContactNumber): String = labelText(n.kind.ifEmpty { n.label })

/** A contact's kinds as Android names them; what the user of that phone typed stays. */
@Composable
internal fun labelText(label: String): String = when (label.lowercase()) {
    "", "mobile" -> stringResource(R.string.r_label_mobile)
    "home" -> stringResource(R.string.r_label_home)
    "work" -> stringResource(R.string.r_label_work)
    "main" -> stringResource(R.string.r_label_main)
    "other" -> stringResource(R.string.r_label_other)
    else -> label
}
