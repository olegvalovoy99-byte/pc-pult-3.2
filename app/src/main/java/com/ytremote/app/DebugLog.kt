package com.ytremote.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Тест-сборка: журнал батареи, температуры, тока и нагрузки приложения.
 * Включается только в сборке «ПК Пульт TEST» (res/values/config.xml → debug_build = true).
 * В обычной сборке ничего не пишет и ничего не считает.
 *
 * Раз в 30 секунд — строка в pult-debug.log (папка приложения на телефоне):
 * заряд, заряжается ли, ток (мА), температура, процессор приложения, экран, счётчики событий.
 */
object DebugLog {
    @Volatile
    var enabled = false
        private set
    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private var started = false
    private var lastCpuMs = 0L
    private var lastWallMs = 0L
    private var lastCpuPct = 0.0
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private const val MAX_BYTES = 2_000_000L

    fun init(ctx: Context) {
        enabled = try {
            ctx.resources.getBoolean(R.bool.debug_build)
        } catch (e: Exception) {
            false
        }
        if (!enabled || started) return
        started = true
        val app = ctx.applicationContext
        write(app, "START версия=" + versionName(app) + " устройство=" + android.os.Build.MANUFACTURER + " " +
            android.os.Build.MODEL + " Android " + android.os.Build.VERSION.RELEASE)
        val sampler = object : Runnable {
            override fun run() {
                try {
                    write(app, "STAT " + line(snapshot(app)))
                } catch (e: Exception) {
                }
                main.postDelayed(this, 30_000)
            }
        }
        main.postDelayed(sampler, 5_000)
    }

    fun count(key: String) {
        if (enabled) counters.getOrPut(key) { AtomicLong() }.incrementAndGet()
    }

    fun file(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "pult-debug.log")

    @Synchronized
    fun write(ctx: Context, text: String) {
        if (!enabled) return
        try {
            val f = file(ctx)
            if (f.length() > MAX_BYTES) {
                val keep = f.readText().takeLast((MAX_BYTES / 2).toInt())
                f.writeText(keep)
            }
            f.appendText(fmt.format(Date()) + " " + text.replace('\n', ' ') + "\n")
        } catch (e: Exception) {
        }
    }

    fun tail(ctx: Context, maxChars: Int = 90_000): String = try {
        file(ctx).readText().takeLast(maxChars)
    } catch (e: Exception) {
        ""
    }

    /** Состояние телефона и приложения прямо сейчас. */
    fun snapshot(ctx: Context): JSONObject {
        val o = JSONObject()
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (b != null) {
            val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            o.put("level", if (level >= 0 && scale > 0) level * 100 / scale else -1)
            val status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            o.put("plugged", when (b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
                BatteryManager.BATTERY_PLUGGED_AC -> "сеть"
                BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "беспроводная"
                else -> "не подключён"
            })
            o.put("temp_c", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
            o.put("voltage_mv", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
        }
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val ua = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        // Обычно в микроамперах, у некоторых телефонов — в миллиамперах. Плюс — заряд, минус — разряд
        // (у части производителей знак наоборот).
        o.put("current_ma", if (ua == Int.MIN_VALUE || ua == 0) "?" else if (kotlin.math.abs(ua) > 20_000) ua / 1000 else ua)
        // Процессор приложения (все его потоки, % одного ядра) с прошлого замера
        val cpu = Process.getElapsedCpuTime()
        val wall = SystemClock.elapsedRealtime()
        if (lastWallMs > 0 && wall - lastWallMs >= 1000) {
            lastCpuPct = (cpu - lastCpuMs) * 100.0 / (wall - lastWallMs)
            lastCpuMs = cpu; lastWallMs = wall
        } else if (lastWallMs == 0L) {
            lastCpuMs = cpu; lastWallMs = wall
        }
        o.put("cpu_pct", String.format(Locale.US, "%.1f", lastCpuPct))
        val mem = Debug.MemoryInfo()
        Debug.getMemoryInfo(mem)
        o.put("mem_mb", mem.totalPss / 1024)
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        o.put("screen_on", pm?.isInteractive ?: false)
        o.put("service", RemoteService.running)
        val c = JSONObject()
        for ((k, v) in counters) c.put(k, v.get())
        o.put("counters", c)
        return o
    }

    private fun line(o: JSONObject): String =
        "заряд=${o.opt("level")}% ${if (o.optBoolean("charging")) "заряжается" else "разряжается"}(${o.opt("plugged")}) " +
            "ток=${o.opt("current_ma")}мА темп=${o.opt("temp_c")}°C напр=${o.opt("voltage_mv")}мВ " +
            "cpu=${o.opt("cpu_pct")}% память=${o.opt("mem_mb")}МБ экран=${if (o.optBoolean("screen_on")) "вкл" else "выкл"} " +
            "служба=${o.optBoolean("service")} счётчики=${o.optJSONObject("counters")}"

    private fun versionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
