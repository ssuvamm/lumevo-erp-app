package `in`.lumevo.erp

import android.content.Intent
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class ErpError(val kind: String, message: String) : Exception(message)

sealed interface Screen {
    data object Home : Screen
    data object Work : Screen
    data object Search : Screen
    data object Alerts : Screen
    data object Profile : Screen
    data object Drafts : Screen
    data class Module(val name: String) : Screen
    data class Workspace(val name: String) : Screen
    data class Listing(val dt: String, val filters: String = "[]") : Screen
    data class Doc(val dt: String, val name: String) : Screen
    /** A document that is not saved yet, with whatever values it starts with. */
    data class Draft(val dt: String, val initial: String = "{}") : Screen
    data class Report(val name: String, val filters: String = "{}") : Screen
    data class Dashboard(val name: String) : Screen
    /** One of the shop floor and people screens made by hand. */
    data class Tool(val name: String) : Screen
}

/** Last resort for background work: an answer nobody expected becomes a message, not a crash. */
object Trouble {
    var tell: (String) -> Unit = {}
    val guard = CoroutineExceptionHandler { _, e ->
        if (BuildConfig.DEBUG) android.util.Log.e("erp", "Unexpected", e)
        tell(sentence)
    }
    const val sentence = "Something in the answer was not as expected. Try again."
}

fun Exception.readable(): ErpError {
    if (this !is ErpError && BuildConfig.DEBUG) android.util.Log.w("erp", "Unexpected", this)
    return this as? ErpError ?: ErpError("client", Trouble.sentence)
}

/** A place in the back stack. Its state lives here, so going back finds the screen as it was left. */
class Entry(val screen: Screen) {
    val id = next++
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + Trouble.guard)
    private val models = HashMap<String, Any>()
    /** Typed before Android closed the app, and not saved. */
    var unsaved: JSONObject? = null
    val form get() = models["form"] as? FormModel
    val list get() = models["list"] as? ListModel

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> model(key: String, make: () -> T): T = models.getOrPut(key, make) as T

    companion object { private var next = 0L }
}

/** Data that shows the saved copy at once and replaces it when the server answers. */
class Load<T : Any>(private val scope: CoroutineScope, private val fetch: suspend (saved: Boolean) -> T) {
    var data by mutableStateOf<T?>(null)
    var error by mutableStateOf<ErpError?>(null)
    var busy by mutableStateOf(false)
    private var job: Job? = null

    init { reload(true) }

    fun reload(saved: Boolean = false) {
        job?.cancel()
        busy = true
        error = null
        job = scope.launch {
            if (saved) try { data = fetch(true) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Nothing usable saved. The server copy follows. */ }
            try { data = fetch(false) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                error = e.readable()
                if (BuildConfig.DEBUG) android.util.Log.w("erp", "${error?.kind}", if (e is ErpError) null else e)
            }
            busy = false
        }
    }
}

