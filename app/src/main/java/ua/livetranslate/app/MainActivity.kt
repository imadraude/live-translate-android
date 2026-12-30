package ua.livetranslate.app

import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlin.math.roundToInt

private val mint = Color(0xFF71EAC3)
private val ink = Color(0xFF0D1316)
private val panel = Color(0xFF192226)
private val faint = Color(0xFFA7B9BC)
private val shape = RoundedCornerShape(22.dp)
private val translateColors = darkColorScheme(primary = mint, onPrimary = ink, background = ink,
    surface = panel, surfaceContainerHigh = Color(0xFF1A2529), onSurface = Color(0xFFF3F6F5),
    onSurfaceVariant = faint, outline = Color(0xFF637578))

class MainActivity : ComponentActivity() {
    private var overlays by mutableStateOf(false)
    private val grant = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            runCatching {
                startForegroundService(Intent(this, TranslateService::class.java)
                    .setAction(START).putExtra("grant", result.data))
            }.onFailure { notice("Android не дозволив запустити переклад") }
        } else notice("Захоплення скасовано")
    }
    private val permissions = registerForActivityResult(RequestMultiplePermissions()) {
        if (checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) project()
        else notice("Для захоплення звуку Android вимагає дозвіл на мікрофон")
    }

    private fun project() {
        grant.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
    private fun begin() {
        if (checkSelfPermission(DUMP) != PackageManager.PERMISSION_GRANTED)
            return notice("Дозвольте пошук аудіосесій через Shizuku або ADB (DUMP)")
        val needed = mutableListOf(RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add(POST_NOTIFICATIONS)
        if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) project()
        else permissions.launch(needed.toTypedArray())
    }
    private fun notice(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onResume() {
        super.onResume()
        overlays = Settings.canDrawOverlays(this)
        command(REFRESH)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme(colorScheme = translateColors) { Home() } }
    }

    @Suppress("DEPRECATION")
    @Composable
    private fun Home() {
        val o by app.options.collectAsState()
        val s by app.status.collectAsState()
        var modal by remember { mutableStateOf("") }
        var hasKey by remember { mutableStateOf(app.hasKey) }
        var advanced by remember { mutableStateOf(false) }
        fun pick(id: String) { if (!s.active) modal = id else notice("Спершу зупиніть переклад") }
        fun output(next: Options) {
            if (s.active && !next.spoken && !next.captions) {
                notice("Залиште один спосіб перекладу або поставте сеанс на паузу")
            } else app.update(next)
        }
        fun overlaySettings() {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
            }.onFailure { notice("Дозвольте показ поверх інших застосунків у налаштуваннях Android") }
        }
        val action = when {
            s.active -> "Зупинити"
            !hasKey -> "Додати ключ Gemini"
            !o.spoken && !o.captions -> "Увімкніть озвучку або субтитри"
            !o.spoken && !overlays -> "Дозволити субтитри"
            else -> "Почати переклад"
        }
        Surface(Modifier.fillMaxSize(), color = ink) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.signal_icon), null, Modifier.size(27.dp), mint)
                    Text("Live Translate", Modifier.padding(start = 10.dp).weight(1f), fontSize = 22.sp,
                        fontWeight = FontWeight.Bold, letterSpacing = (-.6).sp)
                    TextButton(onClick = { pick("Ключ Gemini") }) {
                        Text(if (hasKey) "Ключ  ✓" else "+  Ключ")
                    }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.fillMaxWidth().clip(shape).background(
                        Brush.linearGradient(listOf(Color(0xFF173D39), Color(0xFF16272F)))).padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(s.sourceLabel.ifBlank { "GEMINI  LIVE" }, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = mint, fontSize = 11.sp,
                                fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                            Wave()
                        }
                        Text(s.message, Modifier.padding(top = 9.dp), fontSize = 21.sp,
                            fontWeight = FontWeight.SemiBold, lineHeight = 26.sp)
                        if (s.caption.isNotBlank()) Text(s.caption, Modifier.padding(top = 10.dp), fontSize = 17.sp)
                        if (!s.active) Text("Після системного дозволу звук єдиного активного плеєра піде в Gemini. Зупиніть зайве відтворення, зокрема у фоні.",
                            Modifier.padding(top = 6.dp), color = Color(0xFFBED4D2), fontSize = 13.sp, lineHeight = 18.sp)
                    }
                    Group {
                        Item("Перекладати на", languages[o.language]!!, { pick("Мова перекладу") },
                            symbol = Icons.Default.Refresh)
                    }
                    Group {
                        Toggle("Озвучка", o.spoken) { output(o.copy(spoken = it)) }
                        if (o.spoken) {
                            Range("Переклад", o.volume, 0f..1f) { app.update(o.copy(volume = it)) }
                            if (checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED) {
                                Range("Оригінал", o.original, .05f..1f) {
                                    app.update(o.copy(original = it, underVoice = minOf(it, o.underVoice)))
                                }
                                Toggle("Автоприглушення", o.duck) { app.update(o.copy(duck = it)) }
                                if (o.duck && o.original > .05f)
                                    Range("Під час озвучки", o.underVoice, .05f..o.original) {
                                        app.update(o.copy(underVoice = it))
                                    }
                                if (s.mixer.isNotBlank()) Text(s.mixer, Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                                    color = mint, fontSize = 13.sp)
                            } else Text("Для пошуку плеєра й регулювання оригіналу потрібен дозвіл DUMP через Shizuku або ADB.",
                                Modifier.padding(18.dp), color = faint, fontSize = 13.sp)
                        }
                        Rule()
                        Toggle("Субтитри", o.captions) { output(o.copy(captions = it)) }
                        if (o.captions) {
                            Range("Розмір", o.font, 14f..34f) { app.update(o.copy(font = it)) }
                            Range("Непрозорість тла", o.opacity, 0f..1f) { app.update(o.copy(opacity = it)) }
                        }
                        Rule()
                        Toggle("Плаваюча кнопка", o.bubble) { app.update(o.copy(bubble = it)) }
                    }
                    if (!overlays && (o.bubble || o.captions)) {
                        OutlinedButton(onClick = ::overlaySettings, modifier = Modifier.fillMaxWidth()) {
                            Text("Дозволити показ поверх відео")
                        }
                    }
                    Group {
                        Row(Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(18.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Голос і модель", Modifier.weight(1f))
                            Text(if (advanced) "−" else "+", color = mint, fontSize = 21.sp)
                        }
                        if (advanced) {
                            Rule()
                            Item("Голос", o.voice.ifEmpty { "Як в оригіналі" }, { pick("Голос") })
                            Item("Модель", o.model, { pick("Модель") })
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (s.active) OutlinedButton(onClick = { command(TOGGLE) }, modifier = Modifier.height(56.dp)) {
                        Text(if (s.paused) "Продовжити" else "Пауза")
                    }
                    Button(onClick = {
                        when {
                            s.active -> command(STOP)
                            !hasKey -> pick("Ключ Gemini")
                            !o.spoken && !overlays -> overlaySettings()
                            else -> begin()
                        }
                    }, enabled = s.active || o.spoken || o.captions,
                        colors = ButtonDefaults.buttonColors(containerColor = if (s.active) Color(0xFFFFB4A8) else mint),
                        modifier = Modifier.weight(1f).height(56.dp)) {
                        Text(action, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        when (modal) {
            "" -> Unit
            "Ключ Gemini" -> KeyDialog(hasKey, { modal = "" }) { key ->
                runCatching { app.saveKey(key) }.onSuccess {
                    hasKey = app.hasKey
                    modal = ""
                }.onFailure { notice("Не вдалося зберегти ключ. Перевірте введені символи") }
            }
            else -> {
                val choices = when (modal) {
                    "Мова перекладу" -> languages
                    "Голос" -> voices.associateWith { it.ifEmpty { "Як в оригіналі" } }
                    else -> models.associateWith { it }
                }
                AlertDialog(onDismissRequest = { modal = "" }, title = { Text(modal) },
                    confirmButton = { TextButton(onClick = { modal = "" }) { Text("Закрити") } },
                    text = {
                        Column {
                            LazyColumn {
                                items(choices.keys.toList()) { k ->
                                    Column(Modifier.fillMaxWidth().clickable {
                                        app.update(when (modal) {
                                            "Мова перекладу" -> o.copy(language = k)
                                            "Голос" -> o.copy(voice = k)
                                            else -> o.copy(model = k)
                                        })
                                        modal = ""
                                    }.padding(vertical = 14.dp)) {
                                        Text(choices.getValue(k), fontSize = 16.sp)
                                    }
                                }
                            }
                        }
                    })
            }
        }
    }
}

@Composable private fun Wave() {
    Canvas(Modifier.size(97.dp, 26.dp)) {
        val bars = listOf(3,6,4,9,15,10,5,11,20,25,14,6,9,18,12,5,7,3,5)
        bars.forEachIndexed { i, h ->
            val x = (2 + i * 5).dp.toPx()
            val half = h.dp.toPx() / 2
            drawLine(mint, Offset(x, center.y - half), Offset(x, center.y + half),
                strokeWidth = 2.6.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(shape).background(panel).padding(vertical = 4.dp), content = content)
}
@Composable private fun Rule() = HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = Color(0xFF2B383C))

@Composable private fun Item(title: String, value: String, click: () -> Unit,
                             symbol: ImageVector? = null) {
    Row(Modifier.fillMaxWidth().clickable(onClick = click).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (symbol != null) Icon(symbol, null, Modifier.size(32.dp), mint)
        Column(Modifier.weight(1f)) {
            Text(title, color = faint, fontSize = 12.sp, lineHeight = 16.sp)
            Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = faint)
    }
}
@Composable private fun Toggle(title: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.padding(horizontal = 18.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Switch(on, change)
    }
}
@Composable private fun Range(title: String, value: Float, range: ClosedFloatingPointRange<Float>, change: (Float) -> Unit) {
    Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = faint, fontSize = 13.sp)
        Slider(value, change, Modifier.weight(1f).padding(horizontal = 10.dp), valueRange = range)
        Text(if (range.endInclusive > 1f) "${value.roundToInt()} sp" else "${(value * 100).roundToInt()}%",
            color = mint, fontSize = 13.sp)
    }
}
@Composable private fun KeyDialog(hasKey: Boolean, dismiss: () -> Unit, save: (String) -> Unit) {
    var key by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Ключ Gemini") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Вставте особистий API-ключ із Google AI Studio. Ключ зберігається на телефоні у зашифрованому вигляді.")
                val uri = androidx.compose.ui.platform.LocalUriHandler.current
                TextButton(onClick = { uri.openUri("https://aistudio.google.com/apikey") }) {
                    Text("Отримати ключ у Google AI Studio ↗")
                }
                OutlinedTextField(key, { key = it.trim() }, label = { Text(if (hasKey) "Новий ключ" else "API-ключ") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (hasKey) TextButton(onClick = { save("") }) { Text("Видалити збережений ключ", color = Color(0xFFFFB4A8)) }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Скасувати") } },
        confirmButton = { Button(onClick = { save(key) }, enabled = key.isNotBlank()) { Text("Зберегти") } })
}
