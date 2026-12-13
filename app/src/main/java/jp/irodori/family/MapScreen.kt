package jp.irodori.family

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.time.Instant
import java.time.ZoneId

/** 予定の詳細から「地図で見る」で開いたときの絞り込み */
data class MapFocus(val date: String, val from: Long? = null, val to: Long? = null, val members: List<String> = emptyList(), val label: String = "")

data class Pin(val la: Double, val lo: Double, val color: String, val name: String)
data class Line(val pts: List<LocPt>, val color: String)

private const val LIBERTY = "https://tiles.openfreemap.org/styles/liberty"
/** 航空写真: 国土地理院 シームレス空中写真(ズーム2〜18)。名前の文字はOpenFreeMapの字形を使う */
private const val AERIAL = """{"version":8,"glyphs":"https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
"sources":{"gsi":{"type":"raster","tiles":["https://cyberjapandata.gsi.go.jp/xyz/seamlessphoto/{z}/{x}/{y}.jpg"],"tileSize":256,"minzoom":2,"maxzoom":18}},
"layers":[{"id":"bg","type":"background","paint":{"background-color":"#dfe6e9"}},{"id":"gsi","type":"raster","source":"gsi"}]}"""

private fun agoText(at: Long): String {
    val m = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0)
    val hm = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).let { "%d:%02d".format(it.hour, it.minute) }
    val d = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    return when {
        m < 1 -> "たった今（$hm）"
        m < 60 -> "${m}分前（$hm）"
        d == todayStr() -> "${m / 60}時間前（$hm）"
        else -> "${mdShort(d)} $hm"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MimamoriScreen(q: Q, focus: MapFocus?, clearFocus: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s = q.s
    var date by remember(focus) { mutableStateOf(focus?.date ?: todayStr()) }
    var latest by remember { mutableStateOf<List<LocLatest>>(emptyList()) }
    var routes by remember { mutableStateOf<Map<String, List<LocPt>>>(emptyMap()) }
    var msg by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    var center by remember { mutableStateOf<String?>(null) }
    var watchOpen by remember { mutableStateOf(false) }
    var hours by remember { mutableStateOf(2) }
    val pickW = remember { androidx.compose.runtime.mutableStateListOf<String>() }

    if (s.fbConfig.isBlank() || s.familyId.isBlank()) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            CardBox { SecH("みまもり"); T("家族で共有（Firebase）につながっていると使えます。設定 →「家族で共有」を先に済ませてください。", 13.5.sp) }
        }
        return
    }

    // 家族の最新位置(この画面を開いている間だけ受け取る)
    DisposableEffect(s.familyId) {
        var reg: ListenerRegistration? = null
        var dead = false
        val job = scope.launch(Dispatchers.Main) {
            val r = Mimamori.listenLatest(ctx) { latest = it }
            if (dead) r?.remove() else reg = r
            if (r == null) msg = "位置のデータを読めません（Firestoreのルールを新しくしてください: 設定 → みまもり）"
        }
        onDispose { dead = true; job.cancel(); reg?.remove() }
    }

    // 地図に出す人: 位置のデータがある人(予定から開いたときは その予定の人)
    val withData = latest.map { it.m }.toSet()
    val people = q.members.filter { it.id in withData || (focus != null && it.id in focus.members) }
    val shown = people.filter { it.id !in s.mapHidden && (focus == null || focus.members.isEmpty() || it.id in focus.members) }
    val shownKey = shown.joinToString(",") { it.id }
    // 今日のルートは 新しい位置が届いたら読み直す(1分に1回まで)
    val freshKey = if (date == todayStr()) (latest.maxOfOrNull { it.at } ?: 0L) / 60_000L else 0L
    LaunchedEffect(date, shownKey, focus, tick, freshKey) {
        val out = HashMap<String, List<LocPt>>()
        shown.forEach { m -> out[m.id] = Mimamori.route(ctx, m.id, date, focus?.from, focus?.to) }
        routes = out
    }

    val pins = if (date == todayStr() && focus == null) latest.filter { l -> shown.any { it.id == l.m } }.map { l ->
        val m = q.member(l.m); Pin(l.la, l.lo, m?.color ?: "#7DAA92", m?.name ?: "")
    } else shown.mapNotNull { m -> routes[m.id]?.lastOrNull()?.let { Pin(it.la, it.lo, m.color, m.name) } }
    val lines = shown.mapNotNull { m -> routes[m.id]?.takeIf { it.isNotEmpty() }?.let { Line(it, m.color) } }

    Column(Modifier.fillMaxSize()) {
        // 日付と人
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            if (focus != null) Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(12.dp)).background(P.tintO).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                T("📅 ${focus.label}（前後1時間）", 12.5.sp, P.orange, true, Modifier.weight(1f))
                T("ぜんぶ見る", 12.sp, P.rasp, true, Modifier.clickable { clearFocus() }.padding(4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                GhostBtn("‹") { date = plusDays(date, -1) }
                T(md(date) + if (date == todayStr()) " きょう" else "", 15.sp, bold = true, modifier = Modifier.weight(1f).clickable { date = todayStr() }, center = true)
                GhostBtn("›") { if (date < todayStr()) date = plusDays(date, 1) }
                Spacer(Modifier.width(6.dp))
                Btn("更新", P.teal, small = true) {
                    msg = "位置を送ってもらっています…"
                    scope.launch {
                        val ok = Mimamori.request(ctx, people.map { it.id })
                        msg = if (ok) "依頼しました。相手のスマホから数十秒で届きます" else "送れませんでした（ネットにつながっているか確認）"
                        kotlinx.coroutines.delay(20_000); tick++
                    }
                }
            }
            if (people.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                people.forEach { m ->
                    val on = m.id !in s.mapHidden
                    val c = hexColor(m.color)
                    Row(Modifier.clip(CircleShape).background(if (on) c else P.card2).border(1.5.dp, c, CircleShape)
                        .clickable { Repo.setSettings(refreshWidgets = false) { st -> st.copy(mapHidden = if (on) st.mapHidden + m.id else st.mapHidden - m.id) } }
                        .padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        T((if (on) "● " else "○ ") + m.name, 13.sp, if (on) onColor(c) else P.ink, true)
                    }
                }
            }
        }
        // 今から○時間 見守る
        val now = System.currentTimeMillis()
        val active = latest.filter { it.until > now && people.any { p -> p.id == it.m } }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp).clip(RoundedCornerShape(14.dp)).background(P.tintT).padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { watchOpen = !watchOpen }) {
                T(if (active.isEmpty()) "⏱ 今から見守る（1分ごとに位置）" else "⏱ " + active.joinToString("・") { a -> (q.member(a.m)?.name ?: "") + " " + agoClock(a.until) + "まで" } + " 見守り中",
                    13.sp, P.teal, true, Modifier.weight(1f))
                T(if (watchOpen) "閉じる" else "ひらく", 12.sp, P.sub, true)
            }
            if (watchOpen) {
                if (people.isEmpty()) T("位置を共有しているスマホがまだありません", 12.sp, P.sub)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                    people.forEach { m ->
                        val on = m.id in pickW
                        val c = hexColor(m.color)
                        Box(Modifier.clip(CircleShape).background(if (on) c else P.card).border(1.5.dp, c, CircleShape)
                            .clickable { if (on) pickW.remove(m.id) else pickW += m.id }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            T((if (on) "☑ " else "☐ ") + m.name, 13.sp, if (on) onColor(c) else P.ink, true)
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                    listOf(1, 2, 3, 4, 6).forEach { h ->
                        Box(Modifier.clip(CircleShape).background(if (hours == h) P.teal else P.card).clickable { hours = h }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            T("${h}時間", 13.sp, if (hours == h) Color.White else P.ink, true)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Btn("今から${hours}時間 見守る", P.teal, Modifier.weight(1f), enabled = pickW.isNotEmpty()) {
                        val ids = pickW.toList()
                        scope.launch {
                            val ok = Mimamori.requestWatch(ctx, ids, hours)
                            msg = if (ok) "${ids.mapNotNull { q.member(it)?.name }.joinToString("・")}に頼みました。受け取った瞬間から1分ごとに届きます" else "送れませんでした（ネットにつながっているか確認）"
                            watchOpen = false
                        }
                    }
                    if (active.isNotEmpty()) GhostBtn("止める", small = false) {
                        val ids = active.map { it.m }
                        scope.launch { Mimamori.requestWatch(ctx, ids, 0); msg = "見守りを止めました（ふだんの30分ごとに戻ります）" }
                    }
                }
                T("子のスマホがネットにつながっていれば数秒で切り替わります。圏外のときは、つながった時点から始まります。", 11.sp, P.sub, modifier = Modifier.padding(top = 4.dp))
            }
        }
        // 地図
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val fitKey = "$date|${focus?.label}|$shownKey|${pins.isNotEmpty() || lines.isNotEmpty()}|$center"
            val home = if (s.locLat != 0.0) LatLng(s.locLat, s.locLon) else q.w?.let { if (it.lat != 0.0) LatLng(it.lat, it.lon) else null }
            KMap(s.mapAerial, pins, lines, fitKey, center?.let { id -> latest.firstOrNull { it.m == id }?.let { LatLng(it.la, it.lo) } }, home, Modifier.fillMaxSize())
            Box(Modifier.align(Alignment.TopEnd).padding(8.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.92f))
                .clickable { Repo.setSettings(refreshWidgets = false) { it.copy(mapAerial = !it.mapAerial) } }.padding(horizontal = 12.dp, vertical = 7.dp)) {
                T(if (s.mapAerial) "🗺️ 地図" else "🛰️ 航空写真", 12.5.sp, Color(0xFF2B2A3B), true)
            }
            Attribution(s.mapAerial, Modifier.align(Alignment.BottomStart))
        }
        // 一覧
        Column(Modifier.fillMaxWidth().heightIn(max = 230.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp)) {
            if (msg.isNotBlank()) T(msg, 12.5.sp, P.teal, true, Modifier.padding(bottom = 4.dp))
            if (people.isEmpty()) T("まだ位置のデータがありません。子どものスマホで 設定 →「みまもり」をオンにすると、ここに出ます。", 13.sp, P.sub)
            people.forEach { m ->
                val l = latest.firstOrNull { it.m == m.id }
                val r = routes[m.id].orEmpty()
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(12.dp)).background(P.card)
                    .clickable { center = if (center == m.id) null else m.id }.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(m, 30.dp); Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        T(m.name + if (l != null && l.until > System.currentTimeMillis()) "  ⏱${agoClock(l.until)}まで見守り中" else if (l?.mode == "watch") "  📍見守り中" else "", 14.sp, bold = true)
                        if (l != null) T("最終 " + agoText(l.at) + "・誤差 約${l.ac.toInt()}m" + (if (l.bat >= 0) "・🔋${l.bat}%" else ""), 12.sp, P.sub)
                        T(if (r.isEmpty()) "${mdShort(date)} のルート: 記録なし" else "${mdShort(date)} のルート: ${r.size}点（${agoClock(r.first().t)}〜${agoClock(r.last().t)}）", 12.sp, P.sub)
                    }
                    T(if (center == m.id) "◎" else "›", 16.sp, P.sub, true)
                }
            }
        }
    }
}

