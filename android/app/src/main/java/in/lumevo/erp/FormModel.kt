package `in`.lumevo.erp

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A section of a form with the fields it holds, in the order the DocType lists them. */
class FormSection(val head: JSONObject?, val fields: List<JSONObject>)
class FormTab(val head: JSONObject?, val sections: List<FormSection>) { val title get() = head?.str("label").orEmpty().ifBlank { "Details" } }

fun formTabs(meta: JSONObject): List<FormTab> {
    val tabs = mutableListOf<FormTab>()
    var tab: JSONObject? = null
    var head: JSONObject? = null
    var sections = mutableListOf<FormSection>()
    var fields = mutableListOf<JSONObject>()
    fun closeSection() { if (fields.isNotEmpty()) sections.add(FormSection(head, fields)); fields = mutableListOf() }
    fun closeTab() { closeSection(); if (sections.isNotEmpty()) tabs.add(FormTab(tab, sections)); sections = mutableListOf() }
    for (f in meta.rows("fields")) when (f.str("fieldtype")) {
        "Tab Break" -> { closeTab(); tab = f; head = null }
        "Section Break" -> { closeSection(); head = f }
        "Column Break", "Fold" -> Unit
        else -> fields.add(f)
    }
    closeTab()
    return tabs
}

/** One row of a child table being edited, kept apart from the document until it is accepted. */
class RowEdit(val table: JSONObject, val child: JSONObject, val index: Int, val row: JSONObject, val isNew: Boolean)

class FormModel(val app: App, val scope: CoroutineScope, val dt: String, name: String, private val initial: JSONObject?, private var unsaved: JSONObject? = null) {
    var name by mutableStateOf(name)
    var bundle by mutableStateOf<JSONObject?>(null)
        private set
    /** JSON is not observable, so every change to [doc] raises this. */
    var version by mutableIntStateOf(0)
        private set
    var doc = JSONObject()
        private set
    var states by mutableStateOf(JSONObject())
        private set
    var childStates = JSONObject()
        private set
    var text by mutableStateOf(JSONObject())
        private set
    var childText = JSONObject()
        private set
    var info by mutableStateOf(JSONObject())
        private set
    var rights by mutableStateOf(JSONObject())
        private set
    var transitions by mutableStateOf(emptyList<JSONObject>())
        private set
    var editing by mutableStateOf(name.isBlank())
    var dirty by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<ErpError?>(null)
        private set
    var row by mutableStateOf<RowEdit?>(null)
    private var original = ""
    private var rules: Job? = null

    val fresh get() = name.isBlank()
    val meta get() = bundle?.optJSONObject("meta") ?: JSONObject()
    val tabs by derivedStateOf { bundle?.let { formTabs(meta) }.orEmpty() }
    val stage get() = doc.optInt("docstatus")
    val submittable get() = meta.flag("is_submittable")
    val single get() = meta.flag("issingle")
    val workflow get() = meta.rows("__workflow_docs").firstOrNull { it.str("doctype") == "Workflow" }
    val canWrite get() = app.writable && rights.flag(if (fresh) "create" else "write") && stage < 2
    /** A submitted document only opens for editing when something in it may still change. */
    val canEdit get() = canWrite && (stage == 0 || meta.rows("fields").any { it.flag("allow_on_submit") && !it.flag("hidden") && !it.flag("read_only") })
    val title: String get() { version; return doc.str(meta.str("title_field")).ifBlank { if (fresh) "New ${dt.lowercase()}" else name } }

    init { load(true) }

    fun load(saved: Boolean = false) {
        error = null
        busy = true
        scope.launch {
            if (saved && !fresh) try { read(true) } catch (_: ErpError) { /* Not opened on this phone before. */ }
            try { if (fresh) begin() else read(false); restore() } catch (e: CancellationException) { throw e } catch (caught: Exception) {
                val e = caught.readable()
                if (bundle == null || doc.length() == 0) error = e else if (e.kind != "offline") app.say(e.message.orEmpty())
            }
            busy = false
        }
    }

