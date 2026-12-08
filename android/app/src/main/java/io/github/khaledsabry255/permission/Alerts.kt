package io.github.khaledsabry255.permission

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * A failure on the office PC told on this phone (8 December 2026: «اشعار على الموبايل لو القارئ او طلب فى الشيتات وقع وانا مش قاعد»).
 *
 * The WebView cannot take web push, so the app asks by itself: every quarter of an hour (the shortest Android allows), when there is a
 * network, it asks app-alerts — with the device token app-gate gave this phone — what happened since the last thing it showed, and shows
 * each as a notification. Only a phone marked for it on the server is answered; any other is told «off» and asks no more until the app is
 * opened again. The words come from the server's fixed list: a kind and a box, never a name or a number.
 */
object Alerts {
    private const val URL_ALERTS = "https://ljcalgumlodehoulbwtp.supabase.co/functions/v1/app-alerts"
    private const val PREFS = "ncm_alerts"
    private const val WORK = "ncm-alerts"
    const val CHANNEL = "ncm_alerts"
    private val TOKEN_RE = Regex("^[A-Za-z0-9_-]{40,100}$")

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun token(c: Context): String = prefs(c).getString("token", "") ?: ""

    /** The page hands over this phone's token (or "" when the phone is locked). True when it was taken. */
    fun keep(c: Context, token: String): Boolean {
        if (token.isEmpty()) {
            prefs(c).edit().remove("token").remove("since").apply()
            WorkManager.getInstance(c).cancelUniqueWork(WORK)
            return true
        }
        if (!TOKEN_RE.matches(token)) return false
        if (token != token(c)) prefs(c).edit().putString("token", token).remove("since").apply()
        return true
    }

    fun schedule(c: Context) {
        if (token(c).isEmpty()) return
        val req = PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun channel(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val m = c.getSystemService(NotificationManager::class.java) ?: return
        if (m.getNotificationChannel(CHANNEL) != null) return
        m.createNotificationChannel(NotificationChannel(CHANNEL, "تنبيهات السيستم", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "لو القارئ أو طلب في «الشيتات» ماتمّش"
        })
    }

    private fun post(body: JSONObject): JSONObject? {
        val con = URL(URL_ALERTS).openConnection() as HttpURLConnection
        return try {
            con.requestMethod = "POST"
            con.connectTimeout = 15000
            con.readTimeout = 20000
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json")
            con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (con.responseCode != 200) null
            else JSONObject(con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } catch (e: Exception) {
            null
        } finally {
            con.disconnect()
        }
    }

    /** One look: returns false when the server says this phone is not told (the work then stops). */
    fun look(c: Context): Boolean {
        val token = token(c)
        if (token.isEmpty()) return false
        val since = prefs(c).getLong("since", 0L)
        val r = post(JSONObject().put("action", "take").put("token", token).put("since", since)) ?: return true   // no answer: next time
        if (!r.optBoolean("ok")) return r.optString("error") != "not_allowed"
        if (!r.optBoolean("on")) return false
        val list = r.optJSONArray("alerts")
        if (list != null && list.length() > 0 && allowed(c)) {
            channel(c)
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            for (i in 0 until list.length()) {
                val a = list.getJSONObject(i)
                val n = NotificationCompat.Builder(c, CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(a.optString("title", "NCM"))
                    .setContentText(a.optString("body", ""))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(a.optString("body", "")))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
                try { NotificationManagerCompat.from(c).notify(a.optInt("id", i), n) } catch (e: SecurityException) {}
            }
        }
        prefs(c).edit().putLong("since", r.optLong("last", since)).apply()
        return true
    }

    fun allowed(c: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

class AlertWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!Alerts.look(applicationContext)) WorkManager.getInstance(applicationContext).cancelUniqueWork("ncm-alerts")
        return Result.success()
    }
}
