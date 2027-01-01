package com.example.hourlywage

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

// ---------- 常量 ----------
const val APP_VERSION = "1.2.3"
// 休息日落库编码：08:00–08:01 休 1 分钟 = 工时 0。旧版安卓/iOS 不认识 isRestDay 字段时
// 忽略它也只会算出 0 工时/0 工资（iOS 上下班相同会按 24 小时算，所以不能存相同时间）。
const val REST_START_MINUTES = 8 * 60
const val REST_END_MINUTES = 8 * 60 + 1
const val REST_BREAK_MINUTES = 1
const val MAX_RATE = 10000.0 // 时薪/餐补上限（元），超过视为输入错误

// ---------- 数据模型（与 iOS 2.46 字段一致） ----------
data class WorkRecord(
    val id: String = UUID.randomUUID().toString(),
    val date: LocalDate,
    val startMinutes: Int,
    val endMinutes: Int,
    val breakMinutes: Int = 0,
    val rate: Double,
    val note: String = "",
    val mealCount: Int? = null,
    val mealRate: Double? = null,
    val mealLunch: Boolean? = null,
    val mealDinner: Boolean? = null,
    /** 休息日（1.2.3 新增）：工时 0，不计工资/餐补；备份里为可选字段，旧数据无此字段按普通记录 */
    val isRestDay: Boolean = false
) {
    // 上下班相同按 0 分钟在岗（不算 24 小时）；编辑器会拦截保存，这里兜底
    val spanMinutes: Int get() {
        if (isRestDay) return 0
        if (endMinutes == startMinutes) return 0
        var s = endMinutes - startMinutes; if (s < 0) s += 1440; return s
    }
    val workMinutes: Int get() = max(0, spanMinutes - breakMinutes)
    // 金额一律以“分”为整数计算/汇总，避免 Double 累加误差
    val workWageCents: Long get() = (workMinutes / 60.0 * rate * 100).roundToLong()
    val hasMealMarks: Boolean get() = mealLunch != null || mealDinner != null
    val meals: Int get() = if (isRestDay) 0 else if (hasMealMarks) (if (mealLunch == true) 1 else 0) + (if (mealDinner == true) 1 else 0) else max(0, mealCount ?: 0)
    val mealLabel: String get() = if (hasMealMarks) listOfNotNull(if (mealLunch == true) "中餐" else null, if (mealDinner == true) "晚餐" else null).joinToString("+") else "$meals 餐"
    val mealWageCents: Long get() = (meals * (mealRate ?: 0.0) * 100).roundToLong()
    val wageCents: Long get() = workWageCents + mealWageCents
    val workWage: Double get() = workWageCents / 100.0
    val mealWage: Double get() = mealWageCents / 100.0
    val wage: Double get() = wageCents / 100.0
    val startText: String get() = timeText(startMinutes)
    val endText: String get() = timeText(endMinutes)
    companion object {
        fun timeText(m: Int): String { val v = ((m % 1440) + 1440) % 1440; return "%02d:%02d".format(v / 60, v % 60) }
    }
}
fun moneyCents(cents: Long): String {
    val sign = if (cents < 0) "-" else ""
    val a = abs(cents)
    return "¥$sign${a / 100}.${"%02d".format(a % 100)}"
}
fun plainMoneyCents(cents: Long): String {
    val sign = if (cents < 0) "-" else ""
    val a = abs(cents)
    return "$sign${a / 100}.${"%02d".format(a % 100)}"
}
fun money(v: Double) = moneyCents((v * 100).roundToLong())
fun plainMoney(v: Double) = plainMoneyCents((v * 100).roundToLong())
/** 日历格子金额：四舍五入到整数（与 iOS shortMoney 一致，¥218.9 显示 ¥219） */
fun shortMoneyCents(cents: Long) = "¥${(cents / 100.0).roundToLong()}"
fun hoursText(minutes: Int): String {
    var t = "%.2f".format(minutes / 60.0)
    if (t.contains(".")) { while (t.endsWith("0")) t = t.dropLast(1); if (t.endsWith(".")) t = t.dropLast(1) }
    return t
}
/** 金额输入解析：只接受普通十进制（最多 2 位小数），拒绝 NaN/Infinity/科学计数法/负数/超大数 */
fun parseMoneyInput(text: String): Double? {
    val t = text.trim().replace("，", ".")
    if (!t.matches(Regex("""\d+(\.\d{1,2})?|\.\d{1,2}"""))) return null
    val v = t.toDoubleOrNull() ?: return null
    return if (v.isFinite() && v >= 0 && v <= MAX_RATE) v else null
}

// ---------- JSON（iOS 备份格式兼容：LocalBackupPayload + ISO8601 日期） ----------
object BackupJson {
    // iOS JSONEncoder .iso8601 不带小数秒；ISO_INSTANT 会带小数秒导致 iOS 解码失败，必须截到秒
    private val isoNoFraction: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    fun iso(instant: Instant): String = isoNoFraction.format(instant.truncatedTo(ChronoUnit.SECONDS))

    /** 兼容带/不带小数秒、带时区偏移、纯日期等写法 */
    fun parseInstant(text: String): Instant? {
        val t = text.trim()
        try { return Instant.parse(t) } catch (e: Exception) { }
        try { return OffsetDateTime.parse(t).toInstant() } catch (e: Exception) { }
        try { return LocalDateTime.parse(t).atZone(ZoneId.systemDefault()).toInstant() } catch (e: Exception) { }
        return null
    }

    fun recordToJson(r: WorkRecord): JSONObject {
        val o = JSONObject()
        o.put("id", r.id.uppercase())
        // iOS: date 为当天0点，ISO8601 编码（无小数秒）
        val instant = r.date.atStartOfDay(ZoneId.systemDefault()).toInstant()
        o.put("date", iso(instant))
        if (r.isRestDay) {
            // 规范化为 0 工时编码（见 REST_* 常量），并带可选字段 isRestDay；
            // 旧版/iOS 忽略该字段时仍是 0 工时、0 餐补，不会误算工资
            o.put("startMinutes", REST_START_MINUTES); o.put("endMinutes", REST_END_MINUTES)
            o.put("breakMinutes", REST_BREAK_MINUTES); o.put("rate", r.rate); o.put("note", r.note)
            o.put("mealCount", 0)
            r.mealRate?.let { o.put("mealRate", it) }
            o.put("mealLunch", false); o.put("mealDinner", false)
            o.put("isRestDay", true)
        } else {
            o.put("startMinutes", r.startMinutes); o.put("endMinutes", r.endMinutes)
            o.put("breakMinutes", r.breakMinutes); o.put("rate", r.rate); o.put("note", r.note)
            r.mealCount?.let { o.put("mealCount", it) }
            r.mealRate?.let { o.put("mealRate", it) }
            r.mealLunch?.let { o.put("mealLunch", it) }
            r.mealDinner?.let { o.put("mealDinner", it) }
            // 普通记录不写 isRestDay：旧数据/旧版/iOS 格式完全不变
        }
        return o
    }
    fun recordFromJson(o: JSONObject): WorkRecord? = try {
        val dateStr = o.getString("date")
        val date = parseInstant(dateStr)?.atZone(ZoneId.systemDefault())?.toLocalDate()
            ?: LocalDate.parse(dateStr.take(10))
        val start = o.getInt("startMinutes"); val end = o.getInt("endMinutes")
        val brk = o.optInt("breakMinutes", 0)
        val rate = o.getDouble("rate")
        val mealCount = if (o.has("mealCount") && !o.isNull("mealCount")) o.getInt("mealCount") else null
        val mealRate = if (o.has("mealRate") && !o.isNull("mealRate")) o.getDouble("mealRate") else null
        // 导入校验：非法数值整条跳过并计数，不静默落库
        require(start in 0..1439 && end in 0..1439) { "time" }
        require(brk in 0..1439) { "break" }
        require(rate.isFinite() && rate >= 0 && rate <= MAX_RATE) { "rate" }
        require(mealCount == null || mealCount in 0..10) { "mealCount" }
        require(mealRate == null || (mealRate.isFinite() && mealRate >= 0 && mealRate <= MAX_RATE)) { "mealRate" }
        // isRestDay 可选字段：旧备份/iOS 备份没有它，按普通记录；类型不对整条跳过
        val rest = if (o.has("isRestDay") && !o.isNull("isRestDay")) o.getBoolean("isRestDay") else false
        val rawId = o.optString("id", "")
        if (rest) {
            // 休息日统一规范化为 0 工时编码，餐补清零，避免任何版本误算
            WorkRecord(
                id = if (rawId.isBlank()) UUID.randomUUID().toString() else rawId,
                date = date,
                startMinutes = REST_START_MINUTES, endMinutes = REST_END_MINUTES,
                breakMinutes = REST_BREAK_MINUTES, rate = rate,
                note = o.optString("note", "").take(1000),
                mealCount = 0, mealRate = mealRate,
                mealLunch = false, mealDinner = false, isRestDay = true
            )
        } else {
            WorkRecord(
                id = if (rawId.isBlank()) UUID.randomUUID().toString() else rawId,
                date = date,
                startMinutes = start, endMinutes = end,
                breakMinutes = brk, rate = rate,
                note = o.optString("note", "").take(1000),
                mealCount = mealCount,
                mealRate = mealRate,
                mealLunch = if (o.has("mealLunch") && !o.isNull("mealLunch")) o.getBoolean("mealLunch") else null,
                mealDinner = if (o.has("mealDinner") && !o.isNull("mealDinner")) o.getBoolean("mealDinner") else null
            )
        }
    } catch (e: Exception) { null }

