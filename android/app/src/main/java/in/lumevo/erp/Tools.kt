package `in`.lumevo.erp

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

private const val JOB = "erpnext.manufacturing.doctype.job_card.job_card."
private const val ORDER = "erpnext.manufacturing.doctype.work_order.work_order."

@Composable
fun ToolScreen(app: App, entry: Entry, name: String) {
    when (name) {
        "jobs" -> Board(app, entry, "Job cards", "Job Card", listOf("Running" to "Work In Progress", "Open" to "Open", "Ready" to "Material Transferred"),
            listOf("*"), // v15 has no is_paused, and refuses a list that names it.
            { it.str("operation").ifBlank { it.str("name") } }, { listOf(it.str("item_name").ifBlank { it.str("production_item") }, it.str("workstation"), it.str("name")) }, "total_completed_qty", "for_quantity")
        "orders" -> Board(app, entry, "Production", "Work Order", listOf("In process" to "In Process", "Not started" to "Not Started", "Reserved" to "Stock Reserved"),
            listOf("name", "production_item", "item_name", "qty", "produced_qty", "material_transferred_for_manufacturing", "status", "modified", "expected_delivery_date", "stock_uom"),
            { it.str("item_name").ifBlank { it.str("production_item") } }, { listOf(it.str("name"), if (it.num("produced_qty") == 0.0 && it.num("material_transferred_for_manufacturing") > 0) "materials ready" else "") }, "produced_qty", "qty")
        "scan" -> ScanScreen(app, entry)
        "stock" -> StockScreen(app, entry)
        "approvals" -> ApprovalsScreen(app, entry)
        "people" -> PeopleScreen(app, entry)
        "leads" -> LeadsScreen(app, entry)
    }
}

/** Work in progress as cards with a progress bar, grouped by the state people ask about first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Board(app: App, entry: Entry, title: String, dt: String, states: List<Pair<String, String>>, fields: List<String>, name: (JSONObject) -> String, detail: (JSONObject) -> List<String>, done: String, target: String) {
    var state by rememberSaveable { mutableStateOf(states[0].second) }
    val load = entry.model("board/$state") { Load(entry.scope) { saved -> app.rows(dt, fields, where("status" to state).put(JSONArray().put("docstatus").put("<").put(2)), "modified desc", 60, saved) } }
    Page(app, title, actions = { TextAction("See all", "list", "All ${plural(dt).lowercase()}") { app.openList(dt) } }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            TextTabs(states.map { it.first }, states.first { it.second == state }.first) { picked -> state = states.first { it.first == picked }.second }
            PullToRefreshBox(load.busy && load.data != null, { load.reload() }, Modifier.weight(1f)) {
                val rows = load.data
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    when {
                        rows == null && load.error != null -> item { Failure(load.error) { load.reload() } }
                        rows == null -> item { Skeleton(5) }
                        rows.isEmpty() -> item { Empty("circle-check", "Nothing here", "No ${dt.lowercase()} is ${states.first { it.second == state }.first.lowercase()}.", "See all") { app.openList(dt) } }
                        else -> items(rows, key = { it.str("name") }) { r ->
                            if (r !== rows[0]) Divider()
                            Column(Modifier.fillMaxWidth().clickable { app.openDoc(dt, r.str("name")) }.padding(gutter, 14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Txt(name(r), Type.strong, modifier = Modifier.weight(1f), lines = 1)
                                    if (r.flag("is_paused")) Pill("Paused", "orange") else {
                                        val (due, urgent) = app.due(r.str("expected_delivery_date"))
                                        if (due.isBlank()) Txt(app.agoWords(r.str("modified")), Type.tiny, erp.faint) else Txt(if (due.endsWith("late")) due else "Due " + due.replaceFirstChar { it.lowercase() }, Type.smallStrong, if (urgent) erp.tone("orange").fg else erp.faint, lines = 1)
                                    }
                                }
                                Txt(detail(r).filter { it.isNotBlank() }.distinct().joinToString("  ·  "), Type.small, erp.faint, Modifier.padding(top = 2.dp), 1)
                                Progress(r.num(done), r.num(target), Modifier.padding(top = 8.dp), r.str("stock_uom"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun Progress(done: Double, target: Double, modifier: Modifier = Modifier, unit: String = "", deep: Boolean = false) {
    val part = if (target > 0) (done / target).toFloat().coerceIn(0f, 1f) else 0f
    Row(modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(8.dp).background(if (deep) erp.deepField else erp.track, CircleShape)) { if (part > 0) Box(Modifier.fillMaxWidth(part.coerceAtLeast(0.03f)).fillMaxHeight().background(if (deep) erp.mint else erp.accent, CircleShape)) }
        Txt("${neat(done)} of ${neat(target)} $unit".trim(), Type.smallStrong, if (deep) androidx.compose.ui.graphics.Color.White else erp.ink)
    }
}

fun neat(n: Double): String = if (n % 1.0 == 0.0) n.toLong().toString() else "%.3f".format(java.util.Locale.ROOT, n).trimEnd('0').trimEnd('.')

// On documents --------------------------------------------------------------------------------------

/** What people do most with this kind of document, above its fields. */
@Composable
fun FlowPanel(app: App, m: FormModel, modifier: Modifier) {
    m.version
    when (m.dt) {
        "Work Order" -> if (m.stage == 1) WorkOrderPanel(app, m, modifier)
        "Job Card" -> if (m.stage < 2) JobPanel(app, m, modifier)
        "Item" -> Row(modifier.padding(bottom = 8.dp), Arrangement.spacedBy(10.dp)) { Btn("Stock balance", Modifier.weight(1f), Look.Plain, "package-search") { app.go(Screen.Tool("stock")); app.stockItem = m.name } }
        "BOM" -> Row(modifier.padding(bottom = 8.dp)) { Btn("Exploded materials", Modifier.weight(1f), Look.Plain, "list-tree") { app.go(Screen.Report("BOM Explorer", obj("bom" to m.name).toString())) } }
        "Lead", "Opportunity", "CRM Lead", "CRM Deal", "Contact", "Customer", "Supplier" -> ContactPanel(app, m.doc, modifier)
        in inspections -> InspectPanel(app, m, modifier)
    }
}

