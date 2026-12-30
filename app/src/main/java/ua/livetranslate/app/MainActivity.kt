package ua.livetranslate.app

import android.Manifest.permission.*
import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

private val mint = Color(0xFF71EAC3)
private val amber = Color(0xFFF5C77A)
private val coral = Color(0xFFFFB4A8)
private val ink = Color(0xFF0B1114)
private val panel = Color(0xFF151E22)
private val borderSubtle = Color(0xFF233036)
private val faint = Color(0xFFA0B3B7)
private val cardShape = RoundedCornerShape(22.dp)
private val waveBars = intArrayOf(4, 7, 5, 10, 16, 11, 6, 12, 20, 24, 15, 7, 10, 18, 12, 6, 8, 4, 5)
private val translateColors = darkColorScheme(
    primary = mint,
    onPrimary = ink,
    background = ink,
    surface = panel,
    surfaceContainerHigh = Color(0xFF192429),
    onSurface = Color(0xFFF2F6F5),
    onSurfaceVariant = faint,
    outline = Color(0xFF56686C)
)

private const val MODAL_KEY = "key"
private const val MODAL_LANG = "lang"
private const val MODAL_VOICE = "voice"
private const val MODAL_MODEL = "model"
private const val MODAL_INSTRUCTION = "instruction"
private const val SHIZUKU_CMD = "rish -c 'pm grant ua.livetranslate.app android.permission.DUMP'"
private const val ADB_CMD = "adb shell pm grant ua.livetranslate.app android.permission.DUMP"

class MainActivity : ComponentActivity() {
    private var overlays by mutableStateOf(false)
    private var hasDump by mutableStateOf(false)
    private var notificationsAsked = false

