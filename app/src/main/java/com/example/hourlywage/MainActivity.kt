package com.example.hourlywage

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import java.util.UUID
import kotlin.math.max
import kotlin.math.round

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
    val mealDinner: Boolean? = null
) {
    val spanMinutes: Int get() { var s = endMinutes - startMinutes; if (s <= 0) s += 1440; return s }
    val workMinutes: Int get() = max(0, spanMinutes - breakMinutes)
    val workWage: Double get() = round2(workMinutes / 60.0 * rate)
    val hasMealMarks: Boolean get() = mealLunch != null || mealDinner != null
    val meals: Int get() = if (hasMealMarks) (if (mealLunch == true) 1 else 0) + (if (mealDinner == true) 1 else 0) else max(0, mealCount ?: 0)
    val mealLabel: String get() = if (hasMealMarks) listOfNotNull(if (mealLunch == true) "中餐" else null, if (mealDinner == true) "晚餐" else null).joinToString("+") else "$meals 餐"
    val mealWage: Double get() = round2(meals * (mealRate ?: 0.0))
    val wage: Double get() = round2(workWage + mealWage)
    val startText: String get() = timeText(startMinutes)
    val endText: String get() = timeText(endMinutes)
    companion object {
        fun timeText(m: Int): String { val v = ((m % 1440) + 1440) % 1440; return "%02d:%02d".format(v / 60, v % 60) }
    }
}
fun round2(v: Double) = round(v * 100) / 100
fun money(v: Double) = "¥" + "%.2f".format(v)
fun plainMoney(v: Double) = "%.2f".format(v)
fun hoursText(minutes: Int): String {
    var t = "%.2f".format(minutes / 60.0)
    if (t.contains(".")) { while (t.endsWith("0")) t = t.dropLast(1); if (t.endsWith(".")) t = t.dropLast(1) }
    return t
}

// ---------- JSON（iOS 备份格式兼容：LocalBackupPayload + ISO8601 日期） ----------
object BackupJson {
    fun recordToJson(r: WorkRecord): JSONObject {
        val o = JSONObject()
        o.put("id", r.id.uppercase())
        // iOS: date 为当天0点，ISO8601 编码
        val instant = r.date.atStartOfDay(ZoneId.systemDefault()).toInstant()
        o.put("date", DateTimeFormatter.ISO_INSTANT.format(instant))
        o.put("startMinutes", r.startMinutes); o.put("endMinutes", r.endMinutes)
        o.put("breakMinutes", r.breakMinutes); o.put("rate", r.rate); o.put("note", r.note)
        r.mealCount?.let { o.put("mealCount", it) }
        r.mealRate?.let { o.put("mealRate", it) }
        r.mealLunch?.let { o.put("mealLunch", it) }
        r.mealDinner?.let { o.put("mealDinner", it) }
        return o
    }
    fun recordFromJson(o: JSONObject): WorkRecord? = try {
        val dateStr = o.getString("date")
        val date = try { Instant.parse(dateStr).atZone(ZoneId.systemDefault()).toLocalDate() }
                   catch (e: Exception) { LocalDate.parse(dateStr.take(10)) }
        WorkRecord(
            id = o.optString("id", UUID.randomUUID().toString()),
            date = date,
            startMinutes = o.getInt("startMinutes"), endMinutes = o.getInt("endMinutes"),
            breakMinutes = o.optInt("breakMinutes", 0), rate = o.getDouble("rate"),
            note = o.optString("note", ""),
            mealCount = if (o.has("mealCount") && !o.isNull("mealCount")) o.getInt("mealCount") else null,
            mealRate = if (o.has("mealRate") && !o.isNull("mealRate")) o.getDouble("mealRate") else null,
            mealLunch = if (o.has("mealLunch") && !o.isNull("mealLunch")) o.getBoolean("mealLunch") else null,
            mealDinner = if (o.has("mealDinner") && !o.isNull("mealDinner")) o.getBoolean("mealDinner") else null
        )
    } catch (e: Exception) { null }

