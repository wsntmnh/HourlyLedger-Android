package com.example.hourlywage

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.YearMonth
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

// ---------- 导入横向工时表比对（只比对，不改账本数据） ----------
// 解析走轻量自研：xlsx 本质 zip+XML，CSV 文本解析；不引入 POI/ML Kit 等重依赖，
// 包体积与构建速度不受影响，数字精确。图片 OCR 对 31 列密表识别率差且需中文模型，暂不做。

data class ImportedRow(
    val label: String,
    val labelCells: List<String>,
    val days: Map<Int, Double?>,
    val total: Double?
)

data class ImportedTable(
    val rows: List<ImportedRow>,
    val month: YearMonth?,
    val sourceName: String
)

object TableImport {

    /** 解析失败抛 IllegalArgumentException，message 直接给用户看 */
    fun parse(bytes: ByteArray, sourceName: String): ImportedTable {
        if (bytes.size < 4) throw IllegalArgumentException("文件太小，无法识别")
        val raw: List<List<String>> = when {
            bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> parseXlsx(bytes)
            // 旧版 .xls 是 OLE 二进制格式
            bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() ->
                throw IllegalArgumentException("旧版 .xls 不支持，请另存为 .xlsx 或 CSV 再导入")
            else -> parseCsv(decodeText(bytes))
        }
        return interpret(raw, sourceName)
    }

