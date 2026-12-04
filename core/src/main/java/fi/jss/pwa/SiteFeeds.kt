package fi.jss.pwa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.CookieManager
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import fi.jss.pwa.core.R
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Site notification feeds. WebView has no Web Push, so a site can instead declare
 * <link rel="pwa-notification-feed" href="...">: a JSON feed that [FeedWorker] polls in the background
 * every 15 minutes and turns into Android notifications. The feed URL usually holds a per-user secret
 * token, so it is never logged.
 *
 * Response: {"cursor": "...", "notifications": [{"id", "title", "body", "url", "tag"?}]}. The cursor is
 * sent back as ?since= on the next poll. The first poll of a feed only records which ids already exist, so
 * a backlog is never posted; the cursor is optional, since ids are also deduplicated on the device.
 */
object SiteFeeds {
    private const val PREFS = "feeds"
    private const val KEY_ASKED_PERMISSION = "askedPermission"
    private const val TIMEOUT_MS = 20_000
    private const val MAX_SEEN = 200
    private const val MAX_BYTES = 1 shl 20
    /** The feed is gone or the token was revoked: stop until the site shows a different feed URL. */
    private val STOP_CODES = setOf(401, 403, 404, 410)

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Resolves [href] (as read from the page) and accepts it only on the site's own host or a subdomain of it. */
    fun accept(site: Site, href: String): String? {
        val uri = Uri.parse(href)
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        val home = site.host.lowercase().ifEmpty { return null }
        return if (host == home || host.endsWith(".$home")) href else null
    }

    /**
     * Called whenever the site's page shows a feed link. A new URL resets the feed and polls right away;
     * the same URL only makes sure polling is still scheduled. A feed that was stopped by an error status
     * resumes when the page shows it again, since the page vouches for it (for example after logging back
     * in). Returns true when the URL is new.
     */
    fun register(context: Context, site: Site, feedUrl: String): Boolean {
        val p = prefs(context)
        val id = site.id
        if (p.getString("$id.url", null) == feedUrl) {
            if (p.getBoolean("$id.stopped", false)) {
                p.edit().remove("$id.stopped").apply()
                ensureChannel(context, site)
                schedule(context, id, ExistingPeriodicWorkPolicy.UPDATE)
                pollNow(context, id)
            } else {
                schedule(context, id, ExistingPeriodicWorkPolicy.KEEP)
            }
            return false
        }
        p.edit()
            .putString("$id.url", feedUrl)
            .remove("$id.cursor")
            .remove("$id.seen")
            .remove("$id.primed")
            .remove("$id.stopped")
            .apply()
        ensureChannel(context, site)
        schedule(context, id, ExistingPeriodicWorkPolicy.UPDATE)
        pollNow(context, id)
        return true
    }

