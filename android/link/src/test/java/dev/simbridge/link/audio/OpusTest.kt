package dev.simbridge.link.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** SplitMix64 with Swift's way of choosing from a range, as in the iPhone's OpusTests. */
internal class Dice(private var state: ULong) {
    fun next(): ULong {
        state += 0x9e3779b97f4a7c15u
        var z = state
        z = (z xor (z shr 30)) * 0xbf58476d1ce4e5b9u
        z = (z xor (z shr 27)) * 0x94d049bb133111ebu
        return z xor (z shr 31)
    }

    fun int(range: IntRange): Int {
        val bound = (range.last - range.first + 1).toULong()
        while (true) {
            val r = next()
            val high = Math.multiplyHigh(r.toLong(), bound.toLong()).toULong() + (if (r.toLong() < 0) bound else 0u)
            val low = r * bound
            if (low >= bound || low >= (0uL - bound) % bound) return range.first + high.toInt()
        }
    }

    fun bytes(n: Int) = ByteArray(n) { next().toByte() }
}

internal object Voice {
    fun pcm(samples: ShortArray): ByteArray = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach(::putShort) }.array()

    fun samples(pcm: ByteArray) = ShortArray(pcm.size / 2).also { ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }

    /** Something like speech: a gliding voice with two resonances, syllables, pauses and breath. */
    fun frames(count: Int): List<ByteArray> {
        val dice = Dice(7u)
        var phase = 0.0
        var low = 0.0
        return List(count) { frame ->
            pcm(ShortArray(320) { i ->
                val t = (frame * 320 + i) / 16_000.0
                val syllable = maxOf(0.0, sin(2 * PI * 2.3 * t)) * (if ((t * 0.8).toInt() % 4 == 3) 0 else 1)
                phase += 2 * PI * (120 + 25 * sin(2 * PI * 0.7 * t)) / 16_000
                var value = 0.0
                for (h in 1..24) {
                    val f = h * 120.0
                    fun hump(centre: Double, width: Double) = exp(-((f - centre) / width) * ((f - centre) / width))
                    value += sin(h * phase) * (hump(550 + 150 * sin(3 * t), 220.0) + 0.6 * hump(1500 + 300 * sin(5 * t), 260.0))
                }
                low = 0.7 * low + 0.3 * (dice.int(-1000..1000) / 1000.0)
                (5000 * value * syllable + 250 * low).coerceIn(-32_000.0, 32_000.0).toInt().toShort()
            })
        }
    }

    fun rms(pcm: ByteArray): Double = sqrt(samples(pcm).sumOf { it.toDouble() * it } / (pcm.size / 2))

    /** Signal to error in dB over [range] of the frames, [delay] samples apart. */
    fun quality(original: List<ByteArray>, heard: List<ByteArray>, range: IntRange, delay: Int = DELAY): Double {
        val a = original.flatMap { samples(it).toList() }
        val b = heard.flatMap { samples(it).toList() }
        var signal = 0.0
        var error = 0.0
        for (i in range.first * 320 until minOf((range.last + 1) * 320, b.size - delay)) {
            signal += a[i].toDouble() * a[i]
            error += (a[i].toDouble() - b[i + delay]) * (a[i].toDouble() - b[i + delay])
        }
        return 10 * log10(maxOf(signal, 1.0) / maxOf(error, 1.0))
    }

    /** 6.5 ms. */
    const val DELAY = 104
}

/** libopus and its JNI layer, the same C sources as in the app, built for this computer (`:link:opusHost`). */
class OpusTest {
    private val voice = Voice.frames(250)
    private val silence = ByteArray(640)

    private fun packets(frames: List<ByteArray>) = OpusEncoder().let { e -> frames.map { e.encode(it)!! } }

    @Test
    fun `is there, and offered`() {
        assertTrue(OpusNative.available)
        assertEquals(listOf(0, 1), AudioCodec.all.map { it.id })
        assertEquals(1..1275, OpusCodec.frameBytes)
    }

