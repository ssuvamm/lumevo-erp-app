package `in`.lumevo.erp

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/*
 * Several documents of a list at once, with the desk's own methods and under its conditions.
 */

private const val BULK = "frappe.desk.doctype.bulk_update.bulk_update.submit_cancel_or_update_docs"
private const val ASSIGN = "frappe.desk.form.assign_to."
/** Few enough for the server to do at once and to say what failed. From 20 on it would work in the background, in silence. */
private const val STEP = 5
/** The desk prints more than this in the background. */
private const val PRINTS = 25

/** Works through what is picked, a few at a time. [send] gives back the names that did not go through. */
fun ListModel.each(past: String, step: Int = STEP, send: suspend (List<String>) -> List<String>) {
    if (progress != null || picked.isEmpty() || !app.writable) return
    val all = picked.toList()
    val who = app.account.identity
    val sample = app.demo
    progress = 0 to all.size
    // It goes on when the list is left, but never into another account.
    app.run(app.scope, { progress = null; reload() }) {
        val failed = mutableListOf<String>()
        var reason = ""
        for (part in all.chunked(step)) {
            if (app.account.identity != who || app.demo != sample || app.boot == null) return@run
            try { failed += send(part) } catch (e: CancellationException) { throw e } catch (e: ErpError) {
                // Without an answer nobody knows how far the server got, so nothing more is sent.
                if (e.kind in setOf("offline", "timeout", "auth_expired")) { picked = all.drop(progress?.first ?: 0).toSet(); throw e }
                failed += part
                reason = e.message.orEmpty()
            }
            progress = ((progress?.first ?: 0) + part.size) to all.size
        }
        // What failed stays picked, to look into.
        picked = failed.toSet()
        val done = all.size - failed.size
        app.say(listOfNotNull("$done $past".takeIf { done > 0 }, "${failed.size} not possible: ${failed.take(3).joinToString(", ")}${if (failed.size > 3) "…" else ""}".takeIf { failed.isNotEmpty() }, reason.takeIf { it.isNotBlank() }).joinToString(". "))
    }
}

/** The names in an answer: the documents that were refused. */
private fun JSONObject.refused() = optJSONArray("message").strings()

fun ListModel.submitAll() = each("submitted") { app.post(BULK, obj("doctype" to dt, "docnames" to JSONArray(it), "action" to "submit")).refused() }
fun ListModel.cancelAll() = each("cancelled") { app.post(BULK, obj("doctype" to dt, "docnames" to JSONArray(it), "action" to "cancel")).refused() }

fun ListModel.deleteAll() = each("deleted") { names ->
    app.post("frappe.desk.reportview.delete_items", obj("doctype" to dt, "items" to JSONArray(names)))
    // Not every version says what it kept.
    app.rows(dt, listOf("name"), named(names), limit = names.size).map { it.str("name") }
}

fun ListModel.setAll(change: JSONObject) = each("changed") { app.post(BULK, obj("doctype" to dt, "docnames" to JSONArray(it), "action" to "update", "data" to change)).refused() }
fun ListModel.moveAll(action: String) = each("moved on: $action", 1) { (name) -> app.post("frappe.model.workflow.apply_workflow", obj("doc" to obj("doctype" to dt, "name" to name).toString(), "action" to action)); emptyList() }
/** One by one: in a single call the server gives every task the text of the first document. */
fun ListModel.assignAll(user: String) = each("assigned to $user", 1) { app.post(ASSIGN + "add_multiple", obj("doctype" to dt, "name" to JSONArray(it), "assign_to" to JSONArray().put(user), "bulk_assign" to true, "re_assign" to true)); emptyList() }
fun ListModel.unassignAll() = each("without an assignment now") { app.post(ASSIGN + "remove_multiple", obj("doctype" to dt, "names" to JSONArray(it))); emptyList() }
fun ListModel.tagAll(tag: String) = each("tagged") { app.post("frappe.desk.doctype.tag.tag.add_tags", obj("tags" to JSONArray().put(tag), "dt" to dt, "docs" to JSONArray(it))); emptyList() }

private fun named(names: List<String>) = JSONArray().put(JSONArray().put("name").put("in").put(JSONArray(names)))

fun ListModel.printAll(format: String) {
    if (picked.size > PRINTS) return app.say("Choose up to $PRINTS documents to print at once.")
    app.media.download("/api/method/frappe.utils.print_format.download_multi_pdf", obj("doctype" to dt, "name" to JSONArray(picked), "format" to format), "${plural(dt)}.pdf")
}

/** Every field that says something in at least one of the documents. */
fun ListModel.exportAll() = app.run(scope) {
    val fields = listOf(obj("fieldname" to "name", "label" to "ID")) + meta?.rows("fields").orEmpty().filter { !it.flag("hidden") && it.str("fieldtype") !in layout + FormModel.tables }
    val docs = picked.toList().chunked(50).flatMap { app.rows(dt, listOf("*"), named(it), limit = it.size) }.associateBy { it.str("name") }
    val rows = rows.mapNotNull { docs[it.name] }
    val used = fields.filter { f -> rows.any { it.str(f.str("fieldname")).isNotBlank() } }
    app.media.offer("${plural(dt)}.csv", csv(used.map { it.label() }, rows.map { r -> used.map { plain(r.str(it.str("fieldname"))) } }).toByteArray())
}

