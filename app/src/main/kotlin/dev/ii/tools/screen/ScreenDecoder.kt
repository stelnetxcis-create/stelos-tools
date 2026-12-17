package dev.ii.tools.screen

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import dev.ii.tools.diag.AppLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Low-latency H.264/HEVC hardware decoder rendering directly to [surface]. Each decoded
 * frame is presented at once, and a second codec config (`kind == 0` / [KIND_HEVC_CONFIG])
 * recreates the codec so a mode switch or Wi-Fi reconnect starts cleanly without tearing
 * down the surface.
 *
 * Created lazily on the first packet (off the UI thread) so HEVC streams don't allocate a
 * throwaway H.264 decoder first. If the hardware decoder rejects low-latency options on
 * startup (e.g. Exynos `NO_MEMORY`), it falls back to a minimal hardware format, then to
 * software decoding.
 */
class ScreenDecoder(
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
    /** Told the moment each frame is decoded (latency, stalls). */
    private val metrics: StreamMetrics? = null,
    /** The codec to start with; a config of the other kind switches (kind 0 H.264, 10 HEVC). */
    private var mime: String = MediaFormat.MIMETYPE_VIDEO_AVC,
    /** Smooth frame pacing ([StreamMetrics.paceAt]) instead of each frame at once. */
    private val smooth: () -> Boolean = { false },
    /** Called once when the first frame is decoded and released to [surface]. */
    private val onFirstFrame: (() -> Unit)? = null,
    private val onError: () -> Unit,
) {
    companion object {
        private const val WAKE_SENTINEL = -1
        private const val TIER_LOW_LATENCY_HW = 0
        private const val TIER_MINIMAL_HW = 1
        private const val TIER_SW = 2
        private const val MAX_TIER = TIER_SW
    }

    @Volatile private var closed = false
    @Volatile private var decodedAny = false
    @Volatile private var lastOutputNs = 0L
    val hasDecoded: Boolean get() = decodedAny
    val lastDecodedAtNs: Long get() = lastOutputNs
    private var codec: MediaCodec? = null
    private var configured = false
    private var lastConfig: ByteArray? = null
    private var tier = TIER_LOW_LATENCY_HW
    private var needsRecreate = false
    private val codecThread = HandlerThread("screen-codec").apply { start() }
    private val inputs = LinkedBlockingQueue<Int>()

    fun feed(kind: Int, pts: Long, bytes: ByteArray, off: Int = 0, len: Int = bytes.size) {
        if (closed) return
        val isConfig = kind == 0 || kind == KIND_HEVC_CONFIG
        var switchCodec = false
        if (isConfig) {
            val want = if (kind == KIND_HEVC_CONFIG) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val cfg = bytes.copyOfRange(off, off + len)
            // The same parameters again (an encoder restart for a key frame): the decoder
            // has them. Recreating it here took long enough at 120 fps to back the queue
            // up, which asked for another key frame, which restarted the encoder: a loop.
            if (configured && !needsRecreate && codec != null && want == mime && cfg.contentEquals(lastConfig)) return
            lastConfig = cfg
            switchCodec = want != mime
            if (switchCodec) {
                mime = want
                tier = TIER_LOW_LATENCY_HW
                decodedAny = false
                lastOutputNs = 0L
            }
        } else if (!configured && lastConfig == null) {
            // Never instantiate a default H.264 decoder before the codec config arrives:
            // if an HEVC config was dropped or reordered, feeding HEVC frames to AVC stalls it.
            return
        }

        // Loop at most twice: if an async onError wakes inputs.poll() via WAKE_SENTINEL,
        // recreate at the next tier and retry queuing this packet.
        for (attempt in 0..1) {
            if (closed) return
            val mustCreate = synchronized(this) {
                codec == null || needsRecreate || (isConfig && (configured || switchCodec))
            }
            if (mustCreate) {
                val replayConfig = !isConfig && lastConfig != null
                if (!recreateWithFallback()) return
                if (replayConfig) {
                    val cfg = lastConfig ?: return
                    val cfgKind = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) KIND_HEVC_CONFIG else 0
                    if (!queuePacket(cfgKind, pts, cfg, 0, cfg.size)) continue
                }
            }
            if (isConfig) configured = true
            if (queuePacket(kind, pts, bytes, off, len)) return
        }
    }

    /** Returns true if the packet was handled (or timed out), false if woken to recreate the codec. */
    private fun queuePacket(kind: Int, pts: Long, bytes: ByteArray, off: Int, len: Int): Boolean {
        val isCritical = kind == 0 || kind == KIND_HEVC_CONFIG || kind == 2
        val idx = inputs.poll(if (isCritical) 2500L else 1000L, TimeUnit.MILLISECONDS)
        if (idx == null) {
            if (isCritical && !closed) {
                synchronized(this) { needsRecreate = true }
                return false
            }
            return true
        }
        if (idx == WAKE_SENTINEL) return false
        if (closed) return true
        val c = synchronized(this) { codec } ?: return false
        val ib = runCatching { c.getInputBuffer(idx) }.getOrNull() ?: return true
        ib.clear()
        if (ib.capacity() < len) {
            runCatching { c.queueInputBuffer(idx, 0, 0, pts, 0) }
            return true
        }
        ib.put(bytes, off, len)
        val flags = when (kind) {
            0, KIND_HEVC_CONFIG -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            2 -> MediaCodec.BUFFER_FLAG_KEY_FRAME
            else -> 0
        }
        runCatching { c.queueInputBuffer(idx, 0, len, pts, flags) }
        return true
    }

    private fun recreateWithFallback(): Boolean {
        val old = synchronized(this) {
            if (closed) return false
            needsRecreate = false
            inputs.clear()
            codec.also { codec = null }
        }
        releaseCodec(old)

        while (!closed) {
            val currentTier = synchronized(this) { tier }
            try {
                val created = createCodec(currentTier)
                val stale = synchronized(this) {
                    if (closed) {
                        true
                    } else {
                        codec = created
                        false
                    }
                }
                if (stale) {
                    releaseCodec(created)
                    return false
                }
                return true
            } catch (e: Exception) {
                AppLog.w("SecondScreen", "decoder init failed (mime=$mime tier=$currentTier): ${e.javaClass.simpleName}: ${e.message}")
                val canRetry = synchronized(this) {
                    if (tier < MAX_TIER) {
                        tier += 1
                        true
                    } else {
                        false
                    }
                }
                if (!canRetry) {
                    if (!closed) onError()
                    return false
                }
            }
        }
        return false
    }

    private fun createCodec(codecTier: Int): MediaCodec {
        val name = if (codecTier == TIER_SW) pickSwDecoder(mime) else pickDecoder(mime)
        val c = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
        try {
            val actualName = c.name
            val isQualcomm = actualName.contains("qti", ignoreCase = true) || actualName.contains("qcom", ignoreCase = true)
            Log.i(StreamMetrics.TAG, "decoder $actualName for $mime (tier=$codecTier)")
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                if (codecTier == TIER_LOW_LATENCY_HW) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && supportsLowLatency(actualName, mime)) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    // Short.MAX_VALUE operating rate tells Qualcomm to decode as fast as possible,
                    // but Exynos's Codec2 driver treats it as 32767 fps and fails with NO_MEMORY.
                    if (isQualcomm) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                        setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                        setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                    }
                }
            }
            c.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    if (!closed && synchronized(this@ScreenDecoder) { this@ScreenDecoder.codec === codec }) {
                        inputs.offer(index)
                    }
                }

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    val first = !decodedAny
                    decodedAny = true
                    if (first) onFirstFrame?.invoke()
                    // Decoded: the last exact time on this side (the QTI decoder's render callback
                    // reports the pts, not when the frame was shown).
                    val now = System.nanoTime()
                    lastOutputNs = now
                    metrics?.decoded(info.presentationTimeUs, now)
                    // Paced: the screen shows it at the refresh nearest that time (up to a second
                    // ahead is allowed); at once, it goes to the next refresh.
                    val at = if (smooth()) metrics?.paceAt(info.presentationTimeUs, now) else null
                    runCatching {
                        if (at != null && at > now + 1_000_000L) codec.releaseOutputBuffer(index, at)
                        else codec.releaseOutputBuffer(index, true)
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    AppLog.w("SecondScreen", "decoder ${codec.name} error (tier=$codecTier decoded=$decodedAny): ${e.diagnosticInfo}")
                    val fallback = synchronized(this@ScreenDecoder) {
                        if (closed || this@ScreenDecoder.codec !== codec) return
                        if (!decodedAny && tier < MAX_TIER) {
                            tier += 1
                            needsRecreate = true
                            inputs.clear()
                            inputs.offer(WAKE_SENTINEL)
                            true
                        } else {
                            false
                        }
                    }
                    if (!fallback && !closed) onError()
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
            }, Handler(codecThread.looper))
            c.configure(format, surface, null, 0)
            c.start()
            return c
        } catch (e: Exception) {
            runCatching { c.release() }
            throw e
        }
    }

    private fun releaseCodec(c: MediaCodec?) {
        c ?: return
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    fun stop() {
        val old = synchronized(this) {
            if (closed) return
            closed = true
            inputs.clear()
            inputs.offer(WAKE_SENTINEL)
            codec.also { codec = null }
        }
        releaseCodec(old)
        codecThread.quitSafely()
    }
}

