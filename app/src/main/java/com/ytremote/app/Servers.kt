package com.ytremote.app

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Один комп с пультом. url вида "http://192.168.1.65:5000". */
data class Pc(val url: String, val name: String)

/** Список компов, выбранный комп, токены и HTTP-запросы к серверу. */
object Servers {
    private const val PREFS = "pult"
    private const val KEY_LIST = "servers"
    private const val KEY_CURRENT = "current"
    private const val KEY_OLD_SERVER = "server"
    const val DEFAULT_PORT = 5000
    const val APP_ID = "pc-pult"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(ctx: Context): List<Pc> {
        val p = prefs(ctx)
        val result = mutableListOf<Pc>()
        try {
            val arr = JSONArray(p.getString(KEY_LIST, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(Pc(o.getString("url"), o.optString("name", "ПК")))
            }
        } catch (e: Exception) {
        }
        // Переход со старой версии, где хранился один адрес.
        val old = p.getString(KEY_OLD_SERVER, null)
        if (old != null && result.none { it.url == old }) {
            result.add(Pc(old, "ПК"))
            saveList(ctx, result)
            p.edit().remove(KEY_OLD_SERVER).putString(KEY_CURRENT, old).apply()
        }
        return result
    }

    private fun saveList(ctx: Context, list: List<Pc>) {
        val arr = JSONArray()
        for (pc in list) arr.put(JSONObject().put("url", pc.url).put("name", pc.name))
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun add(ctx: Context, pc: Pc) {
        val list = list(ctx).filter { it.url != pc.url }.toMutableList()
        list.add(0, pc)
        saveList(ctx, list)
    }

    fun remove(ctx: Context, url: String) {
        saveList(ctx, list(ctx).filter { it.url != url })
        if (current(ctx) == url) prefs(ctx).edit().remove(KEY_CURRENT).apply()
    }

    fun current(ctx: Context): String? {
        list(ctx)
        return prefs(ctx).getString(KEY_CURRENT, null)
    }

    fun currentPc(ctx: Context): Pc? {
        val url = current(ctx) ?: return null
        return list(ctx).firstOrNull { it.url == url } ?: Pc(url, "ПК")
    }

    fun setCurrent(ctx: Context, url: String) {
        prefs(ctx).edit().putString(KEY_CURRENT, url).apply()
    }

    fun saveToken(ctx: Context, server: String, token: String) {
        prefs(ctx).edit().putString("token:$server", token).apply()
    }

    fun token(ctx: Context, server: String): String? {
        val saved = prefs(ctx).getString("token:$server", null)
        if (saved != null) return saved
        // Запасной путь — cookie, которую поставила страница пульта в WebView.
        return try {
            CookieManager.getInstance().getCookie(server)
                ?.split(";")
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("pult_token=") }
                ?.substringAfter("=")
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ HTTP

    /** GET (json == null) или POST с JSON. null — нет связи или ошибка. */
    /** Открыть соединение с компом (с токеном). Нужен для пуша: читаем ответ по мере прихода. */
    fun open(ctx: Context, server: String, path: String, timeoutMs: Int = 4000, readTimeoutMs: Int = timeoutMs): HttpURLConnection {
        val conn = URL(server + path).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = readTimeoutMs
        token(ctx, server)?.let { conn.setRequestProperty("X-Pult-Token", it) }
        return conn
    }

    fun request(ctx: Context, server: String, path: String, json: JSONObject? = null, timeoutMs: Int = 4000): JSONObject? {
        return try {
            val conn = URL(server + path).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            token(ctx, server)?.let { conn.setRequestProperty("X-Pult-Token", it) }
            if (json != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
                val obj = JSONObject(text)
                obj.put("_code", code)
                obj
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    fun control(ctx: Context, action: String, value: Double? = null): Boolean {
        val server = current(ctx) ?: return false
        val body = JSONObject().put("action", action)
        if (value != null) body.put("value", value)
        return request(ctx, server, "/api/control", body)?.optBoolean("ok") == true
    }

    fun volume(ctx: Context, level: Int? = null, delta: Int? = null): JSONObject? {
        val server = current(ctx) ?: return null
        val body = JSONObject()
        if (level != null) body.put("level", level)
        if (delta != null) body.put("delta", delta)
        return request(ctx, server, "/api/volume", body)
    }

    // ------------------------------------------------------------------ поиск компов в сети

    fun ping(base: String): Pc? = try {
        val conn = URL("$base/api/ping").openConnection() as HttpURLConnection
        conn.connectTimeout = 450
        conn.readTimeout = 1200
        try {
            if (conn.responseCode != 200) {
                null
            } else {
                val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                if (obj.optString("app") == APP_ID) Pc(base, obj.optString("name", "ПК")) else null
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    /** Все компы с пультом в сетях телефона. Занимает несколько секунд. */
    fun discover(): List<Pc> {
        val hosts = localSubnetHosts()
        if (hosts.isEmpty()) return emptyList()
        val found = ConcurrentHashMap<String, Pc>()
        val pool = Executors.newFixedThreadPool(64)
        try {
            for (host in hosts) {
                pool.execute {
                    val pc = ping("http://$host:$DEFAULT_PORT")
                    if (pc != null) found[pc.url] = pc
                }
            }
            pool.shutdown()
            pool.awaitTermination(12, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        return found.values.sortedBy { it.name }
    }

    private fun localSubnetHosts(): List<String> {
        val prefixes = mutableListOf<Pair<String, Int>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val sorted = ifaces.sortedBy { i ->
                val n = i.name.lowercase()
                if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("eth")) 0 else 1
            }
            for (iface in sorted) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr !is Inet4Address || !addr.isSiteLocalAddress) continue
                    val b = addr.address
                    val prefix = "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}."
                    if (prefixes.none { it.first == prefix }) prefixes.add(Pair(prefix, b[3].toInt() and 255))
                }
            }
        } catch (e: Exception) {
        }
        return prefixes.take(3).flatMap { (prefix, own) ->
            (1..254).filter { it != own }.map { "$prefix$it" }
        }
    }
}
