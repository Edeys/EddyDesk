# Quyền riêng tư và giới hạn của bản beta

Trước khi ghép, hãy xem lại những quyền bạn muốn cấp. Dùng thiết bị của bạn và tài khoản của bạn. Đừng cài trên máy của người khác hoặc ghi hình, ghi âm người chưa đồng ý.

## Khi ghép và gọi

- SDK token, thông tin ghép và cài đặt nằm trong vùng dữ liệu riêng của ứng dụng trên Android. Khi mở ghép đôi, thiết bị quảng bá tên Bluetooth tạm thời trong tối đa 10 phút. Không chia sẻ mã, tên thiết bị hoặc bản sao dữ liệu ứng dụng.
- Muse xử lý thông điệp, lệnh, giọng nói trong cuộc gọi và các tệp bạn yêu cầu gửi. Lời nhắc có thể bao gồm tên hiển thị, cách xưng hô và danh sách việc. SDK có thể gửi báo cáo sự cố khi kết nối lại. Xem [điều khoản của Muse](https://gadgets.muse.ai/sdk-terms).
- Trò chuyện bằng giọng chỉ cần micro khi sử dụng. Nếu bật nghe từ khóa, máy phân tích âm thanh tại chỗ và có thể bắt đầu cuộc gọi khi phát hiện từ khóa, kể cả khi nhận nhầm. Một phần âm thanh ngay trước thời điểm phát hiện có thể được gửi cùng cuộc gọi. Hãy tắt nếu không muốn nghe liên tục.
- Tùy chọn đọc nhắc việc, tự nối thoại và bản tin có thể phát nội dung riêng tư qua loa hoặc mở micro. Kiểm tra các công tắc trên tab Robot. Dừng dịch vụ khi không sử dụng.
- Dự án không vận hành máy chủ trung gian. Điều này không có nghĩa mọi xử lý đều ở trên máy. Google ML Kit xử lý đầu vào trên thiết bị và có thể liên hệ Google để cập nhật hoặc gửi số liệu sử dụng, hiệu năng. Xem [ML Kit Terms & Privacy](https://developers.google.com/ml-kit/terms).

## Tính năng tùy chọn

| Quyền hoặc tính năng | Phạm vi |
|---|---|
| Camera và nhận diện | Ảnh, video và âm thanh có thể gửi tới Muse khi dùng tính năng tương ứng. Nếu bật kiểm tra tự động, máy có thể dùng camera theo lịch. Nếu bật cảnh báo người lạ, ảnh có thể xuất hiện trong chat. Nhận diện có thể sai. Không dùng để xác thực giao dịch. Mô hình nhận diện khuôn mặt không được phân phối cùng dự án. Người dùng tự chịu trách nhiệm về quyền sử dụng tệp nhập. |
| Đọc thông báo | Có thể làm lộ tên người gửi và nội dung tin nhắn. Lọc thông báo VIP có thể gửi trích đoạn tới Muse. Bộ lọc mã xác thực không nhận diện được mọi trường hợp. |
| Trợ năng và điều khiển từ xa | Có thể đọc nội dung màn hình, chia sẻ ảnh chụp, mở ứng dụng hoặc thực hiện thao tác thay bạn. Để tắt trên thiết bị có ứng dụng ngân hàng hoặc thông tin nhạy cảm. |
| Hiển thị trên ứng dụng khác, chạy nền | Giúp mở màn hình từ nền và giữ kết nối. Chỉ cấp nếu cần. |
| Chrome và LAN | Mặc định tắt. Khi bật, dịch vụ lắng nghe cổng 8788. HTTP truyền mã LAN và nội dung không mã hóa. Chỉ dùng trên mạng riêng tin cậy, không mở cổng ra Internet. Tắt LAN để thu hồi mã. Xem [dữ liệu trong Chrome](../pc-send-to-eddy/README.md). |
| Home Assistant, MQTT, tự động hóa | Đích kết nối do người dùng cấu hình. Ưu tiên HTTPS và TLS. Sự kiện, trạng thái và lệnh có thể rời thiết bị. |
| Trusted developer mode | Cho phép shell chạy với quyền của ứng dụng, bao gồm quyền đọc các thông tin đăng nhập của ứng dụng. Giữ tắt khi sử dụng hằng ngày. |

Thu hồi quyền trong cài đặt Android và xem [cách xóa dữ liệu khi đổi máy](GETTING_STARTED.md#đổi-máy-hoặc-đổi-tài-khoản). Xóa dữ liệu trên Android không xóa lịch sử đã gửi tới Muse hoặc các dịch vụ khác.

## Known limitations

This is a community beta. The upstream Android runtime pinned cryptography 42.0.8 and documented unresolved dependency advisories in its [security notes](https://github.com/hypery11/muse-gadget-everywhere/blob/2b0199fbac9e6058de464456a6df0d9bad9a6eb3/docs/SECURITY.md). The pin remains for Android wheel compatibility. The bundled trust store is updated with the APK. Static checks cover specific known CA entries and native library layout, not a complete dependency or security audit. Optional accessibility, notification, camera and LAN features can expose sensitive data. Keep them disabled on personal devices unless you understand and need them.

[Report a security issue privately](../SECURITY.md).