@Composable
private fun WorkOrderPanel(app: App, m: FormModel, modifier: Modifier) {
    val d = m.doc
    val target = d.num("qty")
    val made = d.num("produced_qty")
    val moved = d.num("material_transferred_for_manufacturing")
    val unit = d.str("stock_uom")
    Panel(modifier.padding(bottom = 10.dp)) {
        Txt("Made", Type.small, erp.soft)
        Progress(made, target, Modifier.padding(top = 6.dp), unit)
        if (!d.flag("skip_transfer")) { Txt("Materials moved", Type.small, erp.soft, Modifier.padding(top = 12.dp)); Progress(moved, target, Modifier.padding(top = 6.dp), unit) }
    }
}

/** What is still to move and to make on a work order. */
private class OrderSteps(m: FormModel) {
    val made = m.doc.num("produced_qty")
    val moved = m.doc.num("material_transferred_for_manufacturing")
    val skip = m.doc.flag("skip_transfer")
    val toMove = if (skip || m.doc.str("transfer_material_against") == "Job Card") 0.0 else m.doc.num("qty") - moved
    val toMake = m.doc.num("qty") - made - m.doc.num("process_loss_qty")
}

private class JobSteps(m: FormModel) {
    val logs = m.doc.rows("time_logs")
    val open = logs.filter { it.str("from_time").isNotBlank() && it.str("to_time").isBlank() }
    val target = m.doc.num("for_quantity")
    val finished = m.doc.num("total_completed_qty")
    val left = target - finished - m.doc.num("process_loss_qty")
    val paused = m.doc.flag("is_paused")
}

/** Whether the bar below this document is about the work itself rather than the document. */
fun flowActs(app: App, m: FormModel): Boolean = app.writable && !m.editing && when (m.dt) {
    "Work Order" -> m.stage == 1 && m.doc.str("status") !in setOf("Closed", "Stopped", "Completed", "Cancelled") && app.can("create", "Stock Entry") && !m.doc.flag("track_semi_finished_goods") && OrderSteps(m).let { it.toMove > 0 || it.toMake > 0 }
    "Job Card" -> m.stage == 0 && app.can("write", "Job Card") && JobSteps(m).let { it.open.isNotEmpty() || it.paused || it.left > 0 || it.target == 0.0 }
    else -> false
}

@Composable
fun RowScope.FlowActions(app: App, m: FormModel) {
    m.version
    if (m.dt == "Job Card") JobActions(app, m) else OrderActions(app, m)
}

@Composable
private fun RowScope.OrderActions(app: App, m: FormModel) {
    val d = m.doc
    val s = OrderSteps(m)
    val unit = d.str("stock_uom")
    val ready = s.skip || s.moved > s.made
    var step by remember { mutableStateOf<Pair<String, Double>?>(null) }
    val side = Modifier.weight(1f)
    if (s.toMove > 0) Btn("Move materials", side, if (ready) Look.Plain else Look.Main, busy = m.busy) { step = "Material Transfer for Manufacture" to s.toMove }
    if (s.toMake > 0 && (s.skip || s.moved > 0 || s.toMove <= 0)) Btn("Record production", side, if (ready || s.toMove <= 0) Look.Main else Look.Plain, busy = m.busy) {
        step = "Manufacture" to if (s.skip || s.moved == 0.0) s.toMake else minOf(s.toMake, s.moved - s.made).coerceAtLeast(0.0)
    }
    step?.let { (purpose, qty) ->
        AmountSheet(if (purpose == "Manufacture") "Record production" else "Move materials", (if (purpose == "Manufacture") "Good pieces made: " else "Enough materials for this many: ") + "${d.str("item_name").ifBlank { d.str("production_item") }}", qty, unit, "Prepare stock entry", { step = null }) { n ->
            m.stockFor(purpose, n)
        }
    }
}

