// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlin.math.roundToInt
import linuxcontainer.terminal.display.DisplayService

/**
 * A window of terminals on the containers of the Linux Container Framework:
 * one tab per login session (linuxcontainerd opens it, the Termux view shows
 * it). The sessions live in [SessionService], and survive the window; more
 * windows can be opened, each with its own tabs.
 */
class TerminalActivity : AppCompatActivity(), TerminalViewClient, SessionService.Listener {
    /* The tab in view is part of the terminal: the same black */
    private var terminalColor = Color.BLACK
    private lateinit var screen: FrameLayout
    private var imeVisible = false
    private lateinit var settings: TerminalSettings
    private val settingsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applySettings() }

    private lateinit var terminalView: TerminalView
    private lateinit var message: TextView
    private lateinit var extraKeys: ExtraKeysBar
    private lateinit var tabs: LinearLayout
    private var fontSp = 14f

    private var window = SessionService.MAIN_WINDOW
    private var service: SessionService? = null
    private var current: TerminalSession? = null
    /* The containers, the first tab (it cannot be closed) */
    private lateinit var panel: ContainersPanel
    private var showingContainers = false
    /* A session asked for (quick action) before the service was bound */
    private var pendingContainer: String? = null
    private var pendingShowContainers = false
    /* The sessions this window has shown: a new one (from here or elsewhere) gets the view */
    private val known = mutableSetOf<TerminalSession>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as SessionService.LocalBinder).getService()
            service = s
            s.addListener(this@TerminalActivity)
            val container = pendingContainer
            when {
                container != null -> {
                    pendingContainer = null
                    if (s.sessionsOf(window).isEmpty()) showMessage(getString(R.string.starting))
                    else onSessionsChanged()
                    s.openSession(window, container, null, null)
                }
                pendingShowContainers -> {
                    pendingShowContainers = false
                    onSessionsChanged()
                    showContainers()
                }
                s.sessionsOf(window).isNotEmpty() -> onSessionsChanged()
                /* A tab on its way */
                s.opening(window) -> showMessage(getString(R.string.starting))
                /* Nothing is opened, nor started, behind the user's back: the containers */
                else -> showContainers()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    private val display = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
        override fun onServiceDisconnected(name: ComponentName) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        /* The Wayland displays, while a window of the Terminal is open too */
        bindService(Intent(this, DisplayService::class.java), display,
                BIND_AUTO_CREATE or BIND_IMPORTANT)
        window = savedInstanceState?.getInt(EXTRA_WINDOW)
            ?: intent.getIntExtra(EXTRA_WINDOW, SessionService.MAIN_WINDOW)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            /* Behind the system bars, the color of the tab bar; the terminal is black */
            setBackgroundColor(color(R.attr.colorSurfaceContainer))
        }

        /*
         * Tabs as tabs (rounded on top, the one in view joined to the
         * terminal), then new tab, new window and the settings
         */
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setBackgroundColor(color(R.attr.colorSurfaceContainer))
            setPadding(dp(8), dp(8), dp(4), 0)
        }
        tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            /* Not a stop of the keyboard focus (its highlight greyed the whole bar), as the tabs */
            isFocusable = false
            defaultFocusHighlightEnabled = false
            addView(tabs)
        }
        bar.addView(tabsScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        /* A long press: as which user */
        barButton(bar, R.drawable.ic_add, R.string.new_tab) { newTab() }.setOnLongClickListener {
            newTabAs(it)
            true
        }
        barButton(bar, R.drawable.ic_new_window, R.string.new_window) { newWindow() }
        barButton(bar, R.drawable.ic_settings, R.string.settings_terminal) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        root.addView(bar)

        screen = FrameLayout(this).apply { setBackgroundColor(terminalColor) }
        root.addView(screen, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(this@TerminalActivity)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setFontSize()
        screen.addView(terminalView)
        message = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(color(R.attr.colorOnSurface))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            visibility = View.GONE
        }
        screen.addView(message)
        panel = ContainersPanel(this, object : ContainersPanel.Host {
            override fun sessions(): SessionService? = service

            override fun openTerminal(container: String) {
                val s = service ?: return
                showMessage(getString(R.string.starting))
                s.openSession(window, container, null, null)
            }

            override fun openTerminalAs(container: String, user: String?) {
                val s = service ?: return
                showMessage(getString(R.string.starting))
                s.openSession(window, container, user, null, login = user == null)
            }

            override fun openDesktop(container: String, command: String) {
                val s = service ?: return
                showMessage(getString(R.string.starting))
                s.openSession(window, container, null, desktopSession(command))
            }
        })
        panel.view().visibility = View.GONE
        screen.addView(panel.view())

        /* The keys the soft keyboard lacks: shown with it, not with a hardware keyboard */
        extraKeys = ExtraKeysBar(this, terminalView).apply { visibility = View.GONE }
        root.addView(extraKeys, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        /* Edge to edge: keep the terminal out of the bars and the keyboard */
        root.setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or
                    WindowInsets.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            imeVisible = insets.isVisible(WindowInsets.Type.ime())
            updateExtraKeys()
            WindowInsets.CONSUMED
        }
        setContentView(root)
        settings = TerminalSettings(this)
        settings.prefs().registerOnSharedPreferenceChangeListener(settingsListener)
        applySettings()
        terminalView.requestFocus()

        handleIntent(intent)
        bindService(Intent(this, SessionService::class.java), connection, BIND_AUTO_CREATE)

        /*
         * Back (key or gesture) is Esc for the programs of the container; the
         * window closes with its own button. Gestures come as this callback,
         * not as a key, to apps of this SDK.
         */
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val session = current
                if (settings.backIsEscape() && !showingContainers && session != null &&
                        session.isRunning) {
                    session.writeCodePoint(false, 27)
                    return
                }
                /* From the containers: back to a terminal, or, with none, the window closes */
                val sessions = service?.sessionsOf(window).orEmpty()
                if (showingContainers && sessions.isNotEmpty()) {
                    select(if (session != null && session in sessions) session else sessions.last())
                } else {
                    finish()
                }
            }
        })
    }

    /* A quick action reaching a window that is already there */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val container = intent.getStringExtra(EXTRA_CONTAINER)
        if (container != null) {
            service?.openSession(window, container, null, null) ?: run { pendingContainer = container }
        } else if (intent.getBooleanExtra(EXTRA_SHOW_CONTAINERS, false)) {
            if (service != null) showContainers() else pendingShowContainers = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_WINDOW, window)
    }

    override fun onResume() {
        super.onResume()
        if (showingContainers) panel.refresh()
    }

    /* The settings, as they are now: at start, and whenever they change */
    private fun applySettings() {
        fontSp = settings.fontSizeSp().toFloat()
        setFontSize()
        terminalView.setTypeface(settings.typeface())
        terminalColor = settings.applyTheme()
        screen.setBackgroundColor(terminalColor)
        service?.sessionsOf(window)?.forEach { s ->
            val emulator = s.emulator ?: return@forEach
            emulator.mColors.reset()
            emulator.setCursorStyle()
        }
        terminalView.setTerminalCursorBlinkerRate(if (settings.cursorBlink()) 600 else 0)
        terminalView.setTerminalCursorBlinkerState(settings.cursorBlink(), true)
        extraKeys.setKeys(settings.extraKeys())
        updateExtraKeys()
        if (settings.keepScreenOn()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        terminalView.invalidate()
        refreshTabs()
    }

    /* With the soft keyboard, always or never; never on the containers tab */
    private fun updateExtraKeys() {
        val shown = if (::settings.isInitialized) settings.extraKeysShown() else "keyboard"
        val visible = !showingContainers && (shown == "always" || (shown == "keyboard" && imeVisible))
        extraKeys.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        settings.prefs().unregisterOnSharedPreferenceChangeListener(settingsListener)
        panel.destroy()
        service?.let { s ->
            s.removeListener(this)
            /* Closed for good: its tabs go to the main window, or end (a setting) */
            if (isFinishing && settings.closeEndsSessions()) {
                s.sessionsOf(window).forEach { s.closeSession(it) }
            } else if (isFinishing) {
                s.windowClosed(window)
            }
        }
        unbindService(connection)
        unbindService(display)
        super.onDestroy()
    }

    /* A new tab on the container of the terminal in view, or the containers to choose one */
    private fun newTab() {
        val s = service ?: return
        val container = current?.takeIf { !showingContainers }?.let { s.containerOf(it) }
        if (container == null) showContainers() else s.openSession(window, container, null, null)
    }

    /* A new tab on the container of the terminal in view, as a user chosen in a menu */
    private fun newTabAs(anchor: View) {
        val s = service ?: return
        val container = current?.takeIf { !showingContainers }?.let { s.containerOf(it) } ?: return
        UserChooser.show(this, anchor, container) { user ->
            s.openSession(window, container, user, null, login = user == null)
        }
    }

    /* The containers tab in view: the list instead of the terminal */
    private fun showContainers() {
        showingContainers = true
        message.visibility = View.GONE
        terminalView.visibility = View.GONE
        updateExtraKeys()
        panel.view().visibility = View.VISIBLE
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(terminalView.windowToken, 0)
        setTitle(R.string.containers)
        panel.refresh()
        refreshTabs()
    }

    private fun newWindow() {
        val s = service ?: return
        openWindow(s.newWindowId())
    }

    private fun openWindow(id: Int) {
        startActivity(Intent(this, TerminalActivity::class.java)
            .putExtra(EXTRA_WINDOW, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
    }

    private fun select(session: TerminalSession) {
        current = session
        showingContainers = false
        panel.view().visibility = View.GONE
        terminalView.visibility = View.VISIBLE
        updateExtraKeys()
        message.visibility = View.GONE
        terminalView.attachSession(session)
        terminalView.requestFocus()
        refreshTabs()
    }

    private fun refreshTabs() {
        tabs.removeAllViews()
        tabs.addView(containersTab())
        val s = service ?: return
        s.sessionsOf(window).forEachIndexed { i, session ->
            val title = s.titleOf(session) ?: session.title?.takeIf { it.isNotEmpty() }
                ?: "${session.mSessionName} ${i + 1}"
            tabs.addView(tab(session, title))
        }
        val c = current
        if (c != null && !showingContainers) {
            title = c.title?.takeIf { it.isNotEmpty() } ?: getString(R.string.app_name)
        }
    }

    /* The first tab: the containers, which cannot be closed */
    private fun containersTab(): View {
        val tint = color(if (showingContainers) R.attr.colorOnSurface else R.attr.colorOnSurfaceVariant)
        return tabShape(if (showingContainers) color(R.attr.colorSurface) else null).apply {
            setPadding(dp(12), 0, dp(16), 0)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_list)
                imageTintList = ColorStateList.valueOf(tint)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(context).apply {
                setText(R.string.tab_containers)
                setTextColor(tint)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(8), 0, 0, 0)
            })
            setOnClickListener { showContainers() }
            isFocusable = false
        }
    }

    /* A tab: rounded on top only, it stands on what it shows (FILL; null: not in view) */
    private fun tabShape(fill: Int?): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val r = dp(12).toFloat()
        background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(fill ?: color(R.attr.colorSurfaceContainerHighest))
        }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40))
            .apply { marginEnd = dp(4) }
    }

    private fun tab(session: TerminalSession, title: String): View {
        val selected = session === current && !showingContainers
        return tabShape(if (selected) terminalColor else null).apply {
            setPadding(dp(16), 0, dp(4), 0)
            addView(TextView(context).apply {
                text = title
                setTextColor(color(if (selected) R.attr.colorOnSurface else R.attr.colorOnSurfaceVariant))
                isSingleLine = true
                maxWidth = dp(220)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
            val ripple = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(color(R.attr.colorOnSurfaceVariant))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                contentDescription = getString(R.string.close_tab)
                setOnClickListener { service?.closeSession(session) }
                setBackgroundResource(ripple.resourceId)
            }, LinearLayout.LayoutParams(dp(32), dp(32)))
            setOnClickListener { select(session) }
            /* Its menu: long press, or the secondary button of the touchpad */
            setOnLongClickListener { tabMenu(it, session); true }
            setOnContextClickListener { tabMenu(it, session); true }
            isFocusable = false
        }
    }

    private fun tabMenu(anchor: View, session: TerminalSession) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, MENU_RENAME, 0, R.string.rename_tab)
        menu.menu.add(0, MENU_DUPLICATE, 1, R.string.duplicate_tab)
        menu.menu.add(0, MENU_MOVE, 2, R.string.move_tab)
        menu.menu.add(0, MENU_CLOSE, 3, R.string.close_tab)
        menu.setOnMenuItemClickListener { item ->
            val s = service ?: return@setOnMenuItemClickListener true
            when (item.itemId) {
                MENU_RENAME -> renameTab(session)
                MENU_DUPLICATE -> s.openSession(window, s.containerOf(session), s.userOf(session), null)
                MENU_MOVE -> {
                    /* Its own window: the tab goes there, as it is */
                    val id = s.newWindowId()
                    s.move(session, id)
                    openWindow(id)
                }
                else -> s.closeSession(session)
            }
            true
        }
        menu.show()
    }

    private fun renameTab(session: TerminalSession) {
        val s = service ?: return
        val layout = TextInputLayout(this).apply { hint = getString(R.string.tab_name) }
        val edit = TextInputEditText(layout.context).apply {
            isSingleLine = true
            setText(s.titleOf(session) ?: session.title)
            /* Selected: typing replaces it */
            setSelectAllOnFocus(true)
            requestFocus()
        }
        layout.addView(edit)
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(layout)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_tab)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.reset_tab_name) { _, _ -> s.rename(session, null) }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                s.rename(session, edit.text.toString().trim())
            }
            .show()
    }

    private fun barButton(bar: LinearLayout, icon: Int, description: Int,
                          onClick: View.OnClickListener): MaterialButton {
        val button = MaterialButton(this, null, R.attr.materialIconButtonStyle).apply {
            setIconResource(icon)
            contentDescription = getString(description)
            tooltipText = getString(description)
            isFocusable = false
            setOnClickListener(onClick)
        }
        bar.addView(button)
        return button
    }

    private fun color(attr: Int): Int = MaterialColors.getColor(this, attr, Color.GRAY)

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    /*
     * Only without a hardware keyboard: with one the IME would show just its
     * navigation bar, taking height from the terminal
     */
    private fun showKeyboard() {
        if (hasHardwareKeyboard()) return
        getSystemService(InputMethodManager::class.java).showSoftInput(terminalView, 0)
    }

    private fun hasHardwareKeyboard(): Boolean {
        val c = resources.configuration
        return c.keyboard != Configuration.KEYBOARD_NOKEYS &&
            c.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        /* The cover attached: the soft keyboard goes */
        if (hasHardwareKeyboard()) {
            getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(terminalView.windowToken, 0)
        }
    }

    private fun setFontSize() {
        terminalView.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp,
                resources.displayMetrics).roundToInt())
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(), resources.displayMetrics).roundToInt()

    /* SessionService.Listener */

    override fun onSessionsChanged() {
        val s = service ?: return
        val sessions = s.sessionsOf(window)
        if (sessions.isEmpty()) {
            current = null
            /* The last tab closed: back to the containers */
            if (!s.opening(window)) showContainers() else refreshTabs()
            return
        }
        val fresh = sessions.lastOrNull { it !in known }
        known.retainAll(sessions.toSet())
        known.addAll(sessions)
        if (fresh != null) {
            /* A new tab, opened here or by the containers screen: show it */
            select(fresh)
            showKeyboard()
            return
        }
        if (current == null || current !in sessions) {
            if (showingContainers) {
                current = sessions.last()
                refreshTabs()
            } else {
                select(sessions.last())
            }
            return
        }
        refreshTabs()
    }

    override fun onTextChanged(session: TerminalSession) {
        if (session === current) terminalView.onScreenUpdated()
    }

    override fun onSessionStartFailed(window: Int, message: String) {
        if (window != this.window) return
        this.message.visibility = View.GONE
        Snackbar.make(panel.view(), message, Snackbar.LENGTH_LONG).show()
        if (current == null) showContainers()
    }

    override fun onCreationsChanged() = panel.onCreationsChanged()

    override fun onCreationFailed(name: String, message: String) = panel.onCreationFailed(name, message)

    /* TerminalViewClient */

    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            fontSp = (fontSp * scale).coerceIn(MIN_FONT_SP, MAX_FONT_SP)
            setFontSize()
            return 1.0f
        }
        return scale
    }

    override fun onSingleTapUp(e: MotionEvent?) {
        terminalView.requestFocus()
        showKeyboard()
    }

    /* Back is Esc, sent by the back callback (key and gesture alike): not twice */
    override fun shouldBackButtonBeMappedToEscape() = false

    override fun shouldEnforceCharBasedInput() = false

    override fun shouldUseCtrlSpaceWorkaround() = false

    override fun isTerminalViewSelected() = true

    override fun copyModeChanged(copyMode: Boolean) {}

    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false

    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false

    override fun onLongPress(event: MotionEvent?) = false

    override fun readControlKey() = extraKeys.readCtrl()

    override fun readAltKey() = extraKeys.readAlt()

    override fun readShiftKey() = false

    override fun readFnKey() = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false

    override fun onEmulatorSet() {}

    override fun logError(tag: String?, message: String?) { Log.e(tag, message ?: "") }
    override fun logWarn(tag: String?, message: String?) { Log.w(tag, message ?: "") }
    override fun logInfo(tag: String?, message: String?) { Log.i(tag, message ?: "") }
    override fun logDebug(tag: String?, message: String?) { Log.d(tag, message ?: "") }
    override fun logVerbose(tag: String?, message: String?) { Log.v(tag, message ?: "") }

    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag, "", e) }

    companion object {
        const val EXTRA_WINDOW = "linuxcontainer.terminal.WINDOW"
        /* From the quick actions of the launcher: a new session on a container, or the containers */
        const val EXTRA_CONTAINER = "linuxcontainer.terminal.CONTAINER"
        const val EXTRA_SHOW_CONTAINERS = "linuxcontainer.terminal.SHOW_CONTAINERS"
        /*
         * The shell command of a desktop session: its compositor on the display
         * for desktops of the container (after the profile, which sets the other).
         * Desktops run their parts as units of the user's systemd (KDE Plasma
         * does), which outlive the session when it ends unclean (the window or
         * the app gone): what is left of one before is stopped first, and the
         * session stops its own as it ends, however it ends.
         */
        fun desktopSession(command: String) =
            "unset DISPLAY; export WAYLAND_DISPLAY=/run/lcf/wayland-desktop XDG_SESSION_TYPE=wayland; " +
                "stop() { systemctl --user stop graphical-session.target 2>/dev/null; }; " +
                "stop; trap 'stop; exit' HUP INT TERM; $command; stop"

        private const val MIN_FONT_SP = 6f
        private const val MAX_FONT_SP = 40f
        private const val MENU_RENAME = 1
        private const val MENU_DUPLICATE = 2
        private const val MENU_MOVE = 3
        private const val MENU_CLOSE = 4
    }
}
