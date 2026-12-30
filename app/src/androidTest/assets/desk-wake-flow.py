"""Run on the isolated Pixel test package. No mic, speaker or network."""
import asyncio
import json
from types import SimpleNamespace
from androidtv import wake

events = []

class Bridge:
    def beginCall(self):
        events.append("begin")
        return True

    def endCall(self):
        events.append("end")

    def onEvent(self, raw):
        event = json.loads(raw)
        events.append(event.get("state", event["type"]))


async def frames():
    data = bytes(19200) + bytes(sample) + bytes(52800)
    for pos in range(0, len(data), 1920):
        yield data[pos:pos + 1920]


async def offline(*args, source, call_extra, **kwargs):
    assert call_extra["speech_timeout"] == 5
    assert call_extra["speech_after_bytes"] == source.preroll_bytes == 48000
    assert await anext(source.frames())
    events.append("simulated")
    return "hung_up"


async def run():
    detector = wake._create_detector("high")
    stream = wake.WakeWordInput(frames(), detector, realtime=True)
    bridge = Bridge()
    original = wake.service.with_session, wake.voice._invoke
    try:
        wake.service.with_session = lambda *_: None
        wake.voice._invoke = offline
        await asyncio.wait_for(wake._round(SimpleNamespace(_bridge=bridge), stream, bridge,
                                          {"full_duplex": False}, asyncio.Event()), 10)
        assert events == ["listening", "wake", "connecting", "begin", "simulated", "end", "call_ended"], events
    finally:
        wake.service.with_session, wake.voice._invoke = original
        await stream.aclose()
        detector.close()


asyncio.run(run())