    private fun pollNow(context: Context, siteId: String) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "feed-now-$siteId",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<FeedWorker>().setInputData(input(siteId)).setConstraints(constraints()).build(),
        )
    }

    /** True the first time only, so the notification permission is asked for once and a denial is respected. */
    fun shouldAskPermission(context: Context): Boolean {
        val p = prefs(context)
        if (p.getBoolean(KEY_ASKED_PERMISSION, false)) return false
        p.edit().putBoolean(KEY_ASKED_PERMISSION, true).apply()
        return true
    }

    /** Applies the site's notification toggle: pauses polling when off, resumes a known feed when on. */
    fun settingsChanged(context: Context, site: Site) {
        val p = prefs(context)
        when {
            !site.notifications -> cancel(context, site.id)
            p.getString("${site.id}.url", null) != null && !p.getBoolean("${site.id}.stopped", false) -> {
                ensureChannel(context, site)
                schedule(context, site.id, ExistingPeriodicWorkPolicy.KEEP)
            }
        }
    }

    /** Drops everything about a deleted site. */
    fun forget(context: Context, siteId: String) {
        cancel(context, siteId)
        val p = prefs(context)
        p.edit().apply { p.all.keys.filter { it.startsWith("$siteId.") }.forEach { remove(it) } }.apply()
        context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(channelId(siteId))
    }

    private fun schedule(context: Context, siteId: String, policy: ExistingPeriodicWorkPolicy) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "feed-$siteId",
            policy,
            PeriodicWorkRequestBuilder<FeedWorker>(15, TimeUnit.MINUTES)
                .setInputData(input(siteId))
                .setConstraints(constraints())
                .build(),
        )
    }

    private fun cancel(context: Context, siteId: String) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork("feed-$siteId")
            cancelUniqueWork("feed-now-$siteId")
        }
    }

    private fun input(siteId: String) = Data.Builder().putString(FeedWorker.KEY_SITE, siteId).build()

    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    // ---------------------------------------------------------------- polling

    /** Fetches the feed once and posts its new notifications. Errors other than [STOP_CODES] wait for the next period. */
    @Synchronized
    fun poll(context: Context, siteId: String) {
        val site = SiteStore.get(context, siteId)
        val p = prefs(context)
        val feedUrl = p.getString("$siteId.url", null)
        if (site == null || !site.notifications || feedUrl == null || p.getBoolean("$siteId.stopped", false)) {
            cancel(context, siteId)
            return
        }
        val cursor = p.getString("$siteId.cursor", null)
        val requestUrl = if (cursor == null) feedUrl
        else Uri.parse(feedUrl).buildUpon().appendQueryParameter("since", cursor).build().toString()

        val json = try {
            val conn = URL(requestUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.setRequestProperty("Accept", "application/json")
                cookies(feedUrl)?.let { conn.setRequestProperty("Cookie", it) }
                val code = conn.responseCode
                if (code in STOP_CODES) {
                    p.edit().putBoolean("$siteId.stopped", true).apply()
                    cancel(context, siteId)
                    return
                }
                if (code !in 200..299) return
                JSONObject(conn.inputStream.use { readCapped(it) } ?: return)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            return
        }
        // The page may have shown a different feed while this request ran.
        if (p.getString("$siteId.url", null) != feedUrl) return

        val seen = p.getString("$siteId.seen", null)?.let { raw ->
            JSONArray(raw).let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        }.orEmpty().toMutableList()
        val primed = p.getBoolean("$siteId.primed", false)
        val items = json.optJSONArray("notifications") ?: JSONArray()
        for (i in 0 until items.length()) {
            val n = items.optJSONObject(i) ?: continue
            val id = n.optString("id")
            if (id.isEmpty() || id in seen) continue
            seen += id
            // The first poll only learns the existing ids; never flood the user with a backlog.
            if (primed) {
                notify(context, site, id, n.optString("title"), n.optString("body"), n.optString("url"),
                    n.optString("tag").takeIf { it.isNotEmpty() })
            }
        }
        p.edit()
            .putString("$siteId.seen", JSONArray(seen.takeLast(MAX_SEEN)).toString())
            .putBoolean("$siteId.primed", true)
            .apply { json.optString("cursor").takeIf { it.isNotEmpty() }?.let { putString("$siteId.cursor", it) } }
            .apply()
    }

    /** Reads the whole body as UTF-8, or returns null when it is larger than [MAX_BYTES]. */
    private fun readCapped(input: java.io.InputStream): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BYTES) return null
        }
        return out.toString("UTF-8")
    }

    private fun cookies(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)
    } catch (e: Exception) {
        null // no WebView provider available
    }

    // ---------------------------------------------------------------- notifications

    private fun channelId(siteId: String) = "feed-$siteId"

    private fun ensureChannel(context: Context, site: Site) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId(site.id), site.name, NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun notify(context: Context, site: Site, id: String, title: String, body: String, url: String, tag: String?) {
        val nm = context.getSystemService(NotificationManager::class.java)
        ensureChannel(context, site)
        if (!nm.areNotificationsEnabled()) return
        val target = url.takeIf { Uri.parse(it).scheme?.lowercase() in setOf("http", "https") } ?: site.url
        // A tag replaces the previous notification with the same tag; otherwise every id gets its own.
        val notificationTag = "${site.id}/" + (tag?.let { "tag:$it" } ?: "id:$id")
        val tap = PendingIntent.getActivity(
            context,
            notificationTag.hashCode(),
            Shortcuts.openIntent(context, site, target),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(context, channelId(site.id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title.ifEmpty { site.name })
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setShowWhen(true)
        SiteIcons.load(context, site.id)?.let { builder.setLargeIcon(it) }
        nm.notify(notificationTag, 0, builder.build())
    }
}

/** Polls one site's notification feed; the site id is in the input data. */
class FeedWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        inputData.getString(KEY_SITE)?.let { SiteFeeds.poll(applicationContext, it) }
        return Result.success()
    }

    companion object {
        const val KEY_SITE = "site"
    }
}
