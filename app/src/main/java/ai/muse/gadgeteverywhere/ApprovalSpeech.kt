package ai.muse.gadgeteverywhere

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent

internal fun approvalSpeechIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)

internal abstract class FinalSpeechListener : RecognitionListener {
    private var segment: Bundle? = null
    private var count = 0

    override fun onSegmentResults(segmentResults: Bundle) {
        count++
        segment = segmentResults
    }

    override fun onEndOfSegmentedSession() {
        val single = segment
        if (count == 1 && single != null) onResults(single)
        else onError(android.speech.SpeechRecognizer.ERROR_NO_MATCH)
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onPartialResults(partialResults: Bundle?) {}
    override fun onEvent(eventType: Int, params: Bundle?) {}
}
