package com.jarvis.familynode

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var idInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var pairCodeInput: EditText
    private lateinit var relayUrlInput: EditText
    private lateinit var relayTokenInput: EditText
    private lateinit var flashSwitch: Switch
    private lateinit var statusLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B101B"))
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(36))
        }
        root.addView(content)

        content.addView(TextView(this).apply {
            text = "Family Finder Node"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
        })
        content.addView(TextView(this).apply {
            text = "Agar HP ini tetap bisa dibunyikan lewat Wi-Fi rumah, atau lewat internet (data seluler / Wi-Fi lain) jika URL Relay HTTPS diisi. Tidak mengakses mikrofon, lokasi GPS, kontak, atau layar."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, dp(16))
        })

        statusLabel = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            background = cardBg("#162033", "#334155")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        content.addView(statusLabel, marginBottom(16))

        idInput = buildInput("ID Unik (contoh: hp_adek)")
        nameInput = buildInput("Nama Tampilan (contoh: HP adek)")
        pairCodeInput = buildInput("Kode Pairing Keluarga (min. 4 karakter)")
        relayUrlInput = buildInput("URL Relay HTTPS (opsional, contoh: https://domain-relay)")
        relayUrlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        relayTokenInput = buildInput("Token Auth Relay (opsional, samakan dengan server)")
        relayTokenInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

        flashSwitch = Switch(this).apply {
            text = "Kedipkan senter saat alarm berbunyi"
            setTextColor(Color.WHITE)
            textSize = 14f
            isChecked = FinderNodePrefs.isUseFlashlight(this@MainActivity)
        }

        idInput.setText(FinderNodePrefs.getDeviceId(this))
        nameInput.setText(FinderNodePrefs.getDeviceName(this))
        pairCodeInput.setText(FinderNodePrefs.getPairCode(this))
        relayUrlInput.setText(FinderNodePrefs.getRelayUrl(this))
        relayTokenInput.setText(FinderNodePrefs.getRelayToken(this))

        content.addView(label("Device ID"))
        content.addView(idInput, marginBottom(10))
        content.addView(label("Nama Perangkat"))
        content.addView(nameInput, marginBottom(10))
        content.addView(label("Kode Pairing Keluarga"))
        content.addView(pairCodeInput, marginBottom(10))
        content.addView(label("URL Relay HTTPS (opsional, untuk saat Wi-Fi mati)"))
        content.addView(relayUrlInput, marginBottom(10))
        content.addView(label("Token Auth Relay (opsional)"))
        content.addView(relayTokenInput, marginBottom(12))
        content.addView(flashSwitch, marginBottom(16))

        val activateBtn = buildButton("Simpan & Aktifkan Layanan", "#0284C7")
        activateBtn.setOnClickListener {
            val id = FinderNodePrefs.normalizeId(idInput.text.toString())
            val name = nameInput.text.toString().trim()
            val code = pairCodeInput.text.toString().trim()
            val relayUrl = FinderNodePrefs.normalizeRelayUrl(relayUrlInput.text.toString())
            val relayToken = relayTokenInput.text.toString().trim()
            if (id.isEmpty() || name.isEmpty() || code.length < 4) {
                toast("Isi ID, Nama, dan Kode Pairing minimal 4 karakter")
                return@setOnClickListener
            }
            if (relayUrl.isNotEmpty() && !FinderNodePrefs.isValidRelayUrl(relayUrl)) {
                toast("URL Relay harus valid dan diawali https://")
                return@setOnClickListener
            }
            FinderNodePrefs.saveConfig(
                ctx = this,
                deviceId = id,
                deviceName = name,
                pairCode = code,
                useFlash = flashSwitch.isChecked,
                enabled = true,
                relayUrl = relayUrl,
                relayToken = relayToken
            )
            idInput.setText(id)
            relayUrlInput.setText(relayUrl)
            ensureNotificationPermission()
            FinderNodeService.startService(this)
            updateStatusText(true)
            toast("Layanan diaktifkan")
        }
        content.addView(activateBtn, marginBottom(10))

        val testBtn = buildButton("Tes Alarm & Senter", "#EA580C")
        testBtn.setOnClickListener {
            FinderNodePrefs.saveConfig(
                ctx = this,
                deviceId = idInput.text.toString().ifBlank { "hp_keluarga" },
                deviceName = nameInput.text.toString().ifBlank { "HP Keluarga" },
                pairCode = pairCodeInput.text.toString(),
                useFlash = flashSwitch.isChecked,
                enabled = FinderNodePrefs.isEnabled(this),
                relayUrl = relayUrlInput.text.toString(),
                relayToken = relayTokenInput.text.toString()
            )
            ensureNotificationPermission()
            FinderNodeService.testAlarm(this)
        }
        content.addView(testBtn, marginBottom(10))

        val batteryBtn = buildButton("Kecualikan dari Hemat Baterai", "#0D9488")
        batteryBtn.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }
        content.addView(batteryBtn, marginBottom(6))

        content.addView(TextView(this).apply {
            text = "Tips mode data seluler: pastikan Penghemat Data tidak memblokir data latar belakang aplikasi ini."
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(12))
        })

        val stopBtn = buildButton("Matikan Layanan", "#DC2626")
        stopBtn.setOnClickListener {
            FinderNodeService.disableNode(this)
            updateStatusText(false)
            toast("Layanan dimatikan")
        }
        content.addView(stopBtn)

        setContentView(root)
        updateStatusText(FinderNodePrefs.isEnabled(this))
    }

    override fun onResume() {
        super.onResume()
        updateStatusText(FinderNodePrefs.isEnabled(this) && FinderNodeService.isServiceRunning)
    }

    private fun updateStatusText(active: Boolean) {
        if (active) {
            val hasRelay = FinderNodePrefs.isValidRelayUrl(FinderNodePrefs.getRelayUrl(this))
            statusLabel.text = if (hasRelay) {
                "Status: AKTIF • Wi-Fi rumah + Internet Relay"
            } else {
                "Status: AKTIF • Siaga di Wi-Fi rumah"
            }
            statusLabel.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            statusLabel.text = "Status: NONAKTIF"
            statusLabel.setTextColor(Color.parseColor("#F87171"))
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100
                )
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                } catch (_: Exception) {
                    toast("Atur pengecualian hemat baterai lewat Pengaturan HP.")
                }
            } else {
                toast("Sudah dikecualikan dari hemat baterai.")
            }
        }
    }

    private fun label(txt: String): TextView = TextView(this).apply {
        text = txt
        textSize = 13f
        setTextColor(Color.parseColor("#7DD3FC"))
        setPadding(0, 0, 0, dp(4))
    }

    private fun buildInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(Color.WHITE)
        setHintTextColor(Color.parseColor("#64748B"))
        background = cardBg("#131C2E", "#334155")
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun buildButton(label: String, colorHex: String): Button = Button(this).apply {
        text = label
        setTextColor(Color.WHITE)
        isAllCaps = false
        background = cardBg(colorHex, colorHex)
    }

    private fun cardBg(fillHex: String, strokeHex: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun marginBottom(dpVal: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 0, dp(dpVal))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