private fun agoClock(t: Long): String = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).let { "%d:%02d".format(it.hour, it.minute) }

/** 地図の出典(OpenStreetMap などの決まりで、地図の上に必ず出す) */
@Composable
private fun Attribution(aerial: Boolean, modifier: Modifier) {
    val uri = LocalUriHandler.current
    Row(modifier.padding(4.dp).clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 2.dp)) {
        if (aerial) {
            T("国土地理院", 9.5.sp, Color(0xFF3355AA), modifier = Modifier.clickable { uri.openUri("https://maps.gsi.go.jp/development/ichiran.html") })
        } else {
            T("OpenFreeMap", 9.5.sp, Color(0xFF3355AA), modifier = Modifier.clickable { uri.openUri("https://openfreemap.org") })
            T(" © ", 9.5.sp, Color(0xFF444444))
            T("OpenMapTiles", 9.5.sp, Color(0xFF3355AA), modifier = Modifier.clickable { uri.openUri("https://www.openmaptiles.org/") })
            T(" Data from ", 9.5.sp, Color(0xFF444444))
            T("OpenStreetMap", 9.5.sp, Color(0xFF3355AA), modifier = Modifier.clickable { uri.openUri("https://www.openstreetmap.org/copyright") })
        }
    }
}

/** MapLibre の地図。pins=今の位置、lines=ルート */
@Composable
fun KMap(aerial: Boolean, pins: List<Pin>, lines: List<Line>, fitKey: String, focusOn: LatLng?, home: LatLng?, modifier: Modifier) {
    val ctx = LocalContext.current
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val mv = remember { MapLibre.getInstance(ctx.applicationContext); MapView(ctx).also { it.onCreate(null) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }

    DisposableEffect(life) {
        var started = false; var resumed = false
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> { mv.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> { mv.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> { mv.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> { mv.onStop(); started = false }
                else -> {}
            }
        }
        life.addObserver(obs)
        onDispose {
            life.removeObserver(obs)
            if (resumed) mv.onPause()
            if (started) mv.onStop()
            mv.onDestroy()
        }
    }
    LaunchedEffect(Unit) {
        mv.getMapAsync { m ->
            m.uiSettings.isAttributionEnabled = false   // 出典は自前で地図の左下に出している
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isRotateGesturesEnabled = false
            m.uiSettings.isTiltGesturesEnabled = false
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(home ?: LatLng(35.6812, 139.7671), if (home != null) 13.0 else 9.0))
            map = m
        }
    }
    LaunchedEffect(map, aerial) {
        val m = map ?: return@LaunchedEffect
        style = null
        val b = if (aerial) Style.Builder().fromJson(AERIAL) else Style.Builder().fromUri(LIBERTY)
        m.setStyle(b) { st ->
            if (!aerial) jaLabels(st)
            addOverlay(st)
            style = st
        }
    }
    LaunchedEffect(style, pins, lines) {
        val st = style ?: return@LaunchedEffect
        st.getSourceAs<GeoJsonSource>("k-routes")?.setGeoJson(FeatureCollection.fromFeatures(lines.filter { it.pts.size >= 2 }.map { l ->
            Feature.fromGeometry(LineString.fromLngLats(l.pts.map { Point.fromLngLat(it.lo, it.la) })).also { it.addStringProperty("color", l.color) }
        }))
        st.getSourceAs<GeoJsonSource>("k-dots")?.setGeoJson(FeatureCollection.fromFeatures(lines.flatMap { l ->
            l.pts.map { p -> Feature.fromGeometry(Point.fromLngLat(p.lo, p.la)).also { it.addStringProperty("color", l.color) } }
        }))
        st.getSourceAs<GeoJsonSource>("k-pins")?.setGeoJson(FeatureCollection.fromFeatures(pins.map { p ->
            Feature.fromGeometry(Point.fromLngLat(p.lo, p.la)).also { it.addStringProperty("color", p.color); it.addStringProperty("name", p.name) }
        }))
    }
    // 人やルートが変わったら、全部が入るように地図を動かす
    LaunchedEffect(map, fitKey) {
        val m = map ?: return@LaunchedEffect
        if (focusOn != null) { m.animateCamera(CameraUpdateFactory.newLatLngZoom(focusOn, 16.0)); return@LaunchedEffect }
        val all = pins.map { LatLng(it.la, it.lo) } + lines.flatMap { l -> l.pts.map { LatLng(it.la, it.lo) } }
        when {
            all.isEmpty() -> {}
            all.distinct().size == 1 -> m.animateCamera(CameraUpdateFactory.newLatLngZoom(all.first(), 15.0))
            else -> runCatching {
                val b = LatLngBounds.Builder().apply { all.forEach { include(it) } }.build()
                m.animateCamera(CameraUpdateFactory.newLatLngBounds(b, 90))
            }
        }
    }
    AndroidView({ mv }, modifier)
}

/** 地名を日本語で(name:ja があればそれ、なければ name) */
private fun jaLabels(st: Style) {
    st.layers.forEach { l ->
        if (l is SymbolLayer && !l.id.contains("shield") && !l.id.contains("housenumber")) runCatching {
            if (!l.textField.isNull) l.setProperties(PropertyFactory.textField(Expression.coalesce(Expression.get("name:ja"), Expression.get("name"))))
        }
    }
}

private fun addOverlay(st: Style) {
    val empty = FeatureCollection.fromFeatures(emptyList<Feature>())
    st.addSource(GeoJsonSource("k-routes", empty))
    st.addSource(GeoJsonSource("k-dots", empty))
    st.addSource(GeoJsonSource("k-pins", empty))
    val col = Expression.toColor(Expression.get("color"))
    st.addLayer(LineLayer("k-routes-line", "k-routes").withProperties(
        PropertyFactory.lineColor(col), PropertyFactory.lineWidth(4.5f), PropertyFactory.lineOpacity(0.85f),
        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND), PropertyFactory.lineCap(Property.LINE_CAP_ROUND)))
    st.addLayer(CircleLayer("k-dots-c", "k-dots").withProperties(
        PropertyFactory.circleColor(col), PropertyFactory.circleRadius(3.2f), PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(1f)))
    st.addLayer(CircleLayer("k-pins-c", "k-pins").withProperties(
        PropertyFactory.circleColor(col), PropertyFactory.circleRadius(11f), PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f)))
    st.addLayer(SymbolLayer("k-pins-t", "k-pins").withProperties(
        PropertyFactory.textField(Expression.get("name")), PropertyFactory.textSize(14f), PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
        PropertyFactory.textOffset(arrayOf(0f, -1.7f)), PropertyFactory.textColor("#2B2A3B"), PropertyFactory.textHaloColor("#FFFFFF"),
        PropertyFactory.textHaloWidth(2f), PropertyFactory.textAllowOverlap(true), PropertyFactory.textIgnorePlacement(true)))
}

