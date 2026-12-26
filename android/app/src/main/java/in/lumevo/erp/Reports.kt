package `in`.lumevo.erp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.abs

private const val RUN = "frappe.desk.query_report.run"

class ReportModel(private val app: App, private val scope: CoroutineScope, val name: String, preset: JSONObject) {
    var fields by mutableStateOf(emptyList<JSONObject>())
    var values by mutableStateOf(preset)
    var columns by mutableStateOf(emptyList<JSONObject>())
    var text by mutableStateOf(emptyList<List<String>>())
    var raw = emptyList<JSONObject>()
        private set
    var chart by mutableStateOf<JSONObject?>(null)
    var summary by mutableStateOf(emptyList<Triple<String, String, String>>())
    var message by mutableStateOf("")
    var totals by mutableStateOf(false)
    var busy by mutableStateOf(true)
    var error by mutableStateOf<ErpError?>(null)
    var ran by mutableStateOf(false)
    var builder: String? = null
        private set
    private var settings = JSONObject()
    private var types = emptyMap<String, String>()
    private var ready = false
    private var job: Job? = null

    init { run() }

    val missing get() = fields.filter { (it.flag("reqd") || it.flag("mandatory")) && values.str(it.str("fieldname")) in listOf("", "[]") }

    /** Filter values the way the site writes them. */
    fun shown(f: JSONObject): String {
        val list = values.optJSONArray(f.str("fieldname"))
        val raw = list?.strings()?.joinToString(", ") ?: values.str(f.str("fieldname"))
        val order = app.boot?.optJSONObject("formats")?.str("date").orEmpty()
        val p = raw.split('-')
        return if (f.str("fieldtype") == "Date" && raw.length == 10 && p.size == 3 && "yyyy" in order) order.replace("yyyy", p[0]).replace("mm", p[1]).replace("dd", p[2]) else raw
    }

    fun set(key: String, value: Any?) { values = values.copy().also { if (value == null) it.remove(key) else it.put(key, value) } }

