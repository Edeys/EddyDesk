# Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
"""Realtime voice calls with the Muse: upstream's VoiceCall over the phone or TV's microphone and speaker.

The call runs as upstream ``musegadget voice-call`` runs one (cli.cmd_voice_call): its own LinkSession to the VM
the service uses (service.select_vm with the pairing's preferred VM), without registering the device, and a
VoiceCall on it. Kotlin calls ``start`` from a worker thread with its CallAudio; it blocks until the call ends and
returns JSON. ``hang_up`` ends it from any thread; upstream's run() still sends the explicit end-call.

Nothing here logs audio, transcripts, tokens or node ids: failures are logged and reported by class name only.
"""

from __future__ import annotations

import asyncio
from array import array
from collections import deque
import json
import logging
import math
import sys
import threading
import time
from urllib.parse import urlencode

# natives applies the library-location hooks, so it must come before upstream's rtc modules load.
from androidtv import natives  # isort: skip  # noqa: I001

from musegadget import __version__, config, identity, server_hosts
from musegadget.link_client import DeviceDescription, LinkSession
from musegadget.muse_api import FETCH_TIMEOUT_S, api_root, fetch_vms_with_status, vm_session_id
from musegadget.noise import Header
from musegadget.service import select_vm
from musegadget.voice_audio import WavAudio
from musegadget.voice_call import (END_CALL_STOP_OFFER, FRAME_BYTES, TRANSPORT_READY_TIMEOUT_S, PlaybackFlushed,
                                   ResponseStarted, TranscriptDelta, TranscriptDone, VoiceCall, Working, pcm_rms,
                                   positive_seconds)
from musegadget.wakeword_input import WakeWordBacklogError

from androidtv import service

log = logging.getLogger(__name__)

VideoCall = None   # upstream's video call, loaded by the first video call (voice and wake calls never need it)

APP_ID = "hatch-web"          # upstream voice-call's default connection identity
DEVICE_NAME = "Muse voice"    # as upstream voice-call describes its connection
CONNECTED_CHECK_S = 5
MAX_TIMEOUT_S = 1800
DEFAULT_OPTIONS = {
    "full_duplex": False,
    "idle_timeout": 90,
    "overall_timeout": 900,
    "proactive_greeting": False,
}
DEFAULT_TIMEZONE = "Asia/Ho_Chi_Minh"

NOT_CONNECTED = "Not connected to Muse"
IN_PROGRESS = "A call is already in progress"
NO_VM = "Couldn't find your Muse's computer; pair again if this keeps happening"
NO_PICKUP = "Muse didn't pick up in time"
MIC_STOPPED = "Microphone stopped"
CALL_AUDIO_STOPPED = "Call audio stopped"   # the speaker went; the microphone did not
BAD_OPTIONS = "Invalid call options"
NO_VIDEO = "Video calls aren't available on this device"
VIDEO_EVENT_S = 1.0   # the video event goes at most this often
FRAME_POLL_S = 0.01   # how often a call looks for the next captured frame (they come every 40 ms)

_lock = threading.Lock()
_busy = False
_hangup = False
_loop = None
_task = None
_active_call = None
_active_loop = None
_external_hangup = None   # set while wake.py owns the busy state: it ends only the wake call in progress
_noise_profile = "native"   # "native" | "strict" | "no_barge" | "balanced"


def set_noise_profile(mode: str) -> str:
    """Live-switch the Pixel 4 mic noise/barge-in filter without dropping the active call."""
    global _noise_profile
    clean = str(mode or "native").strip().lower()
    if clean not in ("native", "strict", "no_barge", "balanced"):
        clean = "native"
    with _lock:
        _noise_profile = clean
    log.info("voice noise profile set to: %s", clean)
    return clean


def get_noise_profile() -> str:
    with _lock:
        return _noise_profile


def _frame_zcr(pcm: bytes) -> float:
    """Fast zero-crossing rate on 24 kHz PCM16LE (stride 2 -> 12 kHz effective).

    Voiced human speech sits around 0.012..0.26; sharp clicks, keyboard taps,
    hiss, and clatter spike >0.28..0.55.
    """
    if len(pcm) < 8:
        return 0.0
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    n = len(samples)
    crossings = 0
    total = 0
    prev = samples[0]
    for i in range(2, n, 2):
        cur = samples[i]
        if (prev >= 0) != (cur >= 0):
            crossings += 1
        prev = cur
        total += 1
    return crossings / total if total else 0.0


def _boost_speech_pcm(pcm: bytes, gain: float = 1.45) -> bytes:
    """Apply soft-knee gain to passed speech frames so far-field VOIP_TX speech reaches crisp cloud ASR level."""
    if gain <= 1.01 or len(pcm) < 2:
        return pcm
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    for i in range(len(samples)):
        v = samples[i] * gain
        if v > 26000.0:
            v = 26000.0 + (v - 26000.0) * 0.25
            if v > 32000.0:
                v = 32000.0
        elif v < -26000.0:
            v = -26000.0 + (v + 26000.0) * 0.25
            if v < -32000.0:
                v = -32000.0
        samples[i] = int(v)
    if sys.byteorder != "little":
        samples.byteswap()
    return samples.tobytes()


class AudioStopped(OSError):
    """The Android audio stopped or can't take more playback (an OSError, as upstream LiveAudio raises).

    ``text`` is what a call says that ends with it.
    """

    def __init__(self, message: str, text: str = MIC_STOPPED) -> None:
        super().__init__(message)
        self.text = text