@Composable
fun AmountSheet(title: String, question: String, start: Double, unit: String, action: String, onClose: () -> Unit, made: Double = 0.0, left: Double? = null, done: (Double) -> Unit) {
    var text by remember { mutableStateOf(if (start > 0) neat(start) else "") }
    val n = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    Sheet(title, onClose, footer = { Row(Modifier.padding(gutter, 10.dp)) { Btn(action, Modifier.fillMaxWidth(), enabled = n != null) { onClose(); n?.let(done) } } }) {
        Txt(question, Type.body, erp.soft, Modifier.padding(bottom = 12.dp))
        if (left != null) Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Txt(if (n == null) "Done so far" else "After saving", Type.small, erp.faint)
                Txt("${neat(made + (n ?: 0.0))} of ${neat(made + left)} $unit".trim(), Type.strong)
            }
            if (left > 0) Choice("Use remaining ${neat(left)}", n == left) { text = neat(left) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StepBtn("minus", "One less", n != null) { text = neat(((n ?: 0.0) - 1).coerceAtLeast(0.0)) }
            Field("", text, Modifier.weight(1f), "0", KeyboardType.Decimal, trailing = { Txt(unit, Type.body, erp.faint, Modifier.padding(end = 12.dp)) }) { text = it }
            StepBtn("plus", "One more") { text = neat((n ?: 0.0) + 1) }
        }
    }
}

@Composable
private fun JobPanel(app: App, m: FormModel, modifier: Modifier) {
    val s = JobSteps(m)
    val open = s.open
    val step = subStep(m, s)
    var clock by remember { mutableLongStateOf(0L) }
    val before = s.logs.sumOf { it.num("time_in_mins") }
    LaunchedEffect(m.version) { while (true) { clock = open.maxOfOrNull { app.since(it.str("from_time")) } ?: 0; if (open.isEmpty()) break; delay(1000) } }

    LaunchedEffect(m.version) { try { app.learn(s.logs.map { it.str("employee") }) } catch (_: ErpError) { /* The number stays. */ } }
    // It has to be readable from the machine, so it looks like nothing else on the page.
    val white = androidx.compose.ui.graphics.Color.White
    Column(modifier.padding(bottom = 10.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(erp.deep).padding(18.dp, 16.dp)) {
        val what = m.doc.str("item_name").ifBlank { m.doc.str("production_item") }
        if (what.isNotBlank()) Txt(what, Type.body, erp.deepSoft, Modifier.padding(bottom = 10.dp), 2)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Live(if (open.isNotEmpty()) "Running" else if (s.paused) "Paused" else if (s.left <= 0 && s.target > 0) "Quantity done" else "Not running", open.isNotEmpty())
                val shown = if (open.isNotEmpty()) clock else (before * 60).toLong()
                Txt("%02d:%02d:%02d".format(shown / 3600, shown % 3600 / 60, shown % 60), Type.clock, white)
            }
        }
        if (step.isNotBlank()) Txt(step, Type.small, erp.deepSoft)
        val names = open.map { it.str("employee") }.filter { it.isNotBlank() }
        val earlier = if (open.isNotEmpty() && before > 0) (if (before >= 60) "${(before / 60).toInt()}h " else "") + "${(before % 60).toInt()}m logged before" else ""
        val line = listOf(names.joinToString { app.called(it) }, earlier).filter { it.isNotBlank() }.joinToString("  ·  ")
        if (line.isNotBlank()) Txt(line, Type.small, erp.deepSoft)
        Progress(s.finished, s.target, Modifier.padding(top = 10.dp), app.unitOf(m.doc.str("production_item")), true)
    }
}

/** Job cards leave out the unit, so it comes from the item. */
@Composable
private fun App.unitOf(item: String): String {
    LaunchedEffect(item) {
        if (item.isNotBlank() && item !in units) try {
            units[item] = get("frappe.client.get_value", obj("doctype" to "Item", "filters" to obj("name" to item).toString(), "fieldname" to "stock_uom")).optJSONObject("message")?.str("stock_uom").orEmpty()
        } catch (_: ErpError) { /* The number stands alone. */ }
    }
    return units[item].orEmpty()
}

private fun App.called(id: String) = people[id]?.ifBlank { null } ?: id

/** The part of the operation that is being worked on, where a job has parts. */
private fun subStep(m: FormModel, s: JobSteps) = s.open.firstOrNull()?.str("operation").orEmpty()
    .ifBlank { m.doc.rows("sub_operations").firstOrNull { it.num("completed_qty") + it.num("process_loss_qty") < s.target }?.str("sub_operation").orEmpty() }

