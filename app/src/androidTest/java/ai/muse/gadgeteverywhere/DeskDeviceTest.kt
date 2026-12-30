package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** No Muse credentials, live calls, app launches or clicks. Only enabled in the separate -PdeskCheck=true APK. */
@RunWith(AndroidJUnit4::class)
class DeskDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val id = UUID.randomUUID().toString()
    private val files = mutableListOf<File>()
    private var bridge: DeviceBridge? = null

    @Before fun start() {
        assumeTrue(app.packageName == "io.github.edeys.eddydesk.deskcheck")
        runner.runOnMainSync {
            check(DeviceBridge.current == null)
            bridge = DeviceBridge(app).also { it.updateState("""{"state":"connected"}""") }
        }
    }

    @After fun finish() {
        val testBridge = bridge ?: return
        runner.runOnMainSync {
            DeskReading.stopIfActive()
            testBridge.close()
        }
        runner.waitForIdleSync()
        files.forEach { it.delete() }
    }

    private fun article(mode: String = "read") = JSONObject().put("id", id).put("mode", mode)
        .put("title", "Bài thử có dấu").put("content", "Đoạn ngắn").put("selected", true)

    private fun silence(ms: Int): File = File(app.cacheDir, "$id.wav").also {
        it.writeBytes(Wav.encode(ByteArray(ms * 48), 24000))
        files.add(it)
    }

    private fun clip(file: File) = JSONObject().put("ok", true).put("path", file.absolutePath)

    private fun await(description: String, test: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 6000L
        while (!test() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(25)
        assertTrue("$description · " + DeskReading.current.state, test())
    }

    private fun state(value: String) = await(value) {
        DeskReading.current.id == id && DeskReading.current.state == value
    }

    @Test fun onlyCompletedBriefingsCountAsDeliveredAndDefaultToNoCall() {
        val original = AppSettings.read(app)
        val clean = JSONObject(original.toString()).apply { remove("last_morning_brief_date") }
        try {
            AppSettings.write(app, clean)
            val stopped = silence(6000)
            runner.runOnMainSync {
                bridge!!.playDailyBriefing(stopped.absolutePath, "Thử", "happy", "morning", false)
                bridge!!.media.stopVoiceClip()
            }
            assertFalse(RobotState.hasRunDailyBriefingToday(app, "morning"))
            val complete = silence(400)
            bridge!!.playDailyBriefing(complete.absolutePath, "Thử", "happy", "morning", false)
            await("Đọc hết bản tin") { RobotState.hasRunDailyBriefingToday(app, "morning") }
            assertFalse(CallSession.isActive())
        } finally {
            AppSettings.write(app, original)
        }
    }

    @Test fun linkTaskUsesTheWorkJournalAndSendsOnlyOnce() {
        val original = ChatClient.sender
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val link = "https://example.org/doc?a=1&b=2#notes"
        val body = JSONObject().put("id", id).put("mode", "task").put("url", link).put("note", "So sánh hai mục")
        try {
            ChatClient.sender = object : ChatSender by original {
                override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject {
                    messages.add(text)
                    return JSONObject().put("ok", true).put("response", JSONObject().put("message_id", id))
                        .put("reply", "Kết quả thử\n\n[usage] context_tokens=123 response_tokens=45 source=provider cost=unavailable")
                }
            }
            for (bad in listOf("file:///temp", "https://u:p@example.org", "https://a\nb", "", "javascript:foo")) {
                assertFalse(DeskReading.receive(app, body.put("url", bad)).getBoolean("ok"))
            }
            body.put("url", link)
            assertFalse(DeskReading.receive(app, JSONObject(body.toString()).put("id", "")).getBoolean("ok"))
            assertFalse(DeskReading.receive(app, body.put("content", "trang khác")).getBoolean("ok"))
            body.remove("content")
            val accepted = DeskReading.receive(app, body)
            assertTrue(accepted.getBoolean("accepted"))
            assertEquals("Đang gửi", accepted.getString("work_label"))
            val work = accepted.getString("work_id")
            await("Trả lời") { MuseWork.rows.any { it.id == work && it.state == "answered" && it.detail == "Kết quả thử" } }
            assertTrue(DeskReading.receive(app, body).getBoolean("duplicate"))
            assertFalse(DeskReading.receive(app, body.put("note","Việc khác")).getBoolean("ok"))
            assertTrue(messages.single().contains(link))
            assertTrue(messages.single().contains("So sánh hai mục"))
            assertFalse(MuseWork.rows.first { it.id == work }.title.contains("?a="))
            assertFalse(CallSession.isActive())
        } finally {
            ChatClient.sender = original
            runner.runOnMainSync { MuseWork.disconnect(clear = true) }
        }
    }

    @Test fun linkBatchValidatesBeforeSendingAndKeepsOrderAcrossRetries() {
        val original = ChatClient.sender
        val enabled = RobotState.eddyProactiveVoiceEnabled(app)
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        val lookups = java.util.concurrent.CopyOnWriteArrayList<String>()
        val urls = listOf("https://a.example/1", "https://b.example/2", "https://c.example/3")
        val body = JSONObject().put("mode", "task").put("note", "Tóm tắt").put("id", id)
        val release = CountDownLatch(1)
        try {
            runner.runOnMainSync { RobotState.setEddyProactiveVoiceEnabled(app, false) }
            ChatClient.sender = object : ChatSender by original {
                override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject {
                    val url = urls.single { text.contains(it) }
                    delivered.add(url)
                    if (url == urls.first()) release.await(5, TimeUnit.SECONDS)
                    if (url == urls.last()) return JSONObject().put("ok", true)
                        .put("response", JSONObject().put("message_id", "late-link"))
                    return JSONObject().put("ok", true).put("response", JSONObject().put("message_id", UUID.randomUUID().toString()))
                        .put("reply", "Đã nhận " + url.last())
                }
                override fun linkAnswer(parent: String): JSONObject {
                    lookups.add(parent)
                    return JSONObject().put("reply", "Câu trả lời trong Chat")
                }
            }
            fun batch(items: List<String>) = DeskReading.receive(app, body.put("urls", org.json.JSONArray(items)))
            assertFalse(batch(urls + "file:///bad").getBoolean("ok"))
            assertFalse(batch(urls + urls.first()).getBoolean("ok"))
            assertTrue(delivered.isEmpty())
            val accepted = batch(urls)
            assertTrue(accepted.getBoolean("accepted"))
            val ids = accepted.getJSONArray("work_ids")
            assertEquals(3, ids.length())
            await("First link only") { delivered.size == 1 }
            assertTrue(batch(urls).getBoolean("duplicate"))
            assertFalse(batch(urls.reversed()).getBoolean("ok"))
            assertTrue(DeskReading.control(ids.getString(1), "cancel_waiting").getBoolean("ok"))
            assertFalse(DeskReading.control(ids.getString(0), "cancel_waiting").getBoolean("ok"))
            assertEquals(1, delivered.size)
            release.countDown()
            await("Third link") { MuseWork.rows.any { it.id == ids.getString(2) && it.state == "answered" } }
            assertEquals(listOf(urls[0], urls[2]), delivered.toList())
            assertEquals(listOf("late-link"), lookups.toList())
            assertEquals("Câu trả lời trong Chat", MuseWork.rows.single { it.id == ids.getString(2) }.result)
            assertFalse(MuseWork.readingLink)
            assertFalse(CallSession.isActive())
        } finally {
            release.countDown()
            ChatClient.sender = original
            runner.runOnMainSync {
                MuseWork.disconnect(clear = true)
                RobotState.setEddyProactiveVoiceEnabled(app, enabled)
            }
        }
    }

    @Test fun offlineQueuePersistsBeforeReceiptAndVoiceTargetsTheRightPosition() {
        val original = ChatClient.sender
        val enabled = RobotState.eddyProactiveVoiceEnabled(app)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val urls = listOf("https://a.example/private-path", "https://b.example/second")
        val body = JSONObject().put("mode", "task").put("note", "Tóm tắt").put("id", id)
            .put("urls", org.json.JSONArray(urls))
        try {
            ChatClient.sender = object : ChatSender by original {
                override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject {
                    val url = urls.single { text.contains(it) }
                    seen.add(url)
                    return JSONObject().put("ok", true).put("response", JSONObject().put("message_id", UUID.randomUUID().toString()))
                        .put("reply", if (url == urls.first()) "Bài đầu" else "Bài tiếp theo. ".repeat(75))
                }
            }
            runner.runOnMainSync {
                RobotState.setEddyProactiveVoiceEnabled(app, false)
                bridge!!.updateState("""{"state":"disconnected"}""")
            }
            runner.waitForIdleSync()
            val receipt = DeskReading.receive(app, body)
            assertTrue(receipt.toString(), receipt.optBoolean("accepted"))
            val ids = receipt.getJSONArray("work_ids")
            val stored = app.getSharedPreferences("muse_work", 0).getString("recent", "[]")
            val restored = WorkJournal().apply { restore(org.json.JSONArray(stored)) }
            assertTrue(restored.find(ids.getString(0))!!.queuedPrompt.contains(urls.first()))
            assertEquals("queued", restored.find(ids.getString(1))!!.state)
            assertFalse(MuseWork.history(null).toString().contains("private-path"))
            assertTrue(seen.isEmpty())
            assertFalse(JSONObject(bridge!!.invoke("desk.link_playback", """{"action":"skip"}""")).getBoolean("ok"))
            runner.runOnMainSync {
                MuseWork.voiceLink(JSONObject("""{"action":"skip","position":1}"""), true)
                bridge!!.updateState("""{"state":"connected"}""")
            }
            await("Both delivered") { MuseWork.rows.count { it.batch == ids.getString(0) && it.state == "answered" } == 2 }
            assertEquals(urls, seen.toList())
            assertTrue(DeskReading.receive(app, body).optBoolean("duplicate"))
            assertFalse(MuseWork.rows.any { it.queuedPrompt.contains("private-path") })
            val second = MuseWork.history(ids.getString(1)).getString("result")
            assertTrue(second.startsWith("Bài tiếp"))
            runner.runOnMainSync {
                fun voice(action: String) = MuseWork.voiceLink(JSONObject().put("action", action).put("position", 2), true)
                assertTrue(voice("replay").getString("text").length < second.length)
                assertTrue(voice("full").getString("text").endsWith(second))
                assertTrue(voice("detail").getString("text").endsWith(second))
                MuseWork.voiceLink(JSONObject("""{"action":"replay","position":1}"""), true)
                val followup = MuseWork.voiceLink(JSONObject("""{"action":"full"}"""), true)
                assertEquals(ids.getString(0), followup.getString("id"))
                assertTrue(runCatching { voice("cancel") }.isFailure)
            }
            assertEquals(2, seen.size)
        } finally {
            ChatClient.sender = original
            runner.runOnMainSync {
                MuseWork.disconnect(clear = true)
                RobotState.setEddyProactiveVoiceEnabled(app, enabled)
            }
        }
    }

    @Test fun reconnectResumesLookupButNeverResendsAnAcknowledgedLink() {
        val original = ChatClient.sender
        val enabled = RobotState.eddyProactiveVoiceEnabled(app)
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val queries = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            runner.runOnMainSync { RobotState.setEddyProactiveVoiceEnabled(app, false) }
            ChatClient.sender = object : ChatSender by original {
                override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject {
                    sent.incrementAndGet()
                    return JSONObject().put("ok", true).put("response", JSONObject().put("message_id", id))
                }
                override fun linkAnswer(parent: String): JSONObject {
                    queries.add(parent)
                    if (queries.size == 1) {
                        bridge!!.updateState("""{"state":"disconnected"}""")
                        return JSONObject().put("match", "offline")
                    }
                    return JSONObject().put("reply", "Kết quả thử")
                }
            }
            val request = JSONObject().put("id", id).put("mode", "task").put("note", "").put("url", "https://offline.example/test")
            assertTrue(DeskReading.receive(app, request).getBoolean("accepted"))
            await("Paused lookup") { MuseWork.rows.any { it.parent == id && it.voice.startsWith("Chờ nối lại") } }
            val stored = app.getSharedPreferences("muse_work", 0).getString("awaitingReply", "")
            assertEquals(MuseWork.rows.single { it.parent == id }.id, stored)
            bridge!!.updateState("""{"state":"connected"}""")
            await("Lookup after reconnect") { MuseWork.rows.any { it.parent == id && it.result == "Kết quả thử" } }
            assertEquals(1, sent.get())
            assertEquals(listOf(id, id), queries.toList())
        } finally {
            ChatClient.sender = original
            runner.runOnMainSync {
                MuseWork.disconnect(clear = true)
                RobotState.setEddyProactiveVoiceEnabled(app, enabled)
            }
        }
    }

    @Test fun oledShortcutsOnlyDispatchFromTheVisibleState() {
        val before = RobotState.mood
        val bitmap = android.graphics.Bitmap.createBitmap(2280, 1080, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            lateinit var view: RobotFaceView
            runner.runOnMainSync { view = RobotFaceView(app) }
            val canvas = android.graphics.Canvas(bitmap)
            for ((w, h) in listOf(2280 to 1080, 1280 to 720)) {
                RobotState.setFace(RobotState.Mood.IDLE, "", ttlMs = 0L)
                runner.runOnMainSync {
                    view.layout(0, 0, w, h)
                    view.draw(canvas)
                    assertEquals("open", view.shortcutAt(w*.60f,h*.765f))
                    assertEquals("notices", view.shortcutAt(w*.735f,h*.765f))
                    assertEquals("saved", view.shortcutAt(w*.87f,h*.765f))
                    assertEquals("call", view.shortcutAt(w*.60f,h*.58f))
                    assertNull(view.shortcutAt(w*.26f,h*.48f))
                    view.contentBottom = h * 2 / 3
                    view.draw(canvas)
                    assertNull(view.shortcutAt(w*.60f,h*.765f))
                    assertNull(view.shortcutAt(w*.60f,h*.58f))
                    view.contentBottom = 0
                }
                RobotState.setFace(RobotState.Mood.SLEEP, "", ttlMs = 0L)
                runner.runOnMainSync {
                    view.draw(canvas)
                    assertNull(view.shortcutAt(w*.60f,h*.765f))
                    assertNull(view.shortcutAt(w*.60f,h*.58f))
                }
            }
        } finally {
            RobotState.setFace(before, "", ttlMs = 0L)
            bitmap.recycle()
        }
    }

    @Test fun lateAnswerOnlyMatchesTheAcknowledgedLinkOnce() {
        val log = WorkJournal()
        log.put(MuseJob("a", "site", "sending", 1, linkKey = "x"))
        log.receipt("a", "u", 2)
        assertNull(log.lateAnswer("another", "foreign", 3))
        assertEquals("correct", log.lateAnswer("u", "correct", 4)?.result)
        assertNull(log.lateAnswer("u", "duplicate", 5))
        assertEquals("correct", log.find("a")?.result)
        log.put(MuseJob("b", "site", "queued", 1, linkKey = "y"))
        log.restore(org.json.JSONArray(log.recent().map { it.json() }))
        assertEquals("unsent", log.find("b")?.state)
    }

    @Test fun aPcSenderOmittingTheModeCanOnlyRequestASummary() {
        val request = article().apply { remove("mode") }
        val file = silence(400)
        val response = DeskReading.receive(app, request) { _, body ->
            check(body.getString("mode") == "read")
            clip(file)
        }
        assertTrue(response.getBoolean("accepted"))
        state("completed")
        assertFalse(CallSession.isActive())
    }

    @Test fun playerSupportsTheFourControlsAndRejectsStaleIds() {
        val file = silence(8000)
        assertTrue(DeskReading.receive(app, article()) { _, body ->
            check(body.getBoolean("selected"))
            clip(file)
        }.getBoolean("accepted"))
        state("playing")
        assertTrue(DeskReading.receive(app, article()) { _, _ -> error("duplicate") }.getBoolean("duplicate"))
        assertFalse(DeskReading.receive(app, article().put("content","Khác")) { _, _ -> error("conflict") }.getBoolean("ok"))
        assertFalse(DeskReading.control("another", "stop").getBoolean("ok"))
        assertTrue(DeskReading.control(id, "pause").getBoolean("ok"))
        state("paused")
        assertTrue(DeskReading.control(id, "resume").getBoolean("ok"))
        state("playing")
        DeskReading.control(id, "pause")
        state("paused")
        assertTrue(DeskReading.control(id, "replay").getBoolean("ok"))
        state("playing")
        assertTrue(DeskReading.control(id, "stop").getBoolean("ok"))
        state("stopped")
        assertFalse(file.exists())
        assertFalse(CallSession.isActive())
    }

    @Test fun naturalEndDoesNotStartACallInReadMode() {
        val file = silence(700)
        DeskReading.receive(app, article()) { _, _ -> clip(file) }
        state("completed")
        assertFalse(file.exists())
        assertFalse(CallSession.isActive())
    }

    @Test fun cancellingBeforeAudioArrivesDiscardsTheFile() {
        val file = silence(400)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        DeskReading.receive(app, article("call")) { _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            clip(file)
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        DeskReading.control(id, "stop")
        release.countDown()
        await("cleanup") { !file.exists() }
        state("stopped")
        assertFalse(CallSession.isActive())
    }

    @Test fun pauseForApprovalRequiresManualResume() {
        val file = silence(8000)
        DeskReading.receive(app, article()) { _, _ -> clip(file) }
        state("playing")
        val req = JSONObject().put("id", id).put("summary", "Thử tạm dừng").put("silent", true)
        assertEquals("pending", PcApprovalBroker.request(req).getString("status"))
        try {
            state("paused")
            assertFalse(DeskReading.control(id, "resume").getBoolean("ok"))
        } finally {
            PcApprovalBroker.cancel(id)
        }
        await("dismissed") { !RobotState.approvalPending }
        state("paused")
        DeskReading.control(id, "resume")
        state("playing")
    }

    @Test fun invalidAudioNeverEnablesMicrophone() {
        val file = silence(1).apply { writeText("not audio") }
        DeskReading.receive(app, article("call")) { _, _ -> clip(file) }
        state("error")
        assertFalse(file.exists())
        assertFalse(CallSession.isActive())
    }

    @Test fun approvalArrivingAfterPlaybackCancelsCallHandoff() {
        val file = silence(650)
        DeskReading.receive(app, article("call")) { _, _ -> clip(file) }
        state("handoff")
        try {
            PcApprovalBroker.request(JSONObject().put("id", id).put("summary", "Kiểm tra").put("silent", true))
            state("stopped")
            SystemClock.sleep(1700)
            assertFalse(CallSession.isActive())
        } finally {
            PcApprovalBroker.cancel(id)
            await("dismissed") { !RobotState.approvalPending }
        }
    }

    @Test fun onlyTheOnscreenCardCanReceiveDecisions() {
        val first = JSONObject().put("id", id).put("summary", "Thẻ đầu").put("silent", true)
        val next = JSONObject().put("id", id + "b").put("summary", "Thẻ sau").put("silent", true)
        try {
            PcApprovalBroker.request(first)
            await("first") { RobotState.approvalPcId == id }
            val original = RobotState.approval!!
            assertTrue(PcApprovalBroker.request(first).getBoolean("duplicate"))
            assertFalse(PcApprovalBroker.request(first.put("summary", "Đã thay đổi")).getBoolean("ok"))
            assertTrue(PcApprovalBroker.request(next).getBoolean("queued"))
            runner.runOnMainSync {
                assertFalse(PcApprovalBroker.resolveFromPixel(id + "b", true).getBoolean("ok"))
                assertTrue(PcApprovalBroker.resolveFromPixel(id, false).getBoolean("ok"))
            }
            assertEquals("denied", PcApprovalBroker.status(id, 0).getString("status"))
            await("second") { RobotState.approvalPcId == id + "b" }
            runner.runOnMainSync {
                RobotState.clearBanner(original)
                assertFalse(PcApprovalBroker.resolveFromPixel(id, true).getBoolean("ok"))
            }
            runner.waitForIdleSync()
            assertEquals(id + "b", RobotState.approvalPcId)
            runner.runOnMainSync {
                assertTrue(PcApprovalBroker.resolveFromPixel(id + "b", true).getBoolean("ok"))
            }
            assertEquals("approved", PcApprovalBroker.status(id + "b", 0).getString("status"))
        } finally {
            PcApprovalBroker.cancel(id)
            PcApprovalBroker.cancel(id + "b")
            await("dismissed") { !RobotState.approvalPending }
        }
    }

    @Test fun savedArticleSurvivesOfflineAndIsNotPartOfCloudReports() {
        bridge!!.updateState("""{"state":"disconnected"}""")
        val saved = article("save").put("note", "Đọc số liệu").put("url", "https://example.org/bai")
        val key = "pc_$id"
        try {
            assertEquals("saved", DeskReading.receive(app, saved) { _, _ -> error("local only") }.getString("state"))
            val original = DeskBoardStore.listTasks(app, "saved").single { it.id == key }
            assertFalse(DeskBoardStore.listTasks(app, "open").any { it.id == key })
            assertTrue(original.article!!.selected)
            assertTrue(original.displayDetail().contains("Đoạn ngắn"))
            assertFalse(DeskBoardStore.tasksToJson(app).toString().contains(key))
            assertFalse(DeskReading.receive(app, article("save").put("content", "Khác")).getBoolean("ok"))
            assertTrue(DeskBoardStore.setTaskStatus(app, key, "done"))
            DeskReading.receive(app, saved)
            assertFalse(DeskBoardStore.listTasks(app, "open").any { it.id == key })
            val db = JSONObject(File(app.filesDir, "desk_board.json").readText()).getJSONArray("tasks")
            val record = (0 until db.length()).map { db.getJSONObject(it) }.single { it.getString("id") == key }
            assertEquals("done", record.getString("status"))
            assertEquals("Đọc số liệu", record.getJSONObject("article").getString("note"))
        } finally {
            DeskBoardStore.deleteTask(app, key)
        }
    }

    @Test fun pickerOnlyExposesTitlesAndChecksTheSelectedRevisionBeforePlaying() {
        val saved = article("save").put("note", "Riêng tư").put("url", "https://example.org/private")
        val key = "pc_$id"
        try {
            assertTrue(DeskReading.receive(app, saved).getBoolean("accepted"))
            val rows = DeskReading.savedTitles(app).getJSONArray("items")
            val row = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getString("id") == key }
            assertTrue(row.getString("title").contains("Bài thử"))
            assertFalse(row.toString().contains("Đoạn ngắn"))
            assertFalse(row.toString().contains("Riêng tư"))
            assertFalse(row.toString().contains("private"))
            val start = JSONObject().put("id", id).put("mode", "read").put("saved_id", key)
            assertFalse(DeskReading.receive(app, start).getBoolean("ok"))
            start.put("saved_at", row.getLong("updated_at"))
            val file = silence(400)
            val result = DeskReading.receive(app, start) { _, body ->
                check(body.getString("content") == "Đoạn ngắn")
                check(body.getString("note") == "Riêng tư")
                check(body.getBoolean("selected"))
                clip(file)
            }
            assertTrue(result.getBoolean("accepted"))
            state("completed")
            assertFalse(CallSession.isActive())
            DeskBoardStore.setTaskStatus(app, key, "done")
            start.put("id", id + "new")
            assertFalse(DeskReading.receive(app, start) { _, _ -> error("stale") }.getBoolean("ok"))
            assertFalse(DeskReading.savedTitles(app).toString().contains(key))
        } finally {
            DeskBoardStore.deleteTask(app, key)
        }
    }

    @Test fun aNewApprovalCannotBeAcceptedFromAnOldTapOrTruncatedPrompt() {
        val request = JSONObject().put("id", id).put("silent", true)
        try {
            for (summary in listOf("", "Đọc " + "a".repeat(300), "Xác nhận thanh toán", "Đã duyệt lệnh tải tệp", "Always allow access")) {
                assertFalse(PcApprovalBroker.request(request.put("summary", summary)).getBoolean("ok"))
            }
            assertFalse(RobotState.approvalPending)
        } finally {
            PcApprovalBroker.cancel(id)
        }
    }

    @Test fun receiptsAreNotProgressAndEarlyEventsAreMatchedById() {
        val log = WorkJournal()
        val first = log.begin("Đọc báo cáo", 1)!!
        assertNull(log.begin(first.title, 2))
        log.accept(JSONObject("""{"parent":"u1","status":"running"}"""), 3)
        log.receipt(first.id, "u1", 4)
        assertTrue(log.find(first.id)!!.running)
        val second = log.begin("Kiểm tra lịch", 5)!!
        log.receipt(second.id, "u2", 6)
        assertEquals("sent", log.find(second.id)!!.state)
        assertFalse(log.find(second.id)!!.running)
        assertNull(log.accept(JSONObject("""{"parent":"other","status":"completed"}"""), 7))
        assertEquals(2, log.recent().size)
        log.accept(JSONObject("""{"task":"t","parent":"u1","status":"running"}"""), 7)
        log.accept(JSONObject("""{"task":"t","kind":"work_detail","detail":"Kết quả mẫu"}"""), 7)
        val done = JSONObject("""{"parent":"u1","status":"completed","seq":4}""")
        assertEquals(first.id, log.accept(done, 8)?.id)
        assertEquals("Kết quả mẫu", log.find(first.id)?.detail)
        assertNull(log.accept(done, 9))
        log.accept(JSONObject("""{"parent":"u1","status":"running"}"""), 10)
        assertTrue(log.find(first.id)!!.terminal)
        val lost = log.begin("Mất mạng", 11)!!
        log.receipt(lost.id, null, 12)
        assertEquals("unknown", log.find(lost.id)?.state)
    }

    @Test fun plainAnswerDoesNotInventWorkCompletion() {
        val log = WorkJournal()
        val job = log.begin("Tính 137 × 23", 1)!!
        log.receipt(job.id, "px47", 2)
        val res = JSONObject("""{"ok":true,"response":{"message_id":"px47"},"reply":"PX47 3151"}""")
        assertNull(log.answer(job.id, res.put("partial", true), 3))
        val answer = log.answer(job.id, res.put("partial", false), 4)!!
        assertEquals("answered", answer.state)
        assertEquals("PX47 3151", answer.detail)
        assertFalse(answer.terminal)
        log.accept(JSONObject("""{"parent":"px47","task":"t","status":"running"}"""), 5)
        assertTrue(log.find(job.id)!!.running)
        assertNull(log.answer(job.id, res, 6))
        assertTrue(log.find(job.id)!!.running)
    }

    @Test fun restartDoesNotInventWorkOrReplayResults() {
        val log = WorkJournal()
        fun update(id: String, status: String, seq: Int, replay: Boolean = false) =
            log.accept(JSONObject().put("task", id).put("status", status).put("seq", seq)
                .put("title", "Cùng tên").put("replay", replay), seq.toLong())
        update("old", "running", 1, true)
        assertTrue(log.recent().isEmpty())
        update("a", "running", 3)
        update("b", "running", 4)
        update("a", "completed", 2)
        assertEquals(2, log.recent().count { it.running })
        log.restore(org.json.JSONArray(log.recent().map { it.json() }))
        assertFalse(log.recent().any { it.running })
        assertNull(update("a", "failed", 5, true))
        assertEquals("failed", log.recent().single { it.task == "a" }.state)
        update("b", "running", 6)
        assertEquals("cancelled", update("b", "canceled", 7)?.state)
        assertNull(update("b", "completed", 8))
        assertFalse(RobotState.approvalPending)
    }

    @Test fun workEventsNeverCreateAnApprovalOrSendCommands() {
        try {
            bridge!!.onProactiveEvent("""{"kind":"work","task":"test","status":"running","title":"Cần anh duyệt"}""")
            runner.waitForIdleSync()
            val snapshot = JSONObject(bridge!!.invoke("desk.work_status", "{}")).getJSONObject("payload")
            assertFalse(snapshot.getBoolean("approval_visible"))
            assertTrue(snapshot.getJSONArray("jobs").length() > 0)
            assertFalse(JSONObject(bridge!!.invoke("desk.work_request", """{"id":"missing","action":"stop"}""")).getBoolean("ok"))
            bridge!!.workStreamEnded()
            runner.waitForIdleSync()
            assertFalse(MuseWork.rows.any { it.running })
        } finally { runner.runOnMainSync { MuseWork.disconnect(clear = true) } }
    }

    @Test fun chatStatusAndFacialExpressionsCannotInventAnApproval() {
        val question = "Anh duyệt việc nào vậy? Anh nói rõ tên việc, em làm luôn."
        val event = JSONObject().put("message_id", id).put("text", question)
            .put("approval_hint", true).put("actionable", true)
        for (kind in listOf("approval", "reply")) {
            RobotState.handleProactiveJson(app, event.put("kind", kind).toString())
        }
        val face = JSONObject().put("mood", "approval").put("subtitle", question).put("approval", true)
        val result = JSONObject(bridge!!.invoke("robot.face", face.toString()))
        assertEquals("ignored", result.getJSONObject("payload").getString("state"))
        RobotState.showApproval(app, "Muse", question)
        runner.waitForIdleSync()
        assertFalse(RobotState.approvalPending)
        assertFalse(DeskBoardStore.listTasks(app, "notices").any { it.id == "msg_$id" })
    }

    @Test fun notificationNeedsTwoLiveDistinctActionsFromItsOwner() {
        fun intent(code: Int) = PendingIntent.getBroadcast(app, code, Intent(id).setPackage(app.packageName),
            PendingIntent.FLAG_IMMUTABLE)
        val yes = intent(1)
        val no = intent(2)
        try {
            fun parse(body: String, vararg choices: Pair<String, PendingIntent>, age: Long = 0,
                      owner: String = app.packageName): RobotNotificationListener.MuseAlert? {
                val builder = Notification.Builder(app, "aura_action_required")
                    .setContentTitle("Cần anh duyệt").setContentText(body)
                for ((label, pi) in choices) builder.addAction(Notification.Action.Builder(null, label, pi).build())
                return RobotNotificationListener.parseActions(id, System.currentTimeMillis() - age, builder.build(), owner)
            }
            val allow = "Allow once" to yes
            val deny = "Từ chối" to no
            val task = "Đọc báo cáo ngày mai"
            assertNull(parse("Anh duyệt việc nào vậy?"))
            assertNull(parse(task, allow))
            assertNull(parse(task, allow, "Deny" to yes))
            assertNull(parse(task, allow, deny, "Always allow" to yes))
            assertNull(parse(task, allow, deny, owner = RobotState.OFFICIAL_MUSE_PACKAGE))
            assertNull(parse(task, allow, deny, age = RobotNotificationListener.APPROVAL_TTL_MS))
            assertNull(parse("Đã duyệt lệnh", allow, deny))
            assertNull(parse("", allow, deny))
            val alert = parse(task, deny, allow)!!
            assertEquals(task, alert.text)
            assertEquals(yes, alert.approveIntent)
            assertEquals(no, alert.denyIntent)
            RobotState.onMuseNotificationApproval(app, alert)
            runner.waitForIdleSync()
            assertFalse(RobotState.approvalPending) // A parsed copy is not a posted notification.
        } finally {
            yes.cancel()
            no.cancel()
        }
    }

    @Test fun shortNoticesArrivingDuringAudioStayAvailableAfterPlayback() {
        val file = silence(6500)
        val key = "msg_$id"
        try {
            DeskReading.receive(app, article()) { _, _ -> clip(file) }
            state("playing")
            val event = JSONObject().put("kind", "reply").put("message_id", id)
                .put("actionable", true).put("text", "Đến giờ họp.")
            RobotState.handleProactiveJson(app, event.toString())
            runner.waitForIdleSync()
            assertEquals("playing", DeskReading.current.state)
            assertTrue(DeskBoardStore.listTasks(app, "notices").any { it.id == key })
            assertFalse(DeskBoardStore.listTasks(app, "open").any { it.id == key })
            assertTrue(DeskReading.status(app).optInt("new_notices") > 0)
            assertFalse(DeskReading.status(app).toString().contains("Đến giờ họp"))
        } finally {
            DeskBoardStore.deleteTask(app, key)
        }
    }
}
