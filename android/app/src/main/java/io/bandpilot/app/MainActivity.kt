package io.bandpilot.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.bandpilot.app.core.Arfcn
import io.bandpilot.app.core.BandBackend
import io.bandpilot.app.core.BandStore
import io.bandpilot.app.core.BandTables
import io.bandpilot.app.core.BackendRegistry
import io.bandpilot.app.core.Carrier
import io.bandpilot.app.core.CellMonitor
import io.bandpilot.app.core.CellSample
import io.bandpilot.app.core.DeviceProfile
import io.bandpilot.app.core.Engine
import io.bandpilot.app.core.LockOutcome
import io.bandpilot.app.core.LockPlan
import io.bandpilot.app.core.LockRecord
import io.bandpilot.app.core.LockStrategy
import io.bandpilot.app.core.ModeBackend
import io.bandpilot.app.core.ProbeResult
import io.bandpilot.app.core.RadioInfoLauncher
import io.bandpilot.app.core.Recommendation
import io.bandpilot.app.core.RootShell
import io.bandpilot.app.core.SpeedTest
import io.bandpilot.app.core.VendorEngineerMode
import io.bandpilot.app.core.measuredMap
import io.bandpilot.app.ui.AuroraBackgroundView
import io.bandpilot.app.ui.BottomNav
import io.bandpilot.app.ui.FlowRow
import io.bandpilot.app.ui.GlassCard
import io.bandpilot.app.ui.IconView
import io.bandpilot.app.ui.Palette
import io.bandpilot.app.ui.ScoreRingView
import io.bandpilot.app.ui.SegmentedControl
import io.bandpilot.app.ui.Theme
import io.bandpilot.app.ui.chipView
import io.bandpilot.app.ui.dp
import io.bandpilot.app.ui.gd
import io.bandpilot.app.ui.ripple
import io.bandpilot.app.ui.shade
import io.bandpilot.app.ui.tv
import io.bandpilot.app.ui.typefaceMedium
import io.bandpilot.app.ui.typefaceMono
import io.bandpilot.app.ui.withAlpha
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    // ---- 核心 ----
    private lateinit var tables: BandTables
    private lateinit var profile: DeviceProfile
    private lateinit var monitor: CellMonitor
    private lateinit var engine: Engine
    private lateinit var registry: BackendRegistry
    private lateinit var store: BandStore
    private lateinit var palette: Palette

    // ---- 状态 ----
    private var detectedCarrier: Carrier? = null
    private var carrier: Carrier? = null
    private var cells: List<CellSample> = emptyList()
    private var measured: MutableMap<String, Double> = mutableMapOf()
    private var strategy: LockStrategy = LockStrategy.BALANCED
    private var manualCarrierId: String? = null
    private var probes: Map<String, ProbeResult> = emptyMap()
    private var rootOk = false
    private var loadedOnce = false
    private var permOk = false
    private var permReason = "未检查"
    private var plmnLabel = "-"
    private var netType = "?"
    private var roaming = false
    private var lastLock: LockRecord? = null
    private var busy = false
    private var liveStatus = ""
    private var tab = 0
    private var bandFilter = "ALL"

    private val logBuf = StringBuilder()

    // ---- 视图引用 ----
    private lateinit var pageHost: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var headerSub: TextView
    private lateinit var rootChip: TextView
    private var bar: LinearProgressIndicator? = null
    private var bottomNav: BottomNav? = null
    private var logView: TextView? = null
    private var statusSpacer: View? = null
    private var bottomWrapper: FrameLayout? = null
    private var refreshIcon: IconView? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = Theme.of(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !palette.dark
            isAppearanceLightNavigationBars = !palette.dark
        }

        val loaded = runCatching { BandTables.get(this) }.getOrElse { e ->
            showFatal("频段数据集 assets/carrier_bands.json 读取或解析失败\n\n${e.javaClass.name}: ${e.message}")
            return
        }
        tables = loaded
        profile = DeviceProfile(this)
        monitor = CellMonitor(this)
        engine = Engine(this)
        registry = BackendRegistry(profile, applicationContext)
        store = BandStore(this)
        measured = store.loadMeasured()
        strategy = store.strategy
        manualCarrierId = store.manualCarrierId
        lastLock = store.loadLastLock()

        runCatching { buildRoot() }.onFailure { e ->
            showFatal("界面构建失败（已记录日志）\n\n${e.javaClass.name}: ${e.message}")
            return
        }
        appendLog("BandPilot 1.1.0 启动 · 数据集 ${tables.version}")
        ensurePermsThenRefresh()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        // 深浅色切换时重建界面以应用对应调色盘（状态均已持久化，不会丢）
        if (night != palette.dark) recreate()
    }

    /** 兜底错误页：任何启动期异常都不许静默闪退，把原因留在屏幕上。 */
    private fun showFatal(msg: String) {
        runCatching {
            val tv = TextView(this).apply {
                text = buildString {
                    append("BandPilot 启动异常\n\n").append(msg)
                    append("\n\n崩溃堆栈已写入：\n")
                    append("Android/data/io.bandpilot.app/files/crash.txt")
                    append("\n\n长按可复制，发给开发者定位。")
                }
                textSize = 13f
                setTextColor(Color.parseColor("#B3261E"))
                setPadding(dp(20), dp(40), dp(20), dp(20))
                setTextIsSelectable(true)
            }
            setContentView(ScrollView(this).apply { addView(tv) })
        }
    }

    // =======================================================================
    // 根布局：极光背景 + 顶栏 + 可滚动页面 + 底部玻璃导航
    // =======================================================================

    private fun buildRoot() {
        val root = FrameLayout(this)
        root.addView(AuroraBackgroundView(this, palette), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        // 状态栏占位
        val spacer = View(this)
        column.addView(spacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30)))
        statusSpacer = spacer

        // 顶栏
        column.addView(buildHeader(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        // 滚动页面
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            isVerticalScrollBarEnabled = false
        }
        pageHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "page_host"
            setPadding(dp(16), dp(6), dp(16), dp(22))
        }
        scrollView.addView(pageHost, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        ))
        column.addView(scrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // 底部导航
        val navWrap = FrameLayout(this).apply {
            setPadding(dp(14), dp(2), dp(14), dp(10))
        }
        val nav = BottomNav(this, palette) { idx ->
            if (tab != idx) {
                tab = idx
                render(resetScroll = true)
            }
        }
        nav.tag = "bottom_nav"
        navWrap.addView(nav, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(62), Gravity.CENTER_HORIZONTAL,
        ))
        column.addView(navWrap, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        bottomNav = nav
        bottomWrapper = navWrap

        // 顶部细进度条
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setTrackColor(Color.TRANSPARENT)
            setIndicatorColor(palette.accent)
            setTrackThickness(dp(3))
            visibility = View.GONE
        }
        root.addView(progress, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(4), Gravity.TOP,
        ))
        bar = progress

        // Edge-to-edge 安全区
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            spacer.layoutParams = spacer.layoutParams.apply { height = bars.top }
            navWrap.setPadding(dp(14), dp(2), dp(14), dp(10) + bars.bottom)
            progress.translationY = bars.top.toFloat()
            insets
        }

        setContentView(root)
        render()
    }

    private fun buildHeader(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            tag = "header"
        }

        // 品牌图章
        val brand = FrameLayout(this).apply {
            background = gd(intArrayOf(palette.accent, palette.accent2), 13)
            elevation = dp(2).toFloat()
        }
        brand.addView(IconView(this, IconView.Kind.ANTENNA, 23, Color.WHITE), FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
        row.addView(brand, LinearLayout.LayoutParams(dp(40), dp(40)))

        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titles.addView(tv("BandPilot", 20f, palette.text, bold = true).apply { letterSpacing = 0.02f })
        headerSub = tv("频段领航 · 读取中…", 11f, palette.text2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        titles.addView(headerSub)
        row.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
            marginEnd = dp(8)
        })

        rootChip = chipView("检测中", palette.text2, palette.chipBg, palette.chipStroke, 10.5f, bold = true)
        rootChip.tag = "root_chip"
        row.addView(rootChip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) })

        // 刷新按钮
        val refresh = FrameLayout(this).apply {
            tag = "btn_refresh"
            isClickable = true
            background = ripple(gd(
                intArrayOf(if (palette.dark) 0x26FFFFFF else 0xB8FFFFFF.toInt(), if (palette.dark) 0x14FFFFFF else 0x80FFFFFF.toInt()),
                19, 1, if (palette.dark) 0x33FFFFFF else 0xE6FFFFFF.toInt(),
            ), palette.ripple)
            setOnClickListener {
                if (busy) appendLog("正在执行，请等待当前任务结束") else ensurePermsThenRefresh()
            }
        }
        refresh.addView(IconView(this, IconView.Kind.REFRESH, 18, palette.text).also { refreshIcon = it }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        row.addView(refresh, LinearLayout.LayoutParams(dp(38), dp(38)))
        return row
    }

    // =======================================================================
    // 渲染入口
    // =======================================================================

    private fun render(resetScroll: Boolean = false) {
        if (!::pageHost.isInitialized) return
        pageHost.removeAllViews()
        logView = null
        when (tab) {
            0 -> renderOverview()
            1 -> renderBandsPage()
            2 -> renderCellsPage()
            else -> renderToolsPage()
        }
        bottomNav?.select(tab)
        updateHeader()
        if (resetScroll) scrollView.post { scrollView.scrollTo(0, 0) }
    }

    private fun updateHeader() {
        if (!::headerSub.isInitialized) return
        val sub = if (busy) {
            liveStatus.ifBlank { "处理中…" }
        } else {
            "频段领航 · ${carrier?.name ?: "未识别运营商"} · ${netLabel()}"
        }
        headerSub.text = sub
        headerSub.setTextColor(if (busy) palette.accent else palette.text2)
        if (!loadedOnce) {
            rootChip.text = "检测中"
        } else {
            rootChip.text = if (rootOk) "root ✓" else "未 root"
            rootChip.setTextColor(if (rootOk) palette.good else palette.text2)
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(100).toFloat()
                setColor(if (rootOk) withAlpha(palette.good, if (palette.dark) 0.18f else 0.12f) else palette.chipBg)
                setStroke(dp(1), if (rootOk) withAlpha(palette.good, 0.28f) else palette.chipStroke)
            }
            rootChip.background = bg
        }
    }

    private fun netLabel(): String = when (netType) {
        "NR" -> "5G NR"
        "LTE" -> "4G LTE"
        "WCDMA" -> "3G WCDMA"
        "GSM" -> "2G GSM"
        "UNKNOWN", "?", "OTHER" -> "无数据"
        else -> netType
    }

    private fun shortBand(rat: String, band: Int): String =
        if (rat == "NR") "n$band" else "B$band"

    private fun freqLabel(rat: String, band: Int): String =
        if (rat == "NR") (tables.nrBand(band)?.name ?: "?") else (tables.lteBand(band)?.name ?: "?")

    /** 基于最近一次刷新得到的探测结果，选出当前可用的首选后端。 */
    private fun primaryBackend(): BandBackend? {
        val list = registry.backends
        return list.firstOrNull { it.id != "mode" && probes[it.id]?.available == true }
            ?: list.firstOrNull { probes[it.id]?.available == true }
    }

    private fun canLockBands(): Boolean = probes["at"]?.available == true || probes["qmi"]?.available == true

    private fun strategyColors(s: LockStrategy): IntArray = when (s) {
        LockStrategy.PEAK -> intArrayOf(palette.accent2, palette.accent3)
        LockStrategy.BALANCED -> intArrayOf(palette.accent, palette.accent2)
        LockStrategy.COVERAGE -> intArrayOf(0xFF18B6A8.toInt(), palette.accent2)
    }

    private fun scoreColor(v: Double): Int = when {
        v >= 80 -> palette.accent
        v >= 65 -> palette.accent2
        v >= 50 -> palette.warn
        else -> palette.text2
    }

    private fun signalColor(rsrp: Int?): Int = when {
        rsrp == null -> palette.text3
        rsrp >= -85 -> palette.good
        rsrp >= -100 -> palette.warn
        else -> palette.bad
    }

    private fun card(
        radius: Number = 26,
        bottomMargin: Number = 12,
        padH: Number = 18,
        padV: Number = 16,
        tint: Float = 1f,
    ): GlassCard {
        val c = GlassCard(this, palette, radius, 24, tint)
        c.pad(padH, padV, padH, padV)
        c.layoutParams = c.lp(true, bottomMargin)
        return c
    }

    private fun attach(c: GlassCard) {
        pageHost.addView(c)
    }

    private fun divider(top: Number = 10, bottom: Number = 10): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
            marginStart = dp(2)
        }
        setBackgroundColor(palette.hairline)
    }

    private fun cardHeader(title: String, sub: String? = null, action: String? = null, onAction: (() -> Unit)? = null): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv(title, 15.5f, palette.text, bold = true))
        if (!sub.isNullOrBlank()) {
            col.addView(tv(sub, 11f, palette.text3).apply { setPadding(0, dp(3), 0, 0) })
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (!action.isNullOrBlank() && onAction != null) {
            val a = tv(action, 12f, palette.accent, medium = true).apply {
                setPadding(dp(8), dp(6), dp(2), dp(6))
                isClickable = true
                setOnClickListener { onAction() }
            }
            row.addView(a)
        }
        return row
    }

    private fun kvRow(label: String, value: String, valueColor: Int = palette.text): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(tv(label, 12.5f, palette.text2), LinearLayout.LayoutParams(
                dp(78), LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(tv(value, 12.5f, valueColor, medium = true).apply {
                gravity = Gravity.END
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun scoreBar(score: Double, heightDp: Int = 5): LinearLayout {
        val pct = (score / 100.0).coerceIn(0.0, 1.0)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)).apply {
                topMargin = dp(7)
            }
            clipToOutline = true
            background = gd(intArrayOf(palette.track, palette.track), heightDp / 2f)
        }
        if (pct > 0.01) {
            val fill = View(this).apply {
                background = gd(intArrayOf(palette.accent, palette.accent2), heightDp / 2f, orientation = GradientDrawable.Orientation.LEFT_RIGHT)
            }
            row.addView(fill, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, pct.toFloat()))
        }
        if (pct < 0.99) {
            row.addView(View(this), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (1.0 - pct).coerceAtLeast(0.01).toFloat()))
        }
        return row
    }

    // =======================================================================
    // 页 0：概览（Hero 强锁卡 + 快览 + 推荐 + 当前小区）
    // =======================================================================

    private fun renderOverview() {
        val plan = engine.plan(tables, carrier, cells, strategy, measured)
        attach(buildHero(plan))

        // 快览统计
        val stats = card(radius = 24, bottomMargin = 12, padH = 8, padV = 14)
        val statRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val availBackends = probes.values.count { it.available }
        statRow.addView(statCell(cells.size.toString(), "当前小区", if (cells.isEmpty()) "等待数据" else "系统缓存"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(vDivider())
        statRow.addView(statCell(availBackends.toString(), "可用通道", if (canLockBands()) "可锁频段" else if (availBackends > 0) "仅制式" else "未探测"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(vDivider())
        statRow.addView(statCell(measured.size.toString(), "实测频段", if (measured.isEmpty()) "尚未测速" else "参与加权"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stats.add(statRow)
        attach(stats)

        // 推荐 Top 5
        val recCard = card(bottomMargin = 12)
        val recs = engine.recommend(tables, carrier, cells, strategy, measured)
        recCard.add(cardHeader("推荐频段", "「${strategy.label}」策略 · 先验 + 实测 + 驻留加权", "查看全部", {
            tab = 1
            render(resetScroll = true)
        }))
        if (recs.isEmpty()) {
            recCard.add(tv("暂无推荐（数据集为空）", 12.5f, palette.text2).apply { setPadding(0, dp(12), 0, 0) })
        } else {
            recs.take(5).forEachIndexed { i, r ->
                if (i > 0) recCard.add(divider(2, 2))
                recCard.add(recRow(r, i, compact = true) { confirmLockBand(r) })
            }
            recCard.add(tv("点按任意频段可单独强锁；推荐分 = 策略先验 + 本机实测 + 当前驻留加成", 10.5f, palette.text3).apply {
                setPadding(dp(2), dp(10), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }
        attach(recCard)

        // 当前小区（前 2 条）
        val cellCard = card(bottomMargin = 4)
        cellCard.add(cardHeader("当前小区", if (cells.isEmpty()) "未读取到" else "${cells.size} 个 · 按信号强度排序", if (cells.isNotEmpty()) "详情" else null, {
            tab = 2
            render(resetScroll = true)
        }))
        if (cells.isEmpty()) {
            cellCard.add(tv(if (loadedOnce) "未读到小区信息：${permReason}" else "读取中…", 12.5f, palette.text2).apply {
                setPadding(0, dp(12), 0, 0)
                setLineSpacing(dp(3).toFloat(), 1f)
            })
        } else {
            cells.take(2).forEachIndexed { i, c ->
                if (i > 0) cellCard.add(divider(2, 2))
                cellCard.add(cellRow(c))
            }
        }
        attach(cellCard)
    }

    private fun statCell(value: String, label: String, sub: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            addView(tv(value, 20f, palette.text, medium = true))
            addView(tv(label, 11.5f, palette.text2, medium = true).apply { setPadding(0, dp(3), 0, 0) })
            addView(tv(sub, 10f, palette.text3).apply { setPadding(0, dp(2), 0, 0) })
        }
    }

    private fun vDivider(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(1), dp(34)).apply { gravity = Gravity.CENTER_VERTICAL }
        setBackgroundColor(palette.hairline)
    }

    /** 整个界面的 C 位：当前运营商 + 策略 + 最优频段 + 强锁按钮。 */
    private fun buildHero(plan: LockPlan): GlassCard {
        val hero = GlassCard(this, palette, radiusDp = 30, blurDp = 28, tintAlpha = 1.06f)
        hero.pad(20, 18, 20, 18)
        hero.layoutParams = hero.lp(true, 12)

        // --- 运营商行 ---
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cName = carrier?.name ?: "未识别运营商"
        val avatar = TextView(this).apply {
            text = if (carrier != null) cName.take(1) else "?"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = typefaceMedium()
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = if (carrier != null) {
                gd(intArrayOf(palette.accent, palette.accent2), 21)
            } else {
                gd(intArrayOf(palette.text3, palette.text3), 21)
            }
        }
        row1.addView(avatar, LinearLayout.LayoutParams(dp(42), dp(42)))

        val cCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            tag = "btn_carrier"
            setPadding(dp(2), dp(2), dp(6), dp(2))
            setOnClickListener { showCarrierDialog() }
            background = ripple(ColorDrawable(Color.TRANSPARENT), palette.ripple)
        }
        cCol.addView(tv(if (manualCarrierId != null) "当前运营商 · 手动指定" else "当前运营商 · 自动识别", 10.5f, palette.text3).apply { letterSpacing = 0.04f })
        val cNameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        cNameRow.addView(tv(cName, 20f, palette.text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        cNameRow.addView(IconView(this, IconView.Kind.CHEVRON_R, 14, palette.text3).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(2) }
        })
        cCol.addView(cNameRow)
        row1.addView(cCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(11) })

        // 网络胶囊
        val netChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = gd(intArrayOf(palette.chipBg, palette.chipBg), 100, 1, palette.chipStroke)
        }
        netChip.addView(IconView(this, IconView.Kind.SIGNAL, 13, if (netType == "NR") palette.accent else palette.accent2), LinearLayout.LayoutParams(dp(13), dp(13)))
        netChip.addView(tv(netLabel(), 11.5f, palette.text, medium = true).apply { setPadding(dp(5), 0, 0, 0) })
        row1.addView(netChip)
        if (roaming) {
            val roam = chipView("漫游", palette.warn, withAlpha(palette.warn, 0.14f), null, 10.5f, bold = true)
            row1.addView(roam, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        }
        hero.add(row1)

        // --- 经验最优提示 ---
        val hintText = if (carrier != null && carrier!!.rank.isNotEmpty()) {
            val c = carrier!!
            "经验最优  峰值 ${c.fastest.ifBlank { "-" }}  ·  均衡 ${c.balanced.ifBlank { "-" }}  ·  覆盖 ${c.coverage.ifBlank { "-" }}"
        } else {
            "未收录该运营商 · 按通用先验（n78 / n41 / n1 / B3…）排序"
        }
        hero.add(tv(hintText, 11.5f, palette.text2).apply {
            setPadding(dp(2), dp(10), dp(2), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        // --- 策略分段 ---
        hero.add(tv("锁定策略", 12f, palette.text2, medium = true).apply {
            setPadding(dp(2), dp(14), 0, dp(7))
        })
        val seg = SegmentedControl(this, palette, LockStrategy.entries.map { it.label }, strategy.ordinal) { idx ->
            onStrategyChanged(idx)
        }
        seg.tag = "strategy_control"
        hero.add(seg)
        hero.add(tv(strategy.desc, 11f, palette.text3).apply { setPadding(dp(4), dp(7), 0, 0) })

        // --- 最优频段主展示 ---
        val bandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val has = plan.hasTarget
        val badge = FrameLayout(this).apply {
            background = if (has) gd(strategyColors(strategy), 24) else gd(intArrayOf(palette.track, palette.track), 24)
        }
        val badgeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        badgeCol.addView(tv(if (has) shortBand(plan.primaryRat, plan.primaryBand) else "—", 27f, Color.WHITE, bold = true))
        badgeCol.addView(tv(if (has) "${plan.primaryRat} · ${plan.primaryBw}MHz" else "无候选", 9.5f, if (has) 0xE6FFFFFF.toInt() else palette.text3, medium = true).apply {
            setPadding(0, dp(2), 0, 0)
        })
        badge.addView(badgeCol, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        bandRow.addView(badge, LinearLayout.LayoutParams(dp(88), dp(88)))

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(6), 0)
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chipRow.addView(chipView(if (has) plan.primaryRole else "等待数据", palette.accent, withAlpha(palette.accent, if (palette.dark) 0.18f else 0.13f), null, 10.5f, bold = true))
        if (has) {
            if (plan.measuredMbps != null) {
                chipRow.addView(chipView("实测驱动", palette.accent2, withAlpha(palette.accent2, if (palette.dark) 0.2f else 0.13f), null, 10.5f, bold = true), LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(6) })
            } else {
                chipRow.addView(chipView(if (plan.generic) "通用先验" else "部署先验", palette.text2, palette.chipBg, palette.chipStroke, 10.5f, bold = true), LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(6) })
            }
        }
        infoCol.addView(chipRow)
        infoCol.addView(tv(
            if (has) "${freqLabel(plan.primaryRat, plan.primaryBand)}MHz · ${plan.primaryBw}MHz" else "暂无可锁频段",
            14.5f, palette.text, medium = true,
        ).apply {
            setPadding(0, dp(7), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        infoCol.addView(tv(plan.reason, 11.5f, palette.text2).apply {
            setPadding(0, dp(4), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        bandRow.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val ring = ScoreRingView(this, palette, 82)
        ring.tag = "score_ring"
        ring.setScore(if (has) plan.primaryScore else 0.0, "综合分", animate = has)
        bandRow.addView(ring)
        hero.add(bandRow)

        // --- 组合标签 ---
        val flow = FlowRow(this)
        flow.setPadding(0, dp(14), 0, 0)
        if (has) {
            flow.addView(chipView("锁定集合  ${plan.targetLine()}", palette.accent, withAlpha(palette.accent, if (palette.dark) 0.18f else 0.12f), withAlpha(palette.accent, 0.22f), 11.5f, bold = true, hPadDp = 10, vPadDp = 6))
            plan.measuredMbps?.let { m ->
                flow.addView(chipView("实测 ${"%.1f".format(m)} Mbps", palette.accent2, withAlpha(palette.accent2, if (palette.dark) 0.2f else 0.12f), null, 11.5f, bold = true, hPadDp = 10, vPadDp = 6))
            }
            if (plan.nrBands.size > 1) {
                flow.addView(chipView("主备双锁 · 走远不失联", palette.text2, palette.chipBg, palette.chipStroke, 11.5f, hPadDp = 10, vPadDp = 6))
            }
        }
        if (flow.childCount > 0) hero.add(flow)

        // --- 主按钮行 ---
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val lockBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            tag = "btn_lock_best"
            isClickable = true
            background = ripple(gd(intArrayOf(palette.accent, palette.accent2, palette.accent3), 27, orientation = GradientDrawable.Orientation.LEFT_RIGHT), 0x55FFFFFF)
            setOnClickListener { runGuarded { lockBest() } }
        }
        lockBtn.addView(IconView(this, IconView.Kind.LOCK, 19, Color.WHITE), LinearLayout.LayoutParams(dp(19), dp(19)))
        lockBtn.addView(tv("强锁最优频段", 16f, Color.WHITE, medium = true).apply { setPadding(dp(8), 0, 0, 0) })
        btnRow.addView(lockBtn, LinearLayout.LayoutParams(0, dp(54), 1f))

        val restoreBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            tag = "btn_restore"
            isClickable = true
            setPadding(dp(15), 0, dp(15), 0)
            background = ripple(gd(intArrayOf(palette.tile, palette.tile), 27, 1, palette.tileStroke), palette.ripple)
            setOnClickListener { runGuarded { restore() } }
        }
        restoreBtn.addView(IconView(this, IconView.Kind.RESET, 17, palette.text2), LinearLayout.LayoutParams(dp(17), dp(17)))
        restoreBtn.addView(tv("恢复默认", 13.5f, palette.text, medium = true).apply { setPadding(dp(6), 0, 0, 0) })
        btnRow.addView(restoreBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(54)).apply { marginStart = dp(10) })
        hero.add(btnRow)

        // --- 通道提示 ---
        val b = primaryBackend()
        val chanText: String
        val chanColor: Int
        if (!loadedOnce) {
            chanText = "正在探测锁频通道…"
            chanColor = palette.text3
        } else if (b == null) {
            chanText = "未探测到可用锁频通道：无 root 或通道被基带占用（仍可观测 + 测速）"
            chanColor = palette.warn
        } else if (b.id == "at" || b.id == "qmi") {
            val chLabel = if (b.id == "qmi") "QMI(QRTR) 频段级强锁" else "AT 串口频段级强锁"
            chanText = "通道就绪：$chLabel · 写入后回读校验并等待驻留，失败自动恢复选网"
            chanColor = palette.text3
        } else {
            val modeLabel = when {
                plan.nrPrimary == null -> "仅 LTE"
                strategy == LockStrategy.PEAK -> "仅 NR"
                strategy == LockStrategy.BALANCED -> "NR + LTE"
                else -> "全制式自动"
            }
            chanText = "本机无 AT 通道：强锁将执行制式级「$modeLabel」，锁不到具体频段；频段级需工程模式"
            chanColor = palette.warn
        }
        val chanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(12), 0, 0)
        }
        chanRow.addView(IconView(this, IconView.Kind.INFO, 13, chanColor).apply {
            layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { topMargin = dp(2) }
        })
        chanRow.addView(tv(chanText, 11f, chanColor).apply {
            setPadding(dp(6), 0, 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        hero.add(chanRow)

        // --- 上次强锁 ---
        lastLock?.let { rec ->
            val lockRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = gd(intArrayOf(
                    withAlpha(if (rec.ok) palette.good else palette.bad, if (palette.dark) 0.16f else 0.10f),
                    withAlpha(if (rec.ok) palette.good else palette.bad, if (palette.dark) 0.10f else 0.06f),
                ), 13)
            }
            lockRow.addView(IconView(this, if (rec.ok) IconView.Kind.CIRCLE_CHECK else IconView.Kind.CIRCLE_X, 15, if (rec.ok) palette.good else palette.bad), LinearLayout.LayoutParams(dp(15), dp(15)))
            val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(rec.ts))
            val txt = "上次强锁 $time · ${rec.note}"
            lockRow.addView(tv(txt, 11.5f, palette.text2, medium = true).apply {
                setPadding(dp(7), 0, 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            hero.add(lockRow.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            })
        }

        return hero
    }

    // =======================================================================
    // 推荐行 / 小区行
    // =======================================================================

    private fun recRow(r: Recommendation, rank: Int, compact: Boolean, onClick: (() -> Unit)?): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(9), dp(2), dp(7))
            if (onClick != null) {
                isClickable = true
                background = ripple(ColorDrawable(Color.TRANSPARENT), palette.ripple)
                setOnClickListener { onClick() }
            }
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = TextView(this).apply {
            text = (rank + 1).toString()
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(if (rank == 0) Color.WHITE else palette.text2)
            typeface = typefaceMedium()
            background = if (rank == 0) {
                gd(intArrayOf(palette.accent, palette.accent2), 13)
            } else {
                gd(intArrayOf(palette.track, palette.track), 13)
            }
        }
        top.addView(badge, LinearLayout.LayoutParams(dp(26), dp(26)))

        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
        }
        val line1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        line1.addView(tv(shortBand(r.rat, r.band), 16f, palette.text, bold = true))
        line1.addView(chipView(r.rat, if (r.rat == "NR") palette.accent else palette.accent2,
            withAlpha(if (r.rat == "NR") palette.accent else palette.accent2, if (palette.dark) 0.2f else 0.13f),
            null, 9.5f, bold = true, hPadDp = 5, vPadDp = 2).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
        })
        if (r.isCurrent) {
            line1.addView(chipView("当前驻留", palette.good, withAlpha(palette.good, if (palette.dark) 0.2f else 0.13f), null, 9.5f, bold = true, hPadDp = 6, vPadDp = 2).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
            })
        }
        line1.addView(tv(r.role, 11f, palette.text2).apply {
            setPadding(dp(7), 0, 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        mid.addView(line1)
        mid.addView(tv(
            "${freqLabel(r.rat, r.band)}MHz · ${r.bw}MHz 带宽 · 容量 ${r.baseScore} · 覆盖 ${r.cov}",
            11f, palette.text3,
        ).apply {
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!compact) {
            mid.addView(tv(r.note, 11f, palette.text3).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }
        top.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(tv("%.0f".format(r.finalScore), 17f, scoreColor(r.finalScore), medium = true))
        if (r.measuredMbps != null) {
            right.addView(chipView("实测 %.0fM".format(r.measuredMbps), palette.accent2, withAlpha(palette.accent2, if (palette.dark) 0.2f else 0.12f), null, 9.5f, bold = true, hPadDp = 5, vPadDp = 2).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
            })
        } else {
            right.addView(tv("综合分", 9.5f, palette.text3).apply { setPadding(0, dp(3), 0, 0) })
        }
        top.addView(right)
        wrap.addView(top)
        wrap.addView(scoreBar(r.finalScore))
        return wrap
    }

    private fun cellRow(c: CellSample): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(9), dp(2), dp(9))
        }
        val ratColor = when (c.rat) {
            "NR" -> palette.accent
            "LTE" -> palette.accent2
            else -> palette.text2
        }
        val badge = TextView(this).apply {
            text = if (c.band != null) c.shortBand() else c.rat.take(3)
            textSize = 13f
            setTextColor(ratColor)
            typeface = typefaceMedium()
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = gd(intArrayOf(withAlpha(ratColor, if (palette.dark) 0.22f else 0.14f), withAlpha(ratColor, if (palette.dark) 0.16f else 0.09f)), 14)
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(46), dp(42)))

        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
        }
        val l1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        l1.addView(tv("${c.rat} · ${if (c.band != null) c.shortBand() else "未知频段"}", 13.5f, palette.text, medium = true))
        if (c.bandInferred) {
            l1.addView(chipView("ARFCN 推算", palette.warn, withAlpha(palette.warn, 0.14f), null, 9.5f, hPadDp = 5, vPadDp = 2).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
            })
        }
        mid.addView(l1)
        val meta = buildString {
            append("PCI ").append(c.pci?.toString() ?: "-")
            append(" · ARFCN ").append(c.arfcn?.toString() ?: "-")
            if (c.mhz != null) append(" · ").append("%.0fMHz".format(c.mhz))
        }
        mid.addView(tv(meta, 10.8f, palette.text3).apply {
            setPadding(0, dp(3), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1.5f).toFloat(), 1f)
        })
        row.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(tv(if (c.rsrp != null) "${c.rsrp} dBm" else "-- dBm", 14f, signalColor(c.rsrp), medium = true))
        val sig = buildString {
            if (c.sinr != null) append("SINR ").append(c.sinr).append("dB")
            if (c.rsrq != null) {
                if (isNotEmpty()) append("  ")
                append("RSRQ ").append(c.rsrq).append("dB")
            }
        }
        if (sig.isNotEmpty()) {
            right.addView(tv(sig, 10f, palette.text3).apply { setPadding(0, dp(3), 0, 0) })
        }
        row.addView(right)
        return row
    }

    // =======================================================================
    // 页 1：频段排行（支持 全部 / NR / LTE 过滤，点按单锁）
    // =======================================================================

    private fun renderBandsPage() {
        val recs = engine.recommend(tables, carrier, cells, strategy, measured)

        val ctrl = card(bottomMargin = 12)
        ctrl.add(cardHeader("频段排行", "「${strategy.label}」策略 · 先验 + 实测 + 驻留加权运行中"))
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val filters = listOf("ALL" to "全部", "NR" to "NR 5G", "LTE" to "LTE 4G")
        for ((key, label) in filters) {
            val on = bandFilter == key
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = if (on) typefaceMedium() else null
                setTextColor(if (on) Color.WHITE else palette.text2)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = if (on) gd(intArrayOf(palette.accent, palette.accent2), 100, orientation = GradientDrawable.Orientation.LEFT_RIGHT)
                else gd(intArrayOf(palette.chipBg, palette.chipBg), 100, 1, palette.chipStroke)
                isClickable = true
                tag = "filter_$key"
                setOnClickListener {
                    if (bandFilter != key) {
                        bandFilter = key
                        render()
                    }
                }
            }
            filterRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        ctrl.add(filterRow)
        ctrl.add(tv(
            "实测库：${measured.size} 个频段" + if (canLockBands()) " · 点按任意行可单独强锁" else " · 点按任意行查看并尝试锁定",
            10.8f, palette.text3,
        ).apply { setPadding(dp(2), dp(10), 0, 0) })
        attach(ctrl)

        val listCard = card(bottomMargin = 12, padV = 8)
        val filtered = recs.withIndex().filter { (_, r) -> bandFilter == "ALL" || r.rat == bandFilter }
        if (filtered.isEmpty()) {
            listCard.add(tv("该制式下暂无频段数据", 12.5f, palette.text2).apply { setPadding(0, dp(12), 0, dp(12)) })
        } else {
            filtered.forEachIndexed { i, (origIdx, r) ->
                if (i > 0) listCard.add(divider(2, 2))
                listCard.add(recRow(r, origIdx, compact = false) { confirmLockBand(r) })
            }
        }
        attach(listCard)

        val noteCard = card(radius = 22, bottomMargin = 4, padH = 16, padV = 14)
        noteCard.add(tv("评分怎么来的", 13f, palette.text, medium = true))
        noteCard.add(tv(
            "· 峰值：容量 93% + 覆盖 7%，毫米波因强锁易失联会被扣分\n" +
                "· 均衡：容量 55% + 覆盖 45%，日常最稳\n" +
                "· 覆盖：容量 20% + 覆盖 80%，室内/郊区优先\n" +
                "· 有本机实测时：先验 42% + 实测 58%；当前已驻留再 +2.5",
            11.2f, palette.text2,
        ).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(4).toFloat(), 1f)
        })
        attach(noteCard)
    }

    // =======================================================================
    // 页 2：小区与诊断
    // =======================================================================

    private fun renderCellsPage() {
        val cellCard = card(bottomMargin = 12, padV = 10)
        cellCard.add(cardHeader("当前小区", "系统缓存 allCellInfo · 不主动搜网 · 按信号强度排序"))
        if (cells.isEmpty()) {
            cellCard.add(tv(
                if (loadedOnce) "未读到小区信息：${permReason}\n请授予「电话状态 + 精确位置」权限，并打开系统定位开关。"
                else "读取中…",
                12.5f, palette.text2,
            ).apply {
                setPadding(0, dp(12), 0, dp(10))
                setLineSpacing(dp(4).toFloat(), 1f)
            })
        } else {
            cells.take(10).forEachIndexed { i, c ->
                if (i > 0) cellCard.add(divider(2, 2))
                cellCard.add(cellRow(c))
            }
        }
        attach(cellCard)

        // 设备与诊断
        val diag = card(bottomMargin = 12)
        diag.add(cardHeader("设备与诊断", "只读信息，不修改系统状态"))
        diag.add(kvRow("机型", "${profile.manufacturer} ${profile.model}".trim().ifBlank { "未知" }))
        diag.add(kvRow("平台", listOf(profile.board, profile.socModel).filter { it.isNotBlank() }.joinToString(" / ").ifBlank { "未知" }))
        diag.add(kvRow("基带", profile.vendorLabel() + if (profile.baseband.isNotBlank()) " · ${profile.baseband}" else ""))
        diag.add(kvRow("系统", "Android ${profile.release}（API ${profile.sdk}）"))
        val basis = if (!plmnLabel.isBlank() && plmnLabel != "-") "PLMN $plmnLabel" else "SPN ${monitor.simOperatorName() ?: "-"}"
        diag.add(kvRow("运营商", "${carrier?.name ?: "未收录"} · $basis" + if (roaming) " · 漫游" else ""))
        diag.add(kvRow("根权限", if (!loadedOnce) "检测中…" else if (rootOk) "已获得（su 可用）" else "未获得", if (rootOk) palette.good else palette.text))
        diag.add(kvRow("小区读取", if (permOk) "正常" else permReason, if (permOk) palette.good else palette.warn))
        val availNames = probes.filterValues { it.available }.keys.mapNotNull { id -> registry.backends.firstOrNull { it.id == id }?.title }
        diag.add(kvRow("锁频后端", if (!loadedOnce) "探测中…" else availNames.joinToString(" + ").ifBlank { "无（仅可观测 + 测速）" }))
        attach(diag)

        // 通道能力
        val beCard = card(bottomMargin = 4)
        beCard.add(cardHeader("锁频通道能力", "频段级强锁支持 QMI(QRTR) 或 AT 通道；制式控制是所有 root 机的保底"))
        for (b in registry.backends) {
            val p = probes[b.id]
            val ok = p?.available == true
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(0, dp(10), 0, dp(4))
            }
            row.addView(IconView(this, if (ok) IconView.Kind.CIRCLE_CHECK else IconView.Kind.CIRCLE_X, 18, if (ok) palette.good else palette.text3), LinearLayout.LayoutParams(dp(18), dp(18)).apply { topMargin = dp(1) })
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, 0, 0)
            }
            val tRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            tRow.addView(tv(b.title, 13.5f, if (ok) palette.text else palette.text2, medium = true))
            tRow.addView(chipView(if (ok) "可用" else "不可用", if (ok) palette.good else palette.text3,
                withAlpha(if (ok) palette.good else palette.text3, if (palette.dark) 0.2f else 0.12f), null, 9.5f, bold = true, hPadDp = 6, vPadDp = 2).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) }
            })
            col.addView(tRow)
            col.addView(tv(p?.detail ?: if (loadedOnce) "未探测" else "探测中…", 11.2f, palette.text2).apply {
                setPadding(0, dp(4), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            beCard.add(row)
        }
        beCard.add(tv("说明：频段锁定的入口由基带厂商决定。AT 通道可用时做频段级强锁 + 回读校验；只有制式控制时按策略切换 NR/LTE 模式，并在界面明确标注。", 11f, palette.text3).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        attach(beCard)
    }

    // =======================================================================
    // 页 3：工具与日志
    // =======================================================================

    private data class ActionDef(
        val title: String,
        val sub: String,
        val icon: IconView.Kind,
        val tag: String,
        val color: Int,
        val onClick: () -> Unit,
    )

    private fun renderToolsPage() {
        val actCard = card(bottomMargin = 12)
        actCard.add(cardHeader("快捷操作", "扫描 / 观测会依次锁定频段并测速，结束后自动恢复选网"))

        val defs = listOf(
            ActionDef("主动扫描测速", "逐频段锁定 → 测速 → 恢复", IconView.Kind.RADAR, "act_sweep", palette.accent) { sweep() },
            ActionDef("被动观测 90 秒", "不锁频，移动中采样", IconView.Kind.GAUGE, "act_observe", palette.accent2) { observeOnly() },
            ActionDef("一键测速", "当前网络真实吞吐", IconView.Kind.BOLT, "act_speed", palette.accent3) { quickSpeed() },
            ActionDef("刷新诊断", "重读小区与通道能力", IconView.Kind.REFRESH, "act_refresh", palette.accent2) { ensurePermsThenRefresh() },
            ActionDef("厂商工程模式", "手工勾选 / 限制频段", IconView.Kind.SLIDERS, "act_engineer", palette.accent) { openEngineerMode() },
            ActionDef("系统 RadioInfo", "拨号盘工程菜单", IconView.Kind.INFO, "act_radio", palette.accent2) { openRadioInfo() },
            ActionDef("导出报告", "复制到 Download/BandPilot", IconView.Kind.EXPORT, "act_export", palette.accent3) { exportToSdcard() },
            ActionDef("恢复运营商默认", "清除全部锁定", IconView.Kind.RESET, "act_restore", palette.warn) { restore() },
        )
        var i = 0
        while (i < defs.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            for (col in 0 until 2) {
                val idx = i + col
                if (idx < defs.size) {
                    val d = defs[idx]
                    row.addView(actionTile(d), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = dp(5) else marginStart = dp(5)
                    })
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                        if (col == 0) marginEnd = dp(5) else marginStart = dp(5)
                    })
                }
            }
            actCard.add(row)
            i += 2
        }
        attach(actCard)

        lastLock?.let { rec ->
            val lockCard = card(bottomMargin = 12)
            lockCard.add(cardHeader("上次强锁记录", "已落盘，重启后仍保留"))
            lockCard.add(kvRow("运营商", rec.carrierName))
            lockCard.add(kvRow("策略", LockStrategy.of(rec.strategyKey).label))
            val target = buildString {
                if (rec.nrBands.isNotEmpty()) append("NR ").append(rec.nrBands.joinToString(" / ") { "n$it" })
                if (rec.nrBands.isNotEmpty() && rec.lteBands.isNotEmpty()) append(" + ")
                if (rec.lteBands.isNotEmpty()) append("LTE ").append(rec.lteBands.joinToString(" / ") { "B$it" })
            }
            lockCard.add(kvRow("锁定目标", target.ifBlank { "-" }))
            lockCard.add(kvRow("通道", rec.backendTitle))
            lockCard.add(kvRow("结果", (if (rec.ok) "成功 · " else "失败 · ") + rec.note, if (rec.ok) palette.good else palette.bad))
            val t = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(rec.ts))
            lockCard.add(kvRow("时间", t))
            attach(lockCard)
        }

        // 日志
        val logCard = card(bottomMargin = 12, padV = 14)
        logCard.add(cardHeader("运行日志", "最近 8000 字符 · 可长按选择复制", "清空", {
            synchronized(logBuf) { logBuf.setLength(0) }
            appendLog("日志已清空")
        }))
        val lv = TextView(this).apply {
            val initial = synchronized(logBuf) { logBuf.toString().takeLast(8000) }
            text = initial.ifEmpty { "就绪" }
            textSize = 11f
            typeface = typefaceMono()
            setTextColor(palette.text2)
            setLineSpacing(dp(3.5f).toFloat(), 1f)
            setTextIsSelectable(true)
            includeFontPadding = false
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = gd(intArrayOf(palette.logBg, palette.logBg), 14)
            tag = "log_view"
        }
        logView = lv
        logCard.add(lv.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        })
        attach(logCard)

        val footer = tv(
            "BandPilot 1.1.0 · 玻璃质感版 · 数据集 ${tables.version}\n频段先验是参考基线，你这台机器测出来的数字才是结论",
            10.5f, palette.text3,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        pageHost.addView(footer)
    }

    private fun actionTile(d: ActionDef): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = d.tag
            isClickable = true
            setPadding(dp(13), dp(13), dp(13), dp(12))
            background = ripple(gd(intArrayOf(palette.tile, palette.tile), 19, 1, palette.tileStroke), palette.ripple)
            alpha = if (busy) 0.55f else 1f
            setOnClickListener { runGuarded { d.onClick() } }

            val iconBox = FrameLayout(this@MainActivity).apply {
                background = gd(intArrayOf(withAlpha(d.color, if (palette.dark) 0.24f else 0.15f), withAlpha(d.color, if (palette.dark) 0.16f else 0.08f)), 11)
            }
            iconBox.addView(IconView(this@MainActivity, d.icon, 18, d.color), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))

            addView(tv(d.title, 13f, palette.text, medium = true).apply {
                setPadding(0, dp(10), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(tv(d.sub, 10.5f, palette.text3).apply {
                setPadding(0, dp(4), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
    }

    // =======================================================================
    // 状态 / 日志 / 进度
    // =======================================================================

    private fun runGuarded(block: () -> Unit) {
        if (busy) {
            appendLog("正在执行，请等待当前任务结束")
            return
        }
        block()
    }

    private fun appendLog(s: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val snapshot: String
        synchronized(logBuf) {
            logBuf.append('[').append(ts).append("] ").append(s).append('\n')
            if (logBuf.length > 60_000) logBuf.delete(0, 20_000)
            snapshot = logBuf.toString().takeLast(8000)
        }
        runOnUiThread {
            logView?.let { lv ->
                lv.text = snapshot
                val parent = lv.parent
                if (parent is View && parent.isAttachedToWindow) {
                    // 日志页在底部：新日志到来时跟随滚动到底部
                    scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    private fun setBusy(b: Boolean, hint: String = "") {
        busy = b
        liveStatus = if (b) hint else ""
        runOnUiThread {
            bar?.visibility = if (b) View.VISIBLE else View.GONE
            refreshIcon?.invalidate()
            updateHeader()
        }
    }

    private fun updateLiveStatus(s: String) {
        liveStatus = s.take(80)
        runOnUiThread { updateHeader() }
    }

    // =======================================================================
    // 权限与刷新
    // =======================================================================

    private fun ensurePermsThenRefresh() {
        val need = listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACCESS_FINE_LOCATION)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) {
            refresh()
        } else {
            permLauncher.launch(need.toTypedArray())
        }
    }

    private fun refresh() {
        if (busy) return
        setBusy(true, "读取设备与网络状态…")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val root = RootShell.isRoot()
                    val cellList = monitor.snapshot(tables)
                    val plmn = monitor.plmn() ?: monitor.simPlmn()
                    val auto = plmn?.let { (mcc, mnc) -> tables.findByPlmn(mcc, mnc) }
                        ?: tables.findByName(monitor.simOperatorName() ?: monitor.operatorName())
                    val ps = runCatching { registry.probes }
                        .getOrElse { emptyMap<String, ProbeResult>() }
                    val perm = monitor.permissionState()
                    Triple(root, cellList, listOf(auto, ps, perm))
                }
                val (root, cellList, extra) = result
                rootOk = root
                cells = cellList
                detectedCarrier = extra[0] as Carrier?
                probes = extra[1] as Map<String, ProbeResult>
                val perm = extra[2] as Pair<Boolean, String>
                permOk = perm.first
                permReason = perm.second
                val manual = manualCarrierId?.let { id -> tables.carriers.firstOrNull { it.id == id } }
                carrier = manual ?: detectedCarrier
                netType = runCatching { monitor.networkType() }.getOrDefault("?")
                roaming = runCatching { monitor.isRoaming() }.getOrDefault(false)
                val p = runCatching { monitor.plmn() ?: monitor.simPlmn() }.getOrNull()
                plmnLabel = if (p != null) "${p.first}${p.second}" else "-"
                loadedOnce = true
                setBusy(false)
                render()
                val manualTag = if (manualCarrierId != null) "（手动指定）" else ""
                appendLog("刷新完成：${cellList.size} 个小区 · 运营商 ${carrier?.name ?: "未识别"}$manualTag · 策略 ${strategy.label}")
            } catch (t: Throwable) {
                // 刷新链路任何异常都不许把进程带走，留在日志里给人看
                appendLog("刷新失败：${t.javaClass.simpleName}: ${t.message}")
                setBusy(false)
                runCatching { updateHeader() }
            }
        }
    }

    // =======================================================================
    // 交互：策略 / 运营商 / 确认框
    // =======================================================================

    private fun onStrategyChanged(idx: Int) {
        val s = LockStrategy.entries.getOrElse(idx) { LockStrategy.BALANCED }
        if (s == strategy) return
        strategy = s
        store.strategy = s
        appendLog("锁定策略切换为「${s.label}」：${s.desc}")
        render()
    }

    private fun showCarrierDialog() {
        val all = tables.carriers
        val names = ArrayList<String>()
        names.add("自动识别" + (detectedCarrier?.let { "（当前：${it.name}）" } ?: "（未识别）"))
        for (c in all) names.add("${c.name} · ${c.country} · ${c.mcc}${c.mnc.firstOrNull() ?: ""}")
        MaterialAlertDialogBuilder(this)
            .setTitle("选择运营商")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == 0) {
                    manualCarrierId = null
                    store.manualCarrierId = null
                    appendLog("运营商恢复自动识别")
                } else {
                    val c = all[which - 1]
                    manualCarrierId = c.id
                    store.manualCarrierId = c.id
                    appendLog("运营商手动指定：${c.name}（${c.country}）")
                }
                carrier = manualCarrierId?.let { id -> tables.carriers.firstOrNull { it.id == id } } ?: detectedCarrier
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmLockBand(r: Recommendation) {
        if (busy) {
            appendLog("正在执行，请等待当前任务结束")
            return
        }
        val base = engine.plan(tables, carrier, cells, strategy, measured)
        val backend = primaryBackend()
        val msg = buildString {
            append("主锁：").append(shortBand(r.rat, r.band))
            append("（").append(r.role).append(" · ").append(r.bw).append("MHz）\n")
            if (r.rat == "NR" && base.lteBands.isNotEmpty()) {
                append("LTE 锚点：").append(base.lteBands.joinToString(" / ") { "B$it" }).append("（保持数据与回落）\n")
            }
            append("综合评分：").append("%.0f".format(r.finalScore)).append("（容量 ").append(r.baseScore).append(" / 覆盖 ").append(r.cov).append("）\n")
            r.measuredMbps?.let { append("本机实测：").append("%.1f".format(it)).append(" Mbps\n") }
            append("通道：").append(backend?.title ?: "无可用通道")
            if (backend != null && backend.id != "at" && backend.id != "qmi") {
                append("\n注意：本机无 AT/QMI 通道，只会切换网络制式，锁不到具体频段。")
            } else {
                append("\n写入后会回读校验并等待驻留；未能驻留会自动恢复自动选网。")
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("强锁 ${shortBand(r.rat, r.band)} ？")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("强锁") { _, _ -> lockSingleBand(r) }
            .show()
    }

    // =======================================================================
    // 动作：强锁 / 恢复 / 扫描 / 观测 / 测速 / 导出 / 工程模式
    // =======================================================================

    private fun backendOrWarn(): BandBackend? {
        // 刷新后 probes 是权威结果；未刷新时退回注册表的惰性探测
        val b = primaryBackend() ?: registry.primary()
        if (b == null) {
            appendLog("没有可用的锁频后端。可用「被动观测 90 秒」采集各频段实测速率，或用「厂商工程模式」手工勾选。")
            return null
        }
        appendLog("使用通道：${b.title}（${probes[b.id]?.detail ?: "-"}）")
        return b
    }

    private fun lockBest() {
        val plan = engine.plan(tables, carrier, cells, strategy, measured)
        if (!plan.hasTarget) {
            appendLog("无可锁定的候选频段")
            return
        }
        executeLock(plan, "强锁最优频段")
    }

    private fun lockSingleBand(r: Recommendation) {
        val base = engine.plan(tables, carrier, cells, strategy, measured)
        val plan = if (r.rat == "NR") {
            base.copy(
                nrPrimary = r.band, nrBands = listOf(r.band),
                primaryScore = r.finalScore, primaryRole = r.role, primaryBw = r.bw,
                primaryName = r.bandLabel, measuredMbps = r.measuredMbps,
                reason = "手动指定频段：${shortBand(r.rat, r.band)}",
            )
        } else {
            base.copy(
                nrPrimary = null, nrBands = emptyList(),
                ltePrimary = r.band, lteBands = listOf(r.band),
                primaryScore = r.finalScore, primaryRole = r.role, primaryBw = r.bw,
                primaryName = r.bandLabel, measuredMbps = r.measuredMbps,
                reason = "手动指定频段：${shortBand(r.rat, r.band)}",
            )
        }
        executeLock(plan, "强锁 ${shortBand(r.rat, r.band)}")
    }

    private fun executeLock(plan: LockPlan, label: String) {
        val b = backendOrWarn() ?: return
        setBusy(true, "强锁 ${shortBand(plan.primaryRat, plan.primaryBand)} 中…")
        appendLog("▶ $label：${plan.targetLine()}（策略 ${plan.strategy.label}，通道 ${b.title}）")
        lifecycleScope.launch {
            val outcome: LockOutcome = withContext(Dispatchers.IO) {
                engine.strongLock(tables, b, plan, settleMs = 8_000) { step ->
                    appendLog(step)
                    updateLiveStatus(step)
                }
            }
            appendLog((if (outcome.ok) "✓ " else "× ") + "强锁结果：${outcome.note}")
            val rec = LockRecord(
                ts = outcome.ts,
                carrierId = carrier?.id ?: "unknown",
                carrierName = outcome.plan.carrierName,
                strategyKey = outcome.plan.strategy.key,
                nrBands = outcome.plan.nrBands,
                lteBands = outcome.plan.lteBands,
                primaryRat = outcome.plan.primaryRat,
                primaryBand = outcome.plan.primaryBand,
                backendId = outcome.backendId,
                backendTitle = outcome.backendTitle,
                ok = outcome.ok,
                verified = outcome.verified,
                note = outcome.note,
            )
            lastLock = rec
            store.saveLastLock(rec)
            setBusy(false)
            render()
            refresh()
        }
    }

    private fun restore() {
        val b = backendOrWarn() ?: return
        setBusy(true, "恢复自动选网…")
        lifecycleScope.launch {
            val op = withContext(Dispatchers.IO) { b.clear() }
            appendLog((if (op.ok) "✓ " else "× ") + "恢复默认：" + op.detail.replace("\n", " | ").take(240))
            if (op.ok) {
                lastLock = null
                store.saveLastLock(null)
            }
            setBusy(false)
            render()
            refresh()
        }
    }

    private fun sweep() {
        val b = backendOrWarn() ?: return
        if (b.id != "at" && b.id != "qmi") {
            appendLog("本机没有 AT/QMI 频段通道，无法逐频段锁定测速。请改用「被动观测 90 秒」或「厂商工程模式」。")
            return
        }
        val recs = engine.recommend(tables, carrier, cells, strategy, measured)
        val plan = engine.plan(tables, carrier, cells, strategy, measured)
        val cands = LinkedHashSet<Pair<String, Int>>()
        plan.nrBands.take(2).forEach { cands.add("NR" to it) }
        recs.filter { it.rat == "NR" && it.band < 257 }.take(4).forEach { cands.add("NR" to it.band) }
        recs.filter { it.rat == "LTE" }.take(2).forEach { cands.add("LTE" to it.band) }
        val list = cands.toList()
        if (list.isEmpty()) {
            appendLog("无扫描候选")
            return
        }
        setBusy(true, "逐频段扫描中，约 ${list.size * 30} 秒…")
        appendLog("开始扫描 ${list.size} 个频段：${list.joinToString { shortBand(it.first, it.second) }}")
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                engine.sweep(tables, b, list, settleMs = 12_000, measure = true) { msg ->
                    appendLog(msg)
                    updateLiveStatus(msg)
                }
            }
            measured = store.mergeMeasured(rows.measuredMap())
            val f = runCatching { engine.saveReport("sweep", carrier, profile, rows) }.getOrNull()
            appendLog("扫描完成，实测库已更新：${measured.size} 个频段" + (f?.let { "，报告：${it.absolutePath}" } ?: ""))
            rows.forEach { appendLog(it.line(tables)) }
            setBusy(false)
            render()
            refresh()
        }
    }

    private fun observeOnly() {
        setBusy(true, "被动观测 90 秒，建议在移动中采集…")
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                engine.observe(tables, 90_000, speedTestEach = true) { msg ->
                    appendLog(msg)
                    updateLiveStatus(msg)
                }
            }
            measured = store.mergeMeasured(rows.measuredMap())
            val f = runCatching { engine.saveReport("observe", carrier, profile, rows) }.getOrNull()
            appendLog("观测完成，实测库已更新：${measured.size} 个频段" + (f?.let { "，报告：${it.absolutePath}" } ?: ""))
            rows.forEach { appendLog(it.line(tables)) }
            setBusy(false)
            render()
            refresh()
        }
    }

    private fun quickSpeed() {
        setBusy(true, "一键测速中…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { SpeedTest().run { appendLog(it) } }
            appendLog("测速：${r.short()}")
            setBusy(false)
            updateHeader()
        }
    }

    private fun exportToSdcard() {
        if (busy) {
            appendLog("正在执行，请等待当前任务结束")
            return
        }
        val files = engine.listReports()
        if (files.isEmpty()) {
            appendLog("还没有报告，先跑一次扫描或观测")
            return
        }
        setBusy(true, "导出报告中…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                val dir = "/sdcard/Download/BandPilot"
                RootShell.run("mkdir -p $dir", 5_000)
                val cmds = files.joinToString("; ") {
                    "cp \"${it.absolutePath}\" \"$dir/${it.name}\""
                }
                val res = RootShell.run(cmds, 20_000)
                val check = RootShell.run("ls $dir 2>/dev/null | wc -l", 5_000)
                res to check
            }
            val (res, check) = r
            if (res.ok) {
                appendLog("✓ 已导出 ${files.size} 份报告到 /sdcard/Download/BandPilot（目录现有 ${check.out.trim()} 个文件）")
            } else {
                appendLog("导出失败：${res.compact()}")
                appendLog("可先手动查看内部路径：${files.first().absolutePath}")
            }
            setBusy(false)
            updateHeader()
        }
    }

    private fun openEngineerMode() {
        val e = VendorEngineerMode.launch(this, profile.vendor)
        if (e != null) {
            appendLog("已打开 ${e.label}（${e.pkg}）")
            appendLog("在该界面里可直接勾选/限制频段，保存后回到本 App 刷新即可看到效果")
            return
        }
        val avail = VendorEngineerMode.available(this, profile.vendor)
        appendLog("没有可直接启动的工程模式入口。")
        if (avail.isNotEmpty()) appendLog("本机存在但启动被拒：" + avail.joinToString { it.pkg })
        val codes = VendorEngineerMode.forVendor(profile.vendor)
            .mapNotNull { it.dialCode }.distinct().take(3)
        if (codes.isNotEmpty()) appendLog("请手工拨号尝试：" + codes.joinToString("   "))
    }

    private fun openRadioInfo() {
        var opened = false
        for (i in RadioInfoLauncher.intents()) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { startActivity(i); true }.getOrDefault(false)
            if (ok) {
                opened = true
                appendLog("已打开系统 RadioInfo")
                break
            }
        }
        if (!opened) appendLog("本机没有暴露 RadioInfo 界面，请手工拨 *#*#4636#*#*")
    }
}
