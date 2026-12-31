package com.nahid.dokaanerhisaab

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * দোকানের হিসাব — native app view only (no canvas).
 *
 * Rules (from the Space):
 * - Cash in grouped by name; Personal (B2B) line red, excluded from totals,
 *   amount goes into "মোবাইলে আছে".
 * - Cash out: no name, last digit; Personal adds into "মোবাইলে আছে"
 *   (customer's money comes into personal bKash/Nagad, cash leaves drawer).
 * - Recharge / Send Money Personal: deducts from "মোবাইলে আছে",
 *   customer's cash goes into the drawer (+ in summary).
 * - Summary: cashIn - cashOut + print + recharge + sendMoney.
 * Data lives locally in SharedPreferences as JSON.
 */
class MainActivity : ComponentActivity() {

    data class Entry(
        val id: String,
        var type: String, // cash_in, cash_out, print, recharge, send
        var date: String, // yyyy-MM-dd
        var name: String,
        var medium: String,
        var lastDigit: String,
        var amount: Int,
        var personal: Boolean,
        var comment: String
    )

    private val entries = mutableListOf<Entry>()
    private var dark = true
    private var currentDate: String = todayStr()

    private lateinit var content: LinearLayout
    private lateinit var rootFrame: FrameLayout
    private lateinit var scrollView: ScrollView
    private lateinit var glassContainer: FrameLayout
    private lateinit var glassBackdrop: ImageView
    private var backdropPending = false

    private val prefs by lazy { getSharedPreferences("dokaaner_hisaab", MODE_PRIVATE) }

    // Palette
    private val bg get() = if (dark) Color.rgb(13, 17, 23) else Color.rgb(244, 246, 248)
    private val card get() = if (dark) Color.rgb(27, 34, 45) else Color.WHITE
    private val textMain get() = if (dark) Color.WHITE else Color.rgb(20, 26, 34)
    private val textMuted get() = if (dark) Color.rgb(154, 166, 180) else Color.rgb(100, 112, 126)
    private val green = Color.rgb(46, 204, 143)
    private val red = Color.rgb(255, 107, 107)
    private val purple = Color.rgb(192, 132, 252)
    private val accent = Color.rgb(14, 124, 91)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dark = prefs.getBoolean("dark", true)
        load()
        buildUi()
        render()
        UpdateChecker.check(this)
    }

    // ---------- storage ----------

    private fun load() {
        val raw = prefs.getString("entries", null)
        if (raw == null) {
            seed()
            save()
            return
        }
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                entries.add(
                    Entry(
                        o.optString("id", UUID.randomUUID().toString()),
                        o.optString("type"), o.optString("date"),
                        o.optString("name"), o.optString("medium"),
                        o.optString("lastDigit"), o.optInt("amount"),
                        o.optBoolean("personal"), o.optString("comment")
                    )
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun save() {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("id", e.id).put("type", e.type).put("date", e.date)
                    .put("name", e.name).put("medium", e.medium)
                    .put("lastDigit", e.lastDigit).put("amount", e.amount)
                    .put("personal", e.personal).put("comment", e.comment)
            )
        }
        prefs.edit().putString("entries", arr.toString()).apply()
    }

    /** 30 Dec 2026 real accounts, so Nahid can verify. Deletable like any entry. */
    private fun seed() {
        val d = "2026-12-30"
        fun add(type: String, name: String, medium: String, digit: String,
                amount: Int, personal: Boolean, comment: String = "") {
            entries.add(Entry(UUID.randomUUID().toString(), type, d, name, medium, digit, amount, personal, comment))
        }
        add("cash_in", "মেহেদি ভাই", "বিকাশ", "", 3050, false)
        add("cash_in", "সরন ভাই", "বিকাশ", "", 500, true)
        add("cash_in", "সরন ভাই", "বিকাশ", "", 200, false)
        add("cash_out", "", "বিকাশ", "23", 500, false)
        add("cash_out", "", "নগদ", "19", 300, false)
        add("cash_out", "", "নগদ", "67", 2000, false)
        add("cash_out", "", "বিকাশ", "30", 190, true)
        add("print", "", "", "", 10, false)
        add("print", "", "", "", 20, false)
        add("print", "", "", "", 40, false)
        add("print", "", "", "", 15, false)
        add("print", "", "", "", 50, false)
        add("recharge", "", "বিকাশ", "", 109, true)
        add("send", "", "বিকাশ", "", 210, true)
        currentDate = d
    }

    // ---------- helpers ----------

    private fun todayStr(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().time)

    private fun shiftDate(days: Int): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.time = fmt.parse(currentDate)!!
        cal.add(Calendar.DAY_OF_MONTH, days)
        return fmt.format(cal.time)
    }

    private fun prettyDate(date: String): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.time = fmt.parse(date)!!
        val months = arrayOf("জানুয়ারি", "ফেব্রুয়ারি", "মার্চ", "এপ্রিল", "মে", "জুন",
            "জুলাই", "আগস্ট", "সেপ্টেম্বর", "অক্টোবর", "নভেম্বর", "ডিসেম্বর")
        return "${bn(cal.get(Calendar.DAY_OF_MONTH))} ${months[cal.get(Calendar.MONTH)]} ${bn(cal.get(Calendar.YEAR))}"
    }

    private fun bn(n: Int): String = bn(n.toString())
    private fun bn(s: String): String {
        val digits = charArrayOf('০', '১', '২', '৩', '৪', '৫', '৬', '৭', '৮', '৯')
        return s.map { if (it.isDigit()) digits[it - '0'] else it }.joinToString("")
    }

    private fun taka(n: Int): String {
        val grouped = String.format(Locale.US, "%,d", kotlin.math.abs(n))
        return (if (n < 0) "−৳ " else "৳ ") + bn(grouped)
    }

    private fun dayEntries(type: String) =
        entries.filter { it.date == currentDate && it.type == type }

    private fun cashInTotal() = dayEntries("cash_in").filter { !it.personal }.sumOf { it.amount }
    private fun totalOf(type: String) = dayEntries(type).sumOf { it.amount }
    private fun cashTotal() = cashInTotal() - totalOf("cash_out") + totalOf("print") +
        totalOf("recharge") + totalOf("send")

    /**
     * Money staying in Nahid's own mobile: a running balance. It does not
     * reset at day end (the money stays in his personal bKash/Nagad, it is
     * not left at the shop or handed to the owner), so a later date still
     * shows the balance carried from previous days, up to that date.
     */
    private fun heldLines(): List<Pair<String, Int>> {
        val lines = mutableListOf<Pair<String, Int>>()
        for (e in entries.filter { it.date <= currentDate }.sortedBy { it.date }) {
            if (!e.personal) continue
            when (e.type) {
                "cash_in" -> lines.add("${e.name.ifEmpty { "কাস্টমার" }} — নাহিদের ${e.medium}ে আছে (B2B)" to e.amount)
                "cash_out" -> lines.add("নাহিদের ${e.medium}ে আছে (ক্যাশ আউট)" to e.amount)
                "recharge" -> lines.add("রিচার্জ — নাহিদের ${e.medium} থেকে গেছে" to -e.amount)
                "send" -> lines.add("Send Money — নাহিদের ${e.medium} থেকে গেছে" to -e.amount)
            }
        }
        return lines
    }

    private fun mediumColor(medium: String): Int = when (medium) {
        "বিকাশ" -> Color.rgb(226, 19, 110)
        "নগদ" -> Color.rgb(238, 111, 33)
        "রকেট" -> Color.rgb(140, 60, 200)
        "উপায়" -> Color.rgb(0, 150, 160)
        else -> textMuted
    }

    // ---------- UI building blocks ----------

    private fun rounded(color: Int, radius: Float = 36f, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            if (stroke != null) setStroke(2, stroke)
        }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun cardView(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card)
        setPadding(36, 28, 36, 28)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, 24) }
    }

    private fun row(left: View, right: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        left.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(left)
        addView(right)
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply { setBackgroundColor(bg) }
        scrollView = ScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            viewTreeObserver.addOnScrollChangedListener { scheduleBackdrop() }
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 220)
        }
        scrollView.addView(content)
        rootFrame.addView(scrollView)
        rootFrame.addView(glassBar())
        setContentView(rootFrame)
        rootFrame.post { updateBackdrop() }
    }

    private fun scheduleBackdrop() {
        if (backdropPending) return
        backdropPending = true
        rootFrame.postOnAnimation {
            backdropPending = false
            updateBackdrop()
        }
    }

    /**
     * Real glass: snapshot the account content behind the bar, blur it
     * (RenderEffect on API 31+) and show it under a translucent tint, so
     * the figures behind the bar stay visible but frosted, iPhone-style.
     */
    private fun updateBackdrop() {
        if (!::glassContainer.isInitialized) return
        val w = glassContainer.width
        val h = glassContainer.height
        if (w <= 0 || h <= 0) return
        try {
            val scale = 0.5f
            val bmp = Bitmap.createBitmap(
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(bmp)
            canvas.drawColor(bg)
            canvas.scale(scale, scale)
            canvas.translate(
                -glassContainer.left.toFloat(),
                (scrollView.scrollY - glassContainer.top).toFloat()
            )
            content.draw(canvas)
            glassBackdrop.setImageBitmap(bmp)
            if (Build.VERSION.SDK_INT >= 31) {
                glassBackdrop.setRenderEffect(
                    RenderEffect.createBlurEffect(28f, 28f, Shader.TileMode.CLAMP)
                )
            }
        } catch (_: Exception) {
            // Translucent tint alone still reads as glass.
        }
    }

    /** iPhone-style glassy bottom bar: blurred backdrop + translucent tint. */
    private fun glassBar(): FrameLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                if (dark) intArrayOf(Color.argb(105, 70, 82, 100), Color.argb(80, 30, 38, 50))
                else intArrayOf(Color.argb(95, 255, 255, 255), Color.argb(65, 235, 240, 248))
            ).apply {
                cornerRadius = 64f
                setStroke(2, if (dark) Color.argb(110, 255, 255, 255) else Color.argb(120, 255, 255, 255))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun item(text: String, action: () -> Unit): TextView =
            label(text, 15f, textMain, true).apply {
                gravity = Gravity.CENTER
                setPadding(8, 14, 8, 14)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { action() }
            }
        bar.addView(item("হিসাব") { currentDate = todayStr(); render() })
        bar.addView(item("＋ যোগ") { chooseType() })
        bar.addView(item("শেয়ার") { shareImage() })
        bar.addView(item(if (dark) "লাইট" else "ডার্ক") {
            dark = !dark
            prefs.edit().putBoolean("dark", dark).apply()
            buildUi(); render()
        })
        glassBackdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        glassContainer = FrameLayout(this).apply {
            elevation = 24f
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 64f)
                }
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            ).apply { setMargins(36, 0, 36, 40) }
            addView(glassBackdrop)
            addView(bar)
        }
        return glassContainer
    }

    private fun render() {
        rootFrame.setBackgroundColor(bg)
        content.removeAllViews()
        rootFrame.post { updateBackdrop() }

        // Title + date nav
        content.addView(label("দোকানের হিসাব", 24f, textMain, true))
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 18, 0, 24)
        }
        fun navBtn(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(textMain)
            background = rounded(card, 40f)
            setOnClickListener { action() }
        }
        nav.addView(navBtn("‹") { currentDate = shiftDate(-1); render() })
        val dateLabel = label(prettyDate(currentDate), 17f, textMain, true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { pickDate() }
        }
        nav.addView(dateLabel)
        nav.addView(navBtn("›") {
            if (currentDate < todayStr()) { currentDate = shiftDate(1); render() }
        })
        nav.addView(navBtn("আজ") { currentDate = todayStr(); render() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(14, 0, 0, 0) }
        })
        content.addView(nav)

        // Hero: cash total
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(14, 124, 91), Color.rgb(10, 90, 110))
            ).apply { cornerRadius = 44f }
            setPadding(40, 34, 40, 34)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 24) }
        }
        hero.addView(label("ক্যাশ মোট", 15f, Color.argb(220, 255, 255, 255)))
        hero.addView(label(taka(cashTotal()), 36f, Color.WHITE, true))
        val heroSub = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        heroSub.addView(label("ক্যাশ ইন ${taka(cashInTotal())}", 14f, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        heroSub.addView(label("ক্যাশ আউট ${taka(totalOf("cash_out"))}", 14f, Color.WHITE))
        hero.addView(heroSub)
        content.addView(hero)

        // Quick add tiles
        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 24) }
        }
        for ((type, name) in listOf(
            "cash_in" to "ক্যাশ ইন", "cash_out" to "ক্যাশ আউট", "print" to "প্রিন্ট",
            "recharge" to "রিচার্জ", "send" to "Send Money"
        )) {
            tiles.addView(label("＋\n$name", 13f, textMain, true).apply {
                gravity = Gravity.CENTER
                background = rounded(card, 32f)
                setPadding(4, 22, 4, 22)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(5, 0, 5, 0) }
                setOnClickListener { editEntry(null, type) }
            })
        }
        content.addView(tiles)

        content.addView(cashInCard())
        content.addView(simpleCard("ক্যাশ আউট", "cash_out", red))
        // Print / recharge / send side by side
        val trio = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 24) }
        }
        trio.addView(miniCard("প্রিন্ট", "print", Color.rgb(96, 165, 250), 0.8f))
        trio.addView(miniCard("মোবাইল রিচার্জ", "recharge", Color.rgb(45, 212, 191), 1.1f))
        trio.addView(miniCard("Send Money", "send", Color.rgb(251, 146, 60), 1.1f))
        content.addView(trio)

        content.addView(heldCard())
        content.addView(summaryCard())
    }

    private fun entryLine(e: Entry, index: Int, amountColor: Int): View {
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val main = StringBuilder("${bn(index + 1)}")
        if (e.medium.isNotEmpty()) main.append("  ● ${e.medium}")
        if (e.personal) main.append("  Personal")
        if (e.type == "cash_in" && e.personal) main.append(" B2B")
        if (e.lastDigit.isNotEmpty()) main.append("  ··${bn(e.lastDigit)}")
        left.addView(label(main.toString(), 15f,
            if (e.personal) purple else textMain))
        if (e.comment.isNotEmpty()) {
            left.addView(label(e.comment, 13f, textMuted))
        }
        val color = if (e.type == "cash_in" && e.personal) red else amountColor
        return row(left, label(taka(e.amount), 16f, color, true)).apply {
            setPadding(0, 12, 0, 12)
            setOnClickListener { editEntry(e, e.type) }
        }
    }

    private fun cashInCard(): View {
        val card = cardView()
        card.addView(row(label("ক্যাশ ইন", 18f, textMain, true),
            label(taka(cashInTotal()), 18f, green, true)))
        val list = dayEntries("cash_in")
        if (list.isEmpty()) {
            card.addView(label("কোনো এন্ট্রি নেই", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
            return card
        }
        val groups = list.groupBy { it.name.ifEmpty { "নাম ছাড়া" } }
        for ((name, group) in groups) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.TRANSPARENT, 28f,
                    if (dark) Color.rgb(52, 64, 80) else Color.rgb(210, 218, 226))
                setPadding(24, 16, 24, 16)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 16, 0, 0) }
            }
            val groupTotal = group.filter { !it.personal }.sumOf { it.amount }
            box.addView(row(label(name, 16f, textMain, true),
                label(taka(groupTotal), 16f, green, true)))
            group.forEachIndexed { i, e -> box.addView(entryLine(e, i, green)) }
            card.addView(box)
        }
        return card
    }

    private fun simpleCard(title: String, type: String, color: Int): View {
        val card = cardView()
        card.addView(row(label(title, 18f, textMain, true),
            label(taka(totalOf(type)), 18f, color, true)))
        val list = dayEntries(type)
        if (list.isEmpty()) {
            card.addView(label("কোনো এন্ট্রি নেই", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
        } else {
            list.forEachIndexed { i, e -> card.addView(entryLine(e, i, color)) }
        }
        return card
    }

    private fun miniCard(title: String, type: String, color: Int, weight: Float): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 36f)
            setPadding(22, 24, 22, 24)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
                .apply { setMargins(5, 0, 5, 0) }
        }
        card.addView(label(title, 14f, textMain, true))
        val list = dayEntries(type)
        if (list.isEmpty()) {
            card.addView(label("—", 14f, textMuted).apply { setPadding(0, 12, 0, 0) })
        } else {
            list.forEachIndexed { i, e ->
                val left = label(
                    if (e.medium.isEmpty()) bn(i + 1)
                    else "${bn(i + 1)} ●${if (e.personal) " Personal" else ""}",
                    13f, if (e.personal) purple else textMain
                )
                card.addView(row(left, label(taka(e.amount), 14f, color, true)).apply {
                    setPadding(0, 9, 0, 9)
                    setOnClickListener { editEntry(e, e.type) }
                })
            }
        }
        card.addView(row(label("মোট", 14f, textMuted, true),
            label(taka(totalOf(type)), 15f, color, true)).apply { setPadding(0, 12, 0, 0) })
        return card
    }

    private fun heldCard(): View {
        val card = cardView()
        val lines = heldLines()
        card.addView(row(label("মোবাইলে আছে", 18f, textMain, true),
            label(taka(lines.sumOf { it.second }), 18f, purple, true)))
        if (lines.isEmpty()) {
            card.addView(label("কিছু নেই", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
        } else {
            for ((text, amount) in lines) {
                card.addView(row(label(text, 14f, textMain),
                    label(taka(amount), 15f, purple, true)).apply { setPadding(0, 10, 0, 10) })
            }
        }
        return card
    }

    private fun summaryCard(): View {
        val card = cardView()
        card.addView(label("সব মিলিয়ে হিসাব", 18f, textMain, true))
        fun line(sign: String, name: String, amount: Int, color: Int) {
            card.addView(row(label("$sign  $name", 15f, textMain),
                label(taka(amount), 16f, color, true)).apply { setPadding(0, 10, 0, 10) })
        }
        line("＋", "ক্যাশ ইন", cashInTotal(), green)
        line("−", "ক্যাশ আউট", totalOf("cash_out"), red)
        line("＋", "প্রিন্ট", totalOf("print"), Color.rgb(96, 165, 250))
        line("＋", "মোবাইল রিচার্জ", totalOf("recharge"), Color.rgb(45, 212, 191))
        line("＋", "Send Money", totalOf("send"), Color.rgb(251, 146, 60))
        card.addView(row(label("ক্যাশ মোট", 17f, textMain, true),
            label(taka(cashTotal()), 20f, green, true)).apply { setPadding(0, 16, 0, 0) })
        return card
    }

    // ---------- add / edit ----------

    private fun pickDate() {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.time = fmt.parse(currentDate)!!
        DatePickerDialog(this, { _, y, m, d ->
            val picked = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d)
            if (picked <= todayStr()) { currentDate = picked; render() }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun chooseType() {
        val types = listOf(
            "cash_in" to "ক্যাশ ইন", "cash_out" to "ক্যাশ আউট", "print" to "প্রিন্ট",
            "recharge" to "মোবাইল রিচার্জ", "send" to "Send Money"
        )
        AlertDialog.Builder(this)
            .setTitle("কী যোগ করবে?")
            .setItems(types.map { it.second }.toTypedArray()) { _, i ->
                editEntry(null, types[i].first)
            }
            .show()
    }

    private fun editEntry(existing: Entry?, type: String) {
        val titles = mapOf(
            "cash_in" to "ক্যাশ ইন", "cash_out" to "ক্যাশ আউট", "print" to "প্রিন্ট",
            "recharge" to "মোবাইল রিচার্জ", "send" to "Send Money"
        )
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        fun field(hint: String, value: String, numeric: Boolean = false): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
            }

        val amountField = field("টাকা", existing?.amount?.toString() ?: "", true)
        form.addView(amountField)

        var nameField: AutoCompleteTextView? = null
        if (type == "cash_in") {
            val names = (entries.filter { it.type == "cash_in" }.map { it.name } +
                listOf("কাস্টমার")).filter { it.isNotEmpty() }.distinct()
            nameField = AutoCompleteTextView(this).apply {
                hint = "নাম"
                setText(existing?.name ?: "")
                setAdapter(ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_dropdown_item_1line, names))
                threshold = 0
                setOnClickListener { showDropDown() }
            }
            form.addView(nameField)
        }

        var mediumSpinner: Spinner? = null
        if (type != "print") {
            val mediums = listOf("বিকাশ", "নগদ", "রকেট", "উপায়", "অন্য")
            mediumSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item, mediums)
                val idx = mediums.indexOf(existing?.medium ?: "বিকাশ")
                if (idx >= 0) setSelection(idx)
            }
            form.addView(mediumSpinner)
        }

        var digitField: EditText? = null
        if (type == "cash_out" || type == "recharge" || type == "send") {
            digitField = field("লাস্ট ডিজিট", existing?.lastDigit ?: "", true)
            form.addView(digitField)
        }

        var personalBox: CheckBox? = null
        if (type != "print") {
            personalBox = CheckBox(this).apply {
                text = if (type == "cash_in") "Personal (B2B)" else "Personal"
                isChecked = existing?.personal ?: false
            }
            form.addView(personalBox)
        }

        var commentField: EditText? = null
        if (type == "cash_in") {
            commentField = field("কমেন্ট (ঐচ্ছিক)", existing?.comment ?: "")
            form.addView(commentField)
        }

        val builder = AlertDialog.Builder(this)
            .setTitle((if (existing == null) "যোগ: " else "এডিট: ") + titles[type])
            .setView(form)
            .setPositiveButton("সেভ") { _, _ ->
                val amount = amountField.text.toString().toIntOrNull()
                if (amount == null || amount <= 0) {
                    Toast.makeText(this, "টাকার অঙ্ক ঠিকমতো দাও", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val e = existing ?: Entry(UUID.randomUUID().toString(), type, currentDate,
                    "", "", "", 0, false, "")
                e.type = type
                e.amount = amount
                e.name = nameField?.text?.toString()?.trim() ?: ""
                e.medium = mediumSpinner?.selectedItem?.toString() ?: ""
                e.lastDigit = digitField?.text?.toString()?.trim() ?: ""
                e.personal = personalBox?.isChecked ?: false
                e.comment = commentField?.text?.toString()?.trim() ?: ""
                if (existing == null) entries.add(e)
                save(); render()
            }
            .setNegativeButton("বাতিল", null)
        if (existing != null) {
            builder.setNeutralButton("মুছো") { _, _ ->
                entries.remove(existing)
                save(); render()
            }
        }
        builder.show()
    }

    // ---------- share image ----------

    private fun shareImage() {
        val lines = mutableListOf<Pair<String, Boolean>>()
        fun add(text: String, bold: Boolean = false) = lines.add(text to bold)
        add("দোকানের হিসাব — ${prettyDate(currentDate)}", true)
        add("")
        add("ক্যাশ ইন: ${taka(cashInTotal())}", true)
        for ((name, group) in dayEntries("cash_in").groupBy { it.name.ifEmpty { "নাম ছাড়া" } }) {
            add("  $name")
            group.forEachIndexed { i, e ->
                add("    ${bn(i + 1)}. ${e.medium}${if (e.personal) " Personal B2B" else ""}  ${taka(e.amount)}")
            }
        }
        add("ক্যাশ আউট: ${taka(totalOf("cash_out"))}", true)
        dayEntries("cash_out").forEachIndexed { i, e ->
            add("  ${bn(i + 1)}. ${e.medium}${if (e.personal) " Personal" else ""} ··${bn(e.lastDigit)}  ${taka(e.amount)}")
        }
        add("প্রিন্ট: ${taka(totalOf("print"))}   রিচার্জ: ${taka(totalOf("recharge"))}   Send Money: ${taka(totalOf("send"))}", true)
        val held = heldLines()
        if (held.isNotEmpty()) {
            add("মোবাইলে আছে: ${taka(held.sumOf { it.second })}", true)
            for ((text, amount) in held) add("  $text  ${taka(amount)}")
        }
        add("")
        add("ক্যাশ মোট: ${taka(cashTotal())}", true)

        val width = 1080
        val lineHeight = 58
        val height = 120 + lines.size * lineHeight
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        var y = 90f
        for ((text, bold) in lines) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(20, 26, 34)
                textSize = if (bold) 40f else 36f
                typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            canvas.drawText(text, 56f, y, paint)
            y += lineHeight
        }
        val file = File(cacheDir, "dokaaner-hisaab.png")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "হিসাব শেয়ার করো"))
    }
}