    fun run() {
        job?.cancel()
        busy = true
        error = null
        job = scope.launch {
            try {
                if (!ready) prepare()
                if (missing.isEmpty()) { if (builder != null) build() else query() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.readable() }
            busy = false
        }
    }

    private suspend fun prepare() {
        val doc = try { app.record("Report", name) } catch (e: ErpError) { if (e.kind == "offline" || e.kind == "auth_expired") throw e else JSONObject() }
        settings = runCatching { JSONObject(doc.str("json")) }.getOrDefault(JSONObject())
        if (doc.str("report_type") == "Report Builder") builder = doc.str("ref_doctype")
        else {
            val source = app.get("frappe.desk.query_report.get_script", obj("report_name" to name)).optJSONObject("message") ?: JSONObject()
            val scripted = app.rust("filters", obj("script" to source.str("script"), "today" to app.today, "defaults" to app.defaults)).rows("fields")
            val all = (source.rows("filters") + scripted).filter { it.str("fieldname").isNotBlank() && it.str("fieldtype") !in setOf("Section Break", "Column Break", "Tab Break", "Fold", "Button", "HTML", "Heading") }.distinctBy { it.str("fieldname") }
            types = all.associate { it.str("fieldname") to it.str("fieldtype") }
            fields = all.filter { !it.flag("hidden") }
            val start = settings.optJSONObject("filters")?.copy() ?: JSONObject()
            // Hidden filters have no control, but the report still counts on their defaults.
            all.forEach { f -> val v = f.str("default"); if (start.str(f.str("fieldname")).isBlank() && v.isNotBlank()) start.put(f.str("fieldname"), v) }
            values.keys().forEach { start.put(it, values.opt(it)) }
            values = start
        }
        ready = true
    }

    /** Filters as the desk sends them: ticks and numbers as numbers, and nothing for what is empty or off. The text "0" would count as on. */
    private fun sent(): JSONObject {
        val out = JSONObject()
        for (key in values.keys()) {
            val v = values.opt(key)
            val typed = when (types[key]) {
                "Check" -> if (values.flag(key)) 1 else null
                "Int" -> values.num(key).toLong().takeIf { it != 0L }
                "Float", "Currency", "Percent" -> values.num(key).takeIf { it != 0.0 }
                else -> v.takeIf { it != JSONObject.NULL && it != "" && !(it is JSONArray && it.length() == 0) }
            }
            if (typed != null) out.put(key, typed)
        }
        return out
    }

    private suspend fun query() {
        val links = fields.filter { it.str("fieldtype") == "Link" && it.str("options").isNotBlank() }.map { obj("fieldname" to it.str("fieldname"), "fieldtype" to "Link", "options" to it.str("options")) }
        val args = obj("report_name" to name, "filters" to sent().toString(), "are_default_filters" to 0)
        if (links.isNotEmpty()) args.put("js_filters", JSONArray(links).toString())
        var result = app.get(RUN, args).optJSONObject("message") ?: JSONObject()
        // Heavy reports are normally prepared in the background. With no copy ready, run it now.
        if (result.flag("prepared_report") && result.isNull("result")) result = app.get(RUN, args.put("ignore_prepared_report", 1)).optJSONObject("message") ?: JSONObject()
        fill(result)
        summary = result.rows("report_summary").map { s ->
            val value = app.rust("value", obj("value" to s.opt("value"), "fieldtype" to s.str("datatype").ifBlank { "Data" }, "boot" to app.lite)).str("text")
            Triple(plain(s.str("label")), value, s.str("indicator").lowercase())
        }.filter { it.second.isNotBlank() }
    }

    private suspend fun build() {
        val dt = builder ?: return
        val meta = app.meta(dt).getJSONObject("meta")
        val known = meta.rows("fields").associateBy { it.str("fieldname") }
        val chosen = settings.optJSONArray("fields")
        val names = (0 until (chosen?.length() ?: 0)).mapNotNull { i -> (chosen?.opt(i) as? JSONArray)?.takeIf { it.optString(1) == dt }?.optString(0) ?: chosen?.opt(i) as? String }
            .ifEmpty { listOf("name") + known.values.filter { it.flag("in_list_view") }.map { it.str("fieldname") } }.filter { it == "name" || it in known }
        val sort = settings.str("order_by").ifBlank { "`tab$dt`.`modified` desc" }
        val rows = app.get("frappe.desk.reportview.get_list", obj("doctype" to dt, "fields" to JSONArray(names.map { "`tab$dt`.`$it`" }).toString(),
            "filters" to (settings.optJSONArray("filters") ?: JSONArray()).toString(), "order_by" to sort, "start" to 0, "page_length" to 500)).optJSONArray("message") ?: JSONArray()
        fill(obj("columns" to JSONArray(names.map { known[it] ?: obj("fieldname" to "name", "label" to "ID", "fieldtype" to "Link", "options" to dt) }), "result" to rows))
    }

    private suspend fun fill(result: JSONObject) {
        val out = app.rust("report", obj("response" to result, "boot" to app.lite))
        val table = out.getJSONObject("table")
        raw = table.rows("rows")
        columns = table.rows("columns")
        val cells = out.optJSONArray("text") ?: JSONArray()
        val said = (0 until cells.length()).map { cells.optJSONArray(it).strings() }
        // Cents that are zero all the way down a column only make it harder to read.
        val whole = columns.indices.filter { c -> columns[c].str("fieldtype") == "Currency" && said.isNotEmpty() && said.all { r -> r.getOrNull(c).orEmpty().let { it.isBlank() || round(it) != it } } }.toSet()
        text = if (whole.isEmpty()) said else said.map { r -> r.mapIndexed { i, v -> if (i in whole) round(v) else v } }
        chart = table.optJSONObject("chart")
        message = table.str("message")
        totals = table.flag("has_total_row")
        ran = true
        // Many reports arrive sorted by what matters. Saying so beats showing no order at all.
        val body = raw.take(text.size - if (totals) 1 else 0)
        by = if (!sortable || body.size < 2) -1 else columns.indices.lastOrNull { c -> rightAligned(columns[c]) && body.map { it.num(columns[c].str("fieldname")) }.let { v -> v.first() > v.last() && v.zipWithNext().all { (a, b) -> a >= b } } } ?: -1
        down = true
        arrange()
    }

    /** Rows in the order shown: as the report gave them, or by one column. Totals stay last. */
    var rowOrder by mutableStateOf(emptyList<Int>())
        private set
    var by by mutableIntStateOf(-1)
        private set
    var down by mutableStateOf(true)
        private set

    /** A tree of accounts or groups loses its meaning in any other order. */
    val sortable get() = raw.none { it.optInt("indent") > 0 }

    fun sort(column: Int) {
        if (!sortable) return
        val number = rightAligned(columns[column])
        if (by != column) { by = column; down = number } else if (down == number) down = !down else by = -1
        arrange()
    }

    private fun arrange() {
        val body = (0 until text.size - if (totals) 1 else 0).toList()
        val sorted = if (by < 0) body else {
            val c = columns[by]
            val key = c.str("fieldname")
            val up = if (rightAligned(c)) body.sortedBy { raw.getOrNull(it)?.num(key) ?: 0.0 } else body.sortedBy { raw.getOrNull(it)?.str(key).orEmpty().lowercase() }
            if (down) up.reversed() else up
        }
        rowOrder = sorted
    }

    /** What a column adds up to, when the report itself says so. */
    fun total(label: String): Double? = if (!totals) null else columns.firstOrNull { it.label() == label }?.let { raw.lastOrNull()?.num(it.str("fieldname")) }

    fun export(format: String) = app.run(scope) {
        val file = name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").take(70)
        app.say("Getting $file…")
        val sheet = if (builder != null) null else try {
            app.media.fetch("/api/method/frappe.desk.query_report.export_query", obj("report_name" to name, "filters" to sent().toString(), "file_format_type" to format))
        } catch (e: ErpError) { if (e.kind != "not_found") throw e else null }
        // The server has no file for reports it prepares in the background, or for saved lists. What is on screen is complete, so it becomes the file.
        if (sheet != null) app.media.offer(file + if (format == "CSV") ".csv" else ".xlsx", sheet) else app.media.offer("$file.csv", csv().toByteArray())
    }

    /** What is shown, in the order it is shown. */
    fun csv(): String {
        val rows = rowOrder.mapNotNull { raw.getOrNull(it) } + listOfNotNull(raw.lastOrNull().takeIf { totals })
        return csv(columns.map { it.label() }, rows.map { r -> columns.map { plain(r.str(it.str("fieldname"))) } })
    }
}

fun csv(head: List<String>, rows: List<List<String>>): String {
    fun cell(v: String) = if (v.any { it in ",\"\n\r" }) "\"" + v.replace("\"", "\"\"") + "\"" else v
    // The mark at the start tells spreadsheets that this is UTF-8.
    return "\uFEFF" + (listOf(head) + rows).joinToString("\r\n") { r -> r.joinToString(",") { cell(it) } }
}

@Composable
fun ReportScreen(app: App, entry: Entry, name: String, preset: JSONObject) {
    val m = entry.model("report") { ReportModel(app, entry.scope, name, preset) }
    var sheet by remember { mutableStateOf("") }
    LaunchedEffect(m.busy) { if (!m.busy && !m.ran && m.missing.isNotEmpty() && m.error == null) sheet = "filters" }
    val across = rememberScrollState()
    val screen = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale * Type.chosen.scale
    // A report takes the usual column, and more of a wide screen only when its own columns need it.
    val room = remember(m.columns, m.text, screen, scale) { minOf(screen, maxOf(column, widths(m.columns, m.text, 0.dp, scale).fold(2.dp) { a, b -> a + b })) }
    val sizes = remember(m.columns, m.text, room, scale) { widths(m.columns, m.text, room, scale) }
    Page(app, name, actions = {
        if (m.fields.isNotEmpty()) IconBtn("list-filter", "Filters") { sheet = "filters" }
        IconBtn("ellipsis-vertical", "More") { sheet = "more" }
    }, bottom = { if (m.totals && m.text.isNotEmpty() && m.error == null) TotalRow(m, across, sizes, room) }, width = room) { pad ->
        when {
            m.error != null -> Box(Modifier.padding(pad)) { Failure(m.error) { m.run() } }
            m.busy && m.text.isEmpty() -> Skeleton(9, Modifier.padding(pad).padding(gutter, 4.dp))
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = pad) {
                item("filters") { FilterChips(m) { sheet = "filters" } }
                if (m.summary.isNotEmpty()) item("summary") {
                    LazyRow(Modifier.padding(top = 8.dp), contentPadding = PaddingValues(horizontal = gutter), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(m.summary) { (label, value, tone) ->
                            Column(Modifier.padding(end = 14.dp)) {
                                Txt(value, Type.amount, if (tone in listOf("red", "green")) erp.tone(tone).fg else erp.ink, lines = 1); Txt(label, Type.tiny, erp.faint, lines = 1)
                            }
                        }
                    }
                }
                m.chart?.let { c -> if (chartData(c) != null) item("chart") { Column(Modifier.padding(gutter, 12.dp)) {
                    val name = chartData(c)?.series?.firstOrNull()?.name.orEmpty()
                    Chart(app, c, c.str("fieldtype") == "Currency" || m.columns.any { it.str("fieldtype") == "Currency" && it.label() == name }, if (name.isBlank()) "" else name + (m.columns.firstOrNull()?.let { " by " + it.label().lowercase() } ?: ""), m.total(name))
                } } }
                if (m.message.isNotBlank()) item("message") { Txt(m.message, Type.body, erp.soft, Modifier.padding(20.dp, 12.dp)) }
                if (m.text.isEmpty()) item("none") {
                    if (m.missing.isNotEmpty()) Empty("list-filter", "Choose filters first", "This report needs " + m.missing.joinToString { it.label().lowercase() } + ".", "Choose") { sheet = "filters" }
                    else if (m.message.isBlank()) Empty("inbox", "No results", "Nothing matches these filters.", if (m.fields.isEmpty()) "" else "Change filters") { sheet = "filters" }
                } else reportTable(app, m, across, sizes)
            }
        }
    }
    when (sheet) {
        "filters" -> ReportFilters(app, m) { sheet = "" }
        "more" -> OptionSheet(name, listOfNotNull(
            Option("Refresh", "refresh-cw") { m.run() },
            if (m.builder == null) Option("Export to Excel", "sheet") { m.export("Excel") } else null,
            Option("Export to CSV", "file-down") { m.export("CSV") },
            Option("Open in browser", "external-link") { app.desk("/desk/query-report/" + enc(name)) }
        )) { sheet = "" }
    }
}

