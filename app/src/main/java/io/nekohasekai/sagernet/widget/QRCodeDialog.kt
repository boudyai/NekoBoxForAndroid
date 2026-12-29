package io.nekohasekai.sagernet.widget

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.createBitmap
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.WriterException
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

class QRCodeDialog() : DialogFragment() {

    companion object {
        private const val KEY_URL = "io.nekohasekai.sagernet.QRCodeDialog.KEY_URL"
        private const val KEY_NAME = "io.nekohasekai.sagernet.QRCodeDialog.KEY_NAME"
    }

    constructor(url: String, displayName: String) : this() {
        arguments = bundleOf(
            Pair(KEY_URL, url), Pair(KEY_NAME, displayName)
        )
    }

    /**
     * Based on:
     * https://android.googlesource.com/platform/
    packages/apps/Settings/+/0d706f0/src/com/android/settings/wifi/qrcode/QrCodeGenerator.java
     * https://android.googlesource.com/platform/
    packages/apps/Settings/+/8a9ccfd/src/com/android/settings/wifi/dpp/WifiDppQrCodeGeneratorFragment.java#153
     */
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View? {
        var pixelMin = 0
        try {
            val displayMetrics: DisplayMetrics = requireContext().resources.displayMetrics
            val height: Int = displayMetrics.heightPixels
            val width: Int = displayMetrics.widthPixels
            pixelMin = if (height > width) width else height
            pixelMin = (pixelMin * 0.8).roundToInt()
        } catch (_: Exception) {
        }

        val size = if (pixelMin > 0) pixelMin else resources.getDimensionPixelSize(R.dimen.qrcode_size)
        val url = arguments?.getString(KEY_URL) ?: return null
        val displayName = arguments?.getString(KEY_NAME) ?: ""

        val imageView = ImageView(context).apply {
            layoutParams = ViewGroup.LayoutParams(size, size)
        }

        viewLifecycleOwnerLiveData.observe(this) { owner ->
            owner?.lifecycleScope?.launch {
                try {
                    val bitmap = withContext(Dispatchers.Default) {
                        val hints = mutableMapOf<EncodeHintType, Any>()
                        if (!StandardCharsets.ISO_8859_1.newEncoder().canEncode(url)) {
                            hints[EncodeHintType.CHARACTER_SET] = StandardCharsets.UTF_8.name()
                        }
                        val qrBits = MultiFormatWriter().encode(url, BarcodeFormat.QR_CODE, size, size, hints)
                        val pixels = IntArray(size * size)
                        for (y in 0 until size) {
                            val rowOffset = y * size
                            for (x in 0 until size) {
                                pixels[rowOffset + x] = if (qrBits.get(x, y)) Color.BLACK else Color.WHITE
                            }
                        }
                        createBitmap(size, size, Bitmap.Config.RGB_565).apply {
                            setPixels(pixels, 0, size, 0, 0, size, size)
                        }
                    }
                    imageView.setImageBitmap(bitmap)
                } catch (e: WriterException) {
                    Logs.w(e)
                    (activity as? MainActivity)?.snackbar(e.readableMessage)?.show()
                    dismissAllowingStateLoss()
                }
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(imageView)
            addView(TextView(context).apply {
                gravity = Gravity.CENTER
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                text = displayName
            })
        }
    }
}