class _NotConnected(Exception):
    pass


class _NoVm(Exception):
    pass


class _EndNotConfirmed(Exception):
    """The call's end-call was not confirmed: Muse may still hold it open (D57). Carries the cleanup failure."""

    def __init__(self, cause: BaseException) -> None:
        super().__init__(type(cause).__name__)
        self.cause = cause


class AndroidAudio:
    """Upstream LiveAudio's interface over Kotlin's CallAudio (24 kHz PCM16LE mono, 40 ms frames).

    The call reads it as its source, not ``frames()`` alone, so upstream's VoiceCall sees ``backlog_bytes`` (the
    contract wakeword_input uses): it sends on a wall-clock schedule with at most one frame of credit, and queued
    capture three times as fast until one frame is left, instead of a slow send pushing every later frame back and
    CallAudio's 320 ms queue dropping audio. A live source without ``backlog_bytes`` isn't paced at all, so
    ``frames()`` alone keeps up too. The caller owns the CallAudio: a call never closes it.

    ``poll_s`` is how long it waits when no frame is there yet; it may change while ``frames()`` runs.
    """

    queue_bytes = 20 * FRAME_BYTES
    # Pixel 4 hardware VOIP_TX (VOICE_COMMUNICATION 48kHz + DSP AEC/NS) measured live:
    #   quiet room ambient: ~21-38 RMS (-66 dBFS)
    #   normal calm desk speech: ~95-450 RMS (~-9 dB DSP headroom -> compensated with 3.2x boost)
    #   fallback (non-AEC): room ambient ~140-260 RMS, desk speech ~380-1500 RMS
    _PROFILES = {
        "strict": {
            "allow_barge": True,
            "playback_tail_s": 0.30,
            "barge_min_rms": 210.0,         # Calibrated for VOIP_TX -9 dB headroom + hardware DSP AEC
            "barge_max_rms": 850.0,         # Cap so natural firm speech always cuts through
            "barge_spk_ratio": 0.08,        # Adaptive floor; rises smoothly if live residual echo is higher
            "barge_min_rms_no_aec": 1900.0,
            "barge_max_rms_no_aec": 3600.0,
            "barge_spk_ratio_no_aec": 0.68,
            "barge_window": 8,              # tolerate short gaps between syllables
            "barge_hits": 5,                # 200 ms of speech in 320 ms, not a single knock
            "barge_hold_s": 2.8,
            "idle_min_rms": 65.0,           # 2.5x above VOIP_TX ~25 RMS room silence; catches calm desk voice (~95-400 RMS)
            "idle_min_rms_no_aec": 280.0,
            "idle_floor_mult": 1.90,
            "idle_window": 3,               # 120 ms fast speech onset
            "idle_hits": 2,                 # >= 2 of 3 frames voiced speech (80 ms onset)
            "idle_hold_s": 1.45,            # Preserves natural Vietnamese pauses & tone endings
        },
        "no_barge": {
            "allow_barge": False,      # 100% hard-mute mic while Eddy speaks (tap/wave to interrupt)
            "playback_tail_s": 0.55,
            "barge_min_rms": 99999.0,
            "barge_max_rms": 99999.0,
            "barge_spk_ratio": 9.0,
            "barge_min_rms_no_aec": 99999.0,
            "barge_max_rms_no_aec": 99999.0,
            "barge_spk_ratio_no_aec": 9.0,
            "barge_window": 10,
            "barge_hits": 10,
            "barge_hold_s": 0.0,
            "idle_min_rms": 65.0,
            "idle_min_rms_no_aec": 280.0,
            "idle_floor_mult": 1.90,
            "idle_window": 3,
            "idle_hits": 2,
            "idle_hold_s": 1.45,
        },
        "balanced": {
            "allow_barge": True,
            "playback_tail_s": 0.26,
            "barge_min_rms": 165.0,
            "barge_max_rms": 650.0,
            "barge_spk_ratio": 0.065,
            "barge_min_rms_no_aec": 1500.0,
            "barge_max_rms_no_aec": 2900.0,
            "barge_spk_ratio_no_aec": 0.58,
            "barge_window": 3,              # 120 ms
            "barge_hits": 2,                # 80 ms ultra-snappy voiced speech
            "barge_hold_s": 2.8,
            "idle_min_rms": 50.0,
            "idle_min_rms_no_aec": 220.0,
            "idle_floor_mult": 1.75,
            "idle_window": 3,               # 120 ms
            "idle_hits": 2,
            "idle_hold_s": 1.50,
        },
    }

    def __init__(self, bridge, poll_s: float = FRAME_POLL_S) -> None:
        self._bridge = bridge
        self.poll_s = poll_s
        self._gate_active = False
        self._allow_voice_barge = False
        self._aec_active = False
        self._echo_ratio = 0.03
        self._speaker_window: deque[float] = deque(maxlen=20)   # 800 ms speaker history (covers AudioTrack buffer + reverb)
        self._last_write_at = 0.0
        self._last_playback_at = 0.0
        self._barge_open_until = 0.0
        self._barge_hits: deque[int] = deque(maxlen=11)
        self._barge_history: deque[bytes] = deque(maxlen=10)
        self._barge_replay: deque[bytes] = deque()
        self._barge_vad = None
        self._barge_mode = None
        self._idle_open_until = 0.0
        self._idle_hits: deque[int] = deque(maxlen=4)
        self._noise_floor = 35.0
        self._diag_at = 0.0
        self._diag_peak_mic = 0.0
        self._diag_idle_peak = 0.0

    def _reset_candidate(self) -> None:
        self._barge_hits.clear()
        self._barge_history.clear()
        self._barge_vad = None

    def _speech_frame(self, pcm: bytes) -> bool:
        # Keep recurrent state across quiet frames of this reply, never across turns.
        try:
            if self._barge_vad is None:
                from java import jclass
                self._barge_vad = jclass("ai.muse.gadgeteverywhere.BargeSpeechDetector")()
            if self._barge_vad is False:
                return False
            return self._barge_vad.score(pcm) >= 0.65
        except Exception as exc:
            log.warning("Voice interruption disabled for this reply (%s)", type(exc).__name__)
            self._barge_vad = False
            return False

    def _query_hardware_aec(self) -> bool:
        try:
            fn = getattr(self._bridge, "hasHardwareAec", None)
            return bool(fn()) if fn is not None else False
        except Exception:
            return False

    def set_full_duplex_gate(self, enabled: bool, allow_voice_barge: bool = True) -> None:
        self._gate_active = enabled
        self._allow_voice_barge = allow_voice_barge
        self._aec_active = self._query_hardware_aec() if enabled else False
        self._echo_ratio = 0.03 if self._aec_active else 0.45
        self._speaker_window.clear()
        self._last_write_at = 0.0
        self._last_playback_at = 0.0
        self._barge_open_until = 0.0
        self._reset_candidate()
        self._barge_replay.clear()
        self._barge_mode = None
        self._idle_open_until = 0.0
        self._idle_hits.clear()
        self._noise_floor = 35.0 if self._aec_active else 180.0
        self._diag_at = 0.0
        self._diag_peak_mic = 0.0
        self._diag_idle_peak = 0.0
        if enabled:
            log.info("voice gate ready: allow_barge=%s hw_aec=%s mode=%s",
                     allow_voice_barge, self._aec_active, get_noise_profile())

    def _filter_frame(self, pcm: bytes) -> bytes:
        if not self._gate_active:
            return pcm
        now = time.monotonic()
        mode = get_noise_profile()
        if mode != self._barge_mode:
            self._reset_candidate()
            self._barge_open_until = 0.0
            self._barge_mode = mode

        # Native Muse Call mode: rely directly on Pixel 4's Qualcomm DSP VOIP_RX/VOIP_TX
        # hardware AEC+NS and Meta's server-side neural VAD & barge-in (zero software muting gate,
        # zero clipped syllables, instant natural turn-taking & mid-sentence interruption).
        if mode == "native" and self._aec_active and self._allow_voice_barge:
            mic_rms = pcm_rms(pcm)
            if mic_rms > self._diag_peak_mic:
                self._diag_peak_mic = mic_rms
            if now - self._diag_at >= 3.0:
                self._diag_at = now
                recent_spk = max(self._speaker_window) if self._speaker_window else 0.0
                log.info("voice native[hw_aec=True]: peak_mic=%.0f spk_win=%.0f gain=2.6x",
                         self._diag_peak_mic, recent_spk)
                self._diag_peak_mic = 0.0
            return _boost_speech_pcm(pcm, 2.6)

        cfg = self._PROFILES.get(mode, self._PROFILES["strict"])
        pending = int(self._bridge.pendingPlayback())
        # Guard against AudioTrack.playbackHeadPosition stalling 1-2 frames short of trackWritten
        # after a short reply underruns: physical drain at 24kHz PCM16LE (48,000 B/s) cannot exceed
        # pending/48000 + 0.40s after the last write().
        since_write = now - self._last_write_at if self._last_write_at > 0.0 else 999.0
        max_drain_s = min(1.8, (pending / 48000.0) + 0.40) if pending > 0 else 0.0
        actively_playing = (pending > 0) and (since_write <= max_drain_s)
        if actively_playing:
            self._last_playback_at = now
        speaking = actively_playing or (now - self._last_playback_at < cfg["playback_tail_s"])
        mic_rms = pcm_rms(pcm)

        speech_gain = 3.2 if self._aec_active else 1.45
        floor_min = 18.0 if self._aec_active else 120.0
        floor_max = 320.0 if self._aec_active else 850.0

        if now < self._barge_open_until:
            if not speaking:
                self._barge_open_until = 0.0
                self._idle_open_until = max(self._idle_open_until, now + cfg["idle_hold_s"])
            return _boost_speech_pcm(pcm, speech_gain)

        if speaking:
            self._idle_hits.clear()
            if not self._allow_voice_barge or not cfg["allow_barge"]:
                return b"\0" * len(pcm)
            recent_spk = max(self._speaker_window) if self._speaker_window else 0.0
            base_min = cfg["barge_min_rms"] if self._aec_active else cfg.get("barge_min_rms_no_aec", 1900.0)
            base_max = cfg["barge_max_rms"] if self._aec_active else cfg.get("barge_max_rms_no_aec", 3600.0)
            base_ratio = cfg["barge_spk_ratio"] if self._aec_active else cfg.get("barge_spk_ratio_no_aec", 0.68)
            eff_ratio = max(base_ratio, min(0.50, self._echo_ratio * 2.25))
            thr = min(
                base_max,
                max(base_min, recent_spk * eff_ratio, self._noise_floor * 4.5),
            )
            if recent_spk >= 800.0 and mic_rms < thr * 0.90:
                obs_ratio = min(0.75, mic_rms / recent_spk)
                self._echo_ratio = max(0.02, min(0.45, self._echo_ratio * 0.96 + obs_ratio * 0.04))
            if mode == "strict":
                is_voiced = self._speech_frame(pcm) and mic_rms >= thr
            else:
                is_voiced = mic_rms >= thr and 0.010 <= _frame_zcr(pcm) <= 0.28
            if self._barge_hits.maxlen != cfg["barge_window"]:
                self._barge_hits = deque(self._barge_hits, maxlen=cfg["barge_window"])
            self._barge_hits.append(1 if is_voiced else 0)
            if mic_rms > self._diag_peak_mic:
                self._diag_peak_mic = mic_rms
            if now - self._diag_at >= 2.5:
                self._diag_at = now
                log.info("voice gate speaking[%s]: peak_mic=%.0f spk_win=%.0f thr=%.0f floor=%.0f aec=%s echo_r=%.2f hits=%d/%d",
                         mode, self._diag_peak_mic, recent_spk, thr, self._noise_floor,
                         self._aec_active, self._echo_ratio, sum(self._barge_hits), cfg["barge_hits"])
                self._diag_peak_mic = 0.0
            if is_voiced and sum(self._barge_hits) >= cfg["barge_hits"]:
                # Preserve the beginning of the utterance only after confirming speech.
                self._barge_replay.extend(_boost_speech_pcm(part, speech_gain) for part in self._barge_history)
                self._barge_open_until = now + cfg["barge_hold_s"]
                self._reset_candidate()
                self._last_playback_at = 0.0
                self._speaker_window.clear()
                log.info("voice barge gate opened[%s]: mic=%.0f spk_win=%.0f thr=%.0f aec=%s echo_r=%.2f -> instant barge_in",
                         mode, mic_rms, recent_spk, thr, self._aec_active, self._echo_ratio)
                barge_in()
                return _boost_speech_pcm(pcm, speech_gain)
            if mode == "strict":
                self._barge_history.append(pcm)
            return b"\0" * len(pcm)

        # Idle listening: adaptive room noise floor + sustained voiced speech gate
        self._reset_candidate()
        if self._speaker_window:
            self._speaker_window.append(0.0)
        idle_min = cfg["idle_min_rms"] if self._aec_active else cfg.get("idle_min_rms_no_aec", 280.0)
        idle_thr = max(idle_min, self._noise_floor * cfg["idle_floor_mult"])

        if now < self._idle_open_until:
            if mic_rms >= idle_thr * 0.55:
                self._idle_open_until = now + cfg["idle_hold_s"]
            elif mic_rms < idle_thr * 0.42:
                self._noise_floor = max(floor_min, min(floor_max, self._noise_floor * 0.96 + mic_rms * 0.04))
            return _boost_speech_pcm(pcm, speech_gain)

        # Slowly track room ambient noise floor only when below speech threshold
        if mic_rms < idle_thr * 0.85:
            alpha = 0.08 if mic_rms < self._noise_floor else 0.015
            self._noise_floor = max(floor_min, min(floor_max, self._noise_floor * (1.0 - alpha) + mic_rms * alpha))

        is_speech = False
        if mic_rms >= idle_thr:
            zcr = _frame_zcr(pcm)
            is_speech = 0.008 <= zcr <= 0.36
        if self._idle_hits.maxlen != cfg["idle_window"]:
            self._idle_hits = deque(self._idle_hits, maxlen=cfg["idle_window"])
        self._idle_hits.append(1 if is_speech else 0)
        if mic_rms > self._diag_idle_peak:
            self._diag_idle_peak = mic_rms
        if now - self._diag_at >= 4.0:
            self._diag_at = now
            log.info("voice gate idle[%s]: peak_mic=%.0f floor=%.0f thr=%.0f aec=%s hits=%d/%d",
                     mode, self._diag_idle_peak, self._noise_floor, idle_thr,
                     self._aec_active, sum(self._idle_hits), cfg["idle_hits"])
            self._diag_idle_peak = 0.0

        if sum(self._idle_hits) >= cfg["idle_hits"]:
            self._idle_open_until = now + cfg["idle_hold_s"]
            self._idle_hits.clear()
            log.info("voice idle gate opened[%s]: mic=%.0f floor=%.0f thr=%.0f aec=%s gain=%.1fx",
                     mode, mic_rms, self._noise_floor, idle_thr, self._aec_active, speech_gain)
            return _boost_speech_pcm(pcm, speech_gain)
        return b"\0" * len(pcm)

    @property
    def queued_bytes(self) -> int:
        """Playback bytes held by CallAudio (queue + AudioTrack ring)."""
        return int(self._bridge.pendingPlayback())

    @property
    def backlog_bytes(self) -> int:
        """Captured audio waiting in CallAudio, not yet taken by the call."""
        return int(self._bridge.queuedCaptureBytes()) + len(self._barge_replay) * FRAME_BYTES

    def __aiter__(self):
        # The call reads the audio itself, so it can see the backlog.
        return self.frames()

    async def frames(self):
        # Admission can take seconds: do not replay pre-call capture.
        self._bridge.clearCapture()
        while True:
            if _hang_up_requested():
                # Python 3.11's wait_for can swallow the cancel a hang-up sends as the call's start finishes; the
                # call reads this audio next, so it is the place to see that a hang-up was asked for.
                raise asyncio.CancelledError
            if not self._bridge.isActive():
                raise self._stopped("audio device stopped")
            frame = self._bridge.readFrame()
            if frame is None:
                await asyncio.sleep(self.poll_s)
            else:
                filtered = self._filter_frame(bytes(frame))   # a Java byte[] arrives as a jarray
                while self._barge_replay:
                    yield self._barge_replay.popleft()
                yield filtered

    def write(self, pcm: bytes) -> int:
        """Queue PCM and return the bytes not yet heard."""
        if not pcm or len(pcm) > FRAME_BYTES or len(pcm) % 2:
            raise ValueError("playback needs 1–960 PCM16 samples")
        if self._gate_active:
            r = pcm_rms(pcm)
            self._speaker_window.append(r)
            now = time.monotonic()
            self._last_write_at = now
            if r >= 200.0:
                self._last_playback_at = now
        pending = self._bridge.write(pcm)
        if pending < 0:
            raise self._stopped("audio device playback queue full")
        return pending

    def _stopped(self, message: str) -> AudioStopped:
        # CallAudio says why it stopped; while it still runs, only the speaker can be the reason.
        speaker = self._bridge.getStopReason() in (None, "focus_lost", "playback_failed")
        return AudioStopped(message, CALL_AUDIO_STOPPED if speaker else MIC_STOPPED)

    def flush(self) -> int:
        """Discard queued PCM and return the number of bytes removed."""
        if self._gate_active:
            self._barge_open_until = 0.0
            self._reset_candidate()
            self._speaker_window.clear()
            self._last_write_at = 0.0
            self._last_playback_at = 0.0
            self._idle_open_until = time.monotonic() + 1.8
        return int(self._bridge.flush())

    def close(self) -> None:
        self._bridge.close()