@Composable
private fun FilterChips(m: ReportModel, onClick: () -> Unit) {
    val set = m.fields.filter { m.values.str(it.str("fieldname")).let { v -> v.isNotBlank() && v != "[]" && v != "0" } }
    if (set.isEmpty()) return
    FlowRow(Modifier.padding(horizontal = gutter), Arrangement.spacedBy(8.dp)) {
        for (f in set.take(6)) {
            val v = m.shown(f)
            Choice(if (f.str("fieldtype") == "Check") f.label() else "${f.label()}: ${v.take(24)}", false, if (f.str("fieldtype").startsWith("Date")) "calendar" else "", onClick)
        }
    }
}

/** Width of every column from what is in it, stretched to fill a screen that has room to spare. */
private fun widths(columns: List<JSONObject>, text: List<List<String>>, room: Dp, scale: Float): List<Dp> {
    val sizes = columns.mapIndexed { i, c ->
        val longest = text.take(60).maxOfOrNull { it.getOrNull(i).orEmpty().length } ?: 0
        val word = c.label().split(' ').maxOf { it.length }
        (7.4f * scale * maxOf(minOf(longest, 24), word + 3) + 18f).coerceIn(if (i == 0) 120f else 58f, if (i == 0) 164f else 200f).dp
    }.toMutableList()
    // Two short of the edge, since rounding to whole pixels must not make it scroll.
    val spare = room - 2.dp - sizes.fold(0.dp) { a, b -> a + b }
    if (spare > 0.dp) return sizes.mapIndexed { i, w -> w + if (sizes.size == 1) spare else if (i == 0) spare / 2 else spare / 2 / (sizes.size - 1) }
    // A little too wide is better solved by wrapping the names than by scrolling.
    if (sizes.isNotEmpty() && sizes[0] + spare >= 104.dp) sizes[0] += spare
    return sizes
}
private fun rightAligned(c: JSONObject) = c.str("fieldtype") in setOf("Currency", "Int", "Float", "Percent", "Duration")

