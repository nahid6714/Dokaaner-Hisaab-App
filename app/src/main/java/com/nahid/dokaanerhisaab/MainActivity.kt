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
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.URL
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
    // Which shortcut details are open. Persisted in prefs, so the choice
    // (all open / all closed / some open) survives closing the app.
    private val expandedTypes = mutableSetOf<String>()
    private val allDetailTypes = listOf(
        "cash_in", "cash_out", "print", "recharge", "send", "held"
    )

    private fun saveExpanded() {
        prefs.edit().putStringSet("expanded_types", HashSet(expandedTypes)).apply()
    }

    private lateinit var content: LinearLayout
    private lateinit var rootFrame: FrameLayout
    private lateinit var scrollView: ScrollView
    private lateinit var glassContainer: FrameLayout
    private lateinit var glassBackdrop: ImageView
    private var backdropPending = false
    // Open edit dialog + its content holder: tab switches swap the form
    // inside the same dialog, so no reopen animation plays again.
    private var editDialog: AlertDialog? = null
    private var editHolder: FrameLayout? = null

    private val prefs by lazy { getSharedPreferences("dokaaner_hisaab", MODE_PRIVATE) }

    // Palette
    private val bg get() = if (dark) Color.BLACK else Color.rgb(242, 242, 247)
    private val card get() = if (dark) Color.rgb(28, 28, 30) else Color.WHITE
    private val textMain get() = if (dark) Color.WHITE else Color.BLACK
    private val textMuted get() = if (dark) Color.rgb(152, 152, 159) else Color.rgb(142, 142, 147)
    private val green get() = if (dark) Color.rgb(48, 209, 88) else Color.rgb(52, 199, 89)
    private val red get() = if (dark) Color.rgb(255, 69, 58) else Color.rgb(255, 59, 48)
    private val purple get() = if (dark) Color.rgb(191, 90, 242) else Color.rgb(175, 82, 222)
    private val accent get() = if (dark) Color.rgb(10, 132, 255) else Color.rgb(0, 122, 255)
    private val chipBg get() = if (dark) Color.rgb(44, 44, 46) else Color.rgb(233, 233, 235)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dark = prefs.getBoolean("dark", true)
        expandedTypes.addAll(
            (prefs.getStringSet("expanded_types", emptySet()) ?: emptySet())
                .filter { it in allDetailTypes }
        )
        load()
        buildUi()
        render()
        UpdateChecker.check(this)
        registerNetworkSync()
        syncNow()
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
        prefs.edit().putString("entries", arr.toString())
            .putBoolean("sync_pending", true).apply()
        syncNow()
    }

    // ---------- online sync ----------
    // Entries always save locally first (offline-safe). When the network is
    // available the whole dataset is pushed to the server, where partners
    // see it read-only. Only this app holds the write key (BuildConfig,
    // injected from CI secret, never committed).
    @Volatile private var syncing = false
    private var syncStatus: String = ""

    private fun registerNetworkSync() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { syncNow() }
            })
        } catch (_: Exception) { }
    }

    private fun syncNow() {
        if (syncing || BuildConfig.SYNC_KEY.isEmpty()) return
        syncing = true
        val payload = JSONObject().put("entries", JSONArray(
            prefs.getString("entries", "[]") ?: "[]")).toString()
        Thread {
            var ok = false
            try {
                val conn = URL(BuildConfig.SYNC_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("X-Sync-Key", BuildConfig.SYNC_KEY)
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                ok = conn.responseCode in 200..299
                conn.disconnect()
            } catch (_: Exception) { }
            syncing = false
            if (ok) prefs.edit().putBoolean("sync_pending", false).apply()
            syncStatus = if (ok) "✓ অনলাইনে আপডেট হয়েছে"
                else "অফলাইন — নেট এলেই আপডেট হবে"
            runOnUiThread { if (::content.isInitialized) render() }
        }.start()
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
        bar.addView(item("⌂\nহিসাব") { currentDate = todayStr(); render() })
        bar.addView(item("＋\nযোগ করুন") { chooseType() })
        bar.addView(item("↗\nশেয়ার") { shareImage() })
        bar.addView(item(if (dark) "☀\nলাইট" else "☾\nডার্ক") {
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

        // Title + date pill bar (Space app view style)
        content.addView(label("দোকানের হিসাব", 24f, textMain, true))
        val statusText = when {
            syncStatus.isNotEmpty() -> syncStatus
            prefs.getBoolean("sync_pending", false) -> "অফলাইন — নেট এলেই আপডেট হবে"
            else -> "✓ অনলাইনে আপডেট হয়েছে"
        }
        content.addView(label(statusText, 13f, textMuted).apply { setPadding(2, 6, 0, 0) })
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card, 64f)
            setPadding(18, 14, 18, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 20, 0, 24) }
        }
        fun navBtn(text: String, action: () -> Unit) = label(text, 20f, textMain, true).apply {
            gravity = Gravity.CENTER
            setPadding(26, 10, 26, 10)
            setOnClickListener { action() }
        }
        nav.addView(navBtn("‹") { currentDate = shiftDate(-1); render() })
        val dateLabel = label("📅  " + prettyDate(currentDate), 17f, textMain, true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { pickDate() }
        }
        nav.addView(dateLabel)
        nav.addView(navBtn("›") {
            if (currentDate < todayStr()) { currentDate = shiftDate(1); render() }
        })
        nav.addView(label("আজ", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(accent, 56f)
            setPadding(44, 20, 44, 20)
            setOnClickListener { currentDate = todayStr(); render() }
        })
        content.addView(nav)

        // Hero: cash total
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(0, 122, 255), Color.rgb(48, 176, 199))
            ).apply { cornerRadius = 44f }
            setPadding(40, 34, 40, 34)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 24) }
        }
        hero.addView(label("ক্যাশ মোট", 15f, Color.argb(220, 255, 255, 255)))
        hero.addView(label(taka(cashTotal()), 32f, Color.WHITE, true))
        val heroSub = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        heroSub.addView(label("ক্যাশ ইন ${taka(cashInTotal())}", 14f, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        heroSub.addView(label("ক্যাশ আউট ${taka(totalOf("cash_out"))}", 14f, Color.WHITE))
        hero.addView(heroSub)
        content.addView(hero)

        // All-open / all-closed toggle (iOS segmented pill). The choice is
        // saved, so it stays as left when the app is reopened. Tapping a
        // single tile below still opens/closes just that one.
        val allOpen = expandedTypes.containsAll(allDetailTypes)
        val allClosed = expandedTypes.isEmpty()
        val toggleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(card, 56f)
            setPadding(10, 10, 10, 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 16) }
        }
        fun toggleBtn(text: String, active: Boolean, action: () -> Unit) =
            label(text, 15f, if (active) Color.WHITE else textMuted, true).apply {
                gravity = Gravity.CENTER
                background = rounded(if (active) accent else Color.TRANSPARENT, 46f)
                setPadding(20, 22, 20, 22)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener { action() }
            }
        toggleBar.addView(toggleBtn("সব খোলা", allOpen) {
            expandedTypes.clear()
            expandedTypes.addAll(allDetailTypes)
            saveExpanded(); render()
        })
        toggleBar.addView(toggleBtn("সব বন্ধ", allClosed) {
            expandedTypes.clear()
            saveExpanded(); render()
        })
        content.addView(toggleBar)

        // Shortcut tiles: tap tile = open/close that type's detail below;
        // small + at top corner = add/edit.
        val tileData = listOf(
            Triple("cash_in", "ক্যাশ ইন", green),
            Triple("cash_out", "ক্যাশ আউট", red),
            Triple("print", "প্রিন্ট", Color.rgb(0, 122, 255)),
            Triple("recharge", "মোবাইল রিচার্জ", Color.rgb(0, 199, 190)),
            Triple("send", "Send Money", Color.rgb(255, 149, 0)),
            Triple("held", "মোবাইলে আছে", purple)
        )
        for (chunk in tileData.chunked(3)) {
            val tiles = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, 16) }
            }
            for ((type, name, color) in chunk) {
                val amount = when (type) {
                    "cash_in" -> cashInTotal()
                    "held" -> heldLines().sumOf { it.second }
                    else -> totalOf(type)
                }
                val count = if (type == "held") heldLines().size else dayEntries(type).size
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(card, 40f,
                        if (type in expandedTypes) color else Color.TRANSPARENT)
                    setPadding(26, 24, 26, 24)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { setMargins(5, 0, 5, 0) }
                    setOnClickListener {
                        if (type in expandedTypes) expandedTypes.remove(type)
                        else expandedTypes.add(type)
                        saveExpanded(); render()
                    }
                }
                val tileHead = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                tileHead.addView(label(name, 14f, textMain, true).apply {
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                tileHead.addView(label("＋", 13f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                    }
                    layoutParams = LinearLayout.LayoutParams(56, 56)
                    setOnClickListener {
                        if (type == "held") editEntry(null, "cash_in") else editEntry(null, type)
                    }
                })
                tile.addView(tileHead)
                tile.addView(label(taka(amount), 17f, color, true).apply { setPadding(0, 8, 0, 4) })
                tile.addView(label(
                    "${bn(count)}টা লাইন  ${if (type in expandedTypes) "▾ খোলা" else "▸ বন্ধ"}",
                    12f, if (type in expandedTypes) color else textMuted))
                tiles.addView(tile)
            }
            content.addView(tiles)
        }
        // Details of every open shortcut, in tile order, below the tiles.
        // All open = the full old view (with the summary at the end);
        // all closed = tiles only.
        for (type in allDetailTypes) {
            if (type !in expandedTypes) continue
            when (type) {
                "cash_in" -> content.addView(cashInCard())
                "cash_out" -> content.addView(simpleCard("ক্যাশ আউট", "cash_out", red))
                "print" -> content.addView(simpleCard("প্রিন্ট", "print", Color.rgb(0, 122, 255)))
                "recharge" -> content.addView(simpleCard("মোবাইল রিচার্জ", "recharge", Color.rgb(0, 199, 190)))
                "send" -> content.addView(simpleCard("Send Money", "send", Color.rgb(255, 149, 0)))
                "held" -> content.addView(heldCard())
            }
        }
        if (expandedTypes.containsAll(allDetailTypes)) {
            content.addView(summaryCard())
        }
    }

    private fun entryLine(e: Entry, index: Int, amountColor: Int): View {
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val main = StringBuilder("${bn(index + 1)}")
        if (e.medium.isNotEmpty()) main.append("  ● ${e.medium}")
        if (e.personal) main.append("  Personal")
        if (e.type == "cash_in" && e.personal) main.append(" B2B")
        if (e.lastDigit.isNotEmpty()) main.append(" (${bn(e.lastDigit)})")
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
            card.addView(label("${bn(0)}টা লাইন", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
            return card
        }
        val groups = list.groupBy { it.name.ifEmpty { "নাম ছাড়া" } }
        for ((name, group) in groups) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.TRANSPARENT, 28f,
                    if (dark) Color.rgb(56, 56, 58) else Color.rgb(198, 198, 200))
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
            card.addView(label("${bn(0)}টা লাইন", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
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
            card.addView(label("${bn(0)}টা লাইন", 14f, textMuted).apply { setPadding(0, 14, 0, 0) })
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
            card.addView(row(label(name, 15f, textMain),
                label("$sign " + taka(amount), 16f, color, true)).apply { setPadding(0, 10, 0, 10) })
        }
        line("＋", "ক্যাশ ইন", cashInTotal(), green)
        line("−", "ক্যাশ আউট", totalOf("cash_out"), red)
        line("＋", "প্রিন্ট", totalOf("print"), Color.rgb(0, 122, 255))
        line("＋", "মোবাইল রিচার্জ", totalOf("recharge"), Color.rgb(0, 199, 190))
        line("＋", "Send Money", totalOf("send"), Color.rgb(255, 149, 0))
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
        // iOS-style sheet: rounded card, coloured icon circles, chevrons.
        // Same design to be used in the Space (dokaaner-hisaab) add dialog.
        data class Opt(val type: String, val name: String, val icon: String, val color: Int)
        val options = listOf(
            Opt("cash_in", "ক্যাশ ইন", "↓", green),
            Opt("cash_out", "ক্যাশ আউট", "↑", red),
            Opt("print", "প্রিন্ট", "⎙", Color.rgb(0, 122, 255)),
            Opt("recharge", "মোবাইল রিচার্জ", "▣", Color.rgb(0, 199, 190)),
            Opt("send", "Send Money", "➤", Color.rgb(255, 149, 0))
        )
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 56f)
            setPadding(44, 40, 44, 36)
        }
        sheet.addView(label("কী যোগ করবে?", 20f, textMain, true))
        sheet.addView(label("একটা বেছে নাও", 14f, textMuted).apply { setPadding(0, 8, 0, 28) })
        lateinit var dialog: AlertDialog
        for ((index, opt) in options.withIndex()) {
            val iconCircle = label(opt.icon, 19f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(opt.color)
                }
                layoutParams = LinearLayout.LayoutParams(104, 104)
            }
            val nameLabel = label(opt.name, 17f, textMain, true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(32, 0, 0, 0) }
            }
            val chevron = label("›", 22f, textMuted, true)
            val itemRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(chipBg, 36f)
                setPadding(28, 26, 32, 26)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (index > 0) setMargins(0, 18, 0, 0) }
                addView(iconCircle)
                addView(nameLabel)
                addView(chevron)
                setOnClickListener {
                    dialog.dismiss()
                    editEntry(null, opt.type)
                }
            }
            sheet.addView(itemRow)
        }
        sheet.addView(label("বাতিল", 16f, accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, 36, 0, 8)
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this).setView(sheet).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
    }

    private fun editEntry(existing: Entry?, type: String, reuseOpen: Boolean = false) {
        val titles = listOf(
            "cash_in" to "ক্যাশ ইন", "cash_out" to "ক্যাশ আউট", "print" to "প্রিন্ট",
            "recharge" to "মোবাইল রিচার্জ", "send" to "Send Money"
        )
        val typeColors = mapOf(
            "cash_in" to green, "cash_out" to red, "print" to Color.rgb(0, 122, 255),
            "recharge" to Color.rgb(0, 199, 190), "send" to Color.rgb(255, 149, 0)
        )
        val selColor = typeColors[type] ?: accent
        var selectedMedium = existing?.medium?.ifEmpty { "বিকাশ" } ?: "বিকাশ"
        var personal = existing?.personal ?: false

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 48f)
            setPadding(36, 30, 36, 30)
        }
        lateinit var dialog: AlertDialog
        val headerRight = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(prettyDate(currentDate), 14f, textMuted))
            addView(label("✕", 17f, textMuted, true).apply {
                gravity = Gravity.CENTER
                background = rounded(chipBg, 40f)
                setPadding(26, 12, 26, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(18, 0, 0, 0) }
                setOnClickListener { dialog.dismiss() }
            })
        }
        form.addView(row(
            label("✎  এডিট", 19f, textMain, true),
            headerRight
        ))

        // Tab chips: normal rounded corners, single line, never oval/wrapped
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 8)
        }
        val tabScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        }
        for ((t, name) in titles) {
            val selected = t == type
            tabRow.addView(label(name, 14f, if (selected) Color.WHITE else textMuted, true).apply {
                maxLines = 1
                gravity = Gravity.CENTER
                background = rounded(if (selected) (typeColors[t] ?: accent) else chipBg, 26f)
                setPadding(30, 20, 30, 20)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 12, 0) }
                setOnClickListener {
                    if (!selected) editEntry(null, t, reuseOpen = true)
                }
            })
        }
        form.addView(tabScroll)

        fun field(hint: String, value: String, numeric: Boolean = false): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                textSize = 16f
                setTextColor(textMain)
                setHintTextColor(textMuted)
                background = rounded(chipBg, 28f)
                setPadding(30, 26, 30, 26)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
            }

        // Amount + digit side by side, save + button
        val amountField = field("টাকা", existing?.amount?.toString() ?: "", true)
        var digitField: EditText? = null
        val amountRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 16, 0, 0)
        }
        amountField.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f)
        amountRow.addView(amountField)
        if (type == "cash_out" || type == "recharge" || type == "send") {
            digitField = field("ডিজিট", existing?.lastDigit ?: "", true)
            digitField.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(14, 0, 0, 0) }
            amountRow.addView(digitField)
        }
        form.addView(amountRow)

        var nameField: AutoCompleteTextView? = null
        if (type == "cash_in") {
            val names = (entries.filter { it.type == "cash_in" }.map { it.name } +
                listOf("কাস্টমার")).filter { it.isNotEmpty() }.distinct()
            nameField = AutoCompleteTextView(this).apply {
                hint = "নাম"
                setText(existing?.name ?: "")
                textSize = 16f
                setTextColor(textMain)
                setHintTextColor(textMuted)
                background = rounded(chipBg, 28f)
                setPadding(30, 26, 30, 26)
                setAdapter(ArrayAdapter(this@MainActivity,
                    android.R.layout.simple_dropdown_item_1line, names))
                threshold = 0
                setOnClickListener { showDropDown() }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 14, 0, 0) }
            }
            form.addView(nameField)
        }

        // Medium chips
        if (type != "print") {
            val mediumRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 22, 0, 0)
            }
            mediumRow.addView(label("মাধ্যম", 14f, textMuted, true).apply {
                setPadding(0, 0, 16, 0)
            })
            val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun refreshChips() {
                chips.removeAllViews()
                for (m in listOf("বিকাশ", "নগদ", "রকেট", "উপায়", "অন্য")) {
                    val selected = m == selectedMedium
                    chips.addView(label("● $m", 14f,
                        if (selected) Color.WHITE else textMain, selected).apply {
                        maxLines = 1
                        background = rounded(if (selected) selColor else chipBg, 40f)
                        setPadding(28, 18, 28, 18)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, 10, 0) }
                        setOnClickListener { selectedMedium = m; refreshChips() }
                    })
                }
            }
            refreshChips()
            mediumRow.addView(android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(chips)
            })
            form.addView(mediumRow)

            // Personal chip
            lateinit var personalChip: TextView
            fun refreshPersonal() {
                personalChip.text = if (type == "cash_in") "Personal (B2B)" else "Personal"
                personalChip.setTextColor(if (personal) Color.WHITE else textMuted)
                personalChip.background = rounded(if (personal) purple else chipBg, 40f)
            }
            personalChip = label("Personal", 14f, textMuted, true).apply {
                gravity = Gravity.CENTER
                setPadding(44, 20, 44, 20)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 18, 0, 0) }
                setOnClickListener { personal = !personal; refreshPersonal() }
            }
            refreshPersonal()
            form.addView(personalChip)
        }

        var commentField: EditText? = null
        if (type == "cash_in") {
            commentField = field("কমেন্ট (ঐচ্ছিক)", existing?.comment ?: "")
            commentField.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 14, 0, 0) }
            form.addView(commentField)
        }

        // Existing lines of this type, tap to edit
        val lines = dayEntries(type)
        if (lines.isNotEmpty()) {
            form.addView(View(this).apply {
                setBackgroundColor(if (dark) Color.rgb(56, 56, 58) else Color.rgb(198, 198, 200))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 2
                ).apply { setMargins(0, 26, 0, 6) }
            })
            lines.forEachIndexed { i, e ->
                val left = StringBuilder("${bn(i + 1)}")
                if (e.medium.isNotEmpty()) left.append("   ● ")
                if (e.personal) left.append("Personal")
                else if (e.medium.isNotEmpty()) left.append(e.medium)
                if (e.lastDigit.isNotEmpty()) left.append(" (${bn(e.lastDigit)})")
                form.addView(row(
                    label(left.toString(), 15f, if (e.personal) purple else textMain),
                    label("${taka(e.amount)}  ✎", 16f, selColor, true)
                ).apply {
                    setPadding(0, 14, 0, 14)
                    setOnClickListener { editEntry(e, e.type, reuseOpen = true) }
                })
            }
        }

        // Action buttons inside the card, with backgrounds (never floating text)
        fun actionButton(text: String, bg: Int, fg: Int, weight: Float): TextView =
            label(text, 16f, fg, true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                background = rounded(bg, 30f)
                setPadding(20, 30, 20, 30)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, weight
                ).apply { setMargins(6, 0, 6, 0) }
            }
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 30, 0, 4)
        }
        if (existing != null) {
            buttonRow.addView(actionButton("মুছো",
                if (dark) Color.rgb(74, 32, 38) else Color.rgb(254, 226, 226), red, 1f).apply {
                setOnClickListener {
                    entries.remove(existing)
                    save(); render()
                    dialog.dismiss()
                }
            })
        }
        buttonRow.addView(actionButton("বাতিল", chipBg, textMain, 1f).apply {
            setOnClickListener { dialog.dismiss() }
        })
        buttonRow.addView(actionButton(
            if (existing == null) "＋ যোগ করো" else "সেভ", selColor, Color.WHITE, 1.4f).apply {
            setOnClickListener {
                val amount = amountField.text.toString().toIntOrNull()
                if (amount == null || amount <= 0) {
                    Toast.makeText(this@MainActivity, "টাকার অঙ্ক ঠিকমতো দাও",
                        Toast.LENGTH_SHORT).show()
                    amountField.requestFocus()
                    return@setOnClickListener
                }
                val e = existing ?: Entry(UUID.randomUUID().toString(), type, currentDate,
                    "", "", "", 0, false, "")
                e.type = type
                e.amount = amount
                e.name = nameField?.text?.toString()?.trim() ?: ""
                e.medium = if (type == "print") "" else selectedMedium
                e.lastDigit = digitField?.text?.toString()?.trim() ?: ""
                e.personal = if (type == "print") false else personal
                e.comment = commentField?.text?.toString()?.trim() ?: ""
                if (existing == null) entries.add(e)
                save(); render()
                dialog.dismiss()
            }
        })
        form.addView(buttonRow)

        val scroll = ScrollView(this).apply { addView(form) }
        val openDialog = editDialog
        val holder = editHolder
        if (reuseOpen && openDialog != null && openDialog.isShowing && holder != null) {
            // Already open: swap only the form inside the same dialog.
            // No dismiss/show, so the open animation does not replay.
            dialog = openDialog
            holder.removeAllViews()
            holder.addView(scroll)
            amountField.requestFocus()
            amountField.setSelection(amountField.text.length)
            return
        }
        val newHolder = FrameLayout(this).apply { addView(scroll) }
        editHolder = newHolder
        dialog = AlertDialog.Builder(this).setView(newHolder).create()
        editDialog = dialog
        dialog.setOnDismissListener { editDialog = null; editHolder = null }
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        // Dim behind the edit card. Window blur (FLAG_BLUR_BEHIND /
        // setBackgroundBlurRadius) crashed the app on POCO X5 (MIUI) when
        // opening edit in v1.5.0, so it is removed; dim only, guarded.
        try {
            dialog.window?.let { w ->
                w.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                w.attributes = w.attributes.apply { dimAmount = 0.55f }
            }
        } catch (e: Exception) {
            // Never let window decoration crash the edit dialog.
        }
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.show()
        // Focus the amount field and open the keyboard right away
        amountField.requestFocus()
        amountField.setSelection(amountField.text.length)
        amountField.postDelayed({
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(amountField, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    // ---------- share image ----------

    /** Share image, approved v7 light layout: title left with the date
     *  under it, cash total in a light-blue badge top-right; cash in/out
     *  side by side with the big total under each title, then the lines;
     *  print / recharge / Send Money in three columns with big totals;
     *  held card only when non-empty; summary with coloured dots and the
     *  +/- sign left of the amount; green cash-total band at the end.
     *  Cash-out lines are one line: "১ • বিকাশ (৪১)" left, amount right. */
    private fun shareImage() {
        val width = 1080
        val margin = 46f
        val gap = 30f
        val ink = Color.rgb(24, 24, 32)
        val rowInk = Color.rgb(55, 58, 70)
        val muted = Color.rgb(100, 116, 139)
        val cardBg = Color.WHITE
        val cardBorder = Color.rgb(226, 228, 238)
        val pageBg = Color.rgb(245, 246, 250)
        val greenC = Color.rgb(22, 163, 74)
        val redC = Color.rgb(220, 38, 38)
        val blueC = Color.rgb(37, 99, 235)
        val tealC = Color.rgb(13, 148, 136)
        val orangeC = Color.rgb(217, 119, 6)
        val purpleC = Color.rgb(147, 51, 234)
        val badgeBg = Color.rgb(224, 231, 255)
        val badgeLabel = Color.rgb(99, 102, 241)
        val badgeInk = Color.rgb(49, 46, 129)
        val bandBg = Color.rgb(21, 128, 61)

        fun paint(size: Float, color: Int, bold: Boolean = false) =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size
                this.color = color
                typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }

        // Colour rule (one system, every card): main/total amounts in the
        // dark category colour, bold; sub-entry amounts in a lighter shade
        // of the same colour, regular weight.
        fun light(c: Int) = Color.rgb(
            Color.red(c) + (255 - Color.red(c)) * 45 / 100,
            Color.green(c) + (255 - Color.green(c)) * 45 / 100,
            Color.blue(c) + (255 - Color.blue(c)) * 45 / 100)

        // Measure sections first so the image height fits the cards.
        val cashIn = dayEntries("cash_in")
        val cashOut = dayEntries("cash_out")
        val groups = cashIn.groupBy { it.name.ifEmpty { "নাম ছাড়া" } }
        // Each name group sits in its own bordered box: rows + box padding,
        // with a gap between groups so groups stay clearly separate.
        val inContentH = if (groups.isEmpty()) 56f
            else groups.values.sumOf { (1 + it.size) * 56 + 42 } - 18f
        val outRows = maxOf(1, cashOut.size)
        val pairH = 210f + maxOf(inContentH, outRows * 56f) + 30f
        val trioTypes = listOf("print", "recharge", "send")
        val trioRows = maxOf(1, trioTypes.maxOf { dayEntries(it).size })
        val trioH = 76f + 70f + 72f + (trioRows - 1) * 52f + 47f
        val held = heldLines()
        val heldH = if (held.isEmpty()) 0f
            else 76f + 80f + (held.size - 1) * 57f + 37f
        val summaryH = 76f + 82f + 4 * 58f + 20f + 85f + 46f
        val headerH = 220f
        val height = (headerH + pairH + gap + trioH + gap +
            (if (heldH > 0) heldH + gap else 0f) + summaryH + margin).toInt()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(pageBg)

        fun card(x: Float, y: Float, w: Float, h: Float) {
            // Soft shadow, then the white card with a light border.
            canvas.drawRoundRect(x, y + 6f, x + w, y + h + 6f, 32f, 32f,
                paint(1f, Color.argb(18, 30, 41, 59)).apply { style = Paint.Style.FILL })
            canvas.drawRoundRect(x, y, x + w, y + h, 32f, 32f,
                paint(1f, cardBg).apply { style = Paint.Style.FILL })
            canvas.drawRoundRect(x + 1f, y + 1f, x + w - 1f, y + h - 1f, 32f, 32f,
                paint(1f, cardBorder).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                })
        }
        fun text(t: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false) {
            canvas.drawText(t, x, y, paint(size, color, bold))
        }
        fun right(t: String, xRight: Float, y: Float, size: Float, color: Int, bold: Boolean = false) {
            val pt = paint(size, color, bold)
            canvas.drawText(t, xRight - pt.measureText(t), y, pt)
        }
        /** Left text shrunk just enough to fit maxW (long names/lines). */
        fun textFit(t: String, x: Float, y: Float, maxW: Float,
                    size: Float, color: Int, bold: Boolean = false) {
            var s = size
            while (s > 24f && paint(s, color, bold).measureText(t) > maxW) s -= 2f
            text(t, x, y, s, color, bold)
        }
        fun rightFit(t: String, xRight: Float, y: Float, maxW: Float,
                     size: Float, color: Int, bold: Boolean = false) {
            var s = size
            while (s > 24f && paint(s, color, bold).measureText(t) > maxW) s -= 2f
            right(t, xRight, y, s, color, bold)
        }
        fun centerFit(t: String, cx: Float, y: Float, maxW: Float,
                      size: Float, color: Int, bold: Boolean = false) {
            var s = size
            while (s > 24f && paint(s, color, bold).measureText(t) > maxW) s -= 2f
            val pt = paint(s, color, bold)
            canvas.drawText(t, cx - pt.measureText(t) / 2f, y, pt)
        }

        // Title left, date under it; cash total badge top-right.
        text("দোকানের হিসাব", margin, 112f, 60f, ink, true)
        text(prettyDate(currentDate), margin, 168f, 36f, muted)
        val badgeW = 300f
        val badgeX = width - margin - badgeW
        canvas.drawRoundRect(badgeX, margin, badgeX + badgeW, margin + 122f, 28f, 28f,
            paint(1f, badgeBg).apply { style = Paint.Style.FILL })
        centerFit("ক্যাশ মোট", badgeX + badgeW / 2f, margin + 52f, badgeW - 32f, 34f, badgeLabel)
        centerFit(taka(cashTotal()), badgeX + badgeW / 2f, margin + 104f,
            badgeW - 32f, 46f, badgeInk, true)

        var y = headerH
        val contentW = width - margin * 2
        val halfW = (contentW - gap) / 2f
        val pad = 34f

        // Cash in | Cash out side by side, big total under each title.
        card(margin, y, halfW, pairH)
        card(margin + halfW + gap, y, halfW, pairH)
        text("ক্যাশ ইন", margin + pad, y + 72f, 42f, ink, true)
        text(taka(cashInTotal()), margin + pad, y + 144f, 54f, greenC, true)
        var ly = y + 210f
        if (groups.isEmpty()) {
            textFit("কোনো লেনদেন নেই", margin + pad, ly, halfW - pad * 2, 36f, muted)
        }
        for ((name, group) in groups) {
            // Bordered box around each name group, gap before the next group.
            val boxTop = ly - 42f
            val boxH = (1 + group.size) * 56f + 24f
            canvas.drawRoundRect(margin + pad - 14f, boxTop,
                margin + halfW - pad + 14f, boxTop + boxH, 20f, 20f,
                paint(1f, Color.rgb(198, 200, 214)).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2.5f
                })
            val groupAmt = taka(group.filter { !it.personal }.sumOf { it.amount })
            val amtW = paint(38f, greenC, true).measureText(groupAmt)
            textFit(name, margin + pad, ly, halfW - pad * 2 - amtW - 16f, 37f, rowInk, true)
            right(groupAmt, margin + halfW - pad, ly, 38f, greenC, true)
            ly += 56f
            group.forEachIndexed { i, e ->
                val left = "${bn(i + 1)} • ${e.medium}" +
                    if (e.personal) " Personal B2B" else ""
                val amt = taka(e.amount)
                val subC = light(if (e.personal) redC else greenC)
                val aw = paint(38f, subC).measureText(amt)
                textFit(left, margin + pad, ly, halfW - pad * 2 - aw - 16f, 37f,
                    if (e.personal) purpleC else rowInk)
                right(amt, margin + halfW - pad, ly, 38f, subC)
                ly += 56f
            }
            ly += 42f
        }

        val outX = margin + halfW + gap
        text("ক্যাশ আউট", outX + pad, y + 72f, 42f, ink, true)
        text(taka(totalOf("cash_out")), outX + pad, y + 144f, 54f, redC, true)
        ly = y + 210f
        if (cashOut.isEmpty()) {
            textFit("কোনো লেনদেন নেই", outX + pad, ly, halfW - pad * 2, 36f, muted)
        }
        cashOut.forEachIndexed { i, e ->
            // One line: serial • medium (last number) left, amount right.
            val left = "${bn(i + 1)} • ${e.medium}" +
                (if (e.lastDigit.isNotEmpty()) " (${bn(e.lastDigit)})" else "") +
                (if (e.personal) " Personal" else "")
            val amt = taka(e.amount)
            val aw = paint(38f, light(redC)).measureText(amt)
            textFit(left, outX + pad, ly, halfW - pad * 2 - aw - 16f, 37f,
                if (e.personal) purpleC else rowInk)
            right(amt, outX + halfW - pad, ly, 38f, light(redC))
            ly += 56f
        }
        y += pairH + gap

        // Print | Mobile recharge | Send Money, three equal columns.
        val trioW = (contentW - gap * 2) / 3f
        val trio = listOf(
            Triple("প্রিন্ট", "print", blueC),
            Triple("মোবাইল রিচার্জ", "recharge", tealC),
            Triple("Send Money", "send", orangeC)
        )
        var tx = margin
        for ((title, type, color) in trio) {
            card(tx, y, trioW, trioH)
            textFit(title, tx + pad, y + 76f, trioW - pad * 2, 38f, ink, true)
            textFit(taka(totalOf(type)), tx + pad, y + 146f, trioW - pad * 2, 52f, color, true)
            var ry = y + 218f
            val list = dayEntries(type)
            if (list.isEmpty()) {
                textFit("কোনো লেনদেন নেই", tx + pad, ry, trioW - pad * 2, 34f, muted)
            }
            for (e in list) {
                val line = when {
                    type == "print" -> taka(e.amount)
                    e.personal -> "Personal ${bn(e.amount)}"
                    else -> "${e.medium} ${bn(e.amount)}"
                }
                textFit(line, tx + pad, ry, trioW - pad * 2, 36f, light(color))
                ry += 52f
            }
            tx += trioW + gap
        }
        y += trioH + gap

        // Held card only when non-empty.
        if (held.isNotEmpty()) {
            card(margin, y, contentW, heldH)
            text("মোবাইলে আছে", margin + pad, y + 76f, 44f, ink, true)
            rightFit(taka(held.sumOf { it.second }), width - margin - pad, y + 76f,
                contentW * 0.4f, 48f, purpleC, true)
            var hy = y + 156f
            for ((t, amount) in held) {
                val amt = taka(amount)
                val aw = paint(38f, light(purpleC)).measureText(amt)
                textFit(t, margin + pad, hy, contentW - pad * 2 - aw - 20f, 37f, rowInk)
                right(amt, width - margin - pad, hy, 38f, light(purpleC))
                hy += 57f
            }
            y += heldH + gap
        }

        // Summary with coloured dots, +/- left of the amount, green band.
        card(margin, y, contentW, summaryH)
        text("সব মিলিয়ে হিসাব", margin + pad, y + 76f, 44f, ink, true)
        var sy = y + 158f
        val rows = listOf(
            Triple("ক্যাশ ইন", "+ " + taka(cashInTotal()), greenC),
            Triple("ক্যাশ আউট", "- " + taka(totalOf("cash_out")), redC),
            Triple("প্রিন্ট", "+ " + taka(totalOf("print")), blueC),
            Triple("মোবাইল রিচার্জ", "+ " + taka(totalOf("recharge")), tealC),
            Triple("Send Money", "+ " + taka(totalOf("send")), orangeC)
        )
        for ((name, amt, color) in rows) {
            canvas.drawCircle(margin + pad + 10f, sy - 13f, 10f,
                paint(1f, color).apply { style = Paint.Style.FILL })
            text(name, margin + pad + 42f, sy, 38f, rowInk)
            right(amt, width - margin - pad, sy, 40f, color, true)
            sy += 58f
        }
        val bandY = y + summaryH - 46f - 85f
        canvas.drawRoundRect(margin + 26f, bandY, width - margin - 26f, bandY + 85f,
            24f, 24f, paint(1f, bandBg).apply { style = Paint.Style.FILL })
        text("ক্যাশ মোট", margin + 26f + 30f, bandY + 58f, 40f, Color.WHITE, true)
        rightFit(taka(cashTotal()), width - margin - 26f - 30f, bandY + 60f,
            contentW * 0.45f, 46f, Color.WHITE, true)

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
