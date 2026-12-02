package ru.zyr.player

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Собственный плеер: MediaExtractor -> MediaCodec -> AudioTrack.
 * PCM проходит через наш код, поэтому уровни и спектр считаются
 * отдельно для левого и правого канала (настоящее стерео).
 */
class StereoPlayer(private val path: String, private val sink: Sink) {

    interface Sink {
        fun onAnalysis(bandsL: FloatArray, bandsR: FloatArray, levelL: Float, levelR: Float)
        fun onEnded(player: StereoPlayer)
    }

    var durationMs = 0
        private set
    @Volatile var playing = false
        private set
    @Volatile var volume = 1f
        set(v) { field = v; try { track?.setVolume(v) } catch (e: Exception) { } }

    val positionMs: Int
        get() {
            val t = track ?: return baseMs.toInt()
            val pos = baseMs + head(t) * 1000L / max(1, rate)
            return if (durationMs > 0) min(pos.toInt(), durationMs) else pos.toInt()
        }

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    @Volatile private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var stop = false
    @Volatile private var seekReq = -1L          // микросекунды
    @Volatile private var baseMs = 0L
    private var rate = 44100
    private var channels = 2
    private var headBase = 0
    private var written = 0L                      // кадров записано после последнего seek

    private var tmp = ShortArray(0)
    private var out = ShortArray(0)

    private companion object {
        const val N = 1024
        const val MAX_BIN = 400
    }
    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
    private val ringL = FloatArray(N)
    private val ringR = FloatArray(N)
    private var ringPos = 0
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val bandsL = FloatArray(PlayerView.BANDS)
    private val bandsR = FloatArray(PlayerView.BANDS)

    fun prepare(): Boolean {
        try {
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(path)
            var idx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { idx = i; fmt = f; break }
            }
            if (idx < 0 || fmt == null) { cleanup(); return false }
            ex.selectTrack(idx)
            durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION))
                (fmt.getLong(MediaFormat.KEY_DURATION) / 1000).toInt() else 0
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            thread = Thread { loop() }.also { it.name = "zyr-decoder"; it.start() }
            return true
        } catch (e: Exception) {
            cleanup()
            return false
        }
    }

    fun start() { playing = true }
    fun pause() { playing = false }
    fun seekTo(ms: Int) { seekReq = ms.toLong() * 1000L }

    fun release() {
        stop = true
        playing = false
        try { thread?.join(1000) } catch (e: Exception) { }
        cleanup()
    }

    @Synchronized
    private fun cleanup() {
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        try { extractor?.release() } catch (e: Exception) { }
        try { track?.stop() } catch (e: Exception) { }
        try { track?.release() } catch (e: Exception) { }
        codec = null; extractor = null; track = null
    }

    private fun head(t: AudioTrack): Long = (t.playbackHeadPosition - headBase).toLong() and 0xFFFFFFFFL

    private fun setupTrack(f: MediaFormat) {
        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val outCh = if (channels == 1) 1 else 2
        val mask = if (outCh == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val size = max(minBuf, rate * 2 * outCh / 4)       // ~250 мс
        @Suppress("DEPRECATION")
        val t = AudioTrack(AudioManager.STREAM_MUSIC, rate, mask,
            AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM)
        t.setVolume(volume)
        headBase = 0
        track?.release()
        track = t
    }

    private fun loop() {
        val c = codec ?: return
        val ex = extractor ?: return
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!stop) {
                val s = seekReq
                if (s >= 0) {
                    seekReq = -1
                    ex.seekTo(s, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    c.flush()
                    track?.let { it.pause(); it.flush(); headBase = it.playbackHeadPosition }
                    written = 0
                    baseMs = s / 1000
                    inputDone = false
                    outputDone = false
                }
                val t = track
                if (!playing) {
                    if (t != null && t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                    Thread.sleep(25)
                    continue
                }
                if (t != null && t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()

                if (outputDone) {
                    if (t == null || head(t) >= written) { sink.onEnded(this); break }
                    Thread.sleep(20)
                    continue
                }

                if (!inputDone) {
                    val ii = c.dequeueInputBuffer(5000)
                    if (ii >= 0) {
                        val buf = c.getInputBuffer(ii)
                        val n = if (buf != null) ex.readSampleData(buf, 0) else -1
                        if (n < 0) {
                            c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }

                val oi = c.dequeueOutputBuffer(info, 5000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    setupTrack(c.outputFormat)
                    track?.play()
                } else if (oi >= 0) {
                    if (track == null) { setupTrack(c.outputFormat); track?.play() }
                    val ob = c.getOutputBuffer(oi)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        handlePcm(ob)
                    }
                    c.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } catch (e: Exception) {
            if (!stop) sink.onEnded(this)
        }
    }

    private fun handlePcm(ob: java.nio.ByteBuffer) {
        val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
        val n = sb.remaining()
        if (tmp.size < n) tmp = ShortArray(n)
        sb.get(tmp, 0, n)
        val ch = max(1, channels)
        val frames = n / ch
        val outCh = if (ch == 1) 1 else 2
        if (out.size < frames * outCh) out = ShortArray(frames * outCh)
        var pl = 0
        var pr = 0
        for (f in 0 until frames) {
            val l = tmp[f * ch]
            val r = if (ch >= 2) tmp[f * ch + 1] else l
            pl = max(pl, abs(l.toInt()))
            pr = max(pr, abs(r.toInt()))
            ringL[ringPos] = l / 32768f
            ringR[ringPos] = r / 32768f
            ringPos = (ringPos + 1) % N
            if (outCh == 1) out[f] = l else { out[2 * f] = l; out[2 * f + 1] = r }
        }
        val t = track
        if (t != null) {
            t.write(out, 0, frames * outCh)
            written += frames
        }
        spectrum(ringL, bandsL)
        spectrum(ringR, bandsR)
        sink.onAnalysis(bandsL, bandsR, peakLevel(pl), peakLevel(pr))
    }

    private fun peakLevel(p: Int): Float {
        val db = 20f * log10(max(p / 32768f, 0.001f))
        return ((db + 40f) / 40f).coerceIn(0f, 1f)
    }

    private fun edge(b: Int): Int =
        MAX_BIN.toDouble().pow(b.toDouble() / PlayerView.BANDS).toInt().coerceAtLeast(1)

    private fun spectrum(ring: FloatArray, outBands: FloatArray) {
        for (i in 0 until N) {
            re[i] = ring[(ringPos + i) % N] * window[i]
            im[i] = 0f
        }
        fft()
        val norm = N / 4f
        for (b in 0 until PlayerView.BANDS) {
            val lo = edge(b)
            val hi = max(lo + 1, edge(b + 1))
            var m = 0f
            for (k in lo until min(hi, N / 2)) m = max(m, hypot(re[k], im[k]))
            val db = 20f * log10(m / norm + 1e-6f)
            outBands[b] = (((db + 60f) / 60f) * (1f + b * 0.01f)).coerceIn(0f, 1f)
        }
    }

    private fun fft() {
        val n = N
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = a + len / 2
                    val tr = re[b] * cr - im[b] * ci
                    val ti = re[b] * ci + im[b] * cr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
