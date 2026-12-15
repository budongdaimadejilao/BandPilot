package io.bandpilot.app.core

import android.content.Context

/**
 * 频段控制后端。不同基带/厂商暴露的入口完全不同，所以做成可插拔：
 * probe() 先自证能力，只有 probe 通过的后端才允许被调用 apply()。
 * 任何一个后端失败都不会静默 —— 统一返回带原因的 OpResult。
 */
interface BandBackend {
    val id: String
    val title: String

    /** 是否支持"锁到指定频段集合"。 */
    fun probe(): ProbeResult

    fun apply(lte: Set<Int>, nr: Set<Int>): OpResult

    /** 恢复运营商默认（全频段）。 */
    fun clear(): OpResult

    /**
     * 写入后回读校验：null = 该后端不支持回读（由驻留观测兜底），
     * true = 读回集合与写入一致，false = 读回不一致。
     */
    fun verify(lte: Set<Int>, nr: Set<Int>): Boolean? = null
}

/**
 * AT 通道后端 —— 真实存在的、跨厂商最通用的锁频入口。
 *
 * 走的是"从 root shell 独占打开串口 -> 配置 raw/波特率 -> 发 AT -> 读回显"这条链路，
 * 也就是工程模式里手工敲 AT 命令的自动化版本。
 *
 * 支持的命令族：
 *  - Quectel 新式  AT+QNWPREFCFG="lte_band",<1:3:8> / "nr5g_band" / "nsa_nr5g_band"
 *  - Quectel 老式  AT+QCFG="band",0,<lte hex>,<lte hex>
 *  - 通用查询      AT+QNWPREFCFG="lte_band"? / "nr5g_band"?（用于回读校验）
 */
class AtBackend(private val dev: DeviceProfile) : BandBackend {

    override val id = "at"
    override val title = "AT 命令通道（串口）"

    private var node: String? = null
    private var quectelNew = false
    private var quectelOld = false
    private var lastProbe = "未探测"

    val nodePath: String? get() = node

    override fun probe(): ProbeResult {
        if (!RootShell.isRoot()) {
            lastProbe = "无 root，无法打开串口设备"
            return ProbeResult(false, lastProbe)
        }
        val cands = dev.atCandidates().filter { RootShell.exists(it) }
        if (cands.isEmpty()) {
            lastProbe = "未找到可用 AT 串口节点（已尝试 ${dev.atCandidates().size} 个常见路径）"
            return ProbeResult(false, lastProbe)
        }
        // 依次试每个存在的节点：节点存在 ≠ 通道活着（可能被基带独占 / 波特率不对）
        for (cand in cands) {
            node = cand
            val echo = send("AT", 700)
            if (!echo.contains("OK")) continue
            val qLte = send("AT+QNWPREFCFG=\"lte_band\"?", 900)
            val qNr = send("AT+QNWPREFCFG=\"nr5g_band\"?", 900)
            quectelNew = qLte.contains("QNWPREFCFG") || qLte.contains("lte_band") ||
                qNr.contains("QNWPREFCFG") || qNr.contains("nr5g_band")
            if (!quectelNew) {
                val o = send("AT+QCFG=\"band\"", 900)
                quectelOld = o.contains("+QCFG") || o.contains("band")
            }
            lastProbe = when {
                quectelNew -> "$cand · AT 回显正常 · Quectel QNWPREFCFG 可用（支持回读校验）"
                quectelOld -> "$cand · AT 回显正常 · Quectel QCFG 老式命令可用"
                else -> "$cand · AT 回显正常，但未识别到已知锁频命令族"
            }
            return ProbeResult(quectelNew || quectelOld, lastProbe)
        }
        node = null
        quectelNew = false
        quectelOld = false
        lastProbe = "找到 ${cands.size} 个候选串口节点，但均无 AT 回显（可能被基带独占或波特率不匹配）"
        return ProbeResult(false, lastProbe)
    }

    private fun send(cmd: String, waitMs: Int): String {
        val n = node ?: return ""
        // 只使用双引号，避免与外层单引号冲突
        val script = buildString {
            append("exec 3<>").append(n).append("; ")
            append("stty -F ").append(n).append(" 115200 raw -echo 2>/dev/null; ")
            append("printf \"").append(cmd.replace("\"", "\\\"")).append("\\r\" >&3; ")
            append("timeout ").append(String.format("%.1f", waitMs / 1000.0)).append(" ")
            append("dd bs=1 count=1024 <&3 2>/dev/null | tr -d \"\\r\"")
        }
        val r = RootShell.run("sh -c '$script'", waitMs + 4_000L)
        return r.out
    }