/** The first column stays put while the rest scroll sideways together. */
private fun androidx.compose.foundation.lazy.LazyListScope.reportTable(app: App, m: ReportModel, across: ScrollState, sizes: List<Dp>) {
    fun Modifier.more() = drawWithContent {
        drawContent()
        // A soft edge says there is more to the right.
        if (across.canScrollForward) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.14f)), size.width - 20.dp.toPx(), size.width), Offset(size.width - 20.dp.toPx(), 0f))
    }
    val first = m.columns.firstOrNull() ?: return
    val rest = m.columns.drop(1)
    stickyHeader("head") {
        Row(Modifier.fillMaxWidth().background(erp.canvas).padding(top = 8.dp).background(erp.card).heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
            Head(m, 0, Modifier.width(sizes[0]).padding(start = gutter, end = 8.dp))
            Row(Modifier.more().horizontalScroll(across)) { rest.indices.forEach { n -> Head(m, n + 1, Modifier.width(sizes[n + 1]).padding(horizontal = 8.dp)) } }
        }
        Divider(0.dp)
    }
    items(m.rowOrder) { i ->
        val cells = m.text.getOrNull(i) ?: return@items
        val row = m.raw.getOrNull(i) ?: JSONObject()
        val total = (m.totals && i == m.text.lastIndex) || row.flag("bold") || row.str("is_total_row") == "1"
        val style = if (total) Type.smallStrong else Type.small
        Column(Modifier.background(if (total) erp.field else erp.card)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Cell(app, first, row, plain(cells.getOrNull(0).orEmpty()), style, Modifier.width(sizes[0]).padding(start = gutter + 10.dp * row.optInt("indent"), end = 8.dp))
                Row(Modifier.more().horizontalScroll(across)) { rest.forEachIndexed { n, c -> Cell(app, c, row, plain(cells.getOrNull(n + 1).orEmpty()), style, Modifier.width(sizes[n + 1]).padding(horizontal = 8.dp)) } }
            }
            Divider(0.dp)
        }
    }
    item("end") { if (m.totals) Spacer(Modifier.height(4.dp)) else Txt("${m.text.size} rows", Type.small, erp.faint, Modifier.padding(gutter)) }
}

/** What it all adds up to stays in sight, and moves sideways with the table. */
@Composable
private fun TotalRow(m: ReportModel, across: ScrollState, sizes: List<Dp>, room: Dp) {
    val cells = m.text.lastOrNull() ?: return
    Column(Modifier.background(erp.field)) {
        HorizontalDivider(thickness = 1.dp, color = erp.edge)
        Row(Modifier.readable(room).navigationBarsPadding().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(plain(cells.getOrNull(0).orEmpty()).ifBlank { "Total" }, Type.smallStrong, modifier = Modifier.width(sizes[0]).padding(start = gutter, end = 8.dp), lines = 1)
            Row(Modifier.horizontalScroll(across)) {
                for (n in 1 until m.columns.size) Txt(plain(cells.getOrNull(n).orEmpty()), Type.smallStrong, modifier = Modifier.width(sizes[n]).padding(horizontal = 8.dp), lines = 1, align = if (rightAligned(m.columns[n])) TextAlign.End else null)
            }
        }
    }
}

@Composable
private fun Head(m: ReportModel, n: Int, modifier: Modifier) {
    val c = m.columns[n]
    val on = m.by == n
    Row(Modifier.clickable(m.sortable, "Sort by ${c.label()}") { m.sort(n) }.heightIn(min = 48.dp).then(modifier), if (rightAligned(c)) Arrangement.End else Arrangement.Start, Alignment.CenterVertically) {
        Txt(c.label(), Type.tiny, if (on) erp.ink else erp.faint, Modifier.weight(1f, false), 2, if (rightAligned(c)) TextAlign.End else null)
        if (!on && m.sortable) ErpIcon("chevrons-up-down", erp.faint, 12.dp, modifier = Modifier.padding(start = 2.dp))
        if (on) ErpIcon(if (m.down) "arrow-down" else "arrow-up", erp.ink, 13.dp, if (m.down) "Highest first" else "Lowest first", Modifier.padding(start = 3.dp))
    }
}

@Composable
private fun Cell(app: App, c: JSONObject, row: JSONObject, text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier) {
    val target = when (c.str("fieldtype")) { "Link" -> c.str("options"); "Dynamic Link" -> row.str(c.str("options")); else -> "" }
    val value = row.str(c.str("fieldname"))
    val go = target.isNotBlank() && value.isNotBlank() && app.can("read", target)
    val tap = if (go) Modifier.clickable { app.openDoc(target, value) }.padding(vertical = 12.dp) else Modifier
    val negative = rightAligned(c) && row.num(c.str("fieldname")) < 0
    Txt(text, style, if (go) erp.accent else if (negative) erp.danger else erp.ink, tap.then(modifier), 2, if (rightAligned(c)) TextAlign.End else null)
}

