# Gửi từ máy tính đến EddyDesk

Bạn có thể dùng Muse chỉ với điện thoại. Phần này dành cho người muốn chuyển trang web, đoạn văn hoặc yêu cầu từ máy tính sang điện thoại đã ghép với Muse.

## Ghép Chrome lần đầu

1. Kết nối hai thiết bị với cùng một mạng Wi-Fi riêng mà bạn tin tưởng. Trong EddyDesk, mở **Robot → Kết nối máy tính**, bật kết nối LAN rồi chọn **Xem mã kết nối**. Ghi lại IP và mã LAN 32 ký tự của điện thoại.
2. Tải gói ZIP dành cho Chrome trong [Releases](https://github.com/Edeys/EddyDesk/releases/download/v1.0.0-beta.1/EddyDesk-Chrome.zip), giải nén vào thư mục bạn sẽ giữ lại. Nếu đã tải mã nguồn, dùng trực tiếp [chrome-extension](chrome-extension).
3. Mở `chrome://extensions`, bật **Chế độ dành cho nhà phát triển**, chọn **Tải tiện ích đã giải nén** rồi chọn thư mục chứa [manifest.json](chrome-extension/manifest.json).
4. Bấm biểu tượng **EddyDesk**. Trong **Kết nối điện thoại**, nhập IP không kèm cổng và mã LAN. **Không nhập SDK Token của Muse ở đây.** Bấm **Lưu và kiểm tra**, chỉ cấp quyền khi Chrome hiện đúng IP. Nếu cửa sổ đóng, mở lại tiện ích.
5. Khi thấy **Đã kết nối**, mở một trang web, bôi đen một câu và chọn **Nghe tóm tắt**. Để thử kết nối khi Muse đang ngoại tuyến, chọn **Lưu để đọc sau** rồi xem mục **Đọc sau trên điện thoại**.

## Dùng hằng ngày

- Bấm chuột phải để gửi đoạn đã chọn. Nếu bạn gửi cả trang, tiện ích có thể chuyển tiêu đề, URL và tối đa 7.000 ký tự của trang đó. Kiểm tra nội dung và các tham số riêng tư trong URL trước khi gửi.
- Dán tối đa 10 link, mỗi dòng một link, thêm yêu cầu và chọn **Giao việc cho Muse**. Khi mất kết nối, các link được xếp hàng trên máy tính và tự gửi khi kết nối lại. **Giữ bài trên PC** chỉ chuyển bài khi bạn bấm **Chuyển**.
- Chọn **Phím tắt và thông báo** để đặt chế độ gửi nhanh. Các phím gợi ý là `Alt+E` để gửi, `Alt+Shift+P` để tạm dừng hoặc tiếp tục, `Alt+Shift+X` để dừng. Nếu chưa được gán, mở `chrome://extensions/shortcuts`.
- **Nghe rồi mở mic** cần bật tính năng tự mở mic trên điện thoại. **Gửi vào chat Muse** gửi nội dung vào Muse mà không đọc to.
- Trên tab Muse, bạn có thể bật duyệt từng thẻ tương thích bằng điện thoại. **Nhớ trang này** xin thêm quyền trên tên miền đang mở để khôi phục đúng trang đã chọn. Kiểm tra nội dung trên điện thoại trước khi đồng ý. Với giao dịch hoặc thẻ không nhận dạng được, hãy xử lý trực tiếp trong Muse.

## Kết nối và dữ liệu riêng

EddyDesk dùng HTTP nội bộ ở cổng 8788. Mã LAN và nội dung truyền qua mạng không được mã hóa. Không dùng trên Wi-Fi công cộng, không chuyển tiếp cổng ra Internet và không chia sẻ mã. Chrome lưu mã LAN, bài đã giữ và hàng chờ trong hồ sơ trình duyệt trên máy này. Nội dung gửi cho Muse có thể được xử lý qua dịch vụ Muse.

- **Chưa nối Muse** nghĩa là tiện ích đã thấy điện thoại. Kiểm tra ghép nối Muse trong ứng dụng.
- **Mất kết nối** có thể do khác mạng, mạng khách chặn hai thiết bị liên lạc, dịch vụ chưa bật hoặc Chrome chưa có quyền. Kiểm tra IP trên điện thoại và chọn **Lưu và kiểm tra**.
- Khi đổi điện thoại, IP hoặc mã, vào **Kết nối điện thoại → Quên kết nối và xóa hàng chờ gửi** rồi ghép lại. Thao tác này xóa mã, danh sách trang theo dõi và link chờ gửi. Bài đã lưu trên PC vẫn còn.
- Để thu hồi mã cũ, tắt kết nối LAN trên điện thoại. Bật lại sẽ cấp mã mới. Không cần bật LAN khi chỉ dùng điện thoại.

## Dòng lệnh tùy chọn

Nếu có Python 3, mở terminal trong thư mục này. Thay `IP_DIEN_THOAI` bằng IPv4 hiển thị trong EddyDesk.

```sh
python send-to-eddy.py --ip IP_DIEN_THOAI --mode save "https://example.org/"
python send-to-eddy.py --ip IP_DIEN_THOAI --mode read "Đây là một đoạn văn ngắn."
```

Nhập mã LAN khi chương trình hỏi. Lệnh không lưu mã vào tệp, không đọc clipboard và không tự tải trang web trên máy tính. Nội dung ghi trực tiếp vào lệnh có thể lưu trong lịch sử terminal.