    fun export(records: List<WorkRecord>, rate: Double, listDays: Int, meal: Double): String {
        val arr = JSONArray(); records.forEach { arr.put(recordToJson(it)) }
        val o = JSONObject()
        o.put("records", arr); o.put("defaultRate", rate); o.put("listDays", listDays)
        o.put("savedAt", iso(Instant.now())) // 无小数秒，与 iOS .iso8601 一致
        o.put("mealAllowancePerMeal", meal)
        return o.toString(2)
    }
    data class ImportResult(
        val records: List<WorkRecord>, val rate: Double?, val listDays: Int?, val meal: Double?,
        val totalInFile: Int, val invalidCount: Int
    )
    fun import(text: String): ImportResult? {
        val t = text.trim()
        return try {
            if (t.startsWith("[")) {
                val arr = JSONArray(t)
                val parsed = (0 until arr.length()).map { recordFromJson(arr.getJSONObject(it)) }
                ImportResult(parsed.filterNotNull(), null, null, null, arr.length(), parsed.count { it == null })
            } else {
                val o = JSONObject(t); val arr = o.getJSONArray("records")
                // savedAt 兼容带/不带小数秒：能解析则解析，解析不了也不拒绝整份备份
                if (o.has("savedAt") && !o.isNull("savedAt")) parseInstant(o.optString("savedAt"))
                val parsed = (0 until arr.length()).map { recordFromJson(arr.getJSONObject(it)) }
                ImportResult(
                    parsed.filterNotNull(),
                    if (o.has("defaultRate") && !o.isNull("defaultRate")) o.getDouble("defaultRate") else null,
                    if (o.has("listDays") && !o.isNull("listDays")) o.getInt("listDays") else null,
                    if (o.has("mealAllowancePerMeal") && !o.isNull("mealAllowancePerMeal")) o.getDouble("mealAllowancePerMeal") else null,
                    arr.length(), parsed.count { it == null }
                )
            }
        } catch (e: Exception) { null }
    }
    fun csv(records: List<WorkRecord>): String {
        fun esc(s: String): String { val v = s.trim(); return if (v.contains(",") || v.contains("\"") || v.contains("\n")) "\"" + v.replace("\"", "\"\"") + "\"" else v }
        val lines = mutableListOf("日期,上班,下班,休息(分钟),工时(小时),时薪(元),工时工资(元),餐别,餐数,每餐餐补(元),餐补(元),当天合计(元),备注")
        records.forEach { r ->
            if (r.isRestDay) {
                lines.add(listOf(r.date.toString(), "休息", "休息", "0", "0",
                    plainMoney(r.rate), "0.00", "", "0", "0.00", "0.00", "0.00", esc(r.note)).joinToString(","))
                return@forEach
            }
            lines.add(listOf(r.date.toString(), r.startText, r.endText, r.breakMinutes.toString(), hoursText(r.workMinutes),
                plainMoney(r.rate), plainMoneyCents(r.workWageCents), if (r.meals > 0) r.mealLabel else "", r.meals.toString(),
                plainMoney(r.mealRate ?: 0.0), plainMoneyCents(r.mealWageCents), plainMoneyCents(r.wageCents), esc(r.note)).joinToString(","))
        }
        return "\uFEFF" + lines.joinToString("\r\n")
    }
    /** 横向工时表 CSV：一行一个月份，1日~31日填当天工时（小时），无记录/不存在日期留空，末列该月总工时；月份升序 */
    fun hoursTableCsv(records: List<WorkRecord>): String {
        val header = (listOf("月份") + (1..31).map { "${it}日" } + listOf("合计(小时)")).joinToString(",")
        val lines = mutableListOf(header)
        val byMonth = records.groupBy { YearMonth.from(it.date) }.entries.sortedBy { it.key }
        byMonth.forEach { (month, monthRecs) ->
            val recsByDay = monthRecs.groupBy { it.date.dayOfMonth }
            val cells = mutableListOf(month.toString())
            for (day in 1..31) {
                val dayRecs = if (day <= month.lengthOfMonth()) recsByDay[day] else null
                val minutes = dayRecs?.sumOf { it.workMinutes }
                // 只有休息记录的那天填「休」（不进合计）；有工时填工时；无记录留空
                cells.add(when {
                    dayRecs == null -> ""
                    minutes != null && minutes > 0 -> hoursText(minutes)
                    dayRecs.all { it.isRestDay } -> "休"
                    else -> hoursText(minutes ?: 0)
                })
            }
            cells.add(hoursText(monthRecs.sumOf { it.workMinutes }))
            lines.add(cells.joinToString(","))
        }
        return "\uFEFF" + lines.joinToString("\r\n")
    }
}

/**
 * 横向工时表图片（PNG）：内容与 hoursTableCsv 一致——列 月份/1日~31日/合计(小时)，
 * 一行一个月份（升序），每天工时填对应日列（同日多条相加），无记录留空、
 * 不存在日期灰底，末列该月总工时。横向宽图高清渲染，31 列全显示不截断。
 */
object HoursTableImage {
    private const val PAD = 48f
    private const val MONTH_W = 216f
    private const val DAY_W = 94f
    private const val TOTAL_W = 188f
    private const val HEADER_H = 88f
    private const val ROW_H = 78f
    private const val TITLE_H = 176f
    private const val FOOTER_H = 72f

