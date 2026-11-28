// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.util.Log
import java.util.Locale
import kotlin.math.max

/**
 * The quick actions of the launcher (long press on the icon): a new session
 * on each container, the most recently used first, with the avatar of its
 * distribution. The static one, the containers, is in res/xml/shortcuts.xml.
 */
object LauncherShortcuts {
    private const val TAG = "LinuxTerminal"
    private const val PREFS = "shortcuts"
    private const val KNOWN = "known"
    private const val RECENT = "recent"

    /** The containers there are now (the containers tab lists them). */
    fun containersChanged(context: Context, names: List<String>) {
        prefs(context).edit().putString(KNOWN, names.joinToString("\n")).apply()
        publish(context)
    }

    /** A session was opened on a container: it goes first. */
    fun used(context: Context, name: String) {
        val recent = listOf(name) + list(context, RECENT).filter { it != name }
        prefs(context).edit().putString(RECENT, recent.joinToString("\n")).apply()
        context.getSystemService(ShortcutManager::class.java)?.reportShortcutUsed(id(name))
        publish(context)
    }

    private fun publish(context: Context) {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        val known = list(context, KNOWN)
        val order = (list(context, RECENT).filter { it in known } + known).distinct()
        /* One place goes to the static shortcut (the containers) */
        val max = max(0, sm.maxShortcutCountPerActivity - 1)
        val shortcuts = order.take(max).mapIndexed { i, name ->
            val intent = Intent(Intent.ACTION_MAIN)
                .setClass(context, TerminalActivity::class.java)
                .putExtra(TerminalActivity.EXTRA_CONTAINER, name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ShortcutInfo.Builder(context, id(name))
                .setShortLabel(name)
                .setLongLabel(context.getString(R.string.shortcut_new_session, name))
                .setIcon(Icon.createWithAdaptiveBitmap(avatar(context, name)))
                .setIntent(intent)
                .setRank(i)
                .build()
        }
        try {
            sm.dynamicShortcuts = shortcuts
        } catch (e: Exception) {
            Log.w(TAG, "shortcuts", e)
        }
    }

    /* An adaptive icon: the initial of the distribution in its color */
    private fun avatar(context: Context, name: String): Bitmap {
        val size = 108 * 3
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val distribution = Distributions.of(context, name)
        canvas.drawColor(Distributions.color(distribution))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.3f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val letter = (distribution?.let { Distributions.name(it) } ?: name)
            .substring(0, 1).uppercase(Locale.ROOT)
        val y = size / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(letter, size / 2f, y, paint)
        return bitmap
    }

    private fun id(name: String) = "open:$name"

    private fun list(context: Context, key: String): List<String> =
        prefs(context).getString(key, "").orEmpty().split("\n").filter { it.isNotEmpty() }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
