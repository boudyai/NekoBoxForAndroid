package io.nekohasekai.sagernet.ui

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.Theme
import moe.matsuri.nb4a.ui.ExtendedKeyboard

abstract class ThemedActivity : AppCompatActivity {
    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    var themeResId = 0
    var uiMode = 0
    open val isDialog = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!isDialog) {
            Theme.apply(this)
        } else {
            Theme.applyDialog(this)
        }
        Theme.applyNightTheme()

        super.onCreate(savedInstanceState)

        uiMode = resources.configuration.uiMode

        if (!isDialog && Build.VERSION.SDK_INT >= 35) {
            configureEdgeToEdgeInsets()
        }
    }

    private fun configureEdgeToEdgeInsets() {
        val isNightMode =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val primaryColor = getColorAttr(androidx.appcompat.R.attr.colorPrimary)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = ExtendedKeyboard.relativeLuminance(primaryColor) > 0.5
            isAppearanceLightNavigationBars = !isNightMode
        }

        val content = findViewById<View>(android.R.id.content) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val statusBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val captionBar = insets.getInsets(WindowInsetsCompat.Type.captionBar())
            val displayCutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())

            val left = maxOf(statusBars.left, navBars.left, captionBar.left, displayCutout.left)
            val right = maxOf(statusBars.right, navBars.right, captionBar.right, displayCutout.right)
            val top = maxOf(statusBars.top, captionBar.top, displayCutout.top)

            view.updatePadding(left = left, right = right)
            findViewById<View>(R.id.appbar)?.updatePadding(top = top)

            WindowInsetsCompat.Builder(insets)
                .setInsets(
                    WindowInsetsCompat.Type.statusBars(),
                    Insets.of(0, statusBars.top, 0, statusBars.bottom),
                )
                .setInsets(
                    WindowInsetsCompat.Type.navigationBars(),
                    Insets.of(0, navBars.top, 0, navBars.bottom),
                )
                .setInsets(
                    WindowInsetsCompat.Type.captionBar(),
                    Insets.of(0, captionBar.top, 0, captionBar.bottom),
                )
                .setInsets(
                    WindowInsetsCompat.Type.displayCutout(),
                    Insets.of(0, displayCutout.top, 0, displayCutout.bottom),
                )
                .build()
        }

        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: FragmentManager,
                    f: Fragment,
                    v: View,
                    savedInstanceState: Bundle?,
                ) {
                    ViewCompat.requestApplyInsets(content)
                }
            },
            true,
        )
    }

    override fun setTheme(resId: Int) {
        super.setTheme(resId)

        themeResId = resId
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (newConfig.uiMode != uiMode) {
            uiMode = newConfig.uiMode
            ActivityCompat.recreate(this)
        }
    }

    fun snackbar(@StringRes resId: Int): Snackbar = snackbar("").setText(resId)
    fun snackbar(text: CharSequence): Snackbar = snackbarInternal(text).apply {
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).apply {
            maxLines = 10
        }
    }

    internal open fun snackbarInternal(text: CharSequence): Snackbar = throw NotImplementedError()

}