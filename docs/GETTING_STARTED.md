# Cài EddyDesk và ghép Muse

[Quay về 5 bước cài đặt](../README.md) · [Tất cả tệp tải xuống](https://github.com/Edeys/EddyDesk/releases/tag/v1.0.0-beta.1)

## Trước khi tải

Bạn cần một máy Android làm robot và một máy khác có ứng dụng Muse chính thức để quét Bluetooth. Hãy đăng nhập [trang quản lý token](https://gadgets.muse.ai/settings/sdk-tokens) trước. Nếu tài khoản chưa có quyền tạo SDK token, bạn vẫn dùng được mặt robot và đồng hồ tập trung. Không dùng mã của người khác.

**Chọn APK**, bỏ qua hai gói Source code. Hầu hết điện thoại Android 64-bit dùng bản ARM64. Máy chạy hệ điều hành 32-bit hoặc dùng chip Intel có thể thử bản Universal. [Chi tiết tương thích](COMPATIBILITY.md).

Cài trên máy riêng mà bạn kiểm soát. Đọc [dữ liệu gửi tới Muse](SECURITY.md) trước khi bắt đầu. Mở trình duyệt trên máy robot để tạo token rồi dán trực tiếp vào EddyDesk. Tránh gửi mã qua chat hoặc chụp lại mã.

## Kiểm tra lần đầu

- Trên tab **Robot**, bấm **Pomodoro** để thử màn hình khi chưa kết nối. Dừng bộ đếm trước khi thử giọng.
- Trong ứng dụng **Muse trên máy còn lại**, bật **Settings → Devices → Developer mode → Allow community devices**. Hãy giữ **Trusted developer mode** trong EddyDesk ở trạng thái tắt. Hai tùy chọn này có chức năng khác nhau.
- Làm theo [các bước ghép đôi](../README.md#ghép-muse-lần-đầu). Chỉ ghép trong ứng dụng Muse. Ghép tai nghe qua cài đặt Bluetooth của hệ điều hành không tạo liên kết này.
- Nếu xuất hiện câu hỏi về Wi-Fi, chọn **Use current connection**. Máy robot đã có mạng nên không cần nhập mật khẩu. Quyền gửi thông báo khi bật dịch vụ giúp hiện trạng thái, khác với quyền đọc thông báo của ứng dụng khác.
- Khi thấy **Đã nối Muse**, thử hỏi một câu ngắn. Bạn có thể nhắn trong ứng dụng Muse *“Hiển thị chữ Xin chào trên thiết bị EddyDesk”* để kiểm tra đường truyền nếu chưa muốn cấp quyền micro.
- Để tên robot dễ đọc trên màn hình nhỏ, chọn tên ngắn trong **Robot → Cá nhân hóa**. Ví dụ dùng “Mây”, xưng hô “chị An”, tập trung 40 phút và nghỉ 10 phút.

## Khi gặp trục trặc

| Hiện tượng | Cách xử lý |
|---|---|
| Không thấy nút cài | Kiểm tra phần đuôi tệp là APK, mở từ Tệp đã tải xuống. Trên máy do công ty quản lý, chính sách có thể chặn cài ngoài. |
| Android báo không tương thích | Kiểm tra Android 7 trở lên và dung lượng trống. Thử Universal trên máy cũ. Máy 64-bit dùng trang nhớ 16 KiB cần bản ARM64. |
| Muse không thấy robot | Kiểm tra quyền Thiết bị ở gần trên cả hai máy, mở lại cửa sổ 10 phút. Nếu EddyDesk yêu cầu, đổi tên Bluetooth của máy robot thành đúng tên hiển thị rồi thử lại. Thiết bị thiếu BLE peripheral không ghép được bằng cách này. |
| Không thấy Add Device | Trong Muse, bật **Allow community devices** như hướng dẫn trên rồi quay về **Devices**, tìm dấu **+**. Nếu thiếu tùy chọn này, cập nhật Muse và kiểm tra quyền của tài khoản. |
| Ghép xong nhưng chưa nói được | Bật dịch vụ, kiểm tra Internet và chờ **Đã nối Muse**. Thử nút gọi trước khi thử từ khóa. Kiểm tra micro, âm lượng cuộc gọi và quyền thông báo. |
| Máy tự cắt lời hoặc nghe kém | Đổi nút **Mic** trên tab Robot, thử **Vừa** hoặc **Cấm cắt**, giảm âm lượng loa, tắt thiết bị Bluetooth không dùng. |
| Mất kết nối khi tắt màn hình | Mở lại EddyDesk, bật dịch vụ. Nếu cần chạy lâu, kiểm tra giới hạn pin của Android cho riêng ứng dụng. |
| Cài bản mới báo xung đột chữ ký | Dùng APK từ cùng dự án và cùng nguồn ký. Gỡ ứng dụng sẽ xóa thiết lập và dữ liệu ghép đôi. |

## Đổi máy hoặc đổi tài khoản

**Reset pairing** trong phần chẩn đoán chỉ gỡ liên kết, vẫn giữ SDK token và cài đặt. Trước khi chuyển máy cho người khác, tắt LAN, gỡ thiết bị trong Muse, thu hồi token ở trang quản lý, rồi xóa dữ liệu EddyDesk trong cài đặt Android. Nếu dùng Chrome, chọn **Quên kết nối và xóa hàng chờ gửi** trong tiện ích.

[Báo lỗi](https://github.com/Edeys/EddyDesk/issues/new/choose) bằng phiên bản Android, dòng máy và bước đang gặp lỗi. Che tên Bluetooth, IP, nội dung chat và toàn bộ mã riêng.
