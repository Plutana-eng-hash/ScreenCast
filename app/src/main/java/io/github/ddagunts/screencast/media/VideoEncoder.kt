package io.github.ddagunts.screencast.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import io.github.ddagunts.screencast.util.logE
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Surface-input AVC encoder for the screen-capture pipeline.
 *
 * Prefer a real-time hardware encoder and explicitly configure it for interactive
 * streaming. The generic createEncoderByType() factory is allowed to select a
 * software codec on some devices, which can make 1080p capture stutter badly.
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    private val bitrate: Int = 3_000_000,
    private val keyframeIntervalSec: Int = 2,
) {
    interface Sink {
        fun onFormat(sps: ByteArray, pps: ByteArray)
        fun onSample(nalUnits: List<ByteArray>, ptsUs: Long, isKeyFrame: Boolean)
    }

    private lateinit var codec: MediaCodec
    lateinit var inputSurface: Surface; private set
    @Volatile private var running = false
    private var sink: Sink? = null
    private var drainThread: Thread? = null
    private var syncThread: Thread? = null

    fun start(sink: Sink) {
        this.sink = sink
        val candidates = encoderCandidates()
        var selectedName: String? = null
        var lastFailure: Throwable? = null

        // Try compatible hardware codecs in preference order. A codec can advertise
        // AVC support but reject a particular size/rate/profile at configure time,
        // so keep trying rather than failing the entire cast on the first candidate.
        for (info in candidates) {
            val candidate = runCatching { MediaCodec.createByCodecName(info.name) }
                .getOrElse {
                    lastFailure = it
                    logW("could not create AVC encoder ${info.name}: ${it.message}")
                    continue
                }
            try {
                candidate.configure(buildFormat(info), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                codec = candidate
                selectedName = info.name
                break
            } catch (t: Throwable) {
                lastFailure = t
                logW("AVC encoder ${info.name} rejected ${width}x${height}@${fps}: ${t.message}")
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
            }
        }

        if (selectedName == null) {
            // Last-resort platform selection preserves compatibility with unusual
            // vendor codecs that are not fully described by MediaCodecList.
            val fallback = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                fallback.configure(buildFormat(null), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                fallback.start()
                codec = fallback
                selectedName = fallback.name
            } catch (t: Throwable) {
                runCatching { fallback.release() }
                throw IllegalStateException(
                    "No AVC encoder could start for ${width}x${height}@${fps}; last candidate failed: ${lastFailure?.message}",
                    t,
                )
            }
        }

        inputSurface = codec.createInputSurface()
        running = true
        drainThread = thread(name = "video-encoder-drain", isDaemon = true) { drain() }
        syncThread = thread(name = "video-encoder-sync", isDaemon = true) { syncFrameLoop() }
        logI("encoder started ${width}x${height} @ ${fps}fps bitrate=$bitrate codec=$selectedName")
    }

    private fun encoderCandidates(): List<MediaCodecInfo> {
        val all = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    if (!info.isEncoder || info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) {
                        return@filter false
                    }
                    runCatching {
                        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        caps.videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble())
                    }.getOrDefault(false)
                }
        }.getOrElse {
            logW("AVC codec enumeration failed: ${it.message}")
            emptyList()
        }

        return all.sortedWith(
            compareByDescending<MediaCodecInfo> { hardwareAccelerated(it) }
                .thenByDescending { it.name.contains("qcom", true) || it.name.contains("exynos", true) || it.name.contains("mtk", true) }
        )
    }

    private fun hardwareAccelerated(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated
        val name = info.name.lowercase()
        return !name.contains("google") && !name.contains("android") &&
            !name.contains("software") && !name.contains("sw")
    }

    private fun buildFormat(info: MediaCodecInfo?): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceAtLeast(500_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeIntervalSec.coerceAtLeast(1))
            // Baseline AVC is the most widely interoperable profile for Chromecast
            // Default Media Receiver and avoids B-frame reordering latency.
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, when {
                width * height >= 1920 * 1080 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
                width * height >= 1280 * 720 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel3
            })
            if (Build.VERSION.SDK_INT >= 23) setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 29) {
                // Screen sharing is real-time: don't let the encoder introduce
                // frame reordering or encode faster than the requested cadence.
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            }
            // CBR prevents bitrate spikes from overwhelming a Wi-Fi link. Only
            // request it when the selected implementation explicitly supports it.
            val encoderCaps = info?.let {
                runCatching { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities }.getOrNull()
            }
            if (encoderCaps?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
        }

    fun stop() {
        running = false
        runCatching { syncThread?.interrupt() }
        runCatching { drainThread?.join(500) }
        runCatching { syncThread?.join(500) }
        runCatching { codec.signalEndOfInputStream() }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
    }

    // HLS segments are cut only at IDR boundaries. Request sync frames on a
    // predictable cadence because vendor encoders may treat the interval as a hint.
    private fun syncFrameLoop() {
        val intervalMs = keyframeIntervalSec.coerceAtLeast(1) * 1000L
        while (running) {
            try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { return }
            if (!running) return
            runCatching {
                codec.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            }
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var framesOut = 0
        while (running) {
            val idx = try { codec.dequeueOutputBuffer(info, 10_000) } catch (e: Throwable) {
                if (running) logE("dequeue failed", e)
                return
            }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = codec.outputFormat
                    sps = fmt.getByteBuffer("csd-0")?.let { it.toArray() }?.let { stripStartCode(it) }
                    pps = fmt.getByteBuffer("csd-1")?.let { it.toArray() }?.let { stripStartCode(it) }
                    if (sps != null && pps != null) sink?.onFormat(sps!!, pps!!)
                    logI("encoder format changed (sps=${sps?.size}, pps=${pps?.size})")
                }
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                idx >= 0 -> {
                    try {
                        val buffer = codec.getOutputBuffer(idx)
                        if (buffer == null) {
                            logW("video output buffer null at frame=$framesOut")
                        } else if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buffer.get(bytes)
                            val nals = splitNals(bytes)
                            if (nals.isNotEmpty()) {
                                val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                sink?.onSample(nals, info.presentationTimeUs, key)
                                framesOut++
                                if (framesOut == 1 || framesOut % 120 == 0) {
                                    logI("encoder produced $framesOut frames (last key=$key pts=${info.presentationTimeUs})")
                                }
                            } else {
                                logW("unrecognized AVC output framing at frame=$framesOut; dropping malformed access unit")
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(idx, false)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun ByteBuffer.toArray(): ByteArray {
        val copy = duplicate()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        return bytes
    }

    private fun stripStartCode(nal: ByteArray): ByteArray {
        var start = 0
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) start = 4
        else if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) start = 3
        return nal.copyOfRange(start, nal.size)
    }

    private fun splitNals(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val positions = ArrayList<Int>()
        var i = 0
        while (i < data.size - 3) {
            val sc3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            val sc4 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && i + 3 < data.size && data[i + 3] == 1.toByte()
            if (sc4) { positions.add(i); i += 4; continue }
            if (sc3) { positions.add(i); i += 3; continue }
            i++
        }
        for (j in positions.indices) {
            val startSc = positions[j]
            val scLen = if (startSc + 3 < data.size && data[startSc + 2] == 0.toByte()) 4 else 3
            val begin = startSc + scLen
            val end = if (j + 1 < positions.size) positions[j + 1] else data.size
            if (end > begin) out.add(data.copyOfRange(begin, end))
        }
        return out
    }
}
