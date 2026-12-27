package com.ovogreat.datawatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import java.util.Calendar
import kotlin.concurrent.thread

class AlertJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            runCatching { check() }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    private fun check() {
        val prefs = getSharedPreferences("plan", MODE_PRIVATE)
        val limit = prefs.getInt("mb", 0) * 1_000_000L
        val now = System.currentTimeMillis()
        val windows = windows(prefs)
        if (limit == 0L || windows.isEmpty() || now >= windows.last().second) return

        var used = 0L
        val manager2 = getSystemService(NetworkStatsManager::class.java)
        val bucket = NetworkStats.Bucket()
        for ((from, to) in windows.filter { it.first < now }) {
            @Suppress("DEPRECATION")
            val stats = manager2.querySummary(
                ConnectivityManager.TYPE_MOBILE, null, from, minOf(to, now)
            )
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                used += bucket.rxBytes + bucket.txBytes
            }
            stats.close()
        }

        val level = when {
            used >= limit -> 100
            used * 10 >= limit * 8 -> 80
            else -> 0
        }
        if (level <= prefs.getInt("alerted", 0)) return

        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel("plan", "Data plan alerts", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val message = if (level == 100) "You have used up your data plan."
            else "You have used over 80% of your data plan."
        manager.notify(
            1, Notification.Builder(this, "plan")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Data Watch")
                .setContentText(message)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
        prefs.edit().putInt("alerted", level).apply()
    }

    companion object {
        /** The time periods a plan counts, one for each of its days. */
        fun windows(prefs: SharedPreferences): List<Pair<Long, Long>> {
            val first = prefs.getLong("start", 0L)
            val from = prefs.getInt("from", -1)
            val to = prefs.getInt("to", -1)
            return (0 until prefs.getInt("days", 0)).map { i ->
                fun at(day: Int, minutes: Int) = Calendar.getInstance().apply {
                    timeInMillis = first
                    add(Calendar.DAY_OF_YEAR, day)
                    set(Calendar.HOUR_OF_DAY, minutes / 60)
                    set(Calendar.MINUTE, minutes % 60)
                }.timeInMillis
                if (from < 0) at(i, 0) to at(i + 1, 0)
                else at(i, from) to at(if (to <= from) i + 1 else i, to)
            }
        }

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(1) != null) return
            scheduler.schedule(
                JobInfo.Builder(1, ComponentName(context, AlertJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        }

        fun cancel(context: Context) =
            context.getSystemService(JobScheduler::class.java).cancel(1)
    }
}
