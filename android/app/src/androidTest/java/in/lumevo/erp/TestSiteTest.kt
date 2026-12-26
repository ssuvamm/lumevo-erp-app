package `in`.lumevo.erp

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Real saves through the app's own screens, on the throwaway site of scripts/test-site.
 * They run only when this copy of the app is signed in there, so no other site can be reached.
 */
class TestSiteTest {
    private val tools = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: MainActivity
    private val app get() = activity.app
    private val company = "Example Motor Works"
    private val stores = "Stores - EMW"

    @Before fun open() {
        val account = Account(tools.targetContext)
        // A fresh copy of the app signs itself in. Without the throwaway site at this address, nothing happens.
        if (account.user.isBlank()) account.invoke("password", obj("site" to "http://127.0.0.1:8099", "usr" to "Administrator", "pwd" to "admin"), account.identity)
        assumeTrue("Not signed in to the throwaway site", account.mayWrite && account.user.isNotBlank() && account.site == "http://127.0.0.1:8099")
        account.prefs.edit().putBoolean("writes", true).remove("open").commit()
        activity = tools.startActivitySync(Intent(tools.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        ui { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        if (InstrumentationRegistry.getArguments().getString("step") == "expired") return ui { app.go(Screen.Listing("Item")) }
        await("sign-in") { app.boot != null && app.writable }
    }

    @After fun close() { if (::activity.isInitialized) ui { activity.finish() } }

    private fun <T> ui(block: () -> T): T {
        var out: Result<T>? = null
        tools.runOnMainSync { out = runCatching(block) }
        return out!!.getOrThrow()
    }

    /** Everything the app told the user. Messages leave the screen before a wait ends. */
    private val heard = linkedSetOf<String>()
    private fun said() = app.snack.currentSnackbarData?.visuals?.message.orEmpty().also { if (it.isNotBlank()) heard += it }
    private fun await(what: String, seconds: Int = 40, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) { if (ui { said(); ready() }) return; Thread.sleep(80) }
        fail("Waited for $what. The app said: $heard, error: ${ui { form()?.error?.message }}")
    }

    private fun form() = app.stack.lastOrNull()?.form
    private val m get() = form()!!
    private fun settled() { await("the form") { form()?.let { !it.busy && it.bundle != null && it.doc.length() > 0 } == true }; Thread.sleep(700); await("the form") { form()?.busy == false } }

    private fun draft(dt: String, values: JSONObject = JSONObject()): FormModel { ui { app.create(dt, values) }; settled(); assertEquals(dt, m.dt); return m }
    private fun show(dt: String, name: String): FormModel { ui { app.go(Screen.Doc(dt, name)) }; settled(); return m }
    private fun link(key: String, value: String) { ui { m.link(m.meta.rows("fields").first { it.str("fieldname") == key }, m.meta.rows("fields").first { it.str("fieldname") == key }.str("options"), value) }; Thread.sleep(1500) }
    private fun table(key: String) = m.meta.rows("fields").first { it.str("fieldname") == key }
    private fun row(key: String, values: JSONObject): JSONObject {
        ui { m.addRow(table(key), values) }
        await("the new row") { m.row != null }
        val row = m.row!!.row
        ui { m.keepRow(m.row!!) }
        return row
    }

    private fun save(action: String = "Save"): FormModel {
        settled()
        ui { m.save(action) }
        val stage = when (action) { "Submit" -> 1; "Cancel" -> 2; else -> 0 }
        await("$action of ${m.dt}") { form()?.let { !it.busy && !it.fresh && it.stage == stage && !it.dirty } == true }
        settled()
        return m
    }

    /** Draft of the follow-up document that the Create button offers. */
    private fun next(label: String): FormModel {
        val dt = m.dt
        val method = ui { nextDocuments(app, m.dt, m.doc) }.firstOrNull { it.first == label } ?: throw AssertionError("$dt does not offer $label")
        val size = app.stack.size
        ui { m.make(method.second, label) }
        await("the draft $label") { app.stack.size > size }
        settled()
        return m
    }

    private fun ask(block: suspend () -> JSONObject): JSONObject = runBlocking { withContext(Dispatchers.Main) { block() } }
    private fun stock(item: String, warehouse: String) = ask { app.get("frappe.client.get_value", obj("doctype" to "Bin", "filters" to obj("item_code" to item, "warehouse" to warehouse).toString(), "fieldname" to "actual_qty")) }.optJSONObject("message")?.num("actual_qty") ?: 0.0
    private fun day(ahead: Long) = java.time.LocalDate.parse(app.today).plusDays(ahead).toString()

    @Test fun sellDeliverInvoiceAndGetPaid() {
        draft("Sales Order")
        link("customer", "Ridgeline Motorcycles")
        assertEquals("Ridgeline Motorcycles", m.doc.str("customer_name"))
        assertEquals("INR", m.doc.str("currency"))
        ui { m.set("delivery_date", day(5)) }
        val line = row("items", obj("item_code" to "HRN-01", "qty" to 3))
        assertEquals(950.55, line.num("rate"), 0.001)
        assertEquals("Nos", line.str("uom"))
        val before = stock("HRN-01", stores)
        save()
        assertEquals(2851.65, m.doc.num("total"), 0.01)
        save("Submit")
        val order = m.name

        next("Delivery Note")
        save(); save("Submit")
        assertEquals(before - 3, stock("HRN-01", stores), 0.001)

        show("Sales Order", order)
        next("Sales Invoice")
        save(); save("Submit")
        assertTrue(m.doc.num("outstanding_amount") > 0)
        val invoice = m.name

        next("Payment")
        ui { m.set("reference_no", "TEST-1"); m.set("reference_date", app.today) }
        save(); save("Submit")
        assertEquals(0.0, show("Sales Invoice", invoice).doc.num("outstanding_amount"), 0.001)
        assertEquals("Completed", show("Sales Order", order).doc.str("status"))
    }

    @Test fun buyReceiveAndInspect() {
        draft("Purchase Order")
        link("supplier", "Bright Components")
        ui { m.set("schedule_date", day(3)) }
        val line = row("items", obj("item_code" to "LENS-A", "qty" to 10))
        assertEquals(108.0, line.num("rate"), 0.001)
        save(); save("Submit")
        val before = stock("LENS-A", stores)
        next("Purchase Receipt")
        save()
        val receipt = m.name
        val item = m.doc.rows("items")[0]
        draft("Quality Inspection", obj("reference_type" to "Purchase Receipt", "reference_name" to receipt, "item_code" to "LENS-A", "company" to company, "inspected_by" to app.user, "report_date" to app.today,
            "inspection_type" to "Incoming", "child_row_reference" to item.str("name")))
        ui { m.set("sample_size", 2) }
        save(); save("Submit")
        show("Purchase Receipt", receipt)
        save("Submit")
        assertEquals(before + 10, stock("LENS-A", stores), 0.001)
        next("Purchase Invoice")
        ui { m.set("bill_no", "B-" + System.currentTimeMillis()); m.set("bill_date", app.today) }
        save(); save("Submit")
        next("Payment")
        assertEquals("Pay", m.doc.str("payment_type"))
    }

    @Test fun makeAProduct() {
        val before = stock("AUX-12", "Finished Goods - EMW")
        val bom = ask { JSONObject().put("bom", app.rows("BOM", listOf("name"), where("item" to "AUX-12", "docstatus" to 1))[0].str("name")) }.str("bom")
        show("BOM", bom)
        next("Work Order")
        ui { m.set("qty", 2) }
        Thread.sleep(500)
        assertEquals(2, m.doc.rows("required_items").size)
        assertEquals(1, m.doc.rows("operations").size)
        ui { m.set("wip_warehouse", "Work In Progress - EMW"); m.set("fg_warehouse", "Finished Goods - EMW"); m.doc.rows("required_items").forEach { it.put("source_warehouse", stores) } }
        save(); save("Submit")
        val order = m.name
        assertEquals("Not Started", m.doc.str("status"))

        val size = app.stack.size
        ui { m.stockFor("Material Transfer for Manufacture", 2.0) }
        await("the stock entry") { app.stack.size > size }
        save(); save("Submit")
        assertEquals(2.0, show("Work Order", order).doc.num("material_transferred_for_manufacturing"), 0.001)

        val card = ask { JSONObject().put("card", app.rows("Job Card", listOf("name"), where("work_order" to order))[0].str("name")) }.str("card")
        show("Job Card", card)
        step { m.timeLog(obj("employees" to JSONArray()), "Started") }
        assertEquals("Work In Progress", m.doc.str("status"))
        Thread.sleep(2000)
        step { m.timeLog(obj("completed_qty" to 0), "Paused") }
        assertTrue(m.doc.rows("time_logs").none { it.str("to_time").isBlank() })
        step { if (m.doc.flag("is_paused")) m.resumeJob() else m.timeLog(obj("employees" to JSONArray()), "Started") }
        Thread.sleep(2000)
        step { m.timeLog(obj("completed_qty" to 2), "Output saved") }
        assertEquals(2.0, m.doc.num("total_completed_qty"), 0.001)
        save("Submit")

        show("Work Order", order)
        val again = app.stack.size
        ui { m.stockFor("Manufacture", 2.0) }
        await("the stock entry") { app.stack.size > again }
        save(); save("Submit")
        assertEquals("Completed", show("Work Order", order).doc.str("status"))
        assertEquals(before + 2, stock("AUX-12", "Finished Goods - EMW"), 0.001)
    }

    /** An action of a panel: it is done when the document has been read again. */
    private fun step(act: () -> Unit) {
        val old = m.doc.str("modified")
        ui(act)
        await("the job") { form()?.let { !it.busy && it.doc.str("modified") != old } == true }
        settled()
    }

    @Test fun talkShareCancelAmendAndDelete() {
        draft("Quotation")
        link("party_name", "Harbour Bikes")
        row("items", obj("item_code" to "LENS-A", "qty" to 4))
        save()
        ui { m.comment("Checked on the phone") {} }
        await("the comment") { !m.busy && m.info.rows("comments").any { "Checked on the phone" in it.str("content") } }
        ui { m.assign("sam@example.com") }
        await("the assignment") { !m.busy && m.info.rows("assignments").isNotEmpty() }
        ui { m.share("sam@example.com", true) }
        await("the share") { !m.busy && m.info.rows("shared").any { it.str("user") == "sam@example.com" && it.flag("write") } }
        ui { m.follow(true) }
        await("following") { !m.busy }
        ui { m.set("order_type", "Maintenance") }
        save()
        assertEquals("Maintenance", m.doc.str("order_type"))
        save("Submit")
        val first = m.name
        save("Cancel")
        val size = app.stack.size
        ui { m.copy(true) }
        await("the amendment") { app.stack.size > size }
        settled()
        assertEquals(first, m.doc.str("amended_from"))
        save()
        assertTrue(m.name.startsWith(first))
        val gone = m.name
        ui { m.delete() }
        await("the deletion") { form()?.name != gone }
        assertTrue(ask { JSONObject().put("rows", app.rows("Quotation", listOf("name"), where("name" to gone)).size) }.optInt("rows") == 0)
        show("Quotation", first)
        val now = app.stack.size
        ui { m.copy(false) }
        await("the copy") { app.stack.size > now }
        settled()
        assertEquals("", m.doc.str("amended_from"))
        save()
    }

    @Test fun aNewerCopyIsNeverOverwritten() {
        draft("ToDo", obj("description" to "Call the paint shop"))
        save()
        val name = m.name
        ask { app.post("frappe.client.set_value", obj("doctype" to "ToDo", "name" to name, "fieldname" to "priority", "value" to "High")) }
        ui { m.set("description", "Call the paint shop again"); m.save() }
        await("a refusal") { !m.busy && "Saved" !in said() && said().isNotBlank() }
        assertTrue(m.dirty)
        val kept = ask { app.record("ToDo", name) }
        assertEquals("High", kept.str("priority"))
        assertFalse("again" in kept.str("description"))
    }

    @Test fun everyDefinitionOfTheSiteOpens() {
        val kinds = ui { app.boot!!.list("can_read") }
        assertTrue(kinds.size > 300)
        val broken = mutableListOf<String>()
        val slow = mutableListOf<String>()
        for (dt in kinds) {
            val t = System.currentTimeMillis()
            try {
                ask {
                    val bundle = app.meta(dt)
                    if (!bundle.getJSONObject("meta").flag("istable")) app.rust("form", obj("meta" to bundle, "doc" to "{}", "boot" to app.lite, "rights" to obj("create" to 1, "write" to 1), "mode" to "new", "now" to app.now))
                    JSONObject()
                }
            } catch (e: Throwable) { broken += "$dt: ${e.message}" }
            val took = System.currentTimeMillis() - t
            if (took > 1500) slow += "$dt ${took}ms"
        }
        android.util.Log.i("erp-test", "${kinds.size} kinds, slow: $slow")
        assertTrue(broken.joinToString("\n"), broken.isEmpty())
    }

    @Test fun approveARequest() {
        draft("Material Request")
        ui { m.set("schedule_date", day(4)) }
        row("items", obj("item_code" to "HRN-01", "qty" to 5, "warehouse" to stores))
        save()
        await("the workflow") { m.transitions.isNotEmpty() }
        assertEquals(setOf("Approve", "Reject"), m.transitions.map { it.str("action") }.toSet())
        ui { m.move("Approve") }
        await("the approval") { !m.busy && m.stage == 1 }
        assertEquals("Approved", m.doc.str("workflow_state"))
    }

    /** The menu of a document. */
    private fun choose(title: String) { (statusChanges(m) { it.run() } + removals(m)).firstOrNull { title in it.title }?.run() ?: throw AssertionError("No $title in " + (statusChanges(m) {} + removals(m)).map { it.title }) }

    @Test fun holdEmailTagRenameAndUndo() {
        draft("Sales Order")
        link("customer", "Harbour Bikes")
        ui { m.set("delivery_date", day(9)) }
        row("items", obj("item_code" to "LENS-A", "qty" to 1))
        save(); save("Submit")
        step { choose("Hold") }; assertEquals("On Hold", m.doc.str("status"))
        step { choose("Resume") }; assertEquals("To Deliver and Bill", m.doc.str("status"))
        step { choose("Close") }; assertEquals("Closed", m.doc.str("status"))
        step { choose("Reopen") }; assertEquals("To Deliver and Bill", m.doc.str("status"))
        assertTrue(m.rights.flag("email"))
        ui { m.email("someone@example.com", "Your order", "Two lines\nof <text>", "Standard") {} }
        await("the email") { !m.busy && m.info.rows("communications").any { it.str("subject") == "Your order" } }
        ui { m.serverMethod("Tag added", "frappe.desk.doctype.tag.tag.add_tag", obj("tag" to "urgent", "dt" to m.dt, "dn" to m.name)) }
        await("the tag") { !m.busy && "urgent" in m.tags }
        ui { m.assign("sam@example.com") }; await("the assignment") { !m.busy && m.info.rows("assignments").isNotEmpty() }
        ui { m.share("sam@example.com", false) }; await("the share") { !m.busy && m.info.rows("shared").any { it.str("user") == "sam@example.com" } }
        ui { choose("off this") }; await("no assignment") { !m.busy && m.info.rows("assignments").isEmpty() }
        ui { choose("Stop sharing") }; await("no share") { !m.busy && m.info.rows("shared").none { it.str("user") == "sam@example.com" } }

        val code = "T" + System.currentTimeMillis()
        draft("Item", obj("item_code" to code, "item_name" to "Test piece", "item_group" to "Products", "stock_uom" to "Nos"))
        save()
        assertTrue(m.meta.flag("allow_rename"))
        ui { m.rename("$code-B") {} }
        await("the new name") { form()?.let { !it.busy && it.name == "$code-B" && it.doc.str("item_code") == "$code-B" } == true }

        val list = ui { ListModel(app, app.scope, "Item", JSONArray().put(JSONArray().put("item_group").put("=").put("Products"))) }
        assertTrue(hold { !list.busy })
        var ok: Boolean? = null
        ui { list.keepFilters("Finished $code") { ok = it } }
        await("the filter") { ok == true }
    }

    private fun listed(dt: String, names: List<String>): ListModel {
        val list = ui { ListModel(app, app.scope, dt, JSONArray().put(JSONArray().put("name").put("in").put(JSONArray(names)))) }
        assertTrue(hold { !list.busy })
        assertEquals(names.toSet(), list.rows.map { it.name }.toSet())
        return list
    }

    /** Something done with [names], then the list as it is afterwards. */
    private fun ListModel.all(names: Collection<String>, act: ListModel.() -> Unit) {
        ui { picked = names.toSet(); act() }
        await("all of them", 90) { progress == null && !busy }
    }

    private fun order(qty: Int): String {
        draft("Sales Order")
        link("customer", "Harbour Bikes")
        ui { m.set("delivery_date", day(9)) }
        row("items", obj("item_code" to "HRN-01", "qty" to qty))
        return save().name
    }

    @Test fun manyAtOnce() {
        // More than one round, and one the server must refuse.
        val tasks = ask { obj("n" to JSONArray((1..12).map { app.save(obj("doctype" to "ToDo", "__islocal" to 1, "name" to "new-todo-$it", "description" to "Many $it"))!!.str("name") })) }.list("n")
        val todo = listed("ToDo", tasks)
        todo.all(tasks) { setAll(obj("priority" to "High")) }
        assertTrue(ui { todo.picked.isEmpty() })
        assertEquals(setOf("High"), tasks.map { t -> ask { app.record("ToDo", t) }.str("priority") }.toSet())
        todo.all(tasks) { tagAll("batch") }
        assertTrue(tasks.all { t -> "batch" in ask { app.record("ToDo", t) }.str("_user_tags") })
        todo.all(tasks.take(11)) { deleteAll() }
        assertEquals(1, ui { todo.rows.size })
        assertTrue(ui { todo.picked.isEmpty() })

        val orders = (1..3).map { order(it) }
        val list = listed("Sales Order", orders)
        fun stages() = orders.map { o -> ask { app.record("Sales Order", o) }.optInt("docstatus") }
        list.all(orders) { assignAll("sam@example.com") }
        fun tasks() = ask { obj("rows" to JSONArray(app.rows("ToDo", listOf("reference_name", "description"), where("reference_type" to "Sales Order", "status" to "Open", "allocated_to" to "sam@example.com"), limit = 100))) }.rows("rows").filter { it.str("reference_name") in orders }
        assertEquals(orders.toSet(), tasks().map { it.str("reference_name") }.toSet())
        assertTrue(tasks().all { it.str("reference_name") in it.str("description") })
        list.all(orders) { unassignAll() }
        assertTrue(tasks().isEmpty())
        val later = day(20)
        list.all(orders) { setAll(obj("child_table_updates" to obj("Sales Order Item" to obj("delivery_date" to later)))) }
        assertTrue(orders.all { o -> ask { app.record("Sales Order", o) }.rows("items").all { it.str("delivery_date") == later } })
        list.all(orders.take(2)) { submitAll() }
        assertEquals(listOf(1, 1, 0), stages())
        assertEquals(setOf(1, 0), ui { list.rows.map { it.stage }.toSet() })
        // Two are submitted already. The server names them, and they stay picked.
        list.all(orders) { submitAll() }
        assertEquals(listOf(1, 1, 1), stages())
        assertEquals(orders.take(2).toSet(), ui { list.picked })
        // Submitted ones are not deleted.
        list.all(orders) { deleteAll() }
        assertEquals(orders.toSet(), ui { list.picked })
        val pdf = runBlocking { withContext(Dispatchers.Main) { app.media.fetch("/api/method/frappe.utils.print_format.download_multi_pdf", obj("doctype" to "Sales Order", "name" to JSONArray(orders), "format" to "Standard")) } }
        assertEquals("%PDF", String(pdf.copyOf(4)))
        ui { list.exportAll() }
        await("the file") { app.media.waiting }
        list.all(orders) { cancelAll() }
        assertEquals(listOf(2, 2, 2), stages())
    }

    @Test fun approveMany() {
        val requests = (1..2).map {
            draft("Material Request")
            ui { m.set("schedule_date", day(4)) }
            row("items", obj("item_code" to "HRN-01", "qty" to 5, "warehouse" to stores))
            save().name
        }
        val list = listed("Material Request", requests)
        val both = ask { app.post("frappe.model.workflow.get_common_transition_actions", obj("docs" to JSONArray(requests.map { obj("doctype" to "Material Request", "name" to it) }), "doctype" to "Material Request")) }.list("message")
        assertEquals(setOf("Approve", "Reject"), both.toSet())
        list.all(requests) { moveAll("Approve") }
        assertTrue(requests.all { r -> ask { app.record("Material Request", r) }.optInt("docstatus") == 1 })
    }

    @Test fun changeASubmittedOrder() {
        val name = order(3)
        save("Submit")
        assertTrue(ui { mayChangeItems(m) })
        fun open(): ItemsModel { val items = ui { ItemsModel(m) }; ask { items.load(); JSONObject() }; return items }
        fun send(items: ItemsModel): Boolean { var ok = false; ui { items.send { ok = true } }; await("the update") { !m.busy }; settled(); return ok }
        val stale = open()
        val items = open()
        assertFalse(ui { items.changed })
        ui { items.set(items.rows[0], "qty", 5); items.set(items.rows[0], "rate", 900) }
        ask { items.add("LENS-A") }
        ui { items.set(items.rows[1], "qty", 2) }
        assertEquals(180.0, items.rows[1].num("rate"), 0.001)
        assertTrue(ui { items.changed })
        assertTrue(send(items))
        assertEquals(2, m.doc.rows("items").size)
        assertEquals(4860.0, m.doc.num("total"), 0.01)
        assertEquals(1, m.stage)
        // Rows read before that change must not undo it.
        ui { stale.set(stale.rows[0], "qty", 1) }
        assertFalse(send(stale))
        assertEquals(4860.0, ask { app.record("Sales Order", name) }.num("total"), 0.01)
        // The server's own rules still hold: nothing below what was delivered.
        next("Delivery Note")
        ui { m.doc.rows("items").forEach { it.put("qty", 2) }; m.set("remarks", "Part") }
        save(); save("Submit")
        show("Sales Order", name)
        val less = open()
        ui { less.set(less.rows[0], "qty", 1) }
        assertFalse(send(less))
        val fewer = open()
        ui { fewer.rows.removeAt(1); fewer.version++ }
        assertFalse(send(fewer))
        val fine = open()
        ui { fine.set(fine.rows[0], "qty", 4) }
        assertTrue(send(fine))
        assertEquals(4.0, m.doc.rows("items")[0].num("qty"), 0.001)

        draft("Purchase Order")
        link("supplier", "Bright Components")
        ui { m.set("schedule_date", day(3)) }
        row("items", obj("item_code" to "HRN-01", "qty" to 10))
        row("items", obj("item_code" to "AUX-12", "qty" to 1))
        save(); save("Submit")
        val buy = open()
        ui { buy.rows.removeAt(1); buy.version++; buy.set(buy.rows[0], "schedule_date", day(8)) }
        assertTrue(send(buy))
        assertEquals(1, m.doc.rows("items").size)
        assertEquals(day(8), m.doc.rows("items")[0].str("schedule_date"))
    }

    // Everything the site has ------------------------------------------------------------------------

    /** Runs [check] for every name and reports what failed, after all of them had their turn. */
    private fun sweep(what: String, names: List<String>, check: (String) -> String?) {
        val broken = mutableListOf<String>()
        val times = mutableListOf<Pair<Long, String>>()
        for (n in names) {
            val t = System.currentTimeMillis()
            val wrong = try { check(n) } catch (e: Throwable) { e.message ?: e.javaClass.simpleName }
            times += System.currentTimeMillis() - t to n
            if (wrong != null) { broken += "$n: $wrong"; android.util.Log.w("erp-test", "$what $n: $wrong") }
        }
        val sorted = times.sortedByDescending { it.first }
        android.util.Log.i("erp-test", "$what: ${names.size}, failed ${broken.size}, median ${sorted[sorted.size / 2].first} ms, slowest ${sorted.take(5)}")
        assertTrue(broken.joinToString("\n"), broken.isEmpty())
    }

    private fun names(dt: String, vararg f: Pair<String, Any>) = ask { JSONObject().put("n", JSONArray(app.rows(dt, listOf("name"), where(*f), "name asc", 1000).map { it.str("name") })) }.list("n")
    private fun hold(ready: () -> Boolean): Boolean { val end = System.currentTimeMillis() + 60_000; while (System.currentTimeMillis() < end) { if (ui(ready)) return true; Thread.sleep(25) }; return false }
    private fun kinds(): List<String> { val known = ask { JSONObject().put("n", JSONArray(app.rows("DocType", listOf("name"), where("istable" to 0, "issingle" to 0, "is_virtual" to 0), "name asc", 2000).map { it.str("name") })) }.list("n").toSet(); return ui { app.boot!!.list("can_read") }.filter { it in known } }

    @Test fun everyListAndItsNewestDocumentOpen() = sweep("lists", kinds()) { dt ->
        val list = ui { ListModel(app, app.scope, dt, JSONArray()) }
        when {
            !hold { !list.busy } -> "never finished"
            list.error != null -> list.error!!.message
            list.rows.isEmpty() -> null
            else -> {
                val form = ui { FormModel(app, app.scope, dt, list.rows[0].name, null) }
                if (!hold { !form.busy }) "the document never finished" else form.error?.message ?: if (ui { form.tabs }.isEmpty() && form.meta.rows("fields").isNotEmpty()) "no fields" else null
            }
        }
    }

    /** Reports that ask for a choice the desk would also ask for, or are made for one country. */
    private val asks = setOf("FIFO Queue vs Qty After Transaction Comparison", "Sales Pipeline Analytics", "Serial No and Batch Traceability", "User Doctype Permissions", "IRS 1099", "UAE VAT 201", "VAT Audit Report")

    @Test fun everyReportRuns() {
        val waiting = mutableListOf<String>()
        sweep("reports", names("Report", "disabled" to 0) - asks) { name ->
            val r = ui { ReportModel(app, app.scope, name, JSONObject()) }
            if (!hold { !r.busy }) "never finished" else if (r.error != null) r.error!!.message else { if (r.missing.isNotEmpty()) waiting += name + r.missing.map { it.str("fieldname") }; null }
        }
        android.util.Log.i("erp-test", "Reports waiting for a filter: $waiting")
    }

    @Test fun everyNarrowedSearchIsUnderstood() {
        val parents = listOf("Quotation", "Sales Order", "Delivery Note", "Sales Invoice", "Supplier Quotation", "Purchase Order", "Purchase Receipt", "Purchase Invoice", "Material Request", "Stock Entry", "Work Order", "BOM", "Payment Entry", "Journal Entry", "Quality Inspection", "Item", "Pick List", "Stock Reconciliation")
        sweep("searches", parents) { dt ->
            val bundle = ask { app.meta(dt) }
            val doc = obj("company" to company, "customer" to "Harbour Bikes", "supplier" to "Bright Components", "posting_date" to app.today)
            val row = obj("item_code" to "AUX-12", "s_warehouse" to stores)
            val fields = bundle.getJSONObject("meta").rows("fields").map { it to doc } + bundle.rows("children").flatMap { c -> c.rows("fields").map { it to row } }
            val wrong = fields.filter { it.first.str("fieldtype") == "Link" }.mapNotNull { (f, at) ->
                val n = narrow(dt, f, at, doc) ?: return@mapNotNull null
                val args = obj("doctype" to f.str("options"), "txt" to "", "page_length" to 5, "reference_doctype" to dt)
                if (n.query.isNotBlank()) args.put("query", n.query)
                if (n.filters.isNotBlank()) args.put("filters", n.filters)
                try { ask { app.get("frappe.desk.search.search_link", args) }; null } catch (e: ErpError) { f.str("fieldname") + " " + e.message }
            }
            wrong.distinct().joinToString("; ").ifBlank { null }
        }
    }

    @Test fun filesAndPrints() {
        draft("ToDo", obj("description" to "Photo of the fitting"))
        save()
        val name = m.name
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        fun code(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
        val sent = ask { app.call("upload", obj("params" to obj("is_private" to 1, "doctype" to "ToDo", "docname" to name), "filename" to "fitting ä.bin", "content" to code(bytes))) as JSONObject }
        val url = sent.optJSONObject("message")!!.str("file_url")
        val back = runBlocking { withContext(Dispatchers.Main) { app.call("download", obj("path" to url, "params" to JSONObject())).toString() } }
        assertArrayEquals(bytes, android.util.Base64.decode(back, android.util.Base64.DEFAULT))
        ui { m.load() }
        settled()
        assertEquals(1, m.info.rows("attachments").size)
        val order = names("Sales Order").first()
        val pdf = runBlocking { withContext(Dispatchers.Main) { app.call("download", obj("path" to "/api/method/frappe.utils.print_format.download_pdf", "params" to obj("doctype" to "Sales Order", "name" to order, "format" to "Standard"))).toString() } }
        assertEquals("%PDF", String(android.util.Base64.decode(pdf, android.util.Base64.DEFAULT).take(4).toByteArray()))
    }

    @Test fun reportsLeaveAsSpreadsheets() {
        for ((format, start) in listOf("Excel" to "PK", "CSV" to "")) {
            val out = String(runBlocking { withContext(Dispatchers.Main) { app.media.fetch("/api/method/frappe.desk.query_report.export_query", obj("report_name" to "Sales Order Trends", "file_format_type" to format, "visible_idx" to "[]",
                "filters" to obj("company" to company, "period" to "Yearly", "based_on" to "Item", "fiscal_year" to app.today.take(4)).toString())) } })
            assertTrue(format + ": " + out.take(80), out.startsWith(start) && out.length > 100)
        }
        // The server refuses a file for this one, so the app writes it.
        val r = ui { ReportModel(app, app.scope, "Stock Balance", JSONObject()) }
        assertTrue(hold { !r.busy })
        assertEquals(r.text.size + 1, r.csv().lines().size)
        ui { r.export("Excel") }
        await("the file") { app.media.waiting }
    }

    /** Every module, dashboard and shop floor screen draws on a site it has never seen. The scanner is left out: it opens the camera. */
    @Test fun everyScreenDraws() {
        val spaces = ui { app.boot!!.rows("spaces").map { it.str("name") } }
        val boards = if (ui { app.can("read", "Dashboard") }) names("Dashboard") else emptyList()
        val screens = spaces.map { Screen.Module(it) } + boards.map { Screen.Dashboard(it) } + listOf("jobs", "orders", "stock", "approvals", "people", "leads").map { Screen.Tool(it) } + Screen.Drafts
        for (s in screens) { ui { app.go(s) }; Thread.sleep(1200); assertNotNull(ui { app.boot }); ui { app.back() } }
        for (t in listOf(Screen.Search, Screen.Alerts, Screen.Profile, Screen.Home)) { ui { app.select(t) }; Thread.sleep(600) }
    }

    // Without a connection --------------------------------------------------------------------------
    // The script around these cuts the connection, changes a document behind the app's back, and ends
    // the session. Each step runs on its own: -e step offline, online, expired.

    private fun step(name: String) = assumeTrue("Part of test.sh offline", InstrumentationRegistry.getArguments().getString("step") == name)
    private val notes = tools.targetContext.getSharedPreferences("test-site", 0)

    @Test fun stepBefore() {
        step("before")
        draft("ToDo", obj("description" to "Oil the lathe")); save()
        val edited = m.name
        draft("ToDo", obj("description" to "Count the screws")); save()
        notes.edit().putString("edited", edited).putString("clash", m.name).commit()
        show("ToDo", edited); show("ToDo", notes.getString("clash", "")!!)
    }

    @Test fun stepOffline() {
        step("offline")
        fun keep() { val size = app.stack.size; ui { m.save() }; await("the draft to be kept") { app.stack.size < size } }
        show("ToDo", notes.getString("edited", "")!!)
        assertTrue(app.offline)
        ui { m.set("description", "Oil the lathe twice") }; keep()
        show("ToDo", notes.getString("clash", "")!!)
        ui { m.set("description", "Count the screws and bolts") }; keep()
        // A text of its own, so that an earlier run on the same server is not counted.
        val made = "Made without a connection at " + System.currentTimeMillis()
        notes.edit().putString("made", made).commit()
        draft("ToDo", obj("description" to made)); keep()
        assertEquals(3, ask { app.call("queue") as JSONObject }.rows("items").size)
        ui { app.go(Screen.Drafts) }; Thread.sleep(800); ui { app.back() }
        ui { app.openList("ToDo") }; Thread.sleep(1500)
    }

    @Test fun stepOnline() {
        step("online")
        // Coming back online sends what waits, without being asked.
        val end = System.currentTimeMillis() + 90_000
        fun waiting() = ask { app.call("queue") as JSONObject }.rows("items")
        while (waiting().any { it.str("status") == "pending" } && System.currentTimeMillis() < end) { ui { app.offline = true }; ask { app.get("ping") }; Thread.sleep(1500) }
        val left = waiting()
        assertEquals(left.toString(), listOf("conflict"), left.map { it.str("status") })
        assertEquals("Oil the lathe twice", plain(ask { app.record("ToDo", notes.getString("edited", "")!!) }.str("description")))
        assertEquals(1, ask { obj("n" to app.rows("ToDo", listOf("name"), where("description" to notes.getString("made", "")!!, "status" to "Open"), limit = 50).size) }.optInt("n"))
        val clash = notes.getString("clash", "")!!
        assertEquals("High", ask { app.record("ToDo", clash) }.str("priority"))
        val size = app.stack.size
        ui { app.run(app.scope) { app.reopen(left[0], true) } }
        await("my version") { app.stack.size > size && form()?.dirty == true && !m.busy }
        save()
        assertEquals("Count the screws and bolts", plain(ask { app.record("ToDo", clash) }.str("description")))
        assertTrue(waiting().isEmpty())
    }

    @Test fun stepExpired() {
        step("expired")
        await("the sign-in screen") { app.boot == null }
        val places = app.stack.size
        val before = app.account.identity
        val profile = ask { app.call("password", obj("site" to "http://127.0.0.1:8099", "usr" to "Administrator", "pwd" to "admin")) as JSONObject }
        ui { app.entered(profile, before) }
        assertEquals(places, app.stack.size)
        assertEquals(Screen.Listing("Item"), app.stack.last().screen)
    }

    /** The same app for someone with two roles. Ends signed in as the administrator again. */
    @Test fun aShopFloorUserGetsAlong() {
        fun enter(user: String, password: String) {
            val before = app.account.identity
            val profile = ask { app.call("password", obj("site" to "http://127.0.0.1:8099", "usr" to user, "pwd" to password)) as JSONObject }
            ui { app.entered(profile, before); app.allowWrites(true) }
        }
        enter("floor@example.com", "floor-test-1")
        try {
            val readable = ui { app.boot!!.list("can_read") }
            assertFalse(ui { app.can("create", "Sales Order") })
            assertTrue(ui { app.can("write", "Job Card") })
            everyScreenDraws()
            sweep("floor lists", readable.filter { it != "File" && !ui { app.isSingle(it) } }) { dt ->
                val bundle = ask { app.meta(dt) }.getJSONObject("meta")
                if (bundle.flag("istable") || bundle.flag("is_virtual")) return@sweep null
                val list = ui { ListModel(app, app.scope, dt, JSONArray()) }
                if (!hold { !list.busy }) return@sweep "never finished"
                if (list.error != null) return@sweep list.error!!.message
                if (list.rows.isEmpty()) return@sweep null
                val form = ui { FormModel(app, app.scope, dt, list.rows[0].name, null) }
                if (!hold { !form.busy }) "the document never finished" else form.error?.message
            }
            // Their own work: a stock transfer.
            draft("Stock Entry", obj("stock_entry_type" to "Material Transfer"))
            row("items", obj("item_code" to "HRN-01", "qty" to 1, "s_warehouse" to stores, "t_warehouse" to "Work In Progress - EMW"))
            save(); save("Submit")
        } finally { enter("Administrator", "admin") }
    }

    // Rough handling --------------------------------------------------------------------------------

    /** Screens opened and left faster than they can load. */
    @Test fun hurriedNavigation() {
        val random = java.util.Random(7)
        val kinds = kinds()
        val reports = names("Report", "disabled" to 0)
        val items = names("Item").take(40)
        val spaces = ui { app.boot!!.rows("spaces").map { it.str("name") } }
        repeat(300) {
            ui {
                when (random.nextInt(9)) {
                    0 -> app.go(Screen.Listing(kinds[random.nextInt(kinds.size)]))
                    1 -> app.go(Screen.Doc("Item", items[random.nextInt(items.size)]))
                    2 -> app.create(kinds[random.nextInt(kinds.size)])
                    3 -> app.go(Screen.Report(reports[random.nextInt(reports.size)]))
                    4 -> app.go(Screen.Module(spaces[random.nextInt(spaces.size)]))
                    5 -> app.select(listOf(Screen.Search, Screen.Alerts, Screen.Profile, Screen.Home)[random.nextInt(4)])
                    6 -> app.go(Screen.Doc("Item", "does not exist"))
                    else -> if (app.stack.size > 1) app.back()
                }
            }
            Thread.sleep(random.nextInt(350).toLong())
        }
        ui { app.select(Screen.Alerts); app.select(Screen.Home) }
        assertNotNull(ui { app.boot })
    }

    /** Taps, drags and typing anywhere in the app. Android refuses them on any other window, and they stay clear of the system bars. */
    @Test fun randomTouches() {
        val random = java.util.Random(InstrumentationRegistry.getArguments().getString("seed")?.toLong() ?: 11)
        val size = tools.targetContext.resources.displayMetrics
        val top = 130; val bottom = size.heightPixels - 90
        fun touch(action: Int, down: Long, x: Float, y: Float) = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0).let { e -> tools.sendPointerSync(e); e.recycle() }
        var outside = 0
        repeat(900) { n ->
            try {
                val x = 20f + random.nextInt(size.widthPixels - 40); val y = (top + random.nextInt(bottom - top)).toFloat()
                val down = android.os.SystemClock.uptimeMillis()
                when (random.nextInt(12)) {
                    0, 1 -> { touch(0, down, x, y); for (i in 1..5) touch(2, down, x, (y + (random.nextInt(3) - 1) * 60 * i).coerceIn(top.toFloat(), bottom.toFloat())); touch(1, down, x, y) }
                    2 -> tools.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    3 -> tools.sendStringSync(listOf("12", "abc", "-", "9999999999999", "'%\"")[random.nextInt(5)])
                    else -> { touch(0, down, x, y); touch(1, down, x, y) }
                }
            } catch (_: Throwable) { outside++ }
            Thread.sleep(60)
            // Back to the app when something else came up, or when Back left it.
            if (n % 25 == 24) {
                tools.targetContext.startActivity(Intent(tools.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                Thread.sleep(500)
                if (ui { app.boot == null }) { android.util.Log.i("erp-test", "Signed out by a tap after $n"); return }
            }
        }
        android.util.Log.i("erp-test", "Touches outside the app: $outside")
    }
}
