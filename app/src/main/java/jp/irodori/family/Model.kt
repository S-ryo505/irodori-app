package jp.irodori.family

import kotlinx.serialization.Serializable

/*
 * データの形は Web版いろどり(index.html) と同じ項目名にしてある。
 * Web版で「書き出し」したJSONをそのまま読み込めて、Firebase の共有データも互換。
 */

@Serializable
data class Member(
    val id: String,
    val name: String,
    val color: String,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class Comment(val id: String, val by: String = "", val text: String = "", val at: Long = 0)

@Serializable
data class Event(
    val id: String,
    val date: String,
    val endDate: String = "",
    val start: String = "",
    val end: String = "",
    val allDay: Boolean = false,
    val title: String = "",
    val members: List<String> = emptyList(),
    val location: String = "",
    val outdoor: Boolean = false,
    val cat: String = "plan",
    val memo: String = "",
    val images: List<String> = emptyList(),
    val comments: List<Comment> = emptyList(),
    /** 個別のお知らせ: 開始の何分前か(0=開始時, 1440=前日)。終日は当日8時が基準 */
    val remind: List<Int> = emptyList(),
    /** この予定のマーク(絵文字)。空ならマークのルールで自動 */
    val icon: String = "",
    /** 略称(ウィジェットの短い札用。空なら頭の2文字) */
    val short: String = "",
    val seriesId: String = "",
    val edited: Boolean = false,
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val autoRemoved: Boolean = false,
    /** みまもり: この予定の前後1時間は、参加する子のスマホが1分ごとに位置を記録 */
    val watch: Boolean = false,
)

@Serializable
data class Lesson(
    val id: String,
    val name: String = "",
    val member: String = "",
    /** 複数人で同じ習い事(例: 姉妹でチアダンス) */
    val members: List<String> = emptyList(),
    val days: List<Int> = emptyList(),
    val start: String = "16:00",
    val end: String = "17:00",
    val location: String = "",
    val outdoor: Boolean = false,
    val auto: Boolean = true,
    val skipHoliday: Boolean = true,
    val remind: List<Int> = emptyList(),
    val short: String = "",
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class Stock(
    val id: String,
    val name: String = "",
    val owner: String = "",
    val days: Int = 30,
    val lastBought: String = "",
    val lead: Int = 5,
    val memo: String = "",
    val shopTrip: String = "",
    val prevBought: String = "",
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class Lunch(
    val id: String,
    val status: Map<String, String> = emptyMap(),
    val menus: Map<String, String> = emptyMap(),
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class Todo(
    val id: String,
    val text: String = "",
    val owner: String = "",
    val due: String = "",
    val done: Boolean = false,
    val doneAt: Long = 0,
    val createdAt: Long = 0,
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class ShopItem(
    val id: String,
    val text: String = "",
    val done: Boolean = false,
    val trip: String = "",
    val by: String = "",
    val sample: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

@Serializable
data class AppData(
    val members: List<Member> = defaultMembers(),
    val events: List<Event> = emptyList(),
    val lessons: List<Lesson> = emptyList(),
    val stocks: List<Stock> = emptyList(),
    val lunch: List<Lunch> = emptyList(),
    val todos: List<Todo> = emptyList(),
    val shop: List<ShopItem> = emptyList(),
    val wishes: List<Wish> = emptyList(),
    val days: List<DayMark> = emptyList(),
    val fprefs: List<FamilyPrefs> = emptyList(),
    val clists: List<CList> = emptyList(),
)

/** 自由に作れるチェックリスト(例: 週末に食べたい物)。家族で共有 */
@Serializable
data class CItem(val id: String, val text: String = "", val note: String = "", val done: Boolean = false, val by: String = "")
@Serializable
data class CList(
    val id: String,
    val title: String = "",
    val memo: String = "",
    val by: String = "",
    val items: List<CItem> = emptyList(),
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

/** 家族で共有する見た目の設定(マークの絵・お弁当の日の色) */
@Serializable
data class FamilyPrefs(
    val id: String = "family",
    val bentoIcon: String = "🍱",
    val bentoBg: String = "",
    val marks: List<MarkRule> = DEFAULT_MARKS,
    /** みまもりの記録を残す日数 */
    val locKeep: Int = 31,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)
/** 古い「ダンス|チア」をチア(📣)とダンス(💃)に分け、卓球(🏓)を足す */
fun upgradeMarks(m: List<MarkRule>): List<MarkRule> {
    val out = mutableListOf<MarkRule>()
    m.forEach { r -> if (r.word == "ダンス|チア") { out += MarkRule("チア", "📣"); out += MarkRule("ダンス", "💃") } else out += r }
    if (out.none { it.word.contains("卓球") }) out += MarkRule("卓球", "🏓")
    return out
}
fun Lesson.who(): List<String> = members.ifEmpty { listOfNotNull(member.ifBlank { null }) }

/** 大事な日の背景色(家族で共有)。id は日付 yyyy-MM-dd */
@Serializable
data class DayMark(val id: String, val color: String = "", val label: String = "", val updatedAt: Long = 0, val deleted: Boolean = false)

/** 予定名に言葉が入っていたら、その絵をカレンダーに出す(「|」で区切ると複数の言葉) */
@Serializable
data class MarkRule(val word: String = "", val icon: String = "")

val DEFAULT_MARKS = listOf(
    MarkRule("誕生日", "🎂"), MarkRule("病院|小児科|健診", "🏥"), MarkRule("歯医者|歯科", "🦷"), MarkRule("遠足|校外学習", "🎒"),
    MarkRule("運動会|体育祭", "🏃"), MarkRule("参観|懇談|面談", "🏫"), MarkRule("テスト|試験", "📝"), MarkRule("プール|水泳|スイミング", "🏊"),
    MarkRule("ピアノ", "🎹"), MarkRule("サッカー", "⚽"), MarkRule("バレー", "🏐"), MarkRule("チア", "📣"), MarkRule("ダンス", "💃"), MarkRule("卓球", "🏓"),
    MarkRule("旅行", "✈️"), MarkRule("習字|書道", "🖌️"), MarkRule("塾", "📚"), MarkRule("ゴミ", "🗑️"),
)
val DAY_COLORS = listOf("#F4A6B8", "#F6CF6B", "#8FD3A8", "#8EC3EE", "#C3A8EC", "#F7B58A")
val EMOJI_CHOICES = listOf(
    "🍱", "🎂", "🏥", "🦷", "🎒", "🏃", "🏫", "📝", "🏊", "🎹", "⚽", "🏐", "🏓", "📣", "💃", "🎀", "🎨", "📚", "🖌️",
    "✈️", "🚗", "🚃", "🏕️", "🎡", "🎤", "🎬", "🛒", "🍽️", "☕", "🎁", "💐", "⭐", "❤️", "⚠️", "📌",
    "💊", "💇", "🗑️", "👔", "👟", "🧺", "🐶", "🎮",
)

/** やりたい・行きたいリスト(家族で共有) */
@Serializable
data class Wish(
    val id: String,
    val title: String = "",
    val kind: String = "do",
    val by: String = "",
    val url: String = "",
    val memo: String = "",
    val images: List<String> = emptyList(),
    val likes: List<String> = emptyList(),
    val done: Boolean = false,
    val doneAt: Long = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
)
val WISH_KINDS = linkedMapOf("do" to "やりたい", "go" to "行きたい", "eat" to "食べたい", "want" to "ほしい")
val REMIND_OPTS = listOf(0 to "開始時", 10 to "10分前", 30 to "30分前", 60 to "1時間前", 120 to "2時間前", 1440 to "前日")
fun remindLabel(m: Int): String = REMIND_OPTS.firstOrNull { it.first == m }?.second ?: if (m % 60 == 0) "${m / 60}時間前" else "${m}分前"

fun defaultMembers() = listOf(
    Member("papa", "パパ", "#34408E"),
    Member("mama", "ママ", "#C8457A"),
    Member("k1", "長女", "#2E84A3"),
    Member("k2", "次女", "#E98D4D"),
    Member("k3", "三女", "#9A8BCF"),
)

/** この端末だけの設定(家族共有しない) */
@Serializable
data class Settings(
    val viewer: String = "all",
    val startView: String = "month",
    val notifyToday: String = "07:00",
    val notifyTomorrow: String = "20:30",
    val notifyOn: Boolean = true,
    val shopDays: List<Int> = listOf(6),
    val textSize: Int = 0,
    val showTime: Boolean = false,
    val useGps: Boolean = true,
    val locName: String = "",
    val locLat: Double = 0.0,
    val locLon: Double = 0.0,
    val fbConfig: String = "",
    val familyId: String = "",
    val charMember: String = "k2",
    val voiceRate: Float = 1.05f,
    val voicePitch: Float = 1.3f,
    val seeded: Boolean = false,
    val hideSampleNote: Boolean = false,
    /** きょう画面の並び順・非表示(この端末だけ) */
    val homeOrder: List<String> = listOf("today", "hourly", "chara", "tomorrow", "shop", "todo", "week"),
    val homeHidden: List<String> = emptyList(),
    /** この先1週間: list=きょうから7日の一覧 / grid=月〜日の7列(ウィジェットと同じ) */
    val weekStyle: String = "list",
    /** ウィジェットで表示する人(ウィジェット上の丸ボタンで切り替え) */
    val widgetViewer: String = "all",
    /** 個別のお知らせを受け取る範囲: mine=自分に関係する予定 / all=全員 / off=受け取らない */
    val remindScope: String = "mine",
    /** 裏での読み込み: どこまで読んだか(更新時刻) と、最後に読めた時刻 */
    /** 予定の見た目: solid=人の色で塗りつぶし＋白文字(2人なら上下で色分け) / tint=うす塗り＋左に色の線 */
    val evStyle: String = "solid",
    /** 週ウィジェットで見る週の数(1 か 3) */
    val wWeeks: Int = 1,
    /** 月ウィジェットで見ている月(yyyy-MM)。空なら今月 */
    val wMonth: String = "",
    val syncCursor: Long = 0,
    val lastSync: Long = 0,
    /** お弁当の日のマークと、その日の背景色(空なら色なし)。この端末だけ */
    val bentoIcon: String = "🍱",
    val bentoBg: String = "",
    /** マークのルール(言葉→絵)。この端末だけ */
    val marks: List<MarkRule> = DEFAULT_MARKS,
    /** みまもり: この端末の持ち主(メンバーID)と、位置を共有するか */
    val locOwner: String = "",
    val locOn: Boolean = false,
    /** みまもりの地図: 航空写真にするか / 地図に出さない人 */
    val mapAerial: Boolean = false,
    val mapHidden: List<String> = emptyList(),
)

@Serializable
data class Weather(
    val at: Long = 0,
    val place: String = "",
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val curTemp: Double? = null,
    val curCode: Int? = null,
    val dTime: List<String> = emptyList(),
    val dCode: List<Int> = emptyList(),
    val dMax: List<Double> = emptyList(),
    val dMin: List<Double> = emptyList(),
    val dPop: List<Int> = emptyList(),
    val dWind: List<Double> = emptyList(),
    val hTime: List<String> = emptyList(),
    val hTemp: List<Double> = emptyList(),
    val hPop: List<Int> = emptyList(),
    val hCode: List<Int> = emptyList(),
    val hWind: List<Double> = emptyList(),
)

data class DayWx(val code: Int, val max: Double, val min: Double, val pop: Int, val wind: Double)
data class HourWx(val h: Int, val t: Double, val pop: Int, val code: Int, val wind: Double)
data class Advice(val lv: Int, val text: String)
data class LunchInfo(val m: Member, val st: String, val menu: String)
data class ShopRow(val kind: String, val id: String, val name: String, val on: Boolean, val sub: String)
data class Trip(val d: String, val n: String, val isToday: Boolean)
