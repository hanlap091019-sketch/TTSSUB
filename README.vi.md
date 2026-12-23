<div align="center">

# 🎬 SubDub Player

**Trình Phát Video External Cho Điện Thoại & Android TV — Tự Đọc Phụ Đề Bằng AI & Phụ Đề Song Ngữ**

[![Latest Release](https://img.shields.io/github/v/release/hanlap091019-sketch/TTSSUB?style=for-the-badge&color=38BDF8&label=Phiên%20bản)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)
[![Direct APK](https://img.shields.io/badge/Tải%20trực%20tiếp-APK%20không%20nén-4ADE80?style=for-the-badge&logo=android&logoColor=black)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest/download/SubDubPlayer-latest.apk)
[![Platform](https://img.shields.io/badge/Android-6.0%2B%20%7C%20ĐT%20%26%20TV%20Box-0284C7?style=for-the-badge)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)

**[🇬🇧 English](README.md)** | **🇻🇳 Tiếng Việt**

</div>

---

**SubDub Player** là trình phát video độc lập (External Player) viết bằng **Kotlin + Media3 (ExoPlayer)** cho cả **Điện thoại Android** lẫn **Android TV / TV Box**. Hoạt động mượt mà cùng **CloudStream**, **Stremio**, **Nuvio** và file video trên máy — tích hợp sẵn **AI thuyết minh phụ đề tiếng Việt/Anh thời gian thực**, **phụ đề song ngữ**, **tìm phụ đề 4 nguồn** và **bộ chỉnh khung hình sửa lỗi TV bị kéo 3:2 / lệch phải**.

---

## ✨ Tính năng nổi bật

### 🔊 AI Thuyết Minh Phụ Đề Thời Gian Thực
- **Microsoft Edge Neural TTS**: Kết nối trực tiếp qua **WebSocket bền bỉ (Persistent WebSocket)** kèm bộ đệm tải trước 6 câu kế tiếp — giọng đọc tự nhiên, phản hồi tức thì, không cần máy chủ trung gian.
- **Google Speech Services / Giọng đọc hệ thống**: Hỗ trợ chọn trực tiếp giọng Bắc / Nam có sẵn trên máy, tích hợp **tự hiệu chuẩn tốc độ theo từng giọng & tự đọc nhanh câu dài (tới 2.35x)** kèm bảo vệ đuôi câu để không bao giờ bị nuốt chữ hay lệch thoại.
- **Google Translate TTS**: Tích hợp sẵn tùy chọn đọc qua HTTPS và tự động dự phòng khi cần.
- **Audio Ducking thông minh**: Tự động hạ âm lượng phim (mặc định `22%`) khi AI nói và tăng lại mượt mà khi dứt câu.

### 💬 Phụ Đề Song Ngữ (2 Phụ Đề) & Tùy Chỉnh Trực Tiếp
- **Hiển thị 2 dòng kiểu rạp**: **Phụ đề 1 (chữ trắng viền đen — AI đọc)** + **Phụ đề 2 (chữ vàng rạp viền đen, cỡ gọn hơn)**, hỗ trợ đảo vị trí trên/dưới chỉ với 1 chạm.
- **4 cách bật Song ngữ cực tiện**:
  1. **Tự động với phụ đề đính kèm**: Phim có sẵn sub tiếng Anh đính kèm + nạp thêm sub Việt → tự động hiển thị song ngữ Việt–Anh.
  2. **Chọn ngay trong `Tìm Sub`**: Chọn nạp vào **Sub 1 (Chính)** hoặc **Sub 2 (Song ngữ)**.
  3. **Mở file `.srt` / `.vtt` / `.ass` từ máy**: Chọn riêng file cho Sub 1 và Sub 2.
  4. **Dịch bằng Gemini AI**: Tự động giữ lại bản gốc làm Sub 2 Song ngữ khớp thời gian 100%.
- **Chỉnh Sub trực tiếp trên phim**: Bật/tắt ẩn hiện chữ (ẩn chữ AI vẫn đọc), chỉnh **cỡ chữ** (`12sp`–`40sp`), **độ cao thấp**, **lệch giờ** (`-0.5s` / `+0.5s`) xem trước trực tiếp không cần thoát phim.

### 🔍 Tìm Phụ Đề Song Song 4 Nguồn
- Tách riêng từng tab rõ ràng (`Tất cả` | `Free` | `SubSource` | `SubDL` | `OpenSub`):
  - **Tab Free (không cần API key)**: Dùng ngay lập tức, tự nhận diện phim qua IMDb/Cinemeta.
  - Hỗ trợ thêm key miễn phí từ **SubSource**, **SubDL**, **OpenSubtitles**.
- **Nhập Key từ điện thoại qua Wi-Fi (LAN Web Config)**: Quét/mở địa chỉ IP nội bộ trên điện thoại để dán API key cho Android TV / TV Box cực nhanh, không cần gõ bằng remote.

### 📺 Tối Ưu Cho Cả Điện Thoại & Android TV / TV Box
- **Tương thích External Player**: Nhận link từ **CloudStream** (hỗ trợ danh sách nhiều server & luồng HLS đặc thù), **Stremio**, **Nuvio**, trình quản lý file và menu Chia sẻ (Share).
- **Lịch sử & Xem tiếp thông minh**: Tự động lưu vị trí đang xem mỗi 5 giây, giữ lại phụ đề lần trước và mốc lệch giờ để mở lại là **Xem tiếp** ngay đúng đoạn đang dở.
- **Cử chỉ vuốt trên điện thoại**: Vuốt trái chỉnh độ sáng, vuốt phải chỉnh âm lượng, vuốt ngang tua phim, chạm đúp trái/phải tua `±10s`.
- **Fix TV bị ép 3:2 / kéo ngang / lệch cạnh phải**: Khóa chuẩn `16:9`, chỉnh `scaleX`/`scaleY`, dịch khung hình, cắt lề phải (overscan) xem trực tiếp và lưu vĩnh viễn.
- **Hỗ trợ song ngữ giao diện**: Tiếng Việt & Tiếng Anh (tự theo ngôn ngữ máy hoặc đổi nhanh trong Cài đặt).

---

## 📥 Tải Về & Cài Đặt

Tải thẳng file **`.apk` không nén** — cài đè trực tiếp không mất dữ liệu:

👉 **[Tải SubDubPlayer-latest.apk](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest/download/SubDubPlayer-latest.apk)**

Hoặc xem danh sách các phiên bản tại **[Trang Releases](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)**.

---

## 🚀 Cách Dùng Làm Trình Phát Ngoài (External Player)

| Ứng dụng | Cách bật |
| :--- | :--- |
| **CloudStream** | `Cài đặt` → `Trình phát` → chọn **Trình phát ngoài** → chọn **SubDub Player** |
| **Stremio** | `Settings` → `Playback` / `Player` → bật **External Player** → chọn **SubDub Player** |
| **Nuvio** | `Settings` → `Playback` → `Player` → chọn **External** (hoặc nhấn giữ link phim → *Open in external player*) → chọn **SubDub Player** |
| **File trên máy** | Mở **SubDub Player** → bấm **Mở file video** (hoặc mở trực tiếp từ trình duyệt file) |

---

## 📱 Gửi API Key Từ Điện Thoại Sang Android TV / TV Box (Qua Wi-Fi)

Không cần bấm từng ký tự bằng remote TV — SubDub Player tích hợp sẵn **trang cấu hình Wi-Fi nội bộ** (chỉ bật khi bạn đang mở cửa sổ Cài đặt và tự tắt ngay khi đóng):

1. Đảm bảo **điện thoại** và **Android TV / TV Box** đang bắt chung **1 mạng Wi-Fi**.
2. Trên TV, mở **SubDub Player** → vào **⚙ Cài đặt AI / API Sub** (giữ nguyên cửa sổ Cài đặt đang mở trên màn hình).
3. Xem dòng nền xanh ở trên cùng cửa sổ Cài đặt — app sẽ hiện địa chỉ nội bộ dạng **`http://192.168.1.x:8787`**.
4. Mở trình duyệt trên **điện thoại** (Chrome / Safari) và gõ đúng địa chỉ đó vào thanh URL.
5. Dán các API key miễn phí (tùy chọn: **SubSource**, **SubDL**, **OpenSubtitles**, **Gemini**) hoặc chỉnh giọng đọc → bấm **Lưu** là TV nhận cấu hình ngay lập tức!
6. Đóng cửa sổ Cài đặt trên TV → cổng Wi-Fi tạm thời sẽ tự động đóng lại hoàn toàn.

> **Lưu ý:** Không có API key app vẫn chạy bình thường! Tab phụ đề **Free** và các giọng đọc **Edge AI / Google Speech / Google Translate** đều miễn phí không cần key.

---

<div align="center">

Nếu thấy **SubDub Player** hữu ích, hãy tặng dự án 1 ⭐ trên GitHub nhé!

</div>
