"""Test public device settings without contacting a real Muse account."""
from types import SimpleNamespace

import pytest

from androidtv import commands, proactive


def test_only_display_names_are_forwarded():
    config = {"owner_name": "  Hà  My\n", "robot_name": "Mây", "mqtt_password": "private"}
    runtime = SimpleNamespace(settings=lambda: config)
    prompt = proactive._personalize(runtime, "Lịch hôm nay")
    assert "Hà My" in prompt and "Mây" in prompt
    assert "private" not in prompt and "mqtt" not in prompt
    config["owner_name"] = " " * 5
    config["robot_name"] = "R" * 40
    assert proactive._persona(runtime) == ("R" * 32, "bạn")
    assert proactive._persona(None) == ("Eddy", "bạn")


@pytest.mark.parametrize("command,option", [
    ("robot.snap", "silent"), ("robot.daily_briefing", "enabled"), ("robot.face_status", "stranger_alert"), ("robot.vip_status", "enabled"),
])
def test_remote_commands_cannot_enable_sensitive_settings(command, option):
    with pytest.raises(ValueError, match="unknown parameters"):
        commands.validate(command, {option: True}, commands.catalog())


def test_obvious_authentication_messages_stop_before_sending(monkeypatch):
    from androidtv import service
    monkeypatch.setattr(service, "with_service", lambda *a, **kw: pytest.fail("sent to cloud"))
    for body in ("Mã xác thực của bạn", "Your OTP", "Verification code"):
        assert '"skipped": true' in proactive.handle_vip_notification("Messages", "Test", body)
