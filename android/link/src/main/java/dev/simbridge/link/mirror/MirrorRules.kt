package dev.simbridge.link.mirror

import dev.simbridge.protocol.v1.MirroredNotification

/** A notification of some app, as Android gives it to a listener. Never log one. */
internal class Seen(
    val key: String,
    val app: String,
    val appName: String,
    val title: String,
    val text: String,
    val postedMs: Long,
    val category: String = "",
    val secret: Boolean = false,
    val ongoing: Boolean = false,
    val foregroundService: Boolean = false,
    val groupSummary: Boolean = false,
    /** Of this user, not of a work profile. */
    val mine: Boolean = true,
    /** Android says so, or has already taken the content away. */
    val sensitive: Boolean = false,
)

/** What the user chose on this phone. */
internal interface MirrorChoice {
    val on: Boolean

    /** Package names. */
    val apps: Set<String>

    /** Of them, those whose one-time codes may be shown. */
    val codes: Set<String>
}

/** Which notifications go to an iPhone, and what of them (`notifications.md`). No Android types. */
internal object MirrorRules {
    const val MAX_SHOWN = 50
    private const val MAX_NAME = 60
    private const val MAX_TITLE = 120
    private const val MAX_TEXT = 1_000
    private val NEVER = setOf("call", "transport", "service", "sys", "progress", "navigation")

    /** Null: not for an iPhone. */
    fun show(seen: Seen, choice: MirrorChoice, ownPackage: String, key: (String) -> String, appId: (String) -> String): MirroredNotification? {
        if (!choice.on || seen.app !in choice.apps || seen.app == ownPackage || seen.app == "android" || !seen.mine) return null
        if (seen.secret || seen.ongoing || seen.foregroundService || seen.groupSummary || seen.category in NEVER) return null
        val title = clean(seen.title, MAX_TITLE)
        val text = clean(seen.text, MAX_TEXT)
        if (title.isEmpty() && text.isEmpty() && !seen.sensitive) return null
        val hidden = seen.sensitive || (seen.app !in choice.codes && OneTimeCode.looksLike("$title\n$text"))
        val b = MirroredNotification.newBuilder().setKey(key(seen.key)).setAppId(appId(seen.app)).setAppName(clean(seen.appName, MAX_NAME)).setPostedMs(maxOf(0, seen.postedMs)).setHidden(hidden)
        if (!hidden) b.setTitle(title).setText(text)
        return b.build()
    }

    private fun clean(text: String, most: Int): String {
        val plain = text.filterNot { it.isISOControl() && it != '\n' }.trim()
        val cut = plain.take(most)
        return if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
    }
}

/**
 * Whether a text may hold a one-time code: a word that such messages use and a number of 4 to 8 digits. Wrong now and then in both directions;
 * a wrong "yes" hides a text, and the user can allow codes for that app.
 */
internal object OneTimeCode {
    private val NUMBER = Regex("""(?<![\p{Nd}\p{L}])(?:[A-Z]{1,3}-)?\p{Nd}(?:[ -]?\p{Nd}){3,7}(?!\p{Nd})""")
    private val WORDS = listOf(
        "code", "otp", "one-time", "one time", "verif", "passcode", "password", "pin", "2fa", "two-factor", "log in", "login", "sign in", "sign-in", "security", "authenticat", "confirm",
        "کد", "رمز", "تایید", "تأیید", "پویا", "ورود", "گذرواژه", "تحقق", "كود", "كلمة المرور",
        "código", "codigo", "clave", "contraseña", "vérification", "passe", "bestätig", "passwort", "tan", "codice", "kod", "doğrulama", "şifre", "parola", "код", "пароль", "подтвержд",
        "验证码", "驗證碼", "认证", "動態", "認証", "確認", "コード", "인증", "비밀번호", "ओटीपी", "कोड", "sandi", "kode", "mã",
    )

    fun looksLike(text: String): Boolean {
        if (!NUMBER.containsMatchIn(text)) return false
        val lower = text.lowercase()
        return WORDS.any { if (it.length <= 4 && it.all { c -> c in 'a'..'z' }) Regex("\\b$it").containsMatchIn(lower) else it in lower }
    }
}
