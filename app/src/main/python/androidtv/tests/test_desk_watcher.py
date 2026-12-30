"""Run the actual subscription loop against synthetic events, with no live account."""
import asyncio
import json
from types import SimpleNamespace

from androidtv import proactive


def test_default_pc_reading_and_briefings_never_promise_or_force_a_mic(monkeypatch):
    from androidtv import service
    prompts, audio = [], []
    native = SimpleNamespace(
        playDailyBriefing=lambda *args: audio.append(("daily", *args)),
        playEddyVoice=lambda *args: audio.append(("speak", *args)),
        playEddyVoiceThenCall=lambda *args: audio.append(("call", *args)),
    )

    async def prepare(session, prompt, **kwargs):
        prompts.append(prompt)
        return b"mp3", "Thông tin", "ok"

    svc = SimpleNamespace(executor=SimpleNamespace(native=native))
    monkeypatch.setattr(service, "with_service", lambda fn, **k: asyncio.run(fn(svc, None)))
    monkeypatch.setattr(proactive, "_send_voice_turn", prepare)
    monkeypatch.setattr(proactive, "_write_temp_mp3", lambda b: "synthetic.mp3")
    monkeypatch.setattr(proactive, "_suppress_watch_speech_until", 0)
    monkeypatch.setattr(proactive, "_last_spoken_at", 0)
    result = json.loads(proactive.receive_pc_push("", "Thử", "Một dòng"))
    assert result["mode"] == "read"
    for kind in ("morning", "evening"):
        assert json.loads(proactive.daily_briefing(kind, "Kiểm tra lịch"))["spoken"]
        assert audio[-1][0] == "daily" and audio[-1][-2:] == (kind, False)
    assert json.loads(proactive.proactive_checkin("manual", "Kiểm tra lịch"))["spoken"]
    assert audio[-1][0] == "speak"
    assert not any("micro sẽ tự mở" in text or "hỏi anh việc nào" in text for text in prompts)
    assert json.loads(proactive.daily_briefing("evening", "", True))["spoken"]
    assert audio[-1][-2:] == ("evening", True)
    assert json.loads(proactive.proactive_checkin("manual", "", True))["spoken"]
    assert audio[-1][0] == "call"
    assert all("Không hỏi xin duyệt" in text for text in prompts[1:])
    assert all("hoặc chờ duyệt hôm nay" not in text for text in prompts)


def test_failed_daily_briefing_does_not_start_playback(monkeypatch):
    from androidtv import service
    calls = []
    native = SimpleNamespace(playDailyBriefing=lambda *args: calls.append(args))
    svc = SimpleNamespace(executor=SimpleNamespace(native=native))

    async def prepare(*args, **kwargs):
        return None, "Bản tin bằng chữ", "no_audio"

    monkeypatch.setattr(service, "with_service", lambda fn, **k: asyncio.run(fn(svc, None)))
    monkeypatch.setattr(proactive, "_send_voice_turn", prepare)
    monkeypatch.setattr(proactive, "_suppress_watch_speech_until", 0)
    result = json.loads(proactive.daily_briefing("morning", "", True))
    assert not result["spoken"] and result["summary"] == "Bản tin bằng chữ"
    assert calls == []


def event(name, **payload):
    return dict(type="event", event=name, payload=payload)


def test_no_main_chat_subscription_when_no_android_display_or_audio_is_attached():
    async def run():
        stop = asyncio.Event()
        service = SimpleNamespace(_stop=stop, _routable=lambda: None)
        await asyncio.wait_for(proactive.watch_proactive(service, SimpleNamespace(native=None)), 0.25)
    asyncio.run(run())


def test_announcement_without_audio_never_falls_through_to_a_live_mic(monkeypatch):
    from androidtv.runtime import Runtime

    queued = []
    runtime = SimpleNamespace(_custom_admitted={}, native_call=lambda cmd, data: queued.append((cmd, data)))
    monkeypatch.setattr(proactive, "announce_sync", lambda *a, **k: '{"ok":false,"mode":"muted_or_busy"}')
    result = Runtime._run(runtime, "robot.announce", {"text": "Nhắc giờ họp", "open_call": True}, None)
    assert [data["open_call"] for _, data in queued] == [False]
    assert not result["payload"]["ok"]
    assert result["payload"]["mode"] == "muted_or_busy"


def test_a_long_or_sensitive_proposal_never_becomes_a_short_yes_no_card(monkeypatch):
    delivered, _ = observe(monkeypatch, [
        event("message.assistant", message_id="long1",
              display_text="Anh duyệt lệnh này nhé? " + ("Chi tiết. " * 85) + "Thanh toán.",
              quick_replies=["Đồng ý", "Không"]),
        event("message.assistant", message_id="payment1",
              display_text="Anh duyệt lệnh thanh toán này nhé?", quick_replies=["Đồng ý", "Không"]),
    ])
    assert delivered == []


