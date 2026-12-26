package `in`.lumevo.erp

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    lateinit var app: App
        private set
    private var watcher: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Icons.load(applicationContext)
        app = App(this)
        Trouble.tell = app::say
        app.scope.launch(Dispatchers.Default) { Icons.preload() }
        val crashed = Crash.watch(this)
        app.start(savedInstanceState != null, crashed)
        setContent { ErpTheme(app.boot == null || app.stack.lastOrNull()?.screen == Screen.Home) { Root(app) } }
        handle(intent)
        checkUpdates()
    }

    override fun onDestroy() { app.scope.cancel(); super.onDestroy() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: Intent) {
        if (i.getBooleanExtra("alerts", false) && app.boot != null) app.select(Screen.Alerts)
        if (i.action == Intent.ACTION_SEND) {
            val link = Regex("https://\\S+").find(i.getStringExtra(Intent.EXTRA_TEXT).orEmpty())?.value
            i.action = null
            if (link == null) app.say("There is no link in what was shared.") else app.openLink(android.net.Uri.parse(link))
            return
        }
        val uri = i.data ?: return
        i.data = null
        when {
            uri.scheme == "in.lumevo.erp" && uri.host == "oauth" -> app.finishBrowserSignIn(uri)
            uri.scheme == "in.lumevo.erp" && uri.host == "setup" -> if (app.boot == null) app.setup.value = uri
            uri.scheme == "https" -> app.openLink(uri)
        }
    }

    override fun onResume() { super.onResume(); watch() }
    override fun onStop() { app.keep(); super.onStop() }
    override fun onPause() { watcher?.cancel(); super.onPause() }

    /** Keep the unread count current while the app is on screen. */
    fun watch() {
        watcher?.cancel()
        if (app.boot == null || app.demo) return
        val account = app.account
        watcher = app.scope.launch {
            while (isActive) {
                if (!app.demo) withContext(Dispatchers.IO) { account.unread() }?.let { app.unread = it.length(); if (app.offline) app.refreshBoot() }
                val news = withContext(Dispatchers.IO) { Native.invoke("realtime", obj("site" to account.site, "session" to account.read("session"))) }
                // Without a live connection, look again every minute.
                delay(if (news.has("error")) 60_000 else 500)
            }
        }
    }

    // The updater is shared by both distribution flavours and works with a plain activity.
    fun local(op: String, args: JSONObject) = Native.invoke(op, args).optJSONObject("data") ?: JSONObject()
    fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    fun external(address: String) = app.external(address)
    fun openWeb(address: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(address))) }.onFailure { toast("No browser found.") } }

    @Deprecated("The scanner and the camera still report back this way")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(request, result, data)
        app.media.result(request, result, data)
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(request, permissions, results)
        app.media.permission(request, results)
    }
}

private class TabItem(val screen: Screen, val label: String, val icon: String)
private val tabs = listOf(
    TabItem(Screen.Home, "Home", "house"), TabItem(Screen.Work, "Work", "list-checks"),
    TabItem(Screen.Alerts, "Alerts", "bell"), TabItem(Screen.Profile, "Profile", "user")
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Root(app: App) {
    Box(Modifier.fillMaxSize().background(erp.canvas)) {
        if (app.boot == null) SignInScreen(app) else {
            BackHandler { app.back() }
            // In landscape the camera cutout and the system buttons are at the sides.
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal))) {
                Stack(app, Modifier.weight(1f))
                // Typing needs the room more than the tabs do.
                if (app.stack.size <= 1 && !WindowInsets.isImeVisible) TabBar(app)
            }
        }
        SnackbarHost(app.snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding().padding(bottom = 72.dp)) {
            Snackbar(Modifier.padding(horizontal = gutter), shape = RoundedCornerShape(14.dp), containerColor = erp.ink, contentColor = erp.canvas) {
                Txt(it.visuals.message, Type.small, erp.canvas)
            }
        }
        app.media.Dialogs()
    }
}

