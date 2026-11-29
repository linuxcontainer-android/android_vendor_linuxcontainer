// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.util.AttributeSet
import android.widget.CompoundButton
import androidx.preference.PreferenceViewHolder
import com.android.settingslib.widget.TwoTargetPreference

/**
 * Automatic login as a user, as the settings of Android show a feature with
 * its own choices: the row chooses the user (its click listener), the switch
 * at its end (after the arrow and the divider) turns the login on or off.
 * Off, the sessions start with a login prompt. The switch reports through
 * the change listener (Boolean), and shows the state only if it accepts.
 */
class AutoLoginPreference @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TwoTargetPreference(context, attrs) {
    var checked = false
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    /** The switch can be turned on (there is a user to log in as). */
    var switchEnabled = true
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    override fun getSecondTargetResId(): Int =
        com.android.settingslib.widget.theme.R.layout.settingslib_expressive_preference_switch

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val switch = holder.findViewById(androidx.preference.R.id.switchWidget) as? CompoundButton
            ?: return
        switch.isChecked = checked
        switch.isEnabled = switchEnabled || checked
        switch.contentDescription = title
        /*
         * A target of its own: the switch (and the frame around it) toggles,
         * the rest of the row chooses the user. Taps only (no dragging).
         */
        val toggle = android.view.View.OnClickListener {
            if (!switch.isEnabled) return@OnClickListener
            val on = !checked
            if (callChangeListener(on)) checked = on
            switch.isChecked = checked
        }
        switch.isClickable = true
        switch.setOnClickListener(toggle)
        switch.setOnTouchListener { _, e -> e.actionMasked == android.view.MotionEvent.ACTION_MOVE }
        holder.findViewById(android.R.id.widget_frame)?.apply {
            isClickable = true
            setOnClickListener(toggle)
        }
    }
}
