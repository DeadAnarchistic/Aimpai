package com.punk.aimpai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.*

object OnnxAudioEmbedder {
    @Volatile var lastError: String? = null
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null

    private fun getSession(context: Context): OrtSession? {
        session?.let { return it }
        return try {
            val e = OrtEnvironment.getEnvironment().also { env = it }
            val modelFile = File(context.filesDir, "clap_audio_int8.onnx")
            if (!modelFile.exists() || modelFile.length() < 1000L) {
                context.assets.open("clap_audio_int8.onnx").use { inp ->
                    FileOutputStream(modelFile).use { out -> inp.copyTo(out) }
                }
            }
            e.createSession(modelFile.absolutePath, OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
            }).also { session = it }
        } catch (t: Throwable) { lastError = "ONNX init: ${t.javaClass.simpleName}: ${t.message}"; null }
    }

    private fun decodeTo48kMono(path: String): FloatArray? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIdx = i; format = f; break
                }
            }
            if (trackIdx < 0 || format == null) return null
            extractor.selectTrack(trackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            extractor.seekTo(20_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val raw = ArrayList<Float>(sr * 11)
            val info = MediaCodec.BufferInfo()
            var eos = false
            while (raw.size < sr * 11) {
                if (!eos) {
                    val inIdx = codec.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) { codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                        else { codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    while (outBuf.remaining() >= ch && raw.size < sr * 11) {
                        var sum = 0f
                        for (c in 0 until ch) sum += outBuf.get() / 32768f
                        raw.add(sum / ch)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
            codec.stop(); codec.release()
            if (raw.size < sr * 4) return null
            val targetLen = 48000 * 10
            val ratio = sr.toDouble() / 48000.0
            return FloatArray(targetLen) { i ->
                val idx = (i * ratio).toInt().coerceIn(0, raw.size - 1)
                raw[idx]
            }
        } catch (_: Throwable) { return null } finally { extractor.release() }
    }

    private val hann = FloatArray(1024) { (0.5 * (1.0 - cos(2.0 * PI * it / 1024.0))).toFloat() }
    private val melBank: Array<FloatArray> by lazy {
        val nMels = 64; val nFft = 1024; val sr = 48000.0
        fun hzToMel(hz: Double) = 2595.0 * log10(1.0 + hz / 700.0)
        fun melToHz(m: Double) = 700.0 * (10.0.pow(m / 2595.0) - 1.0)
        val mMin = hzToMel(50.0); val mMax = hzToMel(14000.0)
        val pts = DoubleArray(nMels + 2) { melToHz(mMin + (mMax - mMin) * it / (nMels + 1)) }
        val bins = IntArray(nMels + 2) { floor((nFft + 1) * pts[it] / sr).toInt().coerceIn(0, nFft / 2) }
        Array(nMels) { m ->
            FloatArray(nFft / 2 + 1) { k ->
                when {
                    k in bins[m] until bins[m + 1] && bins[m + 1] > bins[m] -> (k - bins[m]).toFloat() / (bins[m + 1] - bins[m])
                    k in bins[m + 1]..bins[m + 2] && bins[m + 2] > bins[m + 1] -> (bins[m + 2] - k).toFloat() / (bins[m + 2] - bins[m + 1])
                    else -> 0f
                }
            }
        }
    }

    private fun fftMagSq(frame: FloatArray): FloatArray {
        val n = 1024
        val re = frame.copyOf(); val im = FloatArray(n)
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wRe = cos(ang).toFloat(); val wIm = sin(ang).toFloat()
            for (i in 0 until n step len) {
                var uRe = 1f; var uIm = 0f
                for (k in 0 until len / 2) {
                    val vRe = re[i + k + len / 2] * uRe - im[i + k + len / 2] * uIm
                    val vIm = re[i + k + len / 2] * uIm + im[i + k + len / 2] * uRe
                    re[i + k + len / 2] = re[i + k] - vRe; im[i + k + len / 2] = im[i + k] - vIm
                    re[i + k] += vRe; im[i + k] += vIm
                    val nxtRe = uRe * wRe - uIm * wIm; uIm = uRe * wIm + uIm * wRe; uRe = nxtRe
                }
            }
            len = len shl 1
        }
        return FloatArray(n / 2 + 1) { re[it] * re[it] + im[it] * im[it] }
    }

    fun computeOnly(context: Context, audioPath: String): FloatArray? {
        val sess = getSession(context) ?: return null
        val pcm = decodeTo48kMono(audioPath) ?: return null
        val frames = 1001; val nMels = 64
        val feat = FloatArray(frames * nMels)
        val win = FloatArray(1024)
        for (t in 0 until frames) {
            val off = t * 480
            for (i in 0 until 1024) win[i] = (if (off + i < pcm.size) pcm[off + i] else 0f) * hann[i]
            val pow = fftMagSq(win)
            for (m in 0 until nMels) {
                var sum = 1e-10f
                val bank = melBank[m]
                for (k in pow.indices) sum += pow[k] * bank[k]
                feat[t * nMels + m] = ln(sum)
            }
        }
        return try {
            val shape = longArrayOf(1, 1, frames.toLong(), nMels.toLong())
            val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(feat), shape)
            val res = sess.run(mapOf("input_features" to tensor))
            val out = (res[0].value as? Array<FloatArray>)?.firstOrNull() ?: return null
            tensor.close(); res.close()
            WaveEngine.normalize(out)
        } catch (t: Throwable) { lastError = "ONNX init: ${t.javaClass.simpleName}: ${t.message}"; null }
    }

    fun saveEmbedding(db: LocalDatabase, trackId: Int, vec: FloatArray) {
        val norm = WaveEngine.normalize(vec)
        val bb = ByteBuffer.allocate(norm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        norm.forEach { bb.putFloat(it) }
        db.writableDatabase.execSQL("UPDATE tracks SET embedding = ? WHERE id = ?", arrayOf(bb.array(), trackId))
    }

    fun computeAndSave(context: Context, db: LocalDatabase, trackId: Int, audioPath: String): FloatArray? {
        val norm = computeOnly(context, audioPath) ?: return null
        saveEmbedding(db, trackId, norm)
        return norm
    }

    suspend fun indexMissingCollection(
        context: Context,
        db: LocalDatabase,
        onProgress: (done: Int, total: Int, currentName: String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val missing = db.getAllTracks().filter { it.isDownloaded && (it.embedding == null || it.embedding.isEmpty()) }
        val total = missing.size
        if (total == 0) return@withContext 0
        var indexed = 0
        for ((idx, tr) in missing.withIndex()) {
            if (!isActive) break
            onProgress(idx + 1, total, "${tr.artist} — ${tr.title}")
            val vec = computeAndSave(context, db, tr.id, tr.localPath)
            if (vec != null) indexed++
            delay(60L)
        }
        indexed
    }
}
