package `in`.lumevo.erp

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

/*
 * ERPNext's web forms carry scripts that fill in a document while you type. A phone does not run those
 * scripts, so the few that decide what a document says are repeated here, with the same server methods.
 */

private val selling = setOf("Quotation", "Sales Order", "Delivery Note", "Sales Invoice", "POS Invoice")
private val buying = setOf("Supplier Quotation", "Purchase Order", "Purchase Receipt", "Purchase Invoice")
private val trade = selling + buying + "Material Request"
private val context = listOf("company", "customer", "supplier", "currency", "conversion_rate", "selling_price_list", "buying_price_list", "price_list_currency", "plc_conversion_rate",
    "transaction_date", "posting_date", "project", "set_warehouse", "is_subcontracted", "ignore_pricing_rule", "is_return", "customer_group", "territory", "order_type", "update_stock", "tax_category")

/** The field that keeps the name of what a link points at, such as `customer_name` next to `customer`. */
fun nameField(fields: List<JSONObject>, link: JSONObject, owner: String): JSONObject? {
    if (link.str("fieldtype") != "Link") return null
    val key = link.str("fieldname")
    val names = mutableListOf(key + "_name", key.replace("_code", "_name"))
    // `production_item` keeps its name in `item_name`, which is only sure when nothing else is an Item.
    // In an Item itself, `item_name` is its own name and not that of `variant_of`.
    if (link.str("options") != owner && fields.count { it.str("fieldtype") == "Link" && it.str("options") == link.str("options") } == 1) names += link.str("options").lowercase().replace(' ', '_') + "_name"
    return names.firstNotNullOfOrNull { n -> fields.firstOrNull { it.str("fieldname") == n && n != key && it.str("fieldtype") in setOf("Data", "Read Only", "Small Text") } }
}

/** Copy what the server suggests into the fields this document has. What it leaves empty belonged to the earlier choice. */
private fun JSONObject.take(values: JSONObject, fields: List<JSONObject>, keep: Set<String> = emptySet()) {
    for (f in fields) {
        val key = f.str("fieldname")
        if (key in keep || !values.has(key)) continue
        val v = values.opt(key)
        if (v !is JSONArray && v !is JSONObject) put(key, v)
    }
}

private fun JSONObject.isEmpty(key: String) = str(key).isBlank() || num(key) == 0.0 && opt(key) is Number

/** Price list, currency, address, taxes and account that belong to a customer or supplier. */
suspend fun FormModel.fillParty(type: String, party: String) {
    if (dt !in selling + buying || doc.str("company").isBlank()) return
    val date = doc.str("posting_date").ifBlank { doc.str("transaction_date") }
    val found = app.get("erpnext.accounts.party.get_party_details", obj("party" to party, "party_type" to type, "company" to doc.str("company"), "posting_date" to date, "doctype" to dt,
        "price_list" to doc.str(if (dt in selling) "selling_price_list" else "buying_price_list"), "currency" to doc.str("currency"))).optJSONObject("message") ?: return
    if (doc.str(type.lowercase()) != party) return
    val lasting = setOf("currency", "price_list_currency", "selling_price_list", "buying_price_list", "language").filter { found.str(it).isBlank() }
    doc.take(found, meta.rows("fields"), setOf(type.lowercase(), "naming_series", "company", "status") + lasting)
    // The tax rows come with the template, so another party's rows never stay behind.
    val taxes = meta.rows("fields").firstOrNull { it.str("fieldname") == "taxes" && it.str("fieldtype") == "Table" }
    if (taxes != null && found.has("taxes_and_charges")) {
        val rows = found.rows("taxes")
        rows.forEachIndexed { i, r -> adopt(r, taxes, i, doc.str("name")) }
        doc.put("taxes", JSONArray(rows))
    }
    rates()
}

/** How the desk narrows the search of a field: a server query and its filters. */
class Narrow(val query: String, val filters: String)

private const val QUERIES = "erpnext.controllers.queries."
private fun rule(vararg r: Any): JSONArray = JSONArray().apply { r.forEach { put(it) } }

