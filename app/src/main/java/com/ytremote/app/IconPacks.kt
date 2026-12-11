package com.ytremote.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Паки иконок. Иконка на рабочем столе — это один из трёх ярлыков (activity-alias в манифесте),
 * включён ровно один. Значок в шторке берётся из того же пака.
 */
object IconPacks {
    val ids = listOf("sonic", "dial", "wave")
    private val aliases = mapOf("sonic" to "IconSonic", "dial" to "IconDial", "wave" to "IconWave")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("pult", Context.MODE_PRIVATE)

    fun current(ctx: Context): String = prefs(ctx).getString("icon_pack", "sonic")?.takeIf { it in ids } ?: "sonic"

    fun statIcon(ctx: Context): Int = when (current(ctx)) {
        "dial" -> R.drawable.ic_stat_dial
        "wave" -> R.drawable.ic_stat_wave
        else -> R.drawable.ic_stat_sonic
    }

    private fun component(ctx: Context, id: String): ComponentName {
        // Ярлыки объявлены в пакете кода (com.ytremote.app), а приложение может называться иначе (… .test).
        val pkg = MainActivity::class.java.name.substringBeforeLast('.')
        return ComponentName(ctx.packageName, pkg + "." + aliases.getValue(id))
    }

    /** Поставить пак. Сначала включаем новый ярлык, потом выключаем остальные — иконка не пропадёт совсем. */
    fun apply(ctx: Context, id: String): Boolean {
        if (id !in ids) return false
        prefs(ctx).edit().putString("icon_pack", id).apply()
        val pm = ctx.packageManager
        return try {
            pm.setComponentEnabledSetting(component(ctx, id),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            for (other in ids) if (other != id) {
                pm.setComponentEnabledSetting(component(ctx, other),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            }
            true
        } catch (e: Exception) {
            false
        }
    }
}
