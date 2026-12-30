<p align="center">
  <img src="app/src/main/assets/eddy_avatar/eddy_happy.webp" width="142" alt="Eddy đang chào bạn">
</p>

# EddyDesk

Biến điện thoại Android cũ thành một chú robot để bàn. Trò chuyện với Muse bằng tiếng Việt, xem nhắc việc trên màn hình và bật đồng hồ tập trung. Mỗi người ghép với tài khoản Muse của riêng mình.

**[Tải EddyDesk beta cho điện thoại Android 64-bit](https://github.com/Edeys/EddyDesk/releases/download/v1.0.0-beta.1/EddyDesk-arm64-v8a.apk)** · [Bản cho máy cũ và mã kiểm tra](https://github.com/Edeys/EddyDesk/releases/tag/v1.0.0-beta.1) · [English](README.en.md)

## Ghép Muse lần đầu

Để hai máy cạnh nhau và bật Bluetooth cùng Internet. **Máy làm robot** chạy Android 7 trở lên và phải phát được tín hiệu Bluetooth LE. **Máy còn lại** cài ứng dụng Muse chính thức, đã đăng nhập tài khoản của bạn. Bạn cần quyền tạo [SDK token](https://gadgets.muse.ai/settings/sdk-tokens). Không cần máy tính, root hay ADB.

1. **Trên máy làm robot**, tải APK ở trên, mở tệp và chọn **Cài đặt**. Nếu Android chặn, chỉ cấp quyền cài đặt cho trình duyệt bạn dùng rồi tắt lại sau khi cài. Nếu máy dùng Android 32-bit, chọn [APK Universal](https://github.com/Edeys/EddyDesk/releases/download/v1.0.0-beta.1/EddyDesk-universal.apk).
2. Mở **EddyDesk → Robot → Ghép đôi với Muse → Mở trang SDK tokens**. Tự tạo và sao chép token. Quay lại EddyDesk, dán mã và bấm **Lưu SDK token**. Giữ mã riêng, kể cả với người gửi bạn đường dẫn này.
3. **Trên máy đang dùng Muse**, mở **Settings → Devices → Developer mode** và bật **Allow community devices**. Quay lại **Devices**.
4. **Trên máy robot**, bấm **Mở ghép đôi (10 phút)**, cấp quyền **Thiết bị ở gần** nếu được hỏi và giữ màn hình mở. Trong **Muse trên máy còn lại**, bấm **+ (Add Device)**. Chỉ xác nhận khi tên `MuseGadget…` khớp với tên trên máy robot. Nếu Muse hỏi Wi-Fi, chọn **Use current connection**, không cần nhập mật khẩu.
5. **Trở lại máy robot**, bấm **Bật dịch vụ và mở Robot**. Nếu Android hỏi quyền gửi thông báo, bạn có thể cho phép để xem trạng thái. Khi thấy **Đã nối Muse**, bấm **Gọi Eddy ngay**, xác nhận cuộc gọi, cấp quyền micro rồi nói thử *“Chào mình bằng tiếng Việt nhé.”*

Nếu chỉ có một máy, bạn vẫn có thể mở mặt robot và thử Pomodoro. Bản beta sử dụng hai thiết bị cho bước ghép Bluetooth. [Khắc phục lỗi cài đặt và kết nối](docs/GETTING_STARTED.md).

## Chỉnh theo ý bạn

| Bạn muốn | Mở trong EddyDesk |
|---|---|
| Đổi tên robot, cách xưng hô, thời gian tập trung và nghỉ, hiện hoặc ẩn công việc | **Robot → Cá nhân hóa** |
| Gọi rảnh tay | **Robot → Hey Eddy** rồi bật nghe từ khóa. Dùng câu gọi hiện trong cài đặt, thường là “Hey Eddy”. Đổi tên hiển thị không đổi câu gọi. |
| Giảm tiếng vọng | Chạm nút **Mic** trên tab **Robot** để đổi chế độ. Thử **Mic: Cấm cắt** nếu robot tự ngắt lời. |
| Xem khuôn mặt trên bàn | Đặt máy nằm ngang và bấm **Mở mặt Eddy**. Nút này đổi theo tên bạn đặt. |
| Gửi một bài viết từ Chrome | [Tải tiện ích](https://github.com/Edeys/EddyDesk/releases/download/v1.0.0-beta.1/EddyDesk-Chrome.zip) rồi [ghép máy tính](pc-send-to-eddy/README.md) bằng mã LAN riêng. Đây là tùy chọn. |

## Dữ liệu của bạn

EddyDesk kết nối tới Muse. Nội dung trò chuyện, giọng nói khi gọi và nội dung bạn yêu cầu gửi có thể được xử lý trên dịch vụ Muse. Tên bạn đặt có thể đi cùng lời nhắc. Không có tài khoản dùng chung hay máy chủ chuyển tiếp của tác giả. Không cần bật camera, Trợ năng, đọc thông báo hoặc LAN để gọi Muse. Chỉ bật tính năng mở rộng sau khi đọc [quyền riêng tư và giới hạn](docs/SECURITY.md).

Đây là dự án cộng đồng độc lập. Theo [điều khoản của Muse](https://gadgets.muse.ai/sdk-terms), SDK token dành cho mục đích cá nhân, phi thương mại. Mã nguồn và APK không kèm token. Tệp nhận diện khuôn mặt của bên thứ ba không đi kèm. Ứng dụng có một số màn hình nâng cao bằng tiếng Anh.

## Mã nguồn

[Hướng dẫn build](docs/BUILD.md) · [Kiến trúc](docs/ARCHITECTURE.md) · [Góp ý hoặc báo lỗi](https://github.com/Edeys/EddyDesk/issues/new/choose) · [Đóng góp](CONTRIBUTING.md)

EddyDesk do [Edeys](https://github.com/Edeys) phát triển dựa trên [Muse Gadget Everywhere](https://github.com/hypery11/muse-gadget-everywhere) và [Meta Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk). Mã nguồn theo [Apache-2.0](LICENSE). Xem [NOTICE](NOTICE) và [thành phần bên thứ ba](app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt).