class AndroidVideo:
    """Upstream's video output over Kotlin's CallVideo: H.264 access units go to the screen.

    ``write_unit`` raises once the video has stopped (upstream then stops the video and goes on with the audio).
    Kotlin creates and closes the CallVideo; a call never closes it.
    """

    def __init__(self, video) -> None:
        self._video = video
        self._closed = False

    def write_unit(self, unit: bytes) -> None:
        if self._closed:
            raise OSError("video stopped")
        try:
            self._video.writeUnit(unit)
        except Exception:
            raise OSError("video stopped") from None

    @property
    def needs_keyframe(self) -> bool:
        """Whether the decoder wants a keyframe now: read from Kotlin each time it is asked."""
        if self._closed:
            return False
        try:
            return bool(self._video.needsKeyframe())
        except Exception:
            return False

    def close(self) -> None:
        self._closed = True


class _ReadyOnRead:
    """The call's audio source, reporting "ready" when the call first reads it.

    Upstream's VideoCall has no ready signal; it starts reading its source only after its media is connected.
    ``backlog_bytes`` passes through (when the source has it), so upstream still paces live capture.
    """

    def __init__(self, source, on_read) -> None:
        self._source, self._on_read = source, on_read
        self.started = False

    @property
    def backlog_bytes(self) -> int:
        return self._source.backlog_bytes

    def __aiter__(self):
        self.started = True
        self._on_read()
        return self._source.__aiter__()


