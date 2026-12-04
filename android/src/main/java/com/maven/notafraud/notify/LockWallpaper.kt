package com.maven.notafraud.notify

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.maven.notafraud.core.guard.Ladder
import com.maven.notafraud.core.plan.NowState

/**
 * Optional (Brick ladder → lock screen): the lock screen wallpaper shows the ladder level, what to do now,
 * and today's 3. Redrawn only when that text changes (a few times a day). The home screen wallpaper is untouched.
 */
object LockWallpaper {
    private class Args(val st: NowState, val lad: Ladder.State, val picks: List<String>, val owed: List<String>, val missed: List<String>, val next: String?)
    @Volatile private var last: Args? = null

    /** The "waiting on you" list changed: redraw with the rest as it was (or a full refresh after a restart). */
    fun redraw(ctx: Context) {
        val a = last
        Thread {
            runCatching {
                if (a != null) update(ctx, a.st, a.lad, a.picks, a.owed, a.missed, a.next)
                else com.maven.notafraud.Graph.refresh(ctx)
            }
        }.start()
    }

    @Synchronized
    fun update(
        ctx: Context, st: NowState, lad: Ladder.State, picks: List<String>,
        owed: List<String> = emptyList(), missed: List<String> = emptyList(), next: String? = null,
    ) {
        last = Args(st, lad, picks, owed, missed, next)
        val prefs = ctx.getSharedPreferences("ladder", Context.MODE_PRIVATE)
        val people = if (com.maven.notafraud.Graph.data.settings.ladder.lockSenders) com.maven.notafraud.sense.Senders.lines(ctx) else emptyList()
        // Minutes-late text changes every minute; key on the item names so it redraws only when the list changes.
        val key = listOf(lad.level, lad.bedtime, st.headline, picks.joinToString("|"), owed.joinToString("|") { it.substringBefore(" · ") }, missed.joinToString("|"), next, people.joinToString("|")).joinToString("#")
        if (prefs.getString("wallKey", null) == key) return
        val dm = ctx.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(720)
        val h = dm.heightPixels.coerceAtLeast(1280)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(12, 14, 18))
        val accent = when (lad.level) { 0 -> Color.rgb(124, 227, 139); 1 -> Color.rgb(255, 200, 87); 2 -> Color.rgb(255, 159, 67); else -> Color.rgb(255, 107, 107) }
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = w * 0.04f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f }
        val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = w * 0.075f; typeface = Typeface.DEFAULT_BOLD }
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(184, 192, 200); textSize = w * 0.045f }
        val x = w * 0.08f
        var y = h * (if (owed.isEmpty() && missed.isEmpty()) 0.52f else 0.40f)
        c.drawText("LEVEL ${lad.level} · ${Ladder.NAMES[lad.level].uppercase()}" + if (lad.bedtime) " · BEDTIME" else "", x, y, small)
        y += big.textSize * 1.4f
        for (line in wrap(st.headline, big, w - 2 * x).take(3)) { c.drawText(line, x, y, big); y += big.textSize * 1.2f }
        next?.let { y += body.textSize * 0.4f; for (line in wrap("Next: $it", body, w - 2 * x).take(2)) { c.drawText(line, x, y, body); y += body.textSize * 1.35f } }
        y += body.textSize
        val warn = Paint(body).apply { color = Color.rgb(255, 200, 87) }
        val bad = Paint(body).apply { color = Color.rgb(255, 107, 107) }
        if (owed.isNotEmpty()) {
            c.drawText("TO LOG / DO NOW", x, y, small); y += body.textSize * 1.5f
            for (o in owed.take(4)) for (line in wrap("· $o", warn, w - 2 * x).take(1)) { c.drawText(line, x, y, warn); y += body.textSize * 1.35f }
            y += body.textSize * 0.5f
        }
        if (missed.isNotEmpty()) {
            c.drawText("MISSED TODAY", x, y, small); y += body.textSize * 1.5f
            for (m in missed.take(3)) for (line in wrap("· $m", bad, w - 2 * x).take(1)) { c.drawText(line, x, y, bad); y += body.textSize * 1.35f }
            y += body.textSize * 0.5f
        }
        if (picks.isNotEmpty()) {
            c.drawText("TODAY'S 3", x, y, small); y += body.textSize * 1.5f
            for (p in picks.take(3)) for (line in wrap("· $p", body, w - 2 * x).take(2)) { c.drawText(line, x, y, body); y += body.textSize * 1.35f }
        }
        if (people.isNotEmpty()) {
            // Top right: who's waiting on a reply, newest first.
            val right = w * 0.93f
            var py = h * 0.13f
            val head = Paint(small).apply { textAlign = Paint.Align.RIGHT; color = Color.rgb(124, 200, 255) }
            val who = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = w * 0.042f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.RIGHT }
            val app = Paint(who).apply { color = Color.rgb(140, 150, 160); typeface = Typeface.DEFAULT; textSize = w * 0.034f }
            c.drawText("WAITING ON YOU", right, py, head)
            py += who.textSize * 1.5f
            val shown = people.take(6)
            for (line in shown) {
                val name = line.substringBefore(" · ")
                val tag = line.substringAfter(" · ", "")
                val tagW = if (tag.isNotEmpty()) app.measureText("  $tag") else 0f
                var n = name
                while (who.measureText(n) > w * 0.45f && n.length > 4) n = n.dropLast(2) + "…"
                if (tag.isNotEmpty()) c.drawText("  $tag", right, py, app)
                c.drawText(n, right - tagW, py, who)
                py += who.textSize * 1.35f
            }
            if (people.size > shown.size) c.drawText("+${people.size - shown.size} more", right, py, app)
        }
        val ok = runCatching { WallpaperManager.getInstance(ctx).setBitmap(bmp, null, true, WallpaperManager.FLAG_LOCK) }.isSuccess
        if (ok) prefs.edit().putString("wallKey", key).apply()
        bmp.recycle()
    }

    private fun wrap(text: String, p: Paint, max: Float): List<String> {
        val out = mutableListOf<String>()
        var line = ""
        for (word in text.split(' ')) {
            val next = if (line.isEmpty()) word else "$line $word"
            if (p.measureText(next) > max && line.isNotEmpty()) { out += line; line = word } else line = next
        }
        if (line.isNotEmpty()) out += line
        return out
    }
}
