package `in`.lumevo.erp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun RootTitle(text: String, action: @Composable () -> Unit = {}) {
    Row(Modifier.readable().statusBarsPadding().heightIn(min = 60.dp).padding(start = gutter, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(text, Type.display, modifier = Modifier.weight(1f).semantics { heading() })
        action()
    }
}

// Search --------------------------------------------------------------------------------------------

private class Places(val lists: List<Pair<String, String>>, val reports: List<Pair<String, JSONObject>>)

@Composable
fun SearchScreen(app: App, entry: Entry) {
    var query by rememberSaveable { mutableStateOf("") }
    var found by remember { mutableStateOf<List<JSONObject>?>(null) }
    var faces by remember { mutableStateOf(emptyMap<String, Map<String, ListRow>>()) }
    var busy by remember { mutableStateOf(false) }
    val boot = app.boot ?: return
    // What the sidebars name is what people know. The other few hundred DocTypes stay behind a search.
    val places = remember(boot) {
        val all = boot.rows("spaces").flatMap { s -> s.items().map { s.title() to it } }
        Places(all.filter { it.second.kind == "List" }.map { it.second.dt to it.first }.distinctBy { it.first },
            all.filter { it.second.kind == "Report" }.mapNotNull { (_, i) -> i.target?.let { i.label to it } }.distinctBy { it.first })
    }
    val types = remember(boot) { boot.list("can_read") }
    val q = query.trim()
    fun matches(names: List<String>) = names.filter { it.contains(q, true) }.sortedBy { if (it.startsWith(q, true)) 0 else 1 }

    LaunchedEffect(q) {
        found = null
        if (q.length < 2) return@LaunchedEffect
        delay(280)
        busy = true
        found = try { app.get("frappe.utils.global_search.search", obj("text" to q, "limit" to 20)).rows("message") } catch (_: ErpError) { emptyList() }
        busy = false
        // The search knows only names. Amount, date and status tell two orders of one customer apart.
        for ((dt, same) in found.orEmpty().groupBy { it.str("doctype") }.entries.take(5)) try { faces = faces + (dt to app.listRows(dt, same.map { it.str("name") }.distinct())) } catch (_: ErpError) { /* The name is enough. */ }
    }
    Column(Modifier.fillMaxSize().readable().imePadding()) {
        Row(Modifier.statusBarsPadding().padding(start = 4.dp, end = gutter, top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn("arrow-left", "Back") { app.back() }
            SearchBox(query, "Orders, items, people, reports", Modifier.weight(1f), scan = if (app.can("read", "Item")) ({ app.go(Screen.Tool("scan")) }) else null) { query = it }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(gutter, 6.dp, gutter, 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (q.isEmpty()) {
                if (app.recents.isNotEmpty()) item("recent") {
                    Block("Recent", app.recents.take(6)) { r -> NavRow(r.str("title").ifBlank { r.str("name") }, r.str("dt"), app.look(r.str("dt")).first, trailing = {}) { app.openDoc(r.str("dt"), r.str("name")) } }
                }
                item("browse") {
                    val common = listOf("Item", "Customer", "Supplier", "Sales Order", "Work Order", "Purchase Order", "Sales Invoice", "Employee").filter { it in types }
                    Block("Browse", common) { dt -> NavRow(dt, icon = app.look(dt).first) { app.openList(dt) } }
                }
                return@LazyColumn
            }
            val lists = matches(places.lists.map { it.first }).take(6)
            val others = if (lists.size < 4) matches(types).filter { it !in lists }.take(6 - lists.size) else emptyList()
            val reports = places.reports.filter { it.first.contains(q, true) }.take(5)
            if (lists.isNotEmpty() || others.isNotEmpty()) item("lists") {
                Block("Lists", lists + others) { dt ->
                    NavRow(dt, places.lists.firstOrNull { it.first == dt }?.second.orEmpty(), app.look(dt).first, trailing = {
                        if (app.writable && app.can("create", dt)) IconBtn("plus", "New $dt", erp.soft) { app.create(dt) } else ErpIcon("chevron-right", erp.faint, 18.dp)
                    }) { app.openList(dt) }
                }
            }
            if (reports.isNotEmpty()) item("reports") { Block("Reports", reports) { (label, target) -> NavRow(label, icon = "chart-column") { app.open(target) } } }
            val hits = found
            if (busy || hits == null && q.length > 1) item("wait") { Skeleton(3) }
            // One customer turns up in many documents, so results are sorted by what they are.
            else if (!hits.isNullOrEmpty()) hits.distinctBy { it.str("doctype") + it.str("name") }.groupBy { it.str("doctype") }.forEach { (dt, same) ->
                val (icon, tone) = app.look(dt)
                item("docs/$dt") {
                    Block(plural(dt), same) { h ->
                        val title = spoken(h)
                        val face = faces[dt]?.get(h.str("name")) ?: ListRow(h.str("name"), title, h.str("name").takeIf { it != title }.orEmpty(), "", "", "", "")
                        Row(Modifier.clickable { app.openDoc(dt, face.name) }.padding(start = gutter), verticalAlignment = Alignment.CenterVertically) { ErpIcon(icon, erp.tone(tone).fg, 21.dp); RecordRow(if (face.status.isBlank()) ListRow(face.name, face.title, face.detail, face.figure, "", "", "") else face, 12.dp) }
                    }
                }
            } else if (hits != null && lists.isEmpty() && others.isEmpty() && reports.isEmpty()) item("none") { Empty("search-x", "Nothing found for “$q”", "Try a document number, a customer or an item code.") }
        }
    }
}

/** Global search returns "Label : value ||| Label : value". The first value that reads like a name beats a code. */
private fun spoken(hit: JSONObject): String {
    val name = hit.str("name")
    val values = hit.str("content").split("|||").map { plain(it.substringAfter(" : ").trim()) }.filter { it != name && it.length in 3..80 }
    return values.firstOrNull { ' ' in it } ?: name
}

@Composable
private fun <T> Block(title: String, rows: List<T>, row: @Composable (T) -> Unit) = Column {
    Heading(title)
    Rows { rows.forEachIndexed { i, r -> if (i > 0) Divider(); row(r) } }
}

// Alerts --------------------------------------------------------------------------------------------

/** Who caused an alert, when its own words leave that out. */
private fun actor(n: JSONObject): String {
    val name = n.str("from_user").substringBefore('@').split('.', '_', '-').filter { it.isNotBlank() }.joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
    return if (name.isBlank() || plain(n.str("subject")).contains(name.substringBefore(' '), true)) "" else name
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlertsScreen(app: App, entry: Entry) {
    val load = entry.model("alerts") {
        Load(entry.scope) { saved -> app.get("frappe.desk.doctype.notification_log.notification_log.get_notification_logs", obj("limit" to 50), saved).optJSONObject("message")?.rows("notification_logs").orEmpty() }
    }
    LaunchedEffect(app.unread) { if (load.data != null) load.reload() }
    val list = load.data
    fun read(name: String?) = app.run(entry.scope) {
        val base = "frappe.desk.doctype.notification_log.notification_log."
        if (name == null) app.post(base + "mark_all_as_read", JSONObject()) else app.post(base + "mark_as_read", obj("docname" to name))
        load.reload()
    }
    Column(Modifier.fillMaxSize()) {
        RootTitle("Alerts") { if (app.writable && list.orEmpty().any { !it.flag("read") }) Btn("Mark all read", look = Look.Quiet) { read(null) } }
        PullToRefreshBox(load.busy && list != null, { load.reload() }, Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize().readable(), contentPadding = PaddingValues(gutter, 0.dp, gutter, 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    list == null && load.error != null -> item { Failure(load.error) { load.reload() } }
                    list == null -> item { Skeleton(6) }
                    list.isEmpty() -> item { Empty("bell", "You are all caught up", "Mentions, assignments and shared documents show up here.") }
                    else -> for ((title, rows) in list.groupBy { if (it.str("creation").take(10) == app.today) "Today" else "Earlier" }) item(title) {
                        Block(title, rows) { n ->
                            val fresh = !n.flag("read")
                            Row(Modifier.fillMaxWidth().clickable {
                                if (fresh && app.writable) read(n.str("name"))
                                if (n.str("document_name").isNotBlank()) app.openDoc(n.str("document_type"), n.str("document_name"))
                            }.padding(gutter, 12.dp), Arrangement.spacedBy(12.dp)) {
                                Avatar(n.str("from_user").substringBefore('@').ifBlank { "ERP" }, 36.dp)
                                Column(Modifier.weight(1f)) {
                                    Txt(plain(n.str("subject")), if (fresh) Type.strong else Type.body, lines = 3)
                                    Txt(listOf(actor(n), n.str("document_type"), app.ago(n.str("creation"))).filter { it.isNotBlank() }.joinToString("  ·  "), Type.small, erp.faint)
                                }
                                if (fresh) Box(Modifier.padding(top = 6.dp).size(9.dp).background(erp.accent, CircleShape))
                            }
                        }
                    }
                }
            }
        }
    }
}

// Profile -------------------------------------------------------------------------------------------

@Composable
fun ProfileScreen(app: App) {
    val boot = app.boot ?: return
    var ask by remember { mutableStateOf<Ask?>(null) }
    var sizing by remember { mutableStateOf(false) }
    var shading by remember { mutableStateOf(false) }
    val activity = app.activity
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).readable()) {
        RootTitle("Profile")
        Column(Modifier.padding(horizontal = gutter), Arrangement.spacedBy(16.dp)) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Avatar(boot.str("full_name"), 56.dp)
                    Column(Modifier.weight(1f)) { Txt(boot.str("full_name"), Type.heading); Txt(boot.str("user"), Type.small, erp.faint, lines = 1); Txt(if (app.demo) "Sample workshop" else "Site: ${app.host}", Type.small, erp.faint, lines = 1) }
                }
            }
            if (!app.demo) Rows {
                Row(Modifier.padding(gutter, 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ErpIcon("pencil", erp.soft)
                    Column(Modifier.weight(1f)) {
                        Txt("Allow changes", Type.body)
                        Txt(if (!app.account.mayWrite) "Off in this preview build. It can only read." else if (app.writable) "You can create, edit and submit." else "Read only. Turn on to create and edit.", Type.small, erp.faint)
                    }
                    Switch(app.writable, { on ->
                        if (on) ask = Ask("Allow changes to ${app.host}?", "You will be able to create, edit, submit and delete whatever your ERPNext account permits.", "Allow") { app.allowWrites(true) } else app.allowWrites(false)
                    }, enabled = app.account.mayWrite, colors = SwitchDefaults.colors(checkedTrackColor = erp.action, checkedThumbColor = erp.onAction, uncheckedTrackColor = erp.field, uncheckedThumbColor = erp.faint, uncheckedBorderColor = erp.line))
                }
                Divider(48.dp)
                NavRow("Waiting to send", "Drafts saved while offline", "cloud-upload") { app.go(Screen.Drafts) }
            }
            Rows {
                NavRow("Text size", Type.chosen.label, "a-large-small") { sizing = true }
                Divider(48.dp)
                NavRow("Appearance", Shade.chosen.label, "sun-moon") { shading = true }
                Divider(48.dp)
                val muted = Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                if (muted) {
                    NavRow("Notifications", "Off", "bell") { activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 85) }
                    Divider(48.dp)
                }
                if (!app.demo) { NavRow("My settings", "Password and preferences, in the browser", "settings") { app.desk("/desk/user/" + enc(app.user)) }; Divider(48.dp) }
                NavRow("Check for updates", "Version " + BuildConfig.VERSION_NAME, "download") { activity.checkUpdates(true) }
                Divider(48.dp)
                if (!app.demo) { NavRow("Try the sample workshop", "Made-up data you can change freely", "sparkles") { app.openSample() }; Divider(48.dp) }
                val report = remember { Crash.read(activity) }
                if (report.isNotBlank()) {
                    NavRow("The app stopped unexpectedly", "Share where it happened, so it can be fixed. It holds no business data.", "bug") { app.media.shareText(report); Crash.forget(activity) }
                    Divider(48.dp)
                }
                NavRow("Source code and help", "Free and open source", "code") { activity.openWeb("https://github.com/ssuvamm/erp-mobile") }
            }
            Rows {
                Row(Modifier.fillMaxWidth().clickable {
                    if (app.demo) app.signOut() else ask = Ask("Sign out?", "This removes saved data from this phone, including drafts that were not sent.", "Sign out", true) { app.signOut() }
                }.heightIn(min = 54.dp).padding(horizontal = gutter), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    ErpIcon("log-out", erp.danger)
                    Txt(if (app.demo) "Leave sample data" else "Sign out", Type.body, erp.danger)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (sizing) TextSizeSheet(app) { sizing = false }
    if (shading) OptionSheet("Appearance", Shade.entries.map { s -> Option(s.label, when (s) { Shade.Phone -> "smartphone"; Shade.Light -> "sun"; Shade.Dark -> "moon" }, selected = Shade.chosen == s) { app.chooseShade(s) } }) { shading = false }
    ask?.let { AskDialog(it) { ask = null } }
}

/** Changes at once, so the example and everything behind it show what was chosen. */
@Composable
private fun TextSizeSheet(app: App, onClose: () -> Unit) = Sheet("Text size", onClose, footer = { Row(Modifier.padding(gutter, 10.dp)) { Btn("Done", Modifier.fillMaxWidth(), onClick = onClose) } }) {
    Rows { RecordRow(ListRow("SO-26-0148", "Ridgeline Motorcycles", "SO-26-0148  ·  22 Dec", "₹ 13,760", "Draft", "gray", "")) }
    Spacer(Modifier.height(14.dp))
    Rows {
        TextSize.entries.forEachIndexed { i, size ->
            if (i > 0) Divider()
            // Each name in its own size, whatever is chosen now.
            Row(Modifier.fillMaxWidth().clickable { app.chooseText(size) }.heightIn(min = 54.dp).padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically) {
                Txt(size.label, Type.body.copy(fontSize = Type.body.fontSize * (size.scale / Type.chosen.scale)), modifier = Modifier.weight(1f))
                if (Type.chosen == size) ErpIcon("check", erp.accent, 20.dp, "Chosen now")
            }
        }
    }
    Txt("The text size in your phone's settings counts too.", Type.small, erp.faint, Modifier.padding(top = 10.dp))
}

@Composable
fun DraftsScreen(app: App, entry: Entry) {
    val load = entry.model("queue") { Load(entry.scope) { (app.call("queue") as JSONObject).rows("items") } }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var chosen by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    val list = load.data.orEmpty()
    Page(app, "Waiting to send", bottom = {
        if (app.writable && list.any { it.str("status") == "pending" }) ActionBar {
            Btn("Send now", Modifier.fillMaxWidth(), icon = "cloud-upload", busy = busy) {
                busy = true
                app.run(entry.scope, { busy = false; load.reload() }) {
                    app.sendWaiting(true)
                }
            }
        }
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = gutter)) {
            if (load.data == null && load.busy) Skeleton(3)
            else if (list.isEmpty()) Empty("cloud-upload", "Nothing waiting", "If you save a draft without a connection, it waits here until you are back online.")
            else Rows {
                list.forEachIndexed { i, d ->
                    if (i > 0) Divider(48.dp)
                    val state = when (d.str("status")) { "conflict" -> "Changed on the server" to "orange"; "uncertain" -> "Check the server" to "red"; "failed" -> "Needs a fix" to "orange"; else -> "Waiting" to "gray" }
                    NavRow(d.str("doctype"), d.str("error").ifBlank { d.str("name").takeUnless { it.startsWith("new-") }.orEmpty() }, "file-text", trailing = { Pill(state.first, state.second) }) {
                        chosen = d
                    }
                }
            }
        }
    }
    chosen?.let { d ->
        val fresh = d.str("name").startsWith("new-")
        val stale = d.str("status") == "conflict"
        fun open(over: Boolean) { app.run(app.scope) { app.reopen(d, over) } }
        OptionSheet(d.str("doctype"), listOfNotNull(
            if (stale && !fresh) Option("Put my version over the newest", "file-text", "You can check it before saving") { open(true) } else Option("Continue editing", "file-text") { open(false) },
            if (fresh) null else Option("See the copy on the server", "eye") { app.openDoc(d.str("doctype"), d.str("name")) },
            Option("Remove my version", "trash", danger = true) {
                ask = Ask("Remove this draft?", "Only the copy on this phone is removed. Anything already on the server stays.", "Remove", true) {
                    app.run(entry.scope, { load.reload() }) { app.call("discard", obj("id" to d.opt("id"))) }
                }
            }
        )) { chosen = null }
    }
    ask?.let { AskDialog(it) { ask = null } }
}
