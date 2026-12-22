# SubDub Player (Android Phone + Android TV / TV Box)

External Video Player viết bằng **Kotlin + Media3 (ExoPlayer)** dùng kèm với **CloudStream / Stremio / Nuvio** — tích hợp sẵn **AI đọc phụ đề tiếng Việt (Edge Neural TTS)**, **tự động tìm phụ đề**, và **bộ công cụ Fix TV bị kéo ngang / lệch cạnh phải**.

## Tính năng chính
- **Tương thích cả Điện thoại lẫn Android TV / TV Box** (hỗ trợ cả cảm ứng lẫn điều khiển remote D-pad, có `LEANBACK_LAUNCHER` & TV banner).
- **AI Đọc Phụ Đề (Auto-Dubbing)**:
  - Kết nối thẳng **Microsoft Edge Neural TTS** (`vi-VN-HoaiMyNeural`, `vi-VN-NamMinhNeural`) không cần server trung gian.
  - **Pre-fetch 4 câu tiếp theo** vào cache để phát tức thì, không trễ/khựng.
  - **Tự tăng tốc nhẹ (tối đa 1.45x)** khi câu tiếng Việt dài hơn thời lượng hiển thị.
  - **Audio Ducking mượt** (tự hạ âm lượng phim xuống ~22% khi AI nói, tăng lại 100% khi hết câu).
  - Fallback tự động sang TTS mặc định của máy khi mất mạng hoặc lỗi Edge TTS.
- **Tự tìm phụ đề khi CloudStream không đẩy link sub**:
  - Hứng mọi extra chuẩn (`subs`, `subtitles_location`, `headers`, `title`).
  - Tự động tìm qua **SubDL API** & **OpenSubtitles REST API v1** (ưu tiên tiếng Việt).
  - Ô **Tìm Sub mini** ngay trong player + nút **`Sub -0.5s` / `Sub +0.5s`** chỉnh lệch trực tiếp.
  - Tùy chọn **Dịch EN → VI bằng Gemini API**.
- **Fix TV kéo ngang & lệch cạnh phải (Overscan / Geometry)**:
  - Chỉnh trực tiếp lúc đang xem với **TextureView** (xem thay đổi theo thời gian thực):
    - `scaleX` (thu/giãn ngang để sửa hình bị bẹt/kéo ngang)
    - `scaleY` (thu/giãn dọc)
    - `offsetX` / `offsetY` (dịch khung hình trái/phải/lên/xuống)
    - `padRightPx` (cắt lề phải / overscan khi TV bị lệch cạnh phải)
    - Chế độ khung hình: Fit / Fill / Zoom / 16:9 / 4:3 / Custom
  - Tự động lưu vĩnh viễn trong máy.

## Cấu hình số hiệu & chữ ký
- `applicationId`: `com.subdub.player`
- `versionCode`: `1`
- `versionName`: `1.0.0`
- Xem hướng dẫn tạo keystore cố định để update đè không mất dữ liệu tại [`SIGNING_GUIDE.md`](SIGNING_GUIDE.md).

## Build APK trên GitHub (không cần cài Android Studio nặng máy)
1. Đẩy toàn bộ code này lên repo GitHub.
2. (Khuyên dùng) Thêm 4 GitHub Secrets theo `SIGNING_GUIDE.md` để mọi bản APK sau có cùng chữ ký SHA-256.
3. Vào tab **Actions** → tải file APK (`SubDubPlayer-v1.0.0-b1.apk`) trong mục **Artifacts**.
4. Nếu push tag `v1.0.0` (VD: `git tag v1.0.0 && git push --tags`), GitHub tự tạo luôn trang **Release** kèm file APK.
