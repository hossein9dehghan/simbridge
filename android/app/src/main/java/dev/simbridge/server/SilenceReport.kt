package dev.simbridge.server

/**
 * What the shell server knows about keeping this phone silent in calls ([dev.simbridge.shell.SilenceFinder]), as SILENCE_STATE_OK carries it: words and small numbers. [confirmed]: people have
 * listened to this model. [inCall]: a call's sound runs, so a test is possible. No Android classes.
 */
internal data class SilenceReport(
    val confirmed: Boolean = false,
    val ways: Map<TestStep, Known> = emptyMap(),
    val mic: Mic = Mic.UNKNOWN,
    val inCall: Boolean = false,
    val test: TestState = TestState.NONE,
    val step: TestStep? = null,
    val leftMs: Long = 0,
    val results: Map<TestStep, TestResult> = emptyMap(),
) {
    /** The first is the call as it is, the last one the phone's microphone; those between are the ways. */
    enum class TestStep { PLAIN, HEADSET, MUTE, MIC }

    /** The last ones are what was wrong with it, by the names of [dev.simbridge.shell.Fault]. */
    enum class Known { NOT_TRIED, NOT_THERE, WORKS, HEARD_SILENT, REFUSED, NO_SOUND, NO_VOICE, FOUGHT, OUTPUT, DIED, AUDIBLE }

    /** As [dev.simbridge.shell.MicNote]. */
    enum class Mic { UNKNOWN, REACHES, STOPS, NOT_SEEN, HARMFUL }

    enum class TestState { NONE, RUNNING, DONE, STOPPED, CALL_ENDED }

    enum class TestOutcome { WORKS, REFUSED, NO_SOUND, NO_VOICE, FOUGHT, UNCLEAR }

    /** The loudest of the other party and of the iPhone, in dB below full scale, and the longest time of nothing but zeros. */
    data class TestResult(val outcome: TestOutcome, val heardDb: Int, val saidDb: Int, val zerosMs: Int)

    /** Something silences this phone in calls. */
    val isKnown get() = confirmed || ways.values.any { it == Known.WORKS || it == Known.HEARD_SILENT }

    /** Nothing that was tried does, and nothing is left to try. */
    val isHopeless get() = !confirmed && ways.isNotEmpty() && ways.values.none { it == Known.WORKS || it == Known.HEARD_SILENT || it == Known.NOT_TRIED }

    fun encode(): ByteArray = Fields.encode(
        buildMap {
            put("confirmed", if (confirmed) "1" else "0")
            for ((way, known) in ways) put("way_${way.name.lowercase()}", known.name)
            put("mic", mic.name)
            put("in_call", if (inCall) "1" else "0")
            put("test", test.name)
            step?.let { put("step", it.name) }
            put("left_ms", leftMs.toString())
            for ((s, r) in results) put("result_${s.name.lowercase()}", "${r.outcome.name} ${r.heardDb} ${r.saidDb} ${r.zerosMs}")
        },
    )

    companion object {
        /** What a newer server says in words that are not known here counts as not said. */
        fun decode(payload: ByteArray): SilenceReport = of(Fields.decode(payload))

        private fun of(f: Map<String, String>) = SilenceReport(
            confirmed = f["confirmed"] == "1",
            ways = TestStep.entries.mapNotNull { s -> named<Known>(f["way_${s.name.lowercase()}"])?.let { s to it } }.toMap(),
            mic = named<Mic>(f["mic"]) ?: Mic.UNKNOWN,
            inCall = f["in_call"] == "1",
            test = named<TestState>(f["test"]) ?: TestState.NONE,
            step = named<TestStep>(f["step"]),
            leftMs = (f["left_ms"]?.toLongOrNull() ?: 0).coerceIn(0, 600_000),
            results = TestStep.entries.mapNotNull { s -> result(f["result_${s.name.lowercase()}"])?.let { s to it } }.toMap(),
        )

        private fun result(text: String?): TestResult? {
            val p = text?.split(' ')?.takeIf { it.size == 4 } ?: return null
            return TestResult(named<TestOutcome>(p[0]) ?: return null, db(p[1]) ?: return null, db(p[2]) ?: return null, p[3].toIntOrNull()?.coerceIn(0, 600_000) ?: return null)
        }

        private fun db(text: String) = text.toIntOrNull()?.coerceIn(-120, 0)

        private inline fun <reified T : Enum<T>> named(name: String?): T? = enumValues<T>().firstOrNull { it.name == name }
    }
}

/** What the app may ask of the server about it. */
internal enum class SilenceWish(val code: Int) {
    START_TEST(1), STOP_TEST(2), FORGET(3),

    /** What the user heard of this phone in a step: the step, and 1 = it was silent. */
    LISTENED(4),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** In the shell process. */
internal interface SilenceControl {
    fun report(): SilenceReport

    /** Throws when it is not possible now. */
    fun wish(wish: SilenceWish, step: SilenceReport.TestStep?, silent: Boolean)
}