    @Test
    fun `16 kHz mono, 20 ms, about 24 kbit per second`() {
        val packets = packets(voice)
        val mean = packets.sumOf { it.size } / packets.size.toDouble()
        println("OPUS bytes: mean=$mean min=${packets.minOf { it.size }} max=${packets.maxOf { it.size }}")
        assertTrue(mean in 40.0..64.0 && packets.maxOf { it.size } <= 130)
        for (p in packets) {
            assertEquals("SILK wideband, 20 ms", 9, (p[0].toInt() and 0xff) shr 3)
            assertEquals("mono, one frame", 0, p[0].toInt() and 7)
        }
        assertNull(OpusEncoder().encode(ByteArray(639)))
        assertNull(OpusEncoder().encode(ByteArray(641)))
        assertNull(OpusEncoder().encode(ByteArray(0)))
    }

    @Test
    fun `sounds like the original`() {
        val d = OpusDecoder()
        val q = Voice.quality(voice, packets(voice).map { d.decode(it)!! }, 20..239)
        println("OPUS quality: $q dB")
        assertTrue("$q", q > 9)
    }

    /** The input and the two digests are those of the iPhone's `sameBytesEverywhere`: both sides make the same bytes. */
    @Test
    fun `the same bytes as on the iPhone`() {
        val dice = Dice(1u)
        var level = 0
        val input = List(100) { frame ->
            Voice.pcm(ShortArray(320) { i ->
                level += dice.int(-900..900) - level / 8
                val square = if ((frame * 320 + i) / 64 % 2 == 0) 3000 else -3000
                (level + if (frame % 20 < 12) square else 0).coerceIn(-32_768, 32_767).toShort()
            })
        }
        val packets = packets(input)
        val d = OpusDecoder()
        val heard = packets.mapIndexed { n, p -> if (n % 9 == 8) d.conceal() else d.decode(p)!! }
        fun digest(parts: List<ByteArray>) = MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest().take(8).joinToString("") { "%02x".format(it) }
        assertEquals("c7b5c4a18e7e4eb0", digest(packets.map { byteArrayOf(it.size.toByte()) + it }))
        assertEquals("7dec386b2be61f5c", digest(heard))
    }

    @Test
    fun `missing frames are concealed, fade, and the voice comes back`() {
        val d = OpusDecoder()
        assertArrayEquals("nothing was said yet", silence, d.conceal())
        assertNull(d.fade())
        val packets = packets(voice)
        val start = (60 until 200).maxBy { Voice.rms(voice[it]) }
        packets.take(start).forEach { d.decode(it) }
        val made = List(14) { Voice.rms(d.conceal()) }
        println("OPUS concealed: before=${Voice.rms(voice[start]).toInt()} then ${made.map { it.toInt() }}")
        assertTrue(made[0] > Voice.rms(voice[start]) * 0.3 && made[4] < made[0])
        assertTrue("no click at its end", made[OpusDecoder.LONGEST - 1] < 0.05 * made[0])
        assertTrue(made.drop(OpusDecoder.LONGEST).all { it == 0.0 })
        assertNull(d.fade())
        val after = packets.subList(start, start + 20).map { d.decode(it)!! }
        assertTrue(Voice.rms(after[10]) > 0.3 * Voice.rms(voice[start + 10]))
        assertNotNull(d.fade())
    }

    @Test
    fun `a reset encoder is a new one`() {
        val e = OpusEncoder()
        voice.take(30).forEach { e.encode(it) }
        assertTrue(!e.encode(voice[40])!!.contentEquals(OpusEncoder().encode(voice[40])!!))
        e.reset()
        assertArrayEquals(OpusEncoder().encode(voice[40]), e.encode(voice[40]))
    }

    @Test
    fun `what is not 20 ms is refused and changes nothing`() {
        val d = OpusDecoder()
        val packets = packets(voice.take(60))
        val heard = packets.take(30).map { d.decode(it)!! }
        assertEquals(30, heard.size)
        val good = packets[0]
        fun toc(config: Int, code: Int) = byteArrayOf((config shl 3 or code).toByte())
        val rest = good.copyOfRange(1, good.size)
        for (bad in listOf(ByteArray(0), ByteArray(1276), toc(8, 0) + rest, toc(10, 0) + rest, toc(11, 0) + rest, toc(9, 1) + rest, toc(9, 3), toc(9, 3) + byteArrayOf(0))) {
            assertNull("${bad.size}", d.decode(bad))
        }
        val clean = OpusDecoder().also { c -> packets.take(30).forEach { c.decode(it) } }
        for (p in packets.drop(30)) assertArrayEquals(clean.decode(p), d.decode(p))
        // Two frames of 10 ms are 20 ms; stereo and other bandwidths become 16 kHz mono; an empty frame is DTX.
        for (fine in listOf(toc(8, 1) + rest.copyOf(rest.size and 1.inv()), toc(9, 4) + rest, toc(31, 0) + rest, toc(9, 0))) assertNotNull(d.decode(fine))
    }