    /** Put back what was typed before Android closed the app. Its old timestamp still guards against overwriting. */
    private suspend fun restore() {
        doc = unsaved ?: return
        unsaved = null
        dirty = true
        editing = true
        apply(evaluate())
    }

    private suspend fun begin() {
        bundle = app.meta(dt)
        rights = obj("create" to app.can("create", dt), "write" to true)
        val start = evaluate("new", initial ?: JSONObject()).getJSONObject("doc")
        // Frappe links files uploaded before the first save only to names of this form.
        val local = "new-" + dt.lowercase().replace(' ', '-') + "-" + UUID.randomUUID()
        start.put("doctype", dt).put("name", local).put("__islocal", 1).put("docstatus", 0)
        for (f in meta.rows("fields")) if (f.str("fieldtype") in tables) start.rows(f.str("fieldname")).forEachIndexed { i, r -> adopt(r, f, i, local) }
        doc = start
        try {
            rates()
            if (doc.str("production_item").isNotBlank() && doc.rows("required_items").isEmpty()) fillOrder(if (doc.str("bom_no").isBlank()) "production_item" else "bom_no")
            // Rows from a scan carry only an item code.
            for (t in meta.rows("fields").filter { it.str("fieldtype") == "Table" }) for (r in doc.rows(t.str("fieldname"))) if (r.str("item_code").isNotBlank() && r.str("item_name").isBlank())
                fillItem(r, child(t)?.rows("fields").orEmpty(), setOf("uom", "batch_no", "serial_no").filter { r.str(it).isNotBlank() }.toSet())
        } catch (_: ErpError) { /* Offline. The save says what is missing. */ }
        original = doc.toString()
        dirty = initial != null && initial.length() > 0
        apply(evaluate())
    }

    fun adopt(row: JSONObject, table: JSONObject, index: Int, parent: String) {
        row.remove("name")
        row.put("doctype", table.str("options")).put("idx", index + 1).put("__islocal", 1).put("parent", parent).put("parenttype", dt).put("parentfield", table.str("fieldname"))
    }

    private suspend fun read(saved: Boolean) {
        // Three separate questions, so they go out together.
        val (definition, record, details) = coroutineScope {
            val definition = async { app.meta(dt, saved) }
            val record = async { app.record(dt, name, saved) }
            val details = async {
                try { app.get("frappe.desk.form.load.get_docinfo", obj("doctype" to dt, "name" to name), saved).optJSONObject("docinfo") }
                catch (e: ErpError) { if (saved || e.kind == "auth_expired") throw e else null }
            }
            Triple(definition.await(), record.await(), details.await())
        }
        if (dirty) return
        bundle = definition
        info = details ?: JSONObject()
        rights = info.optJSONObject("permissions") ?: obj("read" to 1, "print" to 1)
        doc = record
        original = doc.toString()
        apply(evaluate())
        if (saved) return
        app.remember(dt, name, title)
        if (workflow != null && app.writable && stage != 2) transitions = try {
            app.get("frappe.model.workflow.get_transitions", obj("doc" to obj("doctype" to dt, "name" to name).toString())).rows("message")
                .filter { it.flag("allow_self_approval") || app.user != doc.str("owner") || app.user == "Administrator" }.distinctBy { it.str("action") }
        } catch (_: ErpError) { emptyList() }
    }

    // Rules ---------------------------------------------------------------------------------------

    suspend fun evaluate(mode: String = "state", data: JSONObject = doc, definition: JSONObject? = bundle): JSONObject =
        app.rust("form", obj("meta" to definition, "doc" to data.toString(), "boot" to app.lite, "rights" to rights, "mode" to mode, "now" to app.now))

    private fun apply(result: JSONObject) {
        childStates = result.optJSONObject("children") ?: JSONObject()
        childText = result.optJSONObject("child_text") ?: JSONObject()
        text = result.optJSONObject("text") ?: JSONObject()
        states = result.optJSONObject("states") ?: JSONObject()
        version++
    }

