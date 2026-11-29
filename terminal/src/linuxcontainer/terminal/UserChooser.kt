// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.view.View
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A menu of the users of a container (and root), to open a session as one of them. */
object UserChooser {
    fun show(activity: AppCompatActivity, anchor: View, container: String, chosen: (String) -> Unit) {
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
            users.forEachIndexed { i, u ->
                val label = if (u == default) activity.getString(R.string.session_as_default, u)
                            else activity.getString(R.string.session_as, u)
                menu.menu.add(0, i, i, label)
            }
            menu.setOnMenuItemClickListener {
                chosen(users[it.itemId])
                true
            }
            menu.show()
        }
    }
}
