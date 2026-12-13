package jp.irodori.family

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.ZoneId

/*
 * みまもり: 子どものスマホで位置を記録して家族に共有し、親のスマホで地図に出す。
 *
 * Firestore(家族の場所の下にだけ置く。家族IDを知らない人は読めない)
 *   families/{家族ID}/loclatest/{メンバーID}            最新の位置 {la, lo, ac, at, bat, mode}
 *   families/{家族ID}/locpts/{メンバーID}_{日付}_{時}   1時間分の点 {m, key=メンバーID_日付, d, h, pts:[{la,lo,ac,t}]}
 *   families/{家族ID}/locreq/{メンバーID}               「今すぐ更新」の依頼 {at}
 *
 * 書き込み回数(無料枠 2万回/日)の目安: 1点につき2回(点の追加＋最新位置)。
 *   ふだん 30分ごと 48点 → 96回、見守り予定 2時間(前後1時間を足して4時間・1分ごと) 240点 → 480回、
 *   古い記録の削除 24回 → 1人 約600回/日
 */
data class LocPt(val la: Double, val lo: Double, val ac: Float, val t: Long)
data class LocLatest(val m: String, val la: Double, val lo: Double, val ac: Float, val at: Long, val bat: Int, val mode: String, val until: Long = 0)

object Mimamori {
    const val NORMAL_MS = 30 * 60_000L
    const val WATCH_MS = 60_000L
    const val KEEP_DAYS = 31L
    private val zone: ZoneId = ZoneId.systemDefault()

    /** 記録の状態(この端末の画面に出す) */
    val state = MutableStateFlow("")

    /** 家族の場所(Firebaseにつながっていなければ null) */
    suspend fun fam(ctx: Context): DocumentReference? {
        val s = Repo.settings.value
        if (s.fbConfig.isBlank() || s.familyId.isBlank()) return null
        val opts = Sync.parseConfig(s.fbConfig) ?: return null
        return runCatching {
            val app = kotlinx.coroutines.withContext(Dispatchers.Main) { Sync.ensureApp(ctx.applicationContext, opts) }
            val auth = FirebaseAuth.getInstance(app)
            if (auth.currentUser == null) auth.signInAnonymously().await()
            FirebaseFirestore.getInstance(app).collection("families").document(s.familyId)
        }.getOrNull()
    }

    /** 見守りの時間帯 [開始, 終了)(ミリ秒)。予定の前後1時間を含む */
    fun windows(d: AppData, m: String, from: Long, to: Long): List<LongRange> {
        val out = mutableListOf<LongRange>()
        val d0 = java.time.Instant.ofEpochMilli(from).atZone(zone).toLocalDate().minusDays(1).toString()
        val d1 = java.time.Instant.ofEpochMilli(to).atZone(zone).toLocalDate().plusDays(1).toString()
        for (e in d.events) {
            if (e.deleted || !e.watch) continue
            if (e.members.isNotEmpty() && m !in e.members) continue
            val last = if (e.endDate.isNotBlank() && e.endDate > e.date) e.endDate else e.date
            if (last < d0 || e.date > d1) continue
            val r = range(e) ?: continue
            if (r.last >= from && r.first <= to) out += r
        }
        return out
    }

    /** 予定の時間(前後1時間込み)。終日は その日の0時〜翌0時 */
    fun range(e: Event): LongRange? = runCatching {
        val day = parseD(e.date)
        if (e.allDay || e.start.isBlank()) {
            val last = if (e.endDate.isNotBlank() && e.endDate > e.date) parseD(e.endDate) else day
            day.atStartOfDay(zone).toInstant().toEpochMilli() until last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        } else {
            val s = toMin(e.start) ?: return null
            val en = (toMin(e.end) ?: (s + 60)).let { if (it <= s) s + 60 else it }
            val base = day.atStartOfDay(zone).toInstant().toEpochMilli()
            (base + (s - 60) * 60_000L) until (base + (en + 60) * 60_000L)
        }
    }.getOrNull()

    fun inWatch(m: String, now: Long = System.currentTimeMillis()): Boolean =
        windows(Repo.data.value, m, now, now).any { now in it }

