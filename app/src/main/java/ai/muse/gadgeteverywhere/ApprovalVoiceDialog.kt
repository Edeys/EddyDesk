package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import android.view.View
import android.widget.Toast

/** One local listening turn, bound to the exact card that was tapped. */
internal class ApprovalVoiceDialog(
    private val host: Activity,
    private val card: RobotState.Approval,
) : FinalSpeechListener() {
    private val main = Handler(Looper.getMainLooper())
    private val owner = "approval-" + java.util.UUID.randomUUID()
    private var recognizer: SpeechRecognizer? = null
    private var closed = false
    private val dialog = AlertDialog.Builder(host)
        .setTitle("Đang chuẩn bị mic…")
        .setMessage(card.text)
        .setNegativeButton("Quay lại", null)
        .setPositiveButton("Xác nhận", null)
        .create()
    private val timeout = Runnable { fail("Hết giờ nghe. Anh bấm lại để nói nhé.") }
    private val checkCard: () -> Unit = { if (!valid()) close() }

    private fun valid() = !closed && !host.isFinishing && !host.isDestroyed &&
        !host.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        !CallSession.isActive() && card === RobotState.approval && !card.reviewOnly &&
        card.expiresAt > System.currentTimeMillis() &&
        (card.pcId.isEmpty() || PcApprovalBroker.isActive(card.pcId))

    fun show() {
        if (!valid()) return fail("Kiểm tra thẻ khi máy đã mở khóa và không có cuộc gọi.")
        if (!CallSession.permissionCheck(host)) return fail("Cần cấp quyền mic cho Eddy để trả lời bằng giọng nói.")
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(host)) {
            return fail("Máy chưa hỗ trợ nhận giọng tại chỗ. Anh dùng nút trên thẻ nhé.")
        }
        dialog.setOnDismissListener { close() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).visibility = View.GONE
        RobotState.observe(checkCard)
        CallSession.observe(checkCard)
        main.postDelayed(timeout, 12_000)
        WakeWord.pause(owner) { free ->
            if (!free || !valid()) return@pause fail("Mic đang bận hoặc thẻ đã thay đổi.")
            RobotState.stopApprovalSpeech()
            // Leave a short gap for the end of the spoken prompt.
            main.postDelayed({
                if (!valid()) return@postDelayed close()
                try {
                    val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(host)
                    recognizer = sr
                    sr.setRecognitionListener(this)
                    sr.startListening(approvalSpeechIntent())
                } catch (_: RuntimeException) {
                    fail("Không mở được bộ nhận giọng trên điện thoại.")
                }
            }, 250L)
        }
    }

    override fun onReadyForSpeech(params: Bundle?) {
        if (recognizer != null) dialog.setTitle("Nói “Duyệt một lần”, “Từ chối” hoặc “Giải thích thêm”")
    }

    override fun onError(error: Int) {
        if (recognizer == null) return
        fail(when (error) {
            12, 13 -> "Chưa có tiếng Việt ngoại tuyến. Anh dùng nút trên thẻ nhé."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic đang bận. Anh thử lại nhé."
            else -> "Chưa nghe rõ. Anh bấm lại để nói nhé."
        })
    }

    override fun onResults(results: Bundle) {
        if (recognizer == null) return
        releaseRecognizer()
        if (!valid()) return close()
        val matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        if (matches.firstOrNull()?.trim()?.lowercase()?.trimEnd('.', '?') in
            setOf("giải thích", "giải thích thêm", "đọc lại")) {
            dialog.setTitle("Chưa gửi quyết định")
            dialog.setMessage(card.text + "\n\n" + card.explanation)
            main.postDelayed({ close() }, minOf(15_000L, card.expiresAt - System.currentTimeMillis()))
            return
        }
        val choice = ApprovalChoice.suggest(matches) ?: return fail("Câu trả lời chưa rõ. Chưa gửi quyết định.")
        dialog.setTitle("Nghe được “" + matches.first().take(40) + "”")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            text = "Xác nhận " + choice.label.lowercase()
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (!valid() || !dialog.isShowing) return@setOnClickListener close()
                isEnabled = false
                close()
                RobotState.decide(host, card, choice == ApprovalChoice.ALLOW) { _, msg ->
                    Toast.makeText(host, msg, Toast.LENGTH_SHORT).show()
                }
            }
            visibility = View.VISIBLE
        }
        // The microphone is closed. Keep the wake listener paused only until the dialog closes.
        main.postDelayed({ close() }, minOf(15_000L, card.expiresAt - System.currentTimeMillis()))
    }

    private fun fail(message: String) {
        if (closed) return
        close()
        Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
    }

    private fun releaseRecognizer() {
        main.removeCallbacks(timeout)
        val old = recognizer
        recognizer = null
        old?.destroy()
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        RobotState.unobserve(checkCard)
        CallSession.unobserve(checkCard)
        releaseRecognizer()
        WakeWord.resume(owner)
        dialog.dismiss()
    }
}