@Composable
private fun ReportFilters(app: App, m: ReportModel, onClose: () -> Unit) {
    var pick by remember { mutableStateOf<JSONObject?>(null) }
    Sheet("Filters", onClose, footer = { Row(Modifier.padding(gutter, 10.dp)) { Btn("Show report", Modifier.fillMaxWidth(), enabled = m.missing.isEmpty()) { onClose(); m.run() } } }) {
        Column(Modifier.padding(bottom = 6.dp), Arrangement.spacedBy(12.dp)) {
            for (f in m.fields) {
                val key = f.str("fieldname")
                val label = f.label() + if (f.flag("reqd") || f.flag("mandatory")) " *" else ""
                val list = m.values.optJSONArray(key)
                val value = list?.strings()?.joinToString(", ") ?: m.values.str(key)
                val clear: (() -> Unit) = { m.set(key, null) }
                when (f.str("fieldtype")) {
                    "Check" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val on = m.values.flag(key) || value == "1"
                        Txt(f.label(), Type.body, modifier = Modifier.weight(1f)); Choice("No", !on) { m.set(key, 0) }; Choice("Yes", on) { m.set(key, 1) }
                    }
                    "Date", "Datetime" -> PickField(label, m.shown(f), "Any", "calendar", onClear = clear) { app.pickDate(value) { m.set(key, it) } }
                    "DateRange" -> PickField(label, value, "Any", "calendar", onClear = clear) { app.pickDate(list?.optString(0).orEmpty()) { a -> app.pickDate(list?.optString(1).orEmpty()) { b -> m.set(key, JSONArray().put(a).put(b)) } } }
                    "Link", "MultiSelectList", "Dynamic Link" -> {
                        val target = if (f.str("fieldtype") == "Dynamic Link") m.values.str(f.str("options")) else f.str("options")
                        if (target.isBlank() || '\n' in target) Field(label, value, hint = "Separate with commas") { t -> m.set(key, if (t.isBlank()) null else if (f.str("fieldtype") == "MultiSelectList") JSONArray(t.split(',').map { it.trim() }.filter { it.isNotBlank() }) else t) }
                        else PickField(label, value, "Any", "search", onClear = clear) { pick = f }
                    }
                    "Select", "Autocomplete" -> {
                        var open by remember { mutableStateOf(false) }
                        val options = f.str("options").lines().map { it.trim() }.filter { it.isNotBlank() }
                        PickField(label, value, "Any", onClear = clear) { open = true }
                        if (open) OptionSheet(f.label(), options.map { o -> Option(o, selected = o == value) { m.set(key, o) } }) { open = false }
                    }
                    else -> Field(label, value) { m.set(key, it.ifBlank { null }) }
                }
            }
        }
    }
    pick?.let { f ->
        val key = f.str("fieldname")
        val target = if (f.str("fieldtype") == "Dynamic Link") m.values.str(f.str("options")) else f.str("options")
        LinkSheet(app, target, f.label(), onClose = { pick = null }) { v, _ ->
            if (f.str("fieldtype") == "MultiSelectList") m.set(key, JSONArray((m.values.optJSONArray(key).strings() + v).distinct())) else m.set(key, v)
        }
    }
}

// Number cards and charts ---------------------------------------------------------------------------

/** Filters saved with a card or chart, with today's dates and the user's company filled in. */
private suspend fun App.widgetFilters(doc: JSONObject, asObject: Boolean): Any {
    suspend fun resolve(expression: String): String {
        if (expression == "frappe.session.user") return user
        val script = "{fieldname:'value',fieldtype:'Data',default:$expression}"
        return rust("filters", obj("script" to script, "today" to today, "defaults" to defaults)).rows("fields").firstOrNull()?.str("default").orEmpty()
    }
    if (asObject) {
        val out = runCatching { JSONObject(doc.str("filters_json")) }.getOrDefault(JSONObject())
        val extra = runCatching { JSONObject(doc.str("dynamic_filters_json")) }.getOrDefault(JSONObject())
        for (key in extra.keys().asSequence().toList()) resolve(extra.str(key)).takeIf { it.isNotBlank() }?.let { out.put(key, it) }
        return out
    }
    val out = runCatching { JSONArray(doc.str("filters_json")) }.getOrDefault(JSONArray())
    val extra = runCatching { JSONArray(doc.str("dynamic_filters_json")) }.getOrDefault(JSONArray())
    for (i in 0 until extra.length()) {
        val rule = extra.optJSONArray(i) ?: continue
        val value = resolve(rule.optString(3))
        if (value.isNotBlank()) out.put(rule.put(3, value))
    }
    return out
}

class Metric(val label: String, val value: String, val open: () -> Unit)

private suspend fun metric(app: App, name: String, saved: Boolean): Metric {
    val doc = app.record("Number Card", name, saved)
    val kind = doc.str("type")
    val label = doc.str("label").ifBlank { name }
    if (kind == "Report") {
        val report = doc.str("report_name")
        val filters = app.widgetFilters(doc, true) as JSONObject
        val result = app.get(RUN, obj("report_name" to report, "filters" to filters.toString(), "are_default_filters" to 0), saved).optJSONObject("message") ?: JSONObject()
        val table = app.rust("report", obj("response" to result, "boot" to app.lite)).getJSONObject("table")
        val rows = table.rows("rows").dropLast(if (table.flag("has_total_row")) 1 else 0)
        val money = doc.str("currency").isNotBlank() || table.rows("columns").any { it.str("fieldname") == doc.str("report_field") && it.str("fieldtype") == "Currency" }
        val numbers = rows.map { it.num(doc.str("report_field")) }
        val value = when (doc.str("report_function").ifBlank { doc.str("function") }) {
            "Count" -> numbers.size.toDouble(); "Maximum" -> numbers.maxOrNull(); "Minimum" -> numbers.minOrNull(); "Average" -> if (numbers.isEmpty()) null else numbers.average(); else -> numbers.sum()
        }
        return Metric(label, app.short(value ?: 0.0, money)) { app.go(Screen.Report(report, filters.toString())) }
    }
    if (kind == "Custom") throw ErpError("validation", "Desk only")
    val dt = doc.str("document_type")
    val filters = app.widgetFilters(doc, false) as JSONArray
    val card = obj("function" to doc.str("function"), "document_type" to dt, "aggregate_function_based_on" to doc.str("aggregate_function_based_on"), "parent_document_type" to doc.str("parent_document_type"))
    val value = app.get("frappe.desk.doctype.number_card.number_card.get_result", obj("doc" to card.toString(), "filters" to filters.toString()), saved)
    val money = doc.str("function") != "Count" && (Regex("value|amount|cost").containsMatchIn(doc.str("aggregate_function_based_on")) || runCatching { app.meta(dt, saved).getJSONObject("meta").rows("fields").any { it.str("fieldname") == doc.str("aggregate_function_based_on") && it.str("fieldtype") == "Currency" } }.getOrDefault(false))
    return Metric(label, app.short(value.num("message"), money)) { app.openList(dt, filters) }
}

