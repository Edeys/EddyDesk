package ai.muse.gadgeteverywhere

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** Silero VAD 6.2.1. Only the model is shared. Each reply has its own context and recurrent state. */
class BargeSpeechDetector {
    private val input = FloatArray(64 + 512)
    private val state = FloatArray(256)
    private var offset = 64

    private fun infer(): Float {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 576)).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { h ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16000)), longArrayOf()).use { sr ->
                    session.run(mapOf("input" to x, "state" to h, "sr" to sr)).use { result ->
                        (result[1] as OnnxTensor).floatBuffer.get(state)
                        return (result[0] as OnnxTensor).floatBuffer.get(0)
                    }
                }
            }
        }
    }

    /** Convert 40 ms of 24 kHz PCM16 into 16 kHz, carrying incomplete 32 ms windows forward. */
    fun score(pcm: ByteArray): Float {
        require(pcm.size == 1920)
        fun sample(i: Int) = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)).toFloat()
        var probability = 0f
        for (i in pcm.indices step 6) {
            val middle = sample(i + 2)
            input[offset++] = (2 * sample(i) + middle) / 98304f
            input[offset++] = (middle + 2 * sample(i + 4)) / 98304f
            if (offset == input.size) {
                probability = maxOf(probability, infer())
                input.copyInto(input, 0, 512, 576)
                offset = 64
            }
        }
        return probability
    }

    companion object {
        private val env by lazy { OrtEnvironment.getEnvironment() }
        private val session by lazy {
            val model = GadgetApplication.app.assets.open("silero_vad_16k_op15.onnx").use { it.readBytes() }
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                env.createSession(model, options)
            }
        }
    }
}
