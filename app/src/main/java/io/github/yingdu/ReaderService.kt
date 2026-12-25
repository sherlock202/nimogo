package io.github.yingdu

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.OpenableColumns
import io.github.jaredmdobson.concentus.OpusDecoder
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 前台服务：手机锁屏、放进口袋时也能保持连接、响应镜腿翻页。
 * 书、分页、进度、眼镜连接都放在这里，界面只负责展示和操作。
 */
class ReaderService : Service(), NimoListener, AppHost {

    inner class LocalBinder : Binder() { val service: ReaderService get() = this@ReaderService }

    interface UiListener {
        fun onReaderChanged()
        /** 眼镜上双击左镜腿打开了场景助手：手机在前台时进入黑屏模式。 */
        fun onAssistStartedFromGlasses() {}
    }

    /** 眼镜当前显示什么。APP = 一个全屏功能（小游戏、表盘……），见 activeApp。 */
    enum class AppMode { READER, DASHBOARD, APP }

    companion object {
        /** 自动亮度平滑过渡用多久（毫秒；官方 app 是 4 秒）。 */
        const val BRIGHTNESS_FADE_MS = 4000L
        const val HIDE_SCREEN_OFF = 1
        /** 关屏收起时来通知：从屏幕亮起算，亮多久再关回去。 */
        const val NOTIFY_LIT_MS = 5_000L
        /** 连续通知最多盖这么久：后来每条只更新内容，不再把总时长往后延（否则活跃群聊里弹窗永远不关）。 */
        const val NOTIFY_MAX_TOTAL_MS = 30_000L
        const val OFFLINE_MAX = 5
        private const val DAY_MS = 24 * 3600_000L
        /** 关屏收起时，眼镜上待机的第一屏多久检查一次要不要更新。 */
        const val STANDBY_REFRESH_MS = 30_000L
        /** 看板开着时，天气最多这么久取一次。 */
        const val WEATHER_INTERVAL_MS = 4 * 60 * 60_000L
        const val WEATHER_RETRY_MS = 10 * 60_000L
        const val OFFLINE_MAX_AGE_MS = 120_000L
        /** 全天记忆：一直没转成文字的录音最多留多久（之后删掉，不在手机上长期留录音）。 */
        const val PENDING_KEEP_MS = 24 * 3600_000L
        const val HIDE_HOME = 2
        /** 萤读自己退回主界面后，这么久内眼镜报的「主界面被点亮」不算用户点亮。 */
        /** AI 代理：有命令在处理时多久查一次回复；命令最多跟多久。 */
        /** 即时翻译用大模型：一句的上限（gpt-oss 这类会先想一下，留够余量）和超时。 */
        const val TR_MAX_TOKENS = 1000
        const val TR_TIMEOUT_MS = 10_000
        const val AGENT_POLL_MS = 60_000L
        const val AGENT_KEEP_MS = 3 * 24 * 3600_000L
        const val QUIT_HOME_IGNORE_MS = 3_000L
        /** 通知监听服务通过它把手机通知、导航信息交给我们。 */
        var instance: ReaderService? = null
        /** NimoGo 的界面在前台时，通知不用再拉一个连接界面。 */
        @Volatile var uiVisible = false
        private const val CHANNEL_ID = "reader"
        private const val NOTIF_ID = 1
        private const val PREFS = "reader"
        private const val MAX_LOG = 60
        const val ACTION_PREV = "io.github.yingdu.PREV"
        const val ACTION_NEXT = "io.github.yingdu.NEXT"
        const val ACTION_AUTO = "io.github.yingdu.AUTO"
        /** 通知监听在服务没起来时把一条通知交过来。 */
        const val ACTION_NOTIFY = "io.github.yingdu.NOTIFY"
    }

    private val binder = LocalBinder()
    override val main = Handler(Looper.getMainLooper())
    override val io: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor()
    override val context: Context get() = this
    private lateinit var client: NimoClient
    var uiListener: UiListener? = null

    // ---------- 状态（只在主线程读写） ----------
    var linkState = LinkState.DISCONNECTED; private set
    var battery = -1; private set
    var firmware = ""; private set
    var book: Book? = null; private set
    var bookUri: String? = null; private set
    var loading = false; private set
    private var paginator: Paginator? = null
    /** 当前屏幕顶部是全书的第几行。 */
    var topLine = 0; private set
    var autoFlip = false; private set
    val logLines = ArrayDeque<String>()

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    /** 显示页面：提词器页面更大（提词器一屏 5 行、每行约 28 字），笔记页面较小。 */
    var displayPage: DisplayPage
        get() = if (prefs.getString("displayPage", "PROMPTER") == "NOTE") DisplayPage.NOTE else DisplayPage.PROMPTER
        private set(v) = prefs.edit().putString("displayPage", v.name).apply()

    // 两种页面各自保存一套排版参数
    private val layoutSuffix get() = if (displayPage == DisplayPage.NOTE) "" else "_prompter"
    /**
     * 阅读用图片显示（推荐）：和看板在同一个眼镜页面里，切换不闪屏，也没有提词器的边框和状态行。
     * 关掉则用提词器或笔记页显示文字。
     */
    var readerAsImage: Boolean
        get() = prefs.getBoolean("readerAsImage3", true)
        private set(v) = prefs.edit().putBoolean("readerAsImage3", v).apply()
    /** 眼镜字号（字高像素，12～32，每 1px 一档）；图片显示的阅读和看板都用它。v2.0 选了「大」的沿用为 24px。 */
    var glassesFontPx: Int
        get() = prefs.getInt("glassesFontPx", if (prefs.getInt("readerSize2", 0) == 1) 24 else GlassesFonts.DEFAULT_PX)
            .coerceIn(GlassesFonts.MIN_PX, GlassesFonts.MAX_PX)
        private set(v) = prefs.edit().putInt("glassesFontPx", v.coerceIn(GlassesFonts.MIN_PX, GlassesFonts.MAX_PX)).apply()

    /**
     * 眼镜上现在是不是图片显示：设成图片、但语音跟读时用文字（提词器），排版也要按文字的行数、字数来
     * （2026-10-21：跟读时还按图片的 7 行排，提词器只显示 5 行，正在念的行跑到了最下面，选「倒数第二行」时干脆看不到）。
     */
    val showingImage get() = readerAsImage && !followOn

    var charsPerLine: Int
        get() = if (showingImage) ReaderImage.layout(glassesFontPx).charsPerLine
                else prefs.getInt("charsPerLine$layoutSuffix", if (displayPage == DisplayPage.NOTE) 16 else 27)
        private set(v) = prefs.edit().putInt("charsPerLine$layoutSuffix", v).apply()
    var linesPerPage: Int
        get() = if (showingImage) ReaderImage.layout(glassesFontPx).rows
                else prefs.getInt("linesPerPage$layoutSuffix", if (displayPage == DisplayPage.NOTE) 3 else 5)
        private set(v) = prefs.edit().putInt("linesPerPage$layoutSuffix", v).apply()

    /** 眼镜一直拒绝打开提词器页面：阅读改用图片显示（和看板同一个页面，不受提词器影响）。 */
    override fun onPrompterRefused() {
        // 场景助手只能用提词器：过一会儿再开（不改阅读的显示方式）
        if (holdsPrompter) { log("${activeApp?.title}：眼镜暂时不让打开提词器页面，2 秒后再试"); main.postDelayed(restoreCheck, 2_000); return }
        log("眼镜不让打开提词器页面（设备忙），阅读改用图片显示。重启眼镜后可以在「阅读显示」里改回提词器文字")
        if (!readerAsImage) toggleReaderImage()
        if (appMode == AppMode.READER) pushPage()
        notifyUi()
    }

    /** 代理消息：长按右镜腿不退出，退出后会再打开。场景助手的长按就是退出，并结束这一场。阅读长按也是退出。 */
    override fun keepPrompterOnLongPress(): Boolean = !glassesPaused && activeApp === agentMsg

    /** 只能用提词器的全屏功能：场景助手、聊天、代理的消息。语音菜单在看板上，不在这里。 */
    private val holdsPrompter get() = activeApp.let { it != null && (it === assist || it === chat || it === agentMsg) }

    override fun onPrompterRestore() {
        if (!glassesPaused && (appMode == AppMode.READER || holdsPrompter)) {
            restoreTries = 0
            pushPage()
            main.removeCallbacks(restoreCheck); main.postDelayed(restoreCheck, 3_000)
        }
    }

    /**
     * 长按后重新打开提词器，3 秒后看一眼：没打开成功（眼镜还在忙着退出、回了状态 7……）就再开一次，最多 3 次，
     * 免得长按后停在官方主界面、看起来像退出了（2026-10-23：场景助手里长按镜腿还是退出了）。
     */
    private var restoreTries = 0
    private val restoreCheck: Runnable = Runnable {
        if (glassesPaused || linkState != LinkState.READY || !(appMode == AppMode.READER && activeApp == null || holdsPrompter)) return@Runnable
        if (client.enteredAppId() == NimoProtocol.APP_ID_PROMPTER || (appMode == AppMode.READER && readerAsImage && !followOn)) return@Runnable
        if (++restoreTries > 3) { log("长按后重新打开提词器失败 3 次：在手机上点「恢复显示」或重新开始"); return@Runnable }
        log("长按后提词器没打开：再开一次（第 $restoreTries 次）")
        pushPage()
        main.postDelayed(restoreCheck, 3_000)
    }

    fun toggleReaderImage() {
        readerAsImage = !readerAsImage
        log(if (readerAsImage) "阅读改用图片显示" else "阅读改用文字页面显示")
        repaginate(currentOffset())
    }

    fun adjustGlassesFont(delta: Int) = setGlassesFont(glassesFontPx + delta)

    fun setGlassesFont(px: Int) {
        val v = px.coerceIn(GlassesFonts.MIN_PX, GlassesFonts.MAX_PX)
        if (v == glassesFontPx) return
        glassesFontPx = v
        val lay = ReaderImage.layout(v)
        log("眼镜字号：${v}px（一屏 ${lay.rows} 行 × ${lay.charsPerLine} 字）")
        lastPushedDash = ""
        if (book != null) repaginate(currentOffset()) else pushPage()
    }
    var autoFlipSeconds: Int
        get() = prefs.getInt("autoFlipSeconds", 15)
        set(v) { prefs.edit().putInt("autoFlipSeconds", v.coerceIn(1, 600)).apply() }
    /** 自动滚动时每次前进几行；0 表示整页。 */
    var scrollLines: Int
        get() = prefs.getInt("scrollLines", 0)
        set(v) { prefs.edit().putInt("scrollLines", v.coerceIn(0, 20)).apply() }
    /** 文字显示时，把眼镜字库里没有的字换成能显示的写法（默认开）。阅读和讲稿里的繁体换成简体。 */
    var textFallback: Boolean
        get() = prefs.getBoolean("textFallback", true)
        set(v) { prefs.edit().putBoolean("textFallback", v).apply(); pushPage() }
    private val glyphFallback by lazy { GlyphFallback(runCatching { assets.open("follow/simplify.txt").bufferedReader().readText() }.getOrDefault("")) }
    /** 先统一整理（互换漢字、看不见的字符，见 TextClean），再补缺字。 */
    private fun glassesText(s: String) = TextClean.clean(s).let { if (textFallback) glyphFallback.apply(it) else it }
    /** 手机通知、阅读、讲稿：繁体换成简体。眼镜字库有的繁体也不齐（義能显示，惡、從不能），所以阅读和讲稿整段换。 */
    private val notifySimplify by lazy { GlyphFallback(runCatching { assets.open("follow/t2s.txt").bufferedReader().readText() }.getOrDefault("")) }
    /** 先补日文缺字（駅→驛），再把繁体换成简体（驛→驿、惡→恶、從→从）。 */
    private fun readingText(s: String) = TextClean.clean(s).let { if (textFallback) notifySimplify.apply(glyphFallback.apply(it)) else it }

    var showProgress: Boolean
        get() = prefs.getBoolean("showProgress", false)
        set(v) { prefs.edit().putBoolean("showProgress", v).apply(); pushPage() }

    // ---------- 仪表盘 ----------
    /** 阅读或看板（记在设置里）；打开全屏功能时 appMode 是 APP，关掉后回到这里。 */
    private var baseMode: AppMode
        get() = runCatching { AppMode.valueOf(prefs.getString("appMode", "READER")!!) }.getOrDefault(AppMode.READER).let { if (it == AppMode.APP) AppMode.READER else it }
        set(v) = prefs.edit().putString("appMode", v.name).apply()
    val appMode: AppMode get() = if (activeApp != null) AppMode.APP else baseMode

    // ---------- 全屏功能 ----------

    /** 正在眼镜上显示的全屏功能。 */
    var activeApp: GlassesApp? = null; private set
    /** 小游戏（按首页的顺序）。 */
    val games: List<GameApp> by lazy { Games.all(this) }
    val clock by lazy { ClockApp(this) }
    val pomodoro by lazy { PomodoroApp(this) }
    val workout by lazy { WorkoutApp(this) }
    val eyes by lazy { EyeRestApp(this) }
    val party by lazy { PartyApp(this) }
    val study by lazy {
        CardsApp(this, { cardDecks() }, { cardFrontSec() }, { cardBackSec() }, { cardAuto() }, { cardInvert() },
            { id -> prefs.getInt("cardPos_$id", 0) }, { id, i -> prefs.edit().putInt("cardPos_$id", i).apply() }) { on ->
            if (on) studyMediaOn() else studyMediaOff()
        }
    }
    /** 导航（NimoGo：Google Navigation SDK 的逐向数据画到眼镜上）。导航开始时自动在眼镜上打开，结束后收回。 */
    val nav by lazy {
        navCreated = true
        // 开始导航时让服务以前台方式常驻（没连眼镜、只是绑定着的时候，离开萤读服务就会被销毁，导航也跟着停）
        NavApp(this, { keepForNav(); openApp(it) }, { if (activeApp === it) closeApp() }).also { n ->
            n.voiceMic = { on -> navWantsMic = on; glassesMic(on) }
            n.voiceLang = { memGet("asrLang", "zh").let { if (it == "auto") "" else it } }
        }
    }
    private var navCreated = false