/** Large amounts the way people say them: 12.4 L, 3.1 Cr, or 1.2 M where that is the custom. */
fun App.short(n: Double, money: Boolean): String {
    val formats = boot?.optJSONObject("formats") ?: JSONObject()
    val indian = formats.str("number").startsWith("#,##,")
    val steps = if (indian) listOf(1e7 to " Cr", 1e5 to " L") else listOf(1e9 to " B", 1e6 to " M", 1e4 to " K")
    val step = steps.firstOrNull { abs(n) >= it.first }
    val body = if (step != null) "%.${if (abs(n) / step.first >= 100) 0 else 2}f".format(java.util.Locale.ROOT, n / step.first).trimEnd('0').trimEnd('.') + step.second
        else (if (n % 1.0 == 0.0) "%,d".format(java.util.Locale.ROOT, n.toLong()) else "%,.2f".format(java.util.Locale.ROOT, n))
    val symbol = formats.optJSONObject("symbols")?.str(formats.str("currency")).orEmpty().ifBlank { formats.str("currency") }
    return if (money) "$symbol $body" else body
}

@Composable
fun Cards(app: App, entry: Entry, names: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        names.chunked(2).forEach { pair -> Row(Modifier.height(IntrinsicSize.Max)) {
            NumberCard(app, entry, pair[0], Modifier.weight(1f).fillMaxHeight())
            Spacer(Modifier.width(10.dp))
            if (pair.size > 1) NumberCard(app, entry, pair[1], Modifier.weight(1f).fillMaxHeight()) else Spacer(Modifier.weight(1f))
        } }
    }
}

@Composable
fun NumberCard(app: App, entry: Entry, name: String, modifier: Modifier) {
    val load = entry.model("card/$name") { Load(entry.scope) { saved -> metric(app, name, saved) } }
    val data = load.data
    Column(modifier.clip(RoundedCornerShape(12.dp)).clickable(data != null) { data?.open?.invoke() }.padding(10.dp, 6.dp)) {
        Txt(data?.value ?: if (load.error != null) "–" else " ", Type.figure, lines = 1)
        Txt(data?.label ?: name, Type.small, erp.faint, lines = 2)
    }
}

private suspend fun chart(app: App, name: String, saved: Boolean): JSONObject {
    val doc = app.record("Dashboard Chart", name, saved)
    val kind = doc.str("chart_type")
    val filters = app.widgetFilters(doc, kind == "Report" || kind == "Custom")
    val data = when (kind) {
        "Report" -> {
            val result = app.get(RUN, obj("report_name" to doc.str("report_name"), "filters" to filters.toString(), "are_default_filters" to 0), saved).optJSONObject("message") ?: JSONObject()
            val x = doc.str("x_field")
            val ys = doc.rows("y_axis").map { it.str("y_field") }
            if (doc.flag("use_report_chart") || x.isBlank() || ys.isEmpty()) result.optJSONObject("chart")?.let { it.optJSONObject("data")?.put("type", it.str("type")) } ?: JSONObject()
            else {
                val rows = app.rust("report", obj("response" to result, "boot" to app.lite)).getJSONObject("table").let { t -> t.rows("rows").dropLast(if (t.flag("has_total_row")) 1 else 0) }
                obj("labels" to JSONArray(rows.map { it.str(x) }), "datasets" to JSONArray(ys.map { y -> obj("name" to y.replace('_', ' '), "values" to JSONArray(rows.map { it.num(y) })) }))
            }
        }
        "Custom" -> {
            val source = when (doc.str("source")) {
                "Account Balance Timeline" -> "erpnext.accounts.dashboard_chart_source.account_balance_timeline.account_balance_timeline.get"
                "Stock Value by Item Group" -> "erpnext.stock.dashboard_chart_source.stock_value_by_item_group.stock_value_by_item_group.get"
                "Warehouse wise Stock Value" -> "erpnext.stock.dashboard_chart_source.warehouse_wise_stock_value.warehouse_wise_stock_value.get"
                else -> throw ErpError("validation", "Desk only")
            }
            app.get(source, obj("chart_name" to name, "filters" to filters.toString())).optJSONObject("message") ?: JSONObject()
        }
        else -> app.get("frappe.desk.doctype.dashboard_chart.dashboard_chart.get", obj("chart_name" to name, "filters" to filters.toString()), saved).optJSONObject("message") ?: JSONObject()
    }
    if (kind in listOf("Sum", "Average") && Regex("value|amount|total|cost|price").containsMatchIn(doc.str("value_based_on")) || kind == "Custom" || doc.str("currency").isNotBlank()) data.put("money", 1)
    return data.put("title", doc.str("chart_name").ifBlank { name }).put("type", doc.str("type").lowercase())
}

