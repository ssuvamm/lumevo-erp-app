package `in`.lumevo.erp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/*
 * What needs doing: a job that is running, tasks for this person, and the screens made for the shop floor.
 */

class Tool(val name: String, val label: String, val icon: String, val tone: String, val needs: List<String>)

val tools = listOf(
    Tool("jobs", "Job cards", "timer", "purple", listOf("Job Card")),
    Tool("orders", "Production", "hammer", "purple", listOf("Work Order")),
    Tool("stock", "Stock check", "package-search", "yellow", listOf("Bin", "Item")),
    Tool("approvals", "Approvals", "circle-check", "green", listOf("Sales Order", "Purchase Order")),
    Tool("people", "Attendance", "fingerprint-pattern", "indigo", listOf("Employee Checkin", "Leave Application", "Expense Claim")),
    Tool("leads", "Leads", "handshake", "pink", listOf("Lead", "CRM Lead", "Opportunity", "CRM Deal"))
)

/** The job this person last touched, if it is still running. */
@Composable
fun runningJob(app: App, entry: Entry): Load<List<JSONObject>>? {
    if (!app.can("read", "Job Card")) return null
    val load = entry.model("running") {
        Load(entry.scope) { saved ->
            app.rows("Job Card", listOf("name", "operation", "item_name", "production_item", "for_quantity", "total_completed_qty", "is_paused", "modified"),
                where("status" to "Work In Progress", "docstatus" to 0, "modified_by" to app.user), limit = 1, saved = saved).filterNot { it.flag("is_paused") }
        }
    }
    // Coming back from a job, it may have been stopped.
    LaunchedEffect(Unit) { if (load.data != null) load.reload() }
    return load
}

@Composable
fun RunningJob(app: App, job: JSONObject) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(erp.deep).clickable(onClickLabel = "Open the job", role = Role.Button) { app.openDoc("Job Card", job.str("name")) }.padding(18.dp, 14.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Live("Job running")
            Txt(job.str("operation").ifBlank { job.str("name") }, Type.heading, Color.White, Modifier.padding(top = 3.dp), 1)
            Txt(job.str("item_name").ifBlank { job.str("production_item") }, Type.small, erp.deepSoft, lines = 1)
        }
        Txt("${neat(job.num("total_completed_qty"))} of ${neat(job.num("for_quantity"))}", Type.strong, Color.White)
        ErpIcon("chevron-right", erp.deepSoft, 20.dp)
    }
}

/** A mint dot and a word, for something that is happening now. Only on the deep colour. */
@Composable
fun Live(text: String, on: Boolean = true) = Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(8.dp).background(if (on) erp.mint else erp.deepSoft, CircleShape))
    Txt(text, Type.smallStrong, if (on) erp.mint else erp.deepSoft)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkScreen(app: App, entry: Entry) {
    val job = runningJob(app, entry)
    val todos = entry.model("todos") {
        Load(entry.scope) { saved ->
            app.rows("ToDo", listOf("name", "description", "reference_type", "reference_name", "date", "priority"), where("allocated_to" to app.user, "status" to "Open"), "date asc", 6, saved)
        }
    }
    LaunchedEffect(Unit) { if (todos.data != null) todos.reload() }
    val mine = tools.filter { t -> t.needs.any { app.can("read", it) } }
    Column(Modifier.fillMaxSize()) {
        RootTitle("Work")
        PullToRefreshBox(todos.busy && todos.data != null, { todos.reload(); job?.reload() }, Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).readable().padding(gutter, 4.dp, gutter, 24.dp)) {
                job?.data?.firstOrNull()?.let { Box(Modifier.padding(bottom = 14.dp)) { RunningJob(app, it) } }
                run {
                    val open = todos.data.orEmpty()
                    Heading("Assigned to you", action = if (open.size > 3) "See all" else "") { app.openList("ToDo", where("allocated_to" to app.user, "status" to "Open")) }
                    if (todos.data != null && open.isEmpty()) Txt("Nothing is waiting for you.", Type.body, erp.faint, Modifier.padding(bottom = 8.dp))
                    else Rows { open.take(3).forEachIndexed { i, t -> if (i > 0) Divider(); TodoRow(app, t) } }
                }
                if (mine.isNotEmpty()) {
                    Heading("Tools", Modifier.padding(top = 18.dp, bottom = 4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (pair in mine.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEach { t -> ToolTile(t, Modifier.weight(1f)) { app.go(Screen.Tool(t.name)) } }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** Large enough for a glove. */
@Composable
private fun ToolTile(t: Tool, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(18.dp)).background(erp.field).clickable(role = Role.Button, onClick = onClick).padding(16.dp, 14.dp)) {
        ErpIcon(t.icon, erp.tone(t.tone).fg, 25.dp)
        Txt(t.label, Type.strong, modifier = Modifier.padding(top = 14.dp), lines = 1, fit = true)
    }
}

@Composable
private fun TodoRow(app: App, t: JSONObject) {
    val ref = t.str("reference_name")
    val (due, urgent) = app.due(t.str("date"))
    Row(Modifier.fillMaxWidth().clickable { if (ref.isNotBlank()) app.openDoc(t.str("reference_type"), ref) else app.openDoc("ToDo", t.str("name")) }.heightIn(min = 60.dp).padding(horizontal = gutter, vertical = 10.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Txt(plain(t.str("description")).ifBlank { ref }.take(140), Type.body, lines = 2)
            val about = listOf(t.str("reference_type"), ref).filter { it.isNotBlank() }.joinToString(" ")
            if (about.isNotBlank()) Txt(about, Type.small, erp.faint, Modifier.padding(top = 1.dp), 1)
        }
        if (due.isNotBlank()) Txt(due, Type.smallStrong, if (urgent) erp.tone("orange").fg else erp.faint, lines = 1)
    }
}
