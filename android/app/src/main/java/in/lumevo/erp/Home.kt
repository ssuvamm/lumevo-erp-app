package `in`.lumevo.erp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A sidebar entry with what the UI needs to draw it. */
class Item(val label: String, val icon: String, val kind: String, val target: JSONObject?, val dt: String)

fun JSONObject.items(): List<Item> = rows("items").map { row ->
    val target = row.optJSONObject("target")
    val screen = target?.optJSONObject("Screen")
    val kind = if (target?.has("Web") == true) "Web" else screen?.keys()?.asSequence()?.firstOrNull().orEmpty()
    Item(row.str("label"), entryIcon(row.str("icon"), kind), kind, target, screen?.optJSONObject("List")?.str("doctype").orEmpty())
}

fun JSONObject.title() = str("label").ifBlank { str("name") }

/** Modules by app, as the desk shows them. Those no app puts on its rail go last, under "More". */
private fun groups(boot: JSONObject): List<Pair<String, List<JSONObject>>> {
    val spaces = boot.rows("spaces")
    // Setup comes first on the desk. On a phone it is the module people need least.
    val docked = spaces.filter { it.flag("docked") }.ifEmpty { spaces }.sortedBy { it.str("name") in listOf("Setup", "HR Setup") }
    val titles = boot.rows("apps").associate { it.str("name") to it.str("title") }
    val order = titles.keys.toList()
    val byApp = docked.groupBy { it.str("app") }.toList().sortedBy { (app, _) -> order.indexOf(app).let { if (it < 0) 99 else it } }
    // An app with a single module does not deserve a tab of its own.
    val (large, small) = byApp.partition { it.second.size > 2 }
    val rest = small.flatMap { it.second } + (spaces - docked.toSet())
    return large.map { (app, list) -> titles[app].orEmpty().ifBlank { app.replaceFirstChar { it.uppercase() } } to list } +
        if (rest.isEmpty()) emptyList() else listOf((if (large.isEmpty()) "Modules" else "More") to rest)
}