    /** scope 为 "ALL" 或 yyyy-MM；无数据返回 null */
    fun render(records: List<WorkRecord>, scope: String): Bitmap? {
        val byMonth = records.groupBy { YearMonth.from(it.date) }.entries.sortedBy { it.key }
        if (byMonth.isEmpty()) return null

        val tableW = MONTH_W + DAY_W * 31 + TOTAL_W
        val width = (PAD * 2 + tableW).toInt()
        val height = (TITLE_H + HEADER_H + ROW_H * byMonth.size + FOOTER_H + PAD).toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFFFFFFFF.toInt())

        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.6f; color = 0xFFD5E2DC.toInt()
        }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER; color = 0xFF17302B.toInt()
        }

        // 标题：含年月/工时表；副标题注明单位与范围
        val first = byMonth.first().key; val last = byMonth.last().key
        val title = if (scope == "ALL") "工时表（全部月份）"
                    else "${first.year}年${first.monthValue}月 工时表"
        val subtitle = if (scope == "ALL" && first != last)
            "${first.year}年${first.monthValue}月 – ${last.year}年${last.monthValue}月 · 共 ${byMonth.size} 个月 · 单位：小时"
            else "单位：小时"
        text.textAlign = Paint.Align.LEFT
        text.typeface = Typeface.DEFAULT_BOLD; text.textSize = 58f; text.color = 0xFF0E3B33.toInt()
        canvas.drawText(title, PAD, PAD + 58f, text)
        text.typeface = Typeface.DEFAULT; text.textSize = 32f; text.color = 0xFF6B7F7A.toInt()
        canvas.drawText(subtitle, PAD, PAD + 58f + 52f, text)

        val left = PAD
        val top = TITLE_H
        val colX = FloatArray(34) // 34 条竖线：月份列 + 31 日列 + 合计列
        colX[0] = left; colX[1] = left + MONTH_W
        for (d in 1..31) colX[1 + d] = left + MONTH_W + DAY_W * d
        colX[33] = left + tableW

        fun cellText(s: String, cx: Float, rowTop: Float, rowH: Float) {
            val baseline = rowTop + rowH / 2f - (text.descent() + text.ascent()) / 2f
            canvas.drawText(s, cx, baseline, text)
        }
        fun fillCell(col: Int, rowTop: Float, rowH: Float, color: Int) {
            fill.color = color
            canvas.drawRect(RectF(colX[col], rowTop, colX[col + 1], rowTop + rowH), fill)
        }

        // 表头：深绿底白字
        fill.color = 0xFF0E3B33.toInt()
        canvas.drawRect(RectF(left, top, left + tableW, top + HEADER_H), fill)
        text.textAlign = Paint.Align.CENTER
        text.typeface = Typeface.DEFAULT_BOLD; text.color = 0xFFFFFFFF.toInt(); text.textSize = 34f
        cellText("月份", (colX[0] + colX[1]) / 2f, top, HEADER_H)
        for (d in 1..31) cellText("${d}日", (colX[d] + colX[d + 1]) / 2f, top, HEADER_H)
        text.textSize = 32f
        cellText("合计(小时)", (colX[32] + colX[33]) / 2f, top, HEADER_H)

        // 数据行
        byMonth.forEachIndexed { i, (month, monthRecs) ->
            val rowTop = top + HEADER_H + ROW_H * i
            val recsByDay = monthRecs.groupBy { it.date.dayOfMonth }
            val minutesByDay = recsByDay.mapValues { (_, recs) -> recs.sumOf { it.workMinutes } }
            if (i % 2 == 1) { // 隔行浅底，方便横向对比
                fill.color = 0xFFF2F7F4.toInt()
                canvas.drawRect(RectF(left, rowTop, left + tableW, rowTop + ROW_H), fill)
            }
            for (d in 1..31) {
                when {
                    d > month.lengthOfMonth() -> fillCell(d, rowTop, ROW_H, 0xFFE8ECEA.toInt()) // 不存在日期灰底
                    month.atDay(d).dayOfWeek.value >= 6 -> fillCell(d, rowTop, ROW_H, 0xFFEAF3EE.toInt()) // 周末浅绿
                }
            }
            fillCell(32, rowTop, ROW_H, 0xFFDDF0E6.toInt()) // 合计列突出
            text.typeface = Typeface.DEFAULT_BOLD; text.textSize = 33f; text.color = 0xFF17302B.toInt()
            cellText("${month.year}年${month.monthValue}月", (colX[0] + colX[1]) / 2f, rowTop, ROW_H)
            text.typeface = Typeface.DEFAULT; text.textSize = 34f
            for (d in 1..31) {
                val dayRecs = if (d <= month.lengthOfMonth()) recsByDay[d] else null
                val minutes = if (d <= month.lengthOfMonth()) minutesByDay[d] else null
                when {
                    dayRecs == null -> { }
                    minutes != null && minutes > 0 -> cellText(hoursText(minutes), (colX[d] + colX[d + 1]) / 2f, rowTop, ROW_H)
                    dayRecs.all { it.isRestDay } -> {
                        // 只有休息记录：填「休」，不进合计
                        text.typeface = Typeface.DEFAULT_BOLD; text.color = 0xFFB7791F.toInt()
                        cellText("休", (colX[d] + colX[d + 1]) / 2f, rowTop, ROW_H)
                        text.typeface = Typeface.DEFAULT; text.color = 0xFF17302B.toInt()
                    }
                    minutes != null -> cellText(hoursText(minutes), (colX[d] + colX[d + 1]) / 2f, rowTop, ROW_H)
                }
            }
            text.typeface = Typeface.DEFAULT_BOLD; text.textSize = 38f; text.color = 0xFF0E7C6B.toInt()
            cellText(hoursText(monthRecs.sumOf { it.workMinutes }), (colX[32] + colX[33]) / 2f, rowTop, ROW_H)
        }

        // 网格线
        val tableBottom = top + HEADER_H + ROW_H * byMonth.size
        for (x in colX) canvas.drawLine(x, top, x, tableBottom, line)
        for (i in 0..byMonth.size + 1) {
            val y = if (i == 0) top else top + HEADER_H + ROW_H * (i - 1)
            canvas.drawLine(left, y, left + tableW, y, line)
        }
        line.strokeWidth = 3f; line.color = 0xFF0E3B33.toInt()
        canvas.drawRect(RectF(left, top, left + tableW, tableBottom), line)

        // 页脚
        text.textAlign = Paint.Align.LEFT
        text.typeface = Typeface.DEFAULT; text.textSize = 28f; text.color = 0xFF6B7F7A.toInt()
        canvas.drawText(
            "工时账本 · 导出于 " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
            PAD, tableBottom + 48f, text)
        return bitmap
    }

    /** 渲染并经系统分享发出 PNG（发微信等）；无数据或失败返回提示文案，成功返回 null */
    fun share(ctx: Context, records: List<WorkRecord>, scope: String): String? {
        val bitmap = try { render(records, scope) } catch (e: Exception) { null }
            ?: return if (records.isEmpty()) "所选范围还没有记录" else "图片生成失败"
        return try {
            val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, if (scope == "ALL") "工时表_全部.png" else "工时表_$scope.png")
            val ok = FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!ok) return "图片生成失败"
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, "分享工时表图片"))
            null
        } catch (e: Exception) { "图片分享失败" }
        finally { bitmap.recycle() }
    }

    /**
     * 直接保存 PNG 到系统相册（Pictures/工时账本），返回提示文案（成功/失败都给）。
     * Android 10+ 走 MediaStore 免存储权限；Android 8/9 调用前须已拿到
     * WRITE_EXTERNAL_STORAGE（Manifest 已限 maxSdk 28）。无记录不生成空图。
     */
    fun saveToGallery(ctx: Context, records: List<WorkRecord>, scope: String): String {
        val bitmap = try { render(records, scope) } catch (e: Exception) { null }
            ?: return if (records.isEmpty()) "所选范围还没有记录" else "图片生成失败"
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val name = (if (scope == "ALL") "工时表_全部" else "工时表_$scope") + "_$stamp.png"
        val resolver = ctx.contentResolver
        var uri: Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/工时账本")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "工时账本")
                    if (!dir.exists()) dir.mkdirs()
                    @Suppress("DEPRECATION")
                    put(MediaStore.Images.Media.DATA, File(dir, name).absolutePath)
                }
            }
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return "保存到相册失败"
            val ok = resolver.openOutputStream(uri)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } ?: false
            if (!ok) {
                resolver.delete(uri, null, null)
                return "保存到相册失败"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            "已保存到相册（Pictures/工时账本）"
        } catch (e: Exception) {
            uri?.let { try { resolver.delete(it, null, null) } catch (ignored: Exception) {} }
            "保存到相册失败"
        } finally { bitmap.recycle() }
    }
}

