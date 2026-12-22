# Hướng dẫn Ký số (Signing) & Update đè lên không mất dữ liệu

Để các bản cập nhật sau **cài đè trực tiếp** lên điện thoại / Android TV / TV Box mà **không phải gỡ bản cũ** (giữ nguyên API key và thông số fix TV), Android yêu cầu 3 yếu tố giữ cố định:

1. **`applicationId`** trong `app/build.gradle.kts`: luôn là `"com.subdub.player"` (KHÔNG đổi).
2. **`versionCode`**: mỗi lần update phải **tăng thêm 1** (`1` -> `2` -> `3`...). `versionName` đổi tương ứng (`"1.0.0"` -> `"1.0.1"`).
3. **Cùng 1 Keystore ký APK** (cùng mã vân tay `SHA-256`).

---

## Bước 1: Tạo Keystore cố định (chỉ làm 1 lần duy nhất)

Chạy lệnh sau trên máy tính có cài Java (`keytool`):

```bash
keytool -genkeypair -v \
  -keystore subdub-release.jks \
  -alias subdub \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

> Lưu file `subdub-release.jks` và mật khẩu ở nơi an toàn (Google Drive cá nhân). **Không commit file `.jks` lên repo GitHub!**

---

## Bước 2: Mã hóa Base64 để đưa vào GitHub Secrets

- **Linux / macOS:**
  ```bash
  base64 -w 0 subdub-release.jks > keystore.b64
  ```
- **Windows (PowerShell):**
  ```powershell
  [Convert]::ToBase64String([IO.File]::ReadAllBytes("subdub-release.jks")) | Set-Content keystore.b64
  ```

---

## Bước 3: Thêm 4 Secrets vào GitHub Repo

Vào repo trên GitHub → **Settings** → **Secrets and variables** → **Actions** → **New repository secret**:

| Tên Secret | Giá trị |
| :--- | :--- |
| `ANDROID_KEYSTORE_BASE64` | Toàn bộ nội dung file `keystore.b64` (1 dòng) |
| `KEYSTORE_PASSWORD` | Mật khẩu bạn đặt cho file `.jks` |
| `KEY_ALIAS` | `subdub` (hoặc alias bạn chọn) |
| `KEY_PASSWORD` | Mật khẩu của alias (thường giống mật khẩu keystore) |

---

## Bước 4: Kiểm tra chữ ký trên mỗi lần Build

Mở tab **Actions** → chọn lần build mới nhất → xem mục **Summary**:
Workflow tự động chạy `apksigner verify --print-certs` và in ra **SHA-256 digest**. Chỉ cần thấy mã `SHA-256` giống hệt bản trước là chắc chắn cài đè thành công 100%!