    /** Fields already told elsewhere on the page: names shown at their link, and figures in the panel above. */
    val told by derivedStateOf {
        version
        val fields = meta.rows("fields")
        val panel = if (stage != 1 && dt != "Job Card") emptySet() else when (dt) {
            "Work Order" -> setOf("qty", "produced_qty", "material_transferred_for_manufacturing")
            "Job Card" -> if (stage < 2) setOf("for_quantity", "total_completed_qty", "total_time_in_mins") else emptySet()
            else -> emptySet()
        }
        panel + fields.filter { doc.str(it.str("fieldname")).isNotBlank() }.mapNotNull { nameField(fields, it, dt)?.str("fieldname") }
    }

    fun visible(f: JSONObject?): Boolean = f == null || states.optJSONObject(f.str("fieldname"))?.flag("visible") ?: !f.flag("hidden")
    fun required(f: JSONObject) = states.optJSONObject(f.str("fieldname"))?.flag("required") == true
    /** How many required fields are still empty. */
    val gaps get() = meta.rows("fields").count(::empty)
    fun empty(f: JSONObject) = required(f) && doc.str(f.str("fieldname")).let { it.isBlank() || it == "[]" }
    /** Set by a save that could not go through: empty required fields turn red, and the first one is shown. */
    var tried by mutableIntStateOf(0)
    /** The part of the document on screen. The bar below it changes with it. */
    var tab by mutableStateOf("")
    fun locked(f: JSONObject) = !canWrite || states.optJSONObject(f.str("fieldname"))?.flag("read_only") != false

    /** Change a value and let the DocType's own rules catch up. */
    fun set(key: String, value: Any?) {
        doc.put(key, value ?: JSONObject.NULL)
        dirty = true
        version++
        rules?.cancel()
        rules = scope.launch { delay(120); try { apply(evaluate()) } catch (e: ErpError) { app.say(e.message.orEmpty()) } }
    }

    /** Choose a linked document and copy the fields the DocType fetches from it. */
    fun link(f: JSONObject, target: String, value: String, label: String = "", into: JSONObject = doc, fields: List<JSONObject> = meta.rows("fields"), changed: () -> Unit = {}) {
        val key = f.str("fieldname")
        into.put(key, value)
        fields.filter { it.str("fieldtype") == "Dynamic Link" && it.str("options") == key }.forEach { into.put(it.str("fieldname"), "") }
        val fetched = fields.filter { it.str("fetch_from").startsWith("$key.") && (!it.flag("fetch_if_empty") || into.str(it.str("fieldname")).isBlank()) }
        if (value.isBlank()) fetched.forEach { into.put(it.str("fieldname"), JSONObject.NULL) }
        // The old name must never stand next to the new code.
        nameField(fields, f, into.str("doctype").ifBlank { dt })?.let { into.put(it.str("fieldname"), label.ifBlank { value }) }
        if (into === doc) set(key, value) else changed()
        if (value.isBlank()) return
        scope.launch {
            try {
                when {
                    key == "item_code" -> fillItem(into, fields)
                    into === doc && key in listOf("customer", "supplier") -> fillParty(target, value)
                    into === doc && key in listOf("currency", "price_list_currency") -> rates()
                    into === doc -> fillOrder(key)
                }
                if (into.str(key) != value) return@launch
                if (fetched.isEmpty()) { if (into === doc) set(key, value) else changed(); return@launch }
                val names = fetched.map { it.str("fetch_from").substringAfter('.') }.distinct()
                val data = app.get("frappe.client.get_value", obj("doctype" to target, "filters" to obj("name" to value).toString(), "fieldname" to JSONArray(names).toString()))
                    .optJSONObject("message") ?: return@launch
                if (into.str(key) != value) return@launch
                fetched.forEach { val source = it.str("fetch_from").substringAfter('.'); if (data.has(source)) into.put(it.str("fieldname"), data.opt(source)) }
                if (into === doc) set(key, value) else changed()
            } catch (e: ErpError) { app.say("Could not fill in the details of $value. ${e.message}") }
        }
    }