/** Start, pause or finish a run of a job card. */
fun FormModel.timeLog(args: JSONObject, said: String) = app.run(scope) {
    // The server closes every running log at once. Someone else's change must be seen first.
    val now = app.get("frappe.client.get_value", obj("doctype" to "Job Card", "filters" to obj("name" to name).toString(), "fieldname" to "modified")).optJSONObject("message")?.str("modified")
    if (now != doc.str("modified")) { load(); throw ErpError("conflict", "Someone else just changed this job. Look again before you continue.") }
    args.put("job_card_id", name).put(if (args.has("employees")) "start_time" else "complete_time", app.now)
    subStep(this, JobSteps(this)).let { if (it.isNotBlank()) args.put("sub_operation", it) }
    // v15 keeps the state of the timer in the status, as its desk sends it. v16 does not read it.
    args.put("status", if (args.has("employees")) (if (doc.str("status") == "On Hold") "Resume Job" else "Work In Progress") else if (args.num("completed_qty") == 0.0) "On Hold" else "Complete")
    // v16 calls it kwargs, v15 args.
    serverMethod(said, JOB + "make_time_log", obj("kwargs" to args.toString(), "args" to args.toString()))
}

fun FormModel.resumeJob() = serverMethod("Running again", "run_doc_method", obj("dt" to "Job Card", "dn" to name, "method" to "resume_job", "args" to "{}"))

/** The stock entry that moves materials to, or brings products from, a work order. */
fun FormModel.stockFor(purpose: String, qty: Double) = app.run(scope) {
    val draft = app.post(ORDER + "make_stock_entry", obj("work_order_id" to name, "purpose" to purpose, "qty" to qty)).optJSONObject("message")
    if (draft == null || draft.str("work_order") != name) throw ErpError("server", "The server did not return a stock entry.")
    app.create("Stock Entry", draft)
}

@Composable
private fun RowScope.JobActions(app: App, m: FormModel) {
    val d = m.doc
    val s = JobSteps(m)
    var sheet by remember { mutableStateOf("") }
    var people by remember(m.name) { mutableStateOf(d.rows("employee").map { it.str("employee") }.filter { it.isNotBlank() }) }
    LaunchedEffect(people) { try { app.learn(people) } catch (_: ErpError) { /* The number stays. */ } }

    fun log(args: JSONObject, said: String) = m.timeLog(args, said)
    val side = Modifier.weight(1f)
    when {
        s.open.isNotEmpty() -> {
            Btn("Pause", side, Look.Plain, "pause", busy = m.busy) { log(obj("completed_qty" to 0), "Paused. Time saved.") }
            Btn("Record output", Modifier.weight(1.4f), busy = m.busy) { sheet = "qty" }
        }
        s.paused -> Btn("Resume", side, icon = "play", busy = m.busy) { m.resumeJob() }
        else -> Btn(if (s.logs.isEmpty()) "Start" else "Start again", side, icon = "play", busy = m.busy) { sheet = "start" }
    }
    if (sheet == "qty") AmountSheet("Record output", "How many good pieces since this run started?", 0.0, app.unitOf(d.str("production_item")), "Save and stop timer", { sheet = "" }, s.finished, s.left.takeIf { s.target > 0 }) { log(obj("completed_qty" to it), "Output saved") }
    if (sheet == "start") Sheet("Who is working on this?", { sheet = "" }, footer = {
        Row(Modifier.padding(gutter, 10.dp)) { Btn("Start", Modifier.fillMaxWidth(), icon = "play") { sheet = ""; log(obj("employees" to JSONArray(people.map { obj("employee" to it) })), "Started") } }
    }) {
        Rows {
            if (people.isEmpty()) Txt("No one chosen. The time will be logged without a name.", Type.small, erp.faint, Modifier.padding(gutter, 14.dp))
            people.forEachIndexed { i, p -> if (i > 0) Divider(); Row(Modifier.padding(start = gutter), verticalAlignment = Alignment.CenterVertically) { Txt(app.called(p), Type.body, modifier = Modifier.weight(1f)); IconBtn("x", "Remove ${app.called(p)}", erp.faint) { people = people - p } } }
        }
        Btn("Add person", Modifier.fillMaxWidth(), Look.Quiet, "user-plus") { sheet = "person" }
    }
    if (sheet == "person") LinkSheet(app, "Employee", "Add person", onClose = { sheet = "start" }) { v, name -> app.people[v] = name; people = (people + v).distinct() }
}

private val inspections = mapOf("Purchase Receipt" to "Incoming", "Purchase Invoice" to "Incoming", "Subcontracting Receipt" to "Incoming", "Delivery Note" to "Outgoing", "Sales Invoice" to "Outgoing", "Stock Entry" to "In Process")