// ---------- 存储 ----------
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("hourly", Context.MODE_PRIVATE)
    /** 本地数据损坏提示（不静默丢数据）：原始损坏数据保留在 prefs 并可导出 */
    var corruptWarning by mutableStateOf<String?>(null); private set
    var corruptRaw: String? = null; private set
    var records: List<WorkRecord> by mutableStateOf(loadRecords()); private set
    var defaultRate: Double by mutableStateOf(loadDouble("rate", 26.0)); private set
    var mealPerMeal: Double by mutableStateOf(loadDouble("meal", 9.0)); private set
    var listDays: Int by mutableStateOf(try { prefs.getInt("listDays", 3) } catch (e: Exception) { 3 }); private set
    /** 我的姓名：导入工时表比对时自动定位自己那一行 */
    var myName: String by mutableStateOf(try { prefs.getString("myName", "") ?: "" } catch (e: Exception) { "" }); private set
    /** 上次比对选中的行标签，下次导入优先沿用（姓名匹配优先于它） */
    var lastCompareRow: String by mutableStateOf(try { prefs.getString("lastCompareRow", "") ?: "" } catch (e: Exception) { "" }); private set

    /** Double 精度存储（Long bits）；兼容旧版 Float，写入时同步旧键方便降级 */
    private fun loadDouble(key: String, def: Double): Double {
        val v = try {
            if (prefs.contains(key + "_d")) Double.fromBits(prefs.getLong(key + "_d", def.toRawBits()))
            else prefs.getFloat(key, def.toFloat()).toDouble()
        } catch (e: Exception) { def }
        return if (v.isFinite() && v >= 0 && v <= MAX_RATE) v else def
    }
    private fun saveDouble(key: String, v: Double) {
        prefs.edit().putLong(key + "_d", v.toRawBits()).putFloat(key, v.toFloat()).apply()
    }

    private fun preserveCorrupt(raw: String) {
        corruptRaw = raw
        try {
            if (prefs.getString("records_corrupt", null) != raw) {
                prefs.edit().putString("records_corrupt", raw)
                    .putLong("records_corrupt_at", System.currentTimeMillis()).apply()
            }
        } catch (e: Exception) { }
    }

    private fun loadRecords(): List<WorkRecord> {
        val raw = try { prefs.getString("records", null) } catch (e: Exception) { null }
        if (raw.isNullOrBlank()) return emptyList()
        val res = BackupJson.import(raw)
        if (res != null && res.invalidCount == 0) {
            return res.records.distinctBy { it.id.lowercase() }
        }
        // 损坏或部分损坏：先保留原始数据，绝不静默丢弃
        preserveCorrupt(raw)
        if (res != null && res.records.isNotEmpty()) {
            val kept = res.records.distinctBy { it.id.lowercase() }
            corruptWarning = "本地数据有 ${res.invalidCount} 条损坏，已保留原始数据，其余 ${kept.size} 条正常载入。可先导出损坏数据留底。"
            return kept
        }
        // 整份损坏：尝试上一次自动备份恢复
        val prev = try { prefs.getString("records_prev", null) } catch (e: Exception) { null }
        val prevRes = prev?.let { BackupJson.import(it) }
        if (prev != null && prevRes != null && prevRes.records.isNotEmpty()) {
            val kept = prevRes.records.distinctBy { it.id.lowercase() }
            try { prefs.edit().putString("records", prev).apply() } catch (e: Exception) { }
            corruptWarning = "本地数据损坏，已从上一次自动备份恢复 ${kept.size} 条；损坏的原始数据已另行保留，可导出查看。"
            return kept
        }
        corruptWarning = "本地数据损坏且没有可用备份。原始数据已保留（可导出留底），当前按空账本打开；建议先导出损坏数据，再记新账。"
        return emptyList()
    }
    fun dismissCorruptWarning() { corruptWarning = null }

    private fun save() {
        val editor = prefs.edit()
        // 滚动保留上一份完好数据，损坏时可恢复
        try {
            val prev = prefs.getString("records", null)
            if (!prev.isNullOrBlank() && BackupJson.import(prev)?.invalidCount == 0) {
                editor.putString("records_prev", prev)
            }
        } catch (e: Exception) { }
        editor.putString("records", BackupJson.export(records, defaultRate, listDays, mealPerMeal)).apply()
    }
    fun add(r: WorkRecord) { records = records + r; save() }
    fun update(r: WorkRecord) { records = if (records.any { it.id == r.id }) records.map { if (it.id == r.id) r else it } else records + r; save() }
    fun delete(r: WorkRecord) { records = records.filter { it.id != r.id }; save() }
    fun applyRate(v: Double) { defaultRate = v; saveDouble("rate", v) }
    fun applyMeal(v: Double) { mealPerMeal = v; saveDouble("meal", v) }
    fun applyListDays(v: Int) { listDays = v; prefs.edit().putInt("listDays", v).apply() }
    fun applyMyName(v: String) { myName = v.trim(); prefs.edit().putString("myName", myName).apply() }
    fun applyLastCompareRow(v: String) { lastCompareRow = v; prefs.edit().putString("lastCompareRow", v).apply() }

    data class ImportOutcome(val added: Int, val skipped: Int, val totalValid: Int, val invalid: Int)
    fun importMerge(text: String): ImportOutcome? {
        val res = BackupJson.import(text) ?: return null
        // 按 id 去重：与本机重复、以及备份文件内部重复，都只保留第一条
        val seen = records.map { it.id.lowercase() }.toMutableSet()
        val missing = mutableListOf<WorkRecord>()
        var skipped = 0
        for (r in res.records) {
            if (seen.add(r.id.lowercase())) missing.add(r) else skipped++
        }
        if (missing.isNotEmpty()) { records = records + missing; save() }
        res.rate?.takeIf { it.isFinite() && it > 0 && it <= MAX_RATE }?.let { applyRate(it) }
        res.listDays?.takeIf { it in listOf(0, 1, 3, 7) }?.let { applyListDays(it) }
        res.meal?.takeIf { it.isFinite() && it > 0 && it <= MAX_RATE }?.let { applyMeal(it) }
        return ImportOutcome(missing.size, skipped, res.records.size, res.invalidCount)
    }
}

