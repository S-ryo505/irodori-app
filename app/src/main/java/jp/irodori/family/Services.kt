package jp.irodori.family

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.coroutines.resume

/* ======================= 家族共有(Firebase Firestore) ======================= */
object Sync {
    val status = MutableStateFlow("未接続")
    private var col: CollectionReference? = null
    private var reg: ListenerRegistration? = null
    @Volatile private var on = false

    /** google-services.json の中身、または Web版の firebaseConfig のどちらでも読む */
    fun parseConfig(t: String): FirebaseOptions? {
        runCatching {
            val j = JSONObject(t.substring(t.indexOf('{'), t.lastIndexOf('}') + 1))
            if (j.has("project_info")) {
                val pid = j.getJSONObject("project_info").getString("project_id")
                val clients = j.getJSONArray("client")
                var c = clients.getJSONObject(0)
                for (i in 0 until clients.length()) {
                    val x = clients.getJSONObject(i)
                    if (x.optJSONObject("client_info")?.optJSONObject("android_client_info")?.optString("package_name") == "jp.irodori.family") c = x
                }
                val appId = c.getJSONObject("client_info").getString("mobilesdk_app_id")
                val key = c.getJSONArray("api_key").getJSONObject(0).getString("current_key")
                return FirebaseOptions.Builder().setProjectId(pid).setApplicationId(appId).setApiKey(key).build()
            }
        }
        fun f(k: String) = Regex(k + "\"?\\s*:\\s*[\"']([^\"']+)[\"']").find(t)?.groupValues?.get(1)
        val key = f("apiKey"); val app = f("appId"); val pid = f("projectId")
        return if (key != null && app != null && pid != null) FirebaseOptions.Builder().setApiKey(key).setApplicationId(app).setProjectId(pid).build() else null
    }

    private var startedKey = ""

    /** Firebase の準備(同じ設定なら使い回す) */
    fun ensureApp(ctx: Context, opts: FirebaseOptions): FirebaseApp {
        var app = FirebaseApp.getApps(ctx).firstOrNull { it.name == "irodori" }
        if (app != null && (app.options.apiKey != opts.apiKey || app.options.projectId != opts.projectId)) { app.delete(); app = null }
        return app ?: FirebaseApp.initializeApp(ctx, opts, "irodori")
    }

    /** アプリを開いている間のリアルタイム接続(家族の変更が数秒で届く) */
    fun start(ctx: Context, force: Boolean = false) {
        val s = Repo.settings.value
        val key = s.fbConfig.hashCode().toString() + "/" + s.familyId
        if (!force && on && key == startedKey) return
        reg?.remove(); reg = null; on = false; col = null
        if (s.fbConfig.isBlank() || s.familyId.isBlank()) { status.value = "未接続"; return }
        val opts = parseConfig(s.fbConfig) ?: run { status.value = "設定を読めません。貼り付けた内容を確認してください"; return }
        status.value = "接続中…"
        startedKey = key
        Repo.scope.launch(Dispatchers.Main) {
            try {
                val app = ensureApp(ctx, opts)
                val auth = FirebaseAuth.getInstance(app)
                if (auth.currentUser == null) auth.signInAnonymously().await()
                val c = FirebaseFirestore.getInstance(app).collection("families").document(s.familyId).collection("items")
                col = c
                var first = true
                reg = c.addSnapshotListener { snap, err ->
                    if (err != null) { status.value = "エラー: ${err.message}"; return@addSnapshotListener }
                    if (snap == null) return@addSnapshotListener
                    var changed = false
                    val remote = HashMap<String, Long>()
                    val batch = ArrayList<Pair<String, String>>()
                    var mx = Repo.settings.value.syncCursor
                    for (dc in snap.documentChanges) {
                        val doc = dc.document
                        val ts = doc.getLong("updatedAt") ?: 0L
                        remote[doc.id] = ts; if (ts > mx) mx = ts
                        val kind = doc.getString("kind") ?: continue
                        val js = doc.getString("json") ?: continue
                        batch += kind to js
                    }
                    if (Repo.applyRemoteAll(batch)) changed = true
                    if (first) {
                        first = false; on = true
                        if (!snap.isEmpty) Repo.dropLocalSamples(remote.keys)
                        Repo.entities().forEach { e ->
                            val r = remote["${e.kind}_${e.id}"]
                            if (r == null || e.ts > r) push(e.kind, e.id, e.json, e.ts)
                        }
                        status.value = "つながっています"; changed = true
                    }
                    // 読んだ位置が進んだときだけ記録(自分の書き込みのたびに設定を保存しない)
                    if (!snap.metadata.isFromCache && mx > Repo.settings.value.syncCursor) Repo.setSettings(refreshWidgets = false) { it.copy(syncCursor = mx) }
                    if (changed) Repo.saveData()
                }
            } catch (e: Exception) {
                status.value = "エラー: ${e.message}"; on = false; startedKey = ""
            }
        }
    }

