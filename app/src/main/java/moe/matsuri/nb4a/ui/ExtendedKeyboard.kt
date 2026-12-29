/*
 * Copyright 2021 Squircle IDE contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package moe.matsuri.nb4a.ui

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.ColorInt
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.nekohasekai.sagernet.databinding.ItemKeyboardKeyBinding
import io.nekohasekai.sagernet.ktx.getColorAttr

class ExtendedKeyboard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    companion object {
        private const val COLOR_BLACK = 0xFF000000.toInt()
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()

        val DEFAULT_JSON_KEYS: List<String> = listOf("{", "}", "[", "]", ",", ":", "_", "\"")

        // WCAG crossover luminance where black and white yield equal contrast (~4.58:1):
        // sqrt(1.05 * 0.05) - 0.05 ≈ 0.1791
        private const val WCAG_CONTRAST_LUMINANCE_THRESHOLD = 0.179

        @ColorInt
        fun contrastingForegroundColor(@ColorInt backgroundColor: Int): Int {
            return if (relativeLuminance(backgroundColor) > WCAG_CONTRAST_LUMINANCE_THRESHOLD) {
                COLOR_BLACK
            } else {
                COLOR_WHITE
            }
        }

        internal fun relativeLuminance(@ColorInt color: Int): Double {
            fun linearize(channel: Int): Double {
                val c = channel / 255.0
                return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
            }
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)
        }
    }

    private lateinit var keyAdapter: KeyAdapter
    @ColorInt
    private var keyTextColor: Int = resolveKeyTextColor()

    private fun resolveKeyTextColor(): Int {
        val bg = background
        if (bg is ColorDrawable) {
            return contrastingForegroundColor(bg.color)
        }
        return contrastingForegroundColor(context.getColorAttr(androidx.appcompat.R.attr.colorPrimary))
    }

    override fun setBackgroundColor(@ColorInt color: Int) {
        super.setBackgroundColor(color)
        keyTextColor = contrastingForegroundColor(color)
        if (::keyAdapter.isInitialized) {
            keyAdapter.updateTextColor(keyTextColor)
        }
    }

    fun setKeyListener(keyListener: OnKeyListener) {
        keyAdapter = KeyAdapter(keyListener, keyTextColor)
        adapter = keyAdapter
    }

    fun submitList(keys: List<String>) {
        keyAdapter.submitList(keys)
    }

    private class KeyAdapter(
        private val keyListener: OnKeyListener,
        @ColorInt private var textColor: Int,
    ) : ListAdapter<String, KeyAdapter.KeyViewHolder>(diffCallback) {

        companion object {
            private val diffCallback = object : DiffUtil.ItemCallback<String>() {
                override fun areItemsTheSame(oldItem: String, newItem: String): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: String, newItem: String): Boolean {
                    return oldItem == newItem
                }
            }
        }

        fun updateTextColor(@ColorInt color: Int) {
            if (textColor != color) {
                textColor = color
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): KeyViewHolder {
            return KeyViewHolder.create(parent, keyListener)
        }

        override fun onBindViewHolder(holder: KeyViewHolder, position: Int) {
            holder.bind(getItem(position), textColor)
        }

        private class KeyViewHolder(
            private val binding: ItemKeyboardKeyBinding,
            private val keyListener: OnKeyListener
        ) : ViewHolder(binding.root) {

            companion object {
                fun create(parent: ViewGroup, keyListener: OnKeyListener): KeyViewHolder {
                    val inflater = LayoutInflater.from(parent.context)
                    val binding = ItemKeyboardKeyBinding.inflate(inflater, parent, false)
                    return KeyViewHolder(binding, keyListener)
                }
            }

            private lateinit var char: String

            init {
                itemView.setOnClickListener {
                    keyListener.onKey(char)
                }
            }

            fun bind(item: String, @ColorInt textColor: Int) {
                char = item
                binding.itemTitle.text = char
                binding.itemTitle.setTextColor(textColor)
            }
        }
    }

    fun interface OnKeyListener {
        fun onKey(char: String)
    }
}