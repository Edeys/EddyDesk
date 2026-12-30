#!/usr/bin/env python3
"""Send one explicit URL or text to a user's EddyDesk phone over trusted Wi-Fi."""
from __future__ import annotations

import argparse
import getpass
import http.client
import ipaddress
import json
import re
import sys
import urllib.parse
import uuid
import warnings


def fit_text(content: str, mode: str) -> str:
    raw = content.encode("utf-16-le")
    if len(raw) <= 14_000:
        return content
    if mode in ("full", "save"):
        raise ValueError("Bài dài hơn 7.000 ký tự. Chọn đoạn ngắn hơn hoặc nghe tóm tắt nhé.")
    print("Bài dài. Chỉ gửi phần đầu, tối đa 7.000 ký tự.", file=sys.stderr)
    return raw[:14_000].decode("utf-16-le", errors="ignore")


def extract_target(target: str, mode: str = "read") -> tuple[str, str, str]:
    target = target.strip()
    if not target:
        raise ValueError("Nhập một link hoặc đoạn văn cần gửi.")
    if not re.fullmatch(r"https?://\S+", target, re.I):
        return "", target[:80], fit_text(target, mode)
    parts = urllib.parse.urlsplit(target)
    if not parts.hostname or parts.username is not None or parts.password is not None or "\\" in target:
        raise ValueError("Liên kết không hợp lệ hoặc có thông tin đăng nhập.")
    if len(target.encode("utf-16-le")) > 2048:
        raise ValueError("Liên kết quá dài. Chọn một đoạn văn để gửi.")
    return target, parts.hostname, ""


def exchange(method: str, path: str, *, endpoint, body=None, headers=None) -> tuple[int, dict]:
    # Never redirect or proxy an authenticated LAN request.
    conn = http.client.HTTPConnection(*endpoint, timeout=6)
    try:
        payload = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
        conn.request(method, path, body=payload, headers=headers or {})
        response = conn.getresponse()
        data = json.loads(response.read(128 * 1024))
        if not isinstance(data, dict):
            raise ValueError("Phản hồi không hợp lệ.")
        return response.status, data
    finally:
        conn.close()


def push_to_phone(cfg: dict, url: str, title: str, content: str, note: str, mode: str) -> dict:
    ip = ipaddress.IPv4Address(cfg["phone_ip"])
    if not any(ip in ipaddress.IPv4Network(net) for net in
               ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        raise ValueError("Cần địa chỉ mạng nội bộ hợp lệ của điện thoại.")
    if not re.fullmatch("[0-9a-f]{32}", cfg.get("token", "")) or mode not in ("read", "call", "chat", "full", "save"):
        raise ValueError("Kiểm tra mã kết nối và chế độ gửi.")
    if any(len(v.encode("utf-16-le")) > n * 2 for v, n in ((content, 7000), (url, 1024), (note, 400))):
        raise ValueError("Giới hạn mỗi lần gửi là 7.000 ký tự, liên kết 1.024 và lời dặn 400 ký tự.")
    endpoint = (str(ip), 8788)
    status, health = exchange("GET", "/health", endpoint=endpoint)
    if (status != 200 or not health.get("ok") or health.get("device") != "EddyDesk"
            or health.get("push_api") != 2):
        raise RuntimeError("Kiểm tra địa chỉ điện thoại và bản cập nhật EddyDesk.")
    if mode != "save" and (not health.get("connected") or health.get("call_active")):
        raise RuntimeError("Điện thoại đang gọi hoặc chưa nối Muse. Có thể dùng --mode save.")
    ident = str(uuid.uuid4())
    title = title.encode("utf-16-le")[:360].decode("utf-16-le", errors="ignore")
    body = dict(url=url, title=title, content=content, note=note, mode=mode, id=ident, selected=not url)
    headers = {"Content-Type": "application/json; charset=utf-8", "X-Eddy-Token": cfg["token"]}
    try:
        status, result = exchange("POST", "/push", endpoint=endpoint, body=body, headers=headers)
    except (OSError, ValueError, http.client.HTTPException) as exc:
        raise RuntimeError("Mất phản hồi. Kiểm tra trên điện thoại trước khi gửi lại.") from exc
    if status != 200:
        if status == 401:
            raise RuntimeError("Mã LAN không khớp. Kiểm tra mã hiện tại trên điện thoại.")
        raise RuntimeError(f"Điện thoại trả lỗi {status}. Kiểm tra trên EddyDesk.")
    if (result.get("ok") is not True or result.get("accepted") is not True or result.get("id") != ident
            or (mode == "save" and result.get("state") != "saved")):
        raise RuntimeError("Chưa xác nhận đúng bài. Kiểm tra trên điện thoại trước khi gửi lại.")
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Gửi một link hoặc đoạn văn tới EddyDesk qua Wi-Fi riêng.")
    parser.add_argument("--ip", required=True, help="IPv4 nội bộ hiển thị trong EddyDesk")
    parser.add_argument("target", help="Link hoặc nội dung cần gửi")
    parser.add_argument("--mode", choices=["call", "read", "full", "save", "chat"], default="read",
                        help="read (tóm tắt), full (đọc), call (đọc rồi mở mic), save (lưu), chat (gửi Muse)")
    parser.add_argument("--note", default="", help="Lời dặn thêm cho Muse")
    args = parser.parse_args()
    try:
        url, title, content = extract_target(args.target, args.mode)
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            code = getpass.getpass("Mã LAN EddyDesk (không nhập SDK Token) > ").strip().lower()
        cfg = {"phone_ip": args.ip, "token": code}
        result = push_to_phone(cfg, url, title, content, args.note, args.mode)
        print("Đã lưu trên điện thoại." if result.get("state") == "saved" else "Điện thoại đã nhận bài.")
        return 0
    except (getpass.GetPassWarning, EOFError, KeyboardInterrupt):
        print("Không đọc được mã LAN. Mở cửa sổ dòng lệnh riêng để nhập mã.", file=sys.stderr)
        return 1
    except (RuntimeError, ValueError) as exc:
        print(str(exc), file=sys.stderr)
        return 2
    except (OSError, http.client.HTTPException):
        print("Không thấy điện thoại. Kiểm tra Wi-Fi và IP trong EddyDesk.", file=sys.stderr)
        return 3


if __name__ == "__main__":
    raise SystemExit(main())
