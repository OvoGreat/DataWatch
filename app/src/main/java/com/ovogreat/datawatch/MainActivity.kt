package com.ovogreat.datawatch

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.text.InputType
import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.format.Formatter
import android.widget.*
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.TrafficStats
import android.os.SystemClock
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.format.DateFormat
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import java.util.Calendar
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private data class Row(val name: String, val pkg: String?, val today: Long, val new: Long)

    private val handler = Handler(Looper.getMainLooper())
    private val baseline = HashMap<Int, Long>()
    private var firstLoad = true
    private var loading = false
    private var daysAgo = 0
    private lateinit var plan: TextView
    private var planDays = listOf<Pair<String, Long>>()
    private val prefs by lazy { getSharedPreferences("plan", MODE_PRIVATE) }
    private lateinit var dayLabel: TextView
    private var rows = listOf<Row>()
    private lateinit var header: TextView
    private val adapter = Rows()
    private lateinit var speed: TextView
    private var lastRx = 0L
    private var lastTx = 0L
    private var lastTime = 0L

    private val dark get() = resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val page get() = Color.parseColor(if (dark) "#000000" else "#F2F2F7")
    private val card get() = Color.parseColor(if (dark) "#1C1C1E" else "#FFFFFF")
    private val ink get() = if (dark) Color.WHITE else Color.BLACK
    private val grey = Color.parseColor("#8E8E93")

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
    }

    private val ticker = object : Runnable {
        override fun run() {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            val now = SystemClock.elapsedRealtime()
            if (lastTime > 0 && now > lastTime) {
                val down = (rx - lastRx).coerceAtLeast(0) * 1000 / (now - lastTime)
                val up = (tx - lastTx).coerceAtLeast(0) * 1000 / (now - lastTime)
                speed.text = "Download: ${size(down)}/s\nUpload: ${size(up)}/s"
            }
            lastRx = rx
            lastTx = tx
            lastTime = now
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun size(b: Long) = Formatter.formatShortFileSize(this, b)

    private val refresh = object : Runnable {
        override fun run() {
            load()
            handler.postDelayed(this, 5000)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        fun label(sp: Float, color: Int) = TextView(this).apply {
            textSize = sp
            setTextColor(color)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val title = label(32f, ink).apply {
            text = "Data Watch"
            typeface = Typeface.DEFAULT_BOLD
        }
        speed = label(22f, Color.parseColor("#007AFF")).apply {
            text = "Measuring speed…"
            background = rounded(card)
        }
        header = label(15f, ink).apply { background = rounded(card) }
        header.setOnLongClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            true
        }
        plan = label(15f, ink).apply {
            background = rounded(card)
            visibility = View.GONE
            setOnClickListener { editPlan() }
        }
        val list = ListView(this).apply {
            setPadding(0, 0, 0, dp(80))
            clipToPadding = false
            background = rounded(card)
            clipToOutline = true
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, i, _ ->
            rows.getOrNull(i)?.pkg?.let {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$it")))
            }
        }
        header.setOnClickListener {
            if (!hasAccess()) startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        window.statusBarColor = page
        window.navigationBarColor = page
        if (!dark) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        dayLabel = label(15f, ink).apply { gravity = Gravity.CENTER }
        fun dayButton(name: String, step: Int) = label(15f, Color.parseColor("#007AFF")).apply {
            text = name
            setOnClickListener { changeDay(step) }
        }
        val days = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card)
            addView(dayButton("Previous", 1))
            addView(dayLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(dayButton("Next", -1))
        }
        dayLabel.text = dayName()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(page)
            setPadding(dp(16), 0, dp(16), dp(16))
            addView(title)
            for (view in listOf(speed, days, header, plan)) {
                addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val add = TextView(this).apply {
            text = "+"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Set a data plan"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#007AFF"))
            }
            elevation = dp(6).toFloat()
            setOnClickListener { editPlan() }
        }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(page)
            addView(content, FrameLayout.LayoutParams(-1, -1))
            addView(add, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(24), dp(24))
            })
        })
    }

    private fun dayStart(back: Int) = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, -back)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun dayName() = when (daysAgo) {
        0 -> "Today"
        1 -> "Yesterday"
        else -> DateFormat.format("EEE, d MMM", dayStart(daysAgo)).toString()
    }

    private fun changeDay(step: Int) {
        val next = (daysAgo + step).coerceIn(0, 89)
        if (next == daysAgo) return
        daysAgo = next
        dayLabel.text = dayName()
        rows = listOf()
        adapter.notifyDataSetChanged()
        header.text = "Loading…"
        load()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
        if (prefs.getInt("mb", 0) > 0) AlertJob.schedule(this)
        lastTime = 0L
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(ticker)
    }

    private fun hasAccess() = getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
    ) == AppOpsManager.MODE_ALLOWED

    private fun dayText(time: Long) = DateFormat.format("EEE, d MMM", time).toString()

    private fun readPlan(): List<Pair<String, Long>> {
        val now = System.currentTimeMillis()
        return AlertJob.windows(prefs).filter { it.first < now }.map { (from, to) ->
            dayText(from) to usage(from, minOf(to, now)).values.sum()
        }
    }

    private fun clock(minutes: Int): String {
        val time = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minutes / 60)
            set(Calendar.MINUTE, minutes % 60)
        }
        return DateFormat.getTimeFormat(this).format(time.time)
    }

    private fun showPlan() {
        val limit = prefs.getInt("mb", 0) * 1_000_000L
        plan.visibility = if (limit == 0L) View.GONE else View.VISIBLE
        if (limit == 0L) return
        val used = planDays.sumOf { it.second }
        val now = System.currentTimeMillis()
        val daysLeft = AlertJob.windows(prefs).count { it.second > now }
        val left = when {
            used > limit -> "${size(used - limit)} over your plan"
            daysLeft == 0 -> "Plan period ended with ${size(limit - used)} unused"
            daysLeft > 1 -> "${size(limit - used)} left, about ${size((limit - used) / daysLeft)} a day"
            else -> "${size(limit - used)} left"
        }
        val from = prefs.getInt("from", -1)
        val hours = if (from < 0) "all day" else "${clock(from)} to ${clock(prefs.getInt("to", 0))}"
        plan.text = "Plan: ${size(used)} of ${size(limit)} used\n$left\n" +
            "${prefs.getInt("days", 1)} day(s) from ${dayText(prefs.getLong("start", 0L))}, $hours"
        plan.setTextColor(if (used * 10 >= limit * 8) Color.rgb(229, 57, 53) else ink)
    }

    private fun editPlan() {
        val amount = EditText(this).apply {
            hint = "Plan size in GB, for example 1.5"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            if (prefs.getInt("mb", 0) > 0) setText((prefs.getInt("mb", 0) / 1000.0).toString())
        }
        val length = EditText(this).apply {
            hint = "Number of days (1 to 31)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("days", 1).toString())
        }
        var from = prefs.getInt("from", -1).let { if (it < 0) 23 * 60 else it }
        var to = prefs.getInt("to", -1).let { if (it < 0) 6 * 60 else it }
        fun timeButton(name: String, value: () -> Int, save: (Int) -> Unit) = Button(this).apply {
            text = "$name: ${clock(value())}"
            setOnClickListener {
                TimePickerDialog(this@MainActivity, { _, hour, minute ->
                    save(hour * 60 + minute)
                    text = "$name: ${clock(value())}"
                }, value() / 60, value() % 60, false).show()
            }
        }
        val startButton = timeButton("Start time", { from }, { from = it })
        val endButton = timeButton("End time", { to }, { to = it })
        val timed = CheckBox(this).apply {
            text = "Only count between certain hours"
            setOnCheckedChangeListener { _, on ->
                val visible = if (on) View.VISIBLE else View.GONE
                startButton.visibility = visible
                endButton.visibility = visible
            }
        }
        startButton.visibility = View.GONE
        endButton.visibility = View.GONE
        timed.isChecked = prefs.getInt("from", -1) >= 0
        val start = dayStart(daysAgo)
        val history = planDays.joinToString("\n") { "${it.first}: ${size(it.second)}" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@MainActivity).apply { text = "Saving starts the plan on ${dayText(start)}." })
            addView(amount)
            addView(length)
            addView(timed)
            addView(startButton)
            addView(endButton)
            addView(TextView(this@MainActivity).apply { text = history })
        }
        AlertDialog.Builder(this)
            .setTitle("Data plan")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val mb = ((amount.text.toString().toDoubleOrNull() ?: 0.0) * 1000).toInt()
                val count = (length.text.toString().toIntOrNull() ?: 1).coerceIn(1, 31)
                if (mb <= 0) {
                    Toast.makeText(this, "Not saved. Enter a plan size.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                prefs.edit().putInt("mb", mb).putInt("days", count).putLong("start", start)
                    .putInt("from", if (timed.isChecked) from else -1)
                    .putInt("to", if (timed.isChecked) to else -1)
                    .putInt("alerted", 0).apply()
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
                }
                AlertJob.schedule(this)
                planDays = listOf()
                plan.visibility = View.VISIBLE
                plan.text = "Adding up your plan…"
                load()
            }
            .setNeutralButton("Remove plan") { _, _ ->
                prefs.edit().clear().apply()
                AlertJob.cancel(this)
                planDays = listOf()
                showPlan()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun load() {
        if (!hasAccess()) {
            header.text = "Tap here to allow Usage access.\n\nSwitch greyed out? Press and hold here, tap the three dots, then Allow restricted settings."
            return
        }
        if (loading) return
        loading = true
        val day = daysAgo
        thread {
            val result = runCatching { read(day) to readPlan() }
            runOnUiThread {
                loading = false
                if (day != daysAgo) {
                    load()
                    return@runOnUiThread
                }
                result.onSuccess {
                    planDays = it.second
                    showPlan()
                    show(it.first)
                }
                    .onFailure { header.text = "Could not read data use: ${it.message}" }
            }
        }
    }

    private fun usage(start: Long, end: Long): HashMap<Int, Long> {
        val totals = HashMap<Int, Long>()
        @Suppress("DEPRECATION")
        val stats = getSystemService(NetworkStatsManager::class.java).querySummary(
            ConnectivityManager.TYPE_MOBILE, null, start, end
        )
        val bucket = NetworkStats.Bucket()
        while (stats.hasNextBucket()) {
            stats.getNextBucket(bucket)
            totals.merge(bucket.uid, bucket.rxBytes + bucket.txBytes, Long::plus)
        }
        stats.close()
        return totals
    }

    private fun read(day: Int): List<Row> {
        val start = dayStart(day)
        val end = if (day == 0) System.currentTimeMillis() else dayStart(day - 1)
        val totals = usage(start, end)

        if (firstLoad && day == 0) {
            baseline.putAll(totals)
            firstLoad = false
        }
        return totals.map { (uid, bytes) ->
            val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull()
            val name = when {
                uid == NetworkStats.Bucket.UID_TETHERING -> "Hotspot"
                uid == NetworkStats.Bucket.UID_REMOVED -> "Removed apps"
                pkg != null -> packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(pkg, 0)
                ).toString()
                else -> "Android system"
            }
            val new = if (day == 0 && !firstLoad) (bytes - (baseline[uid] ?: 0L)).coerceAtLeast(0L) else 0L
            Row(name, pkg, bytes, new)
        }.sortedWith(compareByDescending<Row> { it.new }.thenByDescending { it.today })
    }

    private fun show(data: List<Row>) {
        rows = data.filter { it.today >= 100_000 || it.new > 0 }
        val total = data.sumOf { it.today }
        val title = "Mobile data used\n"
        val amount = size(total)
        header.text = SpannableString("$title$amount\nTap an app to manage it").apply {
            setSpan(RelativeSizeSpan(2.2f), title.length, title.length + amount.length, 0)
        }
        adapter.notifyDataSetChanged()
    }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val row = rows[i]
            val icon = ImageView(this@MainActivity).apply {
                val drawable = row.pkg?.let { runCatching { packageManager.getApplicationIcon(it) }.getOrNull() }
                if (drawable != null) setImageDrawable(drawable)
                else setImageResource(android.R.drawable.sym_def_app_icon)
            }
            fun line(value: String, sp: Float) = TextView(this@MainActivity).apply {
                text = value
                textSize = sp
                setTextColor(ink)
            }
            val max = rows.maxOf { it.today }.coerceAtLeast(1L)
            val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progress = (row.today * 100 / max).toInt()
            }
            val text = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, 0, 0)
                addView(line(row.name, 16f))
                addView(bar, LinearLayout.LayoutParams(-1, -2))
                addView(line(size(row.today), 13f).apply { setTextColor(grey) })
                if (row.new > 0) addView(line("Active: ${size(row.new)} since you opened this", 13f).apply {
                    setTextColor(Color.rgb(229, 57, 53))
                })
            }
            return LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(icon, LinearLayout.LayoutParams(dp(44), dp(44)))
                addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                addView(line("›", 24f).apply { setTextColor(grey) })
            }
        }
    }
}