    fun export(records: List<WorkRecord>, rate: Double, listDays: Int, meal: Double): String {
        val arr = JSONArray(); records.forEach { arr.put(recordToJson(it)) }
        val o = JSONObject()
        o.put("records", arr); o.put("defaultRate", rate); o.put("listDays", listDays)
        o.put("savedAt", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
        o.put("mealAllowancePerMeal", meal)
        return o.toString(2)
    }
    data class ImportResult(val records: List<WorkRecord>, val rate: Double?, val listDays: Int?, val meal: Double?)
    fun import(text: String): ImportResult? {
        val t = text.trim()
        return try {
            if (t.startsWith("[")) {
                val arr = JSONArray(t)
                ImportResult((0 until arr.length()).mapNotNull { recordFromJson(arr.getJSONObject(it)) }, null, null, null)
            } else {
                val o = JSONObject(t); val arr = o.getJSONArray("records")
                ImportResult(
                    (0 until arr.length()).mapNotNull { recordFromJson(arr.getJSONObject(it)) },
                    if (o.has("defaultRate")) o.getDouble("defaultRate") else null,
                    if (o.has("listDays")) o.getInt("listDays") else null,
                    if (o.has("mealAllowancePerMeal") && !o.isNull("mealAllowancePerMeal")) o.getDouble("mealAllowancePerMeal") else null
                )
            }
        } catch (e: Exception) { null }
    }
    fun csv(records: List<WorkRecord>): String {
        fun esc(s: String): String { val v = s.trim(); return if (v.contains(",") || v.contains("\"") || v.contains("\n")) "\"" + v.replace("\"", "\"\"") + "\"" else v }
        val lines = mutableListOf("日期,上班,下班,休息(分钟),工时(小时),时薪(元),工时工资(元),餐别,餐数,每餐餐补(元),餐补(元),当天合计(元),备注")
        records.forEach { r ->
            lines.add(listOf(r.date.toString(), r.startText, r.endText, r.breakMinutes.toString(), hoursText(r.workMinutes),
                plainMoney(r.rate), plainMoney(r.workWage), if (r.meals > 0) r.mealLabel else "", r.meals.toString(),
                plainMoney(r.mealRate ?: 0.0), plainMoney(r.mealWage), plainMoney(r.wage), esc(r.note)).joinToString(","))
        }
        return "\uFEFF" + lines.joinToString("\r\n")
    }
}

// ---------- 存储 ----------
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("hourly", Context.MODE_PRIVATE)
    var records: List<WorkRecord> by mutableStateOf(loadRecords()); private set
    var defaultRate: Double by mutableStateOf(prefs.getFloat("rate", 26f).toDouble()); private set
    var mealPerMeal: Double by mutableStateOf(prefs.getFloat("meal", 9f).toDouble()); private set
    var listDays: Int by mutableStateOf(prefs.getInt("listDays", 3)); private set

    private fun loadRecords(): List<WorkRecord> {
        val s = prefs.getString("records", null) ?: return emptyList()
        return BackupJson.import(s)?.records ?: emptyList()
    }
    private fun save() { prefs.edit().putString("records", BackupJson.export(records, defaultRate, listDays, mealPerMeal)).apply() }
    fun add(r: WorkRecord) { records = records + r; save() }
    fun update(r: WorkRecord) { records = if (records.any { it.id == r.id }) records.map { if (it.id == r.id) r else it } else records + r; save() }
    fun delete(r: WorkRecord) { records = records.filter { it.id != r.id }; save() }
    fun applyRate(v: Double) { defaultRate = v; prefs.edit().putFloat("rate", v.toFloat()).apply() }
    fun applyMeal(v: Double) { mealPerMeal = v; prefs.edit().putFloat("meal", v.toFloat()).apply() }
    fun applyListDays(v: Int) { listDays = v; prefs.edit().putInt("listDays", v).apply() }
    fun importMerge(text: String): Triple<Int, Int, Int>? {
        val res = BackupJson.import(text) ?: return null
        val existing = records.map { it.id.lowercase() }.toSet()
        val missing = res.records.filter { it.id.lowercase() !in existing }
        if (missing.isNotEmpty()) { records = records + missing; save() }
        res.rate?.takeIf { it > 0 }?.let { applyRate(it) }
        res.listDays?.takeIf { it in listOf(0, 1, 3, 7) }?.let { applyListDays(it) }
        res.meal?.takeIf { it > 0 }?.let { applyMeal(it) }
        return Triple(missing.size, res.records.size - missing.size, res.records.size)
    }
}

// ---------- 主题色 ----------
val DeepGreen = Color(0xFF0E3B33); val BrandGreen = Color(0xFF0E7C6B); val LightGreen = Color(0xFFBFE0D8)
val Ink = Color(0xFF17302B); val SubInk = Color(0xFF6B7F7A)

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
    var month by remember { mutableStateOf(YearMonth.now()) }
    var selectedDay by remember { mutableStateOf<LocalDate?>(null) }
    var editor by remember { mutableStateOf<WorkRecord?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showMonthMenu by remember { mutableStateOf(false) }

    val monthRecords = store.records.filter { YearMonth.from(it.date) == month }
    val sorted = monthRecords.sortedWith(compareByDescending<WorkRecord> { it.date }.thenBy { it.startMinutes })
    val groupsAll = sorted.groupBy { it.date }.entries.sortedByDescending { it.key }
    val groups = if (store.listDays == 0) groupsAll else groupsAll.take(store.listDays)
    val totalWage = monthRecords.sumOf { it.wage }
    val totalMinutes = monthRecords.sumOf { it.workMinutes }
    val totalDays = monthRecords.map { it.date }.toSet().size
    val totalMealWage = monthRecords.sumOf { it.mealWage }
    val totalMeals = monthRecords.sumOf { it.meals }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
    val exportBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) try {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(BackupJson.export(store.records, store.defaultRate, store.listDays, store.mealPerMeal).toByteArray()) }
            toast("备份已导出（${store.records.size} 条）")
        } catch (e: Exception) { toast("导出失败") }
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri: Uri? ->
        if (uri != null) try {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(BackupJson.csv(sorted).toByteArray()) }
            toast("CSV 已导出")
        } catch (e: Exception) { toast("导出失败") }
    }
    val importBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) try {
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: ""
            val r = store.importMerge(text)
            toast(if (r == null) "备份文件格式无法识别" else "导入完成：新增 ${r.first} 条，已存在 ${r.second} 条（共 ${r.third} 条）")
        } catch (e: Exception) { toast("导入失败") }
    }
    fun backupName(): String = "工时账本备份-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + ".json"

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFCDE8DF), Color(0xFFF4F7F2), Color(0xFFDCE9F2))))) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 28.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("工时账本", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Ink)
                        Text("小时工 · 按天结算", color = SubInk, fontSize = 13.sp)
                    }
                    IconBtn("⚙") { showSettings = true }
                    Spacer(Modifier.width(10.dp))
                    Box {
                        IconBtn("···") { showMenu = true }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(text = { Text("导出 CSV") }, onClick = { showMenu = false; if (sorted.isEmpty()) toast("本月还没有记录") else exportCsv.launch("工时工资_$month.csv") })
                            DropdownMenuItem(text = { Text("导出备份文件") }, onClick = { showMenu = false; exportBackup.launch(backupName()) })
                            DropdownMenuItem(text = { Text("导入备份文件") }, onClick = { showMenu = false; importBackup.launch(arrayOf("application/json", "*/*")) })
                            DropdownMenuItem(text = { Text("记一笔工时") }, onClick = { showMenu = false; editor = null; showEditor = true })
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
                            Text("${month.monthValue} 月工资", color = Color(0xFFB9D8CF), fontSize = 13.sp)
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text("¥", color = Color.White, fontSize = 20.sp)
                                Text(plainMoney(totalWage), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            StatLine("工时", "${hoursText(totalMinutes)} h")
                            StatLine("出勤", "$totalDays 天")
                            if (totalMeals > 0) StatLine("餐补", "${money(totalMealWage)} · $totalMeals 餐")
                        }
                    }
                }
            }
            item {
                CalendarCard(month, store.records, selectedDay,
                    onShift = { month = month.plusMonths(it.toLong()); selectedDay = null },
                    onToday = { month = YearMonth.now(); selectedDay = LocalDate.now() },
                    onPick = { selectedDay = it })
            }
            item {
                Button(onClick = { editor = null; showEditor = true }, Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) {
                    Text("＋  记一笔工时", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("每日工资", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Spacer(Modifier.width(8.dp))
                    Text(if (store.listDays == 0) "全部" else "最近 ${store.listDays} 天", color = SubInk, fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    Box {
                        Text("${month.year}年${month.monthValue}月 ▾", color = Ink, fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.85f)).clickable { showMonthMenu = true }.padding(horizontal = 14.dp, vertical = 8.dp))
                        DropdownMenu(expanded = showMonthMenu, onDismissRequest = { showMonthMenu = false }) {
                            val months = (store.records.map { YearMonth.from(it.date) }.toSet() + YearMonth.now()).sortedDescending()
                            months.forEach { m ->
                                DropdownMenuItem(text = { Text("${m.year} 年 ${m.monthValue} 月") }, onClick = { month = m; selectedDay = null; showMonthMenu = false })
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
                        Text("${hoursText(recs.sumOf { it.workMinutes })} 小时  ", color = SubInk, fontSize = 13.sp)
                        Text(money(recs.sumOf { it.wage }), color = BrandGreen, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    recs.forEach { r ->
                        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Color(0xFFE3EDE9))
                        Row(Modifier.fillMaxWidth().clickable { editor = r; showEditor = true }, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row {
                                    Text("${r.startText}–${r.endText}", fontWeight = FontWeight.SemiBold, color = Ink, fontSize = 16.sp)
                                    if (r.breakMinutes > 0) Text("  休 ${r.breakMinutes} 分", color = SubInk, fontSize = 13.sp)
                                }
                                Text("${hoursText(r.workMinutes)} 小时 × ${money(r.rate)}/小时", color = SubInk, fontSize = 13.sp)
                                if (r.meals > 0) Text("餐补 ${r.mealLabel} × ${money(r.mealRate ?: 0.0)} = ${money(r.mealWage)}", color = SubInk, fontSize = 13.sp)
                                if (r.note.isNotBlank()) Text("💬 ${r.note}", color = SubInk, fontSize = 13.sp)
                            }
                            Text(money(r.wage), color = BrandGreen, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        }
                    }
                }
            }
            item { Text("工时账本 · © 2026 史冬亮 · 安卓版 1.0.0", color = SubInk, fontSize = 12.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        }
    }

    if (showEditor) {
        EditorDialog(store, editor, selectedDay ?: LocalDate.now(),
            onDismiss = { showEditor = false },
            onSave = { r -> if (editor == null) store.add(r) else store.update(r); month = YearMonth.from(r.date); showEditor = false; toast("已保存") },
            onDelete = { r -> store.delete(r); showEditor = false; toast("已删除") })
    }
    if (showSettings) {
        SettingsDialog(store, onDismiss = { showSettings = false },
            onExportBackup = { exportBackup.launch(backupName()) },
            onImportBackup = { importBackup.launch(arrayOf("application/json", "*/*")) },
            onExportCsv = { if (sorted.isEmpty()) toast("本月还没有记录") else exportCsv.launch("工时工资_$month.csv") })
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
    val totalMinutes = byDay.values.flatten().sumOf { it.workMinutes }
    val totalWage = byDay.values.flatten().sumOf { it.wage }
    val totalMeal = byDay.values.flatten().sumOf { it.mealWage }
    val totalMeals = byDay.values.flatten().sumOf { it.meals }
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
                        val bg = when { selected == day -> LightGreen; recs != null -> Color(0xFFCFE6DF); else -> Color.Transparent }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(bg).clickable { onPick(day) }.padding(vertical = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (isToday) Box(Modifier.size(26.dp).clip(CircleShape).background(BrandGreen), contentAlignment = Alignment.Center) {
                                Text("${day.dayOfMonth}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            } else Text("${day.dayOfMonth}", color = if (recs != null) Ink else SubInk, fontWeight = if (recs != null) FontWeight.SemiBold else FontWeight.Normal, fontSize = 15.sp, modifier = Modifier.height(26.dp))
                            Text(if (recs != null) "¥${recs.sumOf { it.wage }.toInt()}" else " ", color = BrandGreen, fontSize = 11.sp)
                        }
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Color(0xFFE3EDE9))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("本月 ${hoursText(totalMinutes)} 小时 · ${byDay.size} 天", color = SubInk, fontSize = 13.sp)
            if (totalMeals > 0) Text(" · 餐补 ${money(totalMeal)} · $totalMeals 餐", color = SubInk, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(money(totalWage), color = BrandGreen, fontWeight = FontWeight.Bold)
        }
        selected?.let { day ->
            val recs = byDay[day]
            Spacer(Modifier.height(8.dp))
            Text(
                if (recs == null) "${day.monthValue}月${day.dayOfMonth}日 无记录，点「记一笔工时」添加"
                else "${day.monthValue}月${day.dayOfMonth}日 ${recs.minOf { it.startText }}–${recs.maxOf { it.endText }} · ${hoursText(recs.sumOf { it.workMinutes })} 小时" +
                    (if (recs.sumOf { it.mealWage } > 0) " · 餐补 ${money(recs.sumOf { it.mealWage })}" else "") + " · ${money(recs.sumOf { it.wage })}",
                color = Ink, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorDialog(store: Store, existing: WorkRecord?, defaultDate: LocalDate, onDismiss: () -> Unit, onSave: (WorkRecord) -> Unit, onDelete: (WorkRecord) -> Unit) {
    var date by remember { mutableStateOf(existing?.date ?: defaultDate) }
    var start by remember { mutableStateOf(existing?.startMinutes ?: 8 * 60) }
    var end by remember { mutableStateOf(existing?.endMinutes ?: 23 * 60) }
    var breakMin by remember { mutableStateOf((existing?.breakMinutes ?: 60).toString()) }
    var rate by remember { mutableStateOf(plainMoney(existing?.rate ?: store.defaultRate)) }
    var note by remember { mutableStateOf(existing?.note ?: "") }
    var lunch by remember { mutableStateOf(existing?.mealLunch ?: ((existing?.mealCount ?: 0) >= 1)) }
    var dinner by remember { mutableStateOf(existing?.mealDinner ?: ((existing?.mealCount ?: 0) >= 2)) }
    var pick by remember { mutableStateOf<String?>(null) } // date/start/end
    val mealRate = existing?.mealRate ?: store.mealPerMeal
    val preview = WorkRecord(date = date, startMinutes = start, endMinutes = end,
        breakMinutes = breakMin.toIntOrNull() ?: 0, rate = rate.toDoubleOrNull() ?: 0.0,
        mealRate = mealRate, mealLunch = lunch, mealDinner = dinner)

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (existing == null) "记一笔工时" else "编辑工时", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                Row(Modifier.fillMaxWidth().clickable { pick = "date" }.padding(vertical = 6.dp)) {
                    Text("日期", Modifier.weight(1f), color = Ink); Text(dayLabel(date), color = BrandGreen, fontWeight = FontWeight.SemiBold)
                }
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f).clickable { pick = "start" }) { Text("上班", color = SubInk, fontSize = 13.sp); Text(WorkRecord.timeText(start), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink) }
                    Column(Modifier.weight(1f).clickable { pick = "end" }) { Text("下班", color = SubInk, fontSize = 13.sp); Text(WorkRecord.timeText(end) + if (end <= start) " (次日)" else "", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(breakMin, { breakMin = it.filter { c -> c.isDigit() } }, label = { Text("休息(分钟)") }, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(rate, { rate = it }, label = { Text("时薪(元/小时)") }, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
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
                OutlinedTextField(note, { note = it }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Text("工时 ${hoursText(preview.workMinutes)} 小时 · 工时工资 ${money(preview.workWage)}" +
                    (if (preview.meals > 0) " · 餐补 ${preview.mealLabel} ${money(preview.mealWage)}" else "") +
                    " · 合计 ${money(preview.wage)}", color = BrandGreen, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (existing != null) OutlinedButton(onClick = { onDelete(existing) }, Modifier.weight(1f)) { Text("删除", color = Color(0xFFC0392B)) }
                    OutlinedButton(onClick = onDismiss, Modifier.weight(1f)) { Text("取消") }
                    Button(onClick = {
                        onSave(WorkRecord(id = existing?.id ?: UUID.randomUUID().toString(), date = date, startMinutes = start, endMinutes = end,
                            breakMinutes = breakMin.toIntOrNull() ?: 0, rate = rate.toDoubleOrNull() ?: store.defaultRate, note = note.trim(),
                            mealCount = preview.meals, mealRate = mealRate, mealLunch = lunch, mealDinner = dinner))
                    }, Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) { Text("保存") }
                }
            }
        }
    }
    when (pick) {
        "date" -> {
            val state = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            DatePickerDialog(onDismissRequest = { pick = null }, confirmButton = {
                TextButton(onClick = { state.selectedDateMillis?.let { date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }; pick = null }) { Text("确定") }
            }, dismissButton = { TextButton(onClick = { pick = null }) { Text("取消") } }) { DatePicker(state) }
        }
        "start", "end" -> {
            val cur = if (pick == "start") start else end
            val state = rememberTimePickerState(initialHour = cur / 60, initialMinute = cur % 60, is24Hour = true)
            AlertDialog(onDismissRequest = { pick = null },
                confirmButton = { TextButton(onClick = { val v = state.hour * 60 + state.minute; if (pick == "start") start = v else end = v; pick = null }) { Text("确定") } },
                dismissButton = { TextButton(onClick = { pick = null }) { Text("取消") } },
                text = { TimePicker(state) })
        }
    }
}

@Composable
fun SettingsDialog(store: Store, onDismiss: () -> Unit, onExportBackup: () -> Unit, onImportBackup: () -> Unit, onExportCsv: () -> Unit) {
    var rate by remember { mutableStateOf(plainMoney(store.defaultRate)) }
    var meal by remember { mutableStateOf(plainMoney(store.mealPerMeal)) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("设置", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text("工资设置", fontWeight = FontWeight.SemiBold, color = Ink)
                OutlinedTextField(rate, { rate = it; it.toDoubleOrNull()?.let { v -> store.applyRate(v) } }, label = { Text("默认时薪(元/小时)") },
                    modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                OutlinedTextField(meal, { meal = it; it.toDoubleOrNull()?.let { v -> store.applyMeal(v) } }, label = { Text("每餐餐补(元/餐)") },
                    modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                Text("记工时勾选中餐/晚餐（默认 9 元/餐）", color = SubInk, fontSize = 13.sp)
                Text("每日列表显示", fontWeight = FontWeight.SemiBold, color = Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "最近1天", 3 to "最近3天", 7 to "最近7天", 0 to "全部").forEach { (v, label) ->
                        FilterChip(selected = store.listDays == v, onClick = { store.applyListDays(v) }, label = { Text(label) })
                    }
                }
                Text("数据（${store.records.size} 条记录）", fontWeight = FontWeight.SemiBold, color = Ink)
                OutlinedButton(onClick = onExportBackup, Modifier.fillMaxWidth()) { Text("导出备份文件") }
                OutlinedButton(onClick = onImportBackup, Modifier.fillMaxWidth()) { Text("导入备份文件") }
                OutlinedButton(onClick = onExportCsv, Modifier.fillMaxWidth()) { Text("导出本月 CSV") }
                Text("备份 JSON 与 iOS 版格式一致，可互导。导入按 id 合并，不覆盖已有记录。", color = SubInk, fontSize = 12.sp)
                Text("工时账本安卓版 1.0.0 · © 2026 史冬亮", color = SubInk, fontSize = 12.sp)
                Button(onClick = onDismiss, Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)) { Text("完成") }
            }
        }
    }
}
