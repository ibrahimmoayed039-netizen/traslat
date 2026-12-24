package com.ibrahim.dublive

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import kotlin.concurrent.thread
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data ?: return@registerForActivityResult
        if (r.resultCode == RESULT_OK) {
            stopService(Intent(this, DubService::class.java)) // لتطبيق الإعدادات الجديدة
            startForegroundService(
                Intent(this, DubService::class.java).putExtra("code", r.resultCode).putExtra("data", data))
        }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.RECORD_AUDIO] == false) toast("يلزم إذن تسجيل الصوت")
        else projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var srt = ""

    private val saveSrt = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { it.write(srt.toByteArray()) }
            status = "تم حفظ الترجمة"
        }
    }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            busy = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val lang = prefs.getString("lang", "en")!!
            val fix = Corrector.config(prefs)
            var note = if (prefs.getBoolean("fix", false) && fix == null) "بيانات المزود ناقصة، لم يتم التصحيح" else ""
            thread {
                val result = runCatching { translateVideo(applicationContext, uri, lang, fix, { s -> runOnUiThread { status = s } }, { note = it }) }
                runOnUiThread {
                    busy = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    result.onSuccess { srt = it; status = "اكتملت الترجمة، احفظ الملف. $note"; saveSrt.launch("film.ar.srt") }
                        .onFailure { status = "خطأ: ${it.message}" }
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    @Composable
    private fun Field(name: String, label: String, secret: Boolean) {
        var value by remember(name) { mutableStateOf(prefs.getString(name, "")!!) }
        OutlinedTextField(value, { value = it.trim(); prefs.edit().putString(name, value).apply() },
            label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
    }

    private fun start() {
        val free = prefs.getBoolean("free", false)
        if (!free && prefs.getString("key", "").isNullOrBlank()) return toast("أدخل مفتاح Gemini أولاً")
        if (free && prefs.getBoolean("fix", false) && Corrector.config(prefs) == null)
            return toast("أكمل بيانات مزود التصحيح أو أطفئ التصحيح")
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return toast("فعّل الظهور فوق التطبيقات ثم اضغط بدء")
        }
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(list.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    var key by remember { mutableStateOf(prefs.getString("key", "")!!) }
                    var mode by remember { mutableStateOf(prefs.getString("mode", "both")!!) }
                    var fix by remember { mutableStateOf(prefs.getBoolean("fix", false)) }
                    var free by remember { mutableStateOf(prefs.getBoolean("free", false)) }
                    var lang by remember { mutableStateOf(prefs.getString("lang", "en")!!) }
                    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("مترجم الأفلام الفوري", style = MaterialTheme.typography.headlineSmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(free, { free = it; prefs.edit().putBoolean("free", it).apply() })
                            Spacer(Modifier.width(10.dp)); Text("الوضع المجاني (على الجهاز)")
                        }
                        Text("لغة الفيلم (للوضع المجاني وملفات الفيديو)")
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("en" to "إنجليزي", "fr" to "فرنسي", "es" to "إسباني", "tr" to "تركي").forEach { (code, name) ->
                                FilterChip(lang == code, { lang = code; prefs.edit().putString("lang", code).apply() }, { Text(name) })
                            }
                        }
                        var accurate by remember { mutableStateOf(prefs.getBoolean("accurate", false)) }
                        if (lang == "en") Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(accurate, { accurate = it; prefs.edit().putBoolean("accurate", it).apply() })
                            Spacer(Modifier.width(10.dp)); Text("تعرف أدق بالإنجليزية (تنزيل أكبر)")
                        }
                        var instant by remember { mutableStateOf(prefs.getBoolean("instant", false)) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(instant, { instant = it; prefs.edit().putBoolean("instant", it).apply() })
                            Spacer(Modifier.width(10.dp)); Text("ترجمة فورية (أسرع وأقل ترابطاً)")
                        }
                        var provider by remember { mutableStateOf(prefs.getString("provider", "gemini")!!) }
                        if (!free || (fix && provider == "gemini")) OutlinedTextField(key, { key = it.trim(); prefs.edit().putString("key", key).apply() },
                            label = { Text("مفتاح Gemini API") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("sub" to "ترجمة نصية", "dub" to "دبلجة", "both" to "الاثنان").forEach { (value, name) ->
                                FilterChip(mode == value, { mode = value; prefs.edit().putString("mode", value).apply() }, { Text(name) })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(fix, { fix = it; prefs.edit().putBoolean("fix", it).apply() })
                            Spacer(Modifier.width(10.dp)); Text("تصحيح حسب السياق (للوضع المجاني والملفات)")
                        }
                        if (fix) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("gemini" to "Gemini", "groq" to "Groq", "openrouter" to "OpenRouter", "cloudflare" to "Cloudflare").forEach { (value, name) ->
                                    FilterChip(provider == value, { provider = value; prefs.edit().putString("provider", value).apply() }, { Text(name) })
                                }
                            }
                            if (provider != "gemini") Field(Corrector.keyName(provider), "مفتاح API", true)
                            if (provider == "cloudflare") Field("cf_account", "Account ID", false)
                            Field("model_$provider", "النموذج (فارغ = ${Corrector.defaultModels[provider]})", false)
                        }
                        var size by remember { mutableStateOf(prefs.getFloat("size", 18f)) }
                        var alpha by remember { mutableStateOf(prefs.getFloat("alpha", 0.7f)) }
                        var color by remember { mutableStateOf(prefs.getInt("color", -1)) }
                        Text("حجم الخط: ${size.toInt()}")
                        Slider(size, { size = it; prefs.edit().putFloat("size", it).apply() }, valueRange = 12f..34f)
                        Text("عتامة الخلفية: ${(alpha * 100).toInt()}%")
                        Slider(alpha, { alpha = it; prefs.edit().putFloat("alpha", it).apply() })
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(-1 to "أبيض", -256 to "أصفر", -16711681 to "سماوي", -16711936 to "أخضر").forEach { (value, name) ->
                                FilterChip(color == value, { color = value; prefs.edit().putInt("color", value).apply() }, { Text(name) })
                            }
                        }
                        Button({ start() }, Modifier.fillMaxWidth()) { Text("بدء الترجمة") }
                        OutlinedButton({ stopService(Intent(this@MainActivity, DubService::class.java)) },
                            Modifier.fillMaxWidth()) { Text("إيقاف") }
                        OutlinedButton({ pickVideo.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth(), enabled = !busy) {
                            Text("ترجمة ملف فيديو (SRT)")
                        }
                        if (status.isNotEmpty()) Text(status)
                        Text("بعد البدء اختر «الشاشة بالكامل» ثم شغّل الفيلم.")
                    }
                }
            }
        }
    }
}