@Composable
private fun InspectPanel(app: App, m: FormModel, modifier: Modifier) {
    val type = inspections[m.dt] ?: return
    val moves = m.dt !in setOf("Sales Invoice", "Purchase Invoice") || m.doc.flag("update_stock")
    val all = m.doc.rows("items").filter { (m.dt != "Stock Entry" || it.flag("is_finished_item")) && it.str("quality_inspection").isBlank() }
    if (m.fresh || m.stage == 2 || !moves || all.isEmpty() || !app.writable || !app.can("create", "Quality Inspection")) return
    // ERPNext refuses an inspection of an item that is not marked for it.
    var wanted by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(m.version) {
        val asked = JSONArray(all.map { obj("item_code" to it.str("item_code")) })
        wanted = try { app.get("erpnext.controllers.stock_controller.check_item_quality_inspection", obj("doctype" to m.dt, "docstatus" to m.stage, "items" to asked.toString())).rows("message").map { it.str("item_code") }.toSet() }
            catch (e: ErpError) { if (e.kind == "offline") emptySet() else all.map { it.str("item_code") }.toSet() }
    }
    val lines = all.filter { it.str("item_code") in wanted }
    if (lines.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Row(modifier.padding(bottom = 8.dp)) { Btn("Inspect quality", Modifier.weight(1f), Look.Plain, "badge-check") { open = true } }
    if (open) OptionSheet("Inspect which item?", lines.map { l ->
        Option(l.str("item_name").ifBlank { l.str("item_code") }, "package", listOf(l.str("item_code"), l.str("batch_no")).filter { it.isNotBlank() }.joinToString("  ·  ")) {
            val start = obj("reference_type" to m.dt, "reference_name" to m.name, "item_code" to l.str("item_code"), "company" to m.doc.str("company"), "inspected_by" to app.user,
                "report_date" to app.today, "inspection_type" to type, "child_row_reference" to l.str("name"))
            for (k in listOf("batch_no", "item_name", "quality_inspection_template", "bom_no")) if (l.str(k).isNotBlank()) start.put(k, l.str(k))
            app.create("Quality Inspection", start)
        }
    }) { open = false }
}

private fun JSONObject.first(vararg keys: String) = keys.map { str(it) }.firstOrNull { it.isNotBlank() }.orEmpty()

@Composable
fun ContactPanel(app: App, d: JSONObject, modifier: Modifier) {
    if (d.str("status") == "Do Not Contact") return Banner("ban", "This person asked not to be contacted.", "red")
    val phone = d.first("mobile_no", "contact_mobile", "phone")
    val chat = d.first("whatsapp_no", "whatsapp", "mobile_no", "contact_mobile").filter { it.isDigit() }
    val mail = d.first("email_id", "contact_email", "email").takeIf { '\n' !in it }.orEmpty()
    if (phone.isBlank() && mail.isBlank()) return
    Row(modifier.padding(bottom = 8.dp), Arrangement.spacedBy(8.dp)) {
        if (phone.isNotBlank()) Btn("Call", Modifier.weight(1f), Look.Plain, "phone") { app.external("tel:" + phone.filter { it.isDigit() || it == '+' }) }
        if (chat.length > 7) Btn("Chat", Modifier.weight(1f), Look.Plain, "message-circle") { app.external("https://wa.me/" + if (chat.length == 10 && app.defaults.str("country") == "India") "91$chat" else chat) }
        if (mail.isNotBlank()) Btn("Email", Modifier.weight(1f), Look.Plain, "mail") { app.external("mailto:" + android.net.Uri.encode(mail, "@")) }
    }
}

// Scan and stock ------------------------------------------------------------------------------------

/** What a scanned code stands for: a barcode, serial, batch, warehouse, or a bare item code. */
suspend fun App.lookUp(raw: String): JSONObject? {
    val code = raw.trim()
    if (code.isBlank()) return null
    val hit = get("erpnext.stock.utils.scan_barcode", obj("search_value" to code)).optJSONObject("message") ?: JSONObject()
    if (hit.str("item_code").isNotBlank() || hit.str("warehouse").isNotBlank()) return hit
    val item = get("frappe.client.get_value", obj("doctype" to "Item", "fieldname" to JSONArray(listOf("item_code", "item_name", "stock_uom")).toString(), "filters" to obj("item_code" to code).toString())).optJSONObject("message")
    if (item == null || item.str("item_code").isBlank()) { say("Nothing in your ERP has the code $code."); return null }
    return item
}

/** Starting values of a table row for a scanned item. The server fills in the rest when it saves. */
fun App.scannedRow(dt: String, hit: JSONObject): JSONObject {
    val row = obj("item_code" to hit.str("item_code"), "qty" to 1)
    if (hit.str("uom").isNotBlank()) row.put("uom", hit.str("uom"))
    if (dt == "Material Request") return row
    for (k in listOf("barcode", "batch_no", "serial_no")) if (hit.str(k).isNotBlank()) row.put(k, hit.str(k))
    if (hit.str("batch_no").isNotBlank() || hit.str("serial_no").isNotBlank()) row.put("use_serial_batch_fields", 1)
    return row
}

@Composable
private fun ScanScreen(app: App, entry: Entry) {
    val hits = entry.model("hits") { mutableStateListOf<JSONObject>() }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun find(raw: String) { busy = true; app.run(entry.scope, { busy = false }) { app.lookUp(raw)?.let { h -> hits.removeAll { it.toString() == h.toString() }; hits.add(0, h); code = "" } } }
    fun scan() = app.media.scan(::find)
    LaunchedEffect(Unit) { if (hits.isEmpty() && entry.model("asked") { mutableStateOf(false) }.let { a -> (!a.value).also { a.value = true } }) scan() }
    val hit = hits.firstOrNull()
    Page(app, "Scan", bottom = { ActionBar { Btn(if (hit == null) "Scan a code" else "Scan another", Modifier.fillMaxWidth(), icon = "scan-barcode", busy = busy) { scan() } } }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = gutter), Arrangement.spacedBy(14.dp)) {
            Field("", code, hint = "Or type a code", trailing = { IconBtn("arrow-right", "Look up", enabled = code.isNotBlank()) { find(code) } }, ime = androidx.compose.ui.text.input.ImeAction.Search, onIme = { find(code) }) { code = it }
            if (hit == null) Empty("scan-barcode", "Point at a barcode or QR code", "Items, batches, serial numbers and warehouses are recognised.")
            else {
                val item = hit.str("item_code")
                if (item.isBlank()) Rows { NavRow(hit.str("warehouse"), "Warehouse", "warehouse", erp.tone("blue")) { app.openDoc("Warehouse", hit.str("warehouse")) } }
                else {
                    Rows {
                        NavRow(hit.str("item_name").ifBlank { item }, item, "package", erp.tone("yellow")) { app.openDoc("Item", item) }
                        for ((k, dt) in listOf("batch_no" to "Batch", "serial_no" to "Serial No")) if (hit.str(k).isNotBlank()) { Divider(64.dp); NavRow(hit.str(k), dt, "hash", erp.tone("gray")) { app.openDoc(dt, hit.str(k)) } }
                    }
                    Balances(app, entry, item, "")
                    val kinds = listOf("Stock Entry", "Material Request", "Purchase Receipt", "Delivery Note").filter { app.writable && app.can("create", it) }
                    if (kinds.isNotEmpty()) Column {
                        Heading("Start a document with it")
                        Rows { kinds.forEachIndexed { i, dt -> if (i > 0) Divider(48.dp); NavRow(dt, icon = "file-plus") { app.create(dt, obj("items" to JSONArray().put(app.scannedRow(dt, hit)))) } } }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun Balances(app: App, entry: Entry, item: String, title: String) {
    val load = entry.model("bins/$item") {
        Load(entry.scope) { saved -> app.rows("Bin", listOf("name", "warehouse", "actual_qty", "reserved_qty", "ordered_qty", "projected_qty", "stock_uom"), where("item_code" to item), "actual_qty desc", 100, saved) }
    }
    val rows = load.data
    Column {
        if (title.isBlank()) Heading("Stock")
        when {
            rows == null && load.error != null -> Failure(load.error) { load.reload() }
            rows == null -> Skeleton(3)
            else -> {
                val held = rows.filter { it.num("actual_qty") != 0.0 || it.num("projected_qty") != 0.0 }
                Rows {
                    val unit = rows.firstOrNull()?.str("stock_uom").orEmpty()
                    if (title.isNotBlank()) { NavRow(title, item, "package", erp.tone("yellow")) { app.openDoc("Item", item) } }
                    Panel(Modifier.padding(gutter, 10.dp)) { Txt(neat(rows.sumOf { it.num("actual_qty") }) + " " + unit, Type.figure); Txt("On hand in all warehouses", Type.small, erp.soft) }
                    held.forEachIndexed { i, b ->
                        if (i > 0) Divider()
                        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(gutter, 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Txt(b.str("warehouse"), Type.body, lines = 1)
                                val more = listOf("reserved" to b.num("reserved_qty"), "on order" to b.num("ordered_qty")).filter { it.second != 0.0 }.joinToString("  ·  ") { (neat(it.second) + " " + unit).trim() + " " + it.first }
                                if (more.isNotBlank()) Txt(more, Type.small, erp.faint, lines = 1)
                            }
                            Txt((neat(b.num("actual_qty")) + " " + unit).trim(), Type.strong, if (b.num("actual_qty") < 0) erp.danger else erp.ink, align = TextAlign.End)
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Rows {
                    NavRow("Movements", icon = "history") { app.go(Screen.Report("Stock Ledger", obj("item_code" to JSONArray().put(item)).toString())) }
                }
            }
        }
    }
}

@Composable
private fun StockScreen(app: App, entry: Entry) {
    var item by rememberSaveable { mutableStateOf(app.stockItem.also { app.stockItem = "" }) }
    var title by rememberSaveable { mutableStateOf("") }
    var pick by remember { mutableStateOf(false) }
    // Search results and links from other screens often carry only the code.
    LaunchedEffect(item) {
        if (item.isNotBlank() && title.isBlank() || title == item) try {
            val asked = item
            val name = app.settled("frappe.client.get_value", obj("doctype" to "Item", "filters" to obj("name" to asked).toString(), "fieldname" to "item_name")).optJSONObject("message")?.str("item_name").orEmpty()
            if (asked == item && name.isNotBlank()) title = name
        } catch (_: ErpError) { /* The code is enough. */ }
    }
    Page(app, "Stock check") { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = gutter), Arrangement.spacedBy(16.dp)) {
            run {
                Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(15.dp)).background(erp.field).clickable(onClickLabel = "Choose an item", role = Role.Button) { pick = true }.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    ErpIcon("search", erp.faint, 20.dp)
                    val shown = title.ifBlank { item }
                    Txt(shown.ifBlank { "Which item?" }, Type.body, if (shown.isBlank()) erp.faint else erp.ink, Modifier.weight(1f).padding(horizontal = 10.dp), 1)
                    if (item.isNotBlank()) IconBtn("x", "Clear", erp.faint) { item = ""; title = "" }
                    IconBtn("scan-barcode", "Scan an item", erp.accent) { app.media.scan { raw -> app.run(entry.scope) { app.lookUp(raw)?.let { if (it.str("item_code").isBlank()) app.say("That is a warehouse. Scan an item.") else { item = it.str("item_code"); title = it.str("item_name") } } } } }
                }
            }
            if (item.isBlank()) Empty("package-search", "Look up what is in stock", "Choose or scan an item to see each warehouse.")
            else Balances(app, entry, item, title)
        }
    }
    if (pick) LinkSheet(app, "Item", "Choose an item", onClose = { pick = false }) { v, n -> item = v; title = n }
}

// Approvals, people, leads --------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ApprovalsScreen(app: App, entry: Entry) {
    class Waiting(val dt: String, val name: String, val title: String, val detail: String, val figure: String)
    val load = entry.model("waiting") {
        Load(entry.scope) { saved ->
            val out = mutableListOf<Waiting>()
            if (app.can("read", "Workflow Action")) app.rows("Workflow Action", listOf("name", "reference_doctype", "reference_name", "workflow_state", "modified"), where("status" to "Open"), saved = saved, limit = 40)
                .forEach { out += Waiting(it.str("reference_doctype"), it.str("reference_name"), it.str("reference_name"), it.str("workflow_state") + "  ·  " + app.ago(it.str("modified")), "") }
            for ((dt, party) in listOf("Purchase Order" to "supplier_name", "Sales Order" to "customer_name")) if (app.can("read", dt)) {
                val meta = app.meta(dt, saved).getJSONObject("meta")
                val docs = app.rows(dt, listOf("name", party, "grand_total", "currency", "transaction_date", "modified"), where("docstatus" to 0), saved = saved, limit = 40)
                val text = app.rustRows(obj("meta" to meta, "docs" to JSONArray(docs), "boot" to app.lite))
                docs.forEachIndexed { i, d -> if (out.none { it.name == d.str("name") }) out += Waiting(dt, d.str("name"), d.str(party).ifBlank { d.str("name") }, d.str("name") + "  ·  " + app.ago(d.str("modified")), text.getOrNull(i)?.str("grand_total").orEmpty()) }
            }
            out.toList()
        }
    }
    Page(app, "Approvals") { pad ->
        val list = load.data
        PullToRefreshBox(load.busy && list != null, { load.reload() }, Modifier.fillMaxSize().padding(pad)) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(gutter, 4.dp, gutter, 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    list == null && load.error != null -> item { Failure(load.error) { load.reload() } }
                    list == null -> item { Skeleton(5) }
                    list.isEmpty() -> item { Empty("circle-check", "Nothing waiting for you", "Draft orders and workflow requests show here.") }
                    else -> list.groupBy { it.dt }.forEach { (dt, rows) -> item(dt) {
                        Heading("$dt  ${rows.size}")
                        Rows { rows.forEachIndexed { i, r -> if (i > 0) Divider(); Box(Modifier.clickable { app.openDoc(r.dt, r.name) }) { RecordRow(ListRow(r.name, r.title, r.detail, r.figure, "", "", "")) } } }
                    } }
                }
            }
        }
    }
}