def video_available() -> bool:
    """Whether libopus loads on this device (video calls carry Opus audio)."""
    return bool(natives.opus_status()["ok"])


def _load_video_call():
    global VideoCall
    if VideoCall is None:
        from musegadget.video_call import VideoCall as upstream   # imports upstream's rtc; natives came first
        VideoCall = upstream
    return VideoCall


def _video_ready() -> bool:
    if not video_available():
        return False
    try:
        _load_video_call()
    except Exception as exc:
        log.warning("video call unavailable (%s)", type(exc).__name__)
        return False
    return True


def start_video(audio, video, listener, options_json: str) -> str:
    """A video call over Kotlin's CallAudio and CallVideo; otherwise as ``start``. Worker threads only."""
    return _run(lambda: AndroidAudio(audio), False, True, listener, options_json,
                video=lambda: AndroidVideo(video))


def start(audio, listener, options_json: str) -> str:
    """Call the Muse over Kotlin's CallAudio until the call ends. Worker threads only; returns JSON."""
    return _run(lambda: AndroidAudio(audio), False, True, listener, options_json)


def start_wav(in_path: str, out_path: str, listener, options_json: str) -> str:
    """A call from a 24 kHz WAV to a WAV (upstream WavAudio), for device tests; otherwise as ``start``."""
    return _run(lambda: WavAudio(in_path, out_path), True, False, listener, options_json)