private val layout = setOf("Section Break", "Column Break", "Tab Break", "Fold", "HTML", "Button", "Image", "Heading", "Vue Component")
/** Files, places and signatures belong to one document. */
private val single = setOf("Read Only", "Attach", "Attach Image", "Signature", "Geolocation", "Password", "Barcode")

/** A field that can be set for many documents, with the table it is in, if any. */
private class Wide(val field: JSONObject, val table: JSONObject?) { val label = field.label() + if (table == null) "" else "  ·  ${table.label()}" }

private fun wide(m: FormModel): List<Wide> {
    fun open(f: JSONObject) = f.str("fieldname").isNotBlank() && f.str("fieldtype") !in layout + FormModel.tables + single && !f.flag("hidden") && !f.flag("read_only") && !f.flag("is_virtual")
    val fields = m.meta.rows("fields")
    // v15 cannot change rows of many documents. It reports success and leaves them as they were.
    val old = m.app.boot?.optJSONObject("versions")?.str("frappe").orEmpty().startsWith("15.")
    val rows = fields.filter { !old && it.str("fieldtype") == "Table" }.flatMap { t -> m.child(t)?.rows("fields").orEmpty().filter(::open).map { Wide(it, t) } }
    return (fields.filter(::open).map { Wide(it, null) }).sortedBy { it.label.lowercase() } + rows.sortedBy { it.label.lowercase() }
}

/** What may be done with the picked documents. Asked anew each time, because it depends on them. */
@Composable
fun BulkSheets(list: ListModel, sheet: String, open: (String) -> Unit) {
    val app = list.app
    val meta = list.meta ?: return
    val dt = list.dt
    val n = list.picked.size
    val many = if (n == 1) dt.lowercase() else plural(dt).lowercase()
    var ask by remember { mutableStateOf<Ask?>(null) }
    ask?.let { AskDialog(it) { ask = null } }
    val workflow = meta.rows("__workflow_docs").any { it.str("doctype") == "Workflow" }
    when (sheet) {
        "bulk" -> {
            var moves by remember { mutableStateOf(emptyList<String>()) }
            // With a workflow, the desk keeps changing and deleting in bulk for lists where someone allowed it.
            var free by remember { mutableStateOf(!workflow) }
            LaunchedEffect(Unit) {
                if (!workflow || !app.writable) return@LaunchedEffect
                try {
                    moves = app.post("frappe.model.workflow.get_common_transition_actions", obj("docs" to JSONArray(list.picked.map { obj("doctype" to dt, "name" to it) }), "doctype" to dt)).optJSONArray("message").strings()
                    free = app.get("frappe.desk.listview.get_list_settings", obj("doctype" to dt)).optJSONObject("message")?.flag("allow_edit") == true
                } catch (e: ErpError) { app.say(e.message.orEmpty()) }
            }
            val stages = list.rows.filter { it.name in list.picked }.map { it.stage }.toSet()
            val options = mutableListOf<Option>()
            if (app.writable) {
                for (a in moves) options += Option(a, "arrow-right") { ask = Ask("$a $n $many?", "Each one moves to its next step.", a) { list.moveAll(a) } }
                if (!workflow && meta.flag("is_submittable")) {
                    if (0 in stages && app.can("submit", dt)) options += Option("Submit", "check") { ask = Ask("Submit $n $many?", "Most fields lock after this, and stock or accounts may be posted.", "Submit") { list.submitAll() } }
                    if (1 in stages && app.can("cancel", dt)) options += Option("Cancel", "ban", danger = true) { ask = Ask("Cancel $n $many?", "This reverses what they posted. They cannot be submitted again, only amended.", "Cancel them", true) { list.cancelAll() } }
                }
                if (free && app.can("write", dt)) options += Option("Change a field", "pencil") { open("bulkEdit") }
                options += Option("Assign to someone", "user-plus") { open("bulkAssign") }
                options += Option("Remove all assignments", "user-minus") { ask = Ask("Remove assignments?", "Nobody will be assigned to these $n $many any more.", "Remove") { list.unassignAll() } }
                options += Option("Add a tag", "tag") { open("bulkTag") }
            }
            if (app.can("print", dt)) options += Option("Print as one PDF", "printer") { open("bulkPrint") }
            if (app.can("export", dt)) options += Option("Export as CSV", "download") { list.exportAll() }
            if (app.writable && free && app.can("delete", dt)) options += Option("Delete", "trash", danger = true) { ask = Ask("Delete $n $many?", "This cannot be undone.", "Delete", true) { list.deleteAll() } }
            // Closing comes before the choice, which may open the next sheet.
            OptionSheet("$n selected", options) { open("") }
        }
        "bulkAssign" -> LinkSheet(app, "User", "Assign $n to", onClose = { open("") }) { user, _ -> list.assignAll(user) }
        "bulkPrint" -> OptionSheet("Print as one PDF", printFormats(meta).map { f -> Option(f, "file-text") { list.printAll(f) } }) { open("") }
        "bulkTag" -> {
            var text by remember { mutableStateOf("") }
            Sheet("Tag $n $many", { open("") }, footer = { Row(Modifier.padding(gutter, 10.dp)) { Btn("Add tag", Modifier.fillMaxWidth(), enabled = text.isNotBlank()) { open(""); list.tagAll(text.trim()) } } }) {
                Field("Tag", text, Modifier.padding(bottom = 12.dp)) { text = it }
            }
        }
        "bulkEdit" -> BulkEdit(list, n, many) { open("") }
    }
}

