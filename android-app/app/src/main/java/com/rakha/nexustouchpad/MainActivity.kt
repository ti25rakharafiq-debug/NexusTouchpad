package com.rakha.nexustouchpad

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.rakha.nexustouchpad.databinding.ActivityMainBinding
import com.rakha.nexustouchpad.net.RemoteConnectionManager
import com.rakha.nexustouchpad.ui.TouchpadView
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Keeps the connection alive when the orientation toggle recreates the Activity. */
class ConnectionViewModel(app: Application) : AndroidViewModel(app) {
    val manager = RemoteConnectionManager(app.applicationContext)

    override fun onCleared() {
        manager.release()
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var manager: RemoteConnectionManager
    private lateinit var prefs: SharedPreferences

    private var onSettings = false
    private var typed = ""
    private var muteKeyboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("nexus_ui_prefs", Context.MODE_PRIVATE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        manager = ViewModelProvider(this)[ConnectionViewModel::class.java].manager

        setupWindow()
        applyOrientation(prefs.getBoolean(KEY_LANDSCAPE, false))
        applyHeaderLayout(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        setupNavigation()
        setupSettings()
        setupTouchpad()
        setupTools()
        observeState()

        showPage(savedInstanceState?.getBoolean(KEY_SETTINGS) ?: false)
        setMediaBar(savedInstanceState?.getBoolean(KEY_MEDIA) ?: false)
        setKeyboardBar(savedInstanceState?.getBoolean(KEY_KEYBOARD) ?: false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SETTINGS, onSettings)
        outState.putBoolean(KEY_MEDIA, binding.barMedia.visibility == View.VISIBLE)
        outState.putBoolean(KEY_KEYBOARD, binding.barKeyboard.visibility == View.VISIBLE)
    }

    override fun onPause() {
        binding.btnLeft.isPressed = false
        binding.btnRight.isPressed = false
        binding.touchpad.releaseAll()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyHeaderLayout(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun applyOrientation(landscape: Boolean) {
        binding.btnOrientation.text = if (landscape) "Landscape" else "Portrait"
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun applyHeaderLayout(landscape: Boolean) {
        binding.topBar.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        listOf(binding.statusRow, binding.tabRow).forEach { row ->
            val lp = row.layoutParams as LinearLayout.LayoutParams
            lp.width = if (landscape) 0 else ViewGroup.LayoutParams.MATCH_PARENT
            lp.weight = if (landscape) 1f else 0f
            row.layoutParams = lp
        }
        val clicks = binding.rowClicks.layoutParams
        clicks.height = ((if (landscape) 48 else 60) * resources.displayMetrics.density).roundToInt()
        binding.rowClicks.layoutParams = clicks
    }

    private fun setupNavigation() {
        binding.btnTabTouchpad.setOnClickListener { showPage(false) }
        binding.btnTabSettings.setOnClickListener { showPage(true) }
        binding.btnOrientation.setOnClickListener {
            val landscape = !prefs.getBoolean(KEY_LANDSCAPE, false)
            prefs.edit().putBoolean(KEY_LANDSCAPE, landscape).apply()
            binding.touchpad.releaseAll()
            applyOrientation(landscape)
        }
    }

    private fun showPage(settings: Boolean) {
        onSettings = settings
        if (settings) {
            binding.touchpad.releaseAll()
            setKeyboardBar(false)
        } else {
            hideIme()
        }
        binding.pageSettings.visibility = if (settings) View.VISIBLE else View.GONE
        binding.pageTouchpad.visibility = if (settings) View.GONE else View.VISIBLE
        binding.btnTabTouchpad.highlight(!settings)
        binding.btnTabSettings.highlight(settings)
    }

    private fun setupSettings() {
        binding.etAppId.setText(manager.getSavedAppId())
        binding.etPin.setText(manager.getSavedPin())

        binding.btnConnect.setOnClickListener {
            val appId = binding.etAppId.text.toString().trim()
            val pin = binding.etPin.text.toString().trim()
            when {
                appId.length != 6 -> binding.etAppId.error = "App ID harus 6 digit"
                pin.length != 4 -> binding.etPin.error = "PIN harus 4 digit"
                else -> {
                    hideIme()
                    manager.connect(appId, pin)
                }
            }
        }
        binding.btnDisconnect.setOnClickListener {
            binding.touchpad.releaseAll()
            manager.disconnect()
        }

        val sensitivity = prefs.getFloat(KEY_SENSITIVITY, 1.6f).coerceIn(0.5f, 3.5f)
        val scroll = prefs.getFloat(KEY_SCROLL, 1.2f).coerceIn(0.5f, 3.0f)
        binding.sliderSensitivity.value = sensitivity
        binding.sliderScroll.value = scroll
        applySensitivity(sensitivity)
        applyScrollSpeed(scroll)

        binding.sliderSensitivity.addOnChangeListener { _, value, _ ->
            val rounded = (value * 10).roundToInt() / 10f
            prefs.edit().putFloat(KEY_SENSITIVITY, rounded).apply()
            applySensitivity(rounded)
        }
        binding.sliderScroll.addOnChangeListener { _, value, _ ->
            val rounded = (value * 10).roundToInt() / 10f
            prefs.edit().putFloat(KEY_SCROLL, rounded).apply()
            applyScrollSpeed(rounded)
        }
    }

    private fun applySensitivity(value: Float) {
        binding.touchpad.sensitivity = value
        binding.tvSensitivity.text = String.format(Locale.US, "Cursor Sensitivity  %.1fx", value)
    }

    private fun applyScrollSpeed(value: Float) {
        binding.touchpad.scrollSpeed = value
        binding.tvScrollSpeed.text = String.format(Locale.US, "Scroll Speed  %.1fx", value)
    }

    private fun setupTouchpad() {
        binding.touchpad.onMouse = { buttons, dx, dy, wheelY, wheelX ->
            manager.sendMouse(buttons, dx, dy, wheelY, wheelX)
        }
        binding.touchpad.onZoom = { delta -> manager.sendZoom(delta) }
        bindMouseButton(binding.btnLeft, TouchpadView.LEFT)
        bindMouseButton(binding.btnRight, TouchpadView.RIGHT)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindMouseButton(button: MaterialButton, mask: Int) {
        val pressed = intArrayOf(android.R.attr.state_pressed)
        button.backgroundTintList = ColorStateList(
            arrayOf(pressed, intArrayOf()), intArrayOf(CORAL, SURFACE)
        )
        button.setTextColor(ColorStateList(arrayOf(pressed, intArrayOf()), intArrayOf(BG, TEXT)))
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    binding.touchpad.setButton(mask, true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    binding.touchpad.setButton(mask, false)
                }
            }
            true
        }
        button.setOnClickListener {
            binding.touchpad.setButton(mask, true)
            binding.touchpad.setButton(mask, false)
        }
    }

    private fun setupTools() {
        binding.btnToggleMedia.setOnClickListener {
            setMediaBar(binding.barMedia.visibility != View.VISIBLE)
        }
        binding.btnToggleKeyboard.setOnClickListener {
            setKeyboardBar(binding.barKeyboard.visibility != View.VISIBLE)
        }

        mapOf(
            binding.btnNext to 1,
            binding.btnPrev to 2,
            binding.btnVolUp to 3,
            binding.btnVolDown to 4,
            binding.btnAltTab to 5
        ).forEach { (button, code) ->
            button.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                manager.sendShortcut(code)
            }
        }

        binding.etKeyboard.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val now = s?.toString().orEmpty()
                if (!muteKeyboard) sendDiff(typed, now)
                typed = now
            }
        })
        binding.etKeyboard.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == KeyEvent.ACTION_DOWN) pressEnter()
            true
        }
        binding.etKeyboard.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_DOWN &&
                binding.etKeyboard.text.isNullOrEmpty()
            ) {
                manager.sendShortcut(KEY_CODE_BACKSPACE)
                true
            } else {
                false
            }
        }
        binding.btnEnter.setOnClickListener { pressEnter() }
        binding.btnBackspace.setOnClickListener {
            val text = binding.etKeyboard.text
            if (text.isNullOrEmpty()) {
                manager.sendShortcut(KEY_CODE_BACKSPACE)
            } else {
                text.delete(Character.offsetByCodePoints(text, text.length, -1), text.length)
            }
        }
    }

    private fun sendDiff(old: String, new: String) {
        val keep = old.commonPrefixWith(new).length
        val removed = old.substring(keep)
        repeat(removed.codePointCount(0, removed.length)) {
            manager.sendShortcut(KEY_CODE_BACKSPACE)
        }
        val added = new.substring(keep)
        if (added.isNotEmpty()) manager.sendText(added)
    }

    private fun pressEnter() {
        manager.sendShortcut(KEY_CODE_ENTER)
        clearKeyboardField()
    }

    private fun clearKeyboardField() {
        muteKeyboard = true
        binding.etKeyboard.text?.clear()
        muteKeyboard = false
        typed = ""
    }

    private fun setMediaBar(open: Boolean) {
        binding.barMedia.visibility = if (open) View.VISIBLE else View.GONE
        binding.btnToggleMedia.highlight(open)
    }

    private fun setKeyboardBar(open: Boolean) {
        val wasOpen = binding.barKeyboard.visibility == View.VISIBLE
        binding.barKeyboard.visibility = if (open) View.VISIBLE else View.GONE
        binding.btnToggleKeyboard.highlight(open)
        if (open) {
            binding.etKeyboard.requestFocus()
            binding.etKeyboard.postDelayed({
                imm().showSoftInput(binding.etKeyboard, InputMethodManager.SHOW_IMPLICIT)
            }, 150)
        } else if (wasOpen) {
            hideIme()
            clearKeyboardField()
        }
    }

    private fun imm() = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    private fun hideIme() {
        imm().hideSoftInputFromWindow(binding.root.windowToken, 0)
        currentFocus?.clearFocus()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                manager.stateFlow.collect { state ->
                    showStatus(
                        connected = state.isConnected,
                        host = state.hostName,
                        transport = state.transportMode,
                        latency = state.latencyMs.toInt()
                    )
                }
            }
        }
    }

    private fun showStatus(connected: Boolean, host: String, transport: String, latency: Int?) {
        binding.tvStatus.text =
            if (connected) "Connected • ${host.ifBlank { "PC" }}" else "Disconnected"
        binding.tvStatus.setTextColor(if (connected) BG else TEXT)
        binding.cardStatus.setCardBackgroundColor(if (connected) MINT else SURFACE)
        binding.tvTransport.text = when {
            !connected -> "—"
            transport.contains("LAN", ignoreCase = true) -> "LAN Direct"
            transport.contains("CLOUD", ignoreCase = true) ||
                transport.contains("RELAY", ignoreCase = true) -> "Cloud Relay"
            else -> "—"
        }
        binding.tvLatency.text =
            if (connected && latency != null && latency >= 0) "$latency ms" else "— ms"
    }

    private fun MaterialButton.highlight(on: Boolean) {
        backgroundTintList = ColorStateList.valueOf(if (on) CORAL else SURFACE)
        setTextColor(if (on) BG else TEXT)
    }

    private companion object {
        val BG = Color.parseColor("#141316")
        val SURFACE = Color.parseColor("#1E1D22")
        val CORAL = Color.parseColor("#FF7A59")
        val MINT = Color.parseColor("#2CEAA3")
        val TEXT = Color.parseColor("#F4F1EA")

        const val KEY_CODE_ENTER = 6
        const val KEY_CODE_BACKSPACE = 7

        const val KEY_SENSITIVITY = "sensitivity"
        const val KEY_SCROLL = "scroll_speed"
        const val KEY_LANDSCAPE = "landscape"
        const val KEY_SETTINGS = "page_settings"
        const val KEY_MEDIA = "bar_media"
        const val KEY_KEYBOARD = "bar_keyboard"
    }
}