def test_question_about_approval_is_silent_even_during_a_call(monkeypatch):
    question = "Anh duyệt việc nào vậy? Anh nói rõ tên việc, em làm luôn."
    assert observe(monkeypatch, [
        event("agent.status", activity_code="speaking", activity_text=question),
        event("message.assistant", message_id="a1", display_text=question),
        event("message.assistant", message_id="a2", display_text="Cần anh duyệt lệnh gửi thư.",
              quick_replies=["Đồng ý", "Không"]),
        event("task.status", status="needs_approval"),
    ]) == ([], [])


def test_short_third_option_cannot_collapse_to_two_buttons(monkeypatch):
    delivered, _ = observe(monkeypatch, [
        event("message.assistant", message_id="short3", display_text="Anh duyệt lệnh này nhé?",
              quick_replies=["Đồng ý", "Không", "…"]),
        event("message.assistant", message_id="unknown3", display_text="Anh duyệt lệnh này nhé?",
              options=["Đồng ý", "Không", {"key": "unknown"}]),
    ])
    assert delivered == []


def observe(monkeypatch, events, warm=False):
    delivered, spoken = [], []
    monkeypatch.setattr(proactive, "WARMUP_S", 60 if warm else 0)
    monkeypatch.setattr(proactive, "_suppress_watch_speech_until", 0)

    async def speak(session, runtime, message, **options):
        spoken.append((message, options))

    monkeypatch.setattr(proactive, "speak_as_eddy", speak)
    native = SimpleNamespace(onProactiveEvent=lambda data: delivered.append(json.loads(data)),
                             shouldAutoOpenCall=lambda: True)

    async def run():
        stop = asyncio.Event()

        async def subscribe(session_id, *, opened):
            opened.set()
            for entry in events:
                yield entry
            stop.set()

        session = SimpleNamespace(subscribe_chat=subscribe)
        service = SimpleNamespace(_stop=stop, _current=session, _routable=lambda: session)
        await asyncio.wait_for(proactive.watch_proactive(service, SimpleNamespace(native=native)), 2)
        await asyncio.sleep(0)

    asyncio.run(run())
    return delivered, spoken


def test_do_not_reannounce_a_pc_reply_even_if_its_content_sounds_like_a_reminder(monkeypatch):
    delivered, spoken = observe(monkeypatch, [
        event("message.user", message_id="user1", display_text="[Bài gửi từ máy tính] Chỉ đọc đoạn này"),
        event("delta.message_start", message_id="article1", reply_to_message_id="user1"),
        event("message.user", message_id="user2", content="Khác"),
        event("delta.message_done", message_id="article1", display_text="Đến giờ họp chưa anh?"),
        event("message.assistant", id="assistant-msg-article1", display_text="Đến giờ họp chưa anh?"),
        event("message.assistant", message_id="other", reply_to_message_id="user2",
              display_text="Nhắc anh ra đón khách lúc 8 giờ."),
    ])
    assert [x["message_id"] for x in delivered if x["kind"] == "reply"] == ["other"]
    assert [opts["message_id"] for _, opts in spoken] == ["other"]


def test_late_link_answer_keeps_its_parent_across_deltas_and_does_not_become_a_notice(monkeypatch):
    rows = [
        event("message.user", message_id="work-u", display_text="[Eddy link] Test"),
        event("delta.message_start", message_id="link-answer", reply_to_message_id="work-u"),
        event("delta.text_append", message_id="link-answer", text="Nhắc anh đón khách."),
        event("delta.message_done", message_id="link-answer"),
        event("message.assistant", message_id="link-answer", reply_to_message_id="work-u",
              display_text="Nhắc anh đón khách."),
        event("message.assistant", message_id="unrelated", reply_to_message_id="other",
              display_text="Không liên quan."),
    ]
    delivered, spoken = observe(monkeypatch, rows)
    assert not spoken
    assert [(e["kind"], e["parent"], e["detail"]) for e in delivered] == [
        ("work_answer", "work-u", "Nhắc anh đón khách.")]
    assert observe(monkeypatch, rows, warm=True) == ([], [])


def test_old_activity_replay_does_not_pop_a_stale_approval_after_reconnect(monkeypatch):
    events = [event("agent.status", activity_code="needs_approval", task_id="task1", activity_text="Thẻ cũ")]
    assert observe(monkeypatch, events, warm=True) == ([], [])
    assert observe(monkeypatch, events * 3) == ([], [])


def test_markup_or_historical_widget_has_no_live_decision(monkeypatch):
    delivered, spoken = observe(monkeypatch, [
        event("message.assistant", message_id="w1", display_text="[[hatch_widget:permission_request]]"),
        event("message.assistant", message_id="w2", display_text="Kiểm tra tệp",
              widgets=[{"type": "approval_card", "buttons": ["Deny", "Allow once"]}]),
    ])
    assert (delivered, spoken) == ([], [])