    /** 发一条设置命令，失败自动重试一次，日志带结果。 */
    private fun setCmd(cmd: String, waitMs: Int, log: StringBuilder): Boolean {
        var ok = false
        var first = true
        repeat(2) {
            val r = send(cmd, waitMs)
            if (r.contains("OK")) {
                ok = true
                if (first) log.append(cmd).append(" -> OK\n") else log.append("  （重试）").append(cmd).append(" -> OK\n")
                return true
            }
            if (first) log.append(cmd).append(" -> ").append(r.trim().lineSequence().lastOrNull { it.isNotBlank() } ?: "无响应").append('\n')
            first = false
        }
        if (!ok) log.append("  × 重试后仍未返回 OK\n")
        return false
    }

    override fun apply(lte: Set<Int>, nr: Set<Int>): OpResult {
        if (node == null) return OpResult(false, "AT 通道未初始化，请先 probe")
        if (lte.isEmpty() && nr.isEmpty()) return OpResult(false, "未指定任何频段")
        val log = StringBuilder()
        var anyOk = false

        if (quectelNew) {
            if (lte.isNotEmpty()) {
                val c = "AT+QNWPREFCFG=\"lte_band\",${Arfcn.colonList(lte)}"
                if (setCmd(c, 1500, log)) anyOk = true
            }
            if (nr.isNotEmpty()) {
                val c = "AT+QNWPREFCFG=\"nr5g_band\",${Arfcn.colonList(nr)}"
                if (setCmd(c, 1500, log)) anyOk = true
                // NSA 的 NR 允许频段：与 SA 同步写入；这一步失败不单独判死整体
                val c2 = "AT+QNWPREFCFG=\"nsa_nr5g_band\",${Arfcn.colonList(nr)}"
                if (setCmd(c2, 1200, log)) anyOk = true
            }
        }

        if (!anyOk && quectelOld && lte.isNotEmpty()) {
            val mask = Arfcn.maskHex(lte)
            val c = "AT+QCFG=\"band\",0,0x$mask,0x$mask"
            if (setCmd(c, 1500, log)) anyOk = true
        }

        return if (anyOk) OpResult(true, log.toString().trim())
        else OpResult(false, "AT 命令未返回 OK：\n${log.toString().trim()}")
    }

    override fun clear(): OpResult {
        if (node == null) return OpResult(false, "AT 通道未初始化")
        val log = StringBuilder()
        var ok = false
        if (quectelNew) {
            for (c in listOf(
                "AT+QNWPREFCFG=\"lte_band\",0",
                "AT+QNWPREFCFG=\"nr5g_band\",0",
                "AT+QNWPREFCFG=\"nsa_nr5g_band\",0",
            )) {
                if (setCmd(c, 1200, log)) ok = true
            }
        }
        if (!ok && quectelOld) {
            if (setCmd("AT+QCFG=\"band\",0,0,0", 1500, log)) ok = true
        }
        return OpResult(ok, log.toString().trim())
    }

    override fun verify(lte: Set<Int>, nr: Set<Int>): Boolean? {
        if (node == null || !quectelNew) return null   // 老式 QCFG 输出为十六进制位图，不做回读，交给驻留观测兜底
        var checked = 0
        var all = true
        if (lte.isNotEmpty()) {
            val got = parseBandSet(send("AT+QNWPREFCFG=\"lte_band\"?", 1200), "lte_band")
            if (got != null) {
                checked++
                if (got != lte) all = false
            }
        }
        if (nr.isNotEmpty()) {
            val got = parseBandSet(send("AT+QNWPREFCFG=\"nr5g_band\"?", 1200), "nr5g_band")
            if (got != null) {
                checked++
                if (got != nr) all = false
            }
        }
        return if (checked == 0) null else all
    }

    companion object {
        /**
         * 解析 Quectel 回读行，例如：
         *   +QNWPREFCFG: "lte_band",3:41
         *   +QNWPREFCFG: "nr5g_band",0
         * 返回频段集合；解析不到返回 null。
         */
        fun parseBandSet(resp: String, key: String): Set<Int>? {
            if (resp.isBlank()) return null
            for (raw in resp.lines()) {
                val line = raw.trim()
                val k = line.indexOf("\"$key\"")
                if (k < 0) continue
                val rest = line.substring(k + key.length + 2).trimStart(',', ' ', ':', '"')
                val token = rest.takeWhile { it.isDigit() || it == ':' }
                if (token.isEmpty()) return null
                return token.split(':').mapNotNull { it.toIntOrNull() }.filter { it > 0 }.toSet()
            }
            return null
        }
    }
}

