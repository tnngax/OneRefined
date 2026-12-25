package com.example.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.widget.AppCompatSpinner
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.example.R

/**
 * One UI 6 inline style selector displaying:
 * Style <CurrentValue> [Spinner]
 */
class StyleSpinnerPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle,
    defStyleRes: Int = 0,
) : Preference(context, attrs, defStyleAttr, defStyleRes) {

    private var entries: List<CharSequence> = emptyList()
    private var entryValues: List<String> = emptyList()
    private var selectedIndex: Int = 0
    private var onValueSelectedListener: ((String) -> Unit)? = null
    private var isUpdatingSpinner = false

    private var boundValueView: TextView? = null
    private var boundSpinner: AppCompatSpinner? = null

    init {
        layoutResource = R.layout.pref_oneui_style_spinner
        isPersistent = false
    }

    fun setOptions(
        entriesResId: Int,
        valuesResId: Int,
        onSelected: (String) -> Unit,
    ) {
        entries = context.resources.getTextArray(entriesResId).toList()
        entryValues = context.resources.getStringArray(valuesResId).toList()
        onValueSelectedListener = onSelected
        notifyChanged()
    }

    fun setSelectedValue(value: String) {
        val index = entryValues.indexOf(value).takeIf { it >= 0 } ?: 0
        selectedIndex = index
        boundValueView?.text = currentEntryLabel()
        boundSpinner?.let { spinner ->
            if (spinner.selectedItemPosition != index && index < (spinner.adapter?.count ?: 0)) {
                isUpdatingSpinner = true
                spinner.setSelection(index, false)
                isUpdatingSpinner = false
            }
        }
    }

    fun getSelectedValue(): String = entryValues.getOrNull(selectedIndex).orEmpty()

    private fun currentEntryLabel(): CharSequence = entries.getOrNull(selectedIndex) ?: ""

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val rowAlpha = if (isEnabled) 1f else 0.4f
        val titleView = holder.findViewById(android.R.id.title) as? TextView
        val valueView = holder.findViewById(android.R.id.summary) as? TextView
        val spinner = holder.findViewById(R.id.style_spinner) as? AppCompatSpinner

        boundValueView = valueView
        boundSpinner = spinner

        titleView?.apply {
            isEnabled = this@StyleSpinnerPreference.isEnabled
            this.alpha = rowAlpha
        }

        valueView?.apply {
            text = currentEntryLabel()
            visibility = if (entries.isNotEmpty()) View.VISIBLE else View.GONE
            isEnabled = this@StyleSpinnerPreference.isEnabled
            this.alpha = rowAlpha
        }

        spinner?.apply {
            val adapter = object : ArrayAdapter<CharSequence>(
                context,
                R.layout.item_spinner_arrow_only,
                entries,
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val view = super.getView(position, convertView, parent) as TextView
                    view.text = ""
                    return view
                }
            }.apply {
                setDropDownViewResource(
                    androidx.appcompat.R.layout.support_simple_spinner_dropdown_item,
                )
            }

            isUpdatingSpinner = true
            this.onItemSelectedListener = null
            this.adapter = adapter
            val safeIndex = selectedIndex.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
            if (entries.isNotEmpty()) {
                setSelection(safeIndex, false)
            }
            isUpdatingSpinner = false

            isEnabled = this@StyleSpinnerPreference.isEnabled
            this.alpha = rowAlpha
            contentDescription = "${this@StyleSpinnerPreference.title ?: ""} ${currentEntryLabel()}".trim()

            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    if (isUpdatingSpinner || position !in entryValues.indices) return
                    val changed = position != selectedIndex
                    selectedIndex = position
                    valueView?.text = currentEntryLabel()
                    contentDescription =
                        "${this@StyleSpinnerPreference.title ?: ""} ${currentEntryLabel()}".trim()
                    if (changed) {
                        onValueSelectedListener?.invoke(entryValues[position])
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }

        holder.itemView.setOnClickListener {
            if (isEnabled) {
                spinner?.performClick()
            }
        }
    }
}