    /** 次に見守りが始まる時刻(なければ null) */
    fun nextWatch(m: String, now: Long = System.currentTimeMillis()): Long? =
        windows(Repo.data.value, m, now, now + 7 * 86_400_000L).map { it.first }.filter { it > now }.minOrNull()

    private fun battery(ctx: Context): Int = runCatching {
        ctx.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    /** 1点を送る(電波がないときは Firestore が端末にためて、つながったら自動で送る) */
    suspend fun send(ctx: Context, m: String, la: Double, lo: Double, ac: Float, t: Long, mode: String, until: Long = 0): Boolean {
        val f = fam(ctx) ?: return false
        val dt = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(t), zone)
        val day = dt.toLocalDate().toString(); val h = "%02d".format(dt.hour)
        val pt = mapOf("la" to la, "lo" to lo, "ac" to ac.toDouble(), "t" to t)
        f.collection("locpts").document("${m}_${day}_$h")
            .set(mapOf("m" to m, "key" to "${m}_$day", "d" to day, "h" to h, "pts" to FieldValue.arrayUnion(pt)), SetOptions.merge())
        f.collection("loclatest").document(m)
            .set(mapOf("la" to la, "lo" to lo, "ac" to ac.toDouble(), "at" to t, "bat" to battery(ctx), "mode" to mode, "until" to until))
        return true
    }

    /** 記録を残す日数(家族で共有。設定 → みまもり で変えられる) */
    fun keepDays(): Int = Repo.data.value.fprefs.firstOrNull { !it.deleted }?.locKeep?.takeIf { it > 0 } ?: KEEP_DAYS.toInt()

    /**
     * 残す日数より古い記録を消す。記録している端末が1日1回自動で、または設定のボタンで。
     * 日付で探して消すので、スマホの電源が切れていた日の分も次の回にまとめて消える。消した件数を返す(-1=失敗)
     */
    suspend fun cleanup(ctx: Context, force: Boolean = false): Int {
        val p = ctx.getSharedPreferences("mimamori", Context.MODE_PRIVATE)
        val today = todayStr()
        if (!force && p.getString("cleaned", "") == today) return 0
        val f = fam(ctx) ?: return -1
        val cut = plusDays(today, -keepDays().toLong())
        var n = 0
        val ok = runCatching {
            while (true) {
                val snap = f.collection("locpts").whereLessThan("d", cut).limit(300).get().await()
                if (snap.isEmpty) break
                val b = f.firestore.batch()
                snap.documents.forEach { b.delete(it.reference) }
                b.commit().await()
                n += snap.size()
                if (snap.size() < 300) break
            }
        }.isSuccess
        if (!ok) return -1
        p.edit().putString("cleaned", today).apply()
        return n
    }

    /** 今までの記録を全部消す(最新位置も)。設定のボタンから */
    suspend fun deleteAll(ctx: Context): Int {
        val f = fam(ctx) ?: return -1
        var n = 0
        return runCatching {
            for (c in listOf("locpts", "loclatest")) while (true) {
                val snap = f.collection(c).limit(300).get().await()
                if (snap.isEmpty) break
                val b = f.firestore.batch()
                snap.documents.forEach { b.delete(it.reference) }
                b.commit().await()
                n += snap.size()
                if (snap.size() < 300) break
            }
            n
        }.getOrDefault(-1)
    }

    /** 「今すぐ更新」を頼む(親のスマホから) */
    suspend fun request(ctx: Context, ids: List<String>): Boolean {
        val f = fam(ctx) ?: return false
        val now = System.currentTimeMillis()
        ids.forEach { f.collection("locreq").document(it).set(mapOf("at" to now), SetOptions.merge()) }
        return true
    }

    /** 「今から○時間 見守る」を頼む(hours=0 で止める)。子のスマホは受け取った瞬間から1分ごとになる */
    suspend fun requestWatch(ctx: Context, ids: List<String>, hours: Int): Boolean {
        val f = fam(ctx) ?: return false
        val now = System.currentTimeMillis()
        val until = if (hours > 0) now + hours * 3_600_000L else 0L
        ids.forEach { f.collection("locreq").document(it).set(mapOf("at" to now, "until" to until), SetOptions.merge()) }
        return true
    }

