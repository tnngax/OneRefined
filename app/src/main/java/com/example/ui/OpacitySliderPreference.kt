package com.example.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.SeslProgressBar
import androidx.appcompat.widget.SeslSeekBar
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.example.R
import dev.oneuiproject.oneui.ktx.setShowTickMarks
import dev.oneuiproject.oneui.widget.SeekBarPlus

/**
 * One UI 6 opacity control displaying:
 * Opacity                     XX%
 * [ SeekBarPlus ]
 * Updates the right-aligned percentage directly while dragging without rebinding the RecyclerView row.
 */
class OpacitySliderPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle,
    defStyleRes: Int = 0,
) : Preference(context, attrs, defStyleAttr, defStyleRes) {

    var sliderValue: Int = 50
        private set

    private var onProgressChangedListener: ((Int) -> Unit)? = null
    private var onTrackingFinishedListener: (() -> Unit)? = null

    private var boundValueView: TextView? = null
    private var boundSeekBar: SeekBarPlus? = null

    init {
        layoutResource = R.layout.pref_oneui_opacity
        isSelectable = false
        isPersistent = false
    }

    fun setListeners(
        onChanged: (Int) -> Unit,
        onFinished: () -> Unit,
    ) {
        onProgressChangedListener = onChanged
        onTrackingFinishedListener = onFinished
    }

    fun setSliderValue(percent: Int) {
        val safe = percent.coerceIn(0, 100)
        sliderValue = safe
        boundValueView?.text = formatValue(safe)
        boundSeekBar?.let { seekBar ->
            if (seekBar.progress != safe) {
                seekBar.progress = safe
            }
        }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val alpha = if (isEnabled) 1f else 0.4f
        val titleView = holder.findViewById(android.R.id.title) as? TextView
        val valueView = holder.findViewById(android.R.id.summary) as? TextView
        val seekBar = holder.findViewById(R.id.opacity_seekbar) as? SeekBarPlus

        boundValueView = valueView
        boundSeekBar = seekBar

        titleView?.apply {
            text = context.getString(R.string.clock_opacity_label)
            isEnabled = this@OpacitySliderPreference.isEnabled
            this.alpha = alpha
        }

        valueView?.apply {
            text = formatValue(sliderValue)
            visibility = View.VISIBLE
            isEnabled = this@OpacitySliderPreference.isEnabled
            this.alpha = alpha
        }

        seekBar?.apply {
            setOnSeekBarChangeListener(null)
            setMode(SeslProgressBar.MODE_EXPAND)
            setSeamless(true)
            setShowTickMarks(false)
            max = 100
            progress = sliderValue.coerceIn(0, 100)
            isEnabled = this@OpacitySliderPreference.isEnabled
            this.alpha = alpha
            contentDescription = this@OpacitySliderPreference.title
                ?: context.getString(R.string.clock_opacity_label)
            setOnSeekBarChangeListener(
                object : SeslSeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seslSeekBar: SeslSeekBar?,
                        progress: Int,
                        fromUser: Boolean,
                    ) {
                        val safe = progress.coerceIn(0, 100)
                        sliderValue = safe
                        valueView?.text = formatValue(safe)
                        if (fromUser) {
                            onProgressChangedListener?.invoke(safe)
                        }
                    }

                    override fun onStartTrackingTouch(seslSeekBar: SeslSeekBar?) = Unit

                    override fun onStopTrackingTouch(seslSeekBar: SeslSeekBar?) {
                        onTrackingFinishedListener?.invoke()
                    }
                },
            )
        }
    }

    private fun formatValue(percent: Int): String {
        val safe = percent.coerceIn(0, 100)
        return context.getString(R.string.clock_opacity_value, safe)
    }
}