    private val grant = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            runCatching {
                startForegroundService(
                    Intent(this, TranslateService::class.java)
                        .setAction(START).putExtra("grant", result.data)
                )
            }.onFailure { notice(getString(R.string.toast_start_failed)) }
        } else notice(getString(R.string.toast_capture_cancelled))
    }

    private val permissions = registerForActivityResult(RequestMultiplePermissions()) {
        if (checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) project()
        else notice(getString(R.string.toast_mic_required))
    }

    private fun project() {
        grant.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    private fun begin() {
        hasDump = checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED
        if (!hasDump) return notice(getString(R.string.toast_dump_required))
        val needed = mutableListOf<String>()
        if (checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && !notificationsAsked &&
            checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(POST_NOTIFICATIONS)
            notificationsAsked = true
        }
        if (needed.isEmpty()) project() else permissions.launch(needed.toTypedArray())
    }

    private fun copyCommand(command: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("DUMP command", command))
        notice(getString(R.string.toast_command_copied))
    }

    private fun notice(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onResume() {
        super.onResume()
        overlays = Settings.canDrawOverlays(this)
        hasDump = checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED
        command(REFRESH)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme(colorScheme = translateColors) { Home() } }
    }

    @Composable
    private fun languageLabel(code: String): String =
        languageNameRes(code)?.let { stringResource(it) } ?: code

    @Composable
    private fun Home() {
        val o by app.options.collectAsStateWithLifecycle()
        val s by app.status.collectAsStateWithLifecycle()
        var modal by rememberSaveable { mutableStateOf("") }
        var hasKey by remember { mutableStateOf(app.hasKey) }
        var advanced by rememberSaveable { mutableStateOf(false) }

        fun pick(id: String) {
            if (!s.active) modal = id else notice(getString(R.string.toast_stop_first))
        }

        fun output(next: Options) {
            if (s.active && !next.spoken && !next.captions) {
                notice(getString(R.string.toast_keep_one_output))
            } else app.update(next)
        }

        fun overlaySettings() {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
            }.onFailure { notice(getString(R.string.toast_overlay_fallback)) }
        }

        val action = when {
            s.active -> stringResource(R.string.action_stop)
            !hasKey -> stringResource(R.string.action_add_key)
            !o.spoken && !o.captions -> stringResource(R.string.action_enable_output)
            !o.spoken && !overlays -> stringResource(R.string.action_allow_subtitles)
            else -> stringResource(R.string.action_start)
        }

        Surface(Modifier.fillMaxSize(), color = ink) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(64.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(painterResource(R.drawable.signal_icon), null, Modifier.size(26.dp), mint)
                    Text(
                        stringResource(R.string.app_name),
                        Modifier.padding(start = 10.dp).weight(1f),
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-.5).sp
                    )
                    if (hasKey) {
                        TextButton(onClick = { pick(MODAL_KEY) }) {
                            Text(stringResource(R.string.key_button_set), color = mint, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = { pick(MODAL_KEY) },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF1A3A35),
                                contentColor = mint
                            )
                        ) {
                            Text(stringResource(R.string.key_button_add), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    StatusCard(s)

                    if (!hasDump) {
                        DumpSetupCard(
                            onCopyShizuku = { copyCommand(SHIZUKU_CMD) },
                            onCopyAdb = { copyCommand(ADB_CMD) }
                        )
                    }

                    Group {
                        Item(
                            title = stringResource(R.string.label_translate_to),
                            value = languageLabel(o.language),
                            click = { pick(MODAL_LANG) },
                            symbol = Icons.Default.Refresh
                        )
                    }

                    SectionLabel(stringResource(R.string.section_audio))
                    Group {
                        Toggle(stringResource(R.string.label_dubbing), o.spoken) { output(o.copy(spoken = it)) }
                        AnimatedVisibility(visible = o.spoken) {
                            Column {
                                Range(
                                    title = stringResource(R.string.label_dubbing_volume),
                                    value = o.volume,
                                    range = 0f..1f,
                                    onChange = { app.update(o.copy(volume = it), persist = false) },
                                    onFinished = { app.persist() }
                                )
                                if (hasDump) {
                                    Range(
                                        title = stringResource(R.string.label_original_volume),
                                        value = o.original,
                                        range = .05f..1f,
                                        onChange = {
                                            app.update(
                                                o.copy(original = it, underVoice = minOf(it, o.underVoice)),
                                                persist = false
                                            )
                                        },
                                        onFinished = { app.persist() }
                                    )
                                    Toggle(stringResource(R.string.label_auto_duck), o.duck) {
                                        app.update(o.copy(duck = it))
                                    }
                                    AnimatedVisibility(visible = o.duck && o.original > .05f) {
                                        Range(
                                            title = stringResource(R.string.label_under_voice),
                                            value = o.underVoice,
                                            range = .05f..o.original,
                                            onChange = { app.update(o.copy(underVoice = it), persist = false) },
                                            onFinished = { app.persist() }
                                        )
                                    }
                                    if (s.mixer.isNotBlank()) {
                                        Text(
                                            s.mixer,
                                            Modifier.padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 10.dp),
                                            color = mint,
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SectionLabel(stringResource(R.string.section_overlay))
                    Group {
                        Toggle(stringResource(R.string.label_subtitles), o.captions) { output(o.copy(captions = it)) }
                        AnimatedVisibility(visible = o.captions) {
                            Column {
                                Range(
                                    title = stringResource(R.string.label_font_size),
                                    value = o.font,
                                    range = 14f..34f,
                                    onChange = { app.update(o.copy(font = it), persist = false) },
                                    onFinished = { app.persist() }
                                )
                                Range(
                                    title = stringResource(R.string.label_bg_opacity),
                                    value = o.opacity,
                                    range = 0f..1f,
                                    onChange = { app.update(o.copy(opacity = it), persist = false) },
                                    onFinished = { app.persist() }
                                )
                                SubtitlePreview(font = o.font, opacity = o.opacity)
                            }
                        }
                        Rule()
                        Toggle(stringResource(R.string.label_floating_button), o.bubble) {
                            app.update(o.copy(bubble = it))
                        }
                    }

                    if (!overlays && (o.bubble || o.captions)) {
                        OutlinedButton(
                            onClick = ::overlaySettings,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(stringResource(R.string.action_allow_overlay))
                        }
                    }

                    Group {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(role = Role.Button) { advanced = !advanced }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(stringResource(R.string.section_advanced), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                            Text(if (advanced) "−" else "+", color = mint, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                        }
                        AnimatedVisibility(visible = advanced) {
                            Column {
                                Rule()
                                Item(
                                    title = stringResource(R.string.label_voice),
                                    value = o.voice.ifEmpty { stringResource(R.string.label_voice_match) },
                                    click = { pick(MODAL_VOICE) }
                                )
                                Item(
                                    title = stringResource(R.string.label_model),
                                    value = o.model,
                                    click = { pick(MODAL_MODEL) }
                                )
                                Item(
                                    title = stringResource(R.string.label_instructions),
                                    value = o.instruction.trim().ifEmpty { stringResource(R.string.label_instructions_default) },
                                    click = { pick(MODAL_INSTRUCTION) }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (s.active) {
                        OutlinedButton(
                            onClick = { command(TOGGLE) },
                            modifier = Modifier.height(54.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(
                                stringResource(if (s.paused) R.string.action_resume else R.string.action_pause),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Button(
                        onClick = {
                            when {
                                s.active -> command(STOP)
                                !hasKey -> pick(MODAL_KEY)
                                !o.spoken && !overlays -> overlaySettings()
                                else -> begin()
                            }
                        },
                        enabled = s.active || o.spoken || o.captions,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (s.active) coral else mint),
                        modifier = Modifier.weight(1f).height(54.dp)
                    ) {
                        Text(action, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        when (modal) {
            "" -> Unit
            MODAL_KEY -> KeyDialog(hasKey, { modal = "" }) { key ->
                runCatching { app.saveKey(key) }.onSuccess {
                    hasKey = app.hasKey
                    modal = ""
                }.onFailure { notice(getString(R.string.toast_key_save_failed)) }
            }
            MODAL_LANG -> ChoiceDialog(
                title = stringResource(R.string.dialog_language_title),
                items = languageCodes.map { it to languageLabel(it) },
                selected = o.language,
                onDismiss = { modal = "" },
                onSelect = { code -> app.update(o.copy(language = code)); modal = "" }
            )
            MODAL_VOICE -> {
                val matchSpeaker = stringResource(R.string.label_voice_match)
                ChoiceDialog(
                    title = stringResource(R.string.dialog_voice_title),
                    items = voices.map { it to it.ifEmpty { matchSpeaker } },
                    selected = o.voice,
                    onDismiss = { modal = "" },
                    onSelect = { v -> app.update(o.copy(voice = v)); modal = "" }
                )
            }
            MODAL_MODEL -> ChoiceDialog(
                title = stringResource(R.string.dialog_model_title),
                items = models.map { it to it },
                selected = o.model,
                onDismiss = { modal = "" },
                onSelect = { m -> app.update(o.copy(model = m)); modal = "" }
            )
            MODAL_INSTRUCTION -> InstructionDialog(
                initial = o.instruction,
                onDismiss = { modal = "" },
                onSave = { text ->
                    app.update(o.copy(instruction = text.trim().take(MAX_INSTRUCTION_CHARS)))
                    modal = ""
                }
            )
        }
    }
}

@Composable
private fun StatusCard(s: Status) {
    val live = s.active && !s.paused
    val dotColor = when {
        live -> mint
        s.paused -> amber
        else -> faint
    }
    val badgeText = when {
        s.sourceLabel.isNotBlank() -> s.sourceLabel.uppercase()
        live -> stringResource(R.string.badge_live)
        s.paused -> stringResource(R.string.badge_paused)
        else -> stringResource(R.string.badge_ready)
    }
    val borderColor = if (live) mint.copy(alpha = .45f) else borderSubtle

    Column(
        Modifier.fillMaxWidth()
            .clip(cardShape)
            .background(Brush.linearGradient(listOf(Color(0xFF163A36), Color(0xFF132229))))
            .border(1.dp, borderColor, cardShape)
            .padding(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                Text(
                    badgeText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (s.paused) amber else mint,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp
                )
            }
            Wave(animated = live)
        }
        Text(
            s.message.ifBlank { stringResource(R.string.status_ready) },
            Modifier.padding(top = 10.dp),
            fontSize = 21.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 26.sp
        )
        if (s.caption.isNotBlank()) {
            Text(
                s.caption,
                Modifier.padding(top = 10.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x55081014))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                fontSize = 16.sp,
                lineHeight = 22.sp
            )
        }
        if (!s.active) {
            Text(
                stringResource(R.string.idle_hint),
                Modifier.padding(top = 8.dp),
                color = Color(0xFFBDD2D0),
                fontSize = 13.sp,
                lineHeight = 19.sp
            )
        }
    }
}

@Composable
private fun DumpSetupCard(onCopyShizuku: () -> Unit, onCopyAdb: () -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .clip(cardShape)
            .background(Color(0xFF1A2226))
            .border(1.dp, amber.copy(alpha = .35f), cardShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            stringResource(R.string.dump_card_title),
            color = amber,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            stringResource(R.string.dump_card_body),
            color = Color(0xFFCBD8DA),
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
        Text(
            SHIZUKU_CMD,
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0E1518))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = mint,
            lineHeight = 16.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onCopyShizuku,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(stringResource(R.string.action_copy_shizuku), fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = onCopyAdb,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(stringResource(R.string.action_copy_adb), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SubtitlePreview(font: Float, opacity: Float) {
    Box(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.subtitle_preview_sample),
            color = Color.White,
            fontSize = font.sp,
            lineHeight = (font * 1.25f).sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color(5, 12, 16, (opacity * 255).roundToInt().coerceIn(0, 255)))
                .border(1.dp, mint.copy(alpha = .18f), RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun Wave(animated: Boolean) {
    val phase = if (animated) {
        val transition = rememberInfiniteTransition(label = "wave")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1500, easing = LinearEasing)),
            label = "phase"
        ).value
    } else 0f

    Canvas(Modifier.size(97.dp, 26.dp)) {
        val stroke = 2.6.dp.toPx()
        val barColor = if (animated) mint else mint.copy(alpha = .55f)
        for (i in waveBars.indices) {
            val scale = if (animated) 0.65f + 0.35f * sin(phase + i * 0.55f) else 1f
            val x = (2 + i * 5).dp.toPx()
            val half = (waveBars[i] * scale).dp.toPx() / 2f
            drawLine(
                barColor,
                Offset(x, center.y - half),
                Offset(x, center.y + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        Modifier.padding(start = 6.dp, top = 2.dp),
        color = faint,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp
    )
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .clip(cardShape)
            .background(panel)
            .border(1.dp, borderSubtle, cardShape)
            .padding(vertical = 4.dp),
        content = content
    )
}

@Composable
private fun Rule() = HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = borderSubtle)

@Composable
private fun Item(title: String, value: String, click: () -> Unit, symbol: ImageVector? = null) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClick = click)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (symbol != null) Icon(symbol, null, Modifier.size(28.dp), mint)
        Column(Modifier.weight(1f)) {
            Text(title, color = faint, fontSize = 12.sp, lineHeight = 16.sp)
            Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = faint)
    }
}

@Composable
private fun Toggle(title: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = on, role = Role.Switch, onValueChange = change)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun Range(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit
) {
    Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = faint, fontSize = 13.sp)
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            valueRange = range
        )
        Text(
            if (range.endInclusive > 1f) "${value.roundToInt()} sp" else "${(value * 100).roundToInt()}%",
            color = mint,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ChoiceDialog(
    title: String,
    items: List<Pair<String, String>>,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
        text = {
            LazyColumn {
                items(items, key = { it.first }) { (code, label) ->
                    val isSelected = code == selected
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelect(code) }
                            .padding(horizontal = 8.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            label,
                            Modifier.weight(1f),
                            fontSize = 16.sp,
                            color = if (isSelected) mint else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                        if (isSelected) {
                            Icon(Icons.Default.Check, null, tint = mint, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    )
}

@Composable
private fun KeyDialog(hasKey: Boolean, dismiss: () -> Unit, save: (String) -> Unit) {
    var key by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.key_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.key_dialog_description), fontSize = 14.sp, lineHeight = 20.sp)
                TextButton(
                    onClick = { uri.openUri("https://aistudio.google.com/apikey") },
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text(stringResource(R.string.key_dialog_get_link))
                }
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it.trim() },
                    label = {
                        Text(stringResource(if (hasKey) R.string.key_dialog_label_new else R.string.key_dialog_label_initial))
                    },
                    singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (key.isNotBlank()) save(key) }),
                    trailingIcon = {
                        TextButton(onClick = { visible = !visible }) {
                            Text(
                                stringResource(if (visible) R.string.action_hide else R.string.action_show),
                                fontSize = 12.sp
                            )
                        }
                    }
                )
                if (hasKey) {
                    TextButton(onClick = { save("") }, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(R.string.key_dialog_delete), color = coral)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = {
            Button(onClick = { save(key) }, enabled = key.isNotBlank()) {
                Text(stringResource(R.string.action_save))
            }
        }
    )
}

@Composable
private fun InstructionDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val casualLabel = stringResource(R.string.preset_casual_label)
    val casualText = stringResource(R.string.preset_casual_text)
    val formalLabel = stringResource(R.string.preset_formal_label)
    val formalText = stringResource(R.string.preset_formal_text)
    val techLabel = stringResource(R.string.preset_tech_label)
    val techText = stringResource(R.string.preset_tech_text)
    val presets = listOf(casualLabel to casualText, formalLabel to formalText, techLabel to techText)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_instructions_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.dialog_instructions_description),
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { (label, value) ->
                        AssistChip(
                            onClick = { text = value.take(MAX_INSTRUCTION_CHARS) },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MAX_INSTRUCTION_CHARS) },
                    label = { Text(stringResource(R.string.dialog_instructions_label)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(stringResource(R.string.dialog_instructions_counter, text.length, MAX_INSTRUCTION_CHARS))
                    }
                )
                if (text.isNotEmpty()) {
                    TextButton(onClick = { text = "" }, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(R.string.dialog_instructions_clear), color = coral)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = {
            Button(onClick = { onSave(text) }) {
                Text(stringResource(R.string.action_save))
            }
        }
    )
}
