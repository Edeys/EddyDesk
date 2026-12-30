# Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
"""One catalog for cloud registration, local controls and validation."""
from copy import deepcopy
import json
import math
from musegadget.executor import COMMAND_SPECS as _UPSTREAM
_BASE = deepcopy(_UPSTREAM)


def field(kind, description):
    return {"type": kind, "description": description}


def spec(description, required=None, optional=None, timeout=30000):
    return {"description": description, "required": required or {},
            "optional": optional or {}, "timeout_ms": timeout}


TEXT = field("string", "Text.")
NAME = field("string", "Name or identifier.")
URL = field("string", "HTTP(S) media URL or a relative workspace file path.")
SPECS = {
    "device.capabilities": spec("Discover this Android device's features, permission readiness and workspace."),
    "device.status": spec("Actual Muse connection state, pending events and recent command outcomes; no credentials."),
    "device.diagnose": spec("Run the on-device health check: OK/WARN/FAIL items with next steps; no credentials."),
    "apps.list": spec("List launchable apps with their human names and package identifiers."),
    "screen.show": spec("Show a card on this device. Buttons produce screen.action events. Requires foreground or overlay grant.",
                        optional={"title": TEXT, "text": TEXT, "image": URL,
                                  "buttons": field("array", "Up to 6 objects: id, label."),
                                  "ttl_s": field("integer", "Hide after 1..86400 seconds; omit to keep open.")}),
    "screen.clear": spec("Close the current content screen."),
    "screen.status": spec("Read what the content screen actually rendered."),
    "media.play": spec("Play audio/video on this Android device without needing a Cast receiver. Returns a job and observed player state.",
                       {"url": URL}, {"title": TEXT, "mime": TEXT,
                                      "queue": field("array", "Additional media URL strings, max 50."),
                                      "subtitle": URL}),
    "media.control": spec("Control our own native player; does not control another app.",
                          {"action": field("string", "pause, resume, stop, next, previous, seek, volume.")},
                          {"value": field("number", "seek: seconds; volume: 0..1.")}),
    "media.status": spec("Read observed native player state, position, queue and playback errors."),
    "speech.say": spec("Speak text using the installed Android TTS engine. Returns a job; speech.status confirms completion.",
                       {"text": TEXT}, {"language": field("string", "BCP-47 language tag, e.g. zh-TW or en-US."),
                                        "rate": field("number", "Speech rate 0.5..2.0.")}),
    "speech.stop": spec("Stop speaking."),
    "speech.status": spec("TTS initialization, supported current voice and observed utterance state."),
    "voice.listen": spec("Open the visible push-to-talk screen. Recording starts only when the user taps Listen."),
    "camera.capture": spec("Open the visible camera screen (front camera by default). The user grants permission and taps Take photo; files stay in workspace."),
    "vision.analyze": spec("Offline bundled OCR and barcode recognition of a workspace image; no image upload.",
                           {"path": field("string", "Relative workspace image path.")},
                           {"mode": field("string", "text, barcode, or both (default).")}, 45000),
    "sensors.read": spec("Read battery, power, network and available ambient/motion sensor samples. Unsupported values stay absent."),
    "cast.discover": spec("Discover Cast receivers on the LAN, with stable IDs and friendly names.", timeout=15000),
    "cast.devices": spec("List remembered Cast devices and room names."),
    "cast.name": spec("Assign a friendly name/room to an already discovered Cast receiver.",
                      {"id": NAME, "name": NAME}, {"room": NAME}),
    "events.list": spec("Read recent local events and delivery state; does not publish them."),
    "events.emit": spec("Create a local event. Notify is opt-in, and expires rather than sending a stale message.",
                        {"type": NAME}, {"data": field("object", "Event fields."),
                                         "notify": field("boolean", "Forward to Muse if locally enabled. Default false."),
                                         "ttl_s": field("integer", "Expiry 1..86400 seconds, default 300.")}),
    "automation.list": spec("List saved local scenes and event/interval rules."),
    "automation.put": spec("Save an offline scene or rule. Only bounded display/media/speech and locally-enabled home actions are allowed.",
                           {"id": NAME, "actions": field("array", "1..10 objects: command and params.")},
                           {"event": NAME, "interval_s": field("integer", "At least 60 seconds. No catch-up execution."),
                            "match": field("object", "Exact event fields to match."),
                            "cooldown_s": field("integer", "Minimum seconds between event runs, default 30."),
                            "enabled": field("boolean", "Default true.")}),
    "automation.run": spec("Run one saved scene locally.", {"id": NAME}, timeout=120000),
    "automation.delete": spec("Remove one saved scene/rule.", {"id": NAME}),
    "home.status": spec("Home Assistant connection/readiness, without credentials."),
    "home.states": spec("Read entities from the Home Assistant configured locally.", optional={"entity_id": NAME}),
    "home.call": spec("Call a Home Assistant action. Local settings must allow actions; explicit entity IDs required.",
                      {"domain": NAME, "service": NAME, "entity_id": field("string", "One entity ID or comma-separated IDs.")},
                      {"data": field("object", "Additional action data.")}),
    "mqtt.status": spec("Read configured MQTT connection/subscription state."),
    "mqtt.publish": spec("Publish beneath the locally configured topic prefix, only when local settings allow publishing.",
                         {"topic": NAME, "payload": TEXT}),
    "media.cache": spec("Download an HTTP(S) resource into the workspace for offline playback; maximum 64 MiB.",
                        {"url": field("string", "HTTP(S) URL without embedded credentials."),
                         "path": field("string", "Relative workspace destination.")}, timeout=120000),
    "robot.face": spec("Show an expression on the desk robot. Only live Muse controls can request approval.",
                       {"mood": field("string", "idle, happy, love, thinking/doubt, listening, speaking, sad, angry, shy, dizzy, surprised, sleep.")},
                       {"subtitle": TEXT,
                        "speak": field("boolean", "Speak subtitle aloud in Vietnamese using Android TTS (only when enabled)."),
                        "ttl_s": field("integer", "Return to idle after 3..300 seconds.")}),
    "robot.open_muse": spec("Bring the official Muse from Meta app (com.facebook.aura) to the foreground for manual review.",
                            optional={"reason": TEXT,
                                      "speak": field("boolean", "Announce aloud before opening Muse.")}),
    "robot.snap": spec("Capture a photo from the phone's front (default) or back camera and send to Muse.",
                       optional={"prompt": TEXT,
                                 "lens": field("string", "front (default) or back."),
                                 "speak": field("boolean", "Have Muse reply aloud in real voice when not in a call (default true).")}),
    "robot.watch": spec("Optimal multi-frame vision: capture 2..6 sequential timestamped frames over 2..10s, stitch into a labeled storyboard JPEG, and send to Muse so Muse sees motion/angles and replies in real voice.",
                        optional={"prompt": TEXT,
                                  "lens": field("string", "front (default) or back."),
                                  "frames": field("integer", "Number of frames 2..6 (default 4)."),
                                  "duration_s": field("number", "Total observation window 2..10 seconds (default 4.5)."),
                                  "speak": field("boolean", "Speak reply aloud in Muse's real voice (default true)."),
                                  "open_call": field("boolean", "Open 2-way voice call after replying (default false).")},
                        timeout=45000),
    "robot.record_video": spec("Record a compact 720p H.264/AAC MP4 clip (3..12s, <=7 MiB), upload full MP4 to VM gadget-data/, AND send a 2x2 keyframe storyboard preview immediately so Muse has instant vision + full MP4+audio.",
                               optional={"prompt": TEXT,
                                         "lens": field("string", "front (default) or back."),
                                         "duration_s": field("number", "Clip duration 3..12 seconds (default 6)."),
                                         "with_audio": field("boolean", "Record microphone audio (default true)."),
                                         "speak": field("boolean", "Speak reply aloud in Muse's real voice (default true)."),
                                         "open_call": field("boolean", "Open 2-way voice call after replying (default false).")},
                               timeout=60000),
    "robot.face_status": spec("Read local face recognition status. Only the user can enable photo alerts on the device."),
    "robot.who_is_there": spec("Use the phone's front camera and identify who is at the desk offline (owner / family / stranger / no_face). Optionally upload or send the frame.",
                               optional={"save_photo": field("boolean", "Upload photo to VM gadget-data/who_is_there.jpg (default false)."),
                                         "send_photo": field("boolean", "Also post photo into chat (default false).")},
                               timeout=25000),
    "robot.vip_status": spec("Read message watcher status. The owner controls notification access on the device."),
    "robot.daily_briefing": spec("Request a morning or evening voice briefing. The owner enables scheduled briefings on the device.",
                                 optional={"kind": field("string", "morning or evening (omit to query status).")},
                                 timeout=55000),
    "robot.announce": spec("Show a reminder in Tin báo on this device and read it in Muse's voice. Keep open_call off unless the user requested a follow-up call.",
                           {"text": TEXT},
                           {"mood": field("string", "speaking (default), happy, approval, idle."),
                            "urgent": field("boolean", "Bypass quiet/debounce guard to speak immediately."),
                            "open_call": field("boolean", "Also open a live 2-way voice call with proactive greeting.")},
                           timeout=45000),
    "robot.pomodoro": spec("Control the horizontal OLED StandBy-style Pomodoro focus clock on this device. Focus mode enables DND (defers non-urgent chat speech) and announces session completion in Muse's real voice.",
                           {"action": field("string", "start, break, pause, resume, add, stop, or status.")},
                           {"minutes": field("integer", "Duration in minutes (default 25 for start, 5 for break/add)."),
                            "label": TEXT}),
    "desk.work_status": spec("Read recent real Muse tasks, delivery receipts and current approval count. Unconfirmed is unknown, never done. Use before answering work questions."),
    "desk.link_playback": spec("During a user voice call only. Retrieve a link answer to read or discuss, or skip its audio only.",
                               {"action": field("string", "replay, full, detail or skip")},
                               {"position": field("integer", "1..10 in the current or most recent batch. Omit for current article."),
                                "id": field("string", "Exact link id, only for an explicitly identified older article.")}),
    "desk.work_request": spec("Prepare a stop or prioritize request for a live task on this device. User must tap confirm. Never claim the action happened.",
                              {"id": NAME, "action": field("string", "stop or prioritize")}),
    "desk.task_upsert": spec("Record agreed work on the device's Công việc board. Use the existing task id for updates. Chat replies, notices and live approvals are handled separately.",
                             {"title": TEXT},
                             {"id": NAME,
                              "detail": TEXT,
                              "status": field("string", "todo, in_progress, pending_approval, or done."),
                              "source": field("string", "eddy (default) or user.")}),
    "desk.task_list": spec("List follow-up work tasks currently shown on the 'Công việc' board.",
                           optional={"status": field("string", "Optional filter: all, pending_approval, in_progress, todo, done.")}),
    "desk.automation_upsert": spec("Record or update a scheduled task / recurring automation on the 'Automation' board so the user sees everything Muse automates.",
                                   {"name": TEXT},
                                   {"id": NAME,
                                    "schedule": TEXT,
                                    "description": TEXT,
                                    "enabled": field("boolean", "Whether active (default true)."),
                                    "last_result": TEXT}),
    "desk.automation_list": spec("List all tracked automations and user automation notes on the 'Automation' board."),
    "phone.status": spec("Check whether Android Accessibility control and Notification access are connected, plus foreground package and display size."),
    "phone.screenshot": spec("DroidRun-style Set-of-Mark screenshot (Android 13 Accessibility takeScreenshot, zero root): captures live screen with numbered [1][2][3] boxes on interactive elements, uploads to VM gadget-data/screen_som.jpg, and returns the exact numbered element map for phone.click_id / phone.type_id.",
                             optional={"annotate": field("boolean", "Draw numbered [1][2][3] Set-of-Mark boxes on screenshot (default true)."),
                                       "max_elements": field("integer", "Max interactive elements 1..90 (default 50)."),
                                       "send_to_chat": field("boolean", "Also send screenshot into visible chat (default false; VM path is always returned).")},
                             timeout=35000),
    "phone.read_screen": spec("Read the current foreground app's UI hierarchy with numbered SoM IDs (1..N), text, descriptions, clickable/editable flags, and center x/y coordinates.",
                              optional={"max_nodes": field("integer", "Maximum visible UI nodes to return (1..160, default 80)."),
                                        "include_all": field("boolean", "Also include unlabeled clickable/checkable views.")}),
    "phone.click_id": spec("Click or long-press a numbered element [id] from the latest phone.screenshot / phone.read_screen, then verify if the screen changed. Blocked on com.facebook.aura.",
                           {"id": field("integer", "1-based element id from phone.screenshot or phone.read_screen.")},
                           {"long_press": field("boolean", "Long press 650ms instead of tap (default false)."),
                            "verify_wait_ms": field("integer", "Wait 0..2000ms after click to report screen_changed (default 350).")}),
    "phone.type_id": spec("Focus numbered element [id] and enter UTF-8/Vietnamese text (with automatic Clipboard+Paste fallback for Zalo/WebViews). Blocked on com.facebook.aura.",
                          {"id": field("integer", "1-based element id from phone.screenshot or phone.read_screen."),
                           "text": TEXT},
                          {"submit": field("boolean", "Press IME Enter or click Send/Gửi after typing."),
                           "clear": field("boolean", "Clear existing text before pasting if fallback used (default true).")}),
    "phone.wait_for": spec("Wait up to timeout_ms for visible text/description matching text to appear on this device screen.",
                           {"text": TEXT},
                           {"timeout_ms": field("integer", "Max wait 500..15000ms (default 6000).")},
                           timeout=25000),
    "phone.click_text": spec("Click a visible element matching text or contentDescription in the current app (Zalo, Messenger, Chrome, etc.). Blocked on com.facebook.aura approvals.",
                             {"text": TEXT},
                             {"exact": field("boolean", "Require exact case-insensitive match (default false)."),
                              "index": field("integer", "0-based match index if multiple elements match.")}),
    "phone.tap": spec("Tap or long-press screen coordinates (x, y) in pixels on this device. Blocked on com.facebook.aura approvals.",
                      {"x": field("number", "X pixel coordinate."), "y": field("number", "Y pixel coordinate.")},
                      {"long_press": field("boolean", "Long press 650ms instead of normal tap.")}),
    "phone.type_text": spec("Type UTF-8/Vietnamese text into the focused or matching editable field on screen, optionally pressing Send/Enter. Blocked on com.facebook.aura approvals.",
                            {"text": TEXT},
                            {"hint": field("string", "Optional hint/label substring to pick a specific input box."),
                             "submit": field("boolean", "Press IME Enter or click Send/Gửi after typing.")}),
    "phone.swipe": spec("Swipe or scroll the screen by direction (up/down/left/right) or explicit pixel coordinates.",
                        optional={"direction": field("string", "up, down, left, or right."),
                                  "x1": field("number", "Start X"), "y1": field("number", "Start Y"),
                                  "x2": field("number", "End X"), "y2": field("number", "End Y"),
                                  "duration_ms": field("integer", "Swipe duration 80..1500ms (default 320).")}),
    "phone.nav": spec("Perform global Android navigation: back, home, recents, notifications, or robot_face (return to Muse's OLED face).",
                      {"action": field("string", "back, home, recents, notifications, or robot_face.")}),
    "phone.notifications": spec("Read recent active Android notifications on this device (Zalo, Messenger, SMS, Muse, etc.).",
                                optional={"limit": field("integer", "Max notifications 1..50 (default 20)."),
                                          "package": field("string", "Optional package substring filter.")}),
}