    /** その日のルート(時間の範囲を指定すると、その間だけ) */
    suspend fun route(ctx: Context, m: String, day: String, from: Long? = null, to: Long? = null): List<LocPt> {
        val f = fam(ctx) ?: return emptyList()
        val snap = runCatching { f.collection("locpts").whereEqualTo("key", "${m}_$day").get().await() }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LocPt>()
        for (doc in snap.documents) {
            @Suppress("UNCHECKED_CAST")
            val pts = doc.get("pts") as? List<Map<String, Any?>> ?: continue
            for (x in pts) {
                val t = (x["t"] as? Number)?.toLong() ?: continue
                if (from != null && t < from) continue
                if (to != null && t > to) continue
                out += LocPt((x["la"] as? Number)?.toDouble() ?: continue, (x["lo"] as? Number)?.toDouble() ?: continue, (x["ac"] as? Number)?.toFloat() ?: 0f, t)
            }
        }
        return out.sortedBy { it.t }
    }

    /** 家族の最新位置をリアルタイムで受け取る(地図の画面を開いている間だけ) */
    suspend fun listenLatest(ctx: Context, onData: (List<LocLatest>) -> Unit): ListenerRegistration? {
        val f = fam(ctx) ?: return null
        return f.collection("loclatest").addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            onData(snap.documents.mapNotNull { d ->
                LocLatest(d.id, d.getDouble("la") ?: return@mapNotNull null, d.getDouble("lo") ?: return@mapNotNull null,
                    (d.getDouble("ac") ?: 0.0).toFloat(), d.getLong("at") ?: 0L, (d.getLong("bat") ?: -1L).toInt(), d.getString("mode") ?: "", d.getLong("until") ?: 0L)
            })
        }
    }

    /* ---------- この端末の準備状況 ---------- */
    fun hasFine(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun hasBackground(ctx: Context) = Build.VERSION.SDK_INT < 29 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun ignoringBattery(ctx: Context) = runCatching { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(false)
    fun batteryIntent(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))

    /** 設定どおりに記録を動かす/止める(アプリ起動・再起動・設定変更のたびに呼ぶ) */
    fun ensure(ctx: Context) {
        val s = Repo.settings.value
        val i = Intent(ctx, LocService::class.java)
        if (s.locOn && s.locOwner.isNotBlank() && hasFine(ctx)) {
            runCatching { ContextCompat.startForegroundService(ctx, i) }
        } else runCatching { ctx.stopService(i) }
    }
}

/**
 * 位置を記録する常駐処理(画面の上に「みまもり中」の通知が出続ける)。
 * ずっと動かしたまま、見守り予定の時間帯だけ 1分ごと・高精度、それ以外は 30分ごと・省電力 に切り替える。
 */
