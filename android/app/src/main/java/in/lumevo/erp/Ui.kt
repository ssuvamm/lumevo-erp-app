package `in`.lumevo.erp

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val gutter = 16.dp
/** Wider than this, a line is hard to follow from one end to the other. */
val column = 720.dp

/** A column in the middle of a wide screen. A narrow one is filled as before. */
fun Modifier.readable(max: Dp = column) = fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = max).fillMaxWidth()

@Composable
fun Txt(
    text: String, style: TextStyle = Type.body, color: Color = erp.ink, modifier: Modifier = Modifier,
    lines: Int = Int.MAX_VALUE, align: TextAlign? = null, overflow: TextOverflow = TextOverflow.Ellipsis, fit: Boolean = false
) = Text(text, modifier, color, if (fit) TextAutoSize.StepBased(style.fontSize * 0.7f, style.fontSize, 0.5.sp) else null, style = style, maxLines = lines, overflow = overflow, textAlign = align)

/** Someone reads with large text. Things that sit side by side go under each other. */
val roomy: Boolean @Composable get() = androidx.compose.ui.platform.LocalDensity.current.fontScale * Type.chosen.scale > 1.15f

/** Screen frame: a slim bar with back, title and at most a few icon actions. */
@Composable
fun Page(
    app: App, title: String, subtitle: String = "", back: Boolean = true, onTitle: (() -> Unit)? = null, onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}, bottom: @Composable () -> Unit = {}, fab: @Composable () -> Unit = {},
    width: Dp = column, content: @Composable (PaddingValues) -> Unit
) {
    Scaffold(
        containerColor = erp.canvas, contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.ime),
        topBar = {
            Column(Modifier.background(erp.canvas).statusBarsPadding()) {
                Row(Modifier.readable(width).heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (back) IconBtn("arrow-left", "Back") { if (onBack != null) onBack() else app.back() } else Spacer(Modifier.width(12.dp))
                    val open = if (onTitle == null) Modifier else
                        Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = "Switch screen", onClick = onTitle)
                    Row(Modifier.weight(1f)) {
                        Row(open.padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f, fill = false)) {
                                Txt(title, Type.title, lines = 1, modifier = Modifier.semantics { heading() }, fit = true)
                                if (subtitle.isNotBlank()) Txt(subtitle, Type.small, erp.faint, lines = 1)
                            }
                            if (onTitle != null) ErpIcon("chevron-down", erp.faint, 18.dp, modifier = Modifier.padding(start = 2.dp))
                        }
                    }
                    actions()
                }
                if (app.offline) Banner("cloud-off", "Offline. Showing what is saved on this phone.")
            }
        },
        bottomBar = bottom, floatingActionButton = fab, content = { pad -> Box(Modifier.readable(width)) { content(pad) } }
    )
}

@Composable
fun Banner(icon: String, text: String, tone: String = "yellow") {
    val t = erp.tone(tone)
    Row(Modifier.fillMaxWidth().background(t.bg).padding(horizontal = gutter, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ErpIcon(icon, t.fg, 16.dp)
        Txt(text, Type.small, t.fg, Modifier.padding(start = 8.dp))
    }
}

/** One more or one less, big enough to hit with a gloved thumb. */
@Composable
fun StepBtn(icon: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(if (enabled) erp.chosen else erp.field).clickable(enabled, role = Role.Button, onClick = onClick), Alignment.Center) { ErpIcon(icon, if (enabled) erp.accent else erp.faint, 22.dp, label) }
}

@Composable
fun IconBtn(icon: String, label: String, tint: Color = erp.ink, enabled: Boolean = true, badge: Boolean = false, onClick: () -> Unit) {
    Box {
        IconButton(onClick, Modifier.size(48.dp), enabled) { ErpIcon(icon, if (enabled) tint else erp.faint, 22.dp, label) }
        if (badge) Box(Modifier.align(Alignment.TopEnd).padding(10.dp).size(9.dp).background(erp.accent, CircleShape))
    }
}

