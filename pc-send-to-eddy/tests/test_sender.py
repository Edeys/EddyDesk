"""Exercise the CLI sender without sending a real article or scanning the LAN."""
import importlib.util
import io
import json
import unittest
from pathlib import Path
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("eddy_sender", Path(__file__).parents[1] / "send-to-eddy.py")
sender = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sender)


class SenderTest(unittest.TestCase):
    def setUp(self):
        self.cfg = {"phone_ip": "192.168.1.42", "token": "a" * 32}
        self.requests = []
        self.online = True
        self.active = False
        self.answer = "ok"
        self.device = "EddyDesk"

    def exchange(self, method, path, body=None, headers=None, **_):
        self.requests.append((method, path, body, headers))
        if path == "/health":
            return 200, dict(ok=True, device=self.device, connected=self.online,
                             call_active=self.active, push_api=2)
        if self.answer == "timeout":
            raise TimeoutError("response lost")
        return 200, dict(ok=True, accepted=True, state="saved" if body["mode"] == "save" else "preparing",
                         id=body["id"] if self.answer == "ok" else "wrong")

    def send(self, mode="read"):
        with patch.object(sender, "exchange", side_effect=self.exchange):
            return sender.push_to_phone(self.cfg, "", "Ví dụ", "Tỷ lệ 20%", "", mode)

    def test_receipt_is_for_the_exact_sent_article(self):
        result = self.send()
        self.assertEqual([r[1] for r in self.requests], ["/health", "/push"])
        self.assertNotIn(self.cfg["token"], json.dumps(self.requests[0]))
        self.assertEqual(self.requests[1][2]["content"], "Tỷ lệ 20%")
        self.assertEqual(self.requests[1][2]["id"], result["id"])
        self.assertTrue(result["id"])
        self.assertNotIn(self.cfg["token"], json.dumps(self.requests[1][2]))

    def test_cli_only_sends_explicit_text_and_prompts_for_code(self):
        for flags, expected in [([], "read"), (["--mode", "call"], "call")]:
            args = ["sender", "--ip", self.cfg["phone_ip"], *flags, "Một dòng"]
            output = io.StringIO()
            with patch.object(sender.sys, "argv", args), \
                 patch.object(sender.getpass, "getpass", return_value=self.cfg["token"]) as prompt, \
                 patch.object(sender, "exchange", side_effect=self.exchange), \
                 patch.object(sender.sys, "stdout", output):
                self.assertEqual(sender.main(), 0)
            prompt.assert_called_once()
            self.assertNotIn(self.cfg["token"], output.getvalue())
            self.assertEqual(self.requests[-1][2]["mode"], expected)
            self.assertEqual(self.requests[-1][2]["content"], "Một dòng")
            self.assertEqual(self.requests[-1][3]["X-Eddy-Token"], self.cfg["token"])

    def test_empty_target_oversize_and_url_with_credentials_are_rejected(self):
        for value in ["  ", "a" * 7001, "https://user:pass@example.org/private", "https://" + "x" * 1024]:
            with self.assertRaises(ValueError):
                sender.extract_target(value, "full")

    def test_require_private_ip_and_lan_code_before_any_request(self):
        for ip in ("localhost", "127.0.0.1", "8.8.8.8", "192.168.1.5:80", "172.15.3.8", "172.32.3.8"):
            self.cfg["phone_ip"] = ip
            with self.assertRaises(ValueError):
                self.send()
        self.cfg["phone_ip"] = "10.1.1.2"
        self.cfg["token"] = "not-a-lan-code"
        with self.assertRaises(ValueError):
            self.send()
        self.assertEqual(self.requests, [])

    def test_overlong_unicode_selection_and_oversized_notes_send_nothing(self):
        for text, note in [("😀" * 3501,""), ("ngắn","🎯" * 201)]:
            with patch.object(sender, "exchange", side_effect=self.exchange), self.assertRaises(ValueError):
                sender.push_to_phone(self.cfg, "", "Tiêu đề", text, note, "full")
        self.assertEqual(self.requests, [])

    def test_no_resend_when_receipt_is_lost_or_wrong(self):
        for outcome in ("timeout", "wrong"):
            self.requests.clear()
            self.answer = outcome
            with self.assertRaises((RuntimeError, TimeoutError)):
                self.send()
            self.assertEqual([r[0] for r in self.requests], ["GET", "POST"])
            self.assertEqual(self.cfg["phone_ip"], "192.168.1.42")

    def test_only_offline_save_is_available_while_disconnected_or_busy(self):
        for self.online, self.active in ((False, False), (True, True)):
            self.requests.clear()
            with self.assertRaises(RuntimeError):
                self.send("call")
            self.assertFalse(any(r[0] == "POST" for r in self.requests))
            self.assertTrue(self.send("save")["accepted"])

    def test_unknown_devices_and_outside_addresses_never_receive_the_token(self):
        self.device = "Unknown"
        with self.assertRaises(RuntimeError):
            self.send()
        self.assertEqual(len(self.requests), 1)
        self.assertNotIn(self.cfg["token"], json.dumps(self.requests))
        self.cfg["phone_ip"] = "example.org"
        with self.assertRaises(ValueError):
            self.send()
        self.assertEqual(len(self.requests), 1)

    def test_link_is_passed_to_phone_only_and_mixed_text_stays_text(self):
        for mode in ("read", "save", "full", "chat", "call"):
            for url in ("https://example.org/bai", "https://x.com/user/status/123"):
                self.assertEqual(sender.extract_target(url, mode)[::2], (url, ""))
            text = "Xin đọc https://x.com/user/status/123 và ghi nhớ số 12"
            self.assertEqual(sender.extract_target(text, mode)[::2], ("", text))
            multiline = "https://example.org/\ný thứ hai"
            self.assertEqual(sender.extract_target(multiline, mode)[2], multiline)
