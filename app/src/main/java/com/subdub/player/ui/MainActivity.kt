package com.subdub.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.subdub.player.BuildConfig
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            launchPlayer(uri, binding.etVideoTitle.text.toString().ifBlank { uri.lastPathSegment ?: "Video" })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)

        binding.tvVersionInfo.text =
            "Phiên bản: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})  •  ID: ${BuildConfig.APPLICATION_ID}"

        if (prefs.lastUrl.isNotBlank()) {
            binding.etStreamUrl.setText(prefs.lastUrl)
        }

        binding.btnPlayUrl.setOnClickListener {
            val url = binding.etStreamUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "Vui lòng dán link stream trước!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.lastUrl = url
            val title = binding.etVideoTitle.text.toString().trim()
            launchPlayer(Uri.parse(url), title)
        }

        binding.btnOpenFile.setOnClickListener {
            openFileLauncher.launch(arrayOf("video/*"))
        }

        binding.btnSettings.setOnClickListener {
            SettingsDialog(this, prefs).show()
        }

        binding.btnOpenSubGuide.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Mẹo Fix TV bị kéo ngang & lệch phải")
                .setMessage(
                    "Khi mở video trong SubDub Player:\n\n" +
                        "1. Bấm phím OK / Chạm màn hình -> chọn [Màn hình TV].\n" +
                        "2. Bấm [Fix kéo ngang] (hoặc giảm scaleX xuống 0.85 - 0.92) nếu hình bị bẹt/giãn ngang.\n" +
                        "3. Bấm [Fix lệch phải] (hoặc tăng Cắt lề phải / giảm Dịch ngang âm) nếu cạnh phải bị lệch hoặc tràn viền.\n" +
                        "4. Bấm [Lưu & Đóng] -> App sẽ tự động nhớ cài đặt này cho mọi phim sau!"
                )
                .setPositiveButton("Đã hiểu", null)
                .show()
        }
    }

    private fun launchPlayer(uri: Uri, title: String) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            if (title.isNotBlank()) {
                putExtra("title", title)
            }
        }
        startActivity(intent)
    }
}
