package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.DownmixConfig
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The binaural downmix (#1013): folds a surround source into two channels for headphones by
 * passing each speaker through the head-related impulse responses measured from its direction,
 * one for each ear, and summing them. It takes the place of [ChannelMixer] in [AudioPipeline]
 * when `AudioConfig.binauralDownmix` is on, the device takes two channels, and the output does not
 * spatialise the sound itself.
 *
 * The responses are those of [HrirTable], a dummy head of the SADIE II database, carried as the
 * database has them at 44.1 and 48 kHz. Any other rate takes the 48 kHz responses resampled once,
 * when the stage is made, by a windowed sinc. The low-frequency channel goes to both ears at
 * -3 dB with no filter when [DownmixConfig.includeLfe] is on, and is dropped otherwise, as the
 * plain downmix does. [DownmixConfig.normalize] does not apply: the responses carry the level of
 * the measured head.
 *
 * Direct convolution with the last responses' length of input kept across
 * buffers, so it adds no latency and the frame count is unchanged. [reset] drops that history, as
 * a seek must. Owned by the audio feeder, like the rest of the pipeline.
 */
internal class BinauralStage private constructor(
    private val channels: Int,
    /** For each source channel, its left response then its right, reversed, or null for none. */
    private val filters: Array<FloatArray?>,
    val taps: Int,
    /** For each source channel, a gain sent to both ears with no filter, or 0. */
    private val direct: FloatArray,
    /** The source channel of the centre, which the dialogue level scales, or -1. */
    private val center: Int,
    sampleRate: Int,
) {
    /** The last [taps] - 1 frames of each channel, then room for the buffer being mixed. */
    private var extended = Array(channels) { FloatArray(taps - 1) }

    /** Whether the sound has a centre that the dialogue level moves. */
    val hasCenter: Boolean get() = center >= 0

    private var dialogue = 1f
    private var dialogueFrom = 1f
    private var dialogueTarget = 1f
    private var dialogueRampLeft = 0
    private val dialogueRampFrames = (sampleRate / 100).coerceAtLeast(1)
    private var started = false

    /** Raises or lowers the centre by [db] decibels (#442), ramped over ten milliseconds once audio has passed. */
    fun setDialogueLevel(db: Float) {
        if (center < 0) return
        val next = if (db == 0f) 1f else 10f.pow(db / 20f)
        if (next == dialogueTarget) return
        dialogueTarget = next
        if (!started) {
            dialogue = next
            dialogueRampLeft = 0
        } else {
            dialogueFrom = dialogue
            dialogueRampLeft = dialogueRampFrames
        }
    }

    /** Mixes [frames] interleaved frames of [input] into [output] as interleaved stereo. */
    fun mix(input: FloatArray, output: FloatArray, frames: Int) {
        if (frames <= 0) return
        started = true
        val history = taps - 1
        val length = history + frames
        for (channel in 0 until channels) {
            var buffer = extended[channel]
            if (buffer.size < length) buffer = buffer.copyOf(length).also { extended[channel] = it }
            var at = channel
            for (frame in 0 until frames) {
                buffer[history + frame] = input[at]
                at += channels
            }
        }
        if (center >= 0) scaleCenter(extended[center], history, frames)
        for (frame in 0 until 2 * frames) output[frame] = 0f
        for (channel in 0 until channels) {
            val buffer = extended[channel]
            val filter = filters[channel]
            if (filter != null) {
                var from = 0
                while (from < frames) {
                    val count = min(BLOCK_FRAMES, frames - from)
                    convolve(buffer, from, filter, count)
                    for (frame in 0 until count) {
                        output[2 * (from + frame)] += left[frame]
                        output[2 * (from + frame) + 1] += right[frame]
                    }
                    from += count
                }
            }
            val gain = direct[channel]
            if (gain != 0f) {
                for (frame in 0 until frames) {
                    val sample = buffer[history + frame] * gain
                    output[2 * frame] += sample
                    output[2 * frame + 1] += sample
                }
            }
            // The newest frames become the history of the next buffer.
            buffer.copyInto(buffer, 0, frames, length)
        }
    }

    // One block of each ear while it adds up, and the input as each of four taps in a row reads it.
    private val left = FloatArray(BLOCK_FRAMES)
    private val right = FloatArray(BLOCK_FRAMES)
    private val window0 = FloatArray(BLOCK_FRAMES)
    private val window1 = FloatArray(BLOCK_FRAMES)
    private val window2 = FloatArray(BLOCK_FRAMES)
    private val window3 = FloatArray(BLOCK_FRAMES)

    /**
     * Passes [frames] frames of [buffer] from [from] through both responses of [filter], into [left]
     * and [right].
     *
     * The taps are the outer loop and the frames the inner one. Each frame still adds the same
     * products in the same order, so the sum is that of the plain loop bit for bit, and the inner
     * loop has no chain of additions, so the compilers use vectors for it. The JVM does that only
     * when it reads every array at the same index, which is why each tap's input is copied to index 0
     * first. Four taps at a time read and write the sums a quarter as often (#1509).
     */
    private fun convolve(buffer: FloatArray, from: Int, filter: FloatArray, frames: Int) {
        left.fill(0f, 0, frames)
        right.fill(0f, 0, frames)
        // buffer[frame + k] meets the response's tap (taps - 1 - k), stored reversed.
        var k = 0
        while (k + 4 <= taps) {
            val at = from + k
            buffer.copyInto(window0, 0, at, at + frames)
            buffer.copyInto(window1, 0, at + 1, at + 1 + frames)
            buffer.copyInto(window2, 0, at + 2, at + 2 + frames)
            buffer.copyInto(window3, 0, at + 3, at + 3 + frames)
            addFourTaps(left, filter, k, frames)
            addFourTaps(right, filter, taps + k, frames)
            k += 4
        }
        while (k < taps) {
            buffer.copyInto(window0, 0, from + k, from + k + frames)
            addTap(left, filter[k], frames)
            addTap(right, filter[taps + k], frames)
            k++
        }
    }

    /** Adds the four windows, each times its weight of [filter] from [at] on, to [sum]. */
    private fun addFourTaps(sum: FloatArray, filter: FloatArray, at: Int, frames: Int) {
        val a = window0
        val b = window1
        val c = window2
        val d = window3
        val weightA = filter[at]
        val weightB = filter[at + 1]
        val weightC = filter[at + 2]
        val weightD = filter[at + 3]
        for (frame in 0 until frames) {
            // From left to right, which is the order of the plain loop.
            sum[frame] = sum[frame] + weightA * a[frame] + weightB * b[frame] + weightC * c[frame] + weightD * d[frame]
        }
    }

    private fun addTap(sum: FloatArray, weight: Float, frames: Int) {
        val a = window0
        for (frame in 0 until frames) sum[frame] += weight * a[frame]
    }

    private fun scaleCenter(buffer: FloatArray, history: Int, frames: Int) {
        if (dialogueRampLeft == 0 && dialogue == 1f) return
        for (frame in 0 until frames) {
            if (dialogueRampLeft > 0) {
                dialogueRampLeft--
                val done = 1f - dialogueRampLeft.toFloat() / dialogueRampFrames
                dialogue = dialogueFrom + (dialogueTarget - dialogueFrom) * done
            }
            buffer[history + frame] *= dialogue
        }
    }

    /** Drops the frames kept from earlier buffers, for a seek. */
    fun reset() {
        for (buffer in extended) buffer.fill(0f)
        if (dialogueRampLeft > 0) {
            dialogue = dialogueTarget
            dialogueRampLeft = 0
        }
    }

    companion object {
        private const val FRONT_LEFT = 0
        private const val FRONT_RIGHT = 1
        private const val FRONT_CENTER = 2
        private const val LFE = 3
        private const val BACK_LEFT = 4
        private const val BACK_RIGHT = 5
        private const val BACK_CENTER = 8
        private const val SIDE_LEFT = 9
        private const val SIDE_RIGHT = 10

        private const val FRONT_LEFT_OF_CENTER = 6
        private const val FRONT_RIGHT_OF_CENTER = 7
        private const val TOP_FRONT_LEFT = 12
        private const val TOP_FRONT_CENTER = 13
        private const val TOP_FRONT_RIGHT = 14
        private const val TOP_BACK_LEFT = 15
        private const val TOP_BACK_CENTER = 16
        private const val TOP_BACK_RIGHT = 17
        private const val WIDE_LEFT = 31
        private const val WIDE_RIGHT = 32
        private const val SURROUND_DIRECT_LEFT = 33
        private const val SURROUND_DIRECT_RIGHT = 34
        private const val LFE_2 = 35
        private const val TOP_SIDE_LEFT = 36
        private const val TOP_SIDE_RIGHT = 37

        /** Frames [convolve] sums at once, so that its arrays stay in the first cache of a processor. */
        private const val BLOCK_FRAMES = 512

        /** -3 dB, the level into each ear of a channel that has no direction. */
        private const val DIRECT_GAIN = 0.70710677f

        /**
         * The stage for [source], or null when it has fewer than three channels, or a count of
         * channels that its mask does not name.
         */
        fun create(source: AudioFormat, policy: DownmixConfig): BinauralStage? {
            val mask = when (val declared = source.channelLayoutMask) {
                null -> MixLayout.forUnmaskedSource(source.channels)?.mask
                else -> declared.takeIf { it.countOneBits() == source.channels }
            } ?: return null
            val speakers = (0 until 64).filter { bit -> (mask shr bit) and 1L == 1L }
            if (speakers.size < 3) return null
            val azimuths = azimuthsOf(speakers)
            val responses = responsesAt(source.sampleRate)
            val taps = responses.taps
            val filters = arrayOfNulls<FloatArray>(speakers.size)
            val direct = FloatArray(speakers.size)
            speakers.forEachIndexed { channel, speaker ->
                val azimuth = azimuths[channel]
                if (azimuth == null) {
                    if ((speaker != LFE && speaker != LFE_2) || policy.includeLfe) direct[channel] = DIRECT_GAIN
                } else {
                    val (left, right) = responses.at(azimuth)
                    filters[channel] = FloatArray(2 * taps).also { reversed ->
                        for (k in 0 until taps) {
                            reversed[k] = left[taps - 1 - k]
                            reversed[taps + k] = right[taps - 1 - k]
                        }
                    }
                }
            }
            return BinauralStage(speakers.size, filters, taps, direct, speakers.indexOf(FRONT_CENTER), source.sampleRate)
        }

        /**
         * The azimuth of each speaker, or null for one that goes to both ears with no filter: the
         * LFE, and a speaker with no direction of its own such as the top centre. The table holds
         * directions at ear level only, so a height speaker takes the one below it (#1253).
         */
        private fun azimuthsOf(speakers: List<Int>): List<Int?> {
            val sides = SIDE_LEFT in speakers
            val backs = BACK_LEFT in speakers
            return speakers.map { speaker ->
                when (speaker) {
                    FRONT_LEFT, FRONT_LEFT_OF_CENTER, TOP_FRONT_LEFT -> 30
                    FRONT_RIGHT, FRONT_RIGHT_OF_CENTER, TOP_FRONT_RIGHT -> 330
                    FRONT_CENTER, TOP_FRONT_CENTER -> 0
                    // The surrounds of 5.1 and quad sit at 110 degrees, ITU-R BS.775. With sides
                    // as well, as in 7.1, the backs move to 150 and the sides to 90.
                    BACK_LEFT, TOP_BACK_LEFT -> if (sides) 150 else 110
                    BACK_RIGHT, TOP_BACK_RIGHT -> if (sides) 210 else 250
                    SIDE_LEFT -> if (backs) 90 else 110
                    SIDE_RIGHT -> if (backs) 270 else 250
                    WIDE_LEFT, SURROUND_DIRECT_LEFT, TOP_SIDE_LEFT -> 90
                    WIDE_RIGHT, SURROUND_DIRECT_RIGHT, TOP_SIDE_RIGHT -> 270
                    BACK_CENTER, TOP_BACK_CENTER -> 180
                    else -> null
                }
            }
        }

        /** The responses at [rate]: the database's own at 44.1 and 48 kHz, resampled from 48 kHz otherwise. */
        internal fun responsesAt(rate: Int): HrirSet = when (rate) {
            44_100 -> HrirSet.rate44100
            48_000 -> HrirSet.rate48000
            else -> HrirSet.rate48000.resampledTo(rate)
        }
    }
}

/** The measured responses at one rate: [left] and [right] for each azimuth of [HRIR_AZIMUTHS]. */
internal class HrirSet(val rate: Int, val taps: Int, private val left: Array<FloatArray>, private val right: Array<FloatArray>) {
    /** The left and right responses from [azimuth] degrees. */
    fun at(azimuth: Int): Pair<FloatArray, FloatArray> {
        val index = HRIR_AZIMUTHS.indexOf(azimuth)
        require(index >= 0) { "no response at $azimuth degrees" }
        return left[index] to right[index]
    }

    /**
     * These responses at [target] Hz, by a windowed sinc with a cutoff at the lower Nyquist, and
     * scaled so that a response keeps its gain.
     */
    fun resampledTo(target: Int): HrirSet {
        require(target > 0) { "a rate of $target Hz" }
        val ratio = rate.toDouble() / target
        val cutoff = min(1.0, target.toDouble() / rate)
        val outTaps = ceil(taps / ratio).toInt()
        fun convert(response: FloatArray): FloatArray = FloatArray(outTaps) { n ->
            val at = n * ratio
            val first = floor(at - HALF_WIDTH / cutoff).toInt().coerceAtLeast(0)
            val last = ceil(at + HALF_WIDTH / cutoff).toInt().coerceAtMost(taps - 1)
            var sum = 0.0
            for (k in first..last) {
                val x = (at - k) * cutoff
                val window = if (kotlin.math.abs(x) >= HALF_WIDTH) 0.0 else 0.5 * (1 + cos(PI * x / HALF_WIDTH))
                val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
                sum += response[k] * cutoff * sinc * window
            }
            (sum * ratio).toFloat()
        }
        return HrirSet(target, outTaps, Array(left.size) { convert(left[it]) }, Array(right.size) { convert(right[it]) })
    }

    companion object {
        private const val HALF_WIDTH = 16.0

        val rate44100: HrirSet by lazy { decode(44_100, HrirTable.RATE_44100, width = 2) }
        val rate48000: HrirSet by lazy { decode(48_000, HrirTable.RATE_48000, width = 3) }

        private fun decode(rate: Int, text: String, width: Int): HrirSet {
            val bytes = decodeBase64(text)
            val scale = 1f / (1 shl (8 * width - 1))
            fun sample(index: Int): Float {
                var value = 0
                for (byte in 0 until width) value = value or ((bytes[index * width + byte].toInt() and 0xFF) shl (8 * byte))
                val shift = 32 - 8 * width
                return ((value shl shift) shr shift) * scale
            }
            val count = HRIR_AZIMUTHS.size
            check(bytes.size == count * 2 * HRIR_TAPS * width) { "the table at $rate Hz has ${bytes.size} bytes" }
            val left = Array(count) { direction -> FloatArray(HRIR_TAPS) { sample(direction * 2 * HRIR_TAPS + it) } }
            val right = Array(count) { direction -> FloatArray(HRIR_TAPS) { sample(direction * 2 * HRIR_TAPS + HRIR_TAPS + it) } }
            return HrirSet(rate, HRIR_TAPS, left, right)
        }

        private fun decodeBase64(text: String): ByteArray {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val clean = text.trimEnd('=')
            val out = ByteArray(clean.length * 3 / 4)
            var bits = 0
            var count = 0
            var at = 0
            for (char in clean) {
                bits = (bits shl 6) or alphabet.indexOf(char)
                count += 6
                if (count >= 8) {
                    count -= 8
                    out[at++] = (bits shr count).toByte()
                }
            }
            return out
        }
    }
}
