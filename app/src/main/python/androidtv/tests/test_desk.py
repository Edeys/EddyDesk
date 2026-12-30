"""PC delivery and the distinction between an actionable reminder and a normal chat."""
import pytest

from androidtv import desk


@pytest.mark.parametrize("text", [
    "Anh duyệt việc nào vậy? Anh nói rõ tên việc, em làm luôn.",
    "Anh nhắc lại giúp em được không?",
    "Đây là hướng dẫn dùng nút Approve.",
    "Anh đã duyệt lệnh này rồi.",
    "Em vừa hoàn thành ví dụ anh hỏi.",
    "Cần anh nói rõ câu hỏi.",
    "Anh nói 5 cm, rải xong rồi đúng không? Em nghe chưa rõ.",
    "Việc này không cần anh duyệt nữa.",
    "Chưa cần anh xác nhận, em chỉ đưa ra ví dụ.",
    "Không còn chờ anh duyệt lệnh này.",
    "No approval is needed, no permission required.",
    "Hướng dẫn đọc thẻ đang chờ anh duyệt trong Muse.",
])
def test_chat_neither_creates_work_nor_asks_for_permission(text):
    assert not desk.is_notice(text)


@pytest.mark.parametrize("text", [
    "Đến giờ họp với nhóm rồi anh nhé.",
    "Nhắc anh gọi khách lúc 5 giờ.",
    "Báo cáo đã sẵn sàng.",
    "Nhắc anh đi họp, không cần anh duyệt.",
])
def test_reminders_are_still_delivered(text):
    assert desk.is_notice(text)


def test_full_read_is_distinct_from_summary_and_only_uses_supplied_selection():
    full = desk.pc_prompt("https://example.org", "Blog", "đoạn được chọn", "", "full", True)
    assert "đoạn được chọn" in full
    assert "https://" not in full
    assert "đọc nguyên" in full.lower()
    summary = desk.pc_prompt("", "", "Ý chính", "", "read", False)
    assert "tóm tắt" in summary
    assert full != summary


def test_pc_input_is_bounded_and_modes_are_explicit():
    prompt = desk.pc_prompt("", "title", "x" * 11000, "chi phí?", "call", False)
    assert len(prompt) < 8000
    assert "chi phí?" in prompt
    with pytest.raises(ValueError):
        desk.pc_prompt("", "", "a", "", "save", False)