/** [row] is the document or table row the field is in, [parent] the document itself. */
fun narrow(dt: String, f: JSONObject, row: JSONObject, parent: JSONObject): Narrow? {
    val target = f.str("options")
    val key = f.str("fieldname")
    val company = parent.str("company")
    val customer = parent.str("customer").ifBlank { parent.str("party_name").takeIf { parent.str("quotation_to") == "Customer" }.orEmpty() }
    val supplier = parent.str("supplier")
    fun query(name: String, vararg filters: Pair<String, Any?>) = Narrow(name, obj(*filters.filter { it.second != "" }.toTypedArray()).toString())
    fun only(vararg filters: Pair<String, Any?>) = query("", *filters)
    /** Company fields are only worth filtering by when the document has a company. */
    fun inCompany(vararg more: Pair<String, Any?>) = if (company.isBlank()) only(*more) else only("company" to company, *more)
    fun linked(query: String, party: Pair<String, String>) = if (party.second.isBlank()) null else query(query, "link_doctype" to party.first, "link_name" to party.second)
    val party = if (customer.isNotBlank()) "Customer" to customer else "Supplier" to supplier
    val own = "company" in key || dt in buying && key in listOf("billing_address", "shipping_address")
    return when (target) {
        "Item" -> when {
            dt in selling -> query(QUERIES + "item_query", "is_sales_item" to 1, "customer" to customer, "has_variants" to 0)
            dt in buying -> query(QUERIES + "item_query", "is_purchase_item" to 1, "supplier" to supplier, "has_variants" to 0)
            dt in setOf("Stock Entry", "Stock Reconciliation", "Work Order", "Pick List", "Quality Inspection") -> query(QUERIES + "item_query", "is_stock_item" to 1)
            dt in setOf("Material Request", "BOM") -> query(QUERIES + "item_query", "has_variants" to 0)
            else -> null
        }
        "Warehouse" -> if (company.isBlank() || dt == "Warehouse") null else Narrow("", rule(rule("Warehouse", "company", "in", rule("", company)), rule("Warehouse", "is_group", "=", 0)).toString())
        "BOM" -> only("is_active" to 1, "docstatus" to 1, "item" to row.str("production_item").ifBlank { row.str("item_code") })
        "Batch" -> if (row.str("item_code").isBlank()) null else query(QUERIES + "get_batch_no", "item_code" to row.str("item_code"), "warehouse" to row.str("s_warehouse").ifBlank { row.str("warehouse") }, "posting_date" to parent.str("posting_date"))
        "UOM" -> if (key == "uom" && row.str("item_code").isNotBlank()) query(QUERIES + "get_item_uom_query", "item_code" to row.str("item_code")) else null
        "Customer", "Supplier" -> if (dt in trade) query(QUERIES + "party_query", "disabled" to 0, "company" to company) else null
        "Employee" -> Narrow(QUERIES + "employee_query", "")
        "Lead" -> Narrow(QUERIES + "lead_query", "")
        "Address" -> linked("frappe.contacts.doctype.address.address.address_query", if (own) "Company" to company else party)
        "Contact" -> linked("frappe.contacts.doctype.contact.contact.contact_query", if (own) "Company" to company else party)
        "Account" -> when (key) {
            "debit_to" -> inCompany("is_group" to 0, "account_type" to "Receivable")
            "credit_to" -> inCompany("is_group" to 0, "account_type" to "Payable")
            "income_account" -> query(QUERIES + "get_income_account", "company" to company)
            "expense_account" -> query(QUERIES + "get_expense_account", "company" to company)
            else -> if (dt == "Account") null else inCompany("is_group" to 0)
        }
        "Cost Center" -> if (dt == "Cost Center") null else inCompany("is_group" to 0)
        "Sales Taxes and Charges Template", "Purchase Taxes and Charges Template" -> inCompany("disabled" to 0)
        "Price List" -> only("enabled" to 1, (if ("buying" in key) "buying" else "selling") to 1)
        else -> null
    }
}

/** Exchange rates. The server works out a rate of its own only where this one is missing. */
suspend fun FormModel.rates() {
    val keys = meta.rows("fields").mapTo(HashSet()) { it.str("fieldname") }
    if (dt !in selling + buying || "conversion_rate" !in keys) return
    val own = app.settled("frappe.client.get_value", obj("doctype" to "Company", "filters" to obj("name" to doc.str("company")).toString(), "fieldname" to "default_currency"))
        .optJSONObject("message")?.str("default_currency").orEmpty().ifBlank { app.defaults.str("currency") }
    if (doc.str("currency").isBlank()) doc.put("currency", own)
    if (doc.str("price_list_currency").isBlank() && "price_list_currency" in keys) doc.put("price_list_currency", doc.str("currency"))
    val date = doc.str("posting_date").ifBlank { doc.str("transaction_date") }
    for ((from, rate) in listOf("currency" to "conversion_rate", "price_list_currency" to "plc_conversion_rate")) if (rate in keys) {
        val money = doc.str(from)
        doc.put(rate, if (money == own || money.isBlank()) 1 else app.get("erpnext.setup.utils.get_exchange_rate", obj("from_currency" to money, "to_currency" to own, "transaction_date" to date)).num("message"))
    }
}