@Composable
fun ChartCard(app: App, entry: Entry, name: String) {
    val load = entry.model("chart/$name") { Load(entry.scope) { saved -> chart(app, name, saved) } }
    val data = load.data
    // A chart with nothing in it only takes up room.
    if (data != null && chartData(data) == null || data == null && load.error != null) return
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Txt(data?.str("title") ?: name, Type.smallStrong, erp.soft, Modifier.padding(bottom = 10.dp), 1)
        if (data == null) Spacer(Modifier.height(150.dp)) else Chart(app, data, data.flag("money"))
    }
}

class Series(val name: String, val values: List<Double>)
class ChartData(val labels: List<String>, val series: List<Series>, val type: String)

fun chartData(c: JSONObject): ChartData? {
    val data = c.optJSONObject("data") ?: c
    var labels = data.list("labels").map { plain(it) }
    var series = data.rows("datasets").map { d -> Series(plain(d.str("name")), (0 until (d.optJSONArray("values")?.length() ?: 0)).map { i -> d.getJSONArray("values").optDouble(i).takeIf { it.isFinite() } ?: 0.0 }) }
    data.optJSONObject("dataPoints")?.takeIf { labels.isEmpty() }?.let { p ->
        val keys = p.keys().asSequence().sorted().toList()
        labels = keys.map { k -> runCatching { Instant.ofEpochSecond(k.toLong()).atZone(ZoneOffset.UTC).toLocalDate().toString() }.getOrDefault(k) }
        series = listOf(Series("", keys.map { p.num(it) }))
    }
    if (labels.isEmpty() || series.isEmpty() || series.all { s -> s.values.all { it == 0.0 } }) return null
    return ChartData(labels, series, c.str("type").ifBlank { data.str("type") })
}

@Composable
private fun seriesColors() = listOf(erp.accent, erp.tone("blue").fg, erp.tone("green").fg, erp.tone("purple").fg, erp.tone("orange").fg, erp.tone("teal").fg)

@Composable
fun Chart(app: App, json: JSONObject, money: Boolean, by: String = "", total: Double? = null) {
    val c = remember(json) { chartData(json) } ?: return
    val colors = seriesColors()
    if (c.type in listOf("pie", "donut", "percentage") || (c.series.size == 1 && c.type != "line" && c.labels.none(::isTime))) return Shares(app, c, colors, money, by, total)
    var picked by remember(json) { mutableIntStateOf(-1) }
    val high = c.series.maxOf { it.values.maxOrNull() ?: 0.0 }.coerceAtLeast(0.0)
    val low = c.series.minOf { it.values.minOrNull() ?: 0.0 }.coerceAtMost(0.0)
    val span = (high - low).takeIf { it > 0 } ?: 1.0
    val line = erp.line
    val faded = erp.faint
    val count = c.labels.size
    Column(Modifier.semantics { contentDescription = "Chart. " + c.labels.zip(c.series[0].values).takeLast(12).joinToString { "${it.first}: ${"%.0f".format(it.second)}" } }) {
        val at = if (picked in 0 until count) picked else count - 1
        Row(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Txt(c.labels[at], Type.small, erp.faint, lines = 1)
            c.series.forEachIndexed { i, s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(colors[i % colors.size], CircleShape))
                    Txt((s.name.takeIf { c.series.size > 1 }?.plus(" ") ?: "") + app.short(s.values.getOrElse(at) { 0.0 }, money), Type.smallStrong, modifier = Modifier.padding(start = 5.dp), lines = 1)
                }
            }
        }
        Txt(app.short(high, money), Type.tiny, erp.faint, Modifier.align(Alignment.End).padding(bottom = 2.dp), 1)
        Canvas(Modifier.fillMaxWidth().height(140.dp).pointerInput(json) { detectTapGestures { p -> picked = (p.x / size.width * count).toInt().coerceIn(0, count - 1) } }) {
            val zero = (high / span * size.height).toFloat()
            for (g in 0..3) drawLine(line, Offset(0f, size.height * g / 3), Offset(size.width, size.height * g / 3), 1.dp.toPx())
            val slot = size.width / count
            fun y(v: Double) = ((high - v) / span * size.height).toFloat()
            if (c.type == "line" || count > 24) c.series.forEachIndexed { i, s ->
                val path = Path()
                s.values.take(count).forEachIndexed { n, v -> val x = slot * n + slot / 2; if (n == 0) path.moveTo(x, y(v)) else path.lineTo(x, y(v)) }
                drawPath(path, colors[i % colors.size], style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawCircle(colors[i % colors.size], 4.5.dp.toPx(), Offset(slot * at + slot / 2, y(s.values.getOrElse(at) { 0.0 })))
            } else {
                val group = slot * 0.68f
                val w = (group / c.series.size).coerceAtMost(26.dp.toPx())
                c.series.forEachIndexed { i, s ->
                    s.values.take(count).forEachIndexed { n, v ->
                        val x = slot * n + (slot - w * c.series.size) / 2 + w * i
                        val top = minOf(y(v), zero)
                        drawRoundRect(colors[i % colors.size].copy(alpha = if (n == at) 1f else 0.34f), Offset(x, top), Size(w * 0.9f, abs(y(v) - zero).coerceAtLeast(1f)), CornerRadius(3.dp.toPx()))
                    }
                }
            }
            if (low < 0) drawLine(faded, Offset(0f, zero), Offset(size.width, zero), 1.dp.toPx())
        }
        Row(Modifier.padding(top = 6.dp)) {
            Txt(c.labels.first(), Type.tiny, erp.faint, Modifier.weight(1f), 1)
            if (count > 4) Txt(c.labels[count / 2], Type.tiny, erp.faint, lines = 1)
            Txt(c.labels.last(), Type.tiny, erp.faint, Modifier.weight(1f), 1, TextAlign.End)
        }
    }
}