    /** 裏での読み込み: 前回から変わった分だけを1回読む(読み込み回数を節約) */
    suspend fun fetchOnce(ctx: Context): Boolean {
        val s = Repo.settings.value
        if (s.fbConfig.isBlank() || s.familyId.isBlank()) return false
        val opts = parseConfig(s.fbConfig) ?: return false
        return try {
            val app = withContext(Dispatchers.Main) { ensureApp(ctx, opts) }
            val auth = FirebaseAuth.getInstance(app)
            if (auth.currentUser == null) auth.signInAnonymously().await()
            // 端末ごとの時計のずれを見込んで10分さかのぼる
            val since = (s.syncCursor - 10 * 60_000L).coerceAtLeast(0L)
            val snap = FirebaseFirestore.getInstance(app).collection("families").document(s.familyId).collection("items")
                .whereGreaterThan("updatedAt", since).get(com.google.firebase.firestore.Source.SERVER).await()
            var mx = s.syncCursor
            val batch = ArrayList<Pair<String, String>>()
            for (d in snap.documents) {
                val ts = d.getLong("updatedAt") ?: 0L; if (ts > mx) mx = ts
                val k = d.getString("kind") ?: continue
                val js = d.getString("json") ?: continue
                batch += k to js
            }
            val ch = Repo.applyRemoteAll(batch)
            if (ch) { Repo.flush(); Reminders.schedule(ctx) }
            Repo.setSettings(refreshWidgets = false) { it.copy(syncCursor = mx, lastSync = System.currentTimeMillis()) }
            Repo.flushSettings()
            true
        } catch (e: Exception) { false }
    }

    fun push(kind: String, id: String, json: String, ts: Long) {
        if (!on) return
        val c = col ?: return
        runCatching {
            c.document("${kind}_$id").set(mapOf("kind" to kind, "json" to json, "updatedAt" to ts))
                .addOnFailureListener { status.value = "書き込みエラー: ${it.message}" }
        }
    }
}