/** Rows that belong together. The page is the paper: they run from edge to edge, and only space sets groups apart. */
@Composable
fun Rows(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Column(modifier.bleed().fillMaxWidth(), content = content)

/** Reach over the margins of the page, so a pressed row lights up from edge to edge while its text stays in line. */
fun Modifier.bleed(by: Dp = gutter) = layout { it, room ->
    val more = by.roundToPx() * 2
    val placed = it.measure(if (room.hasBoundedWidth) room.copy(minWidth = 0, maxWidth = room.maxWidth + more) else room)
    layout((placed.width - more).coerceAtLeast(0), placed.height) { placed.place(-more / 2, 0) }
}

/** The one tinted box: something live, such as a running job or the progress of an order. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(erp.chosen).padding(18.dp, 16.dp), content = content)

@Composable
fun Divider(inset: Dp = gutter) = HorizontalDivider(Modifier.padding(start = inset), 1.dp, erp.line)

@Composable
fun Heading(text: String, modifier: Modifier = Modifier, action: String = "", onAction: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(text, Type.heading, modifier = Modifier.weight(1f).semantics { heading() })
        if (action.isNotBlank()) Txt(action, Type.smallStrong, erp.accent,
            Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onAction).padding(8.dp, 6.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NavRow(
    title: String, subtitle: String = "", icon: String = "", tone: Tone? = null, modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = { ErpIcon("chevron-right", erp.faint, 18.dp) },
    onLong: (() -> Unit)? = null, onClick: () -> Unit
) {
    Row(
        modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLong).heightIn(min = 54.dp)
            .padding(horizontal = gutter, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (icon.isNotBlank()) { if (tone != null) IconTile(icon, tone, 36.dp) else ErpIcon(icon, erp.soft, 20.dp) }
        Column(Modifier.weight(1f)) {
            Txt(title, Type.body, lines = 3)
            if (subtitle.isNotBlank()) Txt(subtitle, Type.small, erp.faint, lines = 2)
        }
        trailing()
    }
}

/** A state: its colour as a dot, its word in plain text. */
@Composable
fun Pill(text: String, tone: String, style: TextStyle = Type.small) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(erp.tone(tone).fg, CircleShape))
        Txt(text, style, erp.soft, lines = 1)
    }
}

@Composable
fun Choice(text: String, selected: Boolean, icon: String = "", onClick: () -> Unit) {
    val back = if (selected) erp.action else erp.field
    val front = if (selected) erp.onAction else erp.soft
    Row(
        Modifier.heightIn(min = 48.dp).semantics { this.selected = selected }.clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(vertical = 6.dp)
            .background(back, CircleShape).heightIn(min = 36.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon.isNotBlank()) ErpIcon(icon, front, 16.dp, modifier = Modifier.padding(end = 6.dp))
        Txt(text, Type.smallStrong, front, lines = 1)
    }
}

/** Tabs between parts of one thing. Pills are kept for filters, so the two never look alike. */
@Composable
fun TextTabs(names: List<String>, current: String, modifier: Modifier = Modifier, marked: Map<String, Int> = emptyMap(), alarm: Boolean = false, line: Boolean = true, onPick: (String) -> Unit) {
    val scroll = rememberScrollState()
    var all by remember { mutableStateOf(false) }
    Column(modifier.background(erp.canvas)) {
        Row(verticalAlignment = Alignment.CenterVertically) { Row(Modifier.weight(1f).fadeEnds(erp.canvas, { scroll.value.toFloat() }) { (scroll.maxValue - scroll.value).toFloat() }.horizontalScroll(scroll).padding(horizontal = 6.dp)) {
            for (n in names) {
                val on = n == current
                val bar = erp.accent
                val here = remember(n) { BringIntoViewRequester() }
                LaunchedEffect(on) { if (on) here.bringIntoView() }
                Row(
                    Modifier.bringIntoViewRequester(here).selectable(on, role = Role.Tab) { onPick(n) }.height(48.dp).padding(horizontal = 10.dp)
                        .drawBehind { if (on) drawRoundRect(bar, Offset(0f, size.height - 3.dp.toPx()), Size(size.width, 3.dp.toPx()), CornerRadius(2.dp.toPx())) },
                    Arrangement.spacedBy(5.dp), Alignment.CenterVertically
                ) {
                    Txt(n, if (on) Type.strong else Type.body, if (on) erp.ink else erp.faint, lines = 1)
                    // How many required fields are still empty there. It turns red once a save has failed on them.
                    marked[n]?.let { Txt("$it", Type.tiny, if (alarm) erp.tone("red").fg else erp.soft, Modifier.background(if (alarm) erp.tone("red").bg else erp.track, CircleShape).padding(horizontal = 6.dp).semantics { contentDescription = "$it to fill in" }) }
                }
            }
        }
            // Tabs past the edge are easy to miss, so all of them are one tap away.
            if (scroll.maxValue in 1 until Int.MAX_VALUE) VerticalDivider(Modifier.padding(start = 6.dp).height(24.dp), 1.dp, erp.line)
            if (scroll.maxValue in 1 until Int.MAX_VALUE) IconBtn("chevron-down", "All sections", erp.soft) { all = true }
        }
        if (all) OptionSheet("Go to", names.map { n -> Option(n, detail = marked[n]?.let { "$it to fill in" }.orEmpty(), selected = n == current) { onPick(n) } }) { all = false }
        if (line) HorizontalDivider(thickness = 1.dp, color = erp.line)
    }
}