@Composable
private fun Stack(app: App, modifier: Modifier) {
    val holder = rememberSaveableStateHolder()
    val top = app.stack.lastOrNull() ?: return
    var depth by remember { mutableIntStateOf(app.stack.size) }
    val forward = app.stack.size >= depth
    // A screen keeps its state when it moves between the whole width and a pane, as on rotating.
    val contents = remember { HashMap<Long, @Composable () -> Unit>() }
    fun content(entry: Entry) = contents.getOrPut(entry.id) { movableContentOf { holder.SaveableStateProvider(entry.id) { Show(app, entry) } } }
    // On a wide screen a list stays beside the document chosen from it. Large text needs a wider one.
    val scale = (LocalDensity.current.fontScale * Type.chosen.scale).coerceIn(1f, 1.5f)
    val at = app.stack.indexOfLast { it.screen !is Screen.Doc && it.screen !is Screen.Draft }
    val list = app.stack.getOrNull(at)?.takeIf { it.screen is Screen.Listing && LocalConfiguration.current.screenWidthDp >= 720 * scale }
    if (list != null) Row(modifier) {
        Box(Modifier.width(340.dp * scale)) { content(list)() }
        VerticalDivider(thickness = 1.dp, color = erp.line)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (top !== list) key(top.id) { content(top)() }
            else Box(Modifier.fillMaxSize(), Alignment.Center) { Empty("file-text", "Nothing open", "What you choose in the list opens here.") }
        }
    } else AnimatedContent(top, modifier, contentKey = { it.id }, label = "screen", transitionSpec = {
        val from = if (forward) 1 else -1
        (slideInHorizontally(tween(230)) { it / 7 * from } + fadeIn(tween(180))) togetherWith fadeOut(tween(110))
    }) { entry ->
        // Bottom insets belong to the tab bar on the four main screens.
        val root = app.stack.size <= 1
        Box(if (root) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier) { content(entry)() }
    }
    LaunchedEffect(app.stack.size) { depth = app.stack.size; contents.keys.retainAll(app.stack.mapTo(HashSet()) { it.id }) }
}

@Composable
private fun Show(app: App, entry: Entry) = when (val s = entry.screen) {
    Screen.Home -> HomeScreen(app, entry)
    Screen.Work -> WorkScreen(app, entry)
    Screen.Search -> SearchScreen(app, entry)
    Screen.Alerts -> AlertsScreen(app, entry)
    Screen.Profile -> ProfileScreen(app)
    Screen.Drafts -> DraftsScreen(app, entry)
    is Screen.Module -> ModuleScreen(app, entry, s.name)
    is Screen.Workspace -> WorkspaceScreen(app, entry, s.name)
    is Screen.Listing -> ListScreen(app, entry, s.dt, JSONArray(s.filters))
    is Screen.Doc -> FormScreen(app, entry, s.dt, s.name, null)
    is Screen.Draft -> FormScreen(app, entry, s.dt, "", JSONObject(s.initial))
    is Screen.Report -> ReportScreen(app, entry, s.name, JSONObject(s.filters))
    is Screen.Dashboard -> DashboardScreen(app, entry, s.name)
    is Screen.Tool -> ToolScreen(app, entry, s.name)
}

@Composable
private fun TabBar(app: App) {
    Column(Modifier.background(erp.card)) {
        HorizontalDivider(thickness = 1.dp, color = erp.line)
        Row(Modifier.fillMaxWidth().navigationBarsPadding().height(62.dp)) {
            for (t in tabs) {
                val on = app.tab == t.screen
                Column(
                    Modifier.weight(1f).fillMaxHeight().selectable(on, remember { MutableInteractionSource() }, null, role = Role.Tab) { app.select(t.screen) },
                    Arrangement.Center, Alignment.CenterHorizontally
                ) {
                    Box {
                        val back = if (on) Modifier.background(erp.chosen, CircleShape) else Modifier
                        Box(back.padding(horizontal = 18.dp, vertical = 4.dp)) { ErpIcon(t.icon, if (on) erp.accent else erp.faint, 22.dp) }
                        if (t.screen == Screen.Alerts && app.unread > 0) {
                            val count = if (app.unread > 99) "99+" else app.unread.toString()
                            val red = erp.tone("red")
                            Txt(count, Type.tiny, red.bg, Modifier.align(Alignment.TopEnd).offset(x = 9.dp, y = (-5).dp).background(erp.card, CircleShape).padding(2.dp).background(red.fg, CircleShape).padding(horizontal = 5.dp))
                        }
                    }
                    Txt(t.label, Type.tiny, if (on) erp.ink else erp.faint, Modifier.padding(top = 3.dp))
                }
            }
        }
    }
}