/** One job: go somewhere. What needs doing is under "Work". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(app: App, entry: Entry) {
    val boot = app.boot ?: return
    val groups = remember(boot) { groups(boot) }
    var chosen by rememberSaveable { mutableStateOf(app.account.prefs.getString("homeApp", "").orEmpty()) }
    val current = groups.firstOrNull { it.first == chosen } ?: groups.firstOrNull()
    val job = runningJob(app, entry)
    var refreshing by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(erp.deep)) {
        HomeHeader(app, boot)
        PullToRefreshBox(refreshing, {
            refreshing = true
            entry.scope.launch { app.refreshBoot(); job?.reload(); refreshing = false }
        }, Modifier.weight(1f).clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(erp.canvas)) {
            // Short enough to need no lazy list, which would keep a job that loads late out of sight above.
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).readable().padding(bottom = 24.dp)) {
                job?.data?.firstOrNull()?.let { Box(Modifier.padding(start = gutter, end = gutter, top = 14.dp)) { RunningJob(app, it) } }
                run {
                    Column(Modifier.padding(top = if (groups.size > 1) 8.dp else 14.dp)) {
                        if (groups.size > 1) TextTabs(groups.map { it.first }, current?.first.orEmpty(), line = false) { name ->
                            chosen = name
                            app.account.prefs.edit().putString("homeApp", name).apply()
                        }
                        ModuleGrid(app, current?.second.orEmpty())
                    }
                }
                if (app.recents.isNotEmpty()) {
                    Column(Modifier.padding(horizontal = gutter).padding(top = 10.dp)) {
                        Heading("Recent")
                        Rows { app.recents.take(5).forEach { r -> RecentRow(app, r) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeHeader(app: App, boot: JSONObject) {
    Column(Modifier.statusBarsPadding().readable().padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Txt(app.defaults.str("company").ifBlank { app.host }, Type.title, Color.White, Modifier.semantics { heading() }, 1, fit = true)
                Txt(if (app.demo) "Sample data. Nothing here is real." else app.host, Type.small, erp.deepSoft, lines = 1)
            }
            Box(Modifier.offset(x = 5.dp).size(48.dp).clip(CircleShape).clickable(onClickLabel = "Open profile", role = Role.Button) { app.select(Screen.Profile) }, Alignment.Center) {
                Avatar(boot.str("full_name"), 38.dp, Tone(erp.mint, erp.deepField))
            }
        }
        Row(Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(16.dp)).background(erp.deepField), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 50.dp).clickable(role = Role.Button) { app.go(Screen.Search) }.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                ErpIcon("search", erp.deepSoft, 20.dp)
                Txt("Search orders and items", Type.body, erp.deepSoft, Modifier.padding(start = 12.dp), 1)
            }
            if (app.can("read", "Item")) IconBtn("scan-barcode", "Scan a code", erp.mint) { app.go(Screen.Tool("scan")) }
        }
        if (app.offline) Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            ErpIcon("cloud-off", erp.mint, 16.dp)
            Txt("Offline. Showing what is saved on this phone.", Type.small, Color.White)
        }
    }
}

@Composable
private fun RecentRow(app: App, r: JSONObject) {
    val dt = r.str("dt")
    val name = r.str("name")
    val title = r.str("title").ifBlank { name }
    val (icon, tone) = app.look(dt)
    Row(Modifier.fillMaxWidth().clickable { app.openDoc(dt, name) }.heightIn(min = 56.dp).padding(horizontal = gutter, vertical = 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        ErpIcon(icon, erp.tone(tone).fg, 21.dp)
        Column(Modifier.weight(1f)) {
            Txt(title, Type.body, lines = 1)
            Txt(listOf(dt, name).filter { it != title }.joinToString("  ·  "), Type.small, erp.faint, lines = 1)
        }
    }
}

@Composable
private fun ModuleGrid(app: App, modules: List<JSONObject>) {
    Column(Modifier.padding(horizontal = 8.dp).padding(top = 6.dp)) {
        val across = if (roomy) 3 else 4
        modules.chunked(across).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { m ->
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button) { app.go(Screen.Module(m.str("name"))) }.padding(vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        IconTile(moduleIcon(m.str("icon"), m.str("name")), erp.tone(moduleTone(m.str("name"))), 56.dp)
                        Txt(m.title(), Type.tile, erp.ink, Modifier.padding(top = 7.dp), if (' ' in m.title()) 2 else 1, TextAlign.Center, fit = ' ' !in m.title())
                    }
                }
                repeat(across - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

// Module --------------------------------------------------------------------------------------------

private class Block(val title: String, val items: List<Item>)

private fun blocks(items: List<Item>): List<Block> {
    val out = mutableListOf<Block>()
    var title = ""
    var rows = mutableListOf<Item>()
    for (i in items) {
        if (i.target != null) { rows.add(i); continue }
        if (rows.isNotEmpty()) out.add(Block(title, rows))
        title = i.label
        rows = mutableListOf()
    }
    if (rows.isNotEmpty()) out.add(Block(title, rows))
    return out
}

@Composable
fun ModuleScreen(app: App, entry: Entry, name: String) {
    val module = remember(app.boot) { app.boot?.rows("spaces")?.firstOrNull { it.str("name") == name } } ?: return
    val items = remember(module) { module.items() }
    val workspace = remember(items) { items.firstOrNull { it.kind == "Workspace" }?.target?.optJSONObject("Screen")?.str("Workspace").orEmpty() }
    // The numbers above already come from the module's own workspace.
    val blocks = remember(items) { blocks(items.filterNot { it.kind == "Workspace" && it.label == "Home" }) }
    val open = remember { mutableStateMapOf<String, Boolean>() }
    val tone = erp.tone(moduleTone(name)).fg
    val fresh = remember(items) { items.filter { it.kind == "List" && it.dt.isNotBlank() && app.can("create", it.dt) && !app.isSingle(it.dt) }.distinctBy { it.dt } }
    var making by remember { mutableStateOf(false) }
    Page(app, module.title(), actions = {
        if (workspace.isNotBlank()) IconBtn("external-link", "Open in browser", erp.soft) { app.desk(app.deskPath(workspace, "")) }
        if (app.writable && fresh.isNotEmpty()) NewMenu { making = true }
    }) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = pad) {
            if (workspace.isNotBlank()) item("figures") { Figures(app, entry, workspace) }
            blocks.forEachIndexed { i, b ->
                val main = b.title.isBlank() || blocks.size == 1
                item("block$i") {
                    // Reports and set-up lists are long and rarely the reason to come here, so they start closed.
                    val shown = main || open[b.title] ?: (b.items.size <= 4 && b.title !in listOf("Setup", "Settings"))
                    Column(Modifier.padding(top = if (i == 0) 0.dp else 10.dp)) {
                        if (!main) Row(
                            Modifier.fillMaxWidth().clickable(onClickLabel = if (shown) "Close" else "Open") { open[b.title] = !shown }.heightIn(min = 48.dp).padding(horizontal = gutter),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Txt(b.title, Type.smallStrong, erp.faint, Modifier.weight(1f).semantics { heading() })
                            if (!shown) Txt(b.items.size.toString(), Type.small, erp.faint, Modifier.padding(end = 8.dp))
                            ErpIcon(if (shown) "chevron-up" else "chevron-down", erp.faint, 18.dp)
                        }
                        if (shown) b.items.forEach {
                            Row(Modifier.fillMaxWidth().clickable { app.open(it.target) }.heightIn(min = 52.dp).padding(horizontal = gutter, vertical = 8.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                                ErpIcon(it.icon, if (main) tone else erp.faint, 21.dp)
                                Txt(it.label, Type.body, modifier = Modifier.weight(1f), lines = 2)
                                if (it.kind == "Web") ErpIcon("arrow-up-right", erp.faint, 18.dp, "Opens in browser")
                            }
                        }
                    }
                }
            }
            if (workspace.isNotBlank()) item("chart") { FirstChart(app, entry, workspace) }
            item("end") { Spacer(Modifier.height(24.dp)) }
        }
    }
    if (making) OptionSheet("New", fresh.map { Option(it.dt, it.icon) { app.create(it.dt) } }) { making = false }
}

/** The rest of a module, one tap from its title, as the desk's sidebar offers it. */
@Composable
fun ModuleSwitcher(app: App, dt: String, onClose: () -> Unit) {
    val module = remember(app.boot, dt) {
        val recent = app.stack.mapNotNull { (it.screen as? Screen.Module)?.name }.lastOrNull()
        val spaces = app.boot?.rows("spaces").orEmpty()
        spaces.firstOrNull { it.str("name") == recent && it.items().any { i -> i.dt == dt } } ?: spaces.firstOrNull { it.items().any { i -> i.dt == dt } }
    }
    val items = module?.items().orEmpty().filter { it.kind == "List" }
    OptionSheet(module?.title() ?: dt, items.map { i -> Option(i.label, i.icon, selected = i.dt == dt) { if (i.dt != dt) app.open(i.target) } }, onClose)
}

