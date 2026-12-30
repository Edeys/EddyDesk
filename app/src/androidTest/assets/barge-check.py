"""Pixel instrumentation. Feed synthetic PCM through the same source as a live call."""
import asyncio
import math
import random
from array import array
from collections import deque
from androidtv import voice

quiet = bytes(1920)
rng = random.Random(22)


def tone(rms):
    return array("h", (int(rms * 1.414 * math.sin(i * math.pi / 48)) for i in range(960))).tobytes()


class Bridge:
    def __init__(self, frames, speaker):
        self.frames = deque(frames)
        self.speaker = speaker
        self.audio = voice.AndroidAudio(self)
        self.audio.set_full_duplex_gate(True, True)
        self.cut = []

    def pendingPlayback(self):
        return 1920 if self.speaker else 0

    def write(self, pcm):
        return self.pendingPlayback()

    def flush(self):
        return 0

    def clearCapture(self):
        pass

    def queuedCaptureBytes(self):
        return len(self.frames) * 1920

    def isActive(self):
        return bool(self.frames)

    def hasHardwareAec(self):
        return True

    def readFrame(self):
        if self.speaker:
            self.audio.write(self.speaker)
        return self.frames.popleft()


async def check(frames, speaker, expect):
    bridge = Bridge([quiet] * 10 + frames + [quiet] * 4, tone(speaker))
    def interrupt():
        bridge.cut.append(len(frames) + 4 - len(bridge.frames))
        bridge.speaker = None
        bridge.audio.flush()
        return True
    voice.barge_in = interrupt
    stream = bridge.audio.frames()
    sent = []
    while bridge.frames or bridge.audio._barge_replay:
        sent.append(await anext(stream))
    await stream.aclose()
    assert len(bridge.cut) == int(expect), (bridge.cut, expect)
    if not expect:
        assert not any(any(p) for p in sent)
        return
    first = next(i for i, p in enumerate(frames) if voice.pcm_rms(p) > 240)
    assert voice._boost_speech_pcm(frames[first], 3.2) in sent, ("lost onset", first, bridge.cut)
    return (bridge.cut[0] - first) * 40


async def run():
    before, profile = voice.barge_in, voice.get_noise_profile()
    try:
        voice.set_noise_profile("strict")
        knocks = [array("h", (int(12000 * math.exp(-i / 145) * math.sin(i / 6))
                             for i in range(960))).tobytes(), quiet, quiet] * 8
        hiss = [array("h", (rng.randint(-5500, 5500) for _ in range(960))).tobytes() for _ in range(18)]
        for frames, speaker in [([tone(791)] * 3, 3009), ([tone(492)] * 3, 2608),
                                (knocks, 3000), (hiss, 3000), ([tone(950)] * 20, 2800)]:
            await check(frames, speaker, False)
        delays = {}
        for name, raw in samples.items():
            gain = 430 / voice.pcm_rms(raw)
            data = array("h", [int(x * gain) for x in array("h", raw)]).tobytes()
            frames = [data[i:i+1920] for i in range(0, len(data), 1920)]
            assert all(len(p) == 1920 for p in frames)
            delays[name] = await check(frames, 3000, True)
        voice.set_noise_profile("no_barge")
        await check(frames, 3000, False)
        return delays
    finally:
        voice.barge_in = before
        voice.set_noise_profile(profile)


report = asyncio.run(run())