@Composable
private fun PeopleScreen(app: App, entry: Entry) {
    val me = entry.model("employee") {
        Load(entry.scope) { saved ->
            app.get("frappe.client.get_value", obj("doctype" to "Employee", "filters" to obj("user_id" to app.user, "status" to "Active").toString(), "fieldname" to JSONArray(listOf("name", "employee_name", "company")).toString()), saved).optJSONObject("message") ?: JSONObject()
        }
    }
    val id = me.data?.str("name").orEmpty()
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val last = if (id.isBlank()) null else entry.model("last$refresh") { Load(entry.scope) { s -> app.rows("Employee Checkin", listOf("log_type", "time"), where("employee" to id), "time desc", 5, s) } }.data
    val inside = last?.firstOrNull()?.str("log_type") == "IN"
    fun check(type: String) = app.media.locate { lat, lon ->
        busy = true
        app.run(entry.scope, { busy = false; refresh++ }) {
            val doc = obj("doctype" to "Employee Checkin", "__islocal" to 1, "docstatus" to 0, "name" to "new-employee-checkin-" + java.util.UUID.randomUUID(), "employee" to id, "time" to app.now, "log_type" to type, "latitude" to lat, "longitude" to lon)
            if (app.save(doc) != null) app.say(if (type == "IN") "Checked in" else "Checked out")
        }
    }
    Page(app, "Attendance") { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = gutter), Arrangement.spacedBy(16.dp)) {
            if (me.data == null && me.busy) return@Column Skeleton(4)
            if (id.isBlank()) return@Column Empty("fingerprint-pattern", "No employee record", "Ask HR to link your user to an active employee.")
            if (app.can("read", "Employee Checkin")) Panel {
                Txt(me.data?.str("employee_name").orEmpty(), Type.small, erp.soft)
                Txt(if (last.isNullOrEmpty()) "Not checked in yet" else if (inside) "You are checked in" else "You are checked out", Type.title)
                last?.firstOrNull()?.let { Txt((if (inside) "Since " else "At ") + it.str("time").drop(11).take(5) + ", " + app.agoWords(it.str("time")), Type.small, erp.faint) }
                if (app.writable && app.can("create", "Employee Checkin")) {
                    Btn(if (inside) "Check out" else "Check in", Modifier.fillMaxWidth().padding(top = 14.dp), icon = if (inside) "log-out" else "log-in", busy = busy) { check(if (inside) "OUT" else "IN") }
                    Txt("Your location is saved with it.", Type.small, erp.soft, Modifier.padding(top = 6.dp))
                }
            }
            Rows {
                val rows = listOf(Triple("Leave Application", "Leave", "tree-palm"), Triple("Expense Claim", "Expenses", "receipt"), Triple("Employee Checkin", "Check-in history", "history")).filter { app.can("read", it.first) }
                rows.forEachIndexed { i, (dt, label, icon) ->
                    if (i > 0) Divider(48.dp)
                    NavRow(label, icon = icon, trailing = {
                        if (app.writable && dt != "Employee Checkin" && app.can("create", dt)) IconBtn("plus", "New $dt", erp.soft) {
                            val start = obj("employee" to id, "company" to me.data?.str("company"))
                            if (dt == "Leave Application") start.put("from_date", app.today).put("to_date", app.today) else start.put("posting_date", app.today)
                            app.create(dt, start)
                        } else ErpIcon("chevron-right", erp.faint, 18.dp)
                    }) { app.openList(dt, where("employee" to id)) }
                }
            }
        }
    }
}