/* ======================= 設定: みまもり(この端末で記録するか) ======================= */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MimamoriSettings(q: Q) {
    val ctx = LocalContext.current
    val s = q.s
    val st by Mimamori.state.collectAsState()
    var refresh by remember { mutableStateOf(0) }
    var msg by remember { mutableStateOf("") }
    val fine = remember(refresh) { Mimamori.hasFine(ctx) }
    val bg = remember(refresh) { Mimamori.hasBackground(ctx) }
    val bat = remember(refresh) { Mimamori.ignoringBattery(ctx) }
    val notif = remember(refresh) { Notifier.canPost(ctx) }
    val permFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++; Mimamori.ensure(ctx) }
    val permBg = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++; Mimamori.ensure(ctx) }
    val permNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val batLaunch = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }
    // 設定画面から戻ってきたら状態を読み直す
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(life) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) refresh++ }
        life.addObserver(o); onDispose { life.removeObserver(o) }
    }

    FoldCard("みまもり（位置の共有）", if (s.locOn && s.locOwner.isNotBlank()) "この端末: ${q.member(s.locOwner)?.name ?: ""}の位置を共有中" else "この端末は共有していません") {
        T("子どものスマホでオンにすると、そのスマホの位置を家族に共有します。ふだんは30分ごと、「見守り」にチェックした予定の前後1時間と、家族が「今から○時間見守る」を押したときは1分ごとに記録します。共有している間は、通知欄に「みまもり中」がずっと出ます（隠れて記録はしません）。", 12.5.sp, P.sub)
        Spacer(Modifier.height(6.dp))
        T("このスマホはだれの？", 12.sp, P.sub, true)
        MemberChips(q, setOf(s.locOwner), { id -> Repo.setSettings(refreshWidgets = false) { it.copy(locOwner = if (it.locOwner == id) "" else id) }; Mimamori.ensure(ctx) })
        Spacer(Modifier.height(6.dp))
        @Composable fun step(ok: Boolean, text: String, btn: String, act: () -> Unit) {
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                T(if (ok) "✅" else "⬜", 15.sp); Spacer(Modifier.width(6.dp))
                T(text, 13.sp, modifier = Modifier.weight(1f))
                if (!ok) Btn(btn, P.indigo, small = true, onClick = act)
            }
        }
        step(fine, "① 位置情報（正確な位置）を許可", "許可する") {
            permFine.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        step(bg, "② 位置情報を「常に許可」にする（開いた画面で「常に許可」を選ぶ）", "設定へ") {
            if (!fine) msg = "先に①を許可してください"
            else if (android.os.Build.VERSION.SDK_INT >= 29) permBg.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        step(notif, "③ 通知を許可（「みまもり中」の表示に使う）", "許可する") {
            if (android.os.Build.VERSION.SDK_INT >= 33) permNotif.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        step(bat, "④ 電池の最適化から外す（止められないように）", "設定へ") {
            runCatching { batLaunch.launch(Mimamori.batteryIntent(ctx)) }.onFailure {
                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }
        T("⑤ メーカー独自の省電力も外してください（${android.os.Build.MANUFACTURER}）: 設定 → アプリ → カゾスケ → 電池（バッテリー）→「制限なし」/「最適化しない」。機種によっては「自動起動」「バックグラウンドで実行」も許可にします。", 12.sp, P.sub, modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(6.dp))
        Toggle("この端末の位置を家族に共有する", s.locOn) { on ->
            if (on && s.locOwner.isBlank()) { msg = "先に「このスマホはだれの？」を選んでください"; return@Toggle }
            if (on && !fine) { msg = "先に①の位置情報を許可してください"; return@Toggle }
            Repo.setSettings(refreshWidgets = false) { it.copy(locOn = on) }
            Repo.flushSettings()
            Mimamori.ensure(ctx)
            msg = if (on) "共有をはじめました" else "共有を止めました"
        }
        if (s.locOn && st.isNotBlank()) T("いまの状態: $st", 12.5.sp, P.teal, true)
        if (s.locOn && s.locOwner.isNotBlank()) Mimamori.nextWatch(s.locOwner)?.let { T("次の見守り: " + agoFuture(it), 12.5.sp, P.sub) }
        if (msg.isNotBlank()) T(msg, 12.5.sp, P.rasp, true)
        Spacer(Modifier.height(6.dp))
        T("記録を残す期間（家族で共有）", 12.sp, P.sub, true)
        val keep = Mimamori.keepDays()
        val scope = rememberCoroutineScope()
        var armed by remember { mutableStateOf(false) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            listOf(3, 7, 14, 31).forEach { d ->
                Box(Modifier.clip(CircleShape).background(if (keep == d) P.teal else P.card2).clickable { Repo.putFamilyPrefs(q.fp.copy(locKeep = d)) }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    T("${d}日", 13.sp, if (keep == d) Color.White else P.ink, true)
                }
            }
        }
        T("それより古いルートは、記録しているスマホが1日1回自動で消します。", 12.sp, P.sub)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostBtn("古い記録を今すぐ消す", Modifier.weight(1f), small = false) {
                msg = "消しています…"
                scope.launch { val n = Mimamori.cleanup(ctx, force = true); msg = if (n < 0) "消せませんでした（ネットとルールを確認）" else "${keep}日より古い記録を${n}件消しました" }
            }
            Btn(if (armed) "もう一度で全部消す" else "全部消す", P.tintR, Modifier.weight(1f)) {
                if (!armed) { armed = true; return@Btn }
                armed = false; msg = "消しています…"
                scope.launch { val n = Mimamori.deleteAll(ctx); msg = if (n < 0) "消せませんでした（ネットとルールを確認）" else "家族全員の位置の記録を${n}件消しました" }
            }
        }
        Spacer(Modifier.height(6.dp))
        T("※ Firestoreのルールを下の内容に貼り替えて「公開」してください（位置のデータを置く場所を追加しています）。家族のだれか1人のパソコンで1回でOK。", 12.sp, P.sub)
        T(RULES, 11.sp, P.ink, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(10.dp)).background(P.card2).clickable {
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("rules", RULES)); msg = "ルールをコピーしました"
        }.padding(10.dp))
    }
}

private fun agoFuture(t: Long): String {
    val z = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())
    return "${md(z.toLocalDate().toString())} %d:%02d から".format(z.hour, z.minute)
}


const val RULES = """rules_version = '2';
service cloud.firestore {
  match /databases/{database}/documents {
    match /families/{familyId}/{col}/{docId} {
      allow read, write: if request.auth != null
        && col in ['items', 'loclatest', 'locpts', 'locreq'];
    }
  }
}"""