// ---------- 主题色 ----------
val DeepGreen = Color(0xFF0E3B33); val BrandGreen = Color(0xFF0E7C6B); val LightGreen = Color(0xFFBFE0D8)
val Ink = Color(0xFF17302B); val SubInk = Color(0xFF6B7F7A); val DangerRed = Color(0xFFC0392B)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = Store(this)
        setContent { MaterialTheme { App(store) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(store: Store) {
    val ctx = LocalContext.current
    // 旋转/进程回收后保留界面与编辑状态
    var monthStr by rememberSaveable { mutableStateOf(YearMonth.now().toString()) }
    val month = try { YearMonth.parse(monthStr) } catch (e: Exception) { YearMonth.now() }
    var allMonths by rememberSaveable { mutableStateOf(false) }
    var selectedDayStr by rememberSaveable { mutableStateOf("") }
    val selectedDay = if (selectedDayStr.isBlank()) null else try { LocalDate.parse(selectedDayStr) } catch (e: Exception) { null }
    var editorId by rememberSaveable { mutableStateOf("") }
    var showEditor by rememberSaveable { mutableStateOf(false) }
    var editorSession by rememberSaveable { mutableStateOf(0L) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var settingsSession by rememberSaveable { mutableStateOf(0L) }
    var showMenu by remember { mutableStateOf(false) }
    var showMonthMenu by remember { mutableStateOf(false) }
    var showCsvPicker by rememberSaveable { mutableStateOf(false) }
    var csvScope by rememberSaveable { mutableStateOf("ALL") } // ALL 或 yyyy-MM
    var csvMode by rememberSaveable { mutableStateOf("DETAIL") } // DETAIL 明细 / TABLE 横向工时表 / IMAGE 工时表图片
    var showImageAction by rememberSaveable { mutableStateOf(false) } // 图片导出：保存到相册/分享 二选一
    var imageScope by rememberSaveable { mutableStateOf("ALL") } // 待导出图片的范围 ALL 或 yyyy-MM
    var compareTable by remember { mutableStateOf<ImportedTable?>(null) } // 导入待比对的工时表

    fun openNewEditor() { editorId = ""; editorSession++; showEditor = true }
    fun openEditEditor(r: WorkRecord) { editorId = r.id; editorSession++; showEditor = true }

    val summaryRecords = if (allMonths) store.records else store.records.filter { YearMonth.from(it.date) == month }
    val sorted = summaryRecords.sortedWith(compareByDescending<WorkRecord> { it.date }.thenBy { it.startMinutes })
    val groupsAll = sorted.groupBy { it.date }.entries.sortedByDescending { it.key }
    val groups = if (allMonths || store.listDays == 0) groupsAll else groupsAll.take(store.listDays)
    val totalWageCents = summaryRecords.sumOf { it.wageCents }
    val totalMinutes = summaryRecords.sumOf { it.workMinutes }
    val totalDays = summaryRecords.filter { !it.isRestDay }.map { it.date }.toSet().size
    val totalRestDays = summaryRecords.filter { it.isRestDay }.map { it.date }.toSet().size
    val totalMealCents = summaryRecords.sumOf { it.mealWageCents }
    val totalMeals = summaryRecords.sumOf { it.meals }
    val allMonthOptions = (store.records.map { YearMonth.from(it.date) }.toSet() + YearMonth.now()).sortedDescending()

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
    fun imageRecords(scope: String) = if (scope == "ALL") store.records
        else store.records.filter { YearMonth.from(it.date).toString() == scope }
    fun doSaveImageToGallery(scope: String) =
        toast(HoursTableImage.saveToGallery(ctx, imageRecords(scope), scope))
    // 仅 Android 8/9 保存到相册需运行时存储权限；10+ 不走这里
    val saveGalleryPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) doSaveImageToGallery(imageScope)
        else toast("未授权存储权限，无法保存到相册，可用「分享图片」保存")
    }
    fun saveImageToGallery(scope: String) {
        imageScope = scope
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED) doSaveImageToGallery(scope)
        else saveGalleryPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
    val exportBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) try {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(BackupJson.export(store.records, store.defaultRate, store.listDays, store.mealPerMeal).toByteArray()) }
            toast("备份已导出（${store.records.size} 条）")
        } catch (e: Exception) { toast("导出失败") }
    }
    val exportCorrupt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) try {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write((store.corruptRaw ?: "").toByteArray()) }
            toast("损坏数据已导出留底")
        } catch (e: Exception) { toast("导出失败") }
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri: Uri? ->
        if (uri != null) try {
            val recs = (if (csvScope == "ALL") store.records
                        else store.records.filter { YearMonth.from(it.date).toString() == csvScope })
                .sortedWith(compareByDescending<WorkRecord> { it.date }.thenBy { it.startMinutes })
            if (csvMode == "TABLE") {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(BackupJson.hoursTableCsv(recs).toByteArray()) }
                toast("工时表已导出（${recs.map { YearMonth.from(it.date) }.toSet().size} 个月）")
            } else {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(BackupJson.csv(recs).toByteArray()) }
                toast("CSV 已导出（${recs.size} 条）")
            }
        } catch (e: Exception) { toast("导出失败") }
    }
    val importBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) try {
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: ""
            val r = store.importMerge(text)
            toast(if (r == null) "备份文件格式无法识别"
                  else "导入完成：新增 ${r.added} 条，已存在跳过 ${r.skipped} 条" +
                       (if (r.invalid > 0) "，损坏跳过 ${r.invalid} 条" else "") + "（共 ${r.totalValid + r.invalid} 条）")
        } catch (e: Exception) { toast("导入失败") }
    }
    val importCompareFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) try {
            var displayName = "工时表"
            try {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
            } catch (e: Exception) { }
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
                val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(65536)
                var total = 0
                while (true) {
                    val n = input.read(chunk); if (n < 0) break
                    total += n
                    if (total > 20 * 1024 * 1024) throw IllegalArgumentException("文件太大（超过 20MB）")
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            } ?: throw IllegalArgumentException("文件读取失败")
            compareTable = TableImport.parse(bytes, displayName)
        } catch (e: IllegalArgumentException) { toast(e.message ?: "导入失败") }
        catch (e: Exception) { toast("导入失败，请确认是 Excel(.xlsx) 或 CSV 工时表") }
    }
    fun launchImportCompare() = importCompareFile.launch(arrayOf(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "text/csv", "text/comma-separated-values", "*/*"))
    fun backupName(): String = "工时账本备份-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + ".json"
    fun startCsv(scope: String) {
        csvScope = scope; showCsvPicker = false
        val count = if (scope == "ALL") store.records.size
                    else store.records.count { YearMonth.from(it.date).toString() == scope }
        if (count == 0) toast("所选范围还没有记录")
        else if (csvMode == "IMAGE") { imageScope = scope; showImageAction = true }
        else if (csvMode == "TABLE") exportCsv.launch(if (scope == "ALL") "工时表_全部.csv" else "工时表_$scope.csv")
        else exportCsv.launch(if (scope == "ALL") "工时工资_全部.csv" else "工时工资_$scope.csv")
    }

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFCDE8DF), Color(0xFFF4F7F2), Color(0xFFDCE9F2))))) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 28.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("工时账本", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Ink)
                        Text("小时工 · 按天结算", color = SubInk, fontSize = 13.sp)
                    }
                    IconBtn("⚙") { settingsSession++; showSettings = true }
                    Spacer(Modifier.width(10.dp))
                    Box {
                        IconBtn("···") { showMenu = true }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(text = { Text("导出明细 CSV（选月份）") }, onClick = { showMenu = false; csvMode = "DETAIL"; showCsvPicker = true })
                            DropdownMenuItem(text = { Text("导出工时表（横向，选月份）") }, onClick = { showMenu = false; csvMode = "TABLE"; showCsvPicker = true })
                            DropdownMenuItem(text = { Text("导出工时表图片（选月份）") }, onClick = { showMenu = false; csvMode = "IMAGE"; showCsvPicker = true })
                            DropdownMenuItem(text = { Text("导入工时表比对（Excel/CSV）") }, onClick = { showMenu = false; launchImportCompare() })
                            DropdownMenuItem(text = { Text("导出备份文件") }, onClick = { showMenu = false; exportBackup.launch(backupName()) })
                            DropdownMenuItem(text = { Text("导入备份文件") }, onClick = { showMenu = false; importBackup.launch(arrayOf("application/json", "*/*")) })
                            DropdownMenuItem(text = { Text("记一笔工时") }, onClick = { showMenu = false; openNewEditor() })
                        }
                    }
                }
            }
            store.corruptWarning?.let { warning ->
                item {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFFFDECEA)).padding(16.dp)) {
                        Text("⚠ 本地数据异常", fontWeight = FontWeight.Bold, color = DangerRed)
                        Text(warning, color = Ink, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { exportCorrupt.launch("工时账本损坏数据留底.txt") }) { Text("导出损坏数据") }
                            TextButton(onClick = { store.dismissCorruptWarning() }) { Text("知道了") }
                        }
                    }
                }
            }
            item {
                // 深绿汇总卡
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Brush.linearGradient(listOf(Color(0xFF174A40), DeepGreen))).padding(20.dp)) {
                    Text("HOURLY LEDGER", color = Color(0xFF9FC6BB), fontSize = 12.sp, letterSpacing = 2.sp)
                    Text("小时工工资计算", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.height(18.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                        Column(Modifier.weight(1f)) {
                            Text(if (allMonths) "全部工资" else "${month.monthValue} 月工资", color = Color(0xFFB9D8CF), fontSize = 13.sp)
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text("¥", color = Color.White, fontSize = 20.sp)
                                Text(plainMoneyCents(totalWageCents), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            StatLine("工时", "${hoursText(totalMinutes)} h")
                            StatLine("出勤", "$totalDays 天")
                            if (totalRestDays > 0) StatLine("休息", "$totalRestDays 天")
                            if (totalMeals > 0) StatLine("餐补", "${moneyCents(totalMealCents)} · $totalMeals 餐")
                        }
                    }
                }
            }
            item {
                CalendarCard(month, store.records, selectedDay,
                    onShift = { monthStr = month.plusMonths(it.toLong()).toString(); selectedDayStr = "" },
                    onToday = { monthStr = YearMonth.now().toString(); selectedDayStr = LocalDate.now().toString() },
                    onPick = { selectedDayStr = it.toString() })
            }
            item {
                Button(onClick = { openNewEditor() }, Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) {
                    Text("＋  记一笔工时", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("每日工资", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Spacer(Modifier.width(8.dp))
                    Text(if (allMonths) "全部月份" else if (store.listDays == 0) "全部" else "最近 ${store.listDays} 天", color = SubInk, fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    Box {
                        Text((if (allMonths) "全部" else "${month.year}年${month.monthValue}月") + " ▾", color = Ink, fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.85f)).clickable { showMonthMenu = true }.padding(horizontal = 14.dp, vertical = 8.dp))
                        DropdownMenu(expanded = showMonthMenu, onDismissRequest = { showMonthMenu = false }) {
                            DropdownMenuItem(text = { Text("全部月份汇总") }, onClick = { allMonths = true; showMonthMenu = false })
                            allMonthOptions.forEach { m ->
                                DropdownMenuItem(text = { Text("${m.year} 年 ${m.monthValue} 月") },
                                    onClick = { allMonths = false; monthStr = m.toString(); selectedDayStr = ""; showMonthMenu = false })
                            }
                        }
                    }
                }
            }
            if (groups.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White.copy(alpha = 0.85f)).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("还没有记录", fontWeight = FontWeight.Bold, color = Ink)
                        Text("填入今天的上下班时间，就能看到当天工资。", color = SubInk, fontSize = 13.sp)
                    }
                }
            }
            items(groups) { (date, recs) ->
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White.copy(alpha = 0.9f)).padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(dayLabel(date), fontWeight = FontWeight.Bold, color = Ink, fontSize = 16.sp)
                        if (date == LocalDate.now()) {
                            Spacer(Modifier.width(8.dp))
                            Text("今天", color = BrandGreen, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(LightGreen.copy(alpha = 0.6f)).padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                        Spacer(Modifier.weight(1f))
                        if (recs.all { it.isRestDay }) {
                            Text("休息日  ", color = Color(0xFFB7791F), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        } else {
                            Text("${hoursText(recs.sumOf { it.workMinutes })} 小时  ", color = SubInk, fontSize = 13.sp)
                        }
                        Text(moneyCents(recs.sumOf { it.wageCents }), color = BrandGreen, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    recs.forEach { r ->
                        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Color(0xFFE3EDE9))
                        Row(Modifier.fillMaxWidth().clickable { openEditEditor(r) }, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                if (r.isRestDay) {
                                    Text("休息日", fontWeight = FontWeight.SemiBold, color = Color(0xFFB7791F), fontSize = 16.sp)
                                    Text("工时 0 小时 · 不计工资/餐补", color = SubInk, fontSize = 13.sp)
                                } else {
                                    Row {
                                        Text("${r.startText}–${r.endText}", fontWeight = FontWeight.SemiBold, color = Ink, fontSize = 16.sp)
                                        if (r.breakMinutes > 0) Text("  休 ${r.breakMinutes} 分", color = SubInk, fontSize = 13.sp)
                                    }
                                    Text("${hoursText(r.workMinutes)} 小时 × ${money(r.rate)}/小时", color = SubInk, fontSize = 13.sp)
                                    if (r.meals > 0) Text("餐补 ${r.mealLabel} × ${money(r.mealRate ?: 0.0)} = ${moneyCents(r.mealWageCents)}", color = SubInk, fontSize = 13.sp)
                                }
                                if (r.note.isNotBlank()) Text("💬 ${r.note}", color = SubInk, fontSize = 13.sp)
                            }
                            Text(moneyCents(r.wageCents), color = BrandGreen, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        }
                    }
                }
            }
            item { Text("工时账本 · © 2026 史冬亮 · 安卓版 $APP_VERSION", color = SubInk, fontSize = 12.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        }
    }

    if (showCsvPicker) {
        AlertDialog(onDismissRequest = { showCsvPicker = false },
            title = { Text(when (csvMode) {
                "TABLE" -> "导出工时表（横向）：选择月份"
                "IMAGE" -> "导出工时表图片：选择月份"
                else -> "导出明细 CSV：选择月份"
            }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(if (csvMode != "DETAIL") "全部记录（${store.records.map { YearMonth.from(it.date) }.toSet().size} 个月）" else "全部记录（${store.records.size} 条）", color = Ink, fontSize = 16.sp,
                        modifier = Modifier.fillMaxWidth().clickable { startCsv("ALL") }.padding(vertical = 12.dp))
                    allMonthOptions.forEach { m ->
                        val monthRecs = store.records.filter { YearMonth.from(it.date) == m }
                        val countText = if (csvMode != "DETAIL") "${monthRecs.map { it.date }.toSet().size} 天" else "${monthRecs.size} 条"
                        Text("${m.year} 年 ${m.monthValue} 月（$countText）", color = Ink, fontSize = 16.sp,
                            modifier = Modifier.fillMaxWidth().clickable { startCsv(m.toString()) }.padding(vertical = 12.dp))
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showCsvPicker = false }) { Text("取消") } })
    }

    if (showImageAction) {
        AlertDialog(onDismissRequest = { showImageAction = false },
            title = { Text("导出工时表图片") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (imageScope == "ALL") "全部月份工时表图片" else "$imageScope 工时表图片",
                        color = SubInk, fontSize = 14.sp)
                    Button(onClick = { showImageAction = false; saveImageToGallery(imageScope) },
                        Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) {
                        Text("保存到相册", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = {
                        showImageAction = false
                        HoursTableImage.share(ctx, imageRecords(imageScope), imageScope)?.let { toast(it) }
                    }, Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(14.dp)) {
                        Text("分享图片", fontSize = 16.sp)
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showImageAction = false }) { Text("取消") } })
    }

    if (showEditor) {
        val existing = if (editorId.isBlank()) null else store.records.firstOrNull { it.id == editorId }
        key(editorSession) {
            EditorDialog(store, existing, selectedDay ?: LocalDate.now(),
                onDismiss = { showEditor = false },
                onSave = { r ->
                    if (existing == null) store.add(r) else store.update(r)
                    allMonths = false; monthStr = YearMonth.from(r.date).toString()
                    showEditor = false; toast("已保存")
                },
                onDelete = { r -> store.delete(r); showEditor = false; toast("已删除") })
        }
    }
    if (showSettings) {
        key(settingsSession) {
            SettingsDialog(store, onDismiss = { showSettings = false },
                onExportBackup = { exportBackup.launch(backupName()) },
                onImportBackup = { importBackup.launch(arrayOf("application/json", "*/*")) },
                onExportCsv = { showSettings = false; csvMode = "DETAIL"; showCsvPicker = true },
                onExportTableCsv = { showSettings = false; csvMode = "TABLE"; showCsvPicker = true },
                onExportTableImage = { showSettings = false; csvMode = "IMAGE"; showCsvPicker = true },
                onImportCompare = { showSettings = false; launchImportCompare() })
        }
    }
    compareTable?.let { table ->
        CompareDialog(store, table, month,
            onDismiss = { compareTable = null },
            onReimport = { compareTable = null; launchImportCompare() })
    }
}