/** The PC's packet kind for an HEVC codec config (screen.rs KIND_HEVC_CONFIG); 0 is H.264's. */
const val KIND_HEVC_CONFIG = 10

/** Whether this phone decodes HEVC in hardware (the stream's default codec then). */
fun hevcSupported(): Boolean = pickDecoder(android.media.MediaFormat.MIMETYPE_VIDEO_HEVC) != null

private fun isHwDecoder(info: MediaCodecInfo): Boolean =
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        info.isHardwareAccelerated
    } else {
        !info.name.startsWith("OMX.google.", ignoreCase = true) && !info.name.startsWith("c2.android.", ignoreCase = true)
    }

private fun supportsLowLatency(codecName: String, mime: String): Boolean {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return false
    val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == codecName } ?: return false
    return runCatching {
        info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
    }.getOrDefault(false)
}

/**
 * The decoder that shows a frame soonest: a vendor's dedicated low-latency variant
 * (`c2.qti.avc.decoder.low_latency` beside the plain one on Snapdragon), else one with
 * [MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency], else hardware, else null for the
 * platform's default. `createDecoderByType` picks the plain one, which holds frames back.
 */
internal fun pickDecoder(mime: String): String? {
    val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
        !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
            !info.name.endsWith(".secure")
    }
    fun lowLatency(info: MediaCodecInfo) =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching {
                info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            }.getOrDefault(false)
        } else {
            false
        }
    return (decoders.firstOrNull { it.name.endsWith(".low_latency") && isHwDecoder(it) }
        ?: decoders.firstOrNull { lowLatency(it) && isHwDecoder(it) }
        ?: decoders.firstOrNull { isHwDecoder(it) })?.name
}

/** Software fallback decoder when hardware decoding fails to start. */
internal fun pickSwDecoder(mime: String): String? =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
        !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
            !info.name.endsWith(".secure") && !isHwDecoder(info)
    }?.name
