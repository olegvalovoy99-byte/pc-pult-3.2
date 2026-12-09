package com.ytremote.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Виджет на рабочий стол: название трека и кнопки ⏮ ⏯ ⏭. */
class PultWidget : AppWidgetProvider() {

    companion object {
        private const val ACTION = "com.ytremote.app.WIDGET"
        private const val EXTRA = "cmd"
        private const val PREFS = "pult_widget"

        /** Перерисовать все виджеты. Вызывается сервисом при смене трека. */
        fun update(ctx: Context, title: String, artist: String, playing: Boolean, connected: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("title", title).putString("artist", artist)
                .putBoolean("playing", playing).putBoolean("connected", connected).apply()
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PultWidget::class.java))
            if (ids.isNotEmpty()) mgr.updateAppWidget(ids, views(ctx))
        }

        private fun views(ctx: Context): RemoteViews {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val title = p.getString("title", "") ?: ""
            val artist = p.getString("artist", "") ?: ""
            val playing = p.getBoolean("playing", false)
            val v = RemoteViews(ctx.packageName, R.layout.widget)
            v.setTextViewText(R.id.w_title, title.ifBlank { "ПК Пульт" })
            v.setTextViewText(R.id.w_artist, artist.ifBlank { Servers.currentPc(ctx)?.name ?: "Нажми, чтобы открыть" })
            v.setImageViewResource(R.id.w_play, if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            v.setOnClickPendingIntent(R.id.w_prev, cmd(ctx, "prev", 11))
            v.setOnClickPendingIntent(R.id.w_play, cmd(ctx, "toggle", 12))
            v.setOnClickPendingIntent(R.id.w_next, cmd(ctx, "next", 13))
            val open = PendingIntent.getActivity(
                ctx, 14, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.w_text, open)
            return v
        }

        private fun cmd(ctx: Context, command: String, code: Int): PendingIntent {
            val i = Intent(ctx, PultWidget::class.java).setAction(ACTION).putExtra(EXTRA, command)
            return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, views(ctx))
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action != ACTION) return
        val command = intent.getStringExtra(EXTRA) ?: return
        val app = ctx.applicationContext
        if (command == "toggle") {
            // Сразу меняем значок, не дожидаясь ответа компа.
            val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            update(app, p.getString("title", "") ?: "", p.getString("artist", "") ?: "", !p.getBoolean("playing", false), true)
        }
        val pending = goAsync()
        Thread {
            try {
                Servers.control(app, command)
                if (RemoteService.running.not()) {
                    // Сервиса нет — подтянем название сами.
                    val server = Servers.current(app)
                    val now = if (server != null) Servers.request(app, server, "/api/now", timeoutMs = 3000) else null
                    if (now != null && now.optInt("_code") == 200) {
                        update(app, now.optString("title"), now.optString("artist"),
                            now.optBoolean("active") && !now.optBoolean("paused", true), true)
                    }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}