    // ----- xlsx -----
    private fun parseXlsx(bytes: ByteArray): List<List<String>> {
        val entries = mutableMapOf<String, ByteArray>()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    val name = e.name.replace('\\', '/')
                    if (name == "xl/sharedStrings.xml" ||
                        (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))) {
                        entries[name] = zip.readBytes()
                    }
                    e = zip.nextEntry
                }
            }
        } catch (ex: Exception) {
            throw IllegalArgumentException("Excel 文件读取失败，请确认是 .xlsx 格式")
        }
        val sheetName = entries.keys.filter { it.startsWith("xl/worksheets/") }
            .minByOrNull { if (it.endsWith("sheet1.xml")) "" else it }
            ?: throw IllegalArgumentException("Excel 里没找到工作表")
        val shared = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        return parseSheet(entries.getValue(sheetName), shared)
    }

    private fun xmlDoc(bytes: ByteArray): Element {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = false
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (e: Exception) {}
        return f.newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val root = xmlDoc(bytes)
        val sis = root.getElementsByTagName("si")
        return (0 until sis.length).map { i ->
            val ts = (sis.item(i) as Element).getElementsByTagName("t")
            buildString { for (j in 0 until ts.length) append(ts.item(j).textContent ?: "") }
        }
    }

    private fun parseSheet(bytes: ByteArray, shared: List<String>): List<List<String>> {
        val root = xmlDoc(bytes)
        val rowEls = root.getElementsByTagName("row")
        val rows = mutableListOf<List<String>>()
        for (i in 0 until rowEls.length) {
            val cells = mutableMapOf<Int, String>()
            val cs = (rowEls.item(i) as Element).getElementsByTagName("c")
            for (j in 0 until cs.length) {
                val c = cs.item(j) as Element
                val col = columnIndex(c.getAttribute("r")) ?: j
                val type = c.getAttribute("t")
                val v = c.getElementsByTagName("v").let { if (it.length > 0) it.item(0).textContent ?: "" else "" }
                val value = when (type) {
                    "s" -> v.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                    "inlineStr" -> {
                        val ts = c.getElementsByTagName("t")
                        buildString { for (k in 0 until ts.length) append(ts.item(k).textContent ?: "") }
                    }
                    "b" -> if (v == "1") "是" else "否"
                    else -> v
                }
                cells[col] = value
            }
            val maxCol = cells.keys.maxOrNull() ?: -1
            rows.add((0..maxCol).map { cells[it] ?: "" })
        }
        return rows
    }

    private fun columnIndex(ref: String?): Int? {
        if (ref.isNullOrBlank()) return null
        var col = 0; var seen = false
        for (ch in ref) {
            if (ch in 'A'..'Z' || ch in 'a'..'z') { col = col * 26 + (ch.uppercaseChar() - 'A' + 1); seen = true }
            else break
        }
        return if (seen) col - 1 else null
    }

    // ----- CSV -----
    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return String(bytes, Charset.forName("UTF-16LE")).trimStart('\uFEFF')
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            return String(bytes, Charset.forName("UTF-16BE")).trimStart('\uFEFF')
        val body = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body)).toString()
        } catch (e: Exception) {
            // 中文 Excel 导出的 CSV 常是 GBK
            String(body, Charset.forName("GBK"))
        }
    }

    private fun parseCsv(text: String): List<List<String>> {
        val sample = text.lineSequence().filter { it.isNotBlank() }.take(5).toList()
        if (sample.isEmpty()) throw IllegalArgumentException("文件是空的")
        val delim = listOf(',', '\t', ';').maxByOrNull { d -> sample.sumOf { line -> line.count { it == d } } } ?: ','
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>(); val cell = StringBuilder(); var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                inQuotes && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> inQuotes = !inQuotes
                !inQuotes && ch == delim -> { row.add(cell.toString()); cell.clear() }
                !inQuotes && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(cell.toString()); cell.clear(); rows.add(row); row = mutableListOf()
                }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }

    // ----- 表结构识别 -----
    private fun cellDay(s: String): Int? {
        val t = s.trim().replace(" ", "").replace("　", "")
        Regex("""^(\d{1,2})[日号]$""").matchEntire(t)?.let {
            return it.groupValues[1].toInt().takeIf { d -> d in 1..31 }
        }
        Regex("""^(?:\d{4}[-/.])?\d{1,2}[-/.](\d{1,2})$""").matchEntire(t)?.let {
            return it.groupValues[1].toInt().takeIf { d -> d in 1..31 }
        }
        Regex("""^\d{1,2}月(\d{1,2})日$""").matchEntire(t)?.let {
            return it.groupValues[1].toInt().takeIf { d -> d in 1..31 }
        }
        if (t.matches(Regex("""\d{1,2}"""))) return t.toInt().takeIf { d -> d in 1..31 }
        return null
    }

    fun parseHours(s: String?): Double? {
        if (s.isNullOrBlank()) return null
        var t = s.trim().replace("　", "").replace(" ", "")
        if (t in setOf("-", "—", "–", "/", "休", "假", "休息", "请假", "旷工", "√", "×", "x", "X", "无")) return null
        Regex("""^(\d{1,2}):(\d{1,2})$""").matchEntire(t)?.let {
            return it.groupValues[1].toInt() + it.groupValues[2].toInt() / 60.0
        }
        t = t.replace("小时", "").replace("时", "").removeSuffix("h").removeSuffix("H")
            .replace("，", ".")
        if (t.matches(Regex("""-?\d+,\d{1,2}"""))) t = t.replace(",", ".") else t = t.replace(",", "")
        val m = Regex("""-?\d+(?:\.\d+)?""").find(t) ?: return null
        // 单元格里混着文字时（如"加班2"）不硬猜，避免比对误报
        if (m.value != t && !t.startsWith(m.value)) return null
        return m.value.toDoubleOrNull()?.takeIf { it.isFinite() && abs(it) <= 744 }
    }

    private fun detectMonth(raw: List<List<String>>): YearMonth? {
        for (row in raw.take(10)) for (cell in row) {
            Regex("""(20\d{2})\s*年\s*(1[0-2]|0?[1-9])\s*月""").find(cell)?.let {
                return YearMonth.of(it.groupValues[1].toInt(), it.groupValues[2].toInt())
            }
            Regex("""(20\d{2})[-/.](1[0-2]|0?[1-9])(?![0-9])""").find(cell)?.let {
                return YearMonth.of(it.groupValues[1].toInt(), it.groupValues[2].toInt())
            }
        }
        return null
    }

    private fun interpret(rawIn: List<List<String>>, sourceName: String): ImportedTable {
        val raw = rawIn.map { row -> row.map { it.trim() } }
            .filter { row -> row.any { it.isNotBlank() } }
        if (raw.isEmpty()) throw IllegalArgumentException("文件里没有数据")

        var headerIdx = -1
        var dayCols: Map<Int, Int> = emptyMap() // 日 -> 列下标
        var totalCol = -1
        for ((idx, row) in raw.withIndex()) {
            val found = mutableMapOf<Int, Int>()
            row.forEachIndexed { col, cell -> cellDay(cell)?.let { d -> if (!found.containsKey(d)) found[d] = col } }
            val hasLabel = row.any { c ->
                listOf("姓名", "月份", "日期", "合计", "总计", "工号", "部门").any { c.contains(it) }
            }
            if (found.size >= 15 && (hasLabel || found.size >= 28)) {
                headerIdx = idx; dayCols = found
                totalCol = row.indexOfFirst { c ->
                    listOf("合计", "总计", "总工时", "小计").any { c.contains(it) }
                }
                break
            }
        }
        val firstDayCol: Int
        val startIdx: Int
        if (headerIdx >= 0) {
            firstDayCol = dayCols.values.min()
            startIdx = headerIdx + 1
            if (totalCol < 0) totalCol = (dayCols.values.max() + 1)
        } else {
            // 无表头：按 姓名列数 1~3 猜偏移，选数字最密的一档
            var bestOffset = 1; var bestScore = -1
            for (offset in 1..3) {
                var score = 0
                for (row in raw.take(60)) {
                    if (row.size <= offset + 20) continue
                    if (row.take(offset).any { it.isNotBlank() && parseHours(it) == null }) score += 2
                    score += (0..30).count { d -> parseHours(row.getOrNull(offset + d)) != null }
                }
                if (score > bestScore) { bestScore = score; bestOffset = offset }
            }
            firstDayCol = bestOffset
            dayCols = (1..31).associateWith { bestOffset + it - 1 }
            totalCol = bestOffset + 31
            startIdx = 0
        }

        val markerWords = listOf("合计", "总计", "小计", "平均", "备注", "说明", "制表", "审核", "批准", "汇总")
        val rows = mutableListOf<ImportedRow>()
        var lastLabelCells: List<String> = emptyList()
        for (i in startIdx until raw.size) {
            val row = raw[i]
            var labelCells = row.take(firstDayCol).map { it.trim() }.filter { it.isNotBlank() }
            val days = dayCols.mapValues { (_, col) -> parseHours(row.getOrNull(col)) }
            val total = parseHours(row.getOrNull(totalCol))
            if (days.values.all { it == null } && total == null) continue // 空行/星期行/标记行
            if (labelCells.isEmpty()) {
                // 合并单元格姓名只在首行有值，后续行沿用
                if (lastLabelCells.isEmpty()) continue
                labelCells = lastLabelCells
            }
            if (labelCells.any { c -> markerWords.any { c.contains(it) } }) continue
            if (labelCells.any { it.contains("工时表") }) continue
            lastLabelCells = labelCells
            rows.add(ImportedRow(labelCells.joinToString(" · "), labelCells, days, total))
        }
        if (rows.isEmpty())
            throw IllegalArgumentException("没识别到工时行，请确认是横向工时表（姓名 + 1~31日 + 合计）")
        return ImportedTable(rows, detectMonth(raw), sourceName)
    }

    /** 按姓名找行：先精确（某格与姓名完全相同），再包含模糊；返回候选行下标 */
    fun matchByName(table: ImportedTable, myName: String): List<Int> {
        val name = myName.replace(" ", "").replace("　", "").trim()
        if (name.isEmpty()) return emptyList()
        fun norm(s: String) = s.replace(" ", "").replace("　", "").trim()
        val exact = table.rows.indices.filter { i ->
            table.rows[i].labelCells.any { norm(it) == name }
        }
        if (exact.isNotEmpty()) return exact
        return table.rows.indices.filter { i ->
            table.rows[i].labelCells.any { c ->
                val n = norm(c)
                n.length >= 2 && (n.contains(name) || name.contains(n))
            }
        }
    }
}

