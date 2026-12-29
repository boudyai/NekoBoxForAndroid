/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package moe.matsuri.nb4a.ui

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.preference.DropDownPreference
import androidx.preference.PreferenceViewHolder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.getColorAttr
import kotlin.math.roundToInt

/**
 * Bend [DropDownPreference] to support
 * [Simple Menus](https://material.google.com/components/menus.html#menus-behavior).
 */


open class SimpleMenuPreference
@JvmOverloads constructor(
    context: Context?,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.dropdownPreferenceStyle,
    defStyleRes: Int = 0
) : DropDownPreference(context!!, attrs, defStyleAttr, defStyleRes) {

    companion object {
        private const val NIGHT_SELECTED_TINT_ALPHA = 0.24f
        private const val DAY_FALLBACK_TINT_ALPHA = 0.20f

        @ColorInt
        internal fun selectedItemBackgroundColor(
            @ColorInt baseBackground: Int,
            @ColorInt accentColor: Int,
            @ColorInt material100Color: Int,
            isNightMode: Boolean,
        ): Int {
            if (isNightMode) {
                return blendOver(baseBackground, accentColor, NIGHT_SELECTED_TINT_ALPHA)
            }
            return if (ExtendedKeyboard.relativeLuminance(material100Color) >= 0.5) {
                material100Color
            } else {
                blendOver(baseBackground, accentColor, DAY_FALLBACK_TINT_ALPHA)
            }
        }

        @ColorInt
        internal fun blendOver(
            @ColorInt background: Int,
            @ColorInt foreground: Int,
            alpha: Float,
        ): Int {
            val inv = 1f - alpha
            val r = (((foreground shr 16) and 0xFF) * alpha + ((background shr 16) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
            val g = (((foreground shr 8) and 0xFF) * alpha + ((background shr 8) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
            val b = ((foreground and 0xFF) * alpha + (background and 0xFF) * inv).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private lateinit var mAdapter: SimpleMenuAdapter

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val mSpinner = holder.itemView.findViewById<Spinner>(androidx.preference.R.id.spinner)
        mSpinner.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
        if (::mAdapter.isInitialized) {
            mAdapter.currentPosition = entryValues?.indexOf(value) ?: -1
        }
    }

    override fun createAdapter(): ArrayAdapter<CharSequence?> {
        mAdapter = SimpleMenuAdapter(getContext(), R.layout.simple_menu_dropdown_item)
        return mAdapter
    }

    override fun setValue(value: String?) {
        super.setValue(value)
        if (::mAdapter.isInitialized) {
            mAdapter.currentPosition = entryValues?.indexOf(value) ?: -1
            mAdapter.notifyDataSetChanged()
        }
    }

    private class SimpleMenuAdapter(context: Context, resource: Int) :
        ArrayAdapter<CharSequence?>(context, resource) {

        var currentPosition = -1

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View = super.getDropDownView(position, convertView, parent)
            val baseBackground = ContextCompat.getColor(
                context,
                R.color.preference_simple_menu_background
            )
            if (position == currentPosition) {
                val isNightMode =
                    (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                val selectedBg = selectedItemBackgroundColor(
                    baseBackground = baseBackground,
                    accentColor = context.getColorAttr(androidx.appcompat.R.attr.colorAccent),
                    material100Color = context.getColorAttr(R.attr.colorMaterial100),
                    isNightMode = isNightMode,
                )
                view.setBackgroundColor(selectedBg)
            } else {
                view.setBackgroundColor(baseBackground)
            }
            return view
        }
    }
}