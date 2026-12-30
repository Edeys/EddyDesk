package ai.muse.gadgeteverywhere

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * Offline open-vocabulary custom wake-word detector ("Hey Eddy" / "Hi Eddy" / "Okay Eddy" / "Hey Muse")
 * backed by Sherpa-ONNX Zipformer 3.3M int8 running locally on Pixel 4 (arm64-v8a).
 *
 * Called directly from Python's androidtv.wake via WakeWordInput so detections automatically keep
 * Meta SDK's 1-second pre-roll buffer and one-breath speech queuing.
 */
class SherpaWakeDetector private constructor(
    private val spotter: KeywordSpotter,
    private var stream: OnlineStream,
) {
    private val lock = Any()
    @Volatile private var closed = false
    private var floatBuf = FloatArray(0)
    private val rmsWindow = FloatArray(30) // ~1.2s of 40ms frames
    private var rmsIdx = 0

    /** Feed 24 kHz PCM16LE mono bytes directly (Sherpa-ONNX resamples 24k -> 16k in C++). Returns true on wake. */
    fun feedPcm24k(pcm: ByteArray): Boolean = synchronized(lock) {
        if (closed || pcm.size < 2) return false
        val count = pcm.size / 2
        if (floatBuf.size != count) floatBuf = FloatArray(count)
        var sumSq = 0.0
        for (i in 0 until count) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += sample.toDouble() * sample
            // Pixel 4 hardware VOIP_TX (VOICE_COMMUNICATION 48kHz + DSP NS) keeps silence around ~25 RMS
            // and normal desk speech around ~100..450 RMS (-9 dB headroom); 8.5x soft-clipped boost puts
            // calm Vietnamese wake words squarely in Sherpa-ONNX KWS's optimal dynamic range.
            floatBuf[i] = ((sample / 32768.0f) * 8.5f).coerceIn(-0.98f, 0.98f)
        }
        val rms = kotlin.math.sqrt(sumSq / count).toFloat()
        rmsWindow[rmsIdx] = rms
        rmsIdx = (rmsIdx + 1) % rmsWindow.size
        stream.acceptWaveform(floatBuf, 24000)
        var hit = false
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            val kw = spotter.getResult(stream).keyword
            if (kw.isNotEmpty()) {
                var peak = 0f
                for (v in rmsWindow) if (v > peak) peak = v
                spotter.reset(stream)
                if (peak < 55f) {
                    Log.i(TAG, "Ignored near-silent false wake: $kw (peakRms=${peak.toInt()})")
                    continue
                }
                Log.i(TAG, "Wake word detected: $kw (peakRms=${peak.toInt()})")
                hit = true
                break
            }
        }
        hit
    }

    fun reset() = synchronized(lock) {
        if (!closed) {
            rmsWindow.fill(0f)
            try { spotter.reset(stream) } catch (_: Exception) { }
        }
    }

    fun close() = synchronized(lock) {
        if (closed) return
        closed = true
        try { stream.release() } catch (_: Exception) { }
        try { spotter.release() } catch (_: Exception) { }
    }

    companion object {
        private const val TAG = "SherpaWake"

        @JvmStatic
        fun create(sensitivity: String): SherpaWakeDetector? = try {
            val app: Context = GadgetApplication.app
            val (score, threshold) = when (sensitivity) {
                "low" -> 1.85f to 0.22f
                "high" -> 2.35f to 0.14f
                else -> 2.15f to 0.17f
            }
            val modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "kws/encoder.int8.onnx",
                    decoder = "kws/decoder.onnx",
                    joiner = "kws/joiner.int8.onnx",
                ),
                tokens = "kws/tokens.txt",
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelType = "",
            )
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = modelConfig,
                maxActivePaths = 4,
                keywordsFile = "kws/keywords.txt",
                keywordsScore = score,
                keywordsThreshold = threshold,
                numTrailingBlanks = 1,
            )
            val spotter = KeywordSpotter(app.assets, config)
            val stream = spotter.createStream()
            Log.i(TAG, "Hey Eddy KWS ready (sensitivity=$sensitivity score=$score thr=$threshold)")
            SherpaWakeDetector(spotter, stream)
        } catch (e: Throwable) {
            Log.w(TAG, "Hey Eddy KWS init failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}