# Run only on behalf of an Android custom command in developer mode; never offered to Muse.
INTERNAL = {
    "intent.send": spec("Developer mode: start an activity, send a broadcast or start a service from an intent.",
                        {"action": field("string", "Intent action.")},
                        {"data": field("string", "URI."), "package": field("string", "Target package."),
                         "target": field("string", "activity (default), broadcast or service."),
                         "component": field("string", "Explicit component, <package>/<class>; a class starting with . is under the package."),
                         "extras": field("object", "String extras.")}),
}

SPECS.update({
    "commands.list": spec("List the Android custom commands with their action and whether Muse can use each."),
    "commands.put": spec("Create or replace an Android custom command. It appears after a short reconnect. "
                         "Definition: upstream drop-in shape with action and args instead of exec: {description, "
                         "required: {name: {type, description}}, optional: {same}, timeout_ms (optional), "
                         "action: launch|url|scene|home|mqtt|speech|screen, args: {...} with {name} placeholders; "
                         "a missing optional one becomes empty text}.",
                         {"name": field("string", "Command name: lowercase words joined by dots."),
                          "definition": field("object", "The command definition.")}),
    "commands.delete": spec("Delete an Android custom command. It disappears after a short reconnect.",
                            {"name": field("string", "Command name.")}),
})


