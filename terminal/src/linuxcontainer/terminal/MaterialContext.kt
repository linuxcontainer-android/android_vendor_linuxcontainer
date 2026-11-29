// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.view.ContextThemeWrapper

/*
 * The screens of settings have the theme of the settings of Android (not
 * Material): the Material components (dialogs, text fields, snackbars) take
 * the Material theme of the app over it.
 */
fun Context.material(): Context = ContextThemeWrapper(this, R.style.Theme_LinuxTerminal_Material)
