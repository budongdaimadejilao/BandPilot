package io.bandpilot.app.core

import android.content.Context
import java.io.File

/**
 * QMI (QRTR) 后端 —— 面向高通平台（SM7xxx/SM8xxx 等）在 AP 侧通过 AF_QIPCRTR 直接下发
 * QMI NAS 请求实现频段级锁定。不依赖 /dev/at_* 串口，因此在高通国行机上也能用
 * （AT 通道通常被基带独占或固件不提供）。
 *
 * 实际通信由随 APK 打包的 `qbm`（qcom-band-menu 的无 libc 静态可执行文件，打包在 assets/qbm）
 * 完成：它通过 QRTR socket 发现 modem NAS 服务，读取/设置 LTE、NR-SA、NR-NSA 频段掩码。
 * 本类负责：释放二进制到 /data/local/tmp、喂命令、解析 CURRENT BANDS 输出做回读校验。
 *
 * 备注：写入频段有失联风险，clear() 使用 qbm 的 `reset` 恢复硬件默认频段。
 */
class QmiBackend(private val ctx: Context) : BandBackend {

    override val id = "qmi"
    override val title = "QMI 通道（QRTR / 高通）"

    private var binPath: String? = null
    private var lastProbe = "未探测"

    private val target = "/data/local/tmp/bandpilot-qbm"

    private fun ensureBinary(): String? {
        binPath?.let { if (RootShell.exists(it)) return it }
        return try {
            if (!RootShell.exists(target)) {
                val tmp = File(ctx.cacheDir, "qbm")
                ctx.assets.open("qbm").use { ins ->
                    tmp.outputStream().use { out -> ins.copyTo(out) }
                }
                val r = RootShell.run("cp '${tmp.absolutePath}' '$target' && chmod 755 '$target'", 6_000)
                if (!r.ok) return null
            }
            if (RootShell.exists(target)) {
                binPath = target
                target
            } else null
        } catch (e: Throwable) {
            null
        }
    }

    /** 喂一组命令行给 qbm（每条一行），返回 stdout。 */
    private fun runQbm(cmds: String, timeoutMs: Long = 15_000): String {
        val bin = ensureBinary() ?: return ""
        if (!RootShell.isRoot()) return ""
        val payload = (cmds.trimEnd('\n') + "\nexit\n").trimStart('\n')
        val escaped = payload.replace("'", "'\\''")
        val r = RootShell.run("printf '%s' '$escaped' | '$bin'", timeoutMs)
        return r.out
    }

    override fun probe(): ProbeResult {
        if (!RootShell.isRoot()) {
            lastProbe = "无 root，无法使用 QMI/QRTR"
            return ProbeResult(false, lastProbe)
        }
        if (ensureBinary() == null) {
            lastProbe = "qbm 二进制释放失败"
            return ProbeResult(false, lastProbe)
        }
        val out = runQbm("", 9_000)
        if (out.contains("CURRENT BANDS")) {
            lastProbe = "QMI/QRTR 可用 · 已读取当前 SIM1 频段配置"
            return ProbeResult(true, lastProbe)
        }
        lastProbe = "QMI 探测失败（无 QRTR 通道或 modem 未响应）"
        return ProbeResult(false, lastProbe)
    }

    private fun parseBands(out: String): Pair<Set<Int>, Set<Int>> {
        fun lineOf(label: String): Set<Int> {
            val m = Regex("(?m)^\\s*" + Regex.escape(label) + "\\s*(.+)$").find(out) ?: return emptySet()
            return m.groupValues[1].split(',')
                .mapNotNull { it.trim().removePrefix("B").removePrefix("n").toIntOrNull() }
                .filter { it > 0 }.toSet()
        }
        val lte = lineOf("LTE:")
        val nr = lineOf("NR-SA:").ifEmpty { lineOf("NR-NSA:") }
        return lte to nr
    }

    override fun apply(lte: Set<Int>, nr: Set<Int>): OpResult {
        if (lte.isEmpty() && nr.isEmpty()) return OpResult(false, "未指定任何频段")
        if (!RootShell.isRoot()) return OpResult(false, "无 root")
        val cmds = StringBuilder()
        if (lte.isNotEmpty()) cmds.append("lte ").append(lte.sorted().joinToString(",")).append('\n')
        if (nr.isNotEmpty()) {
            val ns = nr.sorted().joinToString(",")
            cmds.append("nr ").append(ns).append('\n')
            cmds.append("sa ").append(ns).append('\n')
            cmds.append("nsa ").append(ns).append('\n')
        }
        val out = runQbm(cmds.toString(), 20_000)
        if (out.isBlank()) return OpResult(false, "qbm 无输出（QMI 命令未送达？）")
        val bad = listOf("Invalid LTE list", "Invalid NR list", "Command failed: no reply", "not sent")
        val errLine = bad.firstOrNull { out.contains(it) }
        if (errLine != null) return OpResult(false, "QMI 写入失败：$errLine\n${out.takeLast(400)}")
        val ok = out.contains("CURRENT BANDS") || out.contains("Apply settings")
        return OpResult(ok, if (ok) "QMI 已下发：${cmds.toString().trim().replace("\n", " ; ")}" else out.takeLast(500))
    }

    override fun clear(): OpResult {
        if (!RootShell.isRoot()) return OpResult(false, "无 root")
        val out = runQbm("reset", 20_000)
        val ok = out.contains("CURRENT BANDS") || out.contains("Apply settings")
        return OpResult(ok, if (ok) "QMI reset 已下发（恢复硬件默认频段）" else out.takeLast(400))
    }

    override fun verify(lte: Set<Int>, nr: Set<Int>): Boolean? {
        val out = runQbm("", 9_000)
        if (!out.contains("CURRENT BANDS")) return null
        val (gotLte, gotNr) = parseBands(out)
        if (lte.isEmpty() && nr.isEmpty()) return null
        var checked = 0
        var all = true
        if (lte.isNotEmpty()) { checked++; if (gotLte != lte) all = false }
        if (nr.isNotEmpty()) { checked++; if (gotNr != nr) all = false }
        return if (checked == 0) null else all
    }
}
