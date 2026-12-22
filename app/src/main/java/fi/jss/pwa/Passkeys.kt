package fi.jss.pwa

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Shows what a site must publish before passkeys work in this app. Android only lets an app use a site's
 * passkeys when the site's /.well-known/assetlinks.json names the app's package and signing certificate.
 * Shortcuts run in this app and installed site apps have their own package and a per-device key, so there
 * are two identities per site.
 */
object Passkeys {
    private const val RELATION_LOGIN = "delegate_permission/common.get_login_creds"
    private const val RELATION_URLS = "delegate_permission/common.handle_all_urls"
    private const val MAX_ASSET_LINKS_CHARS = 1 shl 20

    /** [fingerprint] is the signing certificate's SHA-256 as uppercase, colon-separated hex. */
    private data class Identity(val label: Int, val packageName: String, val fingerprint: String)

    fun show(activity: Activity, site: Site) {
        thread {
            // Slow the first time: this may create the device's signing key.
            val result = runCatching { identities(activity, site) }
            activity.ifAlive {
                result.onSuccess { showDialog(activity, site, it) }
                    .onFailure { Toast.makeText(activity, activity.getString(R.string.passkeys_failed, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun showDialog(activity: Activity, site: Site, identities: List<Identity>) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.passkeys)
            .setMessage(describe(activity, site, identities) { activity.getString(R.string.passkeys_checking) })
            .setPositiveButton(R.string.passkeys_copy_line) { _, _ -> copy(activity, appLinksLine(identities)) }
            .setNeutralButton(R.string.passkeys_copy_json) { _, _ -> copy(activity, assetLinksJson(identities)) }
            .setNegativeButton(R.string.close, null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        thread {
            val published = runCatching { fetchAssetLinks(site.host) }.getOrNull()
            activity.ifAlive {
                dialog.setMessage(describe(activity, site, identities) {
                    val status = when {
                        published == null -> R.string.passkeys_no_file
                        isListed(published, it) -> R.string.passkeys_listed
                        else -> R.string.passkeys_not_listed
                    }
                    activity.getString(status, site.host)
                })
            }
        }
    }

    private fun describe(context: Context, site: Site, identities: List<Identity>, status: (Identity) -> String): String =
        context.getString(R.string.passkeys_explain, site.host) + identities.joinToString("") {
            "\n\n${context.getString(it.label)}\n${it.packageName}\n${it.fingerprint}\n${status(it)}"
        }

    private fun identities(context: Context, site: Site): List<Identity> {
        val sitePackage = SiteApkBuilder.packageName(site)
        // An installed app keeps the key it was signed with, even if this app was reinstalled and has a new one.
        val siteCert = installedCertificate(context, sitePackage) ?: SiteApkBuilder.certificate().encoded
        return listOf(
            Identity(R.string.passkeys_shortcut, context.packageName, fingerprint(installedCertificate(context, context.packageName)!!)),
            Identity(R.string.passkeys_installed, sitePackage, fingerprint(siteCert)),
        )
    }

    private fun installedCertificate(context: Context, packageName: String): ByteArray? = try {
        context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun fingerprint(certificate: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certificate).joinToString(":") { "%02X".format(it) }

    private fun appLinksLine(identities: List<Identity>): String =
        identities.joinToString(",") { "${it.packageName}=${it.fingerprint}" }

    private fun assetLinksJson(identities: List<Identity>): String = JSONArray(identities.map {
        JSONObject()
            .put("relation", JSONArray(listOf(RELATION_URLS, RELATION_LOGIN)))
            .put("target", JSONObject()
                .put("namespace", "android_app")
                .put("package_name", it.packageName)
                .put("sha256_cert_fingerprints", JSONArray(listOf(it.fingerprint))))
    }).toString(2).replace("\\/", "/")

    /** The site's published statements. Throws when there is no valid file. */
    private fun fetchAssetLinks(host: String): JSONArray {
        val conn = URL("https://$host/.well-known/assetlinks.json").openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = false // Google's verifier does not follow them either
        try {
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            val text = conn.inputStream.bufferedReader().use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    out.append(buffer, 0, n)
                    check(out.length <= MAX_ASSET_LINKS_CHARS) { "too large" }
                }
                out.toString()
            }
            return JSONArray(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun isListed(statements: JSONArray, identity: Identity): Boolean =
        (0 until statements.length()).mapNotNull { statements.optJSONObject(it) }.any { statement ->
            val target = statement.optJSONObject("target")
            RELATION_LOGIN in statement.optJSONArray("relation").strings() &&
                target?.optString("namespace") == "android_app" &&
                target.optString("package_name") == identity.packageName &&
                target.optJSONArray("sha256_cert_fingerprints").strings().any { it.equals(identity.fingerprint, ignoreCase = true) }
        }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private fun copy(context: Context, text: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.passkeys), text))
        // Android 13+ shows its own confirmation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun Activity.ifAlive(action: () -> Unit) = runOnUiThread { if (!isFinishing && !isDestroyed) action() }
}