fun dayLabel(d: LocalDate): String {
    val week = listOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")[d.dayOfWeek.value - 1]
    return "${d.monthValue}月${d.dayOfMonth}日 $week"
}

@Composable fun IconBtn(text: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.85f)).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Text(text, fontSize = 18.sp, color = Ink)
    }
}
@Composable fun StatLine(title: String, value: String) {
    Row { Text("$title  ", color = Color(0xFFB9D8CF), fontSize = 13.sp); Text(value, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun CalendarCard(month: YearMonth, records: List<WorkRecord>, selected: LocalDate?, onShift: (Int) -> Unit, onToday: () -> Unit, onPick: (LocalDate) -> Unit) {
    val byDay = records.filter { YearMonth.from(it.date) == month }.groupBy { it.date }
    val monthRecs = byDay.values.flatten()
    val totalMinutes = monthRecs.sumOf { it.workMinutes }
    val totalWageCents = monthRecs.sumOf { it.wageCents }
    val totalMealCents = monthRecs.sumOf { it.mealWageCents }
    val totalMeals = monthRecs.sumOf { it.meals }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = 0.88f)).padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${month.year} 年 ${month.monthValue} 月", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
            Spacer(Modifier.width(8.dp))
            Text("本月", color = BrandGreen, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(LightGreen.copy(alpha = 0.55f)).clickable { onToday() }.padding(horizontal = 10.dp, vertical = 3.dp))
            Spacer(Modifier.weight(1f))
            Text("‹", fontSize = 24.sp, color = Ink, modifier = Modifier.clickable { onShift(-1) }.padding(horizontal = 10.dp))
            Text("›", fontSize = 24.sp, color = Ink, modifier = Modifier.clickable { onShift(1) }.padding(horizontal = 10.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth()) {
            listOf("日", "一", "二", "三", "四", "五", "六").forEach {
                Text(it, Modifier.weight(1f), textAlign = TextAlign.Center, color = SubInk, fontSize = 13.sp)
            }
        }
        val first = month.atDay(1)
        val lead = first.dayOfWeek.value % 7 // 周日开头
        val cells = (0 until lead).map { null } + (1..month.lengthOfMonth()).map { month.atDay(it) }
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                week.forEach { day ->
                    if (day == null) Spacer(Modifier.weight(1f))
                    else {
                        val recs = byDay[day]
                        val isToday = day == LocalDate.now()
                        val onlyRest = recs != null && recs.all { it.isRestDay }
                        val bg = when { selected == day -> LightGreen; onlyRest -> Color(0xFFFFF0D6); recs != null -> Color(0xFFCFE6DF); else -> Color.Transparent }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(bg).clickable { onPick(day) }.padding(vertical = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (isToday) Box(Modifier.size(26.dp).clip(CircleShape).background(BrandGreen), contentAlignment = Alignment.Center) {
                                Text("${day.dayOfMonth}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            } else Text("${day.dayOfMonth}", color = if (recs != null) Ink else SubInk, fontWeight = if (recs != null) FontWeight.SemiBold else FontWeight.Normal, fontSize = 15.sp, modifier = Modifier.height(26.dp))
                            // 四舍五入到整数，与 iOS 一致（不再截断）；只有休息记录显示「休」
                            Text(when { recs == null -> " "; onlyRest -> "休"; else -> shortMoneyCents(recs.sumOf { it.wageCents }) },
                                color = if (onlyRest) Color(0xFFB7791F) else BrandGreen, fontSize = 11.sp,
                                fontWeight = if (onlyRest) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Color(0xFFE3EDE9))
        val workDays = monthRecs.filter { !it.isRestDay }.map { it.date }.toSet().size
        val restDays = monthRecs.filter { it.isRestDay }.map { it.date }.toSet().size
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("本月 ${hoursText(totalMinutes)} 小时 · 出勤 $workDays 天" +
                (if (restDays > 0) " · 休息 $restDays 天" else ""), color = SubInk, fontSize = 13.sp)
            if (totalMeals > 0) Text(" · 餐补 ${moneyCents(totalMealCents)} · $totalMeals 餐", color = SubInk, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(moneyCents(totalWageCents), color = BrandGreen, fontWeight = FontWeight.Bold)
        }
        selected?.let { day ->
            val recs = byDay[day]
            Spacer(Modifier.height(8.dp))
            val workRecs = recs?.filter { !it.isRestDay }
            Text(
                when {
                    recs == null -> "${day.monthValue}月${day.dayOfMonth}日 无记录，点「记一笔工时」添加"
                    workRecs.isNullOrEmpty() -> "${day.monthValue}月${day.dayOfMonth}日 休息日 · 工时 0 小时 · ${moneyCents(0)}"
                    else -> "${day.monthValue}月${day.dayOfMonth}日 ${workRecs.minOf { it.startText }}–${workRecs.maxOf { it.endText }} · ${hoursText(recs.sumOf { it.workMinutes })} 小时" +
                        (if (recs.any { it.isRestDay }) " · 含休息记录" else "") +
                        (if (recs.sumOf { it.mealWageCents } > 0) " · 餐补 ${moneyCents(recs.sumOf { it.mealWageCents })}" else "") + " · ${moneyCents(recs.sumOf { it.wageCents })}"
                },
                color = Ink, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorDialog(store: Store, existing: WorkRecord?, defaultDate: LocalDate, onDismiss: () -> Unit, onSave: (WorkRecord) -> Unit, onDelete: (WorkRecord) -> Unit) {
    // rememberSaveable：旋转/进程回收后编辑内容不丢
    var dateStr by rememberSaveable { mutableStateOf((existing?.date ?: defaultDate).toString()) }
    val date = try { LocalDate.parse(dateStr) } catch (e: Exception) { defaultDate }
    var restDay by rememberSaveable { mutableStateOf(existing?.isRestDay ?: false) }
    // 休息记录改回工时时给常用默认值，不带出休息的 0 工时编码时间
    var start by rememberSaveable { mutableStateOf(if (existing == null || existing.isRestDay) 8 * 60 else existing.startMinutes) }
    var end by rememberSaveable { mutableStateOf(if (existing == null || existing.isRestDay) 23 * 60 else existing.endMinutes) }
    var breakMin by rememberSaveable { mutableStateOf((if (existing == null || existing.isRestDay) 60 else existing.breakMinutes).toString()) }
    var rate by rememberSaveable { mutableStateOf(plainMoney(existing?.rate ?: store.defaultRate)) }
    var note by rememberSaveable { mutableStateOf(existing?.note ?: "") }
    var lunch by rememberSaveable { mutableStateOf(if (existing?.isRestDay == true) false else existing?.mealLunch ?: ((existing?.mealCount ?: 0) >= 1)) }
    var dinner by rememberSaveable { mutableStateOf(if (existing?.isRestDay == true) false else existing?.mealDinner ?: ((existing?.mealCount ?: 0) >= 2)) }
    var pick by rememberSaveable { mutableStateOf("") } // ""/date/start/end
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val mealRate = existing?.mealRate ?: store.mealPerMeal

    // ---- 校验：预览与落库共用同一组解析结果，不一致的兜底一律去掉 ----
    val span = if (end == start) 0 else { var s = end - start; if (s < 0) s += 1440; s }
    val breakParsed = breakMin.trim().toIntOrNull()
    val rateParsed = parseMoneyInput(rate)
    val errors = mutableListOf<String>()
    if (end == start) errors.add("上下班时间相同，不能按 24 小时计算，请修改下班时间")
    if (breakParsed == null) errors.add("休息时间请输入整数分钟")
    else if (breakParsed < 0 || breakParsed > 1440) errors.add("休息时间不合理（0–1440 分钟）")
    else if (span > 0 && breakParsed >= span) errors.add("休息时间不能大于或等于在岗时间（在岗 ${span} 分钟）")
    if (rateParsed == null) errors.add("时薪不合法：请输入 0–${MAX_RATE.toInt()} 的数字（最多 2 位小数）")
    val valid = restDay || errors.isEmpty()
    val preview = when {
        restDay -> WorkRecord(date = date, startMinutes = REST_START_MINUTES, endMinutes = REST_END_MINUTES,
            breakMinutes = REST_BREAK_MINUTES, rate = rateParsed ?: store.defaultRate,
            mealCount = 0, mealRate = mealRate, mealLunch = false, mealDinner = false, isRestDay = true)
        valid -> WorkRecord(date = date, startMinutes = start, endMinutes = end,
            breakMinutes = breakParsed!!, rate = rateParsed!!,
            mealRate = mealRate, mealLunch = lunch, mealDinner = dinner)
        else -> null
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (existing == null) "记一笔工时" else if (existing.isRestDay) "编辑休息日" else "编辑工时", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                Row(Modifier.fillMaxWidth().clickable { pick = "date" }.padding(vertical = 6.dp)) {
                    Text("日期", Modifier.weight(1f), color = Ink); Text(dayLabel(date), color = BrandGreen, fontWeight = FontWeight.SemiBold)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("休息日", color = Ink, fontWeight = FontWeight.SemiBold)
                        Text("这一天休息：工时 0，不计工资和餐补", color = SubInk, fontSize = 13.sp)
                    }
                    Switch(restDay, { restDay = it }, colors = SwitchDefaults.colors(checkedTrackColor = BrandGreen))
                }
                if (!restDay) {
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f).clickable { pick = "start" }) { Text("上班", color = SubInk, fontSize = 13.sp); Text(WorkRecord.timeText(start), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink) }
                    Column(Modifier.weight(1f).clickable { pick = "end" }) {
                        Text("下班", color = SubInk, fontSize = 13.sp)
                        Text(WorkRecord.timeText(end) + when { end == start -> " (与上班相同)"; end < start -> " (次日)"; else -> "" },
                            fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (end == start) DangerRed else Ink)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(breakMin, { breakMin = it.filter { c -> c.isDigit() }.take(4) }, label = { Text("休息(分钟)") }, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true,
                        isError = breakParsed == null || (span > 0 && (breakParsed ?: 0) >= span))
                    OutlinedTextField(rate, { rate = it }, label = { Text("时薪(元/小时)") }, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true,
                        isError = rateParsed == null)
                }
                Text("餐补（${money(mealRate)}/餐）", fontWeight = FontWeight.SemiBold, color = Ink)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("中餐", Modifier.weight(1f), color = Ink); Text(money(mealRate) + "  ", color = SubInk)
                    Switch(lunch, { lunch = it }, colors = SwitchDefaults.colors(checkedTrackColor = BrandGreen))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("晚餐", Modifier.weight(1f), color = Ink); Text(money(mealRate) + "  ", color = SubInk)
                    Switch(dinner, { dinner = it }, colors = SwitchDefaults.colors(checkedTrackColor = BrandGreen))
                }
                }
                OutlinedTextField(note, { note = it }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                if (preview != null && restDay) {
                    Text("休息日 · 工时 0 小时 · 合计 ${moneyCents(0)}", color = Color(0xFFB7791F), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                } else if (preview != null) {
                    Text("工时 ${hoursText(preview.workMinutes)} 小时 · 工时工资 ${moneyCents(preview.workWageCents)}" +
                        (if (preview.meals > 0) " · 餐补 ${preview.mealLabel} ${moneyCents(preview.mealWageCents)}" else "") +
                        " · 合计 ${moneyCents(preview.wageCents)}", color = BrandGreen, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                } else {
                    errors.forEach { Text("⚠ $it", color = DangerRed, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (existing != null) OutlinedButton(onClick = { confirmDelete = true }, Modifier.weight(1f)) { Text("删除", color = DangerRed) }
                    OutlinedButton(onClick = onDismiss, Modifier.weight(1f)) { Text("取消") }
                    Button(onClick = {
                        // 与预览同一组解析值落库；校验不过按钮已禁用，这里再兜底
                        if (restDay) onSave(WorkRecord(id = existing?.id ?: UUID.randomUUID().toString(), date = date,
                            startMinutes = REST_START_MINUTES, endMinutes = REST_END_MINUTES,
                            breakMinutes = REST_BREAK_MINUTES, rate = rateParsed ?: existing?.rate ?: store.defaultRate,
                            note = note.trim(), mealCount = 0, mealRate = mealRate,
                            mealLunch = false, mealDinner = false, isRestDay = true))
                        else if (valid) onSave(WorkRecord(id = existing?.id ?: UUID.randomUUID().toString(), date = date,
                            startMinutes = start, endMinutes = end,
                            breakMinutes = breakParsed!!, rate = rateParsed!!, note = note.trim(),
                            mealCount = preview!!.meals, mealRate = mealRate, mealLunch = lunch, mealDinner = dinner))
                    }, Modifier.weight(1f), enabled = valid,
                        colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) { Text("保存") }
                }
            }
        }
    }
    if (confirmDelete && existing != null) {
        AlertDialog(onDismissRequest = { confirmDelete = false },
            title = { Text("删除这条记录？") },
            text = { Text((if (existing.isRestDay) "${existing.date} 休息日 · ${moneyCents(0)}"
                           else "${existing.date} ${existing.startText}–${existing.endText} · ${moneyCents(existing.wageCents)}") + "\n删除后无法恢复。") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete(existing) }) { Text("删除", color = DangerRed) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } })
    }
    when (pick) {
        "date" -> {
            val state = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            DatePickerDialog(onDismissRequest = { pick = "" }, confirmButton = {
                TextButton(onClick = { state.selectedDateMillis?.let { dateStr = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }; pick = "" }) { Text("确定") }
            }, dismissButton = { TextButton(onClick = { pick = "" }) { Text("取消") } }) { DatePicker(state) }
        }
        "start", "end" -> {
            val cur = if (pick == "start") start else end
            val state = rememberTimePickerState(initialHour = cur / 60, initialMinute = cur % 60, is24Hour = true)
            AlertDialog(onDismissRequest = { pick = "" },
                confirmButton = { TextButton(onClick = { val v = state.hour * 60 + state.minute; if (pick == "start") start = v else end = v; pick = "" }) { Text("确定") } },
                dismissButton = { TextButton(onClick = { pick = "" }) { Text("取消") } },
                text = { TimePicker(state) })
        }
    }
}

@Composable
fun SettingsDialog(store: Store, onDismiss: () -> Unit, onExportBackup: () -> Unit, onImportBackup: () -> Unit, onExportCsv: () -> Unit, onExportTableCsv: () -> Unit, onExportTableImage: () -> Unit, onImportCompare: () -> Unit) {
    // 输入只改本地文本，失焦或点「完成」才校验落库，不再逐字写入
    var myName by rememberSaveable { mutableStateOf(store.myName) }
    var rate by rememberSaveable { mutableStateOf(plainMoney(store.defaultRate)) }
    var meal by rememberSaveable { mutableStateOf(plainMoney(store.mealPerMeal)) }
    var rateError by rememberSaveable { mutableStateOf("") }
    var mealError by rememberSaveable { mutableStateOf("") }
    fun commitRate(): Boolean {
        val v = parseMoneyInput(rate)
        return if (v == null || v <= 0) { rateError = "默认时薪不合法：请输入大于 0、最多 2 位小数的数字"; false }
        else { rateError = ""; rate = plainMoney(v); if (v != store.defaultRate) store.applyRate(v); true }
    }
    fun commitMeal(): Boolean {
        val v = parseMoneyInput(meal)
        return if (v == null) { mealError = "每餐餐补不合法：请输入 0–${MAX_RATE.toInt()}、最多 2 位小数的数字"; false }
        else { mealError = ""; meal = plainMoney(v); if (v != store.mealPerMeal) store.applyMeal(v); true }
    }
    Dialog(onDismissRequest = onDismiss) { // 点外面关闭 = 放弃未确认的输入
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("设置", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text("我的姓名", fontWeight = FontWeight.SemiBold, color = Ink)
                OutlinedTextField(myName, { myName = it }, label = { Text("我的姓名（导入工时表比对自动定位）") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        if (!it.isFocused && myName.trim() != store.myName) store.applyMyName(myName)
                    }, singleLine = true)
                Text("工资设置", fontWeight = FontWeight.SemiBold, color = Ink)
                OutlinedTextField(rate, { rate = it; rateError = "" }, label = { Text("默认时薪(元/小时)") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused && rate != plainMoney(store.defaultRate)) commitRate() },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true,
                    isError = rateError.isNotEmpty(),
                    supportingText = { if (rateError.isNotEmpty()) Text(rateError, color = DangerRed) })
                OutlinedTextField(meal, { meal = it; mealError = "" }, label = { Text("每餐餐补(元/餐)") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused && meal != plainMoney(store.mealPerMeal)) commitMeal() },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true,
                    isError = mealError.isNotEmpty(),
                    supportingText = { if (mealError.isNotEmpty()) Text(mealError, color = DangerRed) })
                Text("记工时勾选中餐/晚餐（默认 9 元/餐）。输入后移开焦点或点「完成」才保存。", color = SubInk, fontSize = 13.sp)
                Text("每日列表显示", fontWeight = FontWeight.SemiBold, color = Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "最近1天", 3 to "最近3天", 7 to "最近7天", 0 to "全部").forEach { (v, label) ->
                        FilterChip(selected = store.listDays == v, onClick = { store.applyListDays(v) }, label = { Text(label) })
                    }
                }
                Text("数据（${store.records.size} 条记录）", fontWeight = FontWeight.SemiBold, color = Ink)
                OutlinedButton(onClick = onExportBackup, Modifier.fillMaxWidth()) { Text("导出备份文件") }
                OutlinedButton(onClick = onImportBackup, Modifier.fillMaxWidth()) { Text("导入备份文件") }
                OutlinedButton(onClick = onExportCsv, Modifier.fillMaxWidth()) { Text("导出明细 CSV（选月份）") }
                OutlinedButton(onClick = onExportTableCsv, Modifier.fillMaxWidth()) { Text("导出工时表（横向，选月份）") }
                OutlinedButton(onClick = onExportTableImage, Modifier.fillMaxWidth()) { Text("导出工时表图片（选月份）") }
                OutlinedButton(onClick = onImportCompare, Modifier.fillMaxWidth()) { Text("导入工时表比对（Excel/CSV）") }
                Text("备份 JSON 与 iOS 版格式一致，可互导；休息日用可选字段保存，旧版/iOS 导入按 0 工时。导入按 id 去重合并，不覆盖已有记录。", color = SubInk, fontSize = 12.sp)
                Text("工时账本安卓版 $APP_VERSION · © 2026 史冬亮", color = SubInk, fontSize = 12.sp)
                Button(onClick = {
                    if (myName.trim() != store.myName) store.applyMyName(myName)
                    if (commitRate() && commitMeal()) onDismiss()
                }, Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) { Text("完成") }
            }
        }
    }
}