private data class DayCmp(val day: Int, val ledger: Double?, val tableVal: Double?,
                          val diff: Double, val consistent: Boolean, val singleSide: String?,
                          val onlyRest: Boolean = false)

fun fmtHours(v: Double?): String {
    if (v == null) return "—"
    var t = "%.2f".format(v)
    if (t.contains(".")) { while (t.endsWith("0")) t = t.dropLast(1); if (t.endsWith(".")) t = t.dropLast(1) }
    return if (t == "-0") "0" else t
}

fun fmtSignedHours(v: Double): String =
    (if (v > 0.005) "+" else "") + fmtHours(v)

// ---------- 比对界面 ----------
@Composable
fun CompareDialog(
    store: Store,
    table: ImportedTable,
    initialMonth: YearMonth,
    onDismiss: () -> Unit,
    onReimport: () -> Unit
) {
    val candidates = remember(table, store.myName) { TableImport.matchByName(table, store.myName) }
    val remembered = remember(table) { table.rows.indexOfFirst { it.label == store.lastCompareRow } }
    var selected by remember(table) {
        mutableStateOf(when {
            candidates.size == 1 -> candidates[0]
            candidates.isEmpty() && remembered >= 0 -> remembered
            else -> -1
        })
    }
    var picking by remember(table) { mutableStateOf(selected < 0) }
    var monthStr by remember(table) { mutableStateOf((table.month ?: initialMonth).toString()) }
    val month = try { YearMonth.parse(monthStr) } catch (e: Exception) { initialMonth }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White,
            modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.92f)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (picking || selected !in table.rows.indices) {
                    Text("选择你的那一行", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text(when {
                        candidates.size > 1 -> "按姓名匹配到 ${candidates.size} 行，请点选你那一行"
                        store.myName.isNotBlank() -> "没按姓名找到你的行，请手动点选（也可在设置里改「我的姓名」）"
                        else -> "点选你那一行（在设置里填「我的姓名」后，下次自动定位）"
                    }, color = SubInk, fontSize = 13.sp)
                    Text("${table.sourceName} · 共 ${table.rows.size} 行，只比对不改数据",
                        color = SubInk, fontSize = 12.sp)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(table.rows) { i, r ->
                            val isCandidate = i in candidates
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(if (isCandidate) Color(0xFFE3F2EC) else Color(0xFFF4F7F2))
                                .clickable {
                                    selected = i; picking = false
                                    store.applyLastCompareRow(r.label)
                                }.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(r.label, color = Ink, fontSize = 16.sp,
                                        fontWeight = if (isCandidate) FontWeight.Bold else FontWeight.Normal)
                                    Text("合计 ${fmtHours(r.total ?: r.days.values.filterNotNull().sum())} 小时 · " +
                                        "${r.days.values.count { it != null }} 天有数",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                if (isCandidate) Text("姓名匹配", color = BrandGreen, fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold)
                                else if (i == remembered) Text("上次选择", color = SubInk, fontSize = 12.sp)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = onReimport, Modifier.weight(1f)) { Text("重新导入") }
                        OutlinedButton(onClick = onDismiss, Modifier.weight(1f)) { Text("关闭") }
                    }
                } else {
                    val row = table.rows[selected]
                    val monthRecsByDay = store.records
                        .filter { YearMonth.from(it.date) == month }
                        .groupBy { it.date.dayOfMonth }
                    val ledgerByDay = monthRecsByDay
                        .mapValues { (_, recs) -> recs.sumOf { it.workMinutes } / 60.0 }
                    val days = (1..month.lengthOfMonth()).map { d ->
                        val ledger = ledgerByDay[d]
                        val tv = row.days[d]
                        val onlyRest = monthRecsByDay[d]?.all { it.isRestDay } == true
                        val diff = (ledger ?: 0.0) - (tv ?: 0.0)
                        // 休息日账本为 0：表为空/「休」/0 都算一致；表有工时才算差异
                        val single = when {
                            onlyRest && tv != null && tv > 0.005 -> "休息·表有"
                            !onlyRest && ledger != null && tv == null && ledger > 0.005 -> "账本有·表无"
                            ledger == null && tv != null && tv > 0.005 -> "表有·账本无"
                            else -> null
                        }
                        DayCmp(d, ledger, tv, diff, abs(diff) <= 0.011 && single == null, single, onlyRest)
                    }
                    val diffDays = days.count { !it.consistent }
                    val ledgerTotal = ledgerByDay.values.sum()
                    val tableDaysSum = days.sumOf { it.tableVal ?: 0.0 }
                    val tableTotal = row.total ?: tableDaysSum
                    val totalDiff = ledgerTotal - tableTotal
                    val weekNames = listOf("一", "二", "三", "四", "五", "六", "日")

                    Text("工时比对", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text(row.label, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { monthStr = month.minusMonths(1).toString() }) { Text("‹ 上月") }
                        Text("${month.year}年${month.monthValue}月", color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold)
                        TextButton(onClick = { monthStr = month.plusMonths(1).toString() }) { Text("下月 ›") }
                    }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(if (diffDays == 0) Color(0xFFE3F2EC) else Color(0xFFFDECEA))
                        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (diffDays == 0) {
                            Text("全部一致 ✓", color = BrandGreen, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Text("差异 $diffDays 天 · 总误差 ${fmtSignedHours(totalDiff)} 小时（账本−表）",
                                color = DangerRed, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        }
                        Text("账本合计 ${fmtHours(ledgerTotal)} 小时 · 表合计 ${fmtHours(tableTotal)} 小时" +
                            (if (row.total != null && abs(row.total - tableDaysSum) > 0.011)
                                "（表逐日和 ${fmtHours(tableDaysSum)}，与合计列差 ${fmtSignedHours(tableDaysSum - row.total)}）"
                             else ""),
                            color = Ink, fontSize = 13.sp)
                        Text("只比对，不改账本数据", color = SubInk, fontSize = 12.sp)
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                        Text("日期", Modifier.weight(1.2f), color = SubInk, fontSize = 12.sp)
                        Text("账本", Modifier.weight(1f), color = SubInk, fontSize = 12.sp)
                        Text("表", Modifier.weight(1f), color = SubInk, fontSize = 12.sp)
                        Text("误差", Modifier.weight(1.3f), color = SubInk, fontSize = 12.sp)
                    }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(days) { _, dc ->
                            val date = month.atDay(dc.day)
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(when {
                                    !dc.consistent -> Color(0xFFFDECEA)
                                    dc.ledger == null && dc.tableVal == null -> Color(0xFFF4F7F2)
                                    else -> Color(0xFFEAF3EE)
                                }).padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("${dc.day}日 周${weekNames[date.dayOfWeek.value - 1]}",
                                    Modifier.weight(1.2f),
                                    color = if (dc.consistent) Ink else DangerRed,
                                    fontWeight = if (dc.consistent) FontWeight.Normal else FontWeight.Bold,
                                    fontSize = 14.sp)
                                Text(if (dc.onlyRest) "休" else fmtHours(dc.ledger), Modifier.weight(1f),
                                    color = if (dc.onlyRest) Color(0xFFB7791F) else Ink, fontSize = 14.sp,
                                    fontWeight = if (dc.onlyRest) FontWeight.Bold else FontWeight.Normal)
                                Text(fmtHours(dc.tableVal), Modifier.weight(1f), color = Ink, fontSize = 14.sp)
                                Text(when {
                                    dc.consistent -> "一致"
                                    dc.singleSide != null -> "${dc.singleSide} ${fmtSignedHours(dc.diff)}"
                                    else -> fmtSignedHours(dc.diff)
                                }, Modifier.weight(1.3f),
                                    color = if (dc.consistent) BrandGreen else DangerRed,
                                    fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { picking = true }, Modifier.weight(1f)) { Text("重选行") }
                        OutlinedButton(onClick = onReimport, Modifier.weight(1f)) { Text("重新导入") }
                        Button(onClick = onDismiss, Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) { Text("关闭") }
                    }
                }
            }
        }
    }
}