def claim(hang_up_hook) -> bool:
    """Take the busy state for the wake flow (wake.py), which has its own hang-up. False if a call is busy."""
    global _busy, _hangup, _external_hangup
    with _lock:
        if _busy:
            return False
        _busy, _hangup, _external_hangup = True, False, hang_up_hook
    return True


def release() -> None:
    global _busy, _hangup, _external_hangup
    with _lock:
        _busy = _hangup = False
        _external_hangup = None


def hang_up() -> bool:
    """End the call in progress (from any thread). False if there is none.

    While the wake flow is listening this is False; during a wake call it ends only that call.
    """
    global _hangup
    with _lock:
        if not _busy:
            return False
        hook = _external_hangup
        if hook is None:
            _hangup = True
            if _loop is not None and _task is not None:
                try:
                    _loop.call_soon_threadsafe(_task.cancel)
                except RuntimeError:   # the loop just closed: the call is over
                    pass
            return True
    return hook()


def barge_in() -> bool:
    """Interrupt Muse's current speech immediately on the active voice call (manual or wake)."""
    with _lock:
        call, loop = _active_call, _active_loop
    if call is None or loop is None or not hasattr(call, "barge_in"):
        return False
    try:
        loop.call_soon_threadsafe(_schedule_barge_in, call)
        return True
    except RuntimeError:
        return False