/* ======================= 天気(Open-Meteo・無料/キー不要) ======================= */
object Wx {
    fun http(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "irodori-family-app")
        try {
            if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    @SuppressLint("MissingPermission")
    /** 位置が取れなかった理由(画面に出す) */
    @Volatile var locErr = ""
    private suspend fun location(ctx: Context): Location? {
        locErr = ""
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) { locErr = "カゾスケに位置情報が許可されていません"; return null }
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled) { locErr = "スマホの「位置情報」がオフです（画面上から下にスワイプ →「位置情報」をオン）"; return null }
        val last = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
        if (last != null && System.currentTimeMillis() - last.time < 3 * 3600_000L) return last
        if (Build.VERSION.SDK_INT >= 30) {
            // 使える方法を順に試す(fused → ネットワーク → GPS)
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER); add(LocationManager.GPS_PROVIDER)
            }.filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
            for (p in providers) {
                val cur = withTimeoutOrNull(10_000) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        runCatching { lm.getCurrentLocation(p, null, ctx.mainExecutor) { loc -> if (cont.isActive) cont.resume(loc) } }
                            .onFailure { if (cont.isActive) cont.resume(null) }
                    }
                }
                if (cur != null) return cur
            }
        }
        if (last == null) locErr = "現在地を取得できませんでした（屋内などで電波が弱い可能性）"
        return last
    }

    @Suppress("DEPRECATION")
    private fun placeName(ctx: Context, lat: Double, lon: Double): String = runCatching {
        val a = Geocoder(ctx, Locale.JAPAN).getFromLocation(lat, lon, 1)?.firstOrNull()
        a?.locality ?: a?.subAdminArea ?: a?.adminArea ?: "現在地"
    }.getOrDefault("現在地")

    @Volatile private var busy = false
    suspend fun refresh(ctx: Context, force: Boolean) {
        val cur = Repo.weather.value
        if (!force && cur != null && System.currentTimeMillis() - cur.at < 30 * 60_000L) return
        if (busy) return
        busy = true
        try { refreshInner(ctx, cur) } finally { busy = false }
    }
    private suspend fun refreshInner(ctx: Context, cur: Weather?) {
        withContext(Dispatchers.IO) {
            try {
                val s = Repo.settings.value
                var lat = 0.0; var lon = 0.0; var place = ""; var ok = false
                if (s.useGps) location(ctx)?.let { lat = Math.round(it.latitude * 1000) / 1000.0; lon = Math.round(it.longitude * 1000) / 1000.0; place = placeName(ctx, lat, lon); ok = true }
                if (!ok && s.locName.isNotBlank()) { lat = s.locLat; lon = s.locLon; place = s.locName; ok = true }
                // ウィジェットの裏更新などで位置が取れないときは、前回の地点を使う
                if (!ok && cur != null && (cur.lat != 0.0 || cur.lon != 0.0)) { lat = cur.lat; lon = cur.lon; place = cur.place; ok = true }
                if (!ok) { Repo.wxError.value = (locErr.ifBlank { "位置情報が使えません" }) + "。設定 → 天気 で地名を選ぶこともできます"; return@withContext }
                val txt = http("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code" +
                    "&hourly=temperature_2m,precipitation_probability,weather_code,wind_speed_10m" +
                    "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,wind_speed_10m_max" +
                    "&timezone=Asia%2FTokyo&forecast_days=8&wind_speed_unit=ms")
                val j = JSONObject(txt)
                val dl = j.getJSONObject("daily"); val hr = j.getJSONObject("hourly"); val cu = j.optJSONObject("current")
                fun JSONArray.str() = List(length()) { optString(it) }
                fun JSONArray.dbl() = List(length()) { optDouble(it, 0.0) }
                fun JSONArray.int() = List(length()) { optInt(it, 0) }
                Repo.setWeather(Weather(
                    at = System.currentTimeMillis(), place = place, lat = lat, lon = lon,
                    curTemp = cu?.optDouble("temperature_2m")?.takeIf { !it.isNaN() },
                    curCode = cu?.let { if (it.has("weather_code")) it.optInt("weather_code") else null },
                    dTime = dl.getJSONArray("time").str(), dCode = dl.getJSONArray("weather_code").int(),
                    dMax = dl.getJSONArray("temperature_2m_max").dbl(), dMin = dl.getJSONArray("temperature_2m_min").dbl(),
                    dPop = dl.getJSONArray("precipitation_probability_max").int(), dWind = dl.getJSONArray("wind_speed_10m_max").dbl(),
                    hTime = hr.getJSONArray("time").str(), hTemp = hr.getJSONArray("temperature_2m").dbl(),
                    hPop = hr.getJSONArray("precipitation_probability").int(), hCode = hr.getJSONArray("weather_code").int(),
                    hWind = hr.getJSONArray("wind_speed_10m").dbl(),
                ))
                Repo.wxError.value = ""
            } catch (e: Exception) {
                Repo.wxError.value = "天気を取得できませんでした（${e.message}）"
            }
        }
    }

    data class Place(val name: String, val area: String, val lat: Double, val lon: Double)
    suspend fun search(q: String): List<Place> = withContext(Dispatchers.IO) {
        runCatching {
            val j = JSONObject(http("https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(q, "UTF-8")}&count=6&language=ja"))
            val a = j.optJSONArray("results") ?: return@runCatching emptyList<Place>()
            List(a.length()) { i -> val o = a.getJSONObject(i); Place(o.optString("name"), o.optString("admin1"), o.optDouble("latitude"), o.optDouble("longitude")) }
        }.getOrDefault(emptyList())
    }
}

