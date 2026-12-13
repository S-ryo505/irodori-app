package jp.irodori.family

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    val speakReq = MutableStateFlow<String?>(null)
    /** ほかのアプリの「共有」から届いたURL・文章・画像 */
    val shareReq = MutableStateFlow<Wish?>(null)
    /** 通知などから開くタブ */
    val tabReq = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(this)
        Sync.start(this)
        Speaker.init(this)
        Notifier.channel(this)
        Notifier.schedule(this)
        Reminders.schedule(this)
        Mimamori.ensure(this)
        enableEdgeToEdge()
        handle(intent)
        setContent { IrodoriTheme { App(this) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        Repo.appVisible = true
        Repo.ensureLessons()
        lifecycleScope.launch { Wx.refresh(this@MainActivity, false) }
    }

    override fun onPause() {
        super.onPause()
        Repo.appVisible = false
        Repo.flushSettings()
        Widgets.refresh(this)
    }

    private fun handle(i: Intent?) {
        i?.getStringExtra("speak")?.let { speakReq.value = it }
        i?.getStringExtra("tab")?.let { tabReq.value = it }
        if (i?.action == Intent.ACTION_SEND) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            val subject = i.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
            val url = firstUrl(text)
            val rest = text.replace(url, "").trim()
            @Suppress("DEPRECATION")
            val stream: android.net.Uri? = if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)
            val img = stream?.let { compressUri(this, it, 800, 65) }
            val title = subject.ifBlank { rest.lineSequence().firstOrNull()?.take(40) ?: "" }
            val viewer = Repo.settings.value.viewer
            shareReq.value = Wish(uid(), title = title, url = url, memo = if (rest == title) "" else rest, images = listOfNotNull(img),
                by = if (viewer != "all") viewer else "", kind = if (url.contains("maps") || url.contains("goo.gl")) "go" else "do", createdAt = System.currentTimeMillis())
        }
    }
}