    /** Wrong arguments of every kind: refused by a number, without a Java exception and without a crash. */
    @Test
    fun `the JNI layer refuses what does not fit`() {
        val encoder = ByteBuffer.allocateDirect(OpusNative.encoderBytes())
        val decoder = ByteBuffer.allocateDirect(OpusNative.decoderBytes())
        val packet = ByteArray(1275)
        val good = packets(voice.take(1))[0]
        assertTrue("never made", OpusNative.encode(encoder, silence, packet) < 0 && OpusNative.decode(decoder, good, ByteArray(640)) < 0)
        assertEquals(0, OpusNative.encoderReset(encoder))
        assertEquals(0, OpusNative.decoderReset(decoder))
        val unaligned = ByteBuffer.allocateDirect(OpusNative.encoderBytes() + 1).apply { position(1) }.slice()
        for (bad in listOf(null, ByteBuffer.allocate(100_000), ByteBuffer.allocateDirect(0), ByteBuffer.allocateDirect(15), unaligned,
            ByteBuffer.allocateDirect(minOf(OpusNative.encoderBytes(), OpusNative.decoderBytes()) - 1))) {
            assertTrue(OpusNative.encoderReset(bad) < 0 && OpusNative.decoderReset(bad) < 0)
            assertTrue(OpusNative.encode(bad, silence, packet) < 0 && OpusNative.decode(bad, good, ByteArray(640)) < 0)
        }
        for (pcm in listOf(null, ByteArray(0), ByteArray(639), ByteArray(641))) {
            assertTrue(OpusNative.encode(encoder, pcm, packet) < 0 && OpusNative.decode(decoder, good, pcm) < 0)
        }
        for (out in listOf(null, ByteArray(0), ByteArray(1274), ByteArray(1276))) assertTrue(OpusNative.encode(encoder, silence, out) < 0)
        for (p in listOf(ByteArray(0), ByteArray(1276), ByteArray(100_000))) assertTrue(OpusNative.decode(decoder, p, ByteArray(640)) < 0)
        val untouched = ByteArray(640) { 7 }
        OpusNative.decode(decoder, ByteArray(1276), untouched)
        assertTrue("10 ms", OpusNative.decode(decoder, byteArrayOf(0x40) + good, untouched) < 0)
        assertTrue(untouched.all { it == 7.toByte() })
        assertTrue("the other kind of state", OpusNative.encode(decoder, silence, packet) < 0 && OpusNative.decode(encoder, good, ByteArray(640)) < 0)
        assertEquals(320, OpusNative.decode(decoder, good, ByteArray(640)))
        assertTrue(OpusNative.encode(encoder, silence, packet) > 0)
    }

    /** Whatever arrives: 20 ms or a refusal, and a good stream is heard afterwards. `-PopusFuzz=n` for another number. */
    @Test
    fun `hostile packets`() {
        val rounds = System.getProperty("simbridge.opusFuzz")?.toInt() ?: 100_000
        val dice = Dice(rounds.toULong())
        val good = packets(voice)
        val d = OpusDecoder()
        var decoded = 0
        var refused = 0
        for (round in 0 until rounds) {
            fun real() = good[dice.int(good.indices)].copyOf()
            val packet = when (round % 6) {
                0 -> dice.bytes(dice.int(0..80))
                1 -> dice.bytes(dice.int(0..1400))
                2 -> real().also { p -> repeat(dice.int(1..8)) { dice.int(p.indices).let { i -> p[i] = (p[i].toInt() xor (1 shl dice.int(0..7))).toByte() } } }
                3 -> real().let { it.copyOf(dice.int(1..it.size)) }
                4 -> byteArrayOf((round / 6).toByte()) + dice.bytes(dice.int(0..300))
                else -> byteArrayOf((round / 6 shl 2 or 3).toByte()) + dice.bytes(dice.int(1..200))
            }
            val pcm = d.decode(packet)
            if (pcm == null) refused++ else decoded++
            if (pcm != null) assertEquals(640, pcm.size)
            if (round % 11 == 0) assertEquals(640, d.conceal().size)
        }
        println("OPUS fuzz: rounds=$rounds decoded=$decoded refused=$refused")
        assertTrue(decoded > rounds / 10 && refused > rounds / 10)
        val q = Voice.quality(voice, good.map { d.decode(it)!! }, 60..239)
        assertTrue("$q", q > 9)
    }