class LocService : android.app.Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: Boolean? = null
    private var owner = ""
    private var lastSent = 0L
    private var reqReg: ListenerRegistration? = null
    private var loop: Job? = null
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val cb = object : LocationCallback() {
        override fun onLocationResult(r: LocationResult) {
            val l = r.lastLocation ?: return
            val w = watching == true
            // ふだんは30分に1回だけ送る(余分な書き込みをしない)
            if (!w && l.time - lastSent < Mimamori.NORMAL_MS - 2 * 60_000L) return
            lastSent = l.time
            scope.launch { Mimamori.send(this@LocService, owner, l.latitude, l.longitude, l.accuracy, l.time, if (w) "watch" else "normal", manualUntil()) }
        }
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    private val prefs by lazy { getSharedPreferences("mimamori", MODE_PRIVATE) }
    /** 家族から「今から○時間」を頼まれているときの終わりの時刻(0=頼まれていない) */
    private fun manualUntil(): Long = prefs.getLong("watchUntil", 0L).takeIf { it > System.currentTimeMillis() } ?: 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Repo.init(this)
        val s = Repo.settings.value
        // 起動したら5秒以内に通知を出す決まり。許可が外れていたら出せないので、そのまま止める
        val ok = runCatching { startForeground(false) }.isSuccess
        if (!ok || !s.locOn || s.locOwner.isBlank() || !Mimamori.hasFine(this)) { stopSelf(); return START_NOT_STICKY }
        if (owner != s.locOwner) {
            owner = s.locOwner; watching = null
            listenRequests()
        }
        if (loop == null) loop = scope.launch {
            while (isActive) {
                apply()
                runCatching { Mimamori.cleanup(this@LocService) }
                delay(60_000)
            }
        }
        return START_STICKY
    }

    private fun startForeground(w: Boolean) {
        val mu = manualUntil()
        val untilTxt = if (mu > 0) java.time.Instant.ofEpochMilli(mu).atZone(java.time.ZoneId.systemDefault()).let { "%d:%02d".format(it.hour, it.minute) } else ""
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mimamori", "みまもり（位置の共有）", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 90, Intent(this, MainActivity::class.java).putExtra("tab", "map"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, "mimamori").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (w) "みまもり中（1分ごと）" else "みまもり中")
            .setContentText(when {
                w && mu > 0 -> "家族の依頼で、${untilTxt}まで位置を1分ごとに共有しています"
                w -> "見守りの予定の時間です。家族に位置を1分ごとに共有しています"
                else -> "家族に位置を共有しています（ふだんは30分ごと）"
            })
            .setOngoing(true).setSilent(true).setContentIntent(pi).build()
        androidx.core.app.ServiceCompat.startForeground(this, 91, n,
            if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
    }

    /** 見守りの時間帯かどうかで、記録の間隔を切り替える */
    @SuppressLint("MissingPermission")
    private fun apply() {
        val w = manualUntil() > 0 || Mimamori.inWatch(owner)
        if (w == watching) return
        watching = w
        runCatching { startForeground(w) }
        runCatching { fused.removeLocationUpdates(cb) }
        val req = if (w) LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, Mimamori.WATCH_MS).setMinUpdateIntervalMillis(50_000).build()
        else LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, Mimamori.NORMAL_MS).setMinUpdateIntervalMillis(Mimamori.NORMAL_MS / 2).build()
        runCatching { fused.requestLocationUpdates(req, cb, Looper.getMainLooper()) }
            .onFailure { Mimamori.state.value = "位置を取得できません: ${it.message}" }
        Mimamori.state.value = if (w) "見守り中（1分ごと）" + (if (manualUntil() > 0) "・家族の依頼" else "") else "ふだん（30分ごと）"
        if (!w || lastSent == 0L) sendNow("start")
    }

    /** 今の位置をすぐ1回送る */
    @SuppressLint("MissingPermission")
    private fun sendNow(mode: String) {
        scope.launch {
            val l = runCatching {
                withTimeoutOrNull(30_000) { fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).await() }
            }.getOrNull() ?: runCatching { fused.lastLocation.await() }.getOrNull() ?: return@launch
            lastSent = System.currentTimeMillis()
            Mimamori.send(this@LocService, owner, l.latitude, l.longitude, l.accuracy, maxOf(l.time, System.currentTimeMillis() - 1000), mode, manualUntil())
        }
    }

    /** 親の「今すぐ更新」を待つ */
    private fun listenRequests() {
        reqReg?.remove(); reqReg = null
        val me = owner
        scope.launch {
            val f = Mimamori.fam(this@LocService) ?: return@launch
            val p = prefs
            reqReg = f.collection("locreq").document(me).addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                // 「今から○時間」: 終わりの時刻が変わったら、すぐ切り替える(0なら止める)
                if (snap.contains("until")) {
                    val until = snap.getLong("until") ?: 0L
                    if (until != p.getLong("watchUntil", -1L)) {
                        p.edit().putLong("watchUntil", until).apply()
                        watching = null; apply()
                    }
                }
                val at = snap.getLong("at") ?: return@addSnapshotListener
                if (at <= p.getLong("reqDone", 0L)) return@addSnapshotListener
                p.edit().putLong("reqDone", at).apply()
                if (System.currentTimeMillis() - at > 10 * 60_000L) return@addSnapshotListener
                sendNow("req")
                // 見守りの予定が増えていないか、ついでに読み直す
                scope.launch { runCatching { Sync.fetchOnce(this@LocService) }; watching = null; apply() }
            }
        }
    }

    override fun onDestroy() {
        runCatching { fused.removeLocationUpdates(cb) }
        reqReg?.remove()
        scope.cancel()
        Mimamori.state.value = ""
        super.onDestroy()
    }
}