@Composable
private fun BulkEdit(list: ListModel, n: Int, many: String, onClose: () -> Unit) {
    val app = list.app
    val scope = rememberCoroutineScope()
    // A blank document of this kind, so a field looks and searches the way it does in the form.
    val m = remember { FormModel(app, scope, list.dt, "", null) }
    var chosen by remember { mutableStateOf<Wide?>(null) }
    var picking by remember { mutableStateOf(false) }
    val value = remember { mutableStateOf(JSONObject()) }
    // The document itself is not observable, its version is.
    val ready = m.version > 0
    val f = chosen
    Sheet("Change $n $many", onClose, footer = {
        Row(Modifier.padding(gutter, 10.dp)) {
            Btn("Change $n", Modifier.fillMaxWidth(), icon = "check", enabled = f != null) {
                val key = f!!.field.str("fieldname")
                val to = value.value.opt(key)?.takeIf { it != "" } ?: JSONObject.NULL
                list.setAll(if (f.table == null) obj(key to to) else obj("child_table_updates" to obj(f.table.str("options") to obj(key to to))))
                onClose()
            }
        }
    }) {
        if (!ready) return@Sheet if (m.error != null) Failure(m.error) { m.load() } else Skeleton(2)
        Column(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(14.dp)) {
            PickField("Field", f?.label.orEmpty(), "Choose a field") { picking = true }
            if (f != null) key(f) {
                val siblings = if (f.table == null) m.meta.rows("fields") else m.child(f.table)?.rows("fields").orEmpty()
                fun put(key: String, v: Any?) { value.value = value.value.copy().put(key, v ?: JSONObject.NULL) }
                val day = f.field.str("fieldtype") == "Date"
                EditField(app, m, f.field, value.value, if (day) obj(f.field.str("fieldname") to app.day(value.value.str(f.field.str("fieldname")))) else JSONObject(), false, false, siblings, ::put) { _, v, _ -> put(f.field.str("fieldname"), v) }
                if (value.value.str(f.field.str("fieldname")).isBlank()) Txt("Left empty, the field is cleared in all of them.", Type.small, erp.faint)
                if (f.table != null) Txt("Every row of ${f.table.label()} gets this value.", Type.small, erp.faint)
            }
        }
    }
    if (picking) FieldSheet(remember { wide(m) }, { picking = false }) { w ->
        chosen = w
        // A dynamic link needs to know what it links to, and a tick starts as off.
        value.value = if (w.field.str("fieldtype") == "Check") obj(w.field.str("fieldname") to 0) else JSONObject()
    }
}

@Composable
private fun FieldSheet(fields: List<Wide>, onClose: () -> Unit, onPick: (Wide) -> Unit) {
    var query by remember { mutableStateOf("") }
    val found = fields.filter { it.label.contains(query.trim(), true) }
    Sheet("Choose a field", onClose, scroll = false) {
        SearchBox(query, "Search fields", Modifier.padding(bottom = 10.dp), focus = false) { query = it }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.bleed().fillMaxWidth().heightIn(min = 320.dp)) {
            if (found.isEmpty()) item { Empty("search-x", "No match") }
            items(found.size) { i -> if (i > 0) Divider(); NavRow(found[i].label, trailing = {}) { onClose(); onPick(found[i]) } }
        }
    }
}

/** The bar under a list while documents are being picked. */
@Composable
fun PickBar(list: ListModel, open: () -> Unit) = ActionBar {
    val (done, all) = list.progress ?: (0 to 0)
    if (all > 0) return@ActionBar Box(Modifier.weight(1f).heightIn(min = 48.dp), Alignment.CenterStart) { Txt("$done of $all done", Type.strong) }
    val every = list.picked.size == list.rows.size
    Btn(if (every) "Select none" else "Select all ${list.rows.size}", Modifier.weight(1f), Look.Plain) { list.picked = if (every) emptySet() else list.rows.map { it.name }.toSet() }
    Btn("Actions", Modifier.weight(1f), enabled = list.picked.isNotEmpty(), onClick = open)
}