    @Test
    fun `any sound`() {
        val e = OpusEncoder()
        val d = OpusDecoder()
        val dice = Dice(9u)
        repeat(600) { round ->
            val frame = Voice.pcm(ShortArray(320) { i ->
                when (round / 20 % 6) {
                    0 -> 0
                    1 -> Short.MAX_VALUE
                    2 -> if (i % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE
                    3 -> dice.int(-32_768..32_767).toShort()
                    4 -> if (i == 0) Short.MIN_VALUE else 0
                    else -> dice.int(-1..1).toShort()
                }
            })
            assertNotNull(d.decode(e.encode(frame)!!))
        }
    }

    /** Two threads on one state would be memory corruption: the wrapper must keep them apart. */
    @Test
    fun `two threads at once`() {
        val e = OpusEncoder()
        val d = OpusDecoder()
        val good = packets(voice)
        val done = java.util.concurrent.atomic.AtomicInteger()
        List(4) { n ->
            thread {
                repeat(1_000) { i ->
                    if (n % 2 == 0) e.encode(voice[i % 250])!! else d.decode(good[i % 250])!!
                    if (i % 50 == 0) if (n == 0) e.reset() else if (n == 1) d.conceal()
                }
                done.incrementAndGet()
            }
        }.forEach { it.join() }
        assertEquals(4, done.get())
    }

    /** The smallest stack of a thread that might use it, and the time. */
    @Test
    fun `stack and time`() {
        var text = ""
        Thread(null, {
            val e = OpusEncoder()
            val d = OpusDecoder()
            fun us(action: () -> Unit) = System.nanoTime().let { t -> action(); (System.nanoTime() - t) / 1_000 / voice.size }
            lateinit var p: List<ByteArray>
            val encode = us { p = voice.map { e.encode(it)!! } }
            val decode = us { p.forEach { d.decode(it) } }
            text = "encode $encode us, decode $decode us per frame"
        }, "small", 256 * 1024).apply { start(); join() }
        println("OPUS cost: $text")
        assertTrue(text.isNotEmpty())
    }

    /**
     * With `-PopusExchange=<directory>`: writes packets of this side there, and reads the iPhone's when they are there
     * (`swift.opus`: `length (2, LE) || packet`…; `swift.pcm`: what was said; `swift.heard`: what Swift decoded).
     */
    @Test
    fun `packets of the iPhone's package`() {
        val directory = File(System.getProperty("simbridge.opusExchange").also { assumeTrue("no exchange", it != null) }!!)
        val packets = packets(voice)
        val d = OpusDecoder()
        val file = ByteArrayOutputStream()
        for (p in packets) file.write(byteArrayOf(p.size.toByte(), (p.size shr 8).toByte()) + p)
        File(directory, "kotlin.opus").writeBytes(file.toByteArray())
        File(directory, "kotlin.pcm").writeBytes(voice.reduce(ByteArray::plus))
        File(directory, "kotlin.heard").writeBytes(packets.map { d.decode(it)!! }.reduce(ByteArray::plus))
        val swift = File(directory, "swift.opus")
        assumeTrue("nothing from Swift yet", swift.exists())
        val bytes = ByteBuffer.wrap(swift.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val theirs = ArrayList<ByteArray>()
        while (bytes.hasRemaining()) theirs += ByteArray(bytes.getShort().toInt()).also { bytes.get(it) }
        fun frames(name: String) = File(directory, name).readBytes().let { b -> List(b.size / 640) { b.copyOfRange(it * 640, (it + 1) * 640) } }
        val d2 = OpusDecoder()
        val heard = theirs.map { d2.decode(it)!! }
        assertEquals(250, heard.size)
        assertArrayEquals("decoded as Swift decodes", frames("swift.heard").reduce(ByteArray::plus), heard.reduce(ByteArray::plus))
        val e = OpusEncoder()
        frames("swift.pcm").forEachIndexed { i, f -> assertArrayEquals("encoded as Swift encodes", theirs[i], e.encode(f)) }
        println("OPUS exchange: ${theirs.size} packets of Swift, quality ${Voice.quality(frames("swift.pcm"), heard, 20..239)} dB")
    }
}