private val months = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split(' ')
private fun isTime(label: String) = label.any { it.isDigit() } || months.any { label.startsWith(it, true) }

/** The number as the table below writes it, without empty cents. */
private fun exact(app: App, v: Double, money: Boolean): String {
    val formats = app.boot?.optJSONObject("formats") ?: JSONObject()
    val df = java.text.DecimalFormat(if (v % 1.0 == 0.0) "0" else "0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(abs(v))
    val pattern = formats.str("number")
    val (group, point) = when (pattern) { "#.###,##" -> "." to ","; "# ###.##" -> " " to "."; "# ###,##" -> " " to ","; "#'###.##" -> "'" to "."; else -> "," to "." }
    val whole = df.substringBefore('.')
    val head = if (pattern.startsWith("#,##,") && whole.length > 3) whole.dropLast(3).reversed().chunked(2).joinToString(group).reversed() + group + whole.takeLast(3) else whole.reversed().chunked(3).joinToString(group).reversed()
    return (if (v < 0) "-" else "") + (if (money) app.symbol("") + " " else "") + head + if ('.' in df) point + df.substringAfter('.') else ""
}

/** Parts of a whole read better as ranked bars than as slices. */
@Composable
private fun Shares(app: App, c: ChartData, colors: List<Color>, money: Boolean, by: String, total: Double?) {
    val rows = c.labels.zip(c.series[0].values).sortedByDescending { abs(it.second) }.take(6)
    val top = rows.maxOfOrNull { abs(it.second) }?.takeIf { it > 0 } ?: 1.0
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (by.isNotBlank()) Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
            Txt(by, Type.heading, modifier = Modifier.weight(1f), lines = 2)
            if (total != null) Txt(exact(app, total, money), Type.amount)
        }
        // In a report the table below names every row, so here it is enough to see how the total divides.
        val whole = c.series[0].values.sum()
        if (by.isNotBlank() && rows.all { it.second >= 0 } && whole > 0) return@Column Split(rows, whole, colors[0])
        rows.forEach { (label, v) ->
            Column {
                Row { Txt(label, Type.small, erp.soft, Modifier.weight(1f), 1); Txt(exact(app, v, money), Type.smallStrong) }
                Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(8.dp)) { Box(Modifier.fillMaxWidth((abs(v) / top).toFloat().coerceIn(0.01f, 1f)).fillMaxHeight().background(colors[0], CircleShape)) }
            }
        }
    }
}

/** One bar for the whole, and the three largest parts in words. */
@Composable
private fun Split(rows: List<Pair<String, Double>>, whole: Double, color: Color) {
    val shades = listOf(1f, 0.72f, 0.5f, 0.34f, 0.24f, 0.16f)
    Row(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(erp.track), Arrangement.spacedBy(2.dp)) {
        rows.forEachIndexed { i, (_, v) -> if (v > 0) Box(Modifier.weight((v / whole).toFloat().coerceAtLeast(0.004f)).fillMaxHeight().background(erp.canvas).background(color.copy(alpha = shades[i]))) }
        val rest = 1 - rows.sumOf { it.second } / whole
        if (rest > 0.004) Spacer(Modifier.weight(rest.toFloat()))
    }
    FlowRow(Modifier.padding(top = 2.dp), Arrangement.spacedBy(16.dp), Arrangement.spacedBy(4.dp)) {
        rows.take(3).forEachIndexed { i, (label, v) ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(color.copy(alpha = shades[i]), CircleShape))
                Txt("$label ${"%.0f".format(100 * v / whole)}%", Type.small, erp.soft, lines = 1)
            }
        }
    }
}


@Composable
fun DashboardScreen(app: App, entry: Entry, name: String) {
    val cards = entry.model("cards") { Load(entry.scope) { app.get("frappe.desk.doctype.dashboard.dashboard.get_permitted_cards", obj("dashboard_name" to name)).rows("message").map { c -> c.str("card") } } }
    val charts = entry.model("charts") { Load(entry.scope) { app.get("frappe.desk.doctype.dashboard.dashboard.get_permitted_charts", obj("dashboard_name" to name)).rows("message").map { c -> c.str("chart") } } }
    Page(app, name, actions = { IconBtn("external-link", "Open in browser") { app.desk("/desk/dashboard-view/" + enc(name)) } }) { pad ->
        val error = charts.error ?: cards.error
        if (error != null && charts.data == null && cards.data == null) return@Page Box(Modifier.padding(pad)) { Failure(error) { cards.reload(); charts.reload() } }
        if (charts.busy && charts.data == null) return@Page Skeleton(6, Modifier.padding(pad).padding(gutter, 4.dp))
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = gutter), contentPadding = pad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item("cards") { Cards(app, entry, cards.data.orEmpty()) }
            items(charts.data.orEmpty()) { ChartCard(app, entry, it) }
            if (charts.data?.isEmpty() == true && cards.data?.isEmpty() == true) item("none") { Empty("layout-dashboard", "Nothing on this dashboard", "You may not have access to its charts.") }
            item("end") { Spacer(Modifier.height(16.dp)) }
        }
    }
}
