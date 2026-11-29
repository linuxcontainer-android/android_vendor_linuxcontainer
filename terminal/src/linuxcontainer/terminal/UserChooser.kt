// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.view.View
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A menu to open a session on a container: with a login prompt first, then
 * as one of its users (and root). CHOSEN gets the user, null for the login.
 */
object UserChooser {
    fun show(activity: AppCompatActivity, anchor: View, container: String, chosen: (String?) -> Unit) {
        activity.lifecycleScope.launch {
            val users = withContext(Dispatchers.IO) {
                try {
                    ContainerService.get()?.listUsers(container)?.toList()
                } catch (e: Exception) {
                    null
                }
            }.orEmpty().filter { it.matches(TerminalSettings.USER_NAME) } + "root"
            val default = TerminalSettings(activity).user(container)
            val menu = PopupMenu(activity, anchor)
            menu.menu.add(0, LOGIN, 0, R.string.session_login)
            users.forEachIndexed { i, u ->
                val label = if (u == default) activity.getString(R.string.session_as_default, u)
                            else activity.getString(R.string.session_as, u)
                menu.menu.add(0, i, i + 1, label)
            }
            menu.setOnMenuItemClickListener {
                chosen(if (it.itemId == LOGIN) null else users[it.itemId])
                true
            }
            menu.show()
        }
    }

    private const val LOGIN = 10000
}