/**
 * 通用网络制式后端 —— 无需任何厂商接口，root 下对所有 Android 14+ 设备可用。
 * 它锁不了"具体频段"，但能锁 RAT（NR only / NR+LTE / LTE only），
 * 这是排除慢频段的最后一道有效手段，也是其它后端失效时的保底路径。
 */
class ModeBackend : BandBackend {

    override val id = "mode"
    override val title = "网络制式控制（通用）"

    // RILConstants
    private val NR_ONLY = 23
    private val NR_LTE = 24
    private val NR_LTE_GSM_WCDMA = 27
    private val LTE_ONLY = 11

    private var cmdPhoneSupported = false
    private var lastProbe = "未探测"

    override fun probe(): ProbeResult {
        if (!RootShell.isRoot()) {
            lastProbe = "无 root"
            return ProbeResult(false, lastProbe)
        }
        val help = RootShell.run("cmd phone help", 6_000)
        val text = help.out + help.err
        cmdPhoneSupported = text.contains("set-preferred-network-type") ||
            text.contains("setpreferrednetworktype")
        lastProbe = if (cmdPhoneSupported)
            "cmd phone set-preferred-network-type 可用"
        else
            "cmd phone 无 set-preferred-network-type 子命令，回退到 settings 写入"
        return ProbeResult(true, lastProbe)   // settings 路径始终可尝试
    }

    fun setPreferred(mode: Int, label: String): OpResult = setMode(mode, label)

    /** 当前首选网络模式的原始值，用于诊断展示。 */
    fun rawMode(): String = RootShell.run("settings get global preferred_network_mode", 4_000).out.trim()

    private fun setMode(mode: Int, label: String): OpResult {
        val trail = StringBuilder()
        if (cmdPhoneSupported) {
            val r = RootShell.run("cmd phone set-preferred-network-type 0 $mode", 8_000)
            trail.append("cmd phone[$mode]: ").append(r.compact()).append('\n')
            if (r.ok && !(r.out + r.err).contains("Exception")) {
                return OpResult(true, "$label\n${trail.toString().trim()}")
            }
        }
        val r2 = RootShell.run("settings put global preferred_network_mode $mode", 6_000)
        trail.append("settings put [$mode]: code=${r2.code} ${r2.compact()}").append('\n')
        val back = RootShell.run("settings get global preferred_network_mode", 5_000)
        trail.append("readback=").append(back.out.trim())
        val applied = back.out.trim() == mode.toString()
        return OpResult(applied, "$label\n${trail.toString().trim()}")
    }

    override fun apply(lte: Set<Int>, nr: Set<Int>): OpResult = when {
        nr.isNotEmpty() && lte.isNotEmpty() -> setMode(NR_LTE_GSM_WCDMA, "NR + LTE 自动（保留 GSM/WCDMA 回落）")
        nr.isNotEmpty() -> setMode(NR_ONLY, "仅 NR（强制 5G 驻留）")
        lte.isNotEmpty() -> setMode(LTE_ONLY, "仅 LTE（排除 5G 与非 LTE）")
        else -> OpResult(false, "未指定任何制式")
    }

    override fun clear(): OpResult = setMode(NR_LTE_GSM_WCDMA, "恢复自动（NR+LTE+GSM+WCDMA）")
}

/**
 * 后端注册表：按"特异性从高到低"排序，优先用真正能锁频段的后端。
 */
class BackendRegistry(private val dev: DeviceProfile, ctx: Context? = null) {
    val backends: List<BandBackend> = buildList {
        add(AtBackend(dev))
        if (ctx != null) add(QmiBackend(ctx))
        add(ModeBackend())
    }

    val probes: Map<String, ProbeResult> by lazy {
        backends.associate { it.id to runCatching { it.probe() }.getOrElse { ProbeResult(false, it.message ?: "probe 异常") } }
    }

    fun primary(): BandBackend? =
        backends.firstOrNull { probes[it.id]?.available == true && it.id != "mode" }
            ?: backends.firstOrNull { probes[it.id]?.available == true }

    /** 本机是否具备「频段级」锁定能力（AT 或 QMI 通道）。 */
    fun canLockBands(): Boolean = probes["at"]?.available == true || probes["qmi"]?.available == true
}

/**
 * 一键跳系统自带工程模式，作为本 App 通道失效时的手工兜底。
 */
object RadioInfoLauncher {
    fun intents(): List<android.content.Intent> = listOf(
        android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            setClassName("com.android.settings", "com.android.settings.RadioInfo")
        },
        android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            setClassName("com.android.phone", "com.android.phone.settings.RadioInfo")
        },
        android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            setClassName("com.android.settings", "com.android.settings.Settings\$RadioInfoActivity")
        },
    )
}