/** What every screen shares: the account, the signed-in user, navigation and server calls. */
class App(val activity: MainActivity) {
    val account = Account(activity.applicationContext)
    val media = Media(this)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + Trouble.guard)
    val snack = SnackbarHostState()
    var demo by mutableStateOf(false)
        private set
    var boot by mutableStateOf<JSONObject?>(null)
        private set
    var offline by mutableStateOf(false)
    var unread by mutableIntStateOf(0)
    var writes by mutableStateOf(account.writable)
        private set
    val stack = mutableStateListOf<Entry>()
    var tab by mutableStateOf<Screen>(Screen.Home)
        private set
    var recents by mutableStateOf(emptyList<JSONObject>())
        private set
    private val metas = HashMap<String, JSONObject>()
    private var pendingLink: Uri? = null
    /** A setup link opened before signing in. */
    val setup = mutableStateOf<Uri?>(null)
    /** Item the stock check opens with. */
    var stockItem = ""

    val site get() = if (demo) "https://sample.invalid" else account.site
    val host get() = Uri.parse(site).authority.orEmpty()
    val user get() = boot?.str("user").orEmpty()
    val writable get() = demo || writes
    val defaults get() = boot?.optJSONObject("defaults") ?: JSONObject()

    /** The parts of the profile that form rules and formatting need. The whole of it is large. */
    var lite = JSONObject()
        private set

    // Coming back ---------------------------------------------------------------------------------

    /** Android may close an app in the background at any time. What was open, and above all what was typed, is kept. */
    fun keep() {
        if (demo || boot == null) return
        val open = JSONArray()
        for (e in stack) {
            val (kind, a, b) = when (val s = e.screen) {
                is Screen.Module -> Triple("Module", s.name, "")
                is Screen.Workspace -> Triple("Workspace", s.name, "")
                is Screen.Listing -> Triple("Listing", s.dt, s.filters)
                is Screen.Doc -> Triple("Doc", s.dt, s.name)
                is Screen.Draft -> Triple("Draft", s.dt, s.initial)
                is Screen.Report -> Triple("Report", s.name, s.filters)
                is Screen.Dashboard -> Triple("Dashboard", s.name, "")
                is Screen.Tool -> Triple("Tool", s.name, "")
                else -> continue
            }
            open.put(obj("kind" to kind, "a" to a, "b" to b, "doc" to (e.unsaved ?: e.form?.takeIf { it.dirty }?.doc)))
        }
        // Encrypted like the session, because it can hold anything that was being written.
        if (open.length() == 0) account.prefs.edit().remove("open").apply()
        else runCatching { account.seal("open", obj("who" to account.identity, "screens" to open)) }
    }

    private fun comeBack(whole: Boolean) {
        val kept = account.read("open") ?: return
        account.prefs.edit().remove("open").apply()
        if (kept.str("who") != account.identity) return
        val screens = kept.rows("screens").filter { whole || it.optJSONObject("doc") != null }
        for (k in screens) {
            go(when (k.str("kind")) {
                "Module" -> Screen.Module(k.str("a")); "Workspace" -> Screen.Workspace(k.str("a")); "Listing" -> Screen.Listing(k.str("a"), k.str("b"))
                "Doc" -> Screen.Doc(k.str("a"), k.str("b")); "Draft" -> Screen.Draft(k.str("a"), k.str("b")); "Report" -> Screen.Report(k.str("a"), k.str("b"))
                "Dashboard" -> Screen.Dashboard(k.str("a")); "Tool" -> Screen.Tool(k.str("a")); else -> continue
            })
            stack.last().unsaved = k.optJSONObject("doc")
        }
        if (screens.any { it.optJSONObject("doc") != null }) say("What you had not saved is still here.")
    }

    // Accounts ------------------------------------------------------------------------------------

    fun start(restored: Boolean = false, crashed: Boolean = false) {
        val saved = account.read("boot")
        if (saved != null && saved.str("user") == account.user && account.prefs.contains("session")) {
            signedIn(saved)
            // After a crash, opening the same screens could crash again. Only what was typed comes back.
            comeBack(restored && !crashed)
            scope.launch { refreshBoot() }
        }
    }

    private fun signedIn(profile: JSONObject) {
        lite = JSONObject()
        for (key in listOf("user", "roles", "defaults", "formats", "time_zone")) lite.put(key, profile.opt(key))
        rights.clear()
        boot = profile
        writes = account.writable
        if (!demo) account.rememberClient()
        recents = if (demo) Sample.recents() else account.read("recent")?.rows("docs").orEmpty()
        if (stack.isEmpty()) go(Screen.Home)
        pendingLink?.let { pendingLink = null; openLink(it) }
    }

    /** After a sign-in. The same person comes back to the screen where the session ran out. */
    fun entered(profile: JSONObject, previous: String) {
        if (previous != account.identity) { closeAll(); metas.clear() }
        signedIn(profile)
        SyncWorker.schedule(activity)
        activity.watch()
    }

    fun openSample() {
        closeAll()
        metas.clear()
        offline = false
        unread = 2
        demo = true
        Sample.reset()
        signedIn(Sample.boot())
    }

    suspend fun refreshBoot() {
        if (demo) return
        try { signedIn(call("boot") as JSONObject) } catch (e: ErpError) { if (e.kind != "offline" && e.kind != "auth_expired") say(e.message.orEmpty()) }
    }

    fun signOut() {
        closeAll()
        metas.clear()
        boot = null
        offline = false
        unread = 0
        // Leaving the sample returns to the account that was signed in, if there was one.
        if (demo) { demo = false; start(); return }
        scope.launch { withContext(Dispatchers.IO) { account.forget() } }
    }

    fun allowWrites(on: Boolean) {
        account.prefs.edit().putBoolean("writes", on).apply()
        writes = account.writable
    }

    /** Asked for every row on screen, so the lists of the profile become sets once. */
    private val rights = HashMap<String, Set<String>>()
    fun can(right: String, dt: String) = user == "Administrator" || dt in rights.getOrPut(right) { boot?.list("can_$right")?.toHashSet() ?: emptySet() }

    // Navigation ----------------------------------------------------------------------------------

    fun go(screen: Screen) { stack.add(Entry(screen)) }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex).scope.cancel()
        else if (tab != Screen.Home) select(Screen.Home)
        else activity.moveTaskToBack(true)
    }

    fun select(root: Screen) {
        if (tab == root && stack.size == 1) return
        closeAll()
        tab = root
        go(root)
    }

    /** Swap the top screen, for example a saved draft for its document. */
    fun replace(screen: Screen) {
        val old = stack.lastOrNull()
        go(screen)
        if (old != null) { stack.remove(old); old.scope.cancel() }
    }

    /** Close what was opened from a screen still in sight beside it. Never at the cost of unsaved typing. */
    fun closeAbove(entry: Entry): Boolean {
        val at = stack.indexOf(entry)
        if (stack.drop(at + 1).any { it.unsaved != null || it.form?.dirty == true }) { say("Save or discard your changes first."); return false }
        while (stack.lastIndex > at) back()
        return true
    }

    /** Lists still open show what was added or removed since they were read. */
    fun changed(dt: String) = stack.forEach { e -> e.list?.takeIf { it.dt == dt }?.let { it.reload(keep = it.rows.size) } }

    /** Documents open while something was done to them from a list. Unsaved typing is left alone. */
    fun reread(dt: String, names: Set<String>, deleted: Boolean) {
        for (e in stack.toList()) {
            val s = e.screen as? Screen.Doc ?: continue
            if (s.dt != dt || s.name !in names || e.unsaved != null || e.form?.dirty == true) continue
            if (deleted) { stack.remove(e); e.scope.cancel() } else e.form?.load()
        }
    }

    private fun closeAll() {
        stack.forEach { it.scope.cancel() }
        stack.clear()
        tab = Screen.Home
    }

    fun openDoc(dt: String, name: String) {
        when (dt) {
            "Report" -> go(Screen.Report(name))
            "Dashboard" -> go(Screen.Dashboard(name))
            "Workspace" -> go(Screen.Workspace(name))
            else -> go(Screen.Doc(dt, name))
        }
    }

    fun isSingle(dt: String) = dt in rights.getOrPut("singles") { boot?.list("singles")?.toHashSet() ?: emptySet() }

    fun openList(dt: String, filters: JSONArray = JSONArray()) =
        if (isSingle(dt)) openDoc(dt, dt) else go(Screen.Listing(dt, filters.toString()))

    fun create(dt: String, values: JSONObject = JSONObject()) = go(Screen.Draft(dt, values.toString()))

    /** Follow a sidebar target, in the shape the Rust core gives it. */
    fun open(target: JSONObject?) {
        target ?: return
        if (target.has("Web")) return desk(target.str("Web"))
        val r = target.opt("Screen")
        if (r !is JSONObject) { if (r == "Home") select(Screen.Home); return }
        when {
            r.has("List") -> r.getJSONObject("List").let { list ->
                val filters = JSONArray()
                list.rows("filters").forEach { filters.put(JSONArray().put(it.opt("field")).put(it.opt("op")).put(it.opt("value"))) }
                openList(list.str("doctype"), filters)
            }
            r.has("Form") -> r.getJSONObject("Form").let { openDoc(it.str("doctype"), it.str("name")) }
            r.has("New") -> create((r.opt("New") as? JSONObject)?.str("doctype") ?: r.str("New"))
            r.has("Report") -> go(Screen.Report(r.str("Report")))
            r.has("Dashboard") -> go(Screen.Dashboard(r.str("Dashboard")))
            r.has("Workspace") -> go(Screen.Workspace(r.str("Workspace")))
        }
    }

    fun openLink(uri: Uri) {
        val profile = boot
        if (profile == null) { pendingLink = uri; return }
        scope.launch {
            val route = runCatching { rust("route", obj("url" to uri.toString(), "site" to site, "boot" to profile)) }.getOrNull()?.opt("route")
            if (route == null || route == JSONObject.NULL) say("This link is not for the site you are signed in to.")
            else open(obj("Screen" to route))
        }
    }

    fun desk(path: String) {
        val url = if (path.startsWith("/")) site + path else path
        if (url.startsWith("https://")) external(url) else say("This link cannot be opened.")
    }

    fun deskPath(dt: String, name: String) = "/desk/" + enc(dt.lowercase(Locale.ROOT).replace(' ', '-')) + if (name.isBlank()) "" else "/" + enc(name)

    fun external(address: String) {
        if (demo) return say("Links are off in the sample.")
        val uri = Uri.parse(address)
        if (uri.scheme !in setOf("https", "tel", "mailto")) return say("This link cannot be opened.")
        runCatching { activity.startActivity(Intent(if (uri.scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW, uri)) }
            .onFailure { say("No app on this phone can open that.") }
    }

    fun remember(dt: String, name: String, title: String) {
        val docs = listOf(obj("dt" to dt, "name" to name, "title" to title)) + recents.filterNot { it.str("dt") == dt && it.str("name") == name }
        recents = docs.take(20)
        if (demo) return
        val list = JSONArray(recents)
        scope.launch(Dispatchers.IO) { runCatching { account.seal("recent", obj("docs" to list)) } }
    }

    // Messages ------------------------------------------------------------------------------------

    fun say(message: String) {
        scope.launch { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(message) }
    }

    /** Run something that changes or fetches data and tell the user if it fails. */
    fun run(scope: CoroutineScope, onDone: (Boolean) -> Unit = {}, block: suspend () -> Unit) {
        launch(scope, onDone, { say(it.message.orEmpty()) }, block)
    }

    fun launch(scope: CoroutineScope, onDone: (Boolean) -> Unit, onError: (ErpError) -> Unit, block: suspend () -> Unit) {
        scope.launch {
            val ok = try { block(); true } catch (e: CancellationException) { throw e } catch (e: Exception) { onError(e.readable()); false }
            onDone(ok)
        }
    }

    // Server --------------------------------------------------------------------------------------

    /** Pure work in the Rust core: rules, formatting, parsing. Never touches the network. */
    suspend fun rust(op: String, args: JSONObject): JSONObject = pure(op, args) as? JSONObject ?: JSONObject()

    /** The engine keeps form definitions it has parsed, so they are named here and sent only if it lost them. */
    private suspend fun pure(op: String, args: JSONObject): Any {
        val definition = args.optJSONObject("meta")
        val key = (definition?.optJSONObject("meta") ?: definition)?.str("__ref").orEmpty()
        if (key.isBlank()) return withContext(Dispatchers.Default) { answer(Native.invoke(op, args)) }
        args.remove("meta")
        args.put("meta_ref", key)
        return try { withContext(Dispatchers.Default) { answer(Native.invoke(op, args)) } } catch (e: ErpError) {
            if (e.kind != "not_found") throw e
            args.remove("meta_ref")
            args.put("meta", definition)
            withContext(Dispatchers.Default) { answer(Native.invoke(op, args)) }
        }
    }

    suspend fun rustRows(args: JSONObject): List<JSONObject> = (pure("rows", args) as? JSONArray).objects()

    private fun answer(result: JSONObject): Any {
        result.optJSONObject("error")?.let { throw ErpError(it.str("kind"), it.str("message").ifBlank { "Please try again." }) }
        return result.opt("data") ?: JSONObject.NULL
    }

    suspend fun call(op: String, args: JSONObject = JSONObject()): Any {
        val identity = account.identity
        val sample = demo
        val result = withContext(Dispatchers.IO) { if (sample) Sample.reply(activity, op, args) else account.invoke(op, args, identity) }
        val error = result.optJSONObject("error")
        if (error?.str("kind") == "auth_expired" && !sample && op !in setOf("password", "otp", "oauth_finish")) boot = null
        if (!args.has("cache")) {
            if (result.optBoolean("cached") || error?.str("kind") == "offline") offline = true
            else if (error == null && op in setOf("request", "boot", "save")) { if (offline && writable && !sample) scope.launch { sendWaiting() }; offline = false }
        }
        return answer(result)
    }

    suspend fun request(method: String, path: String, params: JSONObject, saved: Boolean = false): JSONObject {
        val args = obj("method" to method, "path" to path, "params" to params)
        if (saved) args.put("cache", "only")
        return call("request", args) as? JSONObject ?: JSONObject()
    }

    /** Read a whitelisted method. GET never changes anything: Frappe rolls it back. */
    suspend fun get(method: String, params: JSONObject = JSONObject(), saved: Boolean = false) = request("GET", "/api/method/$method", params, saved)

    /** For answers that practically never change: the saved copy will do, and the server is asked only without one. */
    suspend fun settled(method: String, params: JSONObject): JSONObject = try { get(method, params, true) } catch (_: ErpError) { get(method, params) }

    suspend fun post(method: String, params: JSONObject) = request("POST", "/api/method/$method", params)

    suspend fun rows(dt: String, fields: List<String>, filters: JSONArray, order: String = "modified desc", limit: Int = 20, saved: Boolean = false) =
        get("frappe.client.get_list", obj("doctype" to dt, "fields" to JSONArray(fields).toString(), "filters" to filters.toString(),
            "order_by" to order, "limit_page_length" to limit), saved).rows("message")

    suspend fun record(dt: String, name: String, saved: Boolean = false): JSONObject {
        val path = enc(dt) + "/" + enc(name)
        val doc = try { request("GET", "/api/v2/document/$path", JSONObject(), saved) } catch (e: ErpError) {
            // Older sites do not have the v2 address.
            if (e.kind != "not_found") throw e
            request("GET", "/api/resource/$path", JSONObject(), saved)
        }
        return doc.optJSONObject("data") ?: throw ErpError("not_found", "$dt $name was not found.")
    }

    suspend fun meta(dt: String, saved: Boolean = false): JSONObject {
        metas[dt]?.let { return it }
        val raw = get("frappe.desk.form.load.getdoctype", obj("doctype" to dt), saved)
        return rust("meta", obj("response" to raw, "doctype" to dt)).also { if (!saved) metas[dt] = it }
    }

    suspend fun save(doc: JSONObject, action: String = "Save"): JSONObject? {
        val saved = call("save", obj("doc" to doc, "action" to action)) as? JSONObject
        if (saved?.flag("queued") == true) { say("Saved on this phone. It will be sent when you are online."); return null }
        if (saved == null || saved.str("name").isBlank()) throw ErpError("server", "The server did not confirm this. Check the list before trying again.")
        return saved
    }

    // Saved without a connection ------------------------------------------------------------------

    /** Send what was saved offline. On its own account it only speaks when something was sent. */
    suspend fun sendWaiting(asked: Boolean = false) {
        val done = try { call("sync") as? JSONObject } catch (e: ErpError) { if (asked) throw e else null } ?: return
        val sent = done.optInt("synced")
        val issues = done.list("issues").size
        if (sent + issues > 0) say(listOfNotNull("$sent saved on the server".takeIf { sent > 0 }, "$issues need a look in Profile".takeIf { issues > 0 }).joinToString(", ") + ".")
    }

    /** Go on with a waiting document. It leaves the queue, and the form keeps it as unsaved work. */
    suspend fun reopen(item: JSONObject, overNewest: Boolean) {
        val doc = call("queued", obj("id" to item.opt("id"))) as? JSONObject ?: return
        val dt = item.str("doctype")
        // Frappe refuses a save over a newer copy. The user has just decided to do exactly that.
        if (overNewest) doc.put("modified", record(dt, item.str("name")).opt("modified"))
        go(if (doc.flag("__islocal")) Screen.Draft(dt) else Screen.Doc(dt, item.str("name")))
        stack.last().unsaved = doc
        call("discard", obj("id" to item.opt("id")))
    }

    // Site time -----------------------------------------------------------------------------------

    private val zone get() = runCatching { ZoneId.of(boot?.str("time_zone").orEmpty()) }.getOrDefault(ZoneId.systemDefault())
    val now: String get() = LocalDateTime.now(zone).format(stamp)
    val today: String get() = now.take(10)

    /** Seconds since a site timestamp. */
    fun since(time: String): Long = parse(time)?.let { Duration.between(it, LocalDateTime.now(zone)).seconds } ?: 0

    fun ago(time: String): String {
        val at = parse(time) ?: return ""
        val s = since(time)
        return when {
            s < 60 -> "now"
            s < 3600 -> "${s / 60}m"
            s < 86400 -> "${s / 3600}h"
            s < 7 * 86400 -> "${s / 86400}d"
            else -> at.format(DateTimeFormatter.ofPattern(if (at.year == LocalDate.now(zone).year) "d MMM" else "MMM yyyy", Locale.ENGLISH))
        }
    }

    /** The same as a phrase of its own: "40m ago". */
    fun agoWords(time: String): String = ago(time).let { if (it == "now") "just now" else if (it.length < 4 && it.isNotBlank() && it.last() in "mhd") "$it ago" else it }

    /** The icon and colour the sidebars give a kind of document, so it looks the same everywhere. */
    fun look(dt: String): Pair<String, String> = icons[dt] ?: ("file-text" to "gray")
    private val icons by androidx.compose.runtime.derivedStateOf {
        val out = HashMap<String, Pair<String, String>>()
        for (s in boot?.rows("spaces").orEmpty()) for (i in s.items()) if (i.kind == "List" && i.dt.isNotBlank()) out.putIfAbsent(i.dt, i.icon.ifBlank { "file-text" } to moduleTone(s.str("name")))
        out
    }

    /** A due date in words, and whether it needs attention. */
    fun due(date: String): Pair<String, Boolean> {
        val d = runCatching { LocalDate.parse(date.take(10)) }.getOrNull() ?: return "" to false
        val days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(today), d)
        return when {
            days < 0 -> (if (days == -1L) "Yesterday" else "${-days} days late") to true
            days == 0L -> "Today" to true
            days == 1L -> "Tomorrow" to false
            else -> d.format(DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)) to false
        }
    }

    // How the app looks belongs to the phone, not to an account, so signing out keeps it.
    private val looks = activity.getSharedPreferences("look", android.content.Context.MODE_PRIVATE)
    init { TextSize.entries.firstOrNull { it.name == looks.getString("text", "") }?.let(Type::choose); Shade.entries.firstOrNull { it.name == looks.getString("shade", "") }?.let { Shade.chosen = it } }
    fun chooseShade(shade: Shade) { Shade.chosen = shade; looks.edit().putString("shade", shade.name).apply() }
    fun chooseText(size: TextSize) { Type.choose(size); looks.edit().putString("text", size.name).apply() }

    /** Names of employees seen so far. Job cards keep only their numbers. */
    val people = androidx.compose.runtime.mutableStateMapOf<String, String>()

    val units = androidx.compose.runtime.mutableStateMapOf<String, String>()

    suspend fun learn(employees: Collection<String>) {
        val unknown = employees.filter { it.isNotBlank() && it !in people }.distinct()
        if (unknown.isEmpty() || !can("read", "Employee")) return
        for (e in rows("Employee", listOf("name", "employee_name"), JSONArray().put(JSONArray().put("name").put("in").put(JSONArray(unknown))), limit = unknown.size, saved = false)) people[e.str("name")] = e.str("employee_name")
    }

    /** How the site writes a currency. */
    fun symbol(code: String): String {
        val formats = boot?.optJSONObject("formats") ?: JSONObject()
        val money = code.ifBlank { formats.str("currency") }
        return formats.optJSONObject("symbols")?.str(money).orEmpty().ifBlank { money }
    }

    /** A day as people say it: "20 Dec", with the year only when it is another one. */
    fun day(date: String): String {
        val d = runCatching { LocalDate.parse(date.take(10)) }.getOrNull() ?: return ""
        return d.format(DateTimeFormatter.ofPattern(if (d.year == LocalDate.now(zone).year) "d MMM" else "d MMM yyyy", Locale.ENGLISH)).replace(' ', '\u00A0')
    }

    private fun parse(time: String) = runCatching { LocalDateTime.parse(time.take(19).replace(' ', 'T')) }.getOrNull()

    companion object { private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT) }
}

/** Whole amounts without their empty cents, for places that are only scanned. */
fun round(amount: String): String = if (amount.endsWith(".00") || amount.endsWith(",00")) amount.dropLast(3) else amount

fun plain(html: String): String =
    if ('<' in html || '&' in html) android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_COMPACT).toString().trim() else html.trim()