// Workspace -----------------------------------------------------------------------------------------

private fun workspaceLoad(app: App, entry: Entry, name: String) = entry.model("workspace/$name") {
    Load(entry.scope) { saved ->
        app.get("frappe.desk.desktop.get_desktop_page", obj("page" to obj("name" to name, "title" to name).toString()), saved).optJSONObject("message") ?: JSONObject()
    }
}

private fun JSONObject.widgets(kind: String) = optJSONObject(kind)?.rows("items").orEmpty()

/** The module's own numbers in one quiet line. */
@Composable
private fun Figures(app: App, entry: Entry, workspace: String) {
    val names = workspaceLoad(app, entry, workspace).data?.widgets("number_cards").orEmpty().map { it.str("number_card_name") }.filter { it.isNotBlank() }
    if (names.isEmpty()) return
    if (names.size == 2) return Row(Modifier.padding(top = 2.dp, bottom = 12.dp).padding(horizontal = gutter - 10.dp)) { names.forEach { NumberCard(app, entry, it, Modifier.weight(1f)) } }
    LazyRow(Modifier.padding(top = 2.dp, bottom = 12.dp), contentPadding = PaddingValues(horizontal = gutter - 10.dp)) {
        items(names) { NumberCard(app, entry, it, Modifier.widthIn(min = 120.dp, max = 190.dp)) }
    }
}

@Composable
private fun FirstChart(app: App, entry: Entry, workspace: String) {
    val name = workspaceLoad(app, entry, workspace).data?.widgets("charts").orEmpty().map { it.str("chart_name") }.firstOrNull { it.isNotBlank() } ?: return
    Box(Modifier.padding(horizontal = gutter).padding(top = 12.dp)) { ChartCard(app, entry, name) }
}

@Composable
fun WorkspaceScreen(app: App, entry: Entry, name: String) {
    val load = workspaceLoad(app, entry, name)
    Page(app, name, actions = { TextAction("Web", "external-link", "Open in browser") { app.desk(app.deskPath(name, "")) } }) { pad ->
        val page = load.data
        when {
            page != null -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = gutter), contentPadding = pad, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item("cards") { Cards(app, entry, page.widgets("number_cards").map { it.str("number_card_name") }.filter { it.isNotBlank() }) }
                items(page.widgets("charts").map { it.str("chart_name") }.filter { it.isNotBlank() }) { ChartCard(app, entry, it) }
                val shortcuts = page.widgets("shortcuts")
                if (shortcuts.isNotEmpty()) item("shortcuts") { LinkCard(app, "Shortcuts", shortcuts) }
                items(page.widgets("cards")) { LinkCard(app, it.str("label"), it.rows("links")) }
                item("end") { Spacer(Modifier.height(16.dp)) }
            }
            load.error != null -> Box(Modifier.padding(pad)) { Failure(load.error) { load.reload() } }
            else -> Skeleton(6, Modifier.padding(pad).padding(gutter))
        }
    }
}

@Composable
private fun LinkCard(app: App, title: String, links: List<JSONObject>) {
    val usable = links.filter { it.str("link_to").ifBlank { it.str("url") }.isNotBlank() }
    if (usable.isEmpty()) return
    Column {
        Heading(title.ifBlank { "Links" })
        Rows {
            usable.forEach { l ->
                val to = l.str("link_to").ifBlank { l.str("url") }
                val kind = l.str("link_type").takeIf { it in listOf("DocType", "Report", "Dashboard", "Page") } ?: l.str("type")
                NavRow(l.str("label").ifBlank { to }, icon = entryIcon(l.str("icon"), kind)) {
                    when (kind) {
                        "DocType" -> app.openList(to, runCatching { JSONArray(l.str("stats_filter")) }.getOrDefault(JSONArray()))
                        "Report" -> app.go(Screen.Report(to))
                        "Dashboard" -> app.go(Screen.Dashboard(to))
                        "Workspace" -> app.go(Screen.Workspace(to))
                        "URL" -> app.desk(to)
                        else -> app.desk("/desk/" + enc(to))
                    }
                }
            }
        }
    }
}
