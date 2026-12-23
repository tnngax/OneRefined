package com.example.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreferenceCompat
import com.example.R

/**
 * One UI 6 row displaying:
 * Title [Action button] | [SwitchCompat]
 */
class SwitchActionPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.switchPreferenceCompatStyle,
    defStyleRes: Int = 0,
) : SwitchPreferenceCompat(context, attrs, defStyleAttr, defStyleRes) {

    var onActionClickListener: (() -> Unit)? = null

    init {
        layoutResource = R.layout.pref_oneui_switch_action
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val rowAlpha = if (isEnabled) 1f else 0.4f
        val titleView = holder.findViewById(android.R.id.title) as? TextView
        val actionButton = holder.findViewById(R.id.action_button) as? ImageButton
        val dividerView = holder.findViewById(R.id.switch_divider)
        val switchView = holder.findViewById(android.R.id.switch_widget) as? SwitchCompat

        titleView?.apply {
            isEnabled = this@SwitchActionPreference.isEnabled
            alpha = rowAlpha
        }

        val actionEnabled = isEnabled && isChecked
        actionButton?.apply {
            setImageResource(dev.oneuiproject.oneui.R.drawable.ic_oui_edit_outline)
            isEnabled = actionEnabled
            isClickable = actionEnabled
            alpha = if (actionEnabled) 1f else 0.4f
            setOnClickListener {
                if (this@SwitchActionPreference.isEnabled && this@SwitchActionPreference.isChecked) {
                    onActionClickListener?.invoke()
                }
            }
        }

        dividerView?.alpha = rowAlpha

        switchView?.apply {
            setOnCheckedChangeListener(null)
            isChecked = this@SwitchActionPreference.isChecked
            isEnabled = this@SwitchActionPreference.isEnabled
            setOnClickListener {
                val target = isChecked
                if (callChangeListener(target)) {
                    this@SwitchActionPreference.isChecked = target
                } else {
                    isChecked = !target
                }
            }
        }

        holder.itemView.setOnClickListener {
            if (!this@SwitchActionPreference.isEnabled) return@setOnClickListener
            val target = !isChecked
            if (callChangeListener(target)) {
                isChecked = target
            }
        }
    }
}