    // Child tables --------------------------------------------------------------------------------

    fun child(table: JSONObject): JSONObject? = bundle?.rows("children")?.firstOrNull { it.str("name") == table.str("options") }

    fun openRow(table: JSONObject, index: Int) {
        val child = child(table) ?: return
        row = RowEdit(table, child, index, doc.rows(table.str("fieldname"))[index].copy(), false)
    }

    fun addRow(table: JSONObject, values: JSONObject = JSONObject()) {
        val child = child(table) ?: return
        app.run(scope) {
            val start = evaluate("new", values, obj("meta" to child, "children" to JSONArray())).getJSONObject("doc")
            start.put("doctype", child.str("name"))
            try { fillItem(start, child.rows("fields"), values.keys().asSequence().toSet() - "item_code") } catch (e: ErpError) { app.say("Could not fill in the item. ${e.message}") }
            val index = doc.rows(table.str("fieldname")).size
            start.remove("docstatus")
            adopt(start, table, index, doc.str("name"))
            row = RowEdit(table, child, index, start, true)
        }
    }

    fun keepRow(edit: RowEdit) = tableChanged(edit.table) { list -> if (edit.isNew) list + edit.row else list.toMutableList().also { it[edit.index] = edit.row } }
    fun dropRow(edit: RowEdit) = tableChanged(edit.table) { list -> list.filterIndexed { i, _ -> i != edit.index } }

    private fun tableChanged(table: JSONObject, change: (List<JSONObject>) -> List<JSONObject>) {
        val key = table.str("fieldname")
        val list = change(doc.rows(key))
        list.forEachIndexed { i, r -> r.put("idx", i + 1) }
        row = null
        set(key, JSONArray(list))
    }

    /** Rules and formatted values for a row that is still being edited. */
    suspend fun rowState(edit: RowEdit): Pair<JSONObject, JSONObject> {
        val key = edit.table.str("fieldname")
        val trial = doc.copy()
        val list = trial.optJSONArray(key) ?: JSONArray().also { trial.put(key, it) }
        list.put(edit.index, edit.row)
        val r = evaluate(data = trial)
        fun at(part: String) = r.optJSONObject(part)?.optJSONArray(key)?.optJSONObject(edit.index) ?: JSONObject()
        return at("children") to at("child_text")
    }

    // Actions -------------------------------------------------------------------------------------

    fun discard() {
        doc = JSONObject(original)
        dirty = false
        editing = false
        app.run(scope) { apply(evaluate()) }
    }

    private fun work(done: () -> Unit = {}, block: suspend () -> Unit) {
        if (busy || !app.writable) return
        busy = true
        app.run(scope, { busy = false; if (it) done() }, block)
    }

    fun save(action: String = "Save") = work {
        val result = evaluate("save")
        val missing = result.list("missing").toMutableList()
        if (fresh && meta.str("autoname").equals("prompt", true) && doc.str("__newname").isBlank()) missing.add(0, "Name")
        if (missing.isNotEmpty() && action != "Cancel") {
            editing = true
            tried++
            throw ErpError("validation", "Still needed: " + missing.take(4).joinToString(", ") + if (missing.size > 4) " and ${missing.size - 4} more" else "")
        }
        val saved = app.save(result.getJSONObject("doc"), action)
        if (saved == null) { app.back(); return@work }
        app.say(when (action) { "Submit" -> "Submitted"; "Cancel" -> "Cancelled"; else -> "Saved" })
        val wasFresh = fresh
        dirty = false
        editing = false
        name = saved.str("name")
        if (wasFresh) { app.replace(Screen.Doc(dt, name)); app.changed(dt) } else read(false)
    }

    fun move(action: String) = work {
        app.post("frappe.model.workflow.apply_workflow", obj("doc" to obj("doctype" to dt, "name" to name).toString(), "action" to action))
        app.say("$action done")
        read(false)
    }