/* ======================= 通知(朝:きょう / 夜:あした) ======================= */
object Notifier {
    private const val CH = "daily"
    const val CH_REMIND = "remind"
    fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "きょう・あしたの予定", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_REMIND, "予定ごとのお知らせ", NotificationManager.IMPORTANCE_HIGH))
    }
    fun canPost(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun show(ctx: Context, title: String, body: String, id: Int, ch: String = CH) {
        channel(ctx)
        if (!canPost(ctx)) return
        val pi = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, ch)
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(0xFFE98D4D.toInt())
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(ctx).notify(id, n)
    }

    private fun nextAt(hm: String): Long {
        val p = hm.split(":"); val h = p.getOrNull(0)?.toIntOrNull() ?: 7; val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        val now = LocalDateTime.now()
        var t = now.withHour(h.coerceIn(0, 23)).withMinute(m.coerceIn(0, 59)).withSecond(0).withNano(0)
        if (!t.isAfter(now)) t = t.plusDays(1)
        return t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    /** 次の朝・夜の通知を予約(届いたら次の日の分を予約し直す) */
    fun schedule(ctx: Context) {
        val s = Repo.settings.value
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        for ((code, kind, hm) in listOf(Triple(1, "today", s.notifyToday), Triple(2, "tomorrow", s.notifyTomorrow))) {
            val pi = PendingIntent.getBroadcast(ctx, code, Intent(ctx, AlarmReceiver::class.java).putExtra("kind", kind),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            am.cancel(pi)
            if (!s.notifyOn || hm.isBlank()) continue
            val at = nextAt(hm)
            val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }
    }

    fun fire(ctx: Context, kind: String) {
        val q = Repo.q()
        val tomorrow = kind == "tomorrow"
        val day = if (tomorrow) plusDays(todayStr(), 1) else todayStr()
        show(ctx, if (tomorrow) "あしたの予定 ${md(day)}" else "きょうの予定 ${md(day)}", q.summary(day), if (tomorrow) 102 else 101)
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Repo.init(ctx)
        val pending = goAsync()
        Repo.scope.launch {
            try {
                val kind = intent.getStringExtra("kind") ?: "today"
                if (kind == "remind") Reminders.fire(ctx)
                else {
                    Wx.refresh(ctx, false)
                    Notifier.fire(ctx, kind)
                    Notifier.schedule(ctx)
                    Widgets.refreshNow(ctx)
                }
            } finally { pending.finish() }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Repo.init(ctx)
        Notifier.schedule(ctx)
        Reminders.schedule(ctx)
        Mimamori.ensure(ctx)
    }
}

/* ======================= 予定ごとのお知らせ(1時間前など) =======================
 * 次に来るお知らせ1件だけをアラームに予約し、鳴ったら「前回から今まで」の分をまとめて出して次を予約する */
object Reminders {
    data class R(val at: Long, val e: Event, val m: Int)
    private fun f(ctx: Context) = java.io.File(ctx.filesDir, "remind_state.txt")
    private fun lastCheck(ctx: Context): Long = runCatching { f(ctx).readText().trim().toLong() }.getOrDefault(System.currentTimeMillis() - 60_000)

    fun list(q: Q, from: Long, to: Long): List<R> {
        if (q.s.remindScope == "off") return emptyList()
        val today = java.time.LocalDate.now(); val zone = ZoneId.systemDefault()
        val out = mutableListOf<R>()
        q.d.events.filter { !it.deleted && it.remind.isNotEmpty() && (q.s.remindScope == "all" || q.pass(it)) }.forEach { e ->
            val d = runCatching { parseD(e.date) }.getOrNull() ?: return@forEach
            if (d.isBefore(today.minusDays(2)) || d.isAfter(today.plusDays(10))) return@forEach
            val baseMin = if (e.allDay || e.start.isBlank()) 8 * 60 else (toMin(e.start) ?: return@forEach)
            val base = d.atStartOfDay(zone).toInstant().toEpochMilli() + baseMin * 60_000L
            e.remind.forEach { m -> val at = base - m * 60_000L; if (at > from && at <= to) out += R(at, e, m) }
        }
        return out.sortedBy { it.at }
    }

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(ctx, 3, Intent(ctx, AlarmReceiver::class.java).putExtra("kind", "remind"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        am.cancel(pi)
        if (!f(ctx).exists()) runCatching { f(ctx).writeText(System.currentTimeMillis().toString()) }
        val now = System.currentTimeMillis()
        val next = list(Repo.q(), now, now + 11L * 86_400_000).firstOrNull() ?: return
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        try { if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi) }
        catch (e: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at, pi) }
    }

    fun fire(ctx: Context) {
        val now = System.currentTimeMillis()
        val from = lastCheck(ctx).coerceAtLeast(now - 6 * 3600_000L)
        val q = Repo.q()
        list(q, from, now + 30_000).forEach { r ->
            val e = r.e
            val head = when (r.m) { 0 -> "まもなく"; 1440 -> "あした"; else -> remindLabel(r.m).replace("前", "後") }
            val body = listOf("${md(e.date)} ${q.timeTxt(e)}", e.location, q.names(e)).filter { it.isNotBlank() }.joinToString("　") +
                if (e.memo.isNotBlank()) "\n" + e.memo else ""
            Notifier.show(ctx, "⏰ $head：${e.title}", body, (e.id + r.m).hashCode(), Notifier.CH_REMIND)
        }
        runCatching { f(ctx).writeText((now + 30_000).toString()) }
        schedule(ctx)
    }
}

/* ======================= 読み上げ(端末の日本語音声) ======================= */
object Speaker : TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    val speaking = MutableStateFlow(false)
    val lastText = MutableStateFlow("")
    var onSpeak: ((Boolean) -> Unit)? = null

    fun init(ctx: Context) { if (tts == null) tts = TextToSpeech(ctx.applicationContext, this) }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.setLanguage(Locale.JAPANESE)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { speaking.value = true; onSpeak?.invoke(true) }
            override fun onDone(utteranceId: String?) { speaking.value = false; onSpeak?.invoke(false) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { speaking.value = false; onSpeak?.invoke(false) }
        })
        ready = true
        pending?.let { speak(it) }; pending = null
    }

    fun speak(text: String) {
        lastText.value = text
        val t = tts ?: return
        if (!ready) { pending = text; return }
        val s = Repo.settings.value
        t.setSpeechRate(s.voiceRate); t.setPitch(s.voicePitch)
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "irodori")
    }
    fun stop() { tts?.stop(); speaking.value = false }
}