@Composable
fun App(act: MainActivity) {
    val d by Repo.data.collectAsState()
    val s by Repo.settings.collectAsState()
    val w by Repo.weather.collectAsState()
    val pt by Repo.privateTodos.collectAsState()
    val q = remember(d, s, w, pt) { Q(d, s, w, pt) }
    var tab by rememberSaveable { mutableStateOf(if (s.startView == "home") "home" else "cal") }
    var mode by rememberSaveable { mutableStateOf(if (s.startView in listOf("month", "week", "day")) s.startView else "month") }
    var cursor by rememberSaveable { mutableStateOf(initCursor(mode)) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var mapFocus by remember { mutableStateOf<MapFocus?>(null) }
    val tabReq by act.tabReq.collectAsState()
    LaunchedEffect(tabReq) { tabReq?.let { tab = it; act.tabReq.value = null } }
    val speakReq by act.speakReq.collectAsState()
    val shareReq by act.shareReq.collectAsState()
    LaunchedEffect(shareReq) { shareReq?.let { tab = "wish"; sheet = Sheet.WishEd(it, true); act.shareReq.value = null } }

    LaunchedEffect(speakReq) {
        speakReq?.let { tab = "home"; Speaker.speak(Repo.q().let { qq -> qq.talk(qq.talkMember(), it == "tomorrow") }); act.speakReq.value = null }
    }
    val open: (Sheet) -> Unit = { sh ->
        if (sh is Sheet.GoDay) { cursor = sh.ds; mode = "day"; tab = "cal"; sheet = null }
        else if (sh is Sheet.GoTab) { tab = sh.tab; sheet = null }
        else if (sh is Sheet.GoMap) { mapFocus = sh.f; tab = "map"; sheet = null } else sheet = sh
    }

    Scaffold(
        containerColor = P.paper,
        topBar = {
            Row(Modifier.fillMaxWidth().background(P.paper).statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (tab == "cal") {
                    IconButton(onClick = { cursor = moveCursor(mode, cursor, -1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "前へ", tint = P.sub) }
                    val c = parseD(cursor)
                    Row(Modifier.clickable { cursor = initCursor(mode) }.padding(4.dp), verticalAlignment = Alignment.Bottom) {
                        T("${c.year}年", 17.sp, bold = true); T("${c.monthValue}", 24.sp, bold = true); T("月", 17.sp, bold = true)
                    }
                    IconButton(onClick = { cursor = moveCursor(mode, cursor, 1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "次へ", tint = P.sub) }
                } else {
                    androidx.compose.foundation.Image(painterResource(R.drawable.logo), null, Modifier.size(30.dp))
                    Spacer(Modifier.width(6.dp))
                    T("カゾスケ", 19.sp, bold = true); Spacer(Modifier.width(8.dp))
                    T(mapOf("home" to "ホーム", "wish" to "やりたい", "imp" to "とりこみ", "list" to "リスト", "set" to "設定", "map" to "みまもり")[tab] ?: "", 13.sp, P.sub)
                }
                Spacer(Modifier.weight(1f))
                // みまもり(地図)はどのタブからも開ける
                Box(Modifier.clip(CircleShape).background(if (tab == "map") P.tintT else P.card).clickable { mapFocus = null; tab = if (tab == "map") "home" else "map" }
                    .padding(horizontal = 10.dp, vertical = 7.dp)) { T("📍みまもり", 12.sp, if (tab == "map") P.teal else P.ink, true) }
                Spacer(Modifier.width(6.dp))
                val v = q.member(q.viewer)
                Row(Modifier.clip(CircleShape).background(P.card).clickable { sheet = Sheet.Viewer }.padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (v != null) { Avatar(v, 28.dp); Spacer(Modifier.width(6.dp)); T(v.name, 13.sp, bold = true) }
                    else { q.members.forEach { Avatar(it, 22.dp); Spacer(Modifier.width(2.dp)) }; Spacer(Modifier.width(4.dp)); T("全員", 12.sp, bold = true) }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = P.card) {
                listOf(Triple("cal", "予定", Icons.Filled.DateRange), Triple("home", "ホーム", Icons.Filled.Home), Triple("wish", "やりたい", Icons.Filled.Favorite),
                    Triple("list", "リスト", Icons.Filled.ShoppingCart), Triple("imp", "とりこみ", Icons.Filled.Create), Triple("set", "設定", Icons.Filled.Settings)).forEach { (k, n, ic) ->
                    NavigationBarItem(selected = tab == k, onClick = { tab = k }, icon = { Icon(ic, n) }, label = { Text(n, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = P.rasp, selectedTextColor = P.rasp, indicatorColor = P.tintR, unselectedIconColor = P.sub, unselectedTextColor = P.sub))
                }
            }
        },
        floatingActionButton = {
            if (tab == "cal" || tab == "home") FloatingActionButton(onClick = { sheet = Sheet.Edit(newEvent(q, if (tab == "cal") cursor else todayStr()), true) },
                containerColor = P.orange, contentColor = Color.White, shape = CircleShape) { Icon(Icons.Filled.Add, "予定を追加") }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            // この端末が位置を共有している間は、いつも見えるところに出す
            if (s.locOn && s.locOwner.isNotBlank()) Row(Modifier.fillMaxWidth().background(P.tintT).padding(horizontal = 12.dp, vertical = 3.dp)) {
                T("📍 みまもり中：${q.member(s.locOwner)?.name ?: ""}の位置を家族に共有しています", 11.5.sp, P.teal, true)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                "cal" -> CalendarScreen(q, mode, { mode = it }, cursor, { cursor = it }, open)
                "home" -> TodayScreen(q, open)
                "imp" -> ImportScreen(q, open)
                "list" -> ListScreen(q, open)
                "wish" -> WishScreen(q, open)
                "map" -> MimamoriScreen(q, mapFocus) { mapFocus = null }
                else -> SettingsScreen(q)
            }
            }
        }
    }
    sheet?.let { sh -> SheetHost(q, sh, close = { sheet = null }, open = open) }
}