def _schedule_barge_in(call) -> None:
    async def _run_barge():
        try:
            await call.barge_in()
        except Exception as exc:
            log.warning("voice barge_in failed (%s)", type(exc).__name__)
    asyncio.ensure_future(_run_barge())


def active() -> bool:
    with _lock:
        return _busy


class DeskVoiceCall(VoiceCall):
    """VoiceCall subclass enabling native Meta protocol fields without editing vendor SDK.

    Supports:
      - ``proactive_greeting_enabled``: Eddy greets first in his own realtime voice
      - ``timezone``: IANA timezone (Asia/Ho_Chi_Minh)
      - ``screen=True``: tells Muse this Pixel 4 desk robot has a live screen
    """

    def __init__(self, *args, proactive_greeting: bool = False,
                 timezone_name: str | None = DEFAULT_TIMEZONE, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self.proactive_greeting = bool(proactive_greeting)
        self.timezone_name = timezone_name

    async def _start(self) -> None:
        query = {"call_id": self.call_id}
        self._stream = await self.session.stream_request(
            "POST", "/voice/realtime?" + urlencode(query),
            headers=[Header("Content-Type", "application/x-ndjson; charset=utf-8")],
        )
        start = {
            "type": "hatch.voice.call.start",
            "call_id": self.call_id,
            "device_id": self.device_id,
            "call_media_type": "audio",
            "proactive_greeting_enabled": self.proactive_greeting,
        }
        if self.thread_id:
            start["thread_id"] = self.thread_id
        if self.timezone_name:
            start["timezone"] = self.timezone_name
        if not self.screen:
            start["screen"] = False
        self._admission_sent = True
        await self._event(start)
        await self._event(END_CALL_STOP_OFFER)
        await self._stream.wait_response()


def _options(options_json: str) -> dict:
    options = json.loads(options_json)
    if not isinstance(options, dict) or set(options) - set(DEFAULT_OPTIONS):
        raise ValueError("unknown call options")
    options = {**DEFAULT_OPTIONS, **options}
    if not isinstance(options["full_duplex"], bool):
        raise ValueError("full_duplex must be true or false")
    if not isinstance(options["proactive_greeting"], bool):
        raise ValueError("proactive_greeting must be true or false")
    for name in ("idle_timeout", "overall_timeout"):
        value = options[name]
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError(f"{name} must be a number")
        if positive_seconds(value) > MAX_TIMEOUT_S:
            raise ValueError(f"{name} must be at most {MAX_TIMEOUT_S} s")
    return options


def _run(make_audio, owns_audio: bool, realtime: bool, listener, options_json: str, *, video=None) -> str:
    global _busy, _hangup
    try:
        options = _options(options_json)
    except (TypeError, ValueError):   # ValueError includes bad JSON
        return _failed(BAD_OPTIONS)
    if video is not None and not _video_ready():
        return _failed(NO_VIDEO)   # before any request: a missing libopus admits no call
    with _lock:
        if _busy:
            return _failed(IN_PROGRESS)
        _busy, _hangup = True, False
    audio = None
    try:
        try:
            # Pairing, proxy and state dir are the running service's: a call needs it connected and registered.
            service.with_session(_nothing, CONNECTED_CHECK_S)
        except Exception:
            return _hung_up() or _failed(NOT_CONNECTED)
        audio = make_audio()
        reason = asyncio.run(_call(audio, realtime, listener, options, video=video() if video else None))
        log.info("voice call ended: %s", reason)
        return json.dumps({"ok": True, "reason": reason})
    except _EndNotConfirmed as exc:
        # D57: the call failed by itself and Muse may still hold it open, so a hang-up since then doesn't hide it. A call
        # that the hang-up itself cancelled doesn't come here: it says hung_up, confirmed or not.
        return _failed(error_text(exc))
    except (asyncio.CancelledError, Exception) as exc:
        # After a hang-up any other failure only says what it met first: Kotlin closes the audio at once, and
        # Python 3.11's wait_for can swallow the cancel as the step it waits for fails by itself.
        return _hung_up() or _failed(error_text(exc))
    finally:
        if owns_audio and audio is not None:
            try:
                audio.close()
            except Exception as exc:
                log.warning("could not close call audio (%s)", type(exc).__name__)
        with _lock:
            _busy = _hangup = False


def error_text(exc: BaseException) -> str:
    """What a failed call says, for a manual call's error and a wake call's call_failed alike."""
    if isinstance(exc, AudioStopped):
        return exc.text
    if isinstance(exc, _NotConnected):
        return NOT_CONNECTED
    if isinstance(exc, _NoVm):
        return NO_VM
    if isinstance(exc, _EndNotConfirmed):
        return f"The call failed ({type(exc.cause).__name__})"
    if isinstance(exc, asyncio.TimeoutError):
        return NO_PICKUP
    # Exception text from network and device libraries may carry credentials or call content.
    return f"The call failed ({type(exc).__name__})"


async def _nothing(session) -> None:
    return None


def _hung_up() -> str | None:
    with _lock:
        requested = _hangup
    if not requested:
        return None
    log.info("voice call ended: hung_up")
    return json.dumps({"ok": True, "reason": "hung_up"})


def _failed(error: str) -> str:
    log.warning("voice call: %s", error)
    return json.dumps({"ok": False, "error": error})


def _hang_up_requested() -> bool:
    with _lock:
        return _hangup


def _stop_if_hung_up() -> None:
    """For after a wait_for: Python 3.11's can swallow a hang-up's cancel. A wake call has its own (wake._call_made)."""
    if _hang_up_requested():
        raise asyncio.CancelledError


async def _call(audio, realtime: bool, listener, options: dict, *, video=None) -> str:
    global _loop, _task
    with _lock:
        _loop, _task = asyncio.get_running_loop(), asyncio.current_task()
        requested = _hangup
    try:
        if requested:   # hung up while the service check ran
            raise asyncio.CancelledError
        _emit(listener, {"type": "state", "state": "connecting"})
        return await _invoke(audio, realtime, listener, options, video=video)
    finally:
        with _lock:
            _loop = _task = None


async def _invoke(audio, realtime: bool, listener, options: dict, *, source=None, call_extra=None,
                  on_call=None, video=None) -> str:
    """Upstream cli.cmd_voice_call's invoke(), with the service's VM choice.

    ``source`` replaces the call's input (the wake word listener); ``call_extra`` adds VoiceCall arguments;
    ``on_call`` gets the VoiceCall once it exists (the wake flow reads its cleanup state). ``video`` (an
    AndroidVideo) makes it upstream's VideoCall instead: the same session and options, no events from the call.
    """
    # WebSocket debug logs include the Authorization header: never for a credentialed call.
    logging.getLogger("websockets").setLevel(logging.WARNING)
    pairing = config.load_json(config.PAIRING_FILE)
    if not pairing or not pairing.get("access_token"):
        raise _NotConnected
    # This call's pairing names the id its tokens are for.
    node_id = identity.load_or_create().paired_node_id(pairing)
    if node_id is None:
        raise _NotConnected
    try:
        # Not asyncio.to_thread: asyncio.run waits for its threads, so a hang-up would wait for the answer.
        vms, status = await asyncio.wait_for(_in_thread(lambda: fetch_vms_with_status(
            pairing["access_token"], api_root(pairing.get("api_url_v2", "")))), FETCH_TIMEOUT_S)
    except asyncio.TimeoutError:
        raise _NoVm from None
    _stop_if_hung_up()
    if status != 200:
        raise _NoVm
    vm = select_vm(vms, pairing.get("preferred_vm_id"))
    if vm is None or not vm_session_id(vm):
        raise _NoVm
    owner = config.pairing_owner(pairing)
    session = LinkSession(
        noise_host=server_hosts.noise_host(pairing.get("noise_host")),
        vm_id=vm_session_id(vm), vm_auth_token=vm["vm_auth_token"], app_id=APP_ID,
        register_device=False,
        device=DeviceDescription(node_id, DEVICE_NAME, __version__, {}),
        run_command=lambda *unused: {"ok": False, "error": "unsupported command"},
        # Audio goes only while this pairing is the saved one: an unpair or a new pairing ends the call.
        owner_guard=lambda: config.pairing_is(owner),
    )
    stop = asyncio.Event()
    connection = asyncio.create_task(session.run(stop))
    ready = report = None
    try:
        await session.wait_transport_ready(TRANSPORT_READY_TIMEOUT_S)
        if isinstance(audio, AndroidAudio):
            audio.set_full_duplex_gate(video is None, allow_voice_barge=bool(options["full_duplex"]))
        if video is None:
            call = DeskVoiceCall(session, device_id=node_id, thread_id=None,
                                 half_duplex=not options["full_duplex"], mic_threshold=0,
                                 idle_timeout=options["idle_timeout"], overall_timeout=options["overall_timeout"],
                                 screen=True, proactive_greeting=options["proactive_greeting"],
                                 on_event=lambda event: _forward(listener, event), **(call_extra or {}))
        else:
            call = _load_video_call()(session, device_id=node_id, video_output=video,
                             half_duplex=not options["full_duplex"],
                             idle_timeout=options["idle_timeout"], overall_timeout=options["overall_timeout"])
        global _active_call, _active_loop
        with _lock:
            _active_call = call
            _active_loop = asyncio.get_running_loop()
        if on_call is not None:
            on_call(call)
        _stop_if_hung_up()   # before Muse hears of the call
        # The live audio is passed whole so upstream sees its backlog; a WAV file has none and goes as upstream's CLI sends it.
        own_source = source is None
        if own_source:
            source = audio if isinstance(audio, AndroidAudio) else audio.frames()
        if video is None:
            ready = asyncio.create_task(_announce_ready(call, listener))
        else:
            # Upstream starts reading its source only once the call is set up: that is "ready".
            report = _VideoReport(call, listener)
            ready = asyncio.create_task(report.run())
            source = _ReadyOnRead(source, lambda: _emit(listener, {"type": "state", "state": "ready"}))
        try:
            if video is None:
                return await call.run(source, audio, realtime_input=realtime)
            return await _run_video(call, source, audio, realtime)
        except WakeWordBacklogError:
            # As upstream's live wake loop: the call failed closed; listen again only if it really ended.
            if own_source:
                raise
            if call.cleanup_cancelled:
                raise asyncio.CancelledError from None
            if call.cleanup_error is not None:
                raise
            return "capture_backlog"
        except Exception as exc:
            # D57: a call whose end could not be confirmed failed, whatever else went wrong with it.
            unconfirmed = getattr(call, "cleanup_error", None)
            if unconfirmed is not None and not isinstance(exc, _EndNotConfirmed):
                raise _EndNotConfirmed(unconfirmed) from None
            raise
    finally:
        if isinstance(audio, AndroidAudio):
            audio.set_full_duplex_gate(False)
        with _lock:
            _active_call = None
            _active_loop = None
        if ready is not None:
            ready.cancel()
        try:
            stop.set()
            try:
                await asyncio.wait_for(connection, 3)
            except asyncio.CancelledError:
                connection.cancel()
                await asyncio.gather(connection, return_exceptions=True)
                raise
            except Exception:
                connection.cancel()
                await asyncio.gather(connection, return_exceptions=True)
        finally:
            if ready is not None and video is not None:
                await asyncio.gather(ready, return_exceptions=True)   # it ends with the call
                report.flush()


async def _in_thread(fn, *, uninterruptible: bool = False):
    """``fn()`` on its own daemon thread, so a slow call neither blocks the loop nor delays the run's end."""
    loop = asyncio.get_running_loop()
    future = loop.create_future()

    def deliver(outcome):
        if future.done():
            return
        ok, value = outcome
        if ok:
            future.set_result(value)
        else:
            future.set_exception(value)

    def work():
        try:
            outcome = (True, fn())
        except Exception as exc:
            outcome = (False, exc)
        try:
            loop.call_soon_threadsafe(deliver, outcome)
        except RuntimeError:   # the loop closed: nobody waits
            pass

    threading.Thread(target=work, daemon=True).start()
    if not uninterruptible:
        return await future
    cancelled = False
    while not future.done():
        try:
            await asyncio.shield(future)
        except asyncio.CancelledError:
            cancelled = True
        except Exception:
            break
    if cancelled:
        raise asyncio.CancelledError
    return future.result()


async def _run_video(call, source, audio, realtime: bool):
    """Upstream's VideoCall.run in a task of its own, so that a hang-up cannot skip its clean-up.

    VideoCall.run shields its end-call only once its own body has ended; a cancel that lands in the unshielded waits
    before that skips it, and Muse keeps the call open. Kotlin closes the audio first and sends the hang-up a moment
    later, so that is the usual order. Therefore: until the call reads its source (it is still setting up, and a cancel
    ends that with the shielded clean-up), a hang-up cancels the task, once; after that the audio ends the call
    (``AndroidAudio.frames`` raises) and this waits for the clean-up, which upstream bounds by its cleanup_timeout.
    """
    task = asyncio.ensure_future(call.run(source, audio, realtime_input=realtime))
    cancelled = False
    while not task.done():
        try:
            await asyncio.wait({task})
        except asyncio.CancelledError:
            if not source.started and not cancelled:
                task.cancel()
            cancelled = True
    if cancelled:
        if not task.cancelled():
            task.exception()   # observed: it is not reported, the hang-up is
        raise asyncio.CancelledError
    return task.result()


class _VideoReport:
    """Tells the screen how many access units Muse has sent: at most once per VIDEO_EVENT_S, when it changed, and
    once more when the call ends if it changed since (D58), so that a short call is not taken for "no video"."""

    def __init__(self, call, listener) -> None:
        self._call, self._listener, self._last = call, listener, 0

    async def run(self) -> None:
        while True:
            await asyncio.sleep(VIDEO_EVENT_S)
            self.flush()

    def flush(self) -> None:
        frames = self._call.video_frames
        if frames != self._last:
            self._last = frames
            _emit(self._listener, {"type": "video", "frames": frames})


async def _announce_ready(call, listener) -> None:
    await call.ready.wait()
    _emit(listener, {"type": "state", "state": "ready"})


def _forward(listener, event) -> None:
    """Upstream VoiceEvents the call screen shows; reply audio (AudioChunk) and ResponseDone stay here."""
    if isinstance(event, ResponseStarted):
        message = {"type": "response", "response_id": event.response_id}
    elif isinstance(event, TranscriptDelta):
        message = {"type": "transcript", "response_id": event.response_id, "text": event.text}
    elif isinstance(event, TranscriptDone):
        message = {"type": "transcript_done", "response_id": event.response_id, "text": event.text}
    elif isinstance(event, Working):
        message = {"type": "working", "working": event.working}
    elif isinstance(event, PlaybackFlushed):
        message = {"type": "flushed"}
    else:
        return
    _emit(listener, message)


def _emit(listener, message: dict) -> None:
    if listener is None:
        return
    try:
        listener.onEvent(json.dumps(message))
    except Exception as exc:
        # The screen missing an event must not end the call.
        log.warning("call listener failed (%s)", type(exc).__name__)