    /**
     * 导航开始时让服务常驻前台。前台服务的类型是「连接设备」，Android 12 起要先有蓝牙权限，
     * 没有就不切前台（否则系统直接让 app 崩溃）；导航本身由 Navigation SDK 自己的前台服务撑着。
     */
    private fun keepForNav() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            log("导航：没有蓝牙权限，服务不切到前台（先连一次眼镜就好）"); return
        }
        runCatching { startForegroundService(Intent(this, ReaderService::class.java)) }.onFailure { log("导航：服务切前台失败：$it") }
    }
    /** 实时字幕（用全天记忆里设置的转文字服务）。 */
    val captions by lazy { CaptionsApp(this, object : CaptionsApp.Env {
        override fun asr() = if (asrLocal) Triple(asrBase(), "", asrModel()) else memGet("asrKey").takeIf { it.isNotEmpty() }?.let { Triple(asrBase(), it, asrModel()) }
        override fun language() = memGet("asrLang", "zh").let { if (it == "auto") "" else it }
        override fun setMic(on: Boolean) { captionsWantMic = on; glassesMic(on) }
        override fun isMe(v: Speakers.Voice?) = memIsMe(v)
        override fun denoise() = memDenoise
    }) }

    override fun popup(title: String, text: String) { if (linkState == LinkState.READY) client.sendNotification(title, text) }

    // ---------- 私人定制（NimoGo）：填了作者发的密钥才能用更多场景，见 License ----------

    /** 这台手机的设备码（客户发给作者买密钥用）。 */
    val deviceCode: String by lazy {
        License.deviceCode(android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty())
    }
    var licenseKey: String
        get() = prefs.getString("licenseKey", "").orEmpty()
        set(v) { prefs.edit().putString("licenseKey", v.trim()).apply(); licensedCache = null; notifyUi() }
    private var licensedCache: Boolean? = null
    /** 开通了私人定制（密钥是给这台手机签的）。 */
    val licensed: Boolean get() = licensedCache ?: License.verify(licenseKey, deviceCode).also { licensedCache = it }

    // ---------- AI 代理收件箱（NimoGo）：长按左镜腿说命令 → GitHub 私有仓库的 Issue → 代理做完写评论 → 眼镜上提醒，见 AgentInbox ----------

    private val agentPrefs by lazy { getSharedPreferences("agent", MODE_PRIVATE) }
    fun agentGet(k: String, def: String = ""): String = agentPrefs.getString(k, def) ?: def
    fun agentSet(k: String, v: String) { agentPrefs.edit().putString(k, v.trim()).apply(); notifyUi(); if (k == "repo" || k == "token") agentPollSoon() }
    var agentEnabled: Boolean
        get() = agentPrefs.getBoolean("enabled", false)
        set(v) { agentPrefs.edit().putBoolean("enabled", v).apply(); notifyUi(); if (v) agentPollSoon() }
    val agentName: String get() = agentGet("name", "Muse").ifEmpty { "Muse" }
    val agentLabel: String get() = agentGet("label", "nimogo")
    val agentReady: Boolean get() = AgentInbox.validRepo(agentGet("repo")) && agentGet("token").isNotEmpty()
    val agentCommands: MutableList<AgentCommand> by lazy { AgentCommand.listFromJson(agentPrefs.getString("cmds", null)) }
    private fun agentSave() { agentPrefs.edit().putString("cmds", AgentCommand.listToJson(agentCommands.take(30))).apply() }
    private var agentWantsMic = false
    private var menuWantsMic = false
    private var navWantsMic = false
    var agentError = ""; private set
    var agentCheckedAt = 0L; private set

    val agent by lazy { AgentApp(this, object : AgentApp.Env {
        override fun name() = agentName
        override fun setMic(on: Boolean) { agentWantsMic = on; glassesMic(on) }
        override fun asrReady() = LocalAsr.ready()
        override fun language() = memGet("asrLang", "zh").let { if (it == "auto") "" else it }
        override fun waiting() = agentCommands.firstOrNull { it.confirm.isNotEmpty() }
        override fun send(text: String, replyTo: Int?, done: (String?, Int?) -> Unit) = agentSend(text, replyTo, done)
    }).also { a -> a.closeSelf = { if (activeApp === a) closeApp() } } }

    /** 发命令（replyTo 不为 null 时回复那条命令）。done 在主线程：错误信息（成功为 null）、Issue 编号。 */
    fun agentSend(text: String, replyTo: Int?, done: (String?, Int?) -> Unit) {
        if (!agentReady) { done("先在「AI 代理」里填仓库和令牌", null); return }
        val repo = agentGet("repo"); val token = agentGet("token"); val label = agentLabel
        val now = System.currentTimeMillis()
        val at = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).format(java.util.Date(now))
        io.execute {
            val r = runCatching {
                if (replyTo != null) {
                    AgentInbox.comment(repo, token, replyTo, AgentInbox.replyBody(text))
                    // 回复也追加到 Issue 正文：代理只读地列 Issue 就能看到（Muse 读评论每次都要审批）
                    runCatching { AgentInbox.appendReply(repo, token, replyTo, at, text) }
                        .onFailure { e -> main.post { log("$agentName：回复追加到 #$replyTo 正文失败：${e.message}") } }
                    replyTo
                }
                else AgentInbox.create(repo, token, label, AgentInbox.title(text), AgentInbox.issueBody("c$now", at, text))
            }
            main.post {
                r.onSuccess { n ->
                    if (replyTo != null) agentCommands.firstOrNull { it.number == n }?.let { it.confirm = ""; it.open = true; it.log.add("我：$text") }
                    else agentCommands.add(0, AgentCommand(n, text, now).apply { log.add("我：$text") })
                    agentSave()
                    log("$agentName：" + (if (replyTo != null) "回复 #$n" else "新命令 #$n") + "：${text.take(30)}")
                    agentPollSoon(60_000)
                    done(null, n)
                }.onFailure {
                    val e = it.message ?: it.javaClass.simpleName
                    log("$agentName：发送失败：$e"); done(e, null)
                }
                notifyUi()
            }
        }
    }

    // ---- 代理改发手机通知（「NimoGo #4：……」）：NimoGo 替它写回 GitHub，代理就只读不写、不用每次审批 ----

    /** 收代理的手机通知（默认开）。 */
    var agentRelayOn: Boolean
        get() = agentPrefs.getBoolean("relay", true)
        set(v) { agentPrefs.edit().putBoolean("relay", v).apply(); notifyUi() }
    /** 代理 app 的包名（Muse from Meta：com.facebook.aura）。 */
    val agentRelayPkg: String get() = agentGet("relayPkg", "com.facebook.aura").ifEmpty { "com.facebook.aura" }

    /**
     * 一条手机通知：是代理发来的「NimoGo #编号：……」就替它写成那条命令的评论（不是「需要确认」的顺便关掉 Issue），
     * 再马上查一次评论，照常显示到眼镜上（提词、场景助手开着时照样先不打扰）。
     * 返回 (这条通知不用再按普通通知转发, 给「最近收到的通知」看的说明)。
     */
    fun agentRelay(pkg: String, texts: List<String?>): Pair<Boolean, String> {
        if (pkg != agentRelayPkg.trim()) return false to ""
        if (!agentRelayOn) return false to "是$agentName，但没开「收$agentName 的通知」"
        val (n, body) = AgentInbox.parseRelay(*texts.toTypedArray()) ?: return false to "是$agentName，不是「NimoGo #编号：」开头，按普通通知处理"
        val c = agentCommands.firstOrNull { it.number == n } ?: return false to "#$n 不是这台手机发的命令，按普通通知处理"
        if (!agentReady) return false to "#$n：还没填仓库和令牌，写不回去"
        val key = AgentInbox.relayKey(n, body)
        if (key in c.museKeys) return true to "#$n 已经写回过（通知刷新或重发），跳过"
        c.museKeys.add(key); while (c.museKeys.size > 10) c.museKeys.removeAt(0)
        c.open = true
        agentSave()
        val confirm = AgentInbox.needsConfirm(body)
        val repo = agentGet("repo"); val token = agentGet("token")
        log("$agentName：收到 #$n 的消息（${body.length} 字），写回 GitHub" + if (confirm) "（等你确认）" else "并关闭")
        io.execute {
            val r = runCatching {
                AgentInbox.comment(repo, token, n, AgentInbox.relayBody(body))
                if (!confirm) AgentInbox.close(repo, token, n)
            }
            main.post {
                r.onSuccess { agentPollSoon(500) }
                    .onFailure { e ->
                        // 写不回去（没网之类）：先直接显示；去掉记录，代理重发时再写
                        c.museKeys.remove(key); agentSave()
                        agentError = "替$agentName 写回 #$n 失败：${e.message}"
                        log("$agentName：$agentError")
                        agentShow(n, body, confirm)
                    }
                notifyUi()
            }
        }
        return true to "#$n：替$agentName 写回 GitHub" + if (confirm) "（等你确认）" else "并关闭"
    }

    /** 代理的消息在眼镜上一直显示、按右镜腿才关（默认开）；关掉时和普通通知一样几秒后消失。 */
    var agentSticky: Boolean
        get() = agentPrefs.getBoolean("sticky", true)
        set(v) { agentPrefs.edit().putBoolean("sticky", v).apply(); notifyUi() }

    val agentMsg: AgentMessageApp by lazy {
        AgentMessageApp(this, object : AgentMessageApp.Env {
            override fun name() = agentName
            // 左单击回复等确认的那条：直接叫出「对 AI 代理说话」（它会先显示要确认的事）
            override fun reply(number: Int) { if (agentReady) openApp(agent) else closeApp() }
        }).also { m -> m.closeSelf = { if (activeApp === m) closeApp() } }
    }

    /**
     * 把代理的一条回复显示到眼镜上（2026-10-27：不要自动消失，按右镜腿才关）。
     * 别的全屏功能（导航、AI 代理说话中……）开着时先照常弹一下，那个功能关掉后再一直显示；眼镜没连着时连上后再显示。
     */
    private fun agentShow(n: Int, body: String, confirm: Boolean) {
        val sum = AgentInbox.summary(body)
        if (!agentSticky) {
            onPhoneNotification("$agentName #$n", if (confirm) "等你确认" else "", sum + if (confirm) "（叫出$agentName：右确认 左取消）" else "")
            return
        }
        agentMsg.add(n, AgentInbox.display(body).ifEmpty { sum }, confirm)
        val cur = activeApp
        when {
            cur === agentMsg -> {}
            linkState != LinkState.READY -> log("$agentName：#$n 的消息等眼镜连上后显示")
            cur != null -> {
                log("$agentName：#$n 的消息先弹一下，「${cur.title}」关掉后再一直显示")
                onPhoneNotification("$agentName #$n", if (confirm) "等你确认" else "", sum)
            }
            else -> openApp(agentMsg)
        }
    }

    /** 还有没看的代理消息、眼镜空着：显示出来（别的功能关掉后、眼镜重新连上后）。 */
    private fun agentShowPending(): Boolean {
        if (!agentSticky || !agentMsg.pending || activeApp != null || linkState != LinkState.READY || agentQuiet) return false
        openApp(agentMsg)
        return true
    }

    /** 最近收到的手机通知（只在内存里，排查用：看代理的通知从哪个 app 来、正文有多长、认没认出来）。 */
    class SeenNotice(val at: Long, val pkg: String, val label: String, val title: String, val len: Int, val preview: String, val verdict: String)
    val notifySeen = ArrayDeque<SeenNotice>()
    fun noteSeen(pkg: String, label: String, title: String, text: String, verdict: String) {
        notifySeen.addFirst(SeenNotice(System.currentTimeMillis(), pkg, label, title.take(30), text.length, text.take(40), verdict))
        while (notifySeen.size > 20) notifySeen.removeLast()
        if (pkg == agentRelayPkg.trim()) { log("通知：$label（$pkg）${text.length} 字" + if (verdict.isNotEmpty()) " · $verdict" else ""); notifyUi() }
    }

    /** 提词（演讲模式、语音跟读）、场景助手开着时不打扰：代理的回复先不显示、也不算看过，结束后再提醒。 */
    private val agentQuiet get() = quietWhileReading && (prompting || assistOnGlasses || chatOnGlasses)
    private var agentPolling = false
    private val agentPoll = Runnable { agentPollNow() }
    fun agentPollSoon(delayMs: Long = 3_000) { main.removeCallbacks(agentPoll); main.postDelayed(agentPoll, delayMs) }

    /** 查还开着的命令有没有新评论（有开着的命令时每分钟一次）。 */
    fun agentPollNow() {
        main.removeCallbacks(agentPoll)
        if (!agentReady || agentPolling) return
        val now = System.currentTimeMillis()
        val todo = agentCommands.filter { it.open && now - it.at < AGENT_KEEP_MS }.map { it.number }
        if (todo.isEmpty()) return
        agentPolling = true
        val repo = agentGet("repo"); val token = agentGet("token")
        io.execute {
            val got = todo.map { n -> n to runCatching { AgentInbox.comments(repo, token, n) to AgentInbox.isOpen(repo, token, n) } }
            main.post {
                agentPolling = false
                agentCheckedAt = System.currentTimeMillis()
                for ((n, r) in got) {
                    val c = agentCommands.firstOrNull { it.number == n } ?: continue
                    r.onSuccess { (cs, open) ->
                        agentError = ""
                        val fresh = cs.filter { it.id > c.lastCommentId }.sortedBy { it.id }
                        for (cm in fresh) {
                            if (agentQuiet) { log("$agentName：#$n 有新回复，提词 / 场景助手结束后再提醒"); break }
                            c.lastCommentId = cm.id
                            c.log.add("$agentName：" + cm.body.trim())
                            val sum = AgentInbox.summary(cm.body)
                            if (AgentInbox.needsConfirm(cm.body)) c.confirm = cm.body else { c.result = sum; c.confirm = "" }
                            log("$agentName：#$n 回复：$sum")
                            agentShow(n, cm.body, c.confirm.isNotEmpty())
                        }
                        // 关了、而且回复都提醒过了，才算做完
                        c.open = open || cs.any { it.id > c.lastCommentId }
                    }.onFailure { agentError = it.message ?: it.javaClass.simpleName; log("$agentName：查回复失败：$agentError") }
                }
                agentSave(); notifyUi()
                if (agentCommands.any { it.open && System.currentTimeMillis() - it.at < AGENT_KEEP_MS }) main.postDelayed(agentPoll, AGENT_POLL_MS)
            }
        }
    }

    /** 测试连接（后台），结果在主线程回调。 */
    fun agentTest(done: (String) -> Unit) {
        val repo = agentGet("repo"); val token = agentGet("token")
        if (!AgentInbox.validRepo(repo)) { done("仓库要写成「用户名/仓库名」"); return }
        if (token.isEmpty()) { done("还没填令牌"); return }
        io.execute {
            val r = runCatching { AgentInbox.test(repo, token) }
            main.post { done(r.fold({ "连上了：$it" }, { "连不上：${it.message}" })) }
        }
    }

    fun agentForget(n: Int) { agentCommands.removeAll { it.number == n }; agentSave(); notifyUi() }

    /** 左长按：语音菜单里是上一项。不再用来叫 AI 代理（用语音菜单说「代理」）。 */
    override fun onLongPressLeft(): Boolean {
        if (activeApp === voiceMenu) { voiceMenu.previous(); return true }
        if (onOfficialHome()) { log("主界面上左长按：没有这个操作"); return true }
        return false
    }

    private fun callAgent(how: String): Boolean {
        if (!agentReady) { log("$agentName：还没填仓库和令牌（「AI 代理」）"); return false }
        if (prompting || activeApp === assist || activeApp === chat) { log("提词 / 场景助手 / 聊天开着：$how 不叫 $agentName"); return true }
        if (activeApp === agent) return true
        log("$how：对 $agentName 说命令")
        openApp(agent)
        return true
    }

    /**
     * 双击左镜腿：打开场景助手（用现在选好的场景）。提词、跟读时不打断，仍按原来的双击（上一章）。
     * 返回 true 表示这个双击用掉了。
     */
    private fun callAssist(how: String): Boolean {
        if (prompting || activeApp === assist) return false
        if (linkState != LinkState.READY) { log("$how：眼镜还没连上，打不开场景助手"); return true }
        if (!assistAsrReady()) {
            log("$how：场景助手还不能开始（离线模型没下载，也没设在线转文字）")
            onPhoneNotification("场景助手", "", "还不能开始：先下载离线转文字模型，或设好在线转文字。")
            return true
        }
        log("$how：打开场景助手「${assistScene.name}」")
        openApp(assist)
        uiListener?.onAssistStartedFromGlasses()
        return true
    }

    /**
     * 看板显示着时右双击：语音菜单。念功能名就启动（阅读、番茄钟、表盘、字幕、场景助手、小游戏……），不用拿手机。
     */
    /** 从系统原生看板（官方主界面）打开的：关掉菜单要回到那里，不要改成 NimoGo 的看板。 */
    private var menuFromHome = false

    private fun callVoiceMenu(how: String) {
        if (activeApp === voiceMenu) return
        val busy = activeApp
        if (busy != null) { log("$how：${busy.title} 开着，不打开语音菜单"); return }
        if (!onOfficialHome() && how.startsWith("主界面")) { log("$how：不在系统看板，不打开语音菜单"); return }
        if (linkState != LinkState.READY) { log("$how：眼镜还没连上，打不开语音菜单"); return }
        menuFromHome = onOfficialHome()
        log("$how：打开语音菜单")
        openApp(voiceMenu)
    }

    /** 关掉语音菜单。从系统看板打开的，回到系统看板。 */
    private fun closeVoiceMenu() {
        val home = menuFromHome
        menuFromHome = false
        if (activeApp !== voiceMenu) return
        if (home && baseMode == AppMode.DASHBOARD) {
            activeApp = null
            voiceMenu.onClose()
            log("关掉语音菜单：回到系统看板")
            pauseGlasses()
            return
        }
        closeApp()
    }

    /** 导航页长按会让眼镜先退出页面，紧跟着可能再来一次退出。这段时间里把看板叫回来，不把看板收起。 */
    private var menuReturnUntil = 0L

    private fun closeMenuToDash() {
        log("右镜腿长按：关掉语音菜单，回到看板")
        menuReturnUntil = android.os.SystemClock.uptimeMillis() + 2_000
        if (menuFromHome) { closeVoiceMenu(); return }
        client.retryNextEnter()
        if (activeApp === voiceMenu) closeApp() else pushDashboard(force = true)
    }

    private val menuPinyin by lazy {
        runCatching { PinyinTable(assets.open("follow/pinyin.txt").bufferedReader().readText()) }.getOrNull()
    }

    val voiceMenu: VoiceMenuApp by lazy { VoiceMenuApp(this, object : VoiceMenuApp.Env {
        override fun asrReady() = LocalAsr.ready()
        override fun language() = memGet("asrLang", "zh").let { if (it == "auto") "" else it }
        override fun setMic(on: Boolean) { menuWantsMic = on; glassesMic(on) }
        override fun pinyin(c: Char) = menuPinyin?.of(c)
        override fun commands() = VoiceMenu.commands(agentName, games.map { it.title })
        override fun ringOrder() = menuOrder()
        override fun ringHidden() = menuHidden()
        override fun launch(id: String) = launchVoice(id)
        override fun setRing(on: Boolean) { if (on) menuMediaOn() else menuMediaOff() }
        override fun holdHead(on: Boolean) {
            menuHoldsHead = on
            if (on) suspendHeadUp() else if (!notifyLit) restoreHeadUp()
        }
    }).also { a -> a.closeSelf = { if (activeApp === a) closeVoiceMenu() } } }

    /** 语音菜单的顺序。没存过的用默认；后来新加的功能补在最后。 */
    fun menuOrder(): List<String> {
        val saved = prefs.getString("menuOrder", null)?.split(',')?.filter { it in VoiceMenu.RING }.orEmpty()
        return saved + VoiceMenu.RING.filter { it !in saved }
    }

    /** 不显示在眼镜菜单上的功能。说名字仍然能打开。 */
    fun menuHidden(): Set<String> =
        prefs.getString("menuHidden", "").orEmpty().split(',').filter { it in VoiceMenu.RING }.toSet()

    fun menuShown(id: String) = id !in menuHidden()

    fun menuRows(): List<VoiceCommand> {
        val all = VoiceMenu.commands(agentName, emptyList())
        return menuOrder().mapNotNull { id -> all.find { it.id == id } }
    }

    fun setMenuShown(id: String, on: Boolean) {
        if (id !in VoiceMenu.RING) return
        val hidden = menuHidden().toMutableSet()
        if (on) hidden.remove(id) else hidden.add(id)
        prefs.edit().putString("menuHidden", hidden.joinToString(",")).apply()
        if (activeApp === voiceMenu) voiceMenu.reload()
        notifyUi()
    }

    fun moveMenu(id: String, dir: Int) {
        val order = menuOrder().toMutableList()
        val i = order.indexOf(id)
        val j = i + dir
        if (i < 0 || j !in order.indices) return
        val tmp = order[i]
        order[i] = order[j]
        order[j] = tmp
        prefs.edit().putString("menuOrder", order.joinToString(",")).apply()
        if (activeApp === voiceMenu) voiceMenu.reload()
        notifyUi()
    }

    /** 戒指选菜单：上下沿列走（到头换列），左右换一条，ok 启动。菜单没开时返回 false。 */
    fun menuRemote(action: String): Boolean {
        val m = activeApp as? VoiceMenuApp ?: return false
        if (!m.running) return false
        m.remote(action)
        return true
    }

    /** 语音菜单开着时接管音量键和播放键：手机息屏后方向键到不了 app，这两种还能交过来。 */
    private var menuMedia: android.media.session.MediaSession? = null
    private fun menuMediaOn() {
        if (menuMedia != null) return
        runCatching {
            val ms = android.media.session.MediaSession(this, "NimoGo-menu")
            fun act(a: String?, from: String) {
                log("语音菜单：$from" + (a?.let { " → $it" } ?: "（没有用到）"))
                if (a != null) main.post { menuRemote(a) }
            }
            ms.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(i: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val e = i.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0)
                        act(VoiceMenu.keyAction(e.keyCode), "按键 " + android.view.KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_"))
                    return true
                }
                override fun onSkipToNext() = act("down", "下一曲")
                override fun onSkipToPrevious() = act("up", "上一曲")
                override fun onPlay() = act("ok", "播放")
                override fun onPause() = act("ok", "暂停")
            }, main)
            ms.setPlaybackToRemote(object : android.media.VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction > 0) act("up", "音量 +") else if (direction < 0) act("down", "音量 −")
                }
            })
            ms.setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
                    android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or
                    android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(android.media.session.PlaybackState.STATE_PLAYING, 0, 1f).build())
            ms.isActive = true
            menuMedia = ms
            log("语音菜单：接管音量键和播放键（关掉菜单后恢复）")
        }.onFailure { log("语音菜单：接管按键失败：$it") }
    }
    private fun menuMediaOff() {
        val ms = menuMedia ?: return
        menuMedia = null
        runCatching { ms.isActive = false; ms.release() }
    }

    /** 语音菜单选中的功能。返回留在菜单上的提示；null 表示已经切走，或菜单该关掉。 */
    private fun launchVoice(id: String): String? = when (id) {
        "dash" -> { showNimoDashboard("语音菜单：看板"); null }
        "read" -> if (book == null) "还没有打开书" else { switchAppMode(AppMode.READER); readFromMenu = true; null }
        "nav" -> when {
            nav.active() -> { openApp(nav); null }
            !LocalAsr.ready() -> "听写模型还没下载（全天记忆 › 设置 › 转文字）"
            else -> { nav.beginByVoice(); openApp(nav); null }
        }
        "pomo" -> { openApp(pomodoro); if (!pomodoro.state.running) pomodoro.startPause(); null }
        "workout" -> {
            // 没做完就接着这一组，不因为手机上又点过别的组就从头换掉
            val live = workout.run?.takeIf { it.phase != WorkoutPhase.DONE && it.plan.moves.isNotEmpty() }
            val g = live?.let { r -> workout.groups.find { it.id == r.plan.groupId } } ?: workout.selectedGroup()
            if (g == null || g.moves.isEmpty()) "先在手机上建好运动组"
            else { workout.startGroup(g); openApp(workout); null }
        }
        "eyes" -> { eyes.begin(EyeMode.TRAIN); openApp(eyes); null }
        "sleep" -> { eyes.begin(EyeMode.SLEEP); openApp(eyes); null }
        "clock" -> { openApp(clock); null }
        "captions" -> if (linkState != LinkState.READY || !asrReady()) "字幕还不能开：先设好转文字" else { openApp(captions); null }
        "assist" -> if (linkState != LinkState.READY || !assistAsrReady()) "场景助手还不能开始" else { callAssist("语音菜单"); null }
        "chat" -> when {
            linkState != LinkState.READY -> "先连上眼镜"
            assistGet("key").isEmpty() -> "先在场景助手设置里填大模型的 Key"
            else -> { openApp(chat); null }
        }
        "agent" -> if (!agentReady) "先在「AI 代理」里填好仓库和令牌" else { callAgent("语音菜单"); null }
        "memory" -> { memSetEnabled(true); closeApp(); popup("全天记忆", "已开始记"); null }
        "sights" -> { closeApp(); sightsCheck(manual = true); popup("景点介绍", "正在查附近"); null }
        "party" -> { openApp(party); null }
        "party:dice" -> { openApp(party); party.rollDice(); null }
        "party:lots" -> { openApp(party); party.drawLot(); null }
        "party:truth" -> { openApp(party); party.truthOrDare(null); null }
        "follow" -> if (book == null) "跟读要先在手机上打开讲稿" else { switchAppMode(AppMode.READER); readFromMenu = true; startFollow(); null }
        "record" -> launchRecord()
        "cards" -> playLastCards()
        else -> {
            if (!id.startsWith("game:")) "没有这个功能"
            else {
                val g = games.firstOrNull { it.title == id.removePrefix("game:") }
                if (g == null) "没有这个游戏" else { openApp(g); null }
            }
        }
    }

    /** 语音菜单里的录音：用上次选的手机或眼镜。再说一次就停。 */
    private fun launchRecord(): String? {
        if (tape.recording) {
            tape.stop()
            popup("录音", "已停止")
            return null
        }
        if (recSource == "glasses") {
            if (linkState != LinkState.READY) return "先连上眼镜"
            if (assist.running || chat.running || captions.running) return "先结束场景助手、聊天或字幕"
        } else if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return "先在手机上允许麦克风"
        }
        val err = tape.start(recSource)
        if (err != null) return err
        popup("录音", if (recSource == "glasses") "正在用眼镜收音" else "正在用手机收音")
        return null
    }

    // ---------- 场景助手（NimoGo） ----------

    private val assistPrefs by lazy { getSharedPreferences("assist", MODE_PRIVATE) }
    val assistStore by lazy { AssistStore(java.io.File(filesDir, "assist")) }
    fun assistGet(k: String, def: String = ""): String = assistPrefs.getString(k, def) ?: def
    fun assistSet(k: String, v: String) { assistPrefs.edit().putString(k, v.trim()).apply(); notifyUi() }
    val assistPreset get() = AssistAi.preset(assistGet("preset", "groq"))
    /** 换大模型服务：每家的 Key 分开存，换过去时自动换成那家上次填的；接口地址、型号回到默认。 */
    fun assistSwitchPreset(newId: String) {
        val old = assistPreset.id
        if (old == newId) return
        assistPrefs.edit().putString("key@$old", assistGet("key")).putString("key", assistGet("key@$newId"))
            .putString("preset", newId).putString("base", "").putString("live", "").putString("review", "").apply()
        notifyUi()
    }
    fun assistBase() = assistGet("base").ifEmpty { assistPreset.base }
    fun assistLiveModel() = assistGet("live").ifEmpty { assistPreset.live }
    fun assistReviewModel() = assistGet("review").ifEmpty { assistPreset.review }
    /** 存着的全部场景（没开通私人定制时也留着，开通后就能用）。 */
    private val assistScenesAll: List<AssistScene> get() {
        val l = AssistScene.listFromJson(assistPrefs.getString("scenes", null))
        // v1.2.1 新加的「商务谈判」：老用户存着自己的场景列表，补上一次（删掉以后不再补）
        if (assistPrefs.getString("scenes", null) != null && !assistPrefs.getBoolean("addedNegotiation", false)) {
            assistPrefs.edit().putBoolean("addedNegotiation", true).apply()
            if (l.none { it.id == AssistScene.NEGOTIATION_ID }) {
                val n = l + AssistScene.DEFAULTS.first { it.id == AssistScene.NEGOTIATION_ID }
                assistPrefs.edit().putString("scenes", AssistScene.listToJson(n)).apply()
                return n
            }
        }
        return l
    }
    /** 能用的场景：普通版只有「面试」，私人定制版是全部。 */
    var assistScenes: List<AssistScene>
        get() = assistScenesAll.let { all -> if (licensed) all else listOf(all.firstOrNull { it.id == AssistScene.FREE_ID } ?: AssistScene.DEFAULTS.first { it.id == AssistScene.FREE_ID }) }
        set(v) {
            // 普通版只能改「面试」：其他存着的场景原样留着，不会因为看不到就被删掉
            val out = if (licensed) v else assistScenesAll.let { all -> all.map { s -> v.firstOrNull { it.id == s.id } ?: s } + v.filter { n -> all.none { it.id == n.id } } }
            assistPrefs.edit().putString("scenes", AssistScene.listToJson(out)).apply(); notifyUi()
        }
    var assistSceneId: String
        get() = assistGet("scene", AssistScene.FREE_ID)
        set(v) { assistSet("scene", v) }
    val assistScene: AssistScene get() = assistScenes.let { l -> l.firstOrNull { it.id == assistSceneId } ?: l.first() }
    private var assistWantsMic = false

    val assist: AssistApp by lazy { AssistApp(this, object : AssistApp.Env {
        override fun scene() = assistScene
        override fun llm() = listOf(assistPreset.id, assistBase(), assistGet("key"), assistLiveModel())
        override fun setMic(on: Boolean) { assistWantsMic = on; glassesMic(on) }
        // 场景助手一直分我和对方（不看全天记忆里「分辨说话人」的开关）
        // 先记下这句的音量（按最近的音量分「响的一群」和「轻的一群」，响的是我；不记的话一直分不出来）
        override fun isMe(v: Speakers.Voice?): Boolean? { v?.let { speakerModel.observe(it) }; return speakerModel.isMe(v) }
        override fun save(s: AssistSession) { val id = s.id; val j = s.toJson().toString(); io.execute { assistStore.write(id, j) } }
        override fun asrReady() = assistAsrReady()
        override fun onlineAsr(scene: AssistScene) = assistOnlineAsr(scene)
        override fun asrAutoLang() = assistGet("asrAuto") == "1"
        override fun jaOffline() = assistJaOn && JaAsr.ready()
        override fun takeKeys(on: Boolean) { if (on) assistMediaOn() else assistMediaOff() }
        override fun translateTo(): String? = if (assistTranslateOn(assist.session?.scene?.id ?: assistSceneId)) assistTrTo else null
        override fun translate(text: String, from: String, to: String, done: (Result<String>) -> Unit) = assistTranslate(text, from, to, done)
    }) }

    private var chatWantsMic = false
    val chat: ChatApp by lazy { ChatApp(this, object : ChatApp.Env {
        override fun llm() = listOf(assistPreset.id, assistBase(), assistGet("key"), assistLiveModel())
        override fun setMic(on: Boolean) { chatWantsMic = on; glassesMic(on) }
        override fun asrReady() = assistAsrReady()
        override fun transcribe(pcm: ShortArray, done: (Result<String>) -> Unit) {
            val scene = assistScene
            val online = assistOnlineAsr(scene)
            val lang = scene.lang
            val localLang = if (lang == "auto" || (assistGet("asrAuto") == "1" && lang == "zh")) "" else lang
            val useJa = localLang == "ja" && assistJaOn && JaAsr.ready()
            io.execute {
                val notes = ArrayList<String>()
                val r = runCatching {
                    val loud = AudioClean.process(pcm, AudioClean.Mode.NONE, floor = 0.2f, boost = true)
                    fun offline() = if (useJa) JaAsr.transcribe(loud) else LocalAsr.transcribe(loud, localLang)
                    if (online != null) {
                        try {
                            SpeechToText.transcribe(online.first, online.second, online.third, if (lang == "auto") "" else lang,
                                "chat.wav", "audio/wav", OggOpus.wav(loud), null)
                        } catch (e: Exception) {
                            if (!useJa && !LocalAsr.ready()) throw e
                            notes.add("聊天：在线转文字失败（${e.message?.take(80)}），这句改用离线")
                            offline()
                        }
                    } else offline()
                }
                main.post {
                    notes.forEach { log(it) }
                    done(r)
                }
            }
        }
    }) }

    /** 录音用的转文字：和场景助手同一套（离线或在线），在后台线程里一直等到转完。 */
    fun recTranscribePcm(pcm: ShortArray): String {
        val scene = assistScene
        val online = assistOnlineAsr(scene)
        val lang = scene.lang
        val localLang = if (lang == "auto" || (assistGet("asrAuto") == "1" && lang == "zh")) "" else lang
        val useJa = localLang == "ja" && assistJaOn && JaAsr.ready()
        val loud = AudioClean.process(pcm, AudioClean.Mode.NONE, floor = 0.2f, boost = true)
        fun offline() = if (useJa) JaAsr.transcribe(loud) else LocalAsr.transcribe(loud, localLang)
        if (online == null) return offline()
        return try {
            SpeechToText.transcribe(online.first, online.second, online.third, if (lang == "auto") "" else lang,
                "rec.wav", "audio/wav", OggOpus.wav(loud), null)
        } catch (e: Exception) {
            if (!useJa && !LocalAsr.ready()) throw e
            offline()
        }
    }

    var recSource: String
        get() = prefs.getString("recSource", "phone") ?: "phone"
        set(v) { prefs.edit().putString("recSource", if (v == "glasses") "glasses" else "phone").apply(); notifyUi() }
    private var recWantsMic = false
    var recPhoneOn = false
    val tape: Tape by lazy {
        Tape(java.io.File(filesDir, "recordings"), main, { log(it) }, { notifyUi() },
            { linkState == LinkState.READY },
            { on -> recWantsMic = on; glassesMic(on) },
            { on -> recPhoneOn = on; if (inForeground) startInForeground() },
            { pcm -> recTranscribePcm(pcm) })
    }

    // ---- 即时翻译（场景助手的加强功能；每个场景单独开关，翻成什么语言是共用的设置） ----

    /** 对方的话翻成什么语言（默认中文）。 */
    var assistTrTo: String
        get() = assistGet("trTo", "zh").takeIf { it in OfflineTranslate.CODES } ?: "zh"
        set(v) { assistSet("trTo", v) }

    /** 这个场景开了即时翻译没有。 */
    fun assistTranslateOn(sceneId: String) = assistScenes.firstOrNull { it.id == sceneId }?.translate == true

    /** 开 / 关这个场景的即时翻译（开着的一场里也能随时开关）；打开时语言包没下载就开始下载。 */
    fun assistSetTranslate(sceneId: String, on: Boolean) {
        assistScenes = assistScenes.map { if (it.id == sceneId) it.copy(translate = on) else it }
        if (on && !OfflineTranslate.ready(OfflineTranslate.CODES)) OfflineTranslate.download(OfflineTranslate.CODES)
        log("场景助手：即时翻译${if (on) "打开" else "关掉"}（翻成${OfflineTranslate.name(assistTrTo)}）")
    }

    /** 正在补翻的几场（手机上「翻译这一场」）。 */
    val assistTranslating = HashSet<String>()
    var assistTrError = ""; private set

    /** 补翻一整场里对方说的、还没有译文的句子（一句一句来），翻完存起来。 */
    fun assistTranslateSession(id: String) {
        val live = assist.session?.takeIf { it.id == id }
        val s = live ?: assistStore.load(id) ?: return
        if (!assistTranslating.add(id)) return
        assistTrError = ""
        val to = assistTrTo
        val todo = s.lines.filter { it.me != true && it.tr.isEmpty() }.mapNotNull { l ->
            LangGuess.of(l.text, s.scene.lang).takeIf { TranslateRules.wanted(l.text, it, to) }?.let { l to it }
        }
        fun finish() {
            assistTranslating.remove(id)
            val j = s.toJson().toString(); io.execute { assistStore.write(id, j); main.post { notifyUi() } }
            notifyUi()
        }
        fun step(i: Int) {
            if (i >= todo.size) { log("场景助手：补翻了 ${todo.size} 句"); finish(); return }
            val (l, from) = todo[i]
            assistTranslate(l.text, from, to) { r ->
                r.onSuccess { t -> l.tr = t.trim(); l.trFrom = from; notifyUi(); step(i + 1) }
                    .onFailure { assistTrError = it.message ?: it.javaClass.simpleName; log("场景助手：补翻出错：$assistTrError"); finish() }
            }
        }
        notifyUi()
        step(0)
    }

    /**
     * 转文字：local 全部手机离线；foreign 外语用在线（场景语言是日语、英语、自动时走在线，中文走离线）；online 全部在线。
     * 默认 foreign（2026-10-27：离线的 SenseVoice 认远处对方说的日语很差，日常会话都用不上）。在线失败时这句自动改用离线。
     */
    val assistAsrMode: String get() = assistGet("asr").ifEmpty { "foreign" }
    /** 场景助手能选的在线转文字服务（不含手机离线和自定义）。 */
    val assistAsrPresets get() = SpeechToText.PRESETS.filter { it.id != "local" && it.id != "custom" }
    /** 在线转文字服务：默认 Groq whisper-large-v3（以前用全天记忆里设的在线服务的，接着用那一家）。 */
    val assistAsrPreset: SpeechToText.Preset get() {
        val id = assistGet("asrPreset").ifEmpty { if (!asrLocal && memGet("asrKey").isNotEmpty()) asrPreset.id else "groq" }
        return assistAsrPresets.firstOrNull { it.id == id } ?: assistAsrPresets.first { it.id == "groq" }
    }
    /** 在线转文字的 Key：自己填的；没填时，大模型也用 Groq 就用同一个 Key；全天记忆用的是同一家就用那边的 Key。 */
    fun assistAsrKey(): String = assistGet("asrKey").ifEmpty {
        val p = assistAsrPreset.id
        when {
            p.startsWith("groq") && assistPreset.id == "groq" && assistGet("key").isNotEmpty() -> assistGet("key")
            !asrLocal && (asrPreset.id == p || (p.startsWith("groq") && asrPreset.id.startsWith("groq"))) -> memGet("asrKey")
            else -> ""
        }
    }
    /** 这个场景走在线转文字时：(接口地址, Key, 模型)；走离线（或没有 Key）返回 null。 */
    fun assistOnlineAsr(scene: AssistScene?): Triple<String, String, String>? {
        val want = when (assistAsrMode) { "online" -> true; "foreign" -> (scene?.lang ?: "zh") != "zh"; else -> false }
        if (!want) return null
        val key = assistAsrKey().ifEmpty { return null }
        val p = assistAsrPreset
        return Triple(p.base, key, p.model)
    }
    fun assistAsrReady(): Boolean {
        val sc = assist.session?.scene ?: assistScene
        return LocalAsr.ready() || (sc.lang == "ja" && assistJaOn && JaAsr.ready()) || assistOnlineAsr(sc) != null
    }

    /** 日语场景走离线时用 ReazonSpeech（下载了才有效；可以关掉，和 SenseVoice 对比）。 */
    val assistJaOn: Boolean get() = assistGet("jaModel") != "off"

    /** 即时翻译用什么翻：mlkit 手机离线；llm 用场景助手的大模型（更准，要联网，失败时这句改用离线）。 */
    val assistTrEngine: String get() = assistGet("trEngine").ifEmpty { "mlkit" }
    fun assistTrModel() = assistGet("trModel").ifEmpty { assistLiveModel() }
    private val trExec = Executors.newSingleThreadExecutor()

    fun assistTranslate(text: String, from: String, to: String, done: (Result<String>) -> Unit) {
        val key = assistGet("key")
        if (assistTrEngine != "llm" || key.isEmpty()) { OfflineTranslate.translate(text, from, to, done); return }
        val provider = assistPreset.id; val base = assistBase(); val model = assistTrModel()
        val terms = (assist.session?.scene ?: assistScene).termList
        val system = AssistAi.trSystem(OfflineTranslate.name(from), OfflineTranslate.name(to), terms)
        trExec.execute {
            val r = runCatching { AssistAi.cleanTr(AssistAi.chat(provider, base, key, model, system, text, TR_MAX_TOKENS, TR_TIMEOUT_MS)) }
            main.post {
                val t = r.getOrNull()
                if (!t.isNullOrBlank()) done(Result.success(t))
                else {
                    log("场景助手：大模型翻译失败（${r.exceptionOrNull()?.message?.take(80) ?: "空的"}），这句改用离线翻译")
                    OfflineTranslate.translate(text, from, to, done)
                }
            }
        }
    }

    /** 遥控（戒指、耳机、音量键、手机上的按钮）；场景助手没开着时返回 false。 */
    fun assistRemote(action: String): Boolean {
        if (activeApp !== assist || !assist.running) return false
        if (glassesPaused) resumeGlasses()
        assist.remote(action)
        return true
    }

    /** 正在复盘的那几场（id）、最近一次复盘的错误。 */
    val assistReviewing = HashSet<String>()
    var assistReviewError = ""; private set

    /** 结束后复盘：整场对话交给「复盘用的型号」（后台线程，几十秒到一两分钟）。 */
    fun assistReview(id: String) {
        val s = assistStore.load(id) ?: return
        if (!assistReviewing.add(id)) return
        assistReviewError = ""
        val provider = assistPreset.id; val base = assistBase(); val key = assistGet("key"); val model = assistReviewModel()
        val system = AssistAi.reviewSystem(s.scene); val user = AssistAi.reviewUser(s)
        log("场景助手：开始复盘「${s.title}」（$model）")
        notifyUi()
        Thread {
            val t0 = System.currentTimeMillis()
            val r = runCatching { AssistAi.chat(provider, base, key, model, system, user, 8000, 300_000) }
            main.post {
                assistReviewing.remove(id)
                r.onSuccess { text ->
                    val cur = assistStore.load(id) ?: s
                    cur.review = text; cur.reviewModel = model; cur.reviewAt = System.currentTimeMillis()
                    val j = cur.toJson().toString(); io.execute { assistStore.write(id, j); main.post { notifyUi() } }
                    log("场景助手：复盘好了（${(System.currentTimeMillis() - t0) / 1000} 秒，${text.length} 字）")
                }.onFailure { assistReviewError = it.message ?: it.javaClass.simpleName; log("场景助手：复盘出错：$assistReviewError") }
                notifyUi()
            }
        }.start()
    }

    /** 改一句话是谁说的（手机上点那句话）。 */
    fun assistSetSpeaker(id: String, index: Int, me: Boolean?) {
        val live = assist.session?.takeIf { it.id == id }
        val s = live ?: assistStore.load(id) ?: return
        val l = s.lines.getOrNull(index) ?: return
        l.me = me
        // 改过的例子教给分人的模型（和全天记忆共用），之后分得更准
        if (me != null) l.voice?.let { speakerModel.teach(it, me) }
        // 即时翻译只翻对方的话：改成「我」就去掉译文；改成对方、正在进行的这一场开着翻译时补翻
        if (me == true) { l.tr = ""; l.trFrom = "" } else if (live != null) assist.translateLine(live, l)
        val j = s.toJson().toString(); io.execute { assistStore.write(id, j); main.post { notifyUi() } }
        notifyUi()
    }

    fun assistDelete(id: String) { io.execute { assistStore.delete(id); main.post { notifyUi() } } }

    /**
     * 场景助手开着时接管音量键和蓝牙耳机的按键：做一个「正在远程播放」的媒体会话，系统就把音量键交给它（不调手机音量），
     * 耳机的上一曲 / 下一曲 / 播放暂停也发给它，手机息屏、放在口袋里也能用（各家系统不一定都行，日志里记下收到了什么）。
     */
    private var assistMedia: android.media.session.MediaSession? = null
    private fun assistMediaOn() {
        if (assistMedia != null) return
        runCatching {
            val ms = android.media.session.MediaSession(this, "NimoGo-assist")
            fun act(a: String?, from: String) {
                log("场景助手：$from" + (a?.let { " → ${AssistApp.actionName(it)}" } ?: "（没有用到）"))
                if (a != null) main.post { assistRemote(a) }
            }
            ms.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(i: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val e = i.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0)
                        act(AssistApp.keyAction(e.keyCode), "耳机键 " + android.view.KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_"))
                    return true
                }
                override fun onSkipToNext() = act("next", "下一曲")
                override fun onSkipToPrevious() = act("prev", "上一曲")
                override fun onPlay() = act("back", "播放")
                override fun onPause() = act("back", "暂停")
            }, main)
            ms.setPlaybackToRemote(object : android.media.VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction > 0) act("prev", "音量 +") else if (direction < 0) act("next", "音量 −")
                }
            })
            ms.setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
                    android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or
                    android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(android.media.session.PlaybackState.STATE_PLAYING, 0, 1f).build())
            ms.isActive = true
            assistMedia = ms
            log("场景助手：接管音量键和耳机键（结束后恢复）")
        }.onFailure { log("场景助手：接管音量键失败：$it") }
    }
    private fun assistMediaOff() {
        val ms = assistMedia ?: return
        assistMedia = null
        runCatching { ms.isActive = false; ms.release() }
        log("场景助手：放开音量键和耳机键")
    }

    private var studyMedia: android.media.session.MediaSession? = null
    private fun studyMediaOn() {
        if (studyMedia != null) return
        runCatching {
            val ms = android.media.session.MediaSession(this, "NimoGo-cards")
            fun act(a: String?, from: String) {
                log("学习卡：$from" + (a?.let { " → ${CardsApp.actionName(it)}" } ?: "（没有用到）"))
                if (a != null) main.post { if (activeApp === study) study.act(a) }
            }
            ms.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(i: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val e = i.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0)
                        act(CardsApp.keyAction(e.keyCode), "耳机键 " + android.view.KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_"))
                    return true
                }
                override fun onSkipToNext() = act("next", "下一张")
                override fun onSkipToPrevious() = act("prev", "上一张")
            }, main)
            ms.setPlaybackToRemote(object : android.media.VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction != 0) act("flip", if (direction > 0) "音量 +" else "音量 −")
                }
            })
            ms.setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(android.media.session.PlaybackState.STATE_PLAYING, 0, 1f).build())
            ms.isActive = true
            studyMedia = ms
            log("学习卡：接管音量键和耳机键（结束后恢复）")
        }.onFailure { log("学习卡：接管音量键失败：$it") }
    }
    private fun studyMediaOff() {
        val ms = studyMedia ?: return
        studyMedia = null
        runCatching { ms.isActive = false; ms.release() }
        log("学习卡：放开音量键和耳机键")
    }

    fun cardDecks(): List<StudyDeck> = CardStore.decode(prefs.getString("cardDecks", "[]") ?: "[]")
    private fun saveDecks(decks: List<StudyDeck>) {
        prefs.edit().putString("cardDecks", CardStore.encode(decks)).apply()
        notifyUi()
        if (activeApp === study) study.refreshIfShowing()
    }
    fun cardFrontSec() = prefs.getInt("cardFrontSec", 5).coerceIn(1, 60)
    fun cardBackSec() = prefs.getInt("cardBackSec", 5).coerceIn(1, 60)
    fun cardAuto() = prefs.getBoolean("cardAuto", true)
    fun cardInvert() = prefs.getBoolean("cardInvert", false)
    fun cardSetFront(sec: Int) {
        prefs.edit().putInt("cardFrontSec", sec.coerceIn(1, 60)).apply()
        if (activeApp === study) study.reschedule()
        notifyUi()
    }
    fun cardSetBack(sec: Int) {
        prefs.edit().putInt("cardBackSec", sec.coerceIn(1, 60)).apply()
        if (activeApp === study) study.reschedule()
        notifyUi()
    }
    fun cardSetAuto(on: Boolean) {
        prefs.edit().putBoolean("cardAuto", on).apply()
        if (activeApp === study) { study.auto = on; study.reschedule() }
        notifyUi()
    }
    fun cardSetInvert(on: Boolean) {
        prefs.edit().putBoolean("cardInvert", on).apply()
        if (activeApp === study) study.applyInvert(on)
        notifyUi()
    }
    fun cardAddDeck(name: String): String {
        val id = "c${System.currentTimeMillis()}"
        saveDecks(cardDecks() + StudyDeck(id, name.trim().ifEmpty { "未命名" }.take(40), emptyList()))
        return id
    }
    fun cardRename(id: String, name: String) {
        val n = name.trim().take(40)
        if (n.isEmpty()) return
        saveDecks(cardDecks().map { if (it.id == id) it.copy(name = n) else it })
    }
    fun cardDelete(id: String) {
        if (activeApp === study && study.deckId == id) closeApp()
        prefs.edit().remove("cardPos_$id").apply()
        saveDecks(cardDecks().filter { it.id != id })
    }
    fun cardAdd(id: String, front: String, back: String) = cardChange(id) { it.copy(cards = it.cards + StudyCard(front.trim().take(500), back.trim().take(500))) }
    fun cardEdit(id: String, index: Int, front: String, back: String) = cardChange(id) {
        if (index !in it.cards.indices) it else it.copy(cards = it.cards.mapIndexed { i, c ->
            if (i == index) StudyCard(front.trim().take(500), back.trim().take(500)) else c
        })
    }
    fun cardRemove(id: String, index: Int) = cardChange(id) {
        if (index !in it.cards.indices) it else it.copy(cards = it.cards.filterIndexed { i, _ -> i != index })
    }
    private fun cardChange(id: String, block: (StudyDeck) -> StudyDeck) {
        saveDecks(cardDecks().map { if (it.id == id) block(it) else it })
    }
    /** 导入一组。没开通私人定制时不导入。 */
    fun importCards(name: String, text: String): CardImport {
        if (!licensed) return CardImport(null, "导入 CSV 需要和场景助手私人定制同一套密钥")
        val all = CardStore.parse(text)
        if (all.isEmpty()) return CardImport(null, "没有读到卡片。一行一张，前面是正面，后面是反面")
        val kept = all.take(2000)
        val id = "c${System.currentTimeMillis()}"
        val title = name.trim().ifEmpty { "导入的卡片" }.take(40)
        saveDecks(cardDecks() + StudyDeck(id, title, kept))
        val extra = if (all.size > kept.size) "，只保留前 ${kept.size} 张" else ""
        return CardImport(id, "已导入 ${kept.size} 张$extra")
    }
    /** 在眼镜上播放这一组。空组不打开。 */
    fun playCards(id: String): String? {
        val err = study.prepare(id) ?: run {
            prefs.edit().putString("cardLast", id).apply()
            openApp(study)
            null
        }
        return err
    }
    private fun playLastCards(): String? {
        val decks = cardDecks()
        val last = prefs.getString("cardLast", null)
        val pick = decks.find { it.id == last && it.cards.isNotEmpty() } ?: decks.firstOrNull { it.cards.isNotEmpty() }
            ?: return "先在手机上建一组学习卡"
        return playCards(pick.id)
    }
    fun cardsRemote(action: String) { if (activeApp === study) study.act(action) }

    /** 长按退出后的一小段时间：番茄钟、导航还在刷新，不能把页面又打开，否则「正在退出」清不掉。 */
    private var exitLockUntil = 0L

    /** 在眼镜上打开一个全屏功能（阅读的自动滚动、看板的轮换和自动收起都先停下）。 */
    fun openApp(app: GlassesApp) {
        exitLockUntil = 0
        if (activeApp !== app) activeApp?.onClose()
        activeApp = app
        app.onOpen()
        stopAutoFlip()
        cancelDashTimers()
        if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        glassesPaused = false
        log("打开：${app.title}")
        pushPage()
    }

    /** 关掉全屏功能，眼镜回到阅读或看板。 */
    fun closeApp() {
        val app = activeApp ?: return
        activeApp = null
        app.onClose()
        lastPushedDash = ""
        // 还有没看的代理消息：接着显示（不先回到阅读 / 看板）
        if (app !== agentMsg && agentShowPending()) return
        // 原来在阅读：关掉功能后眼镜回到官方主界面，不再自己跳出提词的内容（2026-10-23）；要接着读在手机上点「恢复显示」
        if (baseMode == AppMode.READER) { log("关掉「${app.title}」：眼镜回到主界面"); pauseGlasses(); return }
        if (baseMode == AppMode.DASHBOARD) { dashPage = 0; refreshDashboard() }
        pushPage()
    }

    override fun isShowing(app: GlassesApp) = activeApp === app && !glassesPaused

    override fun redraw(app: GlassesApp) { if (activeApp === app && !glassesPaused) pushPage() }

    override fun changed() { updateNotification(); notifyUi() }

    override fun frameIntervalMs(): Long? = client.imageIntervalMs()

    /** 眼镜画面的发送情况：一共发了几张、最近一次是什么时候。 */
    fun framesSent(): Pair<Int, Long> = client.imagesSent to client.lastImageAt

    var dashCity: String
        get() = prefs.getString("dashCity", "") ?: ""
        private set(v) = prefs.edit().putString("dashCity", v).apply()
    var dashStocks: String
        get() = prefs.getString("dashStocks", "") ?: ""
        private set(v) = prefs.edit().putString("dashStocks", v).apply()
    var dashTodos: String
        get() = prefs.getString("dashTodos", "") ?: ""
        private set(v) = prefs.edit().putString("dashTodos", v).apply()
    private var dashLat: Double
        get() = prefs.getString("dashLat", "")?.toDoubleOrNull() ?: Double.NaN
        set(v) = prefs.edit().putString("dashLat", v.toString()).apply()
    private var dashLon: Double
        get() = prefs.getString("dashLon", "")?.toDoubleOrNull() ?: Double.NaN
        set(v) = prefs.edit().putString("dashLon", v.toString()).apply()

    /** 看板用图片显示（自己画，没有提词器边框）还是用提词器文字显示。 */
    var dashAsImage: Boolean
        get() = prefs.getBoolean("dashAsImage", true)
        set(v) { prefs.edit().putBoolean("dashAsImage", v).apply(); lastPushedDash = ""; if (appMode == AppMode.DASHBOARD) pushDashboard(force = true) }
    /** 用手机定位确定城市。 */
    var autoLocate: Boolean
        get() = prefs.getBoolean("autoLocate", true)
        set(v) { prefs.edit().putBoolean("autoLocate", v).apply(); if (v) locate() }

    // ---------- 用不用看板 ----------

    /**
     * 用萤读的看板（默认开）。关掉时眼镜一直用官方主界面，萤读不打开看板页面（阅读、小游戏等照常能打开）。
     * 老版本选过「不用看板」的按关算；用过「右半屏」的连上眼镜时把右侧卡片换回原来的。
     */
    var dashEnabled: Boolean
        get() = if (prefs.contains("dashOn")) prefs.getBoolean("dashOn", true) else prefs.getString("dashStyle", null) != "OFF"
        set(v) {
            if (v == dashEnabled) return
            prefs.edit().putBoolean("dashOn", v).apply()
            log(if (v) "看板：开" else "看板：关，眼镜用官方主界面")
            if (appMode == AppMode.DASHBOARD) {
                if (v) {
                    // 没连着眼镜时打开：不能停在"收起"状态（那样连上后不显示、抬头也叫不回来），连上时自然会显示
                    if (linkState == LinkState.READY) resumeGlasses() else { glassesPaused = false; headHidden = false }
                    refreshDashboard(forceWeather = true)
                }
                else if (!glassesPaused) pauseGlasses()
            }
            notifyUi()
        }

    /** 不用看板：眼镜留在官方主界面。 */
    private val dashAtHome get() = !dashEnabled

    /**
     * 系统看板上左单击打开语音菜单，抬头显示开着也一样。双击和长按在系统看板上没有操作。
     * 锻炼、番茄钟等功能一旦打开，按键只跟那个功能，这里不再插手。
     */
    private val dashLegacyLeft get() = dashEnabled && baseMode == AppMode.DASHBOARD

    /** 老版本「右半屏」把眼镜主界面右侧换成了「位置」卡片：换回原来的（只做一次）。 */
    private fun restoreRightCardOnce() {
        val wasHalf = prefs.getString("dashStyle", null) == "HALF" || prefs.getBoolean("nativeDashTest", false)
        if (!wasHalf) return
        val orig = prefs.getInt("nativeDashOrigRight2", -1)
        if (orig >= 0 && orig != NimoProtocol.DASH_RIGHT_LOCATION) { client.setDashRightLayout(orig); log("主界面右侧卡片换回 $orig") }
        prefs.edit().remove("dashStyle").remove("nativeDashTest").remove("nativeDashTestImage").remove("nativeDashOrigRight2")
            .remove("nativeFlipSec").remove("nativeStockSec").apply()
    }

    /** 用户在眼镜上长按退出了显示；自动刷新不再把页面重新打开，直到手机上有操作。 */
    var glassesPaused = false; private set

    /** 手机上点"收起显示"：眼镜回到官方主界面，直到再次操作。 */
    fun pauseGlasses() {
        stopAutoFlip()
        cancelDashTimers()
        glassesPaused = true
        headHidden = false
        if (activeApp === study) study.onHide()
        restoreHeadUp()
        if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        // 回到官方主界面，屏幕保持亮着。
        client.quitCurrent(flash = false)
        client.lightHome()
        log("已收起眼镜上的显示")
        updateNotification()
        notifyUi()
    }

    fun resumeGlasses() {
        readFromMenu = false
        exitLockUntil = 0
        if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        glassesPaused = false; lastPushedDash = ""; dashPage = 0
        activeApp?.onResume()
        pushPage()
    }

    fun toggleShow() { if (glassesPaused) resumeGlasses() else if (appMode == AppMode.DASHBOARD && activeApp == null) hideDashboard("收起看板", keepScreen = dashHeadWake) else pauseGlasses() }

    // ---------- 看板自动收起 ----------

    /** 看板显示多少秒后自动收起；0 = 一直显示。 */
    var dashAutoHideSec: Int
        get() = prefs.getInt("dashAutoHide", 10)
        set(v) { prefs.edit().putInt("dashAutoHide", v).apply(); notifyUi() }
    /**
     * 收起方式（v3.6，根据 v3.4/v3.5 两份日志）：
     *  - HIDE_SCREEN_OFF 关屏（默认）：页面不退出，只关屏幕，完全不亮。关屏时眼镜照样上报抬头/低头
     *    （日志里暗屏等看板画好的那一两秒都收到过），所以抬头就开屏显示看板，低头再关；
     *  - HIDE_HOME 回主界面：退出页面。我们发了"退出页面"之后眼镜就不再上报抬头，
     *    只能点一下镜腿（主界面被点亮，key 6）或在手机上叫回。
     * v3.5 的「黑屏待命」去掉了：黑图在眼镜上有漏光的绿点，顶部时间电量也关不掉。
     * 换个键存，大家都从「关屏」开始。
     */
    var dashHideMode: Int
        // 抬头显示关着：收起只关屏，不退回官方主界面。页面还在，再按一下镜腿就亮回来。
        // 抬头显示开着：用设置里选的方式（关屏或回主界面）。
        get() = if (!dashHeadWake) HIDE_SCREEN_OFF else dashHideModeSetting
        set(v) { prefs.edit().putInt("dashHide36", v).apply(); notifyUi() }
    /** 设置里选的收起方式（只在「抬头显示」开着时起作用）。 */
    val dashHideModeSetting: Int
        get() = if (prefs.getInt("dashHide36", HIDE_SCREEN_OFF) == HIDE_HOME) HIDE_HOME else HIDE_SCREEN_OFF
    /**
     * 抬头显示看板：跟着眼镜自己的「抬头显示」设置（官方 app 和 NimoGo 里改的是同一个），不再单独设置（2026-10-22）。
     * 开着：抬头显示 NimoGo 看板。低头时眼镜自己会暗屏，看板不收起，页面留着；再抬头还是看板。
     * 不去临时关掉眼镜的抬头显示：改这项设置时眼镜会关屏，抬头刚亮起的看板就被关掉了。
     * 到时间只把看板隐去，不关屏；再抬头重新显示。看板上和原生看板上，左单击都打开语音菜单。
     * 关着：收起时直接关屏，不回官方主界面；再按一下镜腿亮回来。显示时右单击收起、左单击翻屏。
     */
    val dashHeadWake: Boolean get() = headUpDisplay == true
    private val headWakeOn get() = dashHeadWake && dashHideMode == HIDE_SCREEN_OFF
    /** 是萤读把屏幕关掉的（恢复显示时要打开）。 */
    private var screenOffByUs = false
    /** 看板是自动收起的，或者在眼镜上被退出了：可以从眼镜上叫回来（抬头、点亮主界面）；手机上主动收起的不算。 */
    private var headHidden = false
    /** 这次看板是什么时候显示出来的（低头时至少让它显示 2 秒）。 */
    private var shownAt = 0L

    private val dashHide: Runnable = object : Runnable {
        override fun run() {
            // 通知正盖在看板上：等它显示完再收起
            if (notifyOver) { main.postDelayed(this, 1_000); return }
            // 和手机上点「收起显示」一样：退出看板页面，回到官方主界面，屏幕亮着，不息屏。
            // 抬头显示开着时，下次抬头（主界面被点亮）就像点了「恢复显示」，把看板叫回来。
            hideDashboard("看板已自动收起", headDown = false, keepScreen = true)
        }
    }
    private val headDownHide: Runnable = object : Runnable {
        override fun run() {
            // 通知正盖在看板上：等它显示完再收起（不然弹出来一低头就没了）
            if (notifyOver) { main.postDelayed(this, 1_000); return }
            hideDashboard("低头：收起看板", headDown = true)
        }
    }

    /** 正在显示萤读画的通知（盖在看板上、关屏时开屏显示、主界面上打开页面显示）。 */
    private val showingPopup get() = notifyOver || notifyLit

    /** 眼镜最近报的是低头（看板页面开着时才报）。 */
    private var headIsDown = false

    /** 测试：回主界面方式下，低着头收起时直接关屏（主界面不亮，抬头再叫回看板）。默认关，关着时和以前完全一样。 */
    var dashHomeDark: Boolean
        get() = prefs.getBoolean("dashHomeDarkTest", false)
        set(v) { prefs.edit().putBoolean("dashHomeDarkTest", v).apply(); if (!v) client.lightHome(); notifyUi() }

    /**
     * 原生看板（眼镜的官方主界面）右侧的「位置」卡片显示天气。默认开。
     * 天气取到后推一张图；眼镜回到官方主界面（连上、退出 NimoGo 页面、抬头）时也补推一次。
     * 关掉时右侧换回股票。这个功能不管「使用看板」开没开，都会取天气（大约 4 小时一次）。
     */
    var nativeWeatherOn: Boolean
        get() = prefs.getBoolean("nativeWeatherOn", true)
        set(v) {
            if (v == nativeWeatherOn) return
            prefs.edit().putBoolean("nativeWeatherOn", v).apply()
            if (v) startNativeWeather()
            else if (linkState == LinkState.READY) { client.setDashRightLayout(NimoProtocol.DASH_RIGHT_STOCK); log("原生看板右侧换回股票") }
            notifyUi()
        }

    /** 把右侧换成「位置」卡片，天气到期就重新取，然后推到眼镜的官方主界面上。 */
    private fun startNativeWeather() {
        if (!nativeWeatherOn) return
        if (linkState == LinkState.READY) client.setDashRightLayout(NimoProtocol.DASH_RIGHT_LOCATION)
        refreshWeatherIfDue()
        pushNativeWeatherIfHome()
    }

    /** 眼镜停在官方主界面上（没开 NimoGo 的页面）、手上有天气时，把天气图推到原生看板右侧。 */
    private fun pushNativeWeatherIfHome() {
        if (!nativeWeatherOn || linkState != LinkState.READY || client.enteredAppId() != null) return
        val w = weather ?: return
        client.pushHomeImage(0, 0, DashboardImage.nativeWeather(dashCity, w),
            NimoProtocol.DASH_MAP_WIDTH, NimoProtocol.DASH_MAP_HEIGHT)
    }

    /** 天气到期（或强制）就重新取：有自动定位先定位，再取。 */
    private fun refreshWeatherIfDue(force: Boolean = false) {
        if (!weatherDue(force)) return
        if (autoLocate) locate() else if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon)
    }

    /** 每 10 分钟看一次天气有没有到期（连着眼镜的时候一直运行）。 */
    private val nativeWeatherTick: Runnable = object : Runnable {
        override fun run() {
            if (nativeWeatherOn) refreshWeatherIfDue()
            main.postDelayed(this, 10 * 60_000L)
        }
    }

    private fun hideDashboard(why: String, headDown: Boolean = headIsDown, keepScreen: Boolean = false) {
        if (appMode != AppMode.DASHBOARD || glassesPaused || linkState != LinkState.READY) return
        cancelDashTimers()
        glassesPaused = true
        headHidden = true
        notifyLit = false; main.removeCallbacks(reOffAfterNotify); restoreHeadUp()
        notifyOver = false; main.removeCallbacks(endNotifyOver)
        notifyNative = false; main.removeCallbacks(endNotifyNative); clearNotifyWindow()
        if (keepScreen || dashHideMode == HIDE_HOME) {
            // 退回主界面，屏幕保持亮着。到时间收起走这里：关屏的话，下一次点镜腿会把看板亮回来，开不了语音菜单。
            // 刚退出时眼镜会顺手报一次「主界面被点亮」，quitHomeAt 用来忽略那一次，避免看板马上又出现。
            quitHomeAt = android.os.SystemClock.uptimeMillis(); quitEchoSeen = false
            if (!keepScreen && headDown && dashHomeDark) { client.quitToDarkHome(); log("$why（回主界面，低着头所以关屏；抬头再看）【测试】") }
            else {
                client.quitCurrent()
                main.postDelayed({ pushNativeWeatherIfHome() }, 1_500)   // 回到官方主界面后，把天气图补上
                log(if (keepScreen) "$why（看板收起，屏幕保持亮着；再抬头显示看板）" else "$why（回主界面；抬头再看 NimoGo 看板）")
            }
        } else {
            screenOffByUs = true; client.screenOff(true)
            main.postDelayed(standbyRefresh, 300)
            log(if (dashHeadWake) "$why（关屏；抬头再看）" else "$why（关屏，不回主界面；再按一下镜腿再看）")
        }
        updateNotification(); notifyUi()
    }

    /** 萤读自己退回官方主界面的时间（uptime）：退出后眼镜会顺手报一次「主界面被点亮」，那不是用户点的。 */
    private var quitHomeAt = 0L
    /** 退回主界面后，那一次顺手的「点亮」是不是已经遇到过。 */
    private var quitEchoSeen = false

    /**
     * 刚退回主界面时眼镜顺手报的那一次「点亮 / 抬头」要忽略，否则看板马上又弹出来。
     * 但只忽略第一次：之后用户低头再抬头，是真的抬头，必须叫回看板（以前 3 秒内的抬头一律忽略，收起后很快再抬头就只看到原生看板）。
     * 退回后 1 秒内的一律当作顺手报的。
     */
    private fun homeEcho(): Boolean {
        val dt = android.os.SystemClock.uptimeMillis() - quitHomeAt
        if (dt >= QUIT_HOME_IGNORE_MS) return false
        if (dt < 1_000) { quitEchoSeen = true; return true }
        if (!quitEchoSeen) { quitEchoSeen = true; return true }
        return false
    }

    /**
     * 打开 NimoGo 的看板。语音菜单里选「看板」走这里。「使用看板」关着时也会打开。从菜单进来要先关掉菜单，再把看板推上去。
     */
    private fun showNimoDashboard(why: String) {
        log(why)
        menuFromHome = false
        val fromMenu = activeApp === voiceMenu
        if (activeApp != null) {
            val app = activeApp
            activeApp = null
            app?.onClose()
        }
        if (!dashEnabled) dashEnabled = true
        when {
            appMode != AppMode.DASHBOARD -> switchAppMode(AppMode.DASHBOARD)
            glassesPaused -> wakeFromHome(why)
            fromMenu || client.enteredAppId() != NimoProtocol.APP_ID_NAV -> {
                glassesPaused = false
                headHidden = false
                lastPushedDash = ""
                dashPage = 0
                pushPage()
            }
        }
    }

    /**
     * 官方主界面刚被点亮时叫回看板：眼镜正忙着画主界面，这时发的"打开页面"常被丢掉，
     * 所以马上发，之后每隔一小会儿再发一次，直到眼镜确认打开（见 NimoClient.retryNextEnter）。
     */
    private fun wakeFromHome(why: String) {
        // 手机上手动收起的也叫回（以前只叫回自动收起的，手动收起后抬头就再也叫不回来，容易误以为坏了）
        val skip = when {
            linkState != LinkState.READY -> "没连着"
            dashAtHome -> "没用看板"
            appMode != AppMode.DASHBOARD -> "现在不是看板（${activeApp?.title ?: "阅读"}）"
            !glassesPaused -> null      // 看板已经开着。收起后页面号可能还留着，不能据此当成还在显示
            notifyLit -> "正在显示通知"
            else -> ""
        }
        if (skip == null) return
        if (skip.isNotEmpty()) { log("$why：不叫回（$skip）"); client.lightHome(); return }
        log(why)
        client.retryNextEnter()
        wakeDashboard()
    }

    /** 从收起回到看板：从第一屏开始，重新计时；屏幕等看板画好再亮，不先露出上一次的画面。 */
    private fun wakeDashboard() {
        headHidden = false
        val lit = notifyLit
        if (lit) log("叫回看板：正在显示的通知被看板替换")
        notifyLit = false; main.removeCallbacks(reOffAfterNotify); restoreHeadUp()
        notifyNative = false; main.removeCallbacks(endNotifyNative); clearNotifyWindow()
        main.removeCallbacks(standbyRefresh)
        dashPage = 0
        if ((screenOffByUs || lit) && standbyKey != null && standbyKey == lastPushedDash &&
            client.enteredAppId() == NimoProtocol.APP_ID_NAV && dashAsImage) {
            // 关屏时第一屏已经放在眼镜上了：只发一条"开屏"，马上就能看到；内容有变化再紧接着刷新
            standbyKey = null
            screenOffByUs = false; client.screenOnUrgent()
            glassesPaused = false
            cancelDashTimers(); armDashTimers()
            log("第一屏已在眼镜上，直接开屏")
            // 保险：紧接着再发一次当前画面（内容一样时眼镜上看不出变化；万一待机那张没收到，这里补上）
            lastPushedDash = ""
            pushDashboard(force = false, restartTimers = false)
            scheduleDashLive()
            updateNotification(); notifyUi()
            return
        }
        standbyKey = null
        lastPushedDash = ""
        if (screenOffByUs) { screenOffByUs = false; client.unblankAfterNextContent() }
        // 从官方主界面叫回时不先关屏：关屏再开要 1～2 秒，比露一下主界面更慢
        else if (dashHideMode != HIDE_HOME) client.blankUntilShown()
        pushDashboard(force = true)
    }

    /** 关屏收起时眼镜上放着的第一屏（抬头时直接开屏就能看到）；null = 没有放好。 */
    private var standbyKey: String? = null

    /**
     * 关屏收起期间，把看板第一屏放在眼镜上（屏幕关着看不到），每 30 秒看一次内容有没有变，变了才重发（压缩后约 2～3 KB）。
     * 抬头时只要发一条"开屏"，不用再等整张图传完。弹通知时开屏，底下看到的也是看板。
     */
    private val standbyRefresh: Runnable = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (appMode != AppMode.DASHBOARD || !glassesPaused || !screenOffByUs || linkState != LinkState.READY || !dashAsImage) return
            // 页面要重开（两条镜腿刚重新连上）：重开时会开屏，关屏期间不做，留到抬头时一起做
            if (client.reopenPending) { standbyKey = null; main.postDelayed(this, STANDBY_REFRESH_MS); return }
            // 页面已被眼镜退出（长按右镜腿）：不在黑屏下重开页面（2026-10-22 日志：眼镜回 status 5、过几秒又报页面退出，最后停在主界面）
            if (client.enteredAppId() != NimoProtocol.APP_ID_NAV) { standbyKey = null; return }
            dashPage = 0
            val key = dashKey()
            if (key != lastPushedDash) { lastPushedDash = key; client.showImage(renderDash(), DashboardImage.W, DashboardImage.H) }
            standbyKey = key
            main.postDelayed(this, STANDBY_REFRESH_MS)
        }
    }

    /** 看板多于一屏（卡片多于两张，或股票多于一屏）时，在显示期间自动轮换。 */
    private val dashCycle = object : Runnable {
        override fun run() {
            if (appMode != AppMode.DASHBOARD || glassesPaused) return
            if (notifyOver) { main.postDelayed(this, 1_000); return }    // 通知盖着：显示完再翻屏
            val pages = dashScreens().size
            if (pages <= 1) return
            // 会自动收起时，每屏只轮一遍，停在最后一屏直到收起；设成"不收起"才循环轮换
            if (dashAutoHideSec > 0 && dashPage >= pages - 1) return
            dashPage = (dashPage + 1) % pages
            val last = dashPage >= pages - 1
            // 下一屏也从真正显示出来时算起：显示满 5 秒再翻；最后一屏至少显示 5 秒才收起
            afterShownForDash {
                val now = android.os.SystemClock.uptimeMillis()
                if (dashAutoHideSec > 0 && last && hideAt - now < 5_000) {
                    main.removeCallbacks(dashHide); hideAt = now + 5_000; main.postDelayed(dashHide, 5_000)
                }
                main.postDelayed(this, 5_000)
            }
            pushDashboard(force = true, restartTimers = false)
        }
    }

    private fun cancelDashTimers() {
        timerToken++
        main.removeCallbacks(dashHide); main.removeCallbacks(dashCycle); main.removeCallbacks(dashLive); main.removeCallbacks(stockLive)
        main.removeCallbacks(headDownHide)
    }

    /** 看板上有会动的卡片（表盘、番茄钟）时，显示期间及时刷新；内容没变不重发。 */
    private val dashLive = Runnable { pushDashboard(force = false, restartTimers = false); scheduleDashLive() }

    private fun scheduleDashLive() {
        main.removeCallbacks(dashLive)
        if (appMode != AppMode.DASHBOARD || glassesPaused) return
        val on = cards.items.filter { it.enabled }.map { it.type }.toSet()
        val now = System.currentTimeMillis()
        val delay = when {
            CardType.POMODORO in on && pomodoro.state.running -> 1000 - now % 1000 + 20
            CardType.FACE in on -> 60_000 - now % 60_000 + 50
            else -> return
        }
        main.postDelayed(dashLive, maxOf(delay, client.imageIntervalMs() ?: 0))
    }

    /** 计时的批次：取消计时后，还在等"画面显示出来"的旧回调就作废。 */
    private var timerToken = 0
    /** 自动收起预定在什么时候（uptime）。 */
    private var hideAt = 0L

    /** 每次把看板重新显示出来时调用：等画面真正显示在眼镜上，再开始计时。 */
    private fun startDashTimers() {
        cancelDashTimers()
        if (appMode != AppMode.DASHBOARD) return
        shownAt = android.os.SystemClock.uptimeMillis()
        afterShownForDash { armDashTimers() }
        main.post(stockLive)
    }

    /** 看板显示着、开了股票卡片时，每秒取一次行情；价格变了才重发画面（上一轮没取完不叠加）。 */
    private var stockFetching = false
    private val stockLive: Runnable = object : Runnable {
        override fun run() {
            if (appMode != AppMode.DASHBOARD || glassesPaused || linkState != LinkState.READY) return
            if (cards.items.none { it.enabled && it.type == CardType.STOCKS }) return
            if (stockFetching) return
            val symbols = stockList()
            if (symbols.isEmpty()) return
            stockFetching = true
            val started = android.os.SystemClock.uptimeMillis()
            stockIo.execute {
                val fetched = symbols.map { sym -> stockPool.submit(java.util.concurrent.Callable { DashboardData.quote(sym) }) }
                    .map { runCatching { it.get(8, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() }
                main.post {
                    stockFetching = false
                    // 这一轮没取到的保留上一次的价格
                    val old = quotes.associateBy { it.symbol }
                    quotes = symbols.mapIndexed { i, sym -> fetched[i]?.takeIf { it.price != null } ?: old[sym] ?: Quote(sym, null, null) }
                    dashUpdated = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
                    if (appMode == AppMode.DASHBOARD && !glassesPaused) {
                        pushDashboard(force = false, restartTimers = false)
                        main.removeCallbacks(this)
                        main.postDelayed(this, maxOf(0L, started + 1_000 - android.os.SystemClock.uptimeMillis()))
                    }
                    notifyUi()
                }
            }
        }
    }
    private val stockPool by lazy { java.util.concurrent.Executors.newFixedThreadPool(4) }
    private val stockIo by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    /** 接下来那份内容显示到眼镜上之后执行（最多等 6 秒，发送出问题也照样继续）。 */
    override fun afterShown(action: () -> Unit) {
        var done = false
        val run = Runnable { if (!done) { done = true; action() } }
        client.whenNextContentShown { main.post(run) }
        main.postDelayed(run, 6_000)
    }

    /** 看板用：换了一轮计时就把还没到的回调作废。 */
    private fun afterShownForDash(action: () -> Unit) {
        val token = timerToken
        var done = false
        val run = Runnable { if (!done && token == timerToken) { done = true; action() } }
        client.whenNextContentShown { run.run() }
        main.postDelayed(run, 6_000)
    }

    /** 从现在（画面刚显示出来）开始计时：每屏显示满 5 秒再翻，到时间自动收起。 */
    private fun armDashTimers() {
        main.removeCallbacks(dashHide); main.removeCallbacks(dashCycle)
        if (appMode != AppMode.DASHBOARD || glassesPaused) return
        shownAt = android.os.SystemClock.uptimeMillis()
        val pages = dashScreens().size
        if (dashAutoHideSec > 0) {
            val delay = maxOf(dashAutoHideSec * 1000L, pages * 5_000L)
            hideAt = shownAt + delay
            main.postDelayed(dashHide, delay)
        }
        if (pages > 1) main.postDelayed(dashCycle, 5_000)
        if (!stockFetching) main.post(stockLive)
    }

    var weather: Weather? = null; private set
    var quotes: List<Quote> = emptyList(); private set
    var dashUpdated = ""; private set
    private var dashPage = 0
    private var lastWeatherAt = 0L
    /** 上次尝试取天气的时间。失败也记下，避免看板每分钟刷新时反复请求。 */
    private var lastWeatherTry = 0L
    private var lastPushedDash = ""
    private var refreshing = false

    val stocks by lazy { StockStore(this).also { it.migrateFrom(dashStocks) } }
    val todos by lazy { TodoStore(this).also { it.migrateFrom(dashTodos) } }
    lateinit var steps: StepsProvider
    var calendarEvents: List<CalEvent> = emptyList(); private set

    val cards by lazy { DashCardStore(this) }
    /** 网络卡片最近一次取到的内容和时间（按卡片 id）。 */
    private val webRows = HashMap<String, List<CardRow>>()
    private val webFetchedAt = HashMap<String, Long>()
    private val webLoading = HashSet<String>()

    /** 看板上显示的股票（勾选了的）；只取这些的行情。 */
    private fun stockList() = stocks.shown()

    /** 一张卡片现在要显示的行。 */
    fun cardRows(c: CardConfig, agendaLimit: Int = DashboardImage.ROWS): List<CardRow> {
        val now = System.currentTimeMillis()
        return when (c.type) {
            CardType.STOCKS -> {
                val bySym = quotes.associateBy { it.symbol }
                CardContent.stocks(stockList().map { bySym[it] ?: Quote(it, null, null) })
            }
            CardType.AGENDA -> CardContent.agenda(calendarEvents, todos.items, now, agendaLimit)
            CardType.FORECAST -> shownWeather()?.let { CardContent.forecast(it.hours, it.days) } ?: emptyList()
            CardType.COUNTDOWN -> CardContent.countdown(c.text, now)
            CardType.CLOCKS -> CardContent.clocks(c.text, now)
            CardType.FACE -> java.util.Calendar.getInstance().let {
                CardContent.face(PixelClock.styleOf(c.text), it.get(java.util.Calendar.HOUR_OF_DAY), it.get(java.util.Calendar.MINUTE))
            }
            CardType.POMODORO -> pomodoro.state.let { s ->
                if (!PomoLogic.started(s)) emptyList()
                else CardContent.pomodoro(s.phase.zh, s.running, pomodoro.remaining(), PomoLogic.progress(s, pomodoro.settings, now), s.done)
            }
            CardType.MEMORY -> memorySummaryForCard()?.let { CardContent.memory(it.todos, it.topics) } ?: emptyList()
            CardType.WEB -> webRows[c.id] ?: if (c.url.isBlank()) emptyList() else listOf(CardRow(c.name, right = "加载中…"))
            CardType.SIGHTS -> sightsCardRows()
        }
    }

    /** 看板的各屏：打开的卡片按顺序两两并排。 */
    fun dashScreens(): List<DashScreen> {
        val shown = cards.items.filter { it.enabled }.map { it to cardRows(it) }
        // 只有股票一张卡片、多于一屏时，左右两栏都放股票（一屏 8 只）
        val stocksOnly = shown.filter { it.second.isNotEmpty() }.let { it.size == 1 && it[0].first.type == CardType.STOCKS }
        return DashLayout.screens(shown.map { it.second }, dashRows(), pairSingle = stocksOnly,
            heads = shown.map { (c, rows) -> cardHead(c, rows, stocksOnly) })
    }

    /** 卡片框上的图标、名称和右上角小字。 */
    private fun cardHead(c: CardConfig, rows: List<CardRow>, stocksOnly: Boolean): CardHead = when (c.type) {
        // 不显示更新时间：眼镜顶部的状态栏已经有时间了
        CardType.STOCKS -> CardHead("stock", c.name, if (stocksOnly && rows.size > DashboardImage.ROWS) "${rows.size} 只" else "")
        CardType.AGENDA -> CardHead("cal", c.name, if (rows.isEmpty()) "" else "${rows.size} 项")
        CardType.FORECAST -> CardHead(DashboardImage.weatherIcon(shownWeather()?.desc), c.name, if (dashEnabled) dashCity else "")
        CardType.COUNTDOWN -> CardHead("flag", c.name)
        CardType.CLOCKS -> CardHead("globe", c.name)
        CardType.FACE -> CardHead("clock", c.name)
        CardType.POMODORO -> CardHead("tomato", c.name, pomodoro.state.done.let { if (it > 0) "今天 $it 个" else "" })
        CardType.MEMORY -> CardHead("memo", c.name)
        CardType.WEB -> CardHead("web", c.name)
        CardType.SIGHTS -> CardHead("pin", c.name, if (nearSights.isEmpty()) "" else "${nearSights.size} 个")
    }

    /** 卡片的开关、顺序、设置改了：回到第一屏，网络卡片立即重新获取。 */
    fun cardsChanged(refetch: String? = null) {
        if (refetch != null) { webFetchedAt.remove(refetch); webRows.remove(refetch) }
        dashPage = 0; lastPushedDash = ""
        refreshDashboard()
        if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
        notifyUi()
    }

    /** 到时间的网络卡片在后台重新获取（每张卡片按自己设的分钟数）。 */
    private fun fetchWebCards(force: Boolean) {
        val now = System.currentTimeMillis()
        for (c in cards.items) {
            if (!c.enabled || c.type != CardType.WEB || c.url.isBlank() || c.id in webLoading) continue
            val last = webFetchedAt[c.id] ?: 0L
            if (!force && now - last < c.minutes.coerceAtLeast(1) * 60_000L) continue
            webLoading.add(c.id)
            io.execute {
                val rows = try {
                    CardContent.parseWeb(DashboardData.fetchCard(c)).ifEmpty { listOf(CardRow(c.name, right = "没有内容")) }
                } catch (e: Exception) {
                    listOf(CardRow(c.name, right = "获取失败"), CardRow(e.message ?: e.javaClass.simpleName))
                }
                main.post {
                    webLoading.remove(c.id)
                    webFetchedAt[c.id] = System.currentTimeMillis()
                    if (rows != webRows[c.id]) {
                        webRows[c.id] = rows
                        if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
                        notifyUi()
                    }
                }
            }
        }
    }

    fun stocksChanged() { dashPage = 0; lastPushedDash = ""; refreshDashboard(); notifyUi() }
    fun todosChanged() { lastPushedDash = ""; if (appMode == AppMode.DASHBOARD) pushDashboard(force = false); notifyUi() }

    fun toggleAppMode() = switchAppMode(if (appMode == AppMode.READER) AppMode.DASHBOARD else AppMode.READER)

    /** 这次阅读是从语音菜单打开的：长按退出后画面照常回到主界面，不关屏（别的方式打开的阅读，退出后仍然关屏）。 */
    private var readFromMenu = false

    private fun setMode(mode: AppMode) {
        readFromMenu = false
        if (followOn && mode != AppMode.READER) stopFollow("切换到了别的页面")
        activeApp?.let { activeApp = null; it.onClose() }
        baseMode = mode
        cancelDashTimers()
        if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        headHidden = false
        stopAutoFlip()
        log(if (mode == AppMode.DASHBOARD) "切换到看板" else "切换到阅读")
        if (appMode == AppMode.DASHBOARD) { dashPage = 0; refreshDashboard(forceWeather = weather == null) }
        restartDashTimer()
        pushPage()
    }

    fun saveDashboard(stocks: String, todos: String) {
        dashStocks = stocks
        dashTodos = todos
        dashPage = 0
        log("仪表盘设置已保存")
        refreshDashboard(forceWeather = false)
        if (appMode == AppMode.DASHBOARD) pushDashboard(force = true)
    }

    fun setCity(name: String) {
        if (name.isBlank()) return
        prefs.edit().putBoolean("autoLocate", false).apply()   // 手动指定城市就不再自动定位
        log("查找城市：$name")
        io.execute {
            val place = runCatching { DashboardData.geocode(name.trim()) }.getOrNull()
            main.post {
                if (place == null) { log("没找到这个城市，换个写法试试（中文、日文或英文都可以）"); return@post }
                dashCity = place.name
                dashLat = place.lat
                dashLon = place.lon
                log("城市已设为 ${place.name}")
                refreshDashboard(forceWeather = true)
            }
        }
    }

    /** 取天气：看板开着、或原生看板显示天气开着才取。打开时取一次，之后每 4 小时一次；手动刷新不受这个间隔限制。 */
    private fun weatherDue(force: Boolean): Boolean {
        if (!dashEnabled && !nativeWeatherOn) return false
        if (force) return true
        // 没取到过（或上次失败）10 分钟后再试；取到过就每 4 小时一次
        val wait = if (weather == null) WEATHER_RETRY_MS else WEATHER_INTERVAL_MS
        return System.currentTimeMillis() - lastWeatherTry >= wait
    }

    /** 使用看板关着时不显示天气。 */
    private fun shownWeather(): Weather? = if (dashEnabled) weather else null

    /** 后台刷新行情（每次）。天气只在到了 4 小时间隔（或手动刷新）时取。 */
    fun refreshDashboard(forceWeather: Boolean = false) {
        steps.refresh()
        sightsCardRefresh(force = forceWeather)
        fetchWebCards(force = forceWeather)
        io.execute {
            val ev = runCatching { CalendarReader.upcoming(this) }.getOrDefault(emptyList())
            main.post { if (ev != calendarEvents) { calendarEvents = ev; if (appMode == AppMode.DASHBOARD) pushDashboard(force = false) } }
        }
        if (weatherDue(forceWeather)) {
            if (autoLocate) locate() else if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon)
        }
        if (refreshing) return
        refreshing = true
        val symbols = stockList()
        io.execute {
            val qs = symbols.map { DashboardData.quote(it) }
            main.post {
                refreshing = false
                quotes = qs
                dashUpdated = java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date())
                val failed = qs.count { it.price == null }
                if (failed > 0) log("有 $failed 只股票没取到行情，检查代码是否正确")
                if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
                notifyUi()
            }
        }
    }

    private fun fetchWeather(lat: Double, lon: Double) {
        if (!dashEnabled && !nativeWeatherOn) return
        lastWeatherTry = System.currentTimeMillis()
        io.execute {
            val result = runCatching { DashboardData.weather(lat, lon) }
            main.post {
                val w = result.getOrNull()
                if (w == null) {
                    log("天气获取失败：${result.exceptionOrNull()?.message ?: "没有数据"}")
                    return@post
                }
                weather = w
                lastWeatherAt = System.currentTimeMillis()
                log("天气：${dashCity.ifBlank { "未设城市" }} ${w.desc} ${w.temp.toInt()}°")
                pushNativeWeatherIfHome()
                if (appMode == AppMode.DASHBOARD && dashEnabled) pushDashboard(force = false)
                notifyUi()
            }
        }
    }

    private var locating = false

    /** 用手机定位确定城市和天气坐标（有精确定位权限就用精确位置）。失败时沿用上次的位置。 */
    @SuppressLint("MissingPermission")
    fun locate() {
        if (locating) return
        if (checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            log("没有定位权限，请在看板页打开「自动定位」并允许")
            if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon)
            return
        }
        if (hasFineLocation()) {
            locating = true
            preciseLocation { l ->
                locating = false
                if (l != null) useLocation(l) else { log("定位失败，沿用上次的位置"); if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon) }
            }
            return
        }
        val lm = getSystemService(android.location.LocationManager::class.java) ?: return
        val enabled = lm.getProviders(true)
        val last = enabled.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        val fresh = last != null && System.currentTimeMillis() - last.time < 30 * 60_000L
        if (fresh) { useLocation(last!!); return }
        val provider = listOf("fused", android.location.LocationManager.NETWORK_PROVIDER, android.location.LocationManager.GPS_PROVIDER)
            .firstOrNull { it in enabled }
        if (provider == null) {
            if (last != null) useLocation(last) else { log("手机定位没有打开"); if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon) }
            return
        }
        locating = true
        val done = { loc: android.location.Location? ->
            locating = false
            val l = loc ?: last
            if (l != null) useLocation(l) else { log("定位失败，沿用上次的位置"); if (!dashLat.isNaN()) fetchWeather(dashLat, dashLon) }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            lm.getCurrentLocation(provider, null, mainExecutor) { done(it) }
        } else {
            @Suppress("DEPRECATION")
            lm.requestSingleUpdate(provider, object : android.location.LocationListener {
                override fun onLocationChanged(l: android.location.Location) { done(l) }
                @Deprecated("旧接口") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                override fun onProviderEnabled(p: String) {}
                override fun onProviderDisabled(p: String) {}
            }, Looper.getMainLooper())
        }
        main.postDelayed({ if (locating) done(null) }, 20_000)
    }

    private fun useLocation(l: android.location.Location) {
        val lat = l.latitude
        val lon = l.longitude
        dashLat = lat
        dashLon = lon
        fetchWeather(lat, lon)
        io.execute {
            val name = reverseGeocode(lat, lon)
            main.post {
                if (name != null && name != dashCity) { dashCity = name; log("定位：$name") }
                lastPushedDash = ""
                if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
                notifyUi()
            }
        }
    }

    /** 坐标 → 城市名。先用系统的地理编码，不可用时用免费的 BigDataCloud 接口。 */
    private fun reverseGeocode(lat: Double, lon: Double): String? {
        runCatching {
            @Suppress("DEPRECATION")
            val a = android.location.Geocoder(this, Locale.SIMPLIFIED_CHINESE).getFromLocation(lat, lon, 1)?.firstOrNull()
            val n = a?.locality ?: a?.subAdminArea ?: a?.adminArea
            if (!n.isNullOrBlank()) return n
        }
        return runCatching { DashboardData.reverseGeocode(lat, lon) }.getOrNull()
    }

    private val dashTick = object : Runnable {
        override fun run() {
            if (appMode != AppMode.DASHBOARD) return
            refreshDashboard()
            main.postDelayed(this, 60_000L)
        }
    }

    private fun restartDashTimer() {
        main.removeCallbacks(dashTick)
        if (appMode == AppMode.DASHBOARD) main.postDelayed(dashTick, 60_000L)
    }

    fun dashboardPreview(): Pair<String, String> {
        val screens = dashScreens()
        if (dashPage >= screens.size) dashPage = 0
        val head = DashboardImage.header(java.util.Calendar.getInstance(), steps.steps, dashCity, shownWeather(),
            GlassesFonts.text(glassesFontPx), 10_000)
        val status = head + if (screens.size > 1) "  ${dashPage + 1}/${screens.size}" else ""
        return status to DashboardFormatter.body(screens[dashPage], charsPerLine)
    }

    private fun dashRows() = if (dashAsImage) DashboardImage.ROWS else linesPerPage

    /** 看板现在是第几屏、一共几屏（从 0 数）。 */
    fun dashPageInfo(): Pair<Int, Int> { val n = dashScreens().size; return dashPage.coerceIn(0, n - 1) to n }

    /** 眼镜上看板当前这一屏的样子（手机上预览）。 */
    fun dashboardBitmap(): android.graphics.Bitmap {
        val screens = dashScreens()
        val p = dashPage.coerceIn(0, screens.size - 1)
        return DashboardImage.renderBitmap(java.util.Calendar.getInstance(), steps.steps, dashCity, shownWeather(), screens[p], p, screens.size, glassesFontPx)
    }

    private fun pushDashboard(force: Boolean, restartTimers: Boolean = true) {
        if (alignTesting) return
        if (dashAtHome) {
            // 不用看板：萤读自己的看板页不在眼镜上打开，眼镜留在主界面
            if (client.enteredAppId() != null) client.quitCurrent()
            glassesPaused = true
            notifyUi()
            return
        }
        // 通知正盖在看板上：自动刷新（股价每秒、时钟……）先不发，免得把通知冲掉；用户主动翻屏、叫回看板就结束通知
        if (notifyOver) {
            if (!force) { notifyUi(); return }
            notifyOver = false; main.removeCallbacks(endNotifyOver); clearNotifyWindow()
        }
        val (status, body) = dashboardPreview()
        val key = dashKey(status, body)
        if (glassesPaused && !force) { notifyUi(); return }   // 自动刷新不打扰已收起的眼镜
        if (force && screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        glassesPaused = false
        headHidden = false
        if (force && restartTimers) { startDashTimers(); shownAt = android.os.SystemClock.uptimeMillis() }
        if (!force && key == lastPushedDash) { notifyUi(); return }
        lastPushedDash = key
        if (dashAsImage) client.showImage(renderDash(), DashboardImage.W, DashboardImage.H)
        else if (displayPage == DisplayPage.PROMPTER) client.showText(body, status)
        else client.showText(status + "\n" + body)
        scheduleDashLive()
        notifyUi()
    }

    private fun dashKey(): String { val (status, body) = dashboardPreview(); return dashKey(status, body) }
    private fun dashKey(status: String, body: String) = (if (dashAsImage) "I" else "T") + status + "\u0000" + body

    private fun renderDash(): ByteArray {
        val screens = dashScreens()
        val sc = screens[dashPage.coerceIn(0, screens.size - 1)]
        return DashboardImage.render(java.util.Calendar.getInstance(), steps.steps, dashCity, shownWeather(),
            sc, dashPage, screens.size, glassesFontPx)
    }

    fun flipDashboard(delta: Int) { if (glassesPaused) resumeGlasses(); dashFlip(delta) }

    private fun dashFlip(delta: Int) {
        val pages = dashScreens().size
        dashPage = ((dashPage + delta) % pages + pages) % pages
        pushDashboard(force = true)
    }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        // 闪退记录里带上最近的日志（日志只在内存里，闪退后就没了）
        CrashLog.recent = { logLines.take(60) }
        instance = this
        LocalAsr.appCtx = applicationContext
        main.postDelayed({ agentPollSoon() }, 10_000)   // 上次还没做完的命令：接着查回复
        LocalAsr.log = { log(it) }
        LocalAsr.onChanged = { notifyUi(); if (LocalAsr.ready() && asrLocal) memKickTranscribe() }
        JaAsr.appCtx = applicationContext
        JaAsr.log = { log(it) }
        JaAsr.onChanged = { notifyUi() }
        OfflineTranslate.log = { log(it) }
        OfflineTranslate.onChanged = { notifyUi() }
        main.postDelayed({ OfflineTranslate.refresh() }, 3_000)
        io.execute { runCatching { FollowModel.cleanupOld(this) } }
        GlassesFonts.init(this)
        steps = StepsProvider(this) { if (appMode == AppMode.DASHBOARD) pushDashboard(force = false); notifyUi() }
        client = NimoClient(this, this)
        client.batteryWatch = { uiVisible }
        client.page = displayPage
        if (prefs.getBoolean("powerSaveBlanked", false)) {
            restoreDisplayOff = if (prefs.contains("displayOffUser")) prefs.getBoolean("displayOffUser", false) else false
            prefs.edit().remove("powerSave").remove("powerSaveBlanked").apply()
            log("节电已取消：连上后把息屏还回原来的设置")
        } else if (prefs.contains("powerSave")) prefs.edit().remove("powerSave").apply()
        if (appMode == AppMode.DASHBOARD) { refreshDashboard(forceWeather = dashEnabled); restartDashTimer() }
        prefs.getString("lastBook", null)?.let { openBook(Uri.parse(it), fromRestore = true) }
        pomodoro.restore()
        workout.restore()
        // 全天记忆：定好今晚的总结，把上次没转完的文字接着转
        scheduleSummary()
        main.postDelayed({ memKickTranscribe(); memPurge() }, 10_000)
        // 景点介绍：开着的话 1 分钟后查第一次
        scheduleSights(60_000L)
        // 通知使用权授权了但系统没连上（更新萤读后常见）：8 秒后还没连上就请系统重连
        main.postDelayed({ PhoneNotificationService.rebindIfNeeded(this, "NimoGo 启动") }, 8_000)
        // 手机改了时间或换了时区：重新给眼镜校时；另外每天校一次
        registerReceiver(timeReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        main.postDelayed(dailyTimeSync, DAY_MS)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        when (intent?.action) {
            ACTION_PREV -> if (appMode == AppMode.READER) prevPage() else dashFlip(-1)
            ACTION_NEXT -> if (appMode == AppMode.READER) nextPage() else dashFlip(1)
            ACTION_AUTO -> if (appMode == AppMode.READER) { if (glassesPaused) pushPage(); toggleAutoFlip() } else toggleShow()
            ACTION_NOTIFY -> {
                val i = intent ?: return START_NOT_STICKY
                onPhoneNotification(i.getStringExtra("nApp") ?: "", i.getStringExtra("nTitle") ?: "",
                    i.getStringExtra("nText") ?: "", pkg = i.getStringExtra("nPkg"))
            }
        }
        return START_NOT_STICKY
    }

    private val timeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            client.resyncTime(if (i.action == Intent.ACTION_TIMEZONE_CHANGED) "手机换了时区" else "手机改了时间")
        }
    }
    private val dailyTimeSync: Runnable = object : Runnable {
        override fun run() { client.resyncTime("每天一次"); main.postDelayed(this, DAY_MS) }
    }

    /** App 到前台才问电量；退到后台就停。 */
    fun onUiVisible(visible: Boolean) {
        uiVisible = visible
        if (!visible) {
            main.removeCallbacks(brightnessStep)
            brightnessAnim = null
        }
        if (::client.isInitialized) client.syncBatteryWatch()
    }

    /** 打开 NimoGo 时：还有没推出去的通知就先连上再推；否则按原来的，慢慢重试中的马上试一次。 */
    fun onUiShown() {
        if (!holdOff && linkState == LinkState.DISCONNECTED && offlineQueue.isNotEmpty())
            relink("打开了 NimoGo：还有没发出的通知", quiet = true)
        else client.reconnectNow()
    }

    /** 系统有没有把萤读从"电池优化"里放出来（没放出来时后台容易被杀，通知和重连会断）。 */
    fun ignoringBatteryOptimizations(): Boolean =
        getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    override fun onDestroy() {
        runCatching { unregisterReceiver(timeReceiver) }
        main.removeCallbacks(dailyTimeSync)
        instance = null
        CrashLog.recent = null
        runCatching { tape.stopPlay() }
        if (recWantsMic || recPhoneOn) tape.stop()
        activeApp?.onClose()
        assistMediaOff()
        OfflineTranslate.closeAll()
        if (navCreated) nav.shutdown()
        steps.stop()
        main.removeCallbacks(dashLive); main.removeCallbacks(stockLive)
        memEngine.stop()
        main.removeCallbacks(summaryTimer)
        main.removeCallbacks(sightsTimer); main.removeCallbacks(sightNext)
        stopAutoFlip()
        main.removeCallbacks(dashTick)
        endLink()
        io.shutdown()
        super.onDestroy()
    }

    // ---------- 连接 ----------

    var deviceName = ""; private set

    fun switchAppMode(mode: AppMode) {
        if (mode == AppMode.APP || appMode == mode) return
        setMode(mode)
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        deviceName = runCatching { device.name }.getOrNull() ?: device.address
        prefs.edit().putString("glassesAddr", device.address).apply()
        holdOff = false
        showDashboardOnReady = true
        startForegroundService(Intent(this, ReaderService::class.java))
        client.connect(device)
    }

    fun disconnect() {
        holdOff = true
        endLink()
    }

    /** 用户主动断开（或交给官方 app）。为 true 时不再自动重连。 */
    private var holdOff = false
    /** 这次重连只为了推通知，连上后不要把上次的画面打开。 */
    private var quietLink = false
    /** 上一版节电临时打开过息屏：连上后还回用户自己的开关。null = 不用还。 */
    private var restoreDisplayOff: Boolean? = null

    private fun endLink(announce: Boolean = true) {
        val off = restoreDisplayOff
        restoreDisplayOff = null
        if (off != null && linkState == LinkState.READY) client.disconnect(displayOff = off, announce = announce)
        else client.disconnect(announce = announce)
    }

    /** 通知来了但没连着：有的手机要等界面到前台才肯连。通知服务可以拉起一个看不见的界面。 */
    fun shouldWakeForLink(): Boolean {
        if (holdOff || linkState == LinkState.READY || uiVisible || client.autoConnectCoolingDown()) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastLinkWakeAt < 20_000) return false
        lastLinkWakeAt = now
        return true
    }

    private var lastLinkWakeAt = 0L

    /** 看不见的界面到了前台：把没连上的眼镜再连一次。 */
    fun onLinkWake() {
        if (holdOff || linkState == LinkState.READY) return
        log("有通知：到前台再连接")
        if (linkState == LinkState.DISCONNECTED) relink("有通知", quiet = true)
        else client.restartIfConnecting()
    }
    @SuppressLint("MissingPermission")
    private fun relink(why: String, quiet: Boolean): Boolean {
        if (holdOff) return false
        if (quiet && client.skipAutoConnect(why)) return false
        if (linkState == LinkState.READY) return true
        if (linkState != LinkState.DISCONNECTED) {
            log("$why：正在连接，这条通知等连上再推")
            if (quiet) quietLink = true
            return true
        }
        val addr = client.deviceAddress() ?: prefs.getString("glassesAddr", null)
        if (addr.isNullOrEmpty()) { log("$why：还没连过眼镜，无法重连"); return false }
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) { log("$why：手机蓝牙关着，连不上"); return false }
        val dev = runCatching { adapter.getRemoteDevice(addr) }.getOrNull() ?: return false
        quietLink = quiet
        if (quiet) client.clearPending()
        showDashboardOnReady = false
        deviceName = runCatching { dev.name }.getOrNull() ?: dev.address
        log("$why：直接连接眼镜")
        // 这里常在后台被调用（息屏时来通知）：Android 12 起后台再调 startForeground 可能被系统拒绝并抛异常，
        // 不接住就整个 app 闪退。服务本来就在前台，失败了只记一笔，照样去连。
        runCatching { startInForeground() }.onFailure { log("$why：后台更新前台服务被系统拒绝（${it.javaClass.simpleName}），照样连接") }
        client.connect(dev, forNotify = quiet)
        return true
    }

    /** 把眼镜交给官方 app：停掉翻译、收起画面、断开连接（不自动重连）。 */
    fun handOffToOfficial() {
        holdOff = true
        stopAutoFlip()
        client.quitCurrent()
        main.postDelayed({
            endLink(announce = false)
            log("已断开，眼镜交给官方 app 使用")
        }, 300)
    }

    /** 完全退出：断开眼镜并结束前台服务。 */
    fun shutdown() {
        endLink()
        stopAutoFlip()
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * 眼镜现在的亮度（0..100）：连接时从眼镜读，自动亮度过渡、手动调时跟着更新（和官方 app 一样，用来显示和算偏移）。
     */
    var brightnessPct: Int
        get() = prefs.getInt("brightnessPct", 6)
        private set(v) = prefs.edit().putInt("brightnessPct", v.coerceIn(0, 100)).apply()

    private fun pctOf(level: Int) = Math.round(level * 100.0 / NimoProtocol.MAX_BRIGHTNESS_LEVEL).toInt()

    /** 调亮度：和官方一样，开着自动亮度时不关它，只发偏移。 */
    fun setBrightness(percent: Int) {
        if (linkState != LinkState.READY) return
        main.removeCallbacks(brightnessStep); brightnessAnim = null
        autoBrightFilter.reset()
        client.setBrightness(percent, brightnessPct, autoBrightness == true)
        brightnessPct = percent
        notifyUi()
    }

    override fun onBrightnessLevel(level: Int) {
        brightnessPct = pctOf(level)
        notifyUi()
    }

    /** 自动亮度平滑过渡：(开始的百分比, 目标百分比, 开始时间)。和官方一样 4 秒、50 毫秒一步、先快后慢。 */
    private var brightnessAnim: Triple<Double, Double, Long>? = null
    private val autoBrightFilter = AutoBrightnessFilter()
    private var brightnessSentLevel = -1
    private val brightnessStep: Runnable = object : Runnable {
        override fun run() {
            val (from, to, start) = brightnessAnim ?: return
            val t = ((android.os.SystemClock.uptimeMillis() - start) / BRIGHTNESS_FADE_MS.toDouble()).coerceIn(0.0, 1.0)
            val e = 1 - (1 - t) * (1 - t)
            val pct = from + (to - from) * e
            val lvl = (pct / 100.0 * NimoProtocol.MAX_BRIGHTNESS_LEVEL).toInt()
            if (lvl != brightnessSentLevel) { brightnessSentLevel = lvl; client.setBrightnessLevel(lvl) }
            brightnessPct = Math.round(pct).toInt()
            if (t >= 1.0) { brightnessAnim = null; notifyUi(); return }
            main.postDelayed(this, 50)
        }
    }

    /** 眼镜按环境光算出了新的亮度：开着自动亮度、并且 NimoGo 在前台时，平滑地设过去。
     *  退到后台不回写，避免为了亮度一直和眼镜通信。 */
    override fun onAutoBrightnessLevel(level: Int) {
        if (autoBrightness != true || linkState != LinkState.READY || !uiVisible) return
        val cur = brightnessPct.toDouble()
        // 同一个环境里眼镜报的档位会上下跳：先平滑、差得不够多就不动、两次调整之间隔开（AutoBrightnessFilter）
        val target = autoBrightFilter.feed(android.os.SystemClock.uptimeMillis(), NimoClient.autoPercent(level), cur) ?: return
        if (Math.abs(target - cur) < 0.5) return
        log("自动亮度：${cur.toInt()}% → ${target.toInt()}%（$level 档）")
        main.removeCallbacks(brightnessStep)
        brightnessSentLevel = NimoClient.brightnessLevel(brightnessPct)
        brightnessAnim = Triple(cur, target, android.os.SystemClock.uptimeMillis())
        main.post(brightnessStep)
    }

    fun toggleDisplayPage() {
        displayPage = if (displayPage == DisplayPage.PROMPTER) DisplayPage.NOTE else DisplayPage.PROMPTER
        client.page = displayPage
        log(if (displayPage == DisplayPage.PROMPTER) "切换到提词器页面" else "切换到笔记页面")
        repaginate(currentOffset())
    }

    // ---------- 书 ----------

    @SuppressLint("Range")
    fun openBook(uri: Uri, fromRestore: Boolean = false) {
        loading = true
        notifyUi()
        io.execute {
            val result = runCatching {
                val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(c.getColumnIndex(OpenableColumns.DISPLAY_NAME)) else null
                } ?: "未命名"
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                Book.load(name, bytes)
            }
            main.post {
                loading = false
                result.onSuccess { b ->
                    if (followOn) stopFollow("换了一本书")
                    book = b
                    bookUri = uri.toString()
                    prefs.edit().putString("lastBook", bookUri).apply()
                    log("已打开《${b.title}》，${b.text.length} 字，${b.chapters.size} 章")
                    repaginate(savedOffset())
                }.onFailure { e ->
                    if (!fromRestore) log("打开失败：${e.message}")
                    else prefs.edit().remove("lastBook").apply()
                    notifyUi()
                }
            }
        }
    }

    fun applyLayout(perLine: Int, perPage: Int) {
        charsPerLine = perLine.coerceIn(4, 60)
        linesPerPage = perPage.coerceIn(1, 20)
        repaginate(currentOffset())
    }

    private fun repaginate(offset: Int, push: Boolean = true) {
        val b = book ?: return
        val p = Paginator(b, charsPerLine, linesPerPage)
        paginator = p
        topLine = p.lineIndexForOffset(offset)
        log("排版完成：共 ${p.lineCount} 行，约 ${p.pageCount} 屏")
        if (push) pushPage()
    }

    val pageCount: Int get() = paginator?.pageCount ?: 0

    /** 当前大约是第几屏（从 1 开始），用于界面显示。 */
    val pageNumber: Int get() = paginator?.let { topLine / it.rows + 1 } ?: 0

    fun currentPage(): Page? = paginator?.view(topLine)

    fun currentOffset(): Int = paginator?.lineStartOf(topLine) ?: savedOffset()

    fun progressPercent(): Double {
        val b = book ?: return 0.0
        if (b.text.isEmpty()) return 0.0
        val end = currentPage()?.end ?: 0
        return end * 100.0 / b.text.length
    }

    fun currentChapterTitle(): String {
        val b = book ?: return ""
        return b.chapters.getOrNull(b.chapterIndexAt(currentOffset()))?.title ?: ""
    }

    // ---------- 音量键翻页（阅读） ----------

    /**
     * 音量键翻页：0 关，1 上一页 / 下一页，2 上一行 / 下一行（音量 + 往前，音量 − 往后；按住连续翻，和官方提词器一样）。
     * 只在萤读的阅读页面开着（在前台）时有效；锁屏、后台、别的页面里音量键照常调音量。
     */
    var volumeKeys: Int
        get() = prefs.getInt("volumeKeys", 0)
        set(v) { prefs.edit().putInt("volumeKeys", v).apply(); notifyUi() }

    /** 现在音量键用来翻页吗（在阅读、开了这个设置、眼镜连着）。 */
    val volumeKeysActive: Boolean get() = volumeKeys != 0 && appMode == AppMode.READER && paginator != null && linkState == LinkState.READY

    private var lastVolumeKeyAt = 0L

    /** 按了音量键（up = 音量 +）：在翻页就翻、返回 true；不翻页返回 false（照常调音量）。 */
    fun volumeKey(up: Boolean, repeat: Boolean = false): Boolean {
        if (!volumeKeysActive) return false
        val now = android.os.SystemClock.uptimeMillis()
        // 按住时系统连发很快：翻页 0.35 秒一次，翻行 0.15 秒一次
        if (repeat && now - lastVolumeKeyAt < (if (volumeKeys == 1) 350 else 150)) return true
        lastVolumeKeyAt = now
        val rows = paginator?.rows ?: return true
        val step = if (volumeKeys == 1) rows else 1
        if (glassesPaused) resumeGlasses()
        moveBy(if (up) -step else step)
        return true
    }

    // ---------- 语音跟读 ----------
    // 眼镜麦克风 → 手机上离线识别（sherpa-onnx）→ 和讲稿按拼音对齐 → 正在念的行放在倒数第几行，图片显示时加亮并画下划线。
    // 每一步都写进跟读日志（files/follow/），「导出跟读日志」存到下载里。

    private val followPrefs by lazy { getSharedPreferences("follow", MODE_PRIVATE) }
    val followLog by lazy { FollowLog(java.io.File(filesDir, "follow")) }
    /** 跟读用的模型（2026-10-21 实测后统一用 SenseVoice，和「手机离线」转文字共用）。 */
    val followModel get() = FollowModel.SENSE_VOICE
    /** 正在念的行放在倒数第几行（1 = 最后一行，0 = 中间）。 */
    var followFromBottom: Int
        get() = followPrefs.getInt("fromBottom", 2).let { if (it == 1) 2 else it }   // 「最后一行」这个选项去掉了
        set(v) { followPrefs.edit().putInt("fromBottom", v).apply(); if (followOn) followApply(followAligner.offset, "改了位置设置"); notifyUi() }


    var followOn = false; private set
    /** 给手机界面看的状态（下载进度、出错原因等）。 */
    var followStatus = ""; private set
    /** 最近听到的文字（这一句）。 */
    var followHeard = ""; private set
    var followDownloading = false; private set
    private var followCancel = false
    private var followWantsMic = false
    private var followAsr: FollowRecognizer? = null
    private var followAligner = FollowAligner()
    private val followDict = HashMap<String, Int>()
    private val pinyin by lazy { PinyinTable(assets.open("follow/pinyin.txt").bufferedReader().readText()) }
    private var followDecoder: OpusDecoder? = null
    private val followPcm = ShortArray(960)
    private var followBuf = FloatArray(1600)
    private var followN = 0
    private var followLastFrameAt = 0L
    private var followFrames = 0
    private var followStatFramesAt = 0L
    private var followMoves = 0
    private var followJumps = 0
    private var followStartAt = 0L
    private var followLastPartialAt = 0L
    private var followUiAt = 0L
    private var followLastMoveAt = 0L
    private var followFlipAt = 0L

    fun toggleFollow() { if (followOn || followDownloading) stopFollow("手动关掉") else startFollow() }

    fun startFollow() {
        val p = paginator
        if (appMode != AppMode.READER || p == null || book == null) { followStatus = "先打开讲稿，在眼镜上显示阅读"; notifyUi(); return }
        if (!micAvailable) { followStatus = "眼镜没连上（或这副眼镜不支持麦克风）"; notifyUi(); return }
        val m = followModel
        if (m.ready(this)) { beginFollow(); return }
        followDownloading = true; followCancel = false
        followStatus = "正在下载识别模型 ${m.zh}…"
        notifyUi()
        Thread {
            val r = runCatching {
                m.download(this, { msg -> main.post { log("跟读：$msg") } },
                    { done, total -> main.post { followStatus = "正在下载识别模型：${done / 1_000_000} / ${if (total > 0) total / 1_000_000 else m.mb} MB"; notifyUi() } },
                    { followCancel })
            }
            main.post {
                followDownloading = false
                r.onSuccess { followStatus = "模型下载好了"; beginFollow() }
                    .onFailure { e -> followStatus = if (followCancel) "已取消下载" else "下载失败：${e.message ?: e.javaClass.simpleName}"; log("跟读：$followStatus"); notifyUi() }
            }
        }.apply { name = "follow-download" }.start()
    }

    private fun beginFollow() {
        if (paginator == null) return
        if (appMode != AppMode.READER) { followStatus = "先在眼镜上显示阅读"; notifyUi(); return }
        stopAutoFlip()
        if (glassesPaused) resumeGlasses()
        // 跟读时用文字显示：设成图片的，按提词器的行数、字数重新排版（位置不变）
        val reflow = readerAsImage
        val startOffset = currentOffset()
        followOn = true
        if (reflow) repaginate(startOffset, push = false)
        val p = paginator ?: return
        val m = followModel
        followAligner = FollowAligner().apply { offset = p.lineStartOf(topLine) }
        followLastMoveAt = System.currentTimeMillis()
        followDict.clear()
        followHeard = ""; followN = 0; followFrames = 0; followMoves = 0; followJumps = 0
        followStartAt = System.currentTimeMillis(); followStatFramesAt = followStartAt; followLastFrameAt = followStartAt
        followLog.start("模型 ${m.name}；${Build.MANUFACTURER} ${Build.MODEL}，Android ${Build.VERSION.RELEASE}；NimoGo ${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()}；" +
            "《${book?.title}》${book?.text?.length} 字；显示 文字（${displayPage.name}，跟读时不用图片），" +
            "每屏 ${p.rows} 行、每行约 $charsPerLine 字；正在念的行放在倒数第 ${followFromBottom} 行（0 = 中间）；从第 $topLine 行（第 ${followAligner.offset} 字）开始")
        followLog.d("对齐", "拼音表 ${pinyin.size} 字")
        followDecoder = OpusDecoder(NimoMic.SAMPLE_RATE, 1)
        val onText: (String, Boolean, Long, Long) -> Unit = { text, final, audioAt, decodeMs -> onFollowText(text, final, audioAt, decodeMs) }
        val onErr: (String) -> Unit = { err -> followStatus = err; log("跟读：$err"); stopFollow(err) }
        followAsr = FollowSenseAsr(followLog, onText, onErr).also { it.start() }
        followWantsMic = true; glassesMic(true)
        followOn = true
        followStatus = "正在听…"
        log("跟读：开始（模型 ${m.zh}）")
        main.removeCallbacks(followWatch); main.postDelayed(followWatch, 5_000)
        pushPage()
    }

    /** push = false：不重新发画面（眼镜刚退出页面时，发了会把页面又打开）。 */
    fun stopFollow(reason: String, push: Boolean = true) {
        if (followDownloading) { followCancel = true; return }
        if (!followOn) return
        followOn = false
        main.removeCallbacks(followWatch); main.removeCallbacks(followStatusPush)
        val secs = (System.currentTimeMillis() - followStartAt) / 1000
        followAsr?.let { a ->
            followLog.d("结束", "$reason；跟读 $secs 秒，收到声音 ${followFrames / 100} 秒，识别解码共 ${a.totalDecodeMs} ms / 声音 ${a.totalAudioMs} ms" +
                "（实时率 %.2f），移动 $followMoves 次（其中跳过 $followJumps 次），最后在第 ${followAligner.offset} 字".format(
                    if (a.totalAudioMs > 0) a.totalDecodeMs.toDouble() / a.totalAudioMs else 0.0))
            a.stop()
        }
        followAsr = null; followDecoder = null
        followLog.stop()
        followWantsMic = false; glassesMic(false)
        followStatus = "已停止（$reason）"
        log("跟读：停止（$reason）")
        // 设成图片的：恢复图片的排版（位置不变）
        if (readerAsImage && book != null) { repaginate(currentOffset(), push = push); if (!push) notifyUi() }
        else if (push) pushPage() else notifyUi()
    }

    /** 几秒没收到声音：记下来，再开一次麦克风（蓝牙偶尔丢了开麦的命令）。 */
    private val followWatch: Runnable = object : Runnable {
        override fun run() {
            if (!followOn) return
            val gap = System.currentTimeMillis() - followLastFrameAt
            if (gap > 5_000) { followLog.d("麦克风", "${gap / 1000} 秒没收到声音，重新打开眼镜麦克风"); glassesMic(true) }
            main.postDelayed(this, 5_000)
        }
    }

    private fun followFrames(frames: List<NimoMic.Frame>) {
        val d = followDecoder ?: return
        val asr = followAsr ?: return
        val now = System.currentTimeMillis()
        val gap = now - followLastFrameAt
        if (gap > 300 && followFrames > 0) followLog.d("麦克风", "声音断了 $gap ms")
        followLastFrameAt = now
        for (f in frames) {
            val n = try { d.decode(f.packet, 0, f.packet.size, followPcm, 0, followPcm.size, false) } catch (e: Exception) { followLog.d("麦克风", "Opus 解码失败：$e"); 0 }
            followFrames++
            for (k in 0 until n) {
                followBuf[followN++] = followPcm[k] / 32768f
                if (followN == followBuf.size) {
                    // 每 0.1 秒送一次
                    if (asr.loaded) asr.feed(followBuf, now)
                    followBuf = FloatArray(1600); followN = 0
                }
            }
        }
        if (now - followStatFramesAt >= 10_000) {
            followLog.d("麦克风", "累计收到 ${followFrames} 帧（${followFrames / 100} 秒声音），跟读开始 ${(now - followStartAt) / 1000} 秒")
            followStatFramesAt = now
        }
    }

    private fun onFollowText(text: String, final: Boolean, audioAt: Long, decodeMs: Long) {
        if (!followOn) return
        val p = paginator ?: return
        val b = book ?: return
        val now = System.currentTimeMillis()
        followHeard = text
        followLog.d(if (final) "整句" else "识别", "「$text」 声音收到后 ${now - audioAt} ms 出字（这次解码 $decodeMs ms）")
        if (audioAt < followFlipAt) { followLog.d("对齐", "这段声音是手动翻页前的，不用"); return }
        // 一直在说、却 10 秒没对上：多半是跟丢了，放宽范围重新找
        if (followAligner.locked && now - followLastMoveAt > 10_000) { followAligner.locked = false; followLog.d("对齐", "10 秒没对上，放宽范围重新找") }
        val off = followAligner.offset
        val from = (off - 600).coerceAtLeast(0)
        val to = (off + 4_000).coerceAtMost(b.text.length)
        val t0 = System.nanoTime()
        val script = FollowText.tokenize(b.text, from, to, pinyin, followDict)
        var cur = 0
        while (cur < script.size && script.starts[cur] < off) cur++
        // 只在「正在念的行开头 → 往后 3 行」里找，随意发挥时不会跳到别处去（2026-10-26）
        val readLine = p.lineIndexForOffset((off - 1).coerceAtLeast(0))
        val (l0, l1) = FollowLimits.lines(readLine, topLine, p.rows, p.lineCount, followAligner.locked)
        val loChar = p.lineStartOf(l0); val hiChar = p.lineEndOf(l1)
        var minIdx = 0
        while (minIdx < script.size && script.starts[minIdx] < loChar) minIdx++
        var maxIdx = minIdx
        while (maxIdx < script.size && script.starts[maxIdx] < hiChar) maxIdx++
        val hyp = FollowText.tokenize(text, 0, text.length, pinyin, followDict)
        val r = followAligner.update(hyp.ids, script, cur, minIdx, maxIdx)
        val us = (System.nanoTime() - t0) / 1000
        val ctx = b.text.substring(r.to.coerceIn(0, b.text.length).let { maxOf(0, it - 10) }, r.to.coerceIn(0, b.text.length)).replace('\n', '⏎')
        followLog.d("对齐", "${r.reason}：第 ${r.from} → ${r.to} 字（${r.distance} 个音节，得分 ${r.score}，窗口 ${r.window}（第 $l0～$l1 行），用了 $us µs）…「$ctx」")
        if (r.moved) {
            followMoves++
            followLastMoveAt = now
            if (r.reason == "跳过" || r.reason == "找到位置") followJumps++
            followApply(r.to, r.reason)
        } else if (displayPage == DisplayPage.PROMPTER && now - followLastPartialAt > 500) {
            // 文字显示：状态行显示听到的字（最多半秒刷一次）
            followLastPartialAt = now
            main.removeCallbacks(followStatusPush); main.post(followStatusPush)
        }
        if (now - followUiAt > 400) { followUiAt = now; notifyUi() }
    }

    private val followStatusPush = Runnable { if (followOn) pushPage() }

    /** 念到了 offset：需要换行就滚过去（正在念的行放在倒数第几行），不用换行就只重画下划线。 */
    private fun followApply(offset0: Int, why: String) {
        val p = paginator ?: return
        // 念到行尾、下一行很短（不到 5 个字，常是段落最后一两个字）：当作念过了，再往下提一行（2026-10-26）
        val offset = FollowLimits.skipShort(offset0, p.lineCount, { p.lineIndexForOffset(it) }, { p.lineStartOf(it) }, { p.lineEndOf(it) })
        if (offset != offset0) { followAligner.offset = offset; followLog.d("对齐", "下一行太短，当作念过了：第 $offset0 → $offset 字") }
        val line = p.lineIndexForOffset((offset - 1).coerceAtLeast(0))
        val from = followFromBottom
        val top = if (from == 0) (line - (p.rows - 1) / 2).coerceIn(0, p.maxTop) else FollowView.topFor(line, p.rows, from, p.maxTop)
        if (top != topLine) followLog.d("显示", "$why：第 $line 行，滚到顶部第 $top 行（原来 $topLine）")
        setTop(top, byFollow = true)
    }

    /** 图片显示时的跟读标记：正在念的行在这一屏的第几行、念到第几个字。 */
    private fun followMark(): ReaderImage.Mark? {
        if (!followOn || !showingImage) return null
        val p = paginator ?: return null
        val off = followAligner.offset
        val line = p.lineIndexForOffset((off - 1).coerceAtLeast(0))
        val row = line - topLine
        if (row !in 0 until p.rows) return null
        return ReaderImage.Mark(row, off - p.lineStartOf(line))
    }

    /** 导出最新的跟读日志到「下载/NimoGo」，返回给人看的位置（失败时返回原因）。 */
    fun exportFollowLog(): Pair<android.net.Uri?, String> {
        followLog.flush()
        val f = followLog.latest() ?: return null to "还没有跟读日志"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "NimoGo-" + f.name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/NimoGo")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null to "存不进「下载」"
                contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                uri to "已存到「下载/NimoGo/NimoGo-${f.name}」"
            } else {
                val dir = getExternalFilesDir(null) ?: return null to "存不了"
                val out = java.io.File(dir, "NimoGo-" + f.name)
                f.copyTo(out, overwrite = true)
                null to "已存到 ${out.absolutePath}"
            }
        } catch (e: Exception) { null to "导出失败：${e.message}" }
    }

    // ---------- 自己写的讲稿（粘贴文字存成 TXT） ----------

    /** 这些书是 NimoGo 自己存的 TXT（「编辑当前讲稿」保存时直接覆盖，不另存一份）。 */
    private fun ownScripts(): Set<String> = prefs.getStringSet("ownScripts", emptySet()) ?: emptySet()
    fun isOwnScript(uri: String?) = uri != null && uri in ownScripts()

    /**
     * 把文字存成 TXT（UTF-8）并打开：Android 10 起存到「下载/NimoGo/讲稿」（文件管理里能看到，也能拷到电脑），
     * 更早的系统存在 app 自己的文件夹里。overwrite 是要覆盖的那份（NimoGo 自己存过的讲稿），没有就新建。
     * 返回给人看的结果。
     */
    fun saveScript(title: String, text: String, overwrite: String?): String {
        val name = title.trim().replace(Regex("""[\\/:*?"<>|\n\r]"""), "_").ifEmpty { "讲稿" }.take(60)
        val bytes = text.replace("\r\n", "\n").toByteArray(Charsets.UTF_8)
        return try {
            val uri: Uri = if (overwrite != null && isOwnScript(overwrite)) {
                val u = Uri.parse(overwrite)
                contentResolver.openOutputStream(u, "wt")!!.use { it.write(bytes) }
                u
            } else if (Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "$name.txt")
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/NimoGo/讲稿")
                }
                val u = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "存不进「下载」"
                contentResolver.openOutputStream(u)!!.use { it.write(bytes) }
                u
            } else {
                val dir = java.io.File(filesDir, "scripts").apply { mkdirs() }
                var f = java.io.File(dir, "$name.txt"); var k = 1
                while (f.exists()) f = java.io.File(dir, "$name (${k++}).txt")
                f.writeBytes(bytes)
                Uri.fromFile(f)
            }
            prefs.edit().putStringSet("ownScripts", ownScripts() + uri.toString()).apply()
            log("讲稿「$name」已保存（${text.length} 字）")
            openBook(uri)
            if (Build.VERSION.SDK_INT >= 29 && overwrite == null) "已保存到「下载/NimoGo/讲稿」并打开" else "已保存并打开"
        } catch (e: Exception) {
            log("讲稿保存失败：$e")
            "保存失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 眼镜收一张图平均多少毫秒（手机界面显示，方便比较图片和文字两种显示的速度）。 */
    fun imageIntervalMs(): Long? = if (::client.isInitialized) client.imageIntervalMs() else null
    fun textIntervalMs(): Long? = if (::client.isInitialized) client.textIntervalMs() else null

    /** 提词遥控（演讲模式、戒指、方向键）：往后 lines 行、pages 页（负数往前）。不在阅读时返回 false。 */
    fun remoteMove(lines: Int, pages: Int): Boolean {
        if (appMode != AppMode.READER) return false
        val rows = paginator?.rows ?: return false
        if (glassesPaused) resumeGlasses()
        moveBy(lines + pages * rows)
        return true
    }

    fun nextPage() { moveBy(paginator?.rows ?: return) }
    fun prevPage() { moveBy(-(paginator?.rows ?: return)) }

    fun nextChapter() {
        val b = book ?: return
        val next = b.chapters.getOrNull(b.chapterIndexAt(currentOffset()) + 1) ?: return
        goToOffset(next.offset)
    }

    fun prevChapter() {
        val b = book ?: return
        val idx = b.chapterIndexAt(currentOffset())
        val cur = b.chapters.getOrNull(idx) ?: return
        // 已在本章开头就去上一章，否则回到本章开头
        val target = if (currentOffset() > cur.offset) cur else b.chapters.getOrNull(idx - 1) ?: return
        goToOffset(target.offset)
    }

    /** 跳到第 n 屏（从 1 开始，超出范围就停在第一屏或最后一屏）。 */
    fun goToPage(n: Int) {
        val p = paginator ?: return
        setTop(((n - 1).coerceAtLeast(0) * p.rows).coerceAtMost(p.maxTop))
    }

    /** 第 n 屏的内容（手机上拖进度条时预览，不发到眼镜）。 */
    fun pageAt(n: Int): Page? {
        val p = paginator ?: return null
        return p.view(((n - 1).coerceAtLeast(0) * p.rows).coerceAtMost(p.maxTop))
    }

    /** 某一屏读到全书的百分之几（按这一屏最后一个字算）。 */
    fun progressOf(page: Page): Double {
        val len = book?.text?.length ?: 0
        return if (len == 0) 0.0 else page.end * 100.0 / len
    }

    /** 某个位置所在的章节名。 */
    fun chapterAt(offset: Int): String {
        val b = book ?: return ""
        return b.chapters.getOrNull(b.chapterIndexAt(offset))?.title ?: ""
    }

    fun goToOffset(offset: Int) {
        val p = paginator ?: return
        setTop(p.lineIndexForOffset(offset))
    }

    /** 向前/向后移动若干行。到结尾时停在最后一屏，并关闭自动滚动。 */
    private fun moveBy(delta: Int) {
        val p = paginator ?: return
        if (delta > 0 && topLine >= p.maxTop) { stopAutoFlip(); notifyUi(); return }
        if (delta < 0 && topLine == 0) return
        setTop((topLine + delta).coerceIn(0, p.maxTop))
    }

    private fun setTop(line: Int, byFollow: Boolean = false) {
        val p = paginator ?: return
        topLine = line.coerceIn(0, p.lineCount - 1)
        if (followOn && !byFollow) {
            // 跟读时手动翻了（戒指、镜腿、音量键、手机上的按钮）：从眼镜上这一屏的开头重新找。
            // 翻页前念的话（还在 4 秒的声音里）不能再把位置拉回去：丢掉留着的声音，翻页前的识别结果也不要
            followAligner.offset = p.lineStartOf(topLine); followAligner.locked = false
            followLastMoveAt = System.currentTimeMillis(); followFlipAt = followLastMoveAt
            followAsr?.reset()
            followLog.d("对齐", "手动翻到第 $topLine 行，从这里重新找")
        }
        pushPage()
    }

    /** 文字显示（提词器）一屏的字数、行数（不管阅读是不是设成了图片）。 */
    fun textCols() = prefs.getInt("charsPerLine$layoutSuffix", if (displayPage == DisplayPage.NOTE) 16 else 27)
    fun textRows() = prefs.getInt("linesPerPage$layoutSuffix", if (displayPage == DisplayPage.NOTE) 3 else 5)

    private fun savedOffset(): Int = bookUri?.let { prefs.getInt("pos:$it", 0) } ?: 0

    /** 把当前页推到眼镜上，同时保存进度。 */
    private fun pushPage() {
        if (alignTesting) return
        if (android.os.SystemClock.uptimeMillis() < exitLockUntil) {
            log("刚长按退出，先不把页面打开")
            return
        }
        headHidden = false
        when (appMode) {
            AppMode.DASHBOARD -> { pushDashboard(force = true); return }
            AppMode.APP -> {
                val app = activeApp ?: return
                glassesPaused = false
                // 用提词器文字显示的功能（场景助手）
                app.glassesText(textCols(), textRows())?.let { (body, status) ->
                    client.showText(glassesText(body.ifEmpty { " " }), glassesText(status))
                    notifyUi()
                    return
                }
                client.showImage(app.render(glassesFontPx), ReaderImage.W, ReaderImage.H)
                notifyUi()
                return
            }
            AppMode.READER -> {}
        }
        val page = currentPage() ?: run { notifyUi(); return }
        glassesPaused = false
        if (notifyOverReader) { notifyOverReader = false; main.removeCallbacks(endNotifyOverReader); clearNotifyWindow() }   // 翻页了：通知被这一页盖掉
        bookUri?.let { prefs.edit().putInt("pos:$it", page.start).apply() }
        val mark = followMark()
        if (followOn) followLog.d("显示", "顶部第 $topLine 行，标记 ${mark?.let { "第 ${it.row + 1} 行前 ${it.col} 字" } ?: "无"}，" +
            "文字（眼镜收一次平均 ${client.textIntervalMs() ?: "?"} ms）")
        // 跟读时一律用文字（图片传一张要半秒左右，跟不上念的速度）
        if (readerAsImage && !followOn) {
            client.showImage(ReaderImage.render(readingText(page.text), glassesFontPx, if (showProgress) progressPercent() else null, mark),
                ReaderImage.W, ReaderImage.H)
        } else if (displayPage == DisplayPage.PROMPTER) {
            // 提词器有独立的顶部状态行，章节和进度放在那里，不占正文行数；跟读时显示听到的最后几个字
            val ch = currentChapterTitle()
            // 跟读时进度按念到的位置算（原来只显示听到的字，进度一直不动，2026-10-26）
            // 进度用眼镜左上角自己的百分比（正文头里填上，见 PrompterMeta）；状态行不再重复显示（2026-10-26）
            val status = if (followOn) "跟读 · " + followHeard.takeLast(14).ifEmpty { "…" } else ch
            client.showText(readingText(page.text), readingText(status), PrompterMeta.of(progressPercent()))
        } else {
            val text = if (showProgress) page.text + "\n— %.1f%% —".format(progressPercent()) else page.text
            client.showText(readingText(text))
        }
        restartAutoFlipTimer()
        notifyUi()
    }

    // ---------- 手机通知 → 眼镜弹窗 ----------

    /**
     * 手机通知 → 眼镜：用眼镜自带的通知弹窗（一条 319 字节的文字指令，眼镜用自己的字画，零点几秒就到；
     * 画成图要传一整张 19 KB 的图，关屏时还要重开页面，慢 2～4 秒）。
     *  - 看板关屏收起时：回官方主界面、临时关掉抬头显示、开屏，等眼镜确认开屏后弹；
     *  - 上一条弹窗还亮着：什么都不动（不再开屏、不退页面），新的直接弹，从这条起再亮 litMs；
     *    第一条还在等开屏确认时来的，排队，开屏后按顺序弹（新的在最上面）；
     *  - 看板亮着：直接弹，看板暂停自动刷新 litMs（每秒的股价刷新会把弹窗冲掉）；
     *  - 其他（阅读、官方主界面）：直接弹。
     * fit = true（景点介绍）要写满一屏，画成图（showDrawnNotification）。
     */
    /** 手机通知在眼镜上停留几秒（NimoGo 自己画的通知；眼镜自带的弹窗停多久由眼镜决定）。按右镜腿立即关掉。 */
    var notifySeconds: Int
        get() = prefs.getInt("notifySec", 10)
        set(v) { prefs.edit().putInt("notifySec", v).apply(); notifyUi() }

    /** 提词（眼镜上在显示阅读）时不打扰：通知、来电、景点介绍都不弹（默认开，2026-10-22）。 */
    var quietWhileReading: Boolean
        get() = prefs.getBoolean("quietReading", true)
        set(v) { prefs.edit().putBoolean("quietReading", v).apply(); notifyUi() }
    private val readingOnGlasses get() = appMode == AppMode.READER && !glassesPaused && activeApp == null && linkState == LinkState.READY
    /** 手机在演讲模式（黑屏）里：界面告诉服务。 */
    var speechModeOn = false
    /**
     * 正在提词：眼镜上在显示阅读，而且开着演讲模式或语音跟读。只是在眼镜上看书时照常弹通知（2026-10-26：原来阅读开着就不弹）。
     */
    private val prompting get() = readingOnGlasses && (speechModeOn || followOn)
    /** 场景助手开着（和提词一样不打扰）。 */
    private val assistOnGlasses get() = activeApp === assist && !glassesPaused && linkState == LinkState.READY
    private val chatOnGlasses get() = activeApp === chat && !glassesPaused && linkState == LinkState.READY

    fun onPhoneNotification(app: String, title: String, text: String, litMs0: Long = -1, fit: Boolean = false, pkg: String? = null) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post { onPhoneNotification(app, title, text, litMs0, fit, pkg) }
            return
        }
        // 繁体先换成简体再弹。对照是一对一的，换完再进来不会再变
        val appS = notifySimplify.apply(app)
        val titleS = notifySimplify.apply(title)
        val textS = notifySimplify.apply(text)
        if (appS != app || titleS != title || textS != text) {
            onPhoneNotification(appS, titleS, textS, litMs0, fit, pkg)
            return
        }
        val bodyLen = text.ifEmpty { title }.length
        val litMs = if (litMs0 > 0) litMs0 else if (bodyLen <= 10) 5_000L else 10_000L
        if (quietWhileReading && (prompting || assistOnGlasses || chatOnGlasses)) {
            log((when {
                prompting -> "提词中"
                chatOnGlasses -> "聊天开着"
                else -> "场景助手开着"
            }) + "，不弹通知：$app" + if (title.isNotEmpty() && title != app) " · $title" else "")
            return
        }
        if (linkState != LinkState.READY) {
            // 眼镜重连期间来的通知先存着，连上后再弹（只留最近 5 条、2 分钟内的）
            if (!fit) {
                offlineQueue.addLast(OfflineNotice(app, title, text, pkg, System.currentTimeMillis()))
                while (offlineQueue.size > OFFLINE_MAX) offlineQueue.removeFirst()
                log("眼镜没连着，通知先存着（${offlineQueue.size} 条），连上后再弹")
                // 点了「断开」或交给官方 app（holdOff）就不再自动连。其余断开（连不上停下）来通知就在后台重连再推。
                if (!holdOff) relink("有通知", quiet = true)
            }
            return
        }
        if (fit) { showDrawnNotification(app, title, text, litMs, fit); return }
        // 关屏收起时（或屏幕正为通知亮着）：眼镜的"已开屏"确认几十毫秒就回来，但屏幕真正亮起要 1～2 秒，
        // 这时发眼镜自带弹窗会被丢掉（v5.7.7 日志：开屏确认后立刻弹，屏幕亮了却只有看板）。
        // 所以画成图先放到页面上，再开屏，一亮就是通知
        if (screenOffByUs || notifyLit) { showDrawnNotification(app, title, text, litMs, false); return }
        // 眼镜上正显示 NimoGo 画的图（看板、图片显示的阅读）：通知也画成图盖在上面，停留 litMs、按右镜腿关掉。
        // 眼镜自带的弹窗只显示几秒、也关不掉（2026-10-22：测试通知一闪而过，看不清）
        val onNavPage = client.enteredAppId() == NimoProtocol.APP_ID_NAV && !glassesPaused && activeApp == null
        if (onNavPage && ((appMode == AppMode.DASHBOARD && dashAsImage) || (appMode == AppMode.READER && showingImage))) {
            showDrawnNotification(app, title, text, litMs, false); return
        }
        val appId = NotifyIcons.appIdOf(pkg)
        val icon = appId ?: NotifyIcons.OTHER
        val t = NotifyIcons.title(app, title, appId != null)
        val how: String
        when {
            appMode == AppMode.DASHBOARD && !glassesPaused && activeApp == null -> {
                notifyOver = true
                main.removeCallbacks(endNotifyOver)
                client.sendNotification(t, text, icon)
                main.postDelayed(endNotifyOver, notifyDelay(litMs))
                how = "看板上 · 看板暂停刷新 ${litMs / 1000} 秒"
            }
            else -> {
                client.sendNotification(t, text, icon)
                notifyNative = true
                main.removeCallbacks(endNotifyNative)
                main.postDelayed(endNotifyNative, notifyDelay(litMs))
                how = "直接弹"
            }
        }
        log("通知：$t（$how）")
    }

    private class OfflineNotice(val app: String, val title: String, val text: String, val pkg: String?, val at: Long)
    /** 眼镜没连着时来的通知（连上后重放）。 */
    private val offlineQueue = ArrayDeque<OfflineNotice>()

    /** 连上后重放离线期间的通知：丢掉超过 2 分钟的，其余每 2 秒弹一条。 */
    private fun replayOffline() {
        val now = System.currentTimeMillis()
        val list = offlineQueue.filter { now - it.at <= OFFLINE_MAX_AGE_MS }
        offlineQueue.clear()
        if (list.isEmpty()) return
        log("眼镜已连上，重放离线期间的 ${list.size} 条通知")
        list.forEachIndexed { i, n ->
            main.postDelayed({ if (linkState == LinkState.READY) onPhoneNotification(n.app, n.title, n.text, pkg = n.pkg) }, i * 2_000L)
        }
    }

    /** 画成图显示（景点介绍：要写满一屏，眼镜自带弹窗只放得下约 85 字）。 */
    private fun showDrawnNotification(app: String, title: String, text: String, litMs: Long, fit: Boolean,
                                      custom: android.graphics.Bitmap? = null) {
        val popupText = if (fit) Sights.cut(text, Sights.POPUP_CHARS) else text
        val t = if (title.isEmpty() || title == app) app else "$app · $title"
        val overDash = !(screenOffByUs || notifyLit) && appMode == AppMode.DASHBOARD && !glassesPaused && dashAsImage && activeApp == null
        val overReader = !(screenOffByUs || notifyLit) && appMode == AppMode.READER && !glassesPaused && showingImage && activeApp == null &&
            client.enteredAppId() == NimoProtocol.APP_ID_NAV
        val img = custom ?: DashboardImage.renderNotification(app, title, if (fit) DashboardImage.fitNotificationText(text, glassesFontPx) else text,
            java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date()), glassesFontPx)
        val how: String
        if (overDash) {
            // 看板亮着：画成图盖在看板上，这期间看板不自动刷新，从显示出来算起 litMs 后恢复
            val id = ++notifySerial
            notifyOver = true
            main.removeCallbacks(endNotifyOver)
            client.whenNextContentShown {
                if (notifyOver && id == notifySerial) { main.removeCallbacks(endNotifyOver); main.postDelayed(endNotifyOver, notifyDelay(litMs)) }
            }
            main.postDelayed(endNotifyOver, notifyDelay(litMs) + 6_000)
            client.showImage(DashboardImage.toGlasses(img), DashboardImage.W, DashboardImage.H)
            lastPushedDash = ""
            how = "看板上 · 画成图"
        } else if (overReader) {
            // 图片显示的阅读：画成图盖在这一页上，litMs 后（或按右镜腿、翻页）回到这一页
            val id = ++notifySerial
            notifyOverReader = true
            main.removeCallbacks(endNotifyOverReader)
            client.whenNextContentShown {
                if (notifyOverReader && id == notifySerial) { main.removeCallbacks(endNotifyOverReader); main.postDelayed(endNotifyOverReader, notifyDelay(litMs)) }
            }
            main.postDelayed(endNotifyOverReader, notifyDelay(litMs) + 6_000)
            client.showImage(DashboardImage.toGlasses(img), DashboardImage.W, DashboardImage.H)
            how = "阅读上 · 画成图"
        } else if (!fit && custom == null && (screenOffByUs || notifyLit) && client.enteredAppId() == NimoProtocol.APP_ID_NAV && !client.reopenPending) {
            // 眼镜待机（关屏收起、页面还开着）：不再把通知画成整张图发过去（约 19 KB，每条要发两次），改用眼镜自带的弹窗。
            // 先开屏（等眼镜确认），再发弹窗，litMs 后关回去。看板那一页不用重发，屏幕亮着时就是原来的看板。
            val fromOff = screenOffByUs
            screenOffByUs = false; notifyLit = true
            val id = ++notifySerial
            main.removeCallbacks(reOffAfterNotify)
            val show = Runnable {
                if (notifyLit && id == notifySerial) {
                    client.sendNotification(t, popupText)
                    main.removeCallbacks(reOffAfterNotify); main.postDelayed(reOffAfterNotify, notifyDelay(litMs))
                }
            }
            // 眼镜确认开屏后，屏幕还要 1～2 秒才真正亮起，太早发弹窗会丢（v3.7 实测），所以确认后再等 1.5 秒
            if (fromOff) client.screenOnThen { main.postDelayed(show, 1_500) } else show.run()
            main.postDelayed(reOffAfterNotify, notifyDelay(litMs) + 6_000)     // 保险：弹窗没发出去也不会一直亮着
            how = "关屏时 · 标准弹窗"
        } else if (screenOffByUs && client.enteredAppId() == NimoProtocol.APP_ID_NAV && !client.reopenPending) {
            // 看板关屏收起、页面还开着：和抬头叫回看板走同一条路——不重开页面、不改抬头显示，
            // 直接把图发进开着的页面，发完用带确认的开屏（插到发送队列最前面）。litMs 后关回去，再把看板第一屏放回去
            screenOffByUs = false; notifyLit = true
            val id = ++notifySerial
            main.removeCallbacks(reOffAfterNotify)
            main.removeCallbacks(standbyRefresh)
            standbyKey = null
            client.whenNextContentShown {
                if (notifyLit && id == notifySerial) {
                    client.screenOnUrgent()
                    main.removeCallbacks(reOffAfterNotify); main.postDelayed(reOffAfterNotify, notifyDelay(litMs))
                    main.postDelayed({ if (notifyLit && id == notifySerial) client.screenOnUrgent() }, 1_500)   // 保险：再开一次
                }
            }
            main.postDelayed(reOffAfterNotify, notifyDelay(litMs) + 6_000)     // 保险：图没发出去也不会一直亮着
            client.showImage(DashboardImage.toGlasses(img), DashboardImage.W, DashboardImage.H)
            lastPushedDash = ""
            how = "关屏时 · 发进开着的页面再开屏"
        } else if (screenOffByUs || notifyLit) {
            // 看板关屏收起时（或者屏幕正为通知亮着）：先把页面重开一次（关屏久了页面可能已被眼镜收起），发图、画好再开屏，
            // 从亮起算 litMs 后关回去；看板本身不唤醒。亮屏期间临时关掉抬头显示（开着时低头会把屏幕压暗）
            val fromOff = screenOffByUs
            if (screenOffByUs) { screenOffByUs = false; notifyLit = true }
            // 不再临时关掉抬头显示：改这项设置时眼镜会关屏，图就看不到了
            val id = ++notifySerial
            main.removeCallbacks(reOffAfterNotify)
            client.unblankAfterNextContent()
            if (fromOff || client.enteredAppId() == null) client.reopenBeforeNextContent()
            client.whenNextContentShown {
                if (notifyLit && id == notifySerial) {
                    // 关屏画成图时，发完图再开屏本身要 1.5～2 秒，补进停留时间里免得刚亮就灭
                    main.removeCallbacks(reOffAfterNotify); main.postDelayed(reOffAfterNotify, notifyDelay(litMs + 2_000L))
                    main.postDelayed({ if (notifyLit && id == notifySerial) client.screenOff(false) }, 800)   // 保险：再发一次开屏
                }
            }
            main.postDelayed(reOffAfterNotify, notifyDelay(litMs + 2_000L) + 6_000)     // 保险：图没发出去也不会一直亮着
            client.showImage(DashboardImage.toGlasses(img), DashboardImage.W, DashboardImage.H)
            lastPushedDash = ""
            how = "关屏时 · 画成图"
        } else {
            client.sendNotification(t, popupText)
            notifyNative = true
            main.removeCallbacks(endNotifyNative)
            main.postDelayed(endNotifyNative, notifyDelay(litMs))
            how = "直接弹"
        }
        log("通知：$t（$how）")
    }

    private var notifySerial = 0

    /** 连续通知的总窗口起点（uptime）：后来到的只更新内容，不把总时长无限往后延。 */
    private var notifyWindowStart = 0L

    /** 这次通知还亮多久：最多到窗口起点 + [NOTIFY_MAX_TOTAL_MS] 为止（至少 1 秒）。 */
    private fun notifyDelay(litMs: Long): Long {
        val now = android.os.SystemClock.uptimeMillis()
        if (notifyWindowStart == 0L || now - notifyWindowStart > NOTIFY_MAX_TOTAL_MS) notifyWindowStart = now
        val deadline = minOf(now + litMs, notifyWindowStart + NOTIFY_MAX_TOTAL_MS)
        return (deadline - now).coerceAtLeast(1_000L)
    }

    private fun clearNotifyWindow() { notifyWindowStart = 0L }

    /** 通知正画在看板上（看板亮着时来的通知）：这几秒里看板不自动刷新，显示完恢复。 */
    private var notifyOver = false
    private val endNotifyOver = Runnable {
        if (!notifyOver) return@Runnable
        notifyOver = false
        clearNotifyWindow()
        log("通知显示完，回到看板")
        if (appMode == AppMode.DASHBOARD && !glassesPaused && linkState == LinkState.READY) pushDashboard(force = false, restartTimers = false)
    }

    /** 通知正画在阅读的这一页上。 */
    private var notifyOverReader = false
    private val endNotifyOverReader = Runnable {
        if (!notifyOverReader) return@Runnable
        notifyOverReader = false
        clearNotifyWindow()
        log("通知显示完，回到阅读")
        if (appMode == AppMode.READER && !glassesPaused && linkState == LinkState.READY) pushPage()
    }

    /** 眼镜自带弹窗（直接弹）：显示多久由眼镜决定，但手机这边到点重发当前页把它顶掉，不让它一直挂着。 */
    private var notifyNative = false
    private val endNotifyNative = Runnable {
        if (!notifyNative) return@Runnable
        notifyNative = false
        clearNotifyWindow()
        log("通知显示完（眼镜自带弹窗）")
        if (linkState != LinkState.READY) return@Runnable
        if (glassesPaused) {
            // 收起状态下弹的：先关屏再退掉临时页面（不然退出时主界面会闪一下）
            screenOffByUs = true; client.screenOff(true)
            client.quitCurrent()
            if (appMode == AppMode.DASHBOARD) main.postDelayed(standbyRefresh, 300)
        } else {
            // 正在显示的内容不受影响：重发一遍当前页，弹窗就盖不住了
            pushPage()
        }
    }

    /** 按右镜腿：关掉正显示着的通知（NimoGo 画的，或还没到期的眼镜自带弹窗）。关掉了返回 true。 */
    private fun dismissNotification(): Boolean {
        when {
            notifyOver -> { log("右镜腿：关掉通知"); main.removeCallbacks(endNotifyOver); endNotifyOver.run() }
            notifyOverReader -> { log("右镜腿：关掉通知"); main.removeCallbacks(endNotifyOverReader); endNotifyOverReader.run() }
            notifyNative -> { log("右镜腿：关掉通知"); main.removeCallbacks(endNotifyNative); endNotifyNative.run() }
            notifyLit -> { log("右镜腿：关掉通知"); main.removeCallbacks(reOffAfterNotify); reOffAfterNotify.run() }
            else -> return false
        }
        return true
    }

    /** 为了弹通知临时开着屏（看板仍是收起状态）。 */
    private var notifyLit = false
    private val reOffAfterNotify = Runnable {
        if (!notifyLit) return@Runnable
        notifyLit = false
        clearNotifyWindow()
        log("通知显示完")
        when {
            appMode == AppMode.DASHBOARD && glassesPaused && headHidden && linkState == LinkState.READY &&
                (dashHideMode == HIDE_SCREEN_OFF || client.enteredAppId() == NimoProtocol.APP_ID_NAV) -> {
                screenOffByUs = true; client.screenOff(true)
                main.postDelayed(standbyRefresh, 300)
            }
            linkState == LinkState.READY && glassesPaused -> {
                // 阅读已退出/被收起时画成图弹的通知：到时先关屏再退掉临时页面，
                // 不能只恢复抬头显示——那样通知图会一直亮在屏上，直到下次长按。
                screenOffByUs = true; client.screenOff(true)
                client.quitCurrent()
            }
            linkState == LinkState.READY && appMode == AppMode.READER -> pushPage()
            linkState == LinkState.READY && appMode == AppMode.DASHBOARD -> pushDashboard(force = false, restartTimers = false)
        }
        restoreHeadUp()
    }

    /** 语音菜单正用抬头低头选着：这段时间里不把抬头显示开回去，否则一低头屏幕就灭。 */
    private var menuHoldsHead = false

    /** 弹通知期间临时关掉了眼镜的抬头显示（要恢复）。记在设置里，万一中途被杀掉，下次连上也会恢复。 */
    private var headUpSuspended = false
    private fun suspendHeadUp() {
        if (headUpDisplay != true || headUpSuspended) return
        headUpSuspended = true
        prefs.edit().putBoolean("headUpRestore", true).apply()
        client.headUpDisplayTemp(false)
    }
    private fun restoreHeadUp() {
        if (menuHoldsHead) return
        if (!headUpSuspended && !prefs.getBoolean("headUpRestore", false)) return
        if (linkState != LinkState.READY) return      // 没连着：留着标记，下次连上再恢复
        headUpSuspended = false
        prefs.edit().remove("headUpRestore").apply()
        client.setGlassesSetting(NimoProtocol.SET_HEADUP_DISPLAY, true)   // 走正常设置，界面上的开关也跟着对上
        log("恢复抬头显示")
    }

    // ---------- 景点介绍 ----------

    private val sightPrefs by lazy { getSharedPreferences("sights", MODE_PRIVATE) }
    var sightsOn: Boolean
        get() = sightPrefs.getBoolean("on", false)
        set(v) {
            sightPrefs.edit().putBoolean("on", v).apply()
            if (inForeground) runCatching { startInForeground() }
            scheduleSights(if (v) 3_000L else -1L)
            if (!v) { sightQueue.clear(); main.removeCallbacks(sightNext); sightPlaying = false }
            notifyUi()
        }
    /** 每隔几分钟查一次（15 / 30）。 */
    /** 找景点用哪家地图（SightsNet.SRC_*）、介绍先查哪个百科（SightsNet.INTRO_*）、高德和 Google 的 Key。 */
    var sightsSource: Int
        get() = sightPrefs.getInt("source", SightsNet.SRC_AMAP).let { if (it == SightsNet.SRC_GOOGLE) it else SightsNet.SRC_AMAP }
        set(v) { sightPrefs.edit().putInt("source", v).apply(); notifyUi() }
    var sightsIntro: Int
        get() = sightPrefs.getInt("intro", SightsNet.INTRO_BAIKE)
        set(v) { sightPrefs.edit().putInt("intro", v).apply(); notifyUi() }
    var amapKey: String
        get() = sightPrefs.getString("amapKey", "").orEmpty()
        set(v) { sightPrefs.edit().putString("amapKey", v.trim()).apply(); notifyUi() }
    var googleMapsKey: String
        get() = sightPrefs.getString("googleKey", "").orEmpty()
        set(v) { sightPrefs.edit().putString("googleKey", v.trim()).apply(); notifyUi() }

    var sightsEveryMin: Int
        get() = sightPrefs.getInt("everyMin", 15)
        set(v) { sightPrefs.edit().putInt("everyMin", v).apply(); scheduleSights(); notifyUi() }
    /** 页面上显示的状态。 */
    var sightsStatus = ""; private set
    var sightsBusy = false; private set

    class SightNote(val time: Long, val name: String, val dist: String, val text: String, val src: String = "")

    /** 最近介绍过的（新的在前，最多 50 条）。 */
    val sightsHistory: List<SightNote> get() = runCatching {
        val a = org.json.JSONArray(sightPrefs.getString("history", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> SightNote(o.getLong("t"), o.getString("n"), o.optString("d"), o.optString("x"), o.optString("s")) } }
    }.getOrDefault(emptyList())

    private fun addSightHistory(n: SightNote) {
        val a = org.json.JSONArray()
        (listOf(n) + sightsHistory).take(50).forEach { a.put(org.json.JSONObject().put("t", it.time).put("n", it.name).put("d", it.dist).put("x", it.text).put("s", it.src)) }
        sightPrefs.edit().putString("history", a.toString()).apply()
    }

    /** 介绍过的景点（Sights.key → 时间），FORGET_DAYS 天后可以再介绍。 */
    private fun seenSights(): Map<String, Long> = runCatching {
        val o = org.json.JSONObject(sightPrefs.getString("seen", "{}"))
        val cutoff = System.currentTimeMillis() - Sights.FORGET_DAYS * 24 * 3600_000L
        o.keys().asSequence().associateWith { o.getLong(it) }.filterValues { it > cutoff }
    }.getOrDefault(emptyMap())

    private fun markSightsSeen(keys: List<String>) {
        val m = seenSights().toMutableMap()
        val now = System.currentTimeMillis()
        keys.forEach { m[it] = now }
        sightPrefs.edit().putString("seen", org.json.JSONObject(m as Map<*, *>).toString()).apply()
    }

    fun clearSightsSeen() {
        sightPrefs.edit().remove("seen").remove("history").remove("lat").remove("lon").apply()
        sightsStatus = "已清空，下次会重新介绍附近的景点"; notifyUi()
    }

    fun hasFineLocation() = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun hasLocation() = hasFineLocation() ||
        checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 权限刚给了：前台服务带上定位类型，马上查一次。 */
    fun onLocationPermission() {
        if (inForeground) runCatching { startInForeground() }
        if (sightsOn) scheduleSights(1_000L)
        notifyUi()
    }

    private val sightsTimer = Runnable { sightsCheck(manual = false); scheduleSights() }
    private fun scheduleSights(firstDelay: Long = -1L) {
        main.removeCallbacks(sightsTimer)
        if (!sightsOn) return
        main.postDelayed(sightsTimer, if (firstDelay >= 0) firstDelay else sightsEveryMin * 60_000L)
    }

    /**
     * 查一次附近的景点。自动查时：眼镜没连上就跳过；离上次查的地方不到 500 米也跳过（原地不动时不会一直推）。
     * 手动查（页面上的按钮）不管这些。
     */
    fun sightsCheck(manual: Boolean) {
        if (sightsBusy) return
        val hm = java.text.SimpleDateFormat("HH:mm", Locale.US)
        fun status(t: String) { sightsStatus = hm.format(java.util.Date()) + "  " + t; notifyUi() }
        if (!manual && linkState != LinkState.READY) { status("眼镜没连上，这次不查"); return }
        if (!hasFineLocation()) {
            status(if (hasLocation()) "只给了大致位置，景点介绍需要精确位置" else "没有定位权限")
            return
        }
        sightsBusy = true
        status("正在定位…")
        preciseLocation { loc ->
            if (loc == null) { sightsBusy = false; status("定位失败（手机定位打开了吗？）"); return@preciseLocation }
            val lat = loc.latitude; val lon = loc.longitude
            val lastLat = sightPrefs.getFloat("lat", Float.NaN).toDouble(); val lastLon = sightPrefs.getFloat("lon", Float.NaN).toDouble()
            if (!manual && !lastLat.isNaN() && Sights.distance(lat, lon, lastLat, lastLon) < Sights.MOVE_M) {
                sightsBusy = false; status("离上次查的地方不到 ${Sights.MOVE_M} 米，走动了再介绍新的"); return@preciseLocation
            }
            if (autoLocate) useLocation(loc)    // 顺便更新看板的城市、天气
            status("正在找附近 3 公里的景点…（定位精度约 ${loc.accuracy.toInt()} 米）")
            io.execute {
                val src = sightsSource; val intro = sightsIntro; val ak = amapKey; val gk = googleMapsKey
                val r = runCatching {
                    val all = SightsNet.nearby(lat, lon, src, ak, gk)
                    val picks = Sights.pick(all, seenSights().keys)
                    main.post { saveNearSights(all, lat, lon) }
                    all.size to picks.map { sg -> sg to SightsNet.describe(sg, intro) }
                }
                main.post {
                    sightsBusy = false
                    r.onFailure { status("查询失败：" + sightsError(it)); log("景点介绍：查询失败 $it") }
                    r.onSuccess { (total, list) ->
                        sightPrefs.edit().putFloat("lat", lat.toFloat()).putFloat("lon", lon.toFloat()).apply()
                        markSightsSeen(list.map { Sights.key(it.first) })
                        status((if (list.isEmpty()) "附近 3 公里有 $total 个景点，都介绍过了" else "附近 3 公里有 $total 个景点，这次介绍 ${list.size} 个"))
                        val now = System.currentTimeMillis()
                        list.forEach { (sg, d) -> sightQueue.addLast(SightNote(now, d.first, Sights.distanceText(sg.distance), d.second, d.third)) }
                        if (!sightPlaying) playNextSight()
                    }
                }
            }
        }
    }

    /** 查询失败的原因，说人话（完整的异常写进日志）。 */
    private fun sightsError(e: Throwable): String = when {
        e.message?.startsWith("还没填") == true -> e.message + "（在下面「数据来源」里填）"
        e is java.net.UnknownHostException -> "连不上网络"
        e is java.net.SocketTimeoutException -> "网络超时，稍后再试"
        e.message?.startsWith("HTTP 429") == true -> "查询服务太忙（HTTP 429），稍后再试"
        e.message?.startsWith("HTTP ") == true -> "查询服务出错（${e.message}），稍后再试"
        e is java.io.IOException -> "网络出错：" + (e.message ?: e.javaClass.simpleName).take(60)
        else -> (e.javaClass.simpleName + " " + (e.message ?: "")).trim().take(60)
    }

    // ---- 看板卡片「附近景点」 ----

    /** 最近一次查到的附近景点（3 公里内），和查的位置、时间。 */
    private var nearSights: List<Sight> = emptyList()
    private var nearLoaded = false
    private var nearAt = 0L
    private var nearLat = Double.NaN; private var nearLon = Double.NaN
    /** 现在的位置（卡片按它重新算距离）和定位时间。 */
    private var curLat = Double.NaN; private var curLon = Double.NaN
    private var curAt = 0L
    private var nearBusy = false
    var nearStatus = ""; private set

    private fun loadNearSights() {
        if (nearLoaded) return
        nearLoaded = true
        nearSights = Sights.fromJson(sightPrefs.getString("near", null))
        nearAt = sightPrefs.getLong("nearAt", 0)
        nearLat = sightPrefs.getFloat("nearLat", Float.NaN).toDouble(); nearLon = sightPrefs.getFloat("nearLon", Float.NaN).toDouble()
        curLat = nearLat; curLon = nearLon
    }

    private fun saveNearSights(all: List<Sight>, lat: Double, lon: Double) {
        loadNearSights()
        nearSights = all; nearAt = System.currentTimeMillis(); nearLat = lat; nearLon = lon
        curLat = lat; curLon = lon; curAt = nearAt
        sightPrefs.edit().putString("near", Sights.toJson(all)).putLong("nearAt", nearAt)
            .putFloat("nearLat", lat.toFloat()).putFloat("nearLon", lon.toFloat()).apply()
        if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
        notifyUi()
    }

    private fun sightsCardOn() = cards.items.any { it.enabled && it.type == CardType.SIGHTS }

    fun sightsCardRows(): List<CardRow> {
        loadNearSights()
        if (nearSights.isEmpty()) return listOf(CardRow(nearStatus.ifEmpty { if (nearAt == 0L) "正在找附近的景点…" else "附近 3 公里没有景点" }))
        return Sights.cardRows(nearSights, curLat, curLon)
    }

    /**
     * 卡片开着时（看板每分钟刷新一次时调用）：每 3 分钟定一次位，按现在的位置重新排远近；
     * 走出 500 米、或者 6 小时没查过，再联网查一次附近的景点（只查名单，不查介绍）。
     */
    private fun sightsCardRefresh(force: Boolean) {
        if (!sightsCardOn() || nearBusy) return
        loadNearSights()
        if (!force && System.currentTimeMillis() - curAt < 3 * 60_000L) return
        if (!hasFineLocation()) { nearStatus = if (hasLocation()) "要给 NimoGo 精确位置权限" else "没有定位权限"; return }
        nearBusy = true
        preciseLocation { loc ->
            if (loc == null) { nearBusy = false; nearStatus = "定位失败（手机定位打开了吗？）"; return@preciseLocation }
            val lat = loc.latitude; val lon = loc.longitude
            curLat = lat; curLon = lon; curAt = System.currentTimeMillis()
            val stale = nearLat.isNaN() || Sights.distance(lat, lon, nearLat, nearLon) >= Sights.MOVE_M ||
                System.currentTimeMillis() - nearAt > 6 * 3600_000L
            if (!stale) {
                nearBusy = false
                if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
                return@preciseLocation
            }
            val src = sightsSource; val ak = amapKey; val gk = googleMapsKey
            io.execute {
                val r = runCatching { SightsNet.nearby(lat, lon, src, ak, gk) }
                main.post {
                    nearBusy = false
                    r.onSuccess { nearStatus = ""; saveNearSights(it, lat, lon) }
                        .onFailure { nearStatus = "查询失败：" + sightsError(it); log("附近景点卡片：$nearStatus"); notifyUi() }
                }
            }
        }
    }

    private val sightQueue = ArrayDeque<SightNote>()
    private var sightPlaying = false
    private val sightNext = Runnable { playNextSight() }

    /** 一个接一个地弹：每个亮 15 秒，下一个接着换上。 */
    private fun playNextSight() {
        val n = sightQueue.removeFirstOrNull() ?: run { sightPlaying = false; return }
        sightPlaying = true
        addSightHistory(n)
        // 来源写在第一行（维基百科的内容要注明出处）
        if (linkState == LinkState.READY) onPhoneNotification("景点" + if (n.src.isNotEmpty()) " · ${n.src}" else "", "${n.name} · ${n.dist}", n.text,
            litMs0 = Sights.GAP_MS, fit = true)
        else log("景点：${n.name}（眼镜没连上，只记在手机上）")
        notifyUi()
        main.postDelayed(sightNext, Sights.GAP_MS)
    }

    /** 精确定位：2 分钟内的高精度定位直接用，否则用融合定位（高精度）/ GPS 现定位，最多等 35 秒。 */
    @SuppressLint("MissingPermission")
    private fun preciseLocation(cb: (android.location.Location?) -> Unit) {
        val lm = getSystemService(android.location.LocationManager::class.java) ?: return cb(null)
        val enabled = lm.getProviders(true)
        val known = enabled.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        val now = System.currentTimeMillis()
        known.filter { now - it.time < 120_000 && it.hasAccuracy() && it.accuracy <= 100f }.minByOrNull { it.accuracy }?.let { return cb(it) }
        val fallback = known.filter { now - it.time < 30 * 60_000L }.minByOrNull { if (it.hasAccuracy()) it.accuracy else 9999f }
        var done = false
        val finish = { l: android.location.Location? -> if (!done) { done = true; cb(l ?: fallback) } }
        val gps = android.location.LocationManager.GPS_PROVIDER; val net = android.location.LocationManager.NETWORK_PROVIDER
        try {
            if (Build.VERSION.SDK_INT >= 31 && "fused" in enabled) {
                val req = android.location.LocationRequest.Builder(0L)
                    .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY).setDurationMillis(30_000L).build()
                lm.getCurrentLocation("fused", req, null, mainExecutor) { finish(it) }
            } else {
                val p = if (gps in enabled) gps else if (net in enabled) net else null
                if (p == null) { finish(null); return }
                if (Build.VERSION.SDK_INT >= 30) lm.getCurrentLocation(p, null, mainExecutor) { finish(it) }
                else {
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(p, object : android.location.LocationListener {
                        override fun onLocationChanged(l: android.location.Location) { finish(l) }
                        @Deprecated("旧接口") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                        override fun onProviderEnabled(p: String) {}
                        override fun onProviderDisabled(p: String) {}
                    }, Looper.getMainLooper())
                }
            }
        } catch (e: Exception) { log("定位出错：${e.message}"); finish(null); return }
        main.postDelayed({ finish(null) }, 35_000)
    }

    // ---------- 自动翻页 ----------

    private val autoFlipRunnable = Runnable {
        if (!autoFlip) return@Runnable
        val rows = paginator?.rows ?: return@Runnable
        moveBy(if (scrollLines in 1 until rows) scrollLines else rows)
    }

    fun toggleAutoFlip() {
        autoFlip = !autoFlip
        val step = if (scrollLines in 1 until (paginator?.rows ?: 0)) " $scrollLines 行" else "一整页"
        log(if (autoFlip) "自动滚动：开（每 $autoFlipSeconds 秒前进$step）" else "自动滚动：关")
        restartAutoFlipTimer()
        updateNotification()
        notifyUi()
    }

    private fun stopAutoFlip() {
        autoFlip = false
        main.removeCallbacks(autoFlipRunnable)
    }

    private fun restartAutoFlipTimer() {
        main.removeCallbacks(autoFlipRunnable)
        if (autoFlip) main.postDelayed(autoFlipRunnable, autoFlipSeconds * 1000L)
    }

    // ---------- 校准 ----------

    /** 一长串全角数字，看眼镜在第几个字处自动换行，就能知道每行放得下几个字。 */
    fun sendWidthTest() {
        val digits = "１２３４５６７８９０"
        client.showText(digits.repeat(5), "宽度测试")
        log("已发送宽度测试：数一下第一行有几个字，填到每行字数（建议再减 1）")
    }

    /** 逐行编号，看眼镜上最多能看到第几行。 */
    fun sendHeightTest() {
        client.showText((1..12).joinToString("\n") { "第${it}行" }, "行数测试")
        log("已发送行数测试：看最多显示到第几行，填到每页行数")
    }

    fun sendCurrentPageAgain() = pushPage()

    // ---------- 眼镜回调 ----------

    /** 手动点"连接"后第一次连上：默认显示看板（断线重连不改变当前画面）。 */
    private var showDashboardOnReady = false

    override fun onLinkState(state: LinkState) {
        linkState = state
        if (state == LinkState.DISCONNECTED) { memEngine.onGlassesLost(); headUpSuspended = false; notifyLit = false; notifyNative = false; main.removeCallbacks(endNotifyNative); clearNotifyWindow(); autoBrightFilter.reset() }
        if (state == LinkState.READY && memEnabled && !memEngine.running) main.postDelayed({ memStartIfEnabled() }, 3_000)
        if (state == LinkState.READY) {
            restoreDisplayOff?.let { off ->
                restoreDisplayOff = null
                client.screenOff(off)
                log(if (off) "息屏还回：开" else "息屏还回：关")
            }
            // 原生看板右侧的天气：连上后 2.5 秒再推（眼镜还在初始化时推会被丢掉）；之后每 10 分钟看一次是否到期
            main.postDelayed({ if (linkState == LinkState.READY) startNativeWeather() }, 2_500)
            main.removeCallbacks(nativeWeatherTick)
            main.postDelayed(nativeWeatherTick, 10 * 60_000L)
            val quiet = quietLink
            quietLink = false
            if (quiet) {
                // 只为推通知连上：不把上次的看板 / 阅读打开
                log("为通知连上，不打开原来的画面")
                main.postDelayed({ if (linkState == LinkState.READY) replayOffline() }, 2_000)
                updateNotification(); notifyUi(); return
            }
            // 刚连上时眼镜还在初始化，立刻打开页面容易被忽略：
            // 等 1.2 秒再推送，4 秒后再强制补推一次，保证画面一定出来，不用手动刷新
            val toDash = showDashboardOnReady
            showDashboardOnReady = false
            main.postDelayed({
                if (linkState != LinkState.READY) return@postDelayed
                restoreRightCardOnce()
                if (dashAtHome && (appMode == AppMode.DASHBOARD || toDash)) { if (!glassesPaused) pauseGlasses(); return@postDelayed }
                if (toDash && appMode != AppMode.DASHBOARD) switchAppMode(AppMode.DASHBOARD) else { lastPushedDash = ""; pushPage() }
            }, 1200)
            main.postDelayed({ if (linkState == LinkState.READY && !notifyLit) restoreHeadUp() }, 2500)
            main.postDelayed({ if (linkState == LinkState.READY) { replayOffline(); agentShowPending() } }, 4500)
            if (alignTesting) showAlignFrame()
            main.postDelayed(standbyRefresh, 5000)
            main.postDelayed({
                if (linkState != LinkState.READY || glassesPaused) return@postDelayed
                lastPushedDash = ""
                if (appMode == AppMode.DASHBOARD) pushDashboard(force = true, restartTimers = false) else pushPage()
            }, 4000)
        }
        updateNotification()
        notifyUi()
    }

    /**
     * 两条镜腿重新连上（NimoClient 已经安排好下一份内容先重开页面）：把两边的状态对齐。
     *  - 萤读关着屏：再发一次关屏（刚连上的那一边可能是亮的），待机的第一屏作废，下次抬头走完整的"重开页面 + 发图 + 开屏"；
     *  - 画面显示着：马上补发当前画面（重开页面，两边都拿到）。
     */
    override fun onTwsReconnected() {
        log("两条镜腿重新连上：同步画面到两边")
        if (screenOffByUs) {
            client.screenOff(true)
            if (screenOffByUs) { standbyKey = null; lastPushedDash = "" }
            return
        }
        if (glassesPaused) return
        lastPushedDash = ""
        if (appMode == AppMode.DASHBOARD) pushDashboard(force = true, restartTimers = false) else pushPage()
    }

    /** 上一次因为「页面被眼镜退掉」而重开看板的时间（只重开一次，免得来回打架）。 */
    private var pageLostRetryAt = 0L

    /**
     * 手机上是「显示看板」，眼镜却报页面退出了（2026-10-22 日志：长按叫出看板后没收到打开确认，4 秒后眼镜报「页面 1 已退出」，
     * 眼镜停在主界面，手机上还显示着看板）。先在亮着的主界面上再开一次；15 秒内又被退掉，就把手机上也改成「已收起」，两边一致。
     */
    override fun onPageLost(appId: Int) {
        if (appMode != AppMode.DASHBOARD || glassesPaused || activeApp != null || dashAtHome || linkState != LinkState.READY) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - pageLostRetryAt > 15_000) {
            pageLostRetryAt = now
            log("看板页面被眼镜退掉了，眼镜上没在显示：再打开一次")
            if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
            main.postDelayed({
                if (appMode != AppMode.DASHBOARD || glassesPaused || client.enteredAppId() != null || linkState != LinkState.READY) return@postDelayed
                client.retryNextEnter()
                lastPushedDash = ""
                pushDashboard(force = true)
            }, 500)
            return
        }
        cancelDashTimers()
        glassesPaused = true; headHidden = true
        log("看板页面又被眼镜退掉了：手机上也改成已收起（长按右镜腿或在手机上点「显示看板」再试）")
        updateNotification(); notifyUi()
    }

    /**
     * 眼镜正停在系统看板（官方主界面）：没有全屏功能，页面也已经关掉。
     * 导航页还开着（锻炼、番茄钟的画面）时不是系统看板，左键不能拿去叫菜单。
     */
    private fun onOfficialHome() = glassesPaused && activeApp == null && client.enteredAppId() == null

    /**
     * 主界面上左单击：马上打开语音菜单。
     * 同一次点按会先报「主界面被点亮」再报左单击，紧挨着的第二下不再开一次。
     */
    private var homeTapAt = 0L

    private fun noteHomeTap() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - homeTapAt < 160) {
            log("主界面：同一次点按，不重复开菜单")
            return
        }
        homeTapAt = now
        callVoiceMenu("主界面上左单击")
    }

    override fun onInput(input: GlassesInput) {
        // 排查"抬头不显示看板"：收起状态下抬头时，把当时的状态记下来
        if (input == GlassesInput.HEAD_UP && glassesPaused)
            log("抬头时：" + (activeApp?.let { "全屏功能「${it.title}」开着，" } ?: "") + "模式 ${appMode.name}，" +
                (if (headHidden) "看板是自动收起的" else "看板是手动收起的") + "，" + (if (screenOffByUs) "NimoGo 关了屏" else "屏幕不是 NimoGo 关的") +
                "，收起方式 ${if (dashHideMode == HIDE_HOME) "回主界面" else "关屏"}，抬头显示看板 ${if (dashHeadWake) "开" else "关"}，" +
                "使用看板 ${if (dashEnabled) "开" else "关"}，眼镜页面 ${client.enteredAppId() ?: "主界面"}")
        if (input == GlassesInput.EXITED) {
            main.postDelayed({ pushNativeWeatherIfHome() }, 1_500)   // 眼镜退回官方主界面：补上天气图
            val now = android.os.SystemClock.uptimeMillis()
            if (activeApp === voiceMenu || now < menuReturnUntil) {
                if (activeApp === voiceMenu || client.enteredAppId() == null) closeMenuToDash()
                else log("刚回到看板，忽略紧跟着的退出")
                return
            }
            // 眼镜退出了页面（长按右镜腿）：停止自动滚动、语音跟读，暂停显示
            stopAutoFlip()
            if (followOn) stopFollow("眼镜上长按退出了", push = false)
            if (appMode == AppMode.DASHBOARD) cancelDashTimers()
            val ending = activeApp
            // 学习卡长按退出也直接收回（和手机上点「收回」一样），不留着等「恢复眼镜显示」
            val endTalk = ending === assist || ending === chat || ending === study
            if (endTalk) {
                ending?.onClose()
                activeApp = null
                log(when {
                    ending === assist -> "场景助手：右镜腿长按退出，这一场结束"
                    ending === chat -> "聊天：右镜腿长按退出"
                    else -> "学习卡：右镜腿长按退出，已收回"
                })
            }
            glassesPaused = true
            main.removeCallbacks(restoreCheck)
            quitHomeAt = android.os.SystemClock.uptimeMillis(); quitEchoSeen = false
            exitLockUntil = quitHomeAt + 2_000
            val reading = !endTalk && baseMode == AppMode.READER && activeApp == null && !readFromMenu
            readFromMenu = false
            if (reading) {
                screenOffByUs = true
                headHidden = false
                client.stayOffAfterExit()
                log("阅读已退出：关屏。开屏后停在主界面，要接着读在手机上点「恢复显示」")
            } else {
                if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
                else if (displayOff != true) main.postDelayed({
                    if (linkState == LinkState.READY && glassesPaused && displayOff != true && !screenOffByUs) client.screenOff(false)
                }, 700)
                headHidden = appMode == AppMode.DASHBOARD
                log(if (ending === assist) "场景助手已结束，回到主界面，屏幕保持亮着"
                    else if (ending === chat) "聊天已结束，回到主界面，屏幕保持亮着"
                    else if (headHidden) "眼镜上已退出，回到主界面，屏幕保持亮着。" + (if (headWakeOn) "抬头、" else "") + "点一下镜腿或在手机上点「显示看板」再看"
                    else "眼镜上已退出${activeApp?.title ?: "显示"}，回到主界面，屏幕保持亮着。要再看在手机上点「恢复显示」")
            }
            updateNotification()
            notifyUi()
            return
        }
        // 全屏功能开着（锻炼、番茄钟、导航……）：按键只跟这个功能，绝不拿去叫语音菜单。
        // 刚用主界面单击打开菜单时，紧跟着的那下左单击是同一次点按，不要当成选下一项。
        if (activeApp === voiceMenu && input == GlassesInput.CLICK_LEFT &&
            android.os.SystemClock.uptimeMillis() - homeTapAt < 160) {
            log("主界面：同一次点按，不在菜单里往下选")
            return
        }
        activeApp?.let { app ->
            if (app === voiceMenu && input == GlassesInput.LONG_PRESS) { closeMenuToDash(); return }
            if (input == GlassesInput.CLICK_RIGHT && dismissNotification()) return
            app.onInput(input)
            return
        }
        // 系统看板（官方主界面）：左单击打开语音菜单。抬头显示开着也一样，不再拿这下去盖上 NimoGo 的看板。双击、长按没有操作。
        if (onOfficialHome() && input == GlassesInput.DOUBLE_LEFT) {
            log("主界面上左双击：没有这个操作")
            return
        }
        if (onOfficialHome() && input == GlassesInput.CLICK_LEFT) {
            noteHomeTap()
            return
        }
        // 看书、看板上眼镜会单独报左双击（单击仍翻页 / 上一页）：双击打开场景助手
        if (input == GlassesInput.DOUBLE_LEFT && activeApp == null && !dashLegacyLeft && callAssist("左双击")) return
        // 通知正显示着：右单击立即关掉（不翻页、不收起看板）
        if (input == GlassesInput.CLICK_RIGHT && dismissNotification()) return
        if (appMode == AppMode.DASHBOARD) when (input) {
            GlassesInput.HOME_WAKE -> {
                headIsDown = false
                pushNativeWeatherIfHome()
                if (dashAtHome) { client.lightHome(); return }
                // 抬头显示关着：点一下主界面就是单击（眼镜常常不另报左单击）。用来开菜单。
                if (!dashHeadWake) {
                    if (onOfficialHome()) noteHomeTap()
                    else log("抬头显示关着：主界面亮起，不在系统看板上")
                    return
                }
                // 抬头显示开着：主界面刚亮就换成 NimoGo 的看板，不在原生看板上停留。
                if (notifyLit) { log("弹通知时主界面亮了，不叫回看板"); return }
                if (homeEcho()) { log("刚退回主界面，主界面亮起不算抬头，不叫回看板"); return }
                wakeFromHome("抬头：主界面亮起，显示看板")
                return
            }
            GlassesInput.HEAD_UP -> {
                headIsDown = false
                main.removeCallbacks(headDownHide)
                if (!dashHeadWake) return
                if (glassesPaused && showingPopup) { log("抬头：正在显示通知，等它显示完"); return }
                if (glassesPaused && !headHidden) { log("抬头：看板是在手机上收起的，不自动显示（点「显示看板」）"); return }
                if (!glassesPaused) { cancelDashTimers(); armDashTimers(); scheduleDashLive(); return }
                if (homeEcho()) { log("刚退回主界面，这次抬头不叫回看板"); return }
                if (dashAtHome) return
                // 走和「主界面被点亮」同一条路：打开页面的指令会连发几次，眼镜刚亮起时头一次常被丢掉
                wakeFromHome("抬头：显示看板")
                return
            }
            GlassesInput.HEAD_DOWN -> {
                headIsDown = true
                // 抬头显示开着：低头不收起、不关屏。看板只到时间自己隐去。
                if (dashHeadWake) log("抬头显示开着：低头不做反应")
                return
            }
            else -> if (glassesPaused) {
                if (onOfficialHome()) return
                // 看板收起着（页面留着、屏幕暗着，或者页面号还没清掉）：左单击开语音菜单，不拿去把看板亮回来。
                if (dashHeadWake && input == GlassesInput.CLICK_LEFT) { callVoiceMenu("看板收起时左单击"); return }
                // 页面还开着、只是关了屏：点镜腿把看板亮回来。官方主界面上不走这里，左单击已经用来开菜单。
                val click = input == GlassesInput.CLICK_LEFT || input == GlassesInput.CLICK_RIGHT ||
                    input == GlassesInput.DOUBLE_LEFT || input == GlassesInput.DOUBLE_RIGHT
                if (click) {
                    // 关屏收起（页面还开着）：点镜腿直接开屏显示看板（眼镜「抬头显示」关着时就靠右镜腿叫出来）
                    if (screenOffByUs && client.enteredAppId() == NimoProtocol.APP_ID_NAV && !dashAtHome && !showingPopup) {
                        log("点了镜腿：显示看板"); wakeDashboard()
                    } else wakeFromHome("主界面上点了镜腿：显示看板")
                }
                return
            }
        }
        if (appMode == AppMode.DASHBOARD) {
            when (input) {
                // 抬头显示开着：左单击打开语音菜单。右镜腿在这块看板上常常没反应，不靠它开菜单。
                // 右单击仍翻到下一屏；抬头显示关着时右单击收起（关屏），左单击翻屏。
                GlassesInput.CLICK_RIGHT -> if (!dashHeadWake) hideDashboard("右镜腿：收起看板") else dashFlip(1)
                GlassesInput.DOUBLE_RIGHT -> if (!dashHeadWake) callVoiceMenu("看板上右双击") else dashFlip(1)
                GlassesInput.CLICK_LEFT -> if (dashHeadWake) callVoiceMenu("看板上左单击") else dashFlip(1)
                // 看板模式关着时左双击已经在上面打开场景助手；看板模式开着时这里按以前的：上一屏
                GlassesInput.DOUBLE_LEFT -> dashFlip(-1)
                GlassesInput.LONG_PRESS -> { log("手动刷新"); refreshDashboard(forceWeather = true) }
                else -> {}
            }
            return
        }
        // 阅读已经收起（眼镜上长按退出了、关掉功能后回了主界面）：镜腿操作不再把阅读叫出来，眼镜留在主界面；
        // 要接着读在手机上点「恢复显示」（2026-10-23：长按退出后再按右镜腿，又跳出了阅读）
        if (glassesPaused) {
            if (input != GlassesInput.HEAD_UP && input != GlassesInput.HEAD_DOWN && input != GlassesInput.HOME_WAKE && input != GlassesInput.EXITED)
                log("阅读已收起：镜腿操作不恢复阅读（在手机上点「恢复显示」）")
            return
        }
        when (input) {
            GlassesInput.CLICK_RIGHT -> nextPage()
            GlassesInput.CLICK_LEFT -> prevPage()
            GlassesInput.DOUBLE_RIGHT -> nextChapter()
            GlassesInput.DOUBLE_LEFT -> prevChapter()
            GlassesInput.LONG_PRESS -> toggleAutoFlip()
            GlassesInput.HEAD_UP, GlassesInput.HEAD_DOWN, GlassesInput.EXITED, GlassesInput.HOME_WAKE -> {}
        }
    }

    // ---------- 眼镜开关设置 ----------

    /** 眼镜当前状态（null = 还没读到）。 */
    var headUpDisplay: Boolean? = null; private set
    var displayOff: Boolean? = null; private set
    var autoBrightness: Boolean? = null; private set

    override fun onGlassesSetting(key: Int, on: Boolean) {
        when (key) {
            NimoProtocol.SET_HEADUP_DISPLAY -> if (!headUpSuspended) headUpDisplay = on
            NimoProtocol.SET_DISPLAY_OFF -> displayOff = on
            NimoProtocol.SET_AUTO_BRIGHTNESS -> { autoBrightness = on; autoBrightFilter.reset(); if (!on) { main.removeCallbacks(brightnessStep); brightnessAnim = null } }
        }
        notifyUi()
    }

    fun toggleHeadUp() {
        val turnOn = headUpDisplay != true
        if (!turnOn) { headUpSuspended = false; prefs.edit().remove("headUpRestore").apply() }
        client.setGlassesSetting(NimoProtocol.SET_HEADUP_DISPLAY, turnOn)
        log(if (turnOn) "抬头显示：开" else "抬头显示：关")
    }
    fun toggleDisplayOff() {
        client.setGlassesSetting(NimoProtocol.SET_DISPLAY_OFF, displayOff != true)
        log(if (displayOff != true) "息屏模式：开" else "息屏模式：关")
    }
    fun toggleAutoBrightness() { client.setGlassesSetting(NimoProtocol.SET_AUTO_BRIGHTNESS, autoBrightness != true) }

    /** 画面上下、远近，0..10。null = 还没从眼镜读到。眼镜自己记住，这里只是当前值。 */
    var imageHeight: Int? = null; private set
    var imageDistance: Int? = null; private set
    private var alignTesting = false
    private var alignWasOff = false
    private var heightSend: Int? = null
    private var distanceSend: Int? = null
    private val sendHeight = Runnable { heightSend?.let { client.setDisplayLevel(NimoProtocol.SET_HEIGHT_LEVEL, it); log("画面上下：$it") } }
    private val sendDistance = Runnable { distanceSend?.let { client.setDisplayLevel(NimoProtocol.SET_DISTANCE, it); log("画面远近：$it") } }

    override fun onDisplayLevel(key: Int, level: Int) {
        when (key) {
            NimoProtocol.SET_HEIGHT_LEVEL -> imageHeight = level
            NimoProtocol.SET_DISTANCE -> imageDistance = level
        }
        notifyUi()
    }

    fun setImageHeight(level: Int) {
        val v = level.coerceIn(0, NimoProtocol.DISPLAY_LEVEL_MAX)
        imageHeight = v
        heightSend = v
        main.removeCallbacks(sendHeight)
        main.postDelayed(sendHeight, 40)
    }

    fun setImageDistance(level: Int) {
        val v = level.coerceIn(0, NimoProtocol.DISPLAY_LEVEL_MAX)
        imageDistance = v
        distanceSend = v
        main.removeCallbacks(sendDistance)
        main.postDelayed(sendDistance, 40)
    }

    /** 打开设置页：眼镜上画一圈框，拖动时马上能看出上下和远近。 */
    fun beginAlignTest() {
        alignTesting = true
        alignWasOff = screenOffByUs
        if (screenOffByUs) { screenOffByUs = false; client.screenOff(false) }
        client.readDisplayAlign()
        if (linkState == LinkState.READY) showAlignFrame() else log("画面位置：连上眼镜后才能看")
        notifyUi()
    }

    /** 离开设置页：去掉测试框，回到刚才的画面。 */
    fun endAlignTest() {
        if (!alignTesting) return
        alignTesting = false
        main.removeCallbacks(sendHeight); main.removeCallbacks(sendDistance)
        sendHeight.run(); sendDistance.run()
        if (alignWasOff) { alignWasOff = false; screenOffByUs = true; client.screenOff(true); return }
        if (glassesPaused) client.quitCurrent() else pushPage()
    }

    private fun showAlignFrame() {
        client.showImage(DashboardImage.alignTest(), DashboardImage.W, DashboardImage.H)
        log("画面位置：眼镜上显示测试框")
    }

    override fun onBattery(level: Int, charging: Boolean) {
        battery = level
        notifyUi()
    }

    override fun onFirmware(version: String) {
        firmware = version
        log("眼镜固件 $version")
    }

    override fun onLog(msg: String) = log(msg)

    /** 全天记忆、实时字幕各自要不要眼镜麦克风：有一个要就开着，都不要了才关。 */
    private var memWantsMic = false
    private var captionsWantMic = false
    private fun glassesMic(on: Boolean) {
        if (on) client.micStart()
        else if (!memWantsMic && !captionsWantMic && !followWantsMic && !assistWantsMic && !chatWantsMic && !agentWantsMic && !menuWantsMic && !navWantsMic && !recWantsMic) client.micStop()
    }

    override fun onMicFrames(frames: List<NimoMic.Frame>) {
        if (recWantsMic) tape.onGlasses(frames)
        if (followOn) followFrames(frames)
        if (memEngine.running) { memEngine.onGlassesFrames(frames); memUi() }
        if (captions.running) captions.onFrames(frames)
        if (assist.running) assist.onFrames(frames)
        if (chat.running) chat.onFrames(frames)
        if (agent.running) agent.onFrames(frames)
        if (voiceMenu.running) voiceMenu.onFrames(frames)
        if (navCreated && nav.hearing) nav.onFrames(frames)
    }

    val micAvailable get() = ::client.isInitialized && client.micAvailable

    // ---------- 全天记忆 ----------

    private val memPrefs by lazy { getSharedPreferences("memory", MODE_PRIVATE) }
    val memStore by lazy { MemoryStore(java.io.File(filesDir, "memory")) }
    private val memIo = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** 全天记忆开着（连上眼镜后自动开始）。 */
    var memEnabled: Boolean
        get() = memPrefs.getBoolean("enabled", false)
        private set(v) = memPrefs.edit().putBoolean("enabled", v).apply()
    var memMode: ListenMode
        get() = runCatching { ListenMode.valueOf(memPrefs.getString("mode", "DUTY")!!) }.getOrDefault(ListenMode.DUTY)
        set(v) { memPrefs.edit().putString("mode", v.name).apply(); if (memEngine.running) { memEngine.stop(); memStartIfEnabled() }; notifyUi() }
    var memDutySec: Int
        get() = memPrefs.getInt("dutySec", 10)
        set(v) { memPrefs.edit().putInt("dutySec", v).apply(); memEngine.dutyIntervalMs = v * 1000L; notifyUi() }

    /** 前后两句隔多少秒以内算同一段对话（显示时合在一起）；0 = 不合并，默认 60 秒。 */
    var memMergeSec: Int
        get() = memPrefs.getInt("mergeSec", 60)
        set(v) { memPrefs.edit().putInt("mergeSec", v).apply(); notifyUi() }

    /** 转文字前先降噪（维纳滤波）。 */
    var memDenoise: Boolean
        get() = memPrefs.getString("denoiseMode", null)?.let { it != "off" } ?: memPrefs.getBoolean("denoise", true)
        set(v) { memPrefs.edit().putString("denoiseMode", if (v) "wiener" else "off").apply(); notifyUi() }

    /**
     * 清理录音（后台）：录音只是等着转文字的临时文件，转好就删；万一转好了没删掉的，这里补删；
     * 一直没转成的（比如没填转文字的 Key）超过 [PENDING_KEEP_MS] 也删掉。
     */
    fun memPurge() {
        memIo.execute {
            val n = memStore.purgeAudio(System.currentTimeMillis(), PENDING_KEEP_MS)
            if (n > 0) main.post { log("全天记忆：删掉 $n 段录音"); countPending() }
        }
    }

    /** 每天几点自动总结（分钟数，默认 22:00）。 */
    var memSummaryMinute: Int
        get() = memPrefs.getInt("sumMinute", 22 * 60)
        set(v) { memPrefs.edit().putInt("sumMinute", v).apply(); scheduleSummary(); notifyUi() }

    fun memGet(k: String, def: String = ""): String = memPrefs.getString(k, def) ?: def
    fun memSet(k: String, v: String) { memPrefs.edit().putString(k, v.trim()).apply(); if (k.startsWith("asr")) memKickTranscribe(); notifyUi() }

    val asrPreset get() = SpeechToText.PRESETS.firstOrNull { it.id == memGet("asrPreset", "siliconflow") } ?: SpeechToText.PRESETS[0]
    val sumPreset get() = DaySummarizer.PRESETS.firstOrNull { it.id == memGet("sumPreset", "claude") } ?: DaySummarizer.PRESETS[0]

    /**
     * 换服务（kind = "asr" 转文字 / "sum" 总结）：每个服务的 API Key 分开存，换过去时自动换成那个服务上次填的，
     * 不会把一家的 Key 发给另一家；接口地址、模型回到新服务的默认值。
     */
    fun memSwitchPreset(kind: String, oldId: String, newId: String) {
        if (oldId == newId) return
        val e = memPrefs.edit()
        e.putString("${kind}Key@$oldId", memGet("${kind}Key"))
        e.putString("${kind}Key", memGet("${kind}Key@$newId"))
        e.putString("${kind}Preset", newId).putString("${kind}Base", "").putString("${kind}Model", "")
        e.apply()
        if (kind == "asr") memKickTranscribe()
        notifyUi()
    }
    fun asrBase() = memGet("asrBase").ifEmpty { asrPreset.base }
    /** 转文字用的是手机离线（不要 Key）。 */
    val asrLocal get() = LocalAsr.isLocal(asrBase())
    /** 转文字服务设置好了（离线的不要 Key）。 */
    fun asrReady() = asrLocal || memGet("asrKey").isNotEmpty()
    fun asrModel() = memGet("asrModel").ifEmpty { asrPreset.model }
    fun sumBase() = memGet("sumBase").ifEmpty { sumPreset.base }
    fun sumModel() = memGet("sumModel").ifEmpty { sumPreset.model }

    /** 界面状态：转文字中、总结中、最近的错误。 */
    var memTranscribing = false; private set
    var memSummarizing = false; private set
    var memLastError = ""; private set
    /** 等着转文字的段数（后台数好再更新，界面不用每次读文件）。 */
    @Volatile var memPending = 0; private set
    private fun countPending() { memIo.execute { memPending = memStore.pending().size; main.post { notifyUi() } } }
    private var memUiAt = 0L
    private fun memUi() { val now = System.currentTimeMillis(); if (now - memUiAt > 500) { memUiAt = now; notifyUi() } }

    val memEngine by lazy { MemoryEngine(object : MemoryEngine.Host {
        override fun post(delayMs: Long, r: Runnable) { main.postDelayed(r, delayMs) }
        override fun cancel(r: Runnable) { main.removeCallbacks(r) }
        override fun uptime() = android.os.SystemClock.uptimeMillis()
        override fun wallTime() = System.currentTimeMillis()
        override fun glassesReady() = linkState == LinkState.READY && client.micAvailable
        override fun setGlassesMic(on: Boolean) { memWantsMic = on; glassesMic(on) }
        override fun log(msg: String) = this@ReaderService.log(msg)
        override fun segmentSaved(seg: MemorySegment) { memPending++; memUi(); memKickTranscribe() }
        override fun segmentDir(dayStart: Long) = memStore.dirOf(memStore.dayOf(dayStart))
    }).also { it.dutyIntervalMs = memDutySec * 1000L } }

    fun phoneBattery(): Int = runCatching {
        (getSystemService(BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    /** 打开 / 关闭全天记忆。 */
    fun memSetEnabled(on: Boolean) {
        memEnabled = on
        if (on) memStartIfEnabled() else memEngine.stop()
        notifyUi()
    }

    fun memStartIfEnabled() {
        if (!memEnabled || memEngine.running) return
        memEngine.dutyIntervalMs = memDutySec * 1000L
        memEngine.start(memMode, battery, phoneBattery())
        scheduleSummary()
        memKickTranscribe()
        notifyUi()
    }

    // ---- 转文字（后台一段一段来，失败了过一会儿再试） ----
    private val memRetry = Runnable { memKickTranscribe() }

    fun memKickTranscribe() {
        if (memTranscribing) return
        val key = memGet("asrKey")
        if (key.isEmpty() && !asrLocal) { countPending(); return }
        memTranscribing = true
        val base = asrBase(); val model = asrModel(); val lang = memGet("asrLang", "zh")
        val denoise = memDenoise
        memIo.execute {
            var err: String? = null
            try {
                for (f in memStore.pending()) {
                    val (start, dur) = memStore.segmentInfo(f)
                    memStore.addEntry(f.parentFile!!.name, memTranscribeSegment(f, start, dur, base, key, model, lang, denoise))
                    f.delete()   // 转好文字就删录音，手机上只留文字
                    memPending = maxOf(0, memPending - 1)
                    main.post { memUi() }
                }
            } catch (e: Exception) { err = e.message ?: e.toString() }
            main.post {
                memTranscribing = false
                if (err != null) {
                    if (err != memLastError) log("转文字失败：$err（5 分钟后再试）")
                    memLastError = "转文字：$err"
                    main.removeCallbacks(memRetry); main.postDelayed(memRetry, 5 * 60_000L)
                } else if (memLastError.startsWith("转文字")) memLastError = ""
                notifyUi()
            }
        }
    }

    /** 说话人：按音量、音高、低频判断是不是自己（记住用户纠正过的例子）。 */
    val speakerModel by lazy { SpeakerModel(java.io.File(filesDir, "memory/speaker.json")) }
    /** 分辨自己和别人（开着时一段录音按说话人切开、每轮单独转文字）。 */
    var memSpeakers: Boolean
        get() = memPrefs.getBoolean("speakers", true)
        set(v) { memPrefs.edit().putBoolean("speakers", v).apply(); notifyUi() }
    /** 界面、总结用的"是不是我"；关了分辨就一律不标。 */
    fun memIsMe(v: Speakers.Voice?): Boolean? = if (memSpeakers) speakerModel.isMe(v) else null

    /** 同时转好几截录音（每轮话）。 */
    private val asrPool = java.util.concurrent.Executors.newFixedThreadPool(4)

    /**
     * 转一段录音（后台线程）：先用原始声音按说话人切成几轮（降噪、放大会改变音量，不能先做），每轮单独转文字。
     */
    private fun memTranscribeSegment(f: java.io.File, start: Long, dur: Long, base: String, key: String, model: String,
                                     lang: String, denoise: Boolean): MemoryEntry {
        val raw = OggOpus.toPcm(f.readBytes())
        val turns = (if (memSpeakers) Speakers.turns(raw) else emptyList())
        val spans = if (turns.size <= 1) listOf(0 to raw.size) else turns.map { it.from to it.to.coerceAtMost(raw.size) }
        // 降噪整段做（底噪估得准），放大每截单独做
        val clean = if (denoise) AudioClean.process(raw, AudioClean.Mode.WIENER, floor = 0.2f, boost = false) else raw
        val language = if (lang == "auto") "" else lang
        val jobs = spans.map { (from, to) ->
            asrPool.submit(java.util.concurrent.Callable {
                SpeechToText.transcribe(base, key, model, language, f.nameWithoutExtension + ".wav", "audio/wav",
                    OggOpus.wav(AudioClean.process(clean.copyOfRange(from, to), AudioClean.Mode.NONE, floor = 0.2f, boost = true)))
            })
        }
        val texts = jobs.map { it.get() }
        if (turns.size <= 1) {
            val text = texts[0]
            val v = turns.firstOrNull()?.voice
            v?.let { speakerModel.observe(it) }
            return MemoryEntry(start, dur, f.name, text, if (v != null && text.isNotBlank()) listOf(MemoryTurn(0, text, v)) else emptyList())
        }
        val out = turns.mapIndexed { i, t ->
            speakerModel.observe(t.voice)
            MemoryTurn(t.from * 1000L / NimoMic.SAMPLE_RATE, texts[i], t.voice)
        }
        val text = out.fold("") { acc, t -> MemoryGroup.join(acc, t.text.trim()) }
        return MemoryEntry(start, dur, f.name, text, out)
    }

    // ---- 每天总结 ----
    private val summaryTimer = Runnable { memSummarize(memStore.dayOf(System.currentTimeMillis()), auto = true); memPurge(); scheduleSummary() }

    private fun scheduleSummary() {
        main.removeCallbacks(summaryTimer)
        if (!memEnabled) return
        val cal = java.util.Calendar.getInstance()
        val now = cal.timeInMillis
        cal.set(java.util.Calendar.HOUR_OF_DAY, memSummaryMinute / 60); cal.set(java.util.Calendar.MINUTE, memSummaryMinute % 60)
        cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= now) cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        main.postDelayed(summaryTimer, cal.timeInMillis - now)
    }

    fun memSummarize(day: String, auto: Boolean = false) {
        if (memSummarizing) return
        val key = memGet("sumKey")
        if (key.isEmpty()) { if (!auto) log("先在全天记忆设置里填总结用的 API Key"); return }
        val entries = memStore.entries(day).filter { it.text.isNotBlank() }
        if (entries.isEmpty()) { if (!auto) log("$day 还没有转好的文字"); return }
        memSummarizing = true; notifyUi()
        val p = sumPreset; val base = sumBase(); val model = sumModel()
        memIo.execute {
            val r = runCatching { DaySummarizer.summarize(p.id, base, key, model, day, entries, ::memIsMe) }
            main.post {
                memSummarizing = false
                r.onSuccess { memStore.saveSummary(it); log("全天记忆：$day 的总结好了"); if (memLastError.startsWith("总结")) memLastError = ""; lastPushedDash = "" }
                    .onFailure { memLastError = "总结：${it.message}"; log("总结失败：${it.message}") }
                if (appMode == AppMode.DASHBOARD) pushDashboard(force = false)
                notifyUi()
            }
        }
    }

    /** 记忆检索：在所有天的文字和回顾里搜（后台线程调用，读文件）。 */
    fun memSearch(query: String): MemorySearch.Result =
        MemorySearch.search(memStore.days(), memStore::entries, memStore::summary, query, memMergeSec * 1000L)

    /**
     * 问问记忆：用总结的服务和 Key，把问题和相关材料交给大模型。在自己的线程里跑（不排在转文字后面），结果回主线程。
     */
    fun memAsk(question: String, done: (Result<String>) -> Unit) {
        val key = memGet("sumKey")
        if (key.isEmpty()) { done(Result.failure(java.io.IOException("先在全天记忆设置里填总结用的 API Key"))); return }
        val p = sumPreset; val base = sumBase(); val model = sumModel()
        val today = memStore.dayOf(System.currentTimeMillis())
        Thread {
            val r = runCatching {
                val ctx = MemorySearch.askContext(memStore.days(), memStore::entries, memStore::summary, question, memMergeSec * 1000L)
                MemoryAsk.ask(p.id, base, key, model, today, question, ctx)
            }
            main.post { done(r) }
        }.apply { name = "mem-ask" }.start()
    }

    /** 看板卡片用：今天的总结，没有就用昨天的（文件没变就不重读）。 */
    private var memCardCache: Pair<String, MemorySummary?>? = null
    private fun memorySummaryForCard(): MemorySummary? {
        val now = System.currentTimeMillis()
        val days = listOf(memStore.dayOf(now), memStore.dayOf(now - 24 * 3600_000L))
        val sig = days.joinToString { java.io.File(memStore.dirOf(it), "summary.json").lastModified().toString() } + days[0]
        memCardCache?.let { if (it.first == sig) return it.second }
        val s = days.firstNotNullOfOrNull { memStore.summary(it) }
        memCardCache = sig to s
        return s
    }

    /** 把总结里的待办加到萤读的待办。 */
    fun memAddTodos(s: MemorySummary): Int {
        val existing = todos.items.map { it.text }.toSet()
        val add = s.todos.map { if (it.second.isBlank()) it.first else "${it.first}（${it.second}）" }.filter { it !in existing }
        add.forEach { todos.add(it) }
        todosChanged()
        return add.size
    }

    /** 最上面一行是不是"眼镜麦克风开关"的汇总行（连续的开关合成一行，不刷屏）。 */
    private var micLogRun = false
    private var micLogOpens = 0
    private var micLogSince = ""

    override fun log(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val mic = msg == "眼镜麦克风：开" || msg == "眼镜麦克风：关"
        if (mic) {
            val on = msg.endsWith("开")
            if (micLogRun && logLines.isNotEmpty()) {
                // 连续的开关：只更新最上面那一行
                if (on) micLogOpens++
                logLines.removeFirst()
                logLines.addFirst("$t  眼镜麦克风：开关 $micLogOpens 次（$micLogSince 起），现在" + if (on) "开着" else "关着")
                notifyUi(); return
            }
            micLogRun = true; micLogOpens = if (on) 1 else 0; micLogSince = t
        } else micLogRun = false
        logLines.addFirst("$t  $msg")
        while (logLines.size > MAX_LOG) logLines.removeLast()
        notifyUi()
    }

    private var lastNotifText = ""
    private fun notifyUi() {
        uiListener?.onReaderChanged()
        // 通知里显示页码；只在内容变化时更新，避免频繁刷新
        val t = "$pageNumber/$autoFlip/$glassesPaused/$appMode/$linkState/${activeApp?.status()}"
        if (t != lastNotifText) { lastNotifText = t; updateNotification() }
    }

    // ---------- 前台通知 ----------

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "阅读器连接", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = (if (recPhoneOn || recWantsMic) "正在录音 · " else "") + when {
            linkState == LinkState.DISCONNECTED -> "眼镜未连接"
            linkState != LinkState.READY -> "正在连接眼镜…"
            activeApp != null && glassesPaused -> (activeApp?.title ?: "") + "（眼镜上已收起）"
            activeApp != null -> activeApp?.status() ?: ""
            glassesPaused && appMode == AppMode.DASHBOARD -> "看板已收起"
            glassesPaused -> "眼镜上已收起显示"
            appMode == AppMode.DASHBOARD -> "看板显示中"
            autoFlip -> "自动滚动中 · 第 $pageNumber / $pageCount 屏"
            else -> "阅读中 · 第 $pageNumber / $pageCount 屏"
        }
        val b = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("NimoGo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
        return b.build()
    }

    private var inForeground = false

    private fun startInForeground() {
        inForeground = true
        val n = buildNotification()
        if (Build.VERSION.SDK_INT < 29) { startForeground(NOTIF_ID, n); return }
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        // 景点介绍：带上"定位"类型，萤读在后台时也能按时定位
        val loc = sightsOn && hasLocation()
        if (loc) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (recPhoneOn && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try { startForeground(NOTIF_ID, n, type) }
        catch (e: Exception) {
            if (!loc) throw e
            log("没能以定位模式在后台运行：${e.message}")
            startForeground(NOTIF_ID, n, type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION.inv())
        }
    }

    private fun updateNotification() {
        if (!inForeground) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }
}