/** Name, unit, price and warehouse of the item in a row. */
suspend fun FormModel.fillItem(row: JSONObject, fields: List<JSONObject>, given: Set<String> = emptySet()) {
    val code = row.str("item_code")
    val keys = fields.mapTo(HashSet()) { it.str("fieldname") }
    if (code.isBlank() || "item_code" !in keys) return
    val quantity = if (row.num("qty") != 0.0) row.num("qty") else 1.0
    val found = if (dt in trade && doc.str("company").isNotBlank()) {
        val ctx = obj("item_code" to code, "doctype" to dt, "child_doctype" to row.str("doctype"), "qty" to quantity)
        for (k in context) if (doc.str(k).isNotBlank()) ctx.put(k, doc.opt(k))
        if (dt == "Quotation") { ctx.put("quotation_to", doc.str("quotation_to")); if (doc.str("quotation_to") == "Customer") ctx.put("customer", doc.str("party_name")) }
        if ("uom" in given) ctx.put("uom", row.str("uom"))
        // v16 calls it ctx, v15 args. The server drops the one it does not know.
        app.get("erpnext.stock.get_item_details.get_item_details", obj("ctx" to ctx.toString(), "args" to ctx.toString())).optJSONObject("message")?.also {
            if (it.num("rate") == 0.0) it.put("rate", rounded(it.num("price_list_rate") * (1 - it.num("discount_percentage") / 100), 6))
        }
    } else app.get("frappe.client.get_value", obj("doctype" to "Item", "filters" to obj("name" to code).toString(), "fieldname" to JSONArray(listOf("item_name", "stock_uom", "description", "item_group")).toString()))
        .optJSONObject("message")?.also { it.put("uom", it.str("stock_uom")).put("conversion_factor", 1) }
    if (found == null || row.str("item_code") != code) return
    val keep = given + "item_code" + listOf("qty", "warehouse", "schedule_date", "delivery_date").filter { !row.isEmpty(it) }
    row.take(found, fields, keep)
    if ("qty" in keys && row.isEmpty("qty")) row.put("qty", 1)
    if ("conversion_factor" in keys && row.isEmpty("conversion_factor")) row.put("conversion_factor", 1)
    if ("schedule_date" in keys && row.isEmpty("schedule_date")) row.put("schedule_date", doc.str("schedule_date").ifBlank { app.today })
    reckon(row, keys)
}

private fun rounded(n: Double, places: Int) = BigDecimal.valueOf(n).setScale(places, RoundingMode.HALF_UP).toDouble()

/** Totals of a row, so it adds up on screen. The server works them out again when it saves. */
fun reckon(row: JSONObject, keys: Set<String>) {
    if ("qty" !in keys) return
    val quantity = row.num("qty")
    for ((rate, amount) in listOf("rate" to "amount", "basic_rate" to "basic_amount")) if (rate in keys && amount in keys) row.put(amount, rounded(quantity * row.num(rate), 2))
    val factor = if (row.isEmpty("conversion_factor")) 1.0 else row.num("conversion_factor")
    for (k in listOf("stock_qty", "transfer_qty")) if (k in keys) row.put(k, quantity * factor)
}

/** The bill of materials of a product, then the materials and operations in it. */
suspend fun FormModel.fillOrder(key: String) {
    if (dt != "Work Order" || !app.writable) return
    if (key == "production_item") {
        val item = doc.str(key)
        val found = app.get("erpnext.manufacturing.doctype.work_order.work_order.get_item_details", obj("item" to item)).optJSONObject("message") ?: return
        if (doc.str(key) != item) return
        doc.put("bom_no", "")
        doc.take(found, meta.rows("fields"), setOf("production_item", "qty", "company"))
    }
    val bom = doc.str("bom_no")
    if (bom.isBlank() || doc.num("qty") <= 0) return
    val filled = app.post("run_doc_method", obj("docs" to doc.toString(), "method" to "get_items_and_operations_from_bom")).rows("docs").firstOrNull() ?: return
    if (doc.str("bom_no") != bom) return
    for (table in listOf("required_items", "operations")) if (filled.rows(table).isNotEmpty()) doc.put(table, filled.optJSONArray(table))
}
