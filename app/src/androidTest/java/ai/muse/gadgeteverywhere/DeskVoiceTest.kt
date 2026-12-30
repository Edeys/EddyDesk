package ai.muse.gadgeteverywhere

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Isolated checks. No mic, cloud session or decision on a real request. */
@RunWith(AndroidJUnit4::class)
class DeskVoiceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private fun report(value: String) {
        Log.i("DeskVoiceCheck", value)
        runner.sendStatus(2, Bundle().apply { putString("stream", "\n$value\n") })
    }

    @Before fun separatePackage() {
        assumeTrue(app.packageName == "io.github.edeys.eddydesk.deskcheck")
    }

    @Test fun vietnameseSamplesUsingOnlyTestAudio() {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        val assets = runner.context.assets
        val files = assets.list("desk-voice-vi").orEmpty().filter { it.endsWith(".pcm") }
        assumeTrue(files.isNotEmpty() && SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
        assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO))
        val seen = mutableMapOf<String, ApprovalChoice?>()
        for (file in files) {
            val audio = assets.open("desk-voice-vi/$file").use { it.readBytes() }
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            val done = CountDownLatch(1)
            var sr: SpeechRecognizer? = null
            var result = "timeout"
            val name = file.substringBefore('.')
            runner.runOnMainSync {
                sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                sr!!.setRecognitionListener(object : FinalSpeechListener() {
                    override fun onResults(results: Bundle) {
                        val matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        seen[name] = ApprovalChoice.suggest(matches)
                        result = "choice=" + seen[name] + " candidates=" + matches.size
                        done.countDown()
                    }
                    override fun onError(error: Int) { result = "error=$error"; done.countDown() }
                })
                sr!!.startListening(approvalSpeechIntent()
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000))
            }
            val writer = kotlin.concurrent.thread {
                try {
                    android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use {
                        val samples = ByteArray(16000) + audio + ByteArray(64000)
                        for (pos in samples.indices step 640) {
                            it.write(samples, pos, minOf(640, samples.size - pos))
                            Thread.sleep(20)
                        }
                    }
                } catch (_: java.io.IOException) { }
            }
            done.await(8, TimeUnit.SECONDS)
            runner.runOnMainSync { sr?.destroy() }
            pipe[0].close()
            writer.join(1000)
            report("Local ASR $name $result")
        }
        assertEquals(files.size, seen.size)
        assertEquals(ApprovalChoice.ALLOW, seen["approve"])
        assertEquals(ApprovalChoice.DENY, seen["deny"])
        assertEquals(ApprovalChoice.DENY, seen["negated"])
        assertNull(seen["compound"])
    }

    @Test fun checksVietnameseBeforeOpeningTheMic() {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(app)) {
            report("On-device recognizer not present")
            return
        }
        val done = CountDownLatch(1)
        var sr: SpeechRecognizer? = null
        var result = "No support callback"
        runner.runOnMainSync {
            sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            sr!!.checkRecognitionSupport(intent, app.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) {
                    fun vi(tags: List<String>) = tags.any { it.substringBefore('-').equals("vi", true) }
                    result = "Vietnamese installed=${vi(support.installedOnDeviceLanguages)} " +
                        "available=${vi(support.supportedOnDeviceLanguages)} queued=${vi(support.pendingOnDeviceLanguages)}"
                    done.countDown()
                }
                override fun onError(error: Int) { result = "Support error $error"; done.countDown() }
            })
        }
        done.await(8, TimeUnit.SECONDS)
        runner.runOnMainSync { sr?.destroy() }
        report(result)
    }

    @Test fun deskSpeechInterruptsButShortSoundsDoNot() {
        val assets = runner.context.assets
        val files = assets.list("barge-vi").orEmpty().filter { it.endsWith(".pcm") }
        assumeTrue(files.isNotEmpty())
        assertEquals(8, files.size)
        Startup.ensurePython(app)
        val builtins = Python.getInstance().getModule("builtins")
        val scope = requireNotNull(builtins.callAttr("dict"))
        val samples = requireNotNull(builtins.callAttr("dict"))
        for (file in files) {
            val pcm = assets.open("barge-vi/$file").use { it.readBytes() }
            samples.callAttr("__setitem__", file, builtins.callAttr("bytes", pcm))
        }
        scope.callAttr("__setitem__", "samples", samples)
        val script = assets.open("barge-check.py").bufferedReader().use { it.readText() }
        builtins.callAttr("exec", script, scope)
        report("Barge-in " + scope.callAttr("__getitem__", "report"))
    }

    @Test fun heyEddyStartsOneSimulatedCallAndKeepsFirstSecond() {
        val assets = runner.context.assets
        assumeTrue("David-hey.pcm" in assets.list("desk-voice-lab").orEmpty())
        Startup.ensurePython(app)
        val builtins = Python.getInstance().getModule("builtins")
        val scope = requireNotNull(builtins.callAttr("dict"))
        val pcm = assets.open("desk-voice-lab/David-hey.pcm").use { it.readBytes() }
        scope.callAttr("__setitem__", "sample", builtins.callAttr("bytes", pcm))
        val script = assets.open("desk-wake-flow.py").bufferedReader().use { it.readText() }
        builtins.callAttr("exec", script, scope)
        report("Wake to simulated call " + scope.callAttr("__getitem__", "events"))
    }

    @Test fun wakeUsesTheEddyDetectorThroughChaquopy() {
        Startup.ensurePython(app)
        assertEquals("Hey Eddy", PythonWakeEngine.status().getString("phrase"))
        val wake = Python.getInstance().getModule("androidtv.wake")
        val detector = wake.callAttr("_create_detector", "high")!!
        try {
            val name = detector.get("__class__")!!.get("__name__").toString()
            report("Android wake detector $name")
            assertEquals("_SherpaDetector", name)
            repeat(10) { assertFalse(detector.callAttr("feed", ByteArray(1920))!!.toBoolean()) }
        } finally { detector.callAttr("close") }
    }

    @Test fun heyEddyAudioThroughTheNativeDetector() {
        val assets = runner.context.assets
        val files = assets.list("desk-voice-lab").orEmpty().filter { it.endsWith(".pcm") }
        assumeTrue("Optional local synthetic 24 kHz test corpus", files.isNotEmpty())
        val detector = requireNotNull(SherpaWakeDetector.create("high"))
        val hits = mutableListOf<String>()
        try {
            for (file in files) {
                detector.reset()
                val pcm = assets.open("desk-voice-lab/$file").use { it.readBytes() }
                val data = ByteArray(19_200) + pcm + ByteArray(52_800)
                for (i in data.indices step 1920) {
                    if (detector.feedPcm24k(data.copyOfRange(i, minOf(data.size, i + 1920)))) {
                        hits.add(file.substringBefore('.'))
                        break
                    }
                }
            }
        } finally { detector.close() }
        report("KWS samples=${files.size} detections=$hits")
        assertTrue(files.filter { it.endsWith("-hey.pcm") }.all { it.removeSuffix(".pcm") in hits })
        assertTrue("False trigger in $hits", hits.none { it.contains("-false") })
    }
}