def catalog(developer=False):
    from androidtv.tv import TV_COMMAND_SPECS
    result = deepcopy({k: v for k, v in _BASE.items()
                       if k in ("system.run", "file.read", "file.write", "device.health")})
    result.update(deepcopy(TV_COMMAND_SPECS))
    result.update(deepcopy(SPECS))
    result["tv.launch"]["description"] = "Launch an Android app by package or open an HTTP(S) URL. Reports dispatch, not visibility."
    result["tv.cast"]["optional"]["device"] = field("string", "Remembered receiver ID, friendly name, or room; use cast.discover first.")
    for name in ("file.read", "file.write"):
        result[name]["required"]["path"]["description"] = "Path inside the device workspace. Relative paths preferred; no symlinks."
    result["system.run"]["description"] = "TRUSTED DEVELOPER MODE ONLY: Android /system/bin/sh as app UID, with access to app credentials."
    if not developer:
        result.pop("system.run")
    return result


def validate(command, params, specs):
    if not isinstance(params, dict):
        raise ValueError("params must be an object")
    if len(json.dumps(params, allow_nan=False).encode()) > 128 * 1024:
        raise ValueError("request exceeds 128 KiB")
    entry = specs.get(command)
    if entry is None:
        raise ValueError("unsupported command")
    required, optional = entry["required"], entry["optional"]
    if set(required) - params.keys():
        raise ValueError("missing: " + ", ".join(sorted(set(required) - params.keys())))
    if params.keys() - (required.keys() | optional.keys()):
        raise ValueError("unknown parameters")
    types = {"string": str, "integer": int, "number": (int, float), "boolean": bool,
             "object": dict, "array": list}
    for key, value in params.items():
        kind = (required.get(key) or optional[key])["type"]
        if not isinstance(value, types[kind]) or (kind in ("integer", "number") and isinstance(value, bool)):
            raise ValueError(f"{key} must be {kind}")
        if isinstance(value, float) and not math.isfinite(value):
            raise ValueError(f"{key} must be finite")