    fun delete() = work({ app.back(); app.changed(dt) }) { app.post("frappe.client.delete", obj("doctype" to dt, "name" to name)); app.say("Deleted $name") }

    fun copy(amend: Boolean) = app.run(scope) { app.create(dt, evaluate(if (amend) "amend" else "duplicate").getJSONObject("doc")) }

    /** Start the next document, for example a Delivery Note from a Sales Order, with the desk's own mapping. */
    fun make(method: String, target: String) = work {
        if (method == ORDER_FROM_BOM) return@work app.create("Work Order", obj("production_item" to doc.str("item"), "bom_no" to name, "company" to doc.str("company")))
        // Payments are prepared by a method of their own.
        val draft = (if (method.endsWith("get_payment_entry")) app.get(method, obj("dt" to dt, "dn" to name))
            else if (method.endsWith("get_payment_entry_for_employee")) app.get(method, obj("dt" to dt, "dn" to name))
            else app.post("frappe.model.mapper.make_mapped_doc", obj("method" to method, "source_name" to name))).optJSONObject("message")
        if (draft == null || draft.str("doctype").isBlank()) throw ErpError("server", "The server did not return a draft $target.")
        app.create(draft.str("doctype"), draft)
    }

    fun comment(content: String, done: () -> Unit) = work(done) {
        app.post("frappe.desk.form.utils.add_comment", obj("reference_doctype" to dt, "reference_name" to name, "content" to content, "comment_email" to app.user, "comment_by" to app.boot?.str("full_name")))
        read(false)
    }

    fun assign(user: String) = work {
        app.post("frappe.desk.form.assign_to.add", obj("assign_to" to JSONArray().put(user).toString(), "doctype" to dt, "name" to name))
        app.say("Assigned to $user")
        read(false)
    }

    fun share(user: String, edit: Boolean) = work {
        app.post("frappe.share.add", obj("doctype" to dt, "name" to name, "user" to user, "read" to 1, "write" to if (edit) 1 else 0, "notify" to 1))
        app.say("Shared with $user")
        read(false)
    }

    /** Tags are one text in the document. The summary beside it can lag behind on the server. */
    val tags get() = doc.str("_user_tags").ifBlank { info.str("tags") }.split(',').map { it.trim() }.filter { it.isNotBlank() }
    val printFormats get() = printFormats(meta)

    fun rename(to: String, done: () -> Unit) = work(done) {
        val now = app.post("frappe.model.rename_doc.update_document_title", obj("doctype" to dt, "docname" to name, "name" to to)).str("message").ifBlank { to }
        app.say("Renamed to $now")
        name = now
        app.replace(Screen.Doc(dt, now))
    }

    fun email(to: String, subject: String, text: String, format: String, done: () -> Unit) = work(done) {
        val args = obj("doctype" to dt, "name" to name, "recipients" to to.replace(';', ','), "subject" to subject, "content" to android.text.Html.escapeHtml(text).replace("&#10;", "<br>").replace("\n", "<br>"), "send_email" to 1)
        if (format.isNotBlank()) args.put("print_format", format)
        app.post("frappe.core.doctype.communication.email.make", args)
        app.say("Email on its way")
        read(false)
    }

    fun follow(on: Boolean) = work {
        app.post("frappe.desk.form.document_follow.update_follow", obj("doctype" to dt, "doc_name" to name, "following" to on))
        read(false)
    }

    /** The document as the desk loads it, with what the server says about it on the side. */
    suspend fun current(): JSONObject = app.get("frappe.desk.form.load.getdoc", obj("doctype" to dt, "name" to name)).rows("docs").firstOrNull() ?: throw ErpError("not_found", "$dt $name was not found.")

    /** Replaces the rows of a submitted order. The server does not notice a change made in between, so that is checked here. */
    fun changeItems(seen: String, rows: JSONArray, done: () -> Unit) = work(done) {
        if (current().str("modified") != seen) throw ErpError("validation", "Someone else has just changed this order. Close this and open it again to see the newest items.")
        app.post("erpnext.controllers.accounts_controller.update_child_qty_rate", obj("parent_doctype" to dt, "parent_doctype_name" to name, "trans_items" to rows.toString(), "child_docname" to "items"))
        app.say("Items updated")
        read(false)
    }