/** A soft end on a strip that goes on past the edge of the screen. */
fun Modifier.fadeEnds(back: Color, before: () -> Float, after: () -> Float) = drawWithContent {
    drawContent()
    // Never over the first or last thing in the strip.
    val left = minOf(44.dp.toPx(), before() - 8.dp.toPx())
    val right = minOf(44.dp.toPx(), after() - 8.dp.toPx())
    if (left > 0) drawRect(Brush.horizontalGradient(0f to back, 0.35f to back, 1f to back.copy(alpha = 0f), startX = 0f, endX = left), size = Size(left, size.height))
    if (right > 0) drawRect(Brush.horizontalGradient(0f to back.copy(alpha = 0f), 0.65f to back, 1f to back, startX = size.width - right, endX = size.width), Offset(size.width - right, 0f))
}

enum class Look { Main, Plain, Danger, Quiet }

@Composable
fun Btn(
    text: String, modifier: Modifier = Modifier, look: Look = Look.Main, icon: String = "", enabled: Boolean = true,
    busy: Boolean = false, menu: Boolean = false, onClick: () -> Unit
) {
    val (back, front) = when (look) {
        Look.Main -> erp.action to erp.onAction
        Look.Plain -> erp.field to erp.ink
        Look.Danger -> erp.tone("red").bg to erp.tone("red").fg
        Look.Quiet -> Color.Transparent to erp.accent
    }
    Button(
        onClick, modifier.heightIn(min = 48.dp), enabled && !busy, RoundedCornerShape(14.dp),
        ButtonDefaults.buttonColors(back, front, if (busy) back else Color.Transparent, if (busy) front else erp.faint),
        border = if (enabled || look == Look.Quiet) null else BorderStroke(1.dp, erp.edge),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), front, 2.dp)
        else if (icon.isNotBlank() && enabled) ErpIcon(icon, front, 18.dp)
        if (busy || icon.isNotBlank() && enabled) Spacer(Modifier.width(7.dp))
        Txt(text, Type.strong, androidx.compose.material3.LocalContentColor.current, if (menu) Modifier.weight(1f, false) else Modifier, 1, fit = true)
        if (menu) ErpIcon("chevron-down", front, 17.dp, modifier = Modifier.padding(start = 5.dp))
    }
}

/** Filled text box with its label above, so the label stays readable once there is a value. */
@Composable
fun Field(
    label: String, value: String, modifier: Modifier = Modifier, hint: String = "", keyboard: KeyboardType = KeyboardType.Text,
    lines: Int = 1, secret: Boolean = false, enabled: Boolean = true, error: String = "", ime: ImeAction = ImeAction.Default,
    onIme: () -> Unit = {}, prefix: String = "", trailing: @Composable () -> Unit = {}, onChange: (String) -> Unit
) {
    Column(modifier.fillMaxWidth()) {
        if (label.isNotBlank()) FieldLabel(label)
        val source = remember { MutableInteractionSource() }
        val focused by source.collectIsFocusedAsState()
        Row(
            Modifier.fillMaxWidth().fieldBox(enabled, error.isNotBlank(), focused).heightIn(min = 48.dp).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (prefix.isNotBlank()) Txt(prefix, Type.body, erp.faint, Modifier.padding(end = 6.dp))
            BasicTextField(
                value, onChange, Modifier.weight(1f).padding(vertical = 12.dp).semantics { if (label.isNotBlank()) contentDescription = label },
                enabled, textStyle = Type.body.copy(color = if (enabled) erp.ink else erp.faint), cursorBrush = SolidColor(erp.ink),
                singleLine = lines == 1, minLines = lines,
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = if (lines == 1) ime else ImeAction.Default),
                keyboardActions = KeyboardActions { onIme() }, interactionSource = source,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                decorationBox = { inner -> Box { if (value.isEmpty()) Txt(hint, Type.body, erp.faint, lines = 1); inner() } }
            )
            trailing()
        }
        if (error.isNotBlank()) Txt(error, Type.small, erp.danger, Modifier.padding(top = 4.dp))
    }
}

