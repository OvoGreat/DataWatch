package com.ovogreat.datawatch

import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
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
        val list = ListView(this).apply {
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
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(page)
            setPadding(dp(16), 0, dp(16), dp(16))
            addView(title)
            for (view in listOf(speed, days, header)) {
                addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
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

    private fun load() {
        if (!hasAccess()) {
            header.text = "Tap here to allow Usage access.\n\nSwitch greyed out? Press and hold here, tap the three dots, then Allow restricted settings."
            return
        }
        if (loading) return
        loading = true
        val day = daysAgo
        thread {
            val result = runCatching { read(day) }
            runOnUiThread {
                loading = false
                if (day != daysAgo) {
                    load()
                    return@runOnUiThread
                }
                result.onSuccess { show(it) }
                    .onFailure { header.text = "Could not read data use: ${it.message}" }
            }
        }
    }

    private fun read(day: Int): List<Row> {
        val start = dayStart(day)
        val end = if (day == 0) System.currentTimeMillis() else dayStart(day - 1)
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
        rows = data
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