    fun serverMethod(message: String, method: String, params: JSONObject) = work { app.post(method, params); app.say(message); read(false) }

    companion object { val tables = setOf("Table", "Table MultiSelect") }
}

/** The formats a kind of document prints in, its own default first. */
fun printFormats(meta: JSONObject): List<String> = (listOf(meta.str("default_print_format"), "Standard") + meta.rows("__print_formats").filterNot { it.flag("disabled") }.map { it.str("name") }).filter { it.isNotBlank() }.distinct()

/** Documents that can follow from this one: target, and the method the desk calls to prepare it. */
fun nextDocuments(app: App, dt: String, doc: JSONObject): List<Pair<String, String>> {
    if (dt == "BOM") return if (app.can("create", "Work Order") && doc.optInt("docstatus") == 1) listOf("Work Order" to ORDER_FROM_BOM) else emptyList()
    val (module, targets) = mappings[dt] ?: return payment(app, dt, doc)
    if (doc.flag("is_return")) return emptyList()
    val source = dt.lowercase().replace(' ', '_')
    val own = targets.filter { (label, target) -> app.can("create", target) && label.isNotBlank() }
        .map { (label, _) -> label to "erpnext.$module.doctype.$source.$source.make_" + label.lowercase().replace(' ', '_') }
    return own + payment(app, dt, doc)
}

private const val ORDER_FROM_BOM = "work order from bom"

/** Paying what is still open, as the desk offers it. */
private fun payment(app: App, dt: String, doc: JSONObject): List<Pair<String, String>> {
    if (!app.can("create", "Payment Entry") || doc.optInt("docstatus") != 1) return emptyList()
    val open = when (dt) {
        "Sales Invoice", "Purchase Invoice" -> doc.num("outstanding_amount") != 0.0
        "Sales Order", "Purchase Order" -> doc.num("per_billed") < 100 && doc.str("status") !in listOf("Closed", "On Hold")
        "Expense Claim" -> doc.str("approval_status") == "Approved" && doc.str("status") != "Paid"
        else -> false
    }
    return if (!open) emptyList() else listOf("Payment" to if (dt == "Expense Claim") "hrms.overrides.employee_payment_entry.get_payment_entry_for_employee" else "erpnext.accounts.doctype.payment_entry.payment_entry.get_payment_entry")
}

private fun same(vararg names: String) = names.map { it to it }
private val mappings: Map<String, Pair<String, List<Pair<String, String>>>> = mapOf(
    "Lead" to ("crm" to same("Customer", "Opportunity", "Quotation")),
    "Opportunity" to ("crm" to same("Quotation", "Customer", "Request for Quotation", "Supplier Quotation")),
    "Quotation" to ("selling" to same("Sales Order", "Sales Invoice")),
    "Sales Order" to ("selling" to same("Delivery Note", "Sales Invoice", "Material Request", "Project", "Production Plan")),
    "Sales Invoice" to ("accounts" to same("Delivery Note") + ("Sales Return" to "Sales Invoice")),
    "Delivery Note" to ("stock" to same("Sales Invoice", "Packing Slip", "Shipment") + ("Sales Return" to "Delivery Note")),
    "Material Request" to ("stock" to same("Purchase Order", "Supplier Quotation", "Request for Quotation", "Stock Entry")),
    "Supplier Quotation" to ("buying" to same("Purchase Order", "Purchase Invoice", "Quotation")),
    "Purchase Order" to ("buying" to same("Purchase Receipt", "Purchase Invoice")),
    "Purchase Receipt" to ("stock" to same("Purchase Invoice") + ("Purchase Return" to "Purchase Receipt")),
    "Purchase Invoice" to ("accounts" to same("Purchase Receipt") + ("Debit Note" to "Purchase Invoice"))
)