/** The box of a field: softly filled where it can be changed, only a line around it where it cannot. */
@Composable
private fun Modifier.fieldBox(enabled: Boolean, wrong: Boolean = false, focused: Boolean = false): Modifier {
    val shape = RoundedCornerShape(12.dp)
    if (!enabled) return clip(shape).border(1.dp, erp.line, shape)
    return clip(shape).background(erp.field).then(if (wrong || focused) Modifier.border(2.dp, if (wrong) erp.danger else erp.accent, shape) else Modifier)
}

@Composable
fun FieldLabel(text: String) {
    val required = text.endsWith(" *")
    Row(Modifier.padding(bottom = 6.dp)) {
        Txt(text.removeSuffix(" *"), Type.smallStrong, erp.soft)
        if (required) Txt(" *", Type.smallStrong, erp.danger)
    }
}

/** Looks like [Field], but opens something instead of taking text. */
@Composable
fun PickField(label: String, value: String, hint: String, icon: String = "chevron-down", enabled: Boolean = true, onClear: (() -> Unit)? = null, note: String = "", wrong: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (label.isNotBlank()) FieldLabel(label)
        Row(
            Modifier.fillMaxWidth().fieldBox(enabled, wrong).clickable(enabled, "Choose $label", Role.Button, onClick = onClick)
                .heightIn(min = 48.dp).padding(start = 14.dp, end = if (onClear != null && value.isNotBlank()) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(vertical = if (note.isBlank()) 12.dp else 7.dp)) {
                Txt(value.ifBlank { hint }, Type.body, if (value.isBlank()) erp.faint else erp.ink, lines = 2)
                if (note.isNotBlank()) Txt(note, Type.small, erp.faint, lines = 1)
            }
            if (onClear != null && value.isNotBlank()) IconBtn("x", "Clear $label", erp.faint, onClick = onClear)
            else ErpIcon(icon, erp.faint, 18.dp)
        }
        if (wrong) Txt("Needed", Type.small, erp.danger, Modifier.padding(top = 4.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, onClose: () -> Unit, scroll: Boolean = true, footer: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = erp.sheet, contentColor = erp.ink,
        scrimColor = Color.Black.copy(alpha = if (erp.dark) 0.62f else 0.36f),
        dragHandle = { Box(Modifier.padding(top = 10.dp, bottom = 4.dp).size(36.dp, 4.dp).background(erp.track, CircleShape)) }
    ) {
        Column(Modifier.fillMaxWidth().imePadding()) {
            if (title.isNotBlank()) Txt(title, Type.title, modifier = Modifier.padding(horizontal = gutter, vertical = 8.dp).semantics { heading() }, lines = 2)
            val body = Modifier.weight(1f, fill = false)
            Column((if (scroll) body.verticalScroll(rememberScrollState()) else body).padding(horizontal = gutter), content = content)
            footer()
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** A sheet with one choice per row. */
@Composable
fun OptionSheet(title: String, options: List<Option>, onClose: () -> Unit) {
    Sheet(title, onClose) {
        Rows {
            options.forEachIndexed { i, o ->
                if (i > 0) Divider(if (o.icon.isBlank()) gutter else 48.dp)
                val color = if (o.danger) erp.danger else erp.ink
                Row(
                    Modifier.fillMaxWidth().clickable { onClose(); o.run() }.heightIn(min = 52.dp).padding(horizontal = gutter, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (o.icon.isNotBlank()) ErpIcon(o.icon, if (o.danger) color else erp.soft)
                    Column(Modifier.weight(1f)) {
                        Txt(o.title, Type.body, color)
                        if (o.detail.isNotBlank()) Txt(o.detail, Type.small, erp.faint)
                    }
                    if (o.selected) ErpIcon("check", erp.ink, 18.dp, "Selected")
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

class Option(val title: String, val icon: String = "", val detail: String = "", val selected: Boolean = false, val danger: Boolean = false, val run: () -> Unit)

@Composable
fun Empty(icon: String, title: String, hint: String = "", action: String = "", onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).background(erp.field, CircleShape), Alignment.Center) { ErpIcon(icon, erp.faint, 26.dp) }
        Txt(title, Type.heading, modifier = Modifier.padding(top = 14.dp), align = TextAlign.Center)
        if (hint.isNotBlank()) Txt(hint, Type.small, erp.faint, Modifier.padding(top = 4.dp), align = TextAlign.Center)
        if (action.isNotBlank()) Btn(action, Modifier.padding(top = 16.dp), Look.Plain, onClick = onAction)
    }
}

@Composable
fun Failure(error: ErpError?, retry: () -> Unit) {
    if (error == null) return
    val icon = when (error.kind) { "offline", "timeout" -> "wifi-off"; "permission", "read_only" -> "lock"; else -> "circle-alert" }
    val title = when (error.kind) {
        "offline" -> "No connection"
        "permission" -> "No access"
        "not_found" -> "Not found"
        else -> "That did not load"
    }
    Empty(icon, title, error.message.orEmpty(), "Try again", retry)
}

@Composable
fun Skeleton(rows: Int = 6, modifier: Modifier = Modifier) {
    val alpha by rememberInfiniteTransition(label = "loading").animateFloat(0.45f, 1f,
        infiniteRepeatable(tween(700, easing = LinearEasing), RepeatMode.Reverse), label = "loading")
    Rows(modifier.semantics { contentDescription = "Loading" }) {
        repeat(rows) {
            if (it > 0) Divider()
            Column(Modifier.alpha(alpha).padding(gutter, 14.dp)) {
                Box(Modifier.fillMaxWidth(if (it % 2 == 0) 0.55f else 0.7f).height(13.dp).background(erp.field, CircleShape))
                Box(Modifier.padding(top = 9.dp).fillMaxWidth(if (it % 2 == 0) 0.8f else 0.4f).height(10.dp).background(erp.field, CircleShape))
            }
        }
    }
}

@Composable
fun Avatar(name: String, size: Dp = 36.dp, tone: Tone? = null) {
    val initials = name.split(' ', '.', '@').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }
    val t = tone ?: erp.tone(moduleTone(name))
    Box(Modifier.size(size).background(t.bg, CircleShape), Alignment.Center) { Txt(initials.ifBlank { "?" }, if (size > 44.dp) Type.title else if (size < 30.dp) Type.tiny else Type.smallStrong, t.fg) }
}

/** The same where it first asks what. */
@Composable
fun NewMenu(onClick: () -> Unit) = Box(Modifier.padding(end = 10.dp).clip(RoundedCornerShape(13.dp)).clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp), Alignment.Center) {
    Row(Modifier.heightIn(min = 38.dp).background(erp.action, RoundedCornerShape(13.dp)).padding(horizontal = 12.dp), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        Txt("New", Type.smallStrong, erp.onAction, lines = 1)
        ErpIcon("chevron-down", erp.onAction, 16.dp)
    }
}

/** Starts something new. The one filled button of a top bar. */
@Composable
fun NewButton(label: String, onClick: () -> Unit) = IconButton(onClick, Modifier.padding(end = 6.dp).size(48.dp)) {
    Box(Modifier.size(38.dp).background(erp.action, RoundedCornerShape(13.dp)), Alignment.Center) { ErpIcon("plus", erp.onAction, 22.dp, label) }
}

/** Bar at the bottom of a document or form for its one or two main actions. */
@Composable
fun ActionBar(content: @Composable RowScope.() -> Unit) {
    Column(Modifier.background(erp.card)) {
        HorizontalDivider(thickness = 1.dp, color = erp.line)
        Row(Modifier.readable().navigationBarsPadding().imePadding().padding(horizontal = gutter, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}