def test_never_infer_a_yes_from_the_first_two_options_of_a_longer_list(monkeypatch):
    delivered, spoken = observe(monkeypatch, [
        event("message.assistant", message_id="q1", display_text="Cần anh duyệt lệnh này.",
              quick_replies=["Không", "Đồng ý", "Luôn cho phép"]),
    ])
    assert not any(x.get("approve_reply") or x.get("deny_reply") for x in delivered)
    assert not any(opts.get("open_call_after") for _, opts in spoken)


def test_concurrent_notice_audio_rechecks_busy_state_and_does_not_play_late(monkeypatch):
    async def run():
        active = False
        played = []
        native = SimpleNamespace(canSpeakProactively=lambda: not active,
                                 playEddyVoice=lambda *args: played.append(args))

        async def stream(message_id):
            nonlocal active
            active = True
            yield b"audio" * 120

        monkeypatch.setattr(proactive, "_last_spoken_at", -100)
        result = await proactive.speak_as_eddy(SimpleNamespace(stream_tts=stream), SimpleNamespace(native=native),
                                               "Đến giờ họp với nhóm rồi", message_id="n1")
        assert not result["ok"]
        assert played == []
    asyncio.run(run())


def test_voice_reader_binds_audio_to_our_ack_and_rejects_short_or_truncated_stream(monkeypatch):
    async def run():
        reply_sent = asyncio.Event()
        played = []

        async def subscribe(session_id, *, opened):
            opened.set()
            await reply_sent.wait()
            yield event("message.assistant", message_id="other", reply_to_message_id="foreign", display_text="Khác")
            yield event("message.assistant", message_id="our-reply", reply_to_message_id="our-user", display_text="Nội dung")

        async def send(message, **opts):
            reply_sent.set()
            return {"ok": True, "status": 200, "response": {"message_id": "our-user"}}

        async def stream(message_id):
            played.append(message_id)
            yield b"a" * 512
            yield b"b" * 512

        session = SimpleNamespace(send_chat=send, stream_tts=stream, subscribe_chat=subscribe)
        audio, text, code = await proactive._send_voice_turn(session, "đọc", timeout_s=1)
        assert (text, code, len(audio)) == ("Nội dung", 200, 1024)
        assert played == ["our-reply"]
        monkeypatch.setattr(proactive, "MAX_MP3_BYTES", 700)
        assert await proactive._fetch_tts_mp3(session, "too-long") is None
    asyncio.run(run())


def test_real_task_events_are_keyed_and_never_spoken_as_approvals(monkeypatch):
    entries = [
        event("task.status", status="running"),
        event("task.status", status="running", task_id="t", activity_text="Cần anh duyệt"),
        event("message.assistant", task_id="t", message_id="m", display_text="Báo cáo đã sẵn sàng."),
        event("task.status", status="completed", task_id="t"),
        event("task.status", status="needs_approval", task_id="t"),
        event("agent.status", activity_code="working", task_id="x"),
        event("task.status", status="failed", parent_message_id="p"),
    ]
    seen, spoken = observe(monkeypatch, entries)
    assert [x["kind"] for x in seen] == ["work", "work_detail", "work", "work"]
    assert seen[-1]["parent"] == "p"
    assert not spoken
    assert all(x.get("replay") for x in observe(monkeypatch, entries, warm=True)[0])


def test_synthesize_link_voice_uses_direct_tts_for_full_and_sidechat_for_brief(monkeypatch):
    from androidtv import service
    calls = []

    async def fake_fetch(session, message_id):
        calls.append(("direct", message_id))
        return b"mp3-direct" if message_id == "m1" else None

    async def fake_sidechat(session, node_id, text, max_chars=620):
        calls.append(("sidechat", max_chars, text[:12]))
        return b"mp3-side", text

    svc = SimpleNamespace()
    sess = SimpleNamespace(_device=SimpleNamespace(node_id="pixel4"))
    monkeypatch.setattr(service, "with_service", lambda fn, **k: asyncio.run(fn(svc, sess)))
    monkeypatch.setattr(proactive, "_fetch_tts_mp3", fake_fetch)
    monkeypatch.setattr(proactive, "_synthesize_via_voice_sidechat", fake_sidechat)
    monkeypatch.setattr(proactive, "_write_temp_mp3", lambda b: f"/tmp/{len(b)}.mp3")

    r1 = json.loads(proactive.synthesize_link_voice("Kết quả đầy đủ", "m1", allow_direct=True))
    assert r1["ok"] and r1["mode"] == "direct_tts"
    r2 = json.loads(proactive.synthesize_link_voice("Bản tóm tắt ngắn", "m1", allow_direct=False))
    assert r2["ok"] and r2["mode"] == "sidechat_tts"
    assert calls == [("direct", "m1"), ("sidechat", 620, "Bản tóm tắt ")]