/* ======================= ウィジェットから、アプリを開かずに話す ======================= */
class SpeakService : android.app.Service(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var text = ""
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("speak", "キャラのお話し", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(this, "speak").setSmallIcon(R.drawable.ic_stat).setContentTitle("カゾスケがお話し中…").setSilent(true).build()
        androidx.core.app.ServiceCompat.startForeground(this, 77, n,
            if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        Repo.init(this)
        val q = Repo.q().forWidget()
        val tomorrow = intent?.getStringExtra("w") == "tomorrow"
        text = q.talk(q.talkMember(), tomorrow)
        tts?.stop()
        if (tts == null) tts = TextToSpeech(applicationContext, this) else onInit(TextToSpeech.SUCCESS)
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ stopSelf() }, 120_000)   // 念のため2分で止める
        return START_NOT_STICKY
    }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) { stopSelf(); return }
        t.setLanguage(Locale.JAPANESE)
        val s = Repo.settings.value
        t.setSpeechRate(s.voiceRate); t.setPitch(s.voicePitch)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { handler.post { stopSelf() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { handler.post { stopSelf() } }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "widget")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        tts?.stop(); tts?.shutdown(); tts = null
        super.onDestroy()
    }
}

/* ======================= 裏での更新: 15分ごと・アンロック時・ウィジェットの🔄 ======================= */
object BgSync {
    @Volatile private var lastRun = 0L
    @Volatile private var unlockReg = false

    /** 15分ごと(Androidで決められる最短)。ネットにつながっている時だけ */
    fun schedule(ctx: Context) {
        val req = androidx.work.PeriodicWorkRequestBuilder<SyncWorker>(15, java.util.concurrent.TimeUnit.MINUTES)
            .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
            .build()
        runCatching {
            androidx.work.WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("kazosuke-sync", androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }

    /** アンロックしたら読みに行く(カゾスケが裏で生きている間だけ受け取れる。Androidの決まり) */
    fun registerUnlock(ctx: Context) {
        if (unlockReg) return
        unlockReg = true
        runCatching {
            ContextCompat.registerReceiver(ctx.applicationContext, object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (System.currentTimeMillis() - lastRun > 120_000) Repo.scope.launch { run(c, false) }
                }
            }, android.content.IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    suspend fun run(ctx: Context, forceWx: Boolean): Boolean {
        lastRun = System.currentTimeMillis()
        val ok = Sync.fetchOnce(ctx)
        withTimeoutOrNull(15_000) { Wx.refresh(ctx, forceWx) }
        Widgets.refreshNow(ctx)
        return ok
    }
}

class SyncWorker(ctx: Context, params: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Repo.init(applicationContext)
        BgSync.run(applicationContext, false)
        return Result.success()
    }
}
