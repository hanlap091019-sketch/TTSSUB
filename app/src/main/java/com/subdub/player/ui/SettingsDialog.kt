package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.subdub.player.R
import com.subdub.player.data.LanConfigServer
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSettingsBinding
import com.subdub.player.tts.EdgeTtsClient
import com.subdub.player.tts.SystemTtsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.util.Locale
import java.util.UUID

class SettingsDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onSaved: (() -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogSettingsBinding
    private var lanServer: LanConfigServer? = null
    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var testPlayer: MediaPlayer? = null
    private var previewSystemTts: TextToSpeech? = null
    private var previewSystemTtsReady = false
    private var previewEngineLabel = "System TTS"

    private data class SystemVoiceItem(val name: String, val label: String, val langCode: String)
    private val systemVoices = mutableListOf<SystemVoiceItem>()
    private var selectedSystemVoiceName: String = ""
    private var selectedEdgeVoice: String = PrefsManager.VOICE_HOAI_MY
    private var selectedSubLangs: String = "VI,EN"
    private var selectedGoogleTtsLang: String = "vi"

    private val subLangPresets = listOf(
        "VI,EN" to "🇻🇳 Vietnamese + 🇺🇸 English (VI,EN)",
        "EN" to "🇺🇸 English only (EN)",
        "VI" to "🇻🇳 Vietnamese only (VI)",
        "ES,EN" to "🇪🇸 Spanish + English (ES,EN)",
        "FR,EN" to "🇫🇷 French + English (FR,EN)",
        "DE,EN" to "🇩🇪 German + English (DE,EN)",
        "PT,EN" to "🇧🇷 Portuguese + English (PT,EN)",
        "IT,EN" to "🇮🇹 Italian + English (IT,EN)",
        "RU,EN" to "🇷🇺 Russian + English (RU,EN)",
        "ID,EN" to "🇮🇩 Indonesian + English (ID,EN)",
        "TH,EN" to "🇹🇭 Thai + English (TH,EN)",
        "ZH,EN" to "🇨🇳 Chinese + English (ZH,EN)",
        "KO,EN" to "🇰🇷 Korean + English (KO,EN)",
        "JA,EN" to "🇯🇵 Japanese + English (JA,EN)",
        "AR,EN" to "🇸🇦 Arabic + English (AR,EN)",
        "HI,EN" to "🇮🇳 Hindi + English (HI,EN)"
    )

    private val edgeVoiceCatalog = listOf(
        "vi-VN-HoaiMyNeural" to "🇻🇳 Hoài My (VN Female)",
        "vi-VN-NamMinhNeural" to "🇻🇳 Nam Minh (VN Male)",
        "en-US-EmmaMultilingualNeural" to "🇺🇸 Emma Multilingual (EN/Multi Female)",
        "en-US-AndrewMultilingualNeural" to "🇺🇸 Andrew Multilingual (EN/Multi Male)",
        "en-US-AriaNeural" to "🇺🇸 Aria (US Female)",
        "en-US-GuyNeural" to "🇺🇸 Guy (US Male)",
        "en-GB-SoniaNeural" to "🇬🇧 Sonia (UK Female)",
        "en-GB-RyanNeural" to "🇬🇧 Ryan (UK Male)",
        "es-ES-ElviraNeural" to "🇪🇸 Elvira (Spanish Female)",
        "es-MX-DaliaNeural" to "🇲🇽 Dalia (Mexican Spanish Female)",
        "fr-FR-DeniseNeural" to "🇫🇷 Denise (French Female)",
        "de-DE-KatjaNeural" to "🇩🇪 Katja (German Female)",
        "pt-BR-FranciscaNeural" to "🇧🇷 Francisca (Portuguese BR Female)",
        "it-IT-ElsaNeural" to "🇮🇹 Elsa (Italian Female)",
        "ru-RU-SvetlanaNeural" to "🇷🇺 Svetlana (Russian Female)",
        "id-ID-GadisNeural" to "🇮🇩 Gadis (Indonesian Female)",
        "th-TH-PremwadeeNeural" to "🇹🇭 Premwadee (Thai Female)",
        "zh-CN-XiaoxiaoNeural" to "🇨🇳 Xiaoxiao (Chinese Female)",
        "ko-KR-SunHiNeural" to "🇰🇷 Sun-Hi (Korean Female)",
        "ja-JP-NanamiNeural" to "🇯🇵 Nanami (Japanese Female)",
        "hi-IN-SwaraNeural" to "🇮🇳 Swara (Hindi Female)"
    )

    private val googleTtsLangCatalog = listOf(
        "vi" to "🇻🇳 Vietnamese (vi)",
        "en" to "🇺🇸 English (en)",
        "es" to "🇪🇸 Spanish (es)",
        "fr" to "🇫🇷 French (fr)",
        "de" to "🇩🇪 German (de)",
        "pt" to "🇧🇷 Portuguese (pt)",
        "it" to "🇮🇹 Italian (it)",
        "ru" to "🇷🇺 Russian (ru)",
        "id" to "🇮🇩 Indonesian (id)",
        "th" to "🇹🇭 Thai (th)",
        "zh-CN" to "🇨🇳 Chinese (zh-CN)",
        "ko" to "🇰🇷 Korean (ko)",
        "ja" to "🇯🇵 Japanese (ja)",
        "hi" to "🇮🇳 Hindi (hi)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.88f).toInt().coerceIn(340, 720),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        lanServer = LanConfigServer(context, prefs) {
            binding.root.post {
                loadPrefsIntoUi()
                onSaved?.invoke()
            }
        }
        val lanUrl = lanServer?.start()
        binding.tvLanConfigUrl.text = if (!lanUrl.isNullOrBlank()) {
            context.getString(R.string.settings_lan_ready, lanUrl)
        } else {
            context.getString(R.string.settings_lan_failed)
        }

        selectedSystemVoiceName = prefs.systemTtsVoice
        selectedEdgeVoice = prefs.edgeVoice
        selectedSubLangs = prefs.preferredSubLanguages
        selectedGoogleTtsLang = prefs.googleTtsLang
        loadPrefsIntoUi()
        initSystemTtsVoiceDiscovery()

        binding.btnPickAppLanguage.setOnClickListener { openAppLanguageDialog() }
        binding.btnPickSubLanguages.setOnClickListener { openSubLanguagePickerDialog() }
        binding.btnPickEdgeVoice.setOnClickListener { openEdgeVoicePickerDialog() }
        binding.btnPickGoogleTtsLang.setOnClickListener { openGoogleTtsLangPickerDialog() }
        binding.btnPickSystemVoice.setOnClickListener { openSystemVoicePickerDialog() }

        binding.btnOpenTtsSettings.setOnClickListener {
            val opened = runCatching {
                context.startActivity(
                    Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching {
                    context.startActivity(
                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }

        binding.btnTestVoice.setOnClickListener {
            val checkedId = binding.rgVoice.checkedRadioButtonId
            if (checkedId == binding.rbSystemTts.id) {
                val chosenLang = systemVoices.firstOrNull { it.name == selectedSystemVoiceName }?.langCode ?: "vi"
                speakSystemTtsSample(selectedSystemVoiceName, sampleTextForLang(chosenLang))
                return@setOnClickListener
            }

            val isGoogle = checkedId == binding.rbGoogleBac.id
            val testText = if (isGoogle) {
                sampleTextForLang(selectedGoogleTtsLang)
            } else {
                sampleTextForLang(selectedEdgeVoice.substringBefore("-"))
            }
            val label = if (isGoogle) "Google TTS ($selectedGoogleTtsLang)" else "Edge AI ($selectedEdgeVoice)"

            binding.btnTestVoice.isEnabled = false
            binding.tvTestVoiceStatus.text = "Testing $label..."
            dialogScope.launch {
                val client = EdgeTtsClient(context.cacheDir)
                val (file, errMsg) = try {
                    val f = if (isGoogle) {
                        client.synthesizeViaGoogleFallback(testText, selectedGoogleTtsLang)
                    } else {
                        client.synthesizeToFile(
                            text = testText,
                            voice = selectedEdgeVoice,
                            ratePercent = 5
                        )
                    }
                    f to client.lastError
                } finally {
                    client.close()
                }
                binding.btnTestVoice.isEnabled = true
                if (file != null && file.exists()) {
                    val volPct = SystemTtsHelper.getMediaVolumePercent(context)
                    binding.tvTestVoiceStatus.text = if (volPct == 0) {
                        "⚠ Media volume is 0%! Increase TV volume."
                    } else {
                        "OK! Playing $label (vol $volPct%)..."
                    }
                    runCatching {
                        testPlayer?.release()
                        testPlayer = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            FileInputStream(file).use { fis ->
                                setDataSource(fis.fd)
                            }
                            prepare()
                            setVolume(1.0f, 1.0f)
                            setOnCompletionListener {
                                it.release()
                                if (testPlayer === it) testPlayer = null
                                binding.tvTestVoiceStatus.text = "✓ $label OK! (vol $volPct%)"
                            }
                            setOnErrorListener { player, what, extra ->
                                player.release()
                                if (testPlayer === player) testPlayer = null
                                binding.tvTestVoiceStatus.text = "Audio error ($what/$extra) — $label"
                                true
                            }
                            start()
                        }
                    }.onFailure { e ->
                        binding.tvTestVoiceStatus.text = "Audio error: ${e.message}"
                    }
                } else {
                    binding.tvTestVoiceStatus.text = "Error: ${errMsg ?: "unknown"}"
                }
            }
        }

        binding.seekDuck.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvDuckLabel.text = context.getString(R.string.settings_duck_label, progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val rate = 0.75f + progress / 100f
                binding.tvRateLabel.text = context.getString(R.string.settings_rate_label, rate)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnCancelSettings.setOnClickListener { dismiss() }
        binding.btnSaveSettings.setOnClickListener {
            when (binding.rgVoice.checkedRadioButtonId) {
                binding.rbSystemTts.id -> prefs.ttsEngine = "system"
                binding.rbGoogleBac.id -> prefs.ttsEngine = "google"
                else -> prefs.ttsEngine = "edge"
            }

            prefs.edgeVoice = selectedEdgeVoice
            prefs.googleTtsLang = selectedGoogleTtsLang
            prefs.preferredSubLanguages = selectedSubLangs
            prefs.systemTtsVoice = selectedSystemVoiceName
            prefs.duckVolume = binding.seekDuck.progress / 100f
            prefs.baseSpeechRate = 0.75f + binding.seekRate.progress / 100f
            prefs.autoSearchSub = binding.cbAutoSearch.isChecked
            prefs.showSubtitleText = binding.cbShowSubText.isChecked
            prefs.subDlApiKey = binding.etSubDlKey.text.toString()
            prefs.subSourceApiKey = binding.etSubSourceKey.text.toString()
            prefs.openSubtitlesApiKey = binding.etOpenSubKey.text.toString()
            prefs.geminiApiKey = binding.etGeminiKey.text.toString()

            onSaved?.invoke()
            dismiss()
        }
    }

    private fun sampleTextForLang(langCode: String): String {
        val code = langCode.lowercase(Locale.US).substringBefore("-").substringBefore("_")
        return when (code) {
            "vi" -> context.getString(R.string.sample_tts_vi)
            "es" -> "Hola, la voz de inteligencia artificial funciona muy bien."
            "fr" -> "Bonjour, la voix IA fonctionne parfaitement."
            "de" -> "Hallo, die KI-Stimme funktioniert einwandfrei."
            "pt" -> "Olá, a voz de inteligência artificial está funcionando muito bem."
            "it" -> "Ciao, la voce AI funziona perfettamente."
            "ru" -> "Привет, голосовой синтезатор работает отлично."
            "id" -> "Halo, suara AI berjalan dengan sangat lancar."
            "th" -> "สวัสดี เสียง AI กำลังทำงานอย่างราบรื่น"
            "zh" -> "你好，AI语音配音运行非常流畅。"
            "ko" -> "안녕하세요, AI 음성 더빙이 부드럽게 작동하고 있습니다."
            "ja" -> "こんにちは、AI音声吹き替えはスムーズに動作しています。"
            else -> context.getString(R.string.sample_tts_en)
        }
    }

    private fun openAppLanguageDialog() {
        val currentTags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val checkedIdx = when {
            currentTags.startsWith("en") -> 1
            currentTags.startsWith("vi") -> 2
            else -> 0
        }
        val labels = arrayOf(
            context.getString(R.string.lang_auto),
            context.getString(R.string.lang_english),
            context.getString(R.string.lang_vietnamese)
        )
        AlertDialog.Builder(context)
            .setTitle(R.string.lang_dialog_title)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val locales = when (which) {
                    1 -> LocaleListCompat.forLanguageTags("en")
                    2 -> LocaleListCompat.forLanguageTags("vi")
                    else -> LocaleListCompat.getEmptyLocaleList()
                }
                AppCompatDelegate.setApplicationLocales(locales)
                dialog.dismiss()
                dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun openSubLanguagePickerDialog() {
        val labels = subLangPresets.map { it.second }.toTypedArray()
        val currentIdx = subLangPresets.indexOfFirst { it.first.equals(selectedSubLangs, ignoreCase = true) }
            .coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle(R.string.settings_sub_lang_label)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                selectedSubLangs = subLangPresets[which].first
                updatePickerLabels()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun openEdgeVoicePickerDialog() {
        val labels = edgeVoiceCatalog.map { it.second }.toTypedArray()
        val currentIdx = edgeVoiceCatalog.indexOfFirst { it.first == selectedEdgeVoice }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Microsoft Edge Neural Voices")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                selectedEdgeVoice = edgeVoiceCatalog[which].first
                binding.rbEdgeAi.isChecked = true
                updatePickerLabels()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun openGoogleTtsLangPickerDialog() {
        val labels = googleTtsLangCatalog.map { it.second }.toTypedArray()
        val currentIdx = googleTtsLangCatalog.indexOfFirst { it.first.equals(selectedGoogleTtsLang, ignoreCase = true) }
            .coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Google Translate TTS Language")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                selectedGoogleTtsLang = googleTtsLangCatalog[which].first
                binding.rbGoogleBac.isChecked = true
                updatePickerLabels()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun updatePickerLabels() {
        val currentTags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val appLangLabel = when {
            currentTags.startsWith("en") -> context.getString(R.string.lang_english)
            currentTags.startsWith("vi") -> context.getString(R.string.lang_vietnamese)
            else -> context.getString(R.string.lang_auto)
        }
        binding.btnPickAppLanguage.text = "🌐 $appLangLabel  ▾"

        val subPresetLabel = subLangPresets.firstOrNull { it.first.equals(selectedSubLangs, ignoreCase = true) }?.second
            ?: selectedSubLangs
        binding.btnPickSubLanguages.text = "$subPresetLabel  ▾"

        val edgeLabel = edgeVoiceCatalog.firstOrNull { it.first == selectedEdgeVoice }?.second ?: selectedEdgeVoice
        binding.btnPickEdgeVoice.text = context.getString(R.string.settings_edge_voice_btn, edgeLabel)

        val gLangLabel = googleTtsLangCatalog.firstOrNull { it.first.equals(selectedGoogleTtsLang, ignoreCase = true) }?.second
            ?: selectedGoogleTtsLang
        binding.btnPickGoogleTtsLang.text = context.getString(R.string.settings_gtts_lang_btn, gLangLabel)
    }

    private fun initSystemTtsVoiceDiscovery() {
        previewSystemTts = SystemTtsHelper.create(context) { tts, engineLabel, success ->
            previewSystemTts = tts
            previewEngineLabel = engineLabel
            previewSystemTtsReady = success

            if (success) {
                SystemTtsHelper.applyPlaybackAudioAttributes(tts)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        binding.root.post {
                            if (isShowing) {
                                val vol = SystemTtsHelper.getMediaVolumePercent(context)
                                binding.tvTestVoiceStatus.text = "🔊 Speaking via $previewEngineLabel (vol $vol%)..."
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        binding.root.post {
                            if (isShowing) {
                                binding.tvTestVoiceStatus.text = "✓ $previewEngineLabel OK!"
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        binding.root.post {
                            if (isShowing) {
                                binding.tvTestVoiceStatus.text = "Error: $previewEngineLabel failed — check TTS voice data."
                            }
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        binding.root.post {
                            if (isShowing) {
                                binding.tvTestVoiceStatus.text = "Error ($errorCode): $previewEngineLabel failed — check TTS Settings."
                            }
                        }
                    }
                })
            }

            binding.root.post {
                if (!isShowing) return@post
                refreshSystemVoiceList(announceStatus = true)
                if (success && systemVoices.size <= 1) {
                    dialogScope.launch {
                        delay(650L)
                        if (isShowing) refreshSystemVoiceList(announceStatus = true)
                    }
                }
            }
        }
    }

    private fun refreshSystemVoiceList(announceStatus: Boolean) {
        val tts = previewSystemTts
        val primaryLang = selectedSubLangs.substringBefore(",").lowercase(Locale.US).ifBlank { "vi" }
        val voices = if (tts != null && previewSystemTtsReady) {
            SystemTtsHelper.listVoices(tts, primaryLang)
        } else {
            emptyList()
        }

        systemVoices.clear()
        systemVoices.add(SystemVoiceItem("", "$previewEngineLabel: Default", primaryLang))
        voices.forEachIndexed { index, v ->
            val tag = v.locale?.toLanguageTag().orEmpty()
            val shortName = v.name
                .removePrefix("vi-vn-x-")
                .removePrefix("en-us-x-")
                .removePrefix("en-gb-x-")
            val mode = if (v.isNetworkConnectionRequired) "Online" else "Offline"
            systemVoices.add(
                SystemVoiceItem(
                    name = v.name,
                    label = "#${index + 1} [$tag] $shortName • $mode",
                    langCode = v.locale?.language ?: primaryLang
                )
            )
        }

        updateSystemVoiceButtonLabel(voices.size)
        if (announceStatus) {
            val volPct = SystemTtsHelper.getMediaVolumePercent(context)
            val engines = SystemTtsHelper.getInstalledEnginesLabel(tts)
            binding.tvTestVoiceStatus.text = when {
                !previewSystemTtsReady -> "$previewEngineLabel not ready (engines: $engines) — open Android TTS Settings."
                voices.isEmpty() -> "$previewEngineLabel: 0 voices installed (engines: $engines, vol $volPct%)."
                volPct == 0 -> "⚠ Media vol is 0%! $previewEngineLabel: ${voices.size} voices ready."
                else -> "$previewEngineLabel: ${voices.size} voices ready (vol $volPct%)."
            }
        }
    }

    private fun updateSystemVoiceButtonLabel(voiceCount: Int) {
        val currentLabel = systemVoices.firstOrNull { it.name == selectedSystemVoiceName }?.label
            ?: if (selectedSystemVoiceName.isNotBlank()) selectedSystemVoiceName else "$previewEngineLabel: Default"
        val countHint = if (voiceCount > 0) " [$voiceCount]" else ""
        binding.btnPickSystemVoice.text = "🎙 $currentLabel$countHint  ▾"
    }

    private fun openSystemVoicePickerDialog() {
        refreshSystemVoiceList(announceStatus = false)
        if (!previewSystemTtsReady || systemVoices.size <= 1) {
            val engines = SystemTtsHelper.getInstalledEnginesLabel(previewSystemTts)
            binding.tvTestVoiceStatus.text = "$previewEngineLabel: no voices found (engines: $engines). Open Android TTS Settings."
            return
        }

        val labels = systemVoices.map { it.label }.toTypedArray()
        var chosenIdx = systemVoices.indexOfFirst { it.name == selectedSystemVoiceName }.coerceAtLeast(0)

        AlertDialog.Builder(context)
            .setTitle("$previewEngineLabel (${systemVoices.size - 1} voices)")
            .setSingleChoiceItems(labels, chosenIdx) { _, which ->
                chosenIdx = which
                val picked = systemVoices[which]
                selectedSystemVoiceName = picked.name
                binding.rbSystemTts.isChecked = true
                updateSystemVoiceButtonLabel(systemVoices.size - 1)
                speakSystemTtsSample(picked.name, sampleTextForLang(picked.langCode))
            }
            .setPositiveButton(R.string.btn_ok) { dialog, _ ->
                selectedSystemVoiceName = systemVoices[chosenIdx].name
                binding.rbSystemTts.isChecked = true
                updateSystemVoiceButtonLabel(systemVoices.size - 1)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun speakSystemTtsSample(voiceName: String, text: String) {
        val tts = previewSystemTts
        if (tts == null || !previewSystemTtsReady) {
            binding.tvTestVoiceStatus.text = "Device TTS not ready — open Android TTS Settings."
            return
        }
        val volPct = SystemTtsHelper.getMediaVolumePercent(context)
        if (volPct == 0) {
            binding.tvTestVoiceStatus.text = "⚠ Media volume is 0%! Increase TV volume."
        }
        SystemTtsHelper.applyPlaybackAudioAttributes(tts)
        val matched = if (voiceName.isNotBlank()) {
            runCatching { tts.voices?.firstOrNull { it.name == voiceName } }.getOrNull()
        } else {
            null
        }
        if (matched != null) {
            tts.voice = matched
        } else {
            val primaryLang = selectedSubLangs.substringBefore(",").lowercase(Locale.US).ifBlank { "vi" }
            val okLang = SystemTtsHelper.applyBestAvailableLanguage(tts, primaryLang)
            if (!okLang) {
                binding.tvTestVoiceStatus.text = "Error: $previewEngineLabel has no voice data installed."
                return
            }
        }
        tts.setSpeechRate(0.75f + binding.seekRate.progress / 100f)
        val res = runCatching {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, SystemTtsHelper.buildSpeakParams(), UUID.randomUUID().toString())
        }.getOrDefault(TextToSpeech.ERROR)
        val label = systemVoices.firstOrNull { it.name == voiceName }?.label ?: previewEngineLabel
        if (res != TextToSpeech.SUCCESS) {
            binding.tvTestVoiceStatus.text = "Error: speak()=$res ($label) — check TV TTS Settings."
        } else if (volPct > 0) {
            binding.tvTestVoiceStatus.text = "Testing $label (vol $volPct%)..."
        }
    }

    private fun loadPrefsIntoUi() {
        when (prefs.ttsEngine) {
            "system" -> binding.rbSystemTts.isChecked = true
            "google" -> binding.rbGoogleBac.isChecked = true
            else -> binding.rbEdgeAi.isChecked = true
        }
        selectedEdgeVoice = prefs.edgeVoice
        selectedSubLangs = prefs.preferredSubLanguages
        selectedGoogleTtsLang = prefs.googleTtsLang
        selectedSystemVoiceName = prefs.systemTtsVoice
        updatePickerLabels()
        updateSystemVoiceButtonLabel((systemVoices.size - 1).coerceAtLeast(0))

        val duckPct = (prefs.duckVolume * 100f).toInt().coerceIn(0, 100)
        binding.seekDuck.progress = duckPct
        binding.tvDuckLabel.text = context.getString(R.string.settings_duck_label, duckPct)

        val rateProgress = ((prefs.baseSpeechRate - 0.75f) * 100f).toInt().coerceIn(0, 85)
        binding.seekRate.progress = rateProgress
        binding.tvRateLabel.text = context.getString(R.string.settings_rate_label, prefs.baseSpeechRate)

        binding.cbAutoSearch.isChecked = prefs.autoSearchSub
        binding.cbShowSubText.isChecked = prefs.showSubtitleText
        binding.etSubDlKey.setText(prefs.subDlApiKey)
        binding.etSubSourceKey.setText(prefs.subSourceApiKey)
        binding.etOpenSubKey.setText(prefs.openSubtitlesApiKey)
        binding.etGeminiKey.setText(prefs.geminiApiKey)
    }

    override fun dismiss() {
        lanServer?.stop()
        lanServer = null
        runCatching {
            testPlayer?.stop()
            testPlayer?.release()
        }
        testPlayer = null
        runCatching {
            previewSystemTts?.stop()
            previewSystemTts?.shutdown()
        }
        previewSystemTts = null
        dialogScope.cancel()
        super.dismiss()
    }
}