@Composable
private fun LeadsScreen(app: App, entry: Entry) {
    val kinds = listOf("CRM Lead" to "Leads", "CRM Deal" to "Deals", "Lead" to "ERPNext leads", "Opportunity" to "Opportunities").filter { app.can("read", it.first) }
    var kind by rememberSaveable { mutableStateOf(kinds.firstOrNull()?.first.orEmpty()) }
    if (kinds.isEmpty()) return Page(app, "Leads and deals") { pad -> Box(Modifier.padding(pad)) { Empty("lock", "Not part of your account", "Your ERP administrator can give you access to leads.") } }
    Page(app, "Leads and deals", actions = { IconBtn("list", "Full list") { app.openList(kind) } }) { pad ->
        val model = entry.model("leads/$kind") { ListModel(app, entry.scope, kind, JSONArray()) }
        Column(Modifier.fillMaxSize().padding(pad)) {
            TextTabs(kinds.map { it.second }, kinds.first { it.first == kind }.second) { l -> kind = kinds.first { it.second == l }.first }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(gutter, 6.dp, gutter, 24.dp)) {
                when {
                    model.rows.isEmpty() && model.error != null -> item { Failure(model.error) { model.reload() } }
                    model.rows.isEmpty() && model.busy -> item { Skeleton(6) }
                    model.rows.isEmpty() -> item { Empty("handshake", "None yet", if (app.writable) "New ones will show here." else "") }
                    else -> item { Rows { model.rows.forEachIndexed { i, r -> if (i > 0) Divider(); Box(Modifier.clickable { app.openDoc(kind, r.name) }) { RecordRow(r) } } } }
                }
            }
        }
    }
}
