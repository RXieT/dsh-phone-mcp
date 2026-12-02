package io.github.ccch1mneyyy.dsh_app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.mcp.McpConfig
import io.github.ccch1mneyyy.dsh_app.mcp.McpForegroundService
import io.github.ccch1mneyyy.dsh_app.mcp.McpHttpServer
import io.github.ccch1mneyyy.dsh_app.mcp.McpOAuthStore
import io.github.ccch1mneyyy.dsh_app.mcp.McpTlsLoader
import io.github.ccch1mneyyy.dsh_app.phone.ConfirmMode
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.a11y.MlKitLocalOcr
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPrefs
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var control: PhoneControl
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "phone-mcp-ui").apply { isDaemon = true } }
    private var suppressUiEvents = false

    private val statusSink: (Map<String, Any?>) -> Unit = { status ->
        runOnUiThread { renderStatus(status) }
    }
    private val mcpStateListener: () -> Unit = {
        runOnUiThread { renderMcpStatus() }
    }

    // Language views
    private lateinit var langGroup: RadioGroup

    // MCP views
    private lateinit var mcpStatusText: TextView
    private lateinit var mcpEndpointText: TextView
    private lateinit var mcpOAuthText: TextView
    private lateinit var mcpStartStopBtn: Button
    private lateinit var bindLocalRadio: RadioButton
    private lateinit var bindAllRadio: RadioButton
    private lateinit var portEdit: EditText
    private lateinit var publicUrlEdit: EditText
    private lateinit var authSwitch: MaterialSwitch
    private lateinit var autoStartSwitch: MaterialSwitch
    private lateinit var tlsSwitch: MaterialSwitch
    private lateinit var tlsPemRadio: RadioButton
    private lateinit var tlsP12Radio: RadioButton
    private lateinit var tlsPemRow: LinearLayout
    private lateinit var tlsP12Container: LinearLayout
    private lateinit var tlsP12PasswordEdit: EditText
    private lateinit var tlsCertStatusText: TextView
    private lateinit var tokenText: TextView

    private val pickPemCertLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importTlsUri(uri) { McpTlsLoader.importPemCert(this, it) }
    }
    private val pickPemKeyLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importTlsUri(uri) { McpTlsLoader.importPemKey(this, it) }
    }
    private val pickPkcs12Launcher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importTlsUri(uri) { McpTlsLoader.importPkcs12(this, it) }
    }

    // Phone control & permissions views
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var a11yStatusText: TextView
    private lateinit var keeperStatusText: TextView
    private lateinit var permStatusText: TextView

    // Overlay views
    private lateinit var overlayAutoFoldSwitch: MaterialSwitch
    private lateinit var overlayEdgeGlowSwitch: MaterialSwitch
    private lateinit var overlayOpacityGroup: RadioGroup

    // Background display views
    private lateinit var bgStatusText: TextView
    private lateinit var bgModeRadioGroup: RadioGroup
    private lateinit var bgKeepSwitch: MaterialSwitch
    private lateinit var bgPreviewSwitch: MaterialSwitch
    private lateinit var bgParallelGroup: RadioGroup
    private lateinit var adbPairCodeEdit: EditText
    private lateinit var adbPairPortEdit: EditText
    private lateinit var adbConnectPortEdit: EditText

    // Android shell views
    private lateinit var shellStatusText: TextView
    private lateinit var shellEnableSwitch: MaterialSwitch
    private lateinit var shellShizukuRadio: RadioButton
    private lateinit var shellAdbRadio: RadioButton

    // Safety & policy views
    private lateinit var confirmModeGroup: RadioGroup
    private lateinit var unlockSystemSwitch: MaterialSwitch
    private lateinit var unlockSecretSwitch: MaterialSwitch
    private lateinit var unlockOwnSwitch: MaterialSwitch
    private lateinit var ocrSwitch: MaterialSwitch

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppStrings.wrapBaseContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        control = PhoneControl.get(this)
        buildUi()
        control.prompts.handleOpenIntent(intent)
        loadConfigIntoInputs()
        renderMcpStatus()
        renderOverlayControls()
        renderPolicyControls()
        control.status { res -> res.getOrNull()?.let { runOnUiThread { renderStatus(it) } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        control.prompts.handleOpenIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        control.addSink(statusSink)
        McpForegroundService.addListener(mcpStateListener)
    }

    override fun onResume() {
        super.onResume()
        control.prompts.attachActivity(this, this)
        renderMcpStatus()
        refreshTlsCertPreview()
        renderOverlayControls()
        renderPolicyControls()
        control.status { res -> res.getOrNull()?.let { runOnUiThread { renderStatus(it) } } }
    }

    override fun onStop() {
        McpForegroundService.removeListener(mcpStateListener)
        control.removeSink(statusSink)
        super.onStop()
    }

    override fun onDestroy() {
        control.prompts.detachOwner(this)
        worker.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val scroll = NestedScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F5F7FB"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(40), dp(16), dp(32))
        }
        scroll.addView(root)

        // Header + Language switcher
        root.addView(TextView(this).apply {
            text = getString(R.string.ui_title)
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#182032"))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.ui_subtitle)
            textSize = 12f
            setTextColor(Color.parseColor("#5B6478"))
            setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(label(getString(R.string.ui_language_label)))
        langGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val langs = listOf(
            null to getString(R.string.ui_lang_system),
            AppStrings.LANG_ZH_CN to getString(R.string.ui_lang_zh_cn),
            AppStrings.LANG_ZH_TW to getString(R.string.ui_lang_zh_tw),
            AppStrings.LANG_EN to getString(R.string.ui_lang_en),
        )
        val curLang = AppStrings.language(this)
        suppressUiEvents = true
        langs.forEachIndexed { idx, (code, labelText) ->
            val rb = RadioButton(this).apply {
                id = 6000 + idx
                tag = code ?: AppStrings.LANG_SYSTEM
                text = labelText
                textSize = 12f
            }
            langGroup.addView(rb)
            if (code == curLang) langGroup.check(rb.id)
        }
        suppressUiEvents = false
        langGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val code = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            AppStrings.setLanguage(this, code)
            recreate()
        }
        root.addView(langGroup)

        // 1. MCP Server & OAuth 2.1 Card
        val mcpCard = addCard(root, getString(R.string.card_mcp_title))
        mcpStatusText = addInfoText(mcpCard, getString(R.string.mcp_status_stopped))
        mcpEndpointText = addInfoText(mcpCard, "-")
        mcpOAuthText = addInfoText(mcpCard, "-")

        mcpStartStopBtn = Button(this).apply {
            text = getString(R.string.btn_start_server)
            setOnClickListener {
                if (McpForegroundService.isRunning) {
                    McpForegroundService.stop(this@MainActivity)
                } else {
                    saveMcpInputs(restartIfRunning = false)
                    ensureNotificationsPermissionIfNeeded()
                    McpForegroundService.start(this@MainActivity)
                }
            }
        }
        mcpCard.addView(mcpStartStopBtn)

        mcpCard.addView(label(getString(R.string.label_bind_addr)))
        val bindGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        bindLocalRadio = RadioButton(this).apply { id = 1001; text = getString(R.string.bind_local) }
        bindAllRadio = RadioButton(this).apply { id = 1002; text = getString(R.string.bind_all) }
        bindGroup.addView(bindLocalRadio)
        bindGroup.addView(bindAllRadio)
        mcpCard.addView(bindGroup)

        mcpCard.addView(label(getString(R.string.label_port)))
        portEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "8765"
        }
        mcpCard.addView(portEdit)

        mcpCard.addView(label(getString(R.string.label_public_url)))
        publicUrlEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = getString(R.string.hint_public_url)
        }
        mcpCard.addView(publicUrlEdit)

        authSwitch = MaterialSwitch(this).apply { text = getString(R.string.switch_auth) }
        mcpCard.addView(authSwitch)

        autoStartSwitch = MaterialSwitch(this).apply { text = getString(R.string.switch_auto_start) }
        mcpCard.addView(autoStartSwitch)

        tlsSwitch = MaterialSwitch(this).apply { text = getString(R.string.switch_tls_enable) }
        mcpCard.addView(tlsSwitch)

        mcpCard.addView(label(getString(R.string.label_tls_format)))
        val tlsFormatGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        tlsPemRadio = RadioButton(this).apply { id = 1101; text = getString(R.string.tls_format_pem); textSize = 12f }
        tlsP12Radio = RadioButton(this).apply { id = 1102; text = getString(R.string.tls_format_pkcs12); textSize = 12f }
        tlsFormatGroup.addView(tlsPemRadio)
        tlsFormatGroup.addView(tlsP12Radio)
        tlsFormatGroup.setOnCheckedChangeListener { _, _ ->
            updateTlsFormatVisibility()
            if (!suppressUiEvents) refreshTlsCertPreview()
        }
        mcpCard.addView(tlsFormatGroup)

        tlsPemRow = rowOf(
            btn(getString(R.string.btn_import_pem_cert)) { pickPemCertLauncher.launch(arrayOf("*/*")) },
            btn(getString(R.string.btn_import_pem_key)) { pickPemKeyLauncher.launch(arrayOf("*/*")) },
        )
        mcpCard.addView(tlsPemRow)

        tlsP12Container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tlsP12PasswordEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.hint_tls_p12_password)
        }
        tlsP12Container.addView(tlsP12PasswordEdit)
        tlsP12Container.addView(btn(getString(R.string.btn_import_p12)) { pickPkcs12Launcher.launch(arrayOf("*/*")) })
        mcpCard.addView(tlsP12Container)

        tlsCertStatusText = addInfoText(mcpCard, "-")
        mcpCard.addView(btn(getString(R.string.btn_clear_tls_certs)) {
            McpTlsLoader.clearAll(this)
            refreshTlsCertPreview()
            toast(getString(R.string.toast_tls_cleared))
        })

        tokenText = addInfoText(mcpCard, "-")
        mcpCard.addView(rowOf(
            btn(getString(R.string.btn_save_apply)) {
                saveMcpInputs(restartIfRunning = true)
                toast(getString(R.string.toast_mcp_saved))
            },
            btn(getString(R.string.btn_copy_token)) {
                copyText("MCP Token", McpConfig.load(this).token)
            },
            btn(getString(R.string.btn_regen_token)) {
                McpConfig.regenerateToken(this)
                loadConfigIntoInputs()
                if (McpForegroundService.isRunning) McpForegroundService.start(this)
                renderMcpStatus()
                toast(getString(R.string.toast_token_regen))
            },
        ))
        mcpCard.addView(rowOf(
            btn(getString(R.string.btn_copy_url)) {
                copyText("MCP URL", currentDisplayEndpoint())
            },
            btn(getString(R.string.btn_copy_json)) {
                val cfg = McpConfig.load(this)
                val url = currentDisplayEndpoint()
                val json = if (cfg.authEnabled) {
                    """{"mcpServers":{"android-phone":{"type":"http","url":"$url","headers":{"Authorization":"Bearer ${cfg.token}"}}}}"""
                } else {
                    """{"mcpServers":{"android-phone":{"type":"http","url":"$url"}}}"""
                }
                copyText("MCP JSON", json)
            },
            btn(getString(R.string.btn_revoke_oauth)) {
                McpOAuthStore.get(this).revokeAll()
                renderMcpStatus()
                toast(getString(R.string.toast_oauth_revoked))
            },
        ))
        mcpCard.addView(btn(getString(R.string.btn_http_log)) { showHttpLog() })

        // 2. Phone Control & Permissions Card
        val ctrlCard = addCard(root, getString(R.string.card_ctrl_title))
        masterSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_master)
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                worker.execute {
                    if (checked) control.background.preparePhoneEnable()
                    control.setEnabled(checked)
                }
            }
        }
        ctrlCard.addView(masterSwitch)
        a11yStatusText = addInfoText(ctrlCard, "-")
        keeperStatusText = addInfoText(ctrlCard, "-")
        permStatusText = addInfoText(ctrlCard, "-")

        ctrlCard.addView(rowOf(
            btn(getString(R.string.btn_a11y_settings)) { startActivity(control.accessibilitySettingsIntent()) },
            btn(getString(R.string.btn_app_info)) { startActivity(control.appDetailsIntent()) },
        ))
        ctrlCard.addView(rowOf(
            btn(getString(R.string.btn_grant_a11y)) {
                toast(getString(R.string.toast_granting_a11y))
                worker.execute {
                    val res = control.grantSecureSettings { !isFinishing && !isDestroyed }
                    runOnUiThread {
                        val msg = if (res["ok"] == true) getString(R.string.toast_granted)
                        else (res["reason"]?.toString() ?: getString(R.string.toast_grant_failed))
                        toast(msg)
                    }
                }
            },
            btn(getString(R.string.btn_test_screen)) {
                worker.execute {
                    val res = control.testScreen()
                    runOnUiThread {
                        val title = if (res["ok"] == true) getString(R.string.dialog_screen_ok) else getString(R.string.dialog_screen_fail)
                        val body = (res["text"] ?: res["reason"] ?: "-").toString()
                        AlertDialog.Builder(this).setTitle(title).setMessage(body.take(4000))
                            .setPositiveButton(getString(R.string.dialog_ok), null).show()
                    }
                }
            },
        ))
        ctrlCard.addView(rowOf(
            btn(getString(R.string.btn_perm_notify)) { ensureNotificationsPermissionIfNeeded(forcePrompt = true) },
            btn(getString(R.string.btn_perm_calendar)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CALENDAR), 102)
            },
            btn(getString(R.string.btn_perm_battery)) { requestBatteryExemption() },
        ))

        // 3. Floating Bar & Ball (OverlayPrefs) Card
        val overlayCard = addCard(root, getString(R.string.card_overlay_title))
        overlayAutoFoldSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_overlay_autofold)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) OverlayPrefs.write(this@MainActivity, mapOf("autoCollapse" to checked))
            }
        }
        overlayEdgeGlowSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_overlay_glow)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) OverlayPrefs.write(this@MainActivity, mapOf("edgeGlow" to checked))
            }
        }
        overlayCard.addView(overlayAutoFoldSwitch)
        overlayCard.addView(overlayEdgeGlowSwitch)
        overlayCard.addView(label(getString(R.string.label_overlay_opacity)))
        overlayOpacityGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(30, 50, 70, 100).forEach { pct ->
            overlayOpacityGroup.addView(RadioButton(this).apply {
                id = 7000 + pct
                tag = pct
                text = "$pct%"
            })
        }
        overlayOpacityGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val pct = group.findViewById<RadioButton>(checkedId)?.tag as? Int ?: return@setOnCheckedChangeListener
            OverlayPrefs.write(this, mapOf("idleOpacity" to (pct / 100.0)))
        }
        overlayCard.addView(overlayOpacityGroup)

        // 4. Background Virtual Display (Do-Not-Disturb)
        val bgCard = addCard(root, getString(R.string.card_bg_title))
        bgStatusText = addInfoText(bgCard, "-")
        bgModeRadioGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val modes = listOf(
            "off" to getString(R.string.mode_off),
            "shizuku" to getString(R.string.mode_shizuku),
            "sui" to getString(R.string.mode_sui),
            "adb" to getString(R.string.mode_adb),
            "root" to getString(R.string.mode_root),
        )
        modes.forEachIndexed { idx, (wire, labelText) ->
            bgModeRadioGroup.addView(RadioButton(this).apply {
                id = 2000 + idx
                tag = wire
                text = labelText
            })
        }
        bgModeRadioGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val mode = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            worker.execute {
                control.background.clearKeepForMode(mode)?.let { control.background.saveKeep(it) }
                val res = control.background.setBackgroundMode(mode) { !isFinishing && !isDestroyed }
                runOnUiThread {
                    if (res["ok"] != true) toast(res["reason"]?.toString() ?: getString(R.string.toast_failed))
                }
            }
        }
        bgCard.addView(bgModeRadioGroup)

        bgCard.addView(rowOf(
            btn(getString(R.string.btn_req_shizuku)) {
                worker.execute {
                    val ok = control.background.requestShizukuPermission(null)
                    runOnUiThread { toast(getString(if (ok) R.string.toast_shizuku_ok else R.string.toast_shizuku_fail)) }
                }
            },
            btn(getString(R.string.btn_reconnect_mode)) {
                val checked = bgModeRadioGroup.findViewById<RadioButton>(bgModeRadioGroup.checkedRadioButtonId)?.tag as? String ?: "off"
                worker.execute {
                    val res = control.background.setBackgroundMode(checked) { !isFinishing && !isDestroyed }
                    runOnUiThread { toast(if (res["ok"] == true) getString(R.string.toast_connected) else (res["reason"]?.toString() ?: getString(R.string.toast_failed))) }
                }
            },
        ))

        bgCard.addView(label(getString(R.string.label_self_adb)))
        adbPairCodeEdit = EditText(this).apply { hint = getString(R.string.hint_adb_code); inputType = InputType.TYPE_CLASS_NUMBER }
        adbPairPortEdit = EditText(this).apply { hint = getString(R.string.hint_adb_pair_port); inputType = InputType.TYPE_CLASS_NUMBER }
        adbConnectPortEdit = EditText(this).apply { hint = getString(R.string.hint_adb_conn_port); inputType = InputType.TYPE_CLASS_NUMBER }
        bgCard.addView(adbPairCodeEdit)
        bgCard.addView(adbPairPortEdit)
        bgCard.addView(rowOf(
            btn(getString(R.string.btn_notif_pair)) {
                worker.execute {
                    val res = control.background.adbStartPairing()
                    runOnUiThread { toast(if (res["ok"] == true) getString(R.string.toast_check_notif) else (res["reason"]?.toString() ?: getString(R.string.toast_failed))) }
                }
            },
            btn(getString(R.string.btn_pair_adb)) {
                val code = adbPairCodeEdit.text.toString().trim()
                val port = adbPairPortEdit.text.toString().trim().toIntOrNull()
                worker.execute {
                    val res = control.background.adbPair(code, port)
                    runOnUiThread { toast(if (res["ok"] == true) getString(R.string.toast_paired) else (res["reason"]?.toString() ?: getString(R.string.toast_failed))) }
                }
            },
        ))
        bgCard.addView(adbConnectPortEdit)
        bgCard.addView(btn(getString(R.string.btn_connect_adb)) {
            val port = adbConnectPortEdit.text.toString().trim().toIntOrNull()
            worker.execute {
                val res = control.background.adbConnect(port) { !isFinishing && !isDestroyed }
                runOnUiThread { toast(if (res["ok"] == true) getString(R.string.toast_adb_connected) else (res["reason"]?.toString() ?: getString(R.string.toast_failed))) }
            }
        })

        bgKeepSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_bg_keep)
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                val selected = bgModeRadioGroup.findViewById<RadioButton>(bgModeRadioGroup.checkedRadioButtonId)?.tag as? String ?: "off"
                worker.execute {
                    val (ticket, err) = control.background.changeKeep(selected, checked)
                    if (ticket != null) {
                        val res = control.background.saveKeep(ticket)
                        if (res["ok"] != true) runOnUiThread { toast(res["reason"]?.toString() ?: getString(R.string.toast_failed)) }
                    } else if (err != null) {
                        runOnUiThread { toast(err) }
                    }
                }
            }
        }
        bgCard.addView(bgKeepSwitch)

        bgPreviewSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_bg_preview)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) control.preview.setEnabled(checked)
            }
        }
        bgCard.addView(bgPreviewSwitch)

        bgCard.addView(label(getString(R.string.label_bg_parallel)))
        bgParallelGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(1, 2, 3).forEach { n ->
            bgParallelGroup.addView(RadioButton(this).apply { id = 3000 + n; tag = n; text = "$n" })
        }
        bgParallelGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val n = group.findViewById<RadioButton>(checkedId)?.tag as? Int ?: return@setOnCheckedChangeListener
            worker.execute { control.setBackgroundParallelLimit(n) }
        }
        bgCard.addView(bgParallelGroup)

        // 5. Android Shell Card
        val shellCard = addCard(root, getString(R.string.card_shell_title))
        shellStatusText = addInfoText(shellCard, "-")
        shellEnableSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_shell_enable)
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                val backend = if (shellAdbRadio.isChecked) "adb" else "shizuku"
                worker.execute { control.shell.configure(checked, backend) }
            }
        }
        shellCard.addView(shellEnableSwitch)
        val shellGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        shellShizukuRadio = RadioButton(this).apply { id = 4001; text = getString(R.string.shell_shizuku) }
        shellAdbRadio = RadioButton(this).apply { id = 4002; text = getString(R.string.shell_adb) }
        shellGroup.addView(shellShizukuRadio)
        shellGroup.addView(shellAdbRadio)
        shellGroup.setOnCheckedChangeListener { _, _ ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val backend = if (shellAdbRadio.isChecked) "adb" else "shizuku"
            worker.execute { control.shell.configure(shellEnableSwitch.isChecked, backend) }
        }
        shellCard.addView(shellGroup)
        shellCard.addView(rowOf(
            btn(getString(R.string.btn_req_shizuku)) {
                worker.execute {
                    val ok = control.shell.requestShizukuPermission()
                    runOnUiThread { toast(getString(if (ok) R.string.toast_shizuku_ok else R.string.toast_shizuku_fail)) }
                }
            },
            btn(getString(R.string.btn_connect_shell)) {
                worker.execute {
                    val res = control.shell.connect()
                    runOnUiThread { toast(if (res["ok"] == true) getString(R.string.toast_shell_connected) else (res["errorCode"]?.toString() ?: getString(R.string.toast_failed))) }
                }
            },
        ))

        // 6. Safety & Policy Card
        val safeCard = addCard(root, getString(R.string.card_safety_title))
        safeCard.addView(label(getString(R.string.label_confirm_mode)))
        confirmModeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(
            ConfirmMode.ASK to getString(R.string.confirm_ask),
            ConfirmMode.TASK to getString(R.string.confirm_task),
            ConfirmMode.ALWAYS to getString(R.string.confirm_always),
        ).forEachIndexed { idx, (m, labelText) ->
            confirmModeGroup.addView(RadioButton(this).apply { id = 5000 + idx; tag = m.wire; text = labelText })
        }
        confirmModeGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val wire = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            worker.execute { control.setPolicies(mapOf("confirmMode" to wire)) }
        }
        safeCard.addView(confirmModeGroup)

        unlockSystemSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_unlock_system)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("systemPages" to checked))) }
            }
        }
        unlockSecretSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_unlock_secret)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("secretFields" to checked))) }
            }
        }
        unlockOwnSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_unlock_own)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("ownApp" to checked))) }
            }
        }
        ocrSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.switch_ocr)
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("localOcrEnabled" to checked)) }
            }
        }
        safeCard.addView(unlockSystemSwitch)
        safeCard.addView(unlockSecretSwitch)
        safeCard.addView(unlockOwnSwitch)
        safeCard.addView(ocrSwitch)

        safeCard.addView(rowOf(
            btn(getString(R.string.btn_stop_all)) {
                worker.execute {
                    control.stopAllTasks(getString(R.string.toast_all_stopped))
                    runOnUiThread { toast(getString(R.string.toast_all_stopped)) }
                }
            },
            btn(getString(R.string.btn_action_log)) { showActionLog() },
        ))

        setContentView(scroll)
    }

    private fun loadConfigIntoInputs() {
        val cfg = McpConfig.load(this)
        suppressUiEvents = true
        try {
            bindLocalRadio.isChecked = cfg.bindAddress == "127.0.0.1"
            bindAllRadio.isChecked = cfg.bindAddress == "0.0.0.0"
            portEdit.setText(cfg.port.toString())
            publicUrlEdit.setText(cfg.publicBaseUrl)
            authSwitch.isChecked = cfg.authEnabled
            autoStartSwitch.isChecked = cfg.autoStart
            tlsSwitch.isChecked = cfg.tlsEnabled
            tlsPemRadio.isChecked = cfg.tlsFormat != McpConfig.TLS_FORMAT_PKCS12
            tlsP12Radio.isChecked = cfg.tlsFormat == McpConfig.TLS_FORMAT_PKCS12
            tlsP12PasswordEdit.setText(cfg.tlsP12Password)
            updateTlsFormatVisibility()
        } finally {
            suppressUiEvents = false
        }
        tokenText.text = getString(R.string.token_fmt, cfg.token)
        refreshTlsCertPreview()
    }

    private fun saveMcpInputs(restartIfRunning: Boolean) {
        val prev = McpConfig.load(this)
        val bind = if (bindAllRadio.isChecked) "0.0.0.0" else "127.0.0.1"
        val port = portEdit.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: prev.port
        val tlsFormat = if (tlsP12Radio.isChecked) McpConfig.TLS_FORMAT_PKCS12 else McpConfig.TLS_FORMAT_PEM
        val updated = McpConfig.save(
            this,
            prev.copy(
                bindAddress = bind,
                port = port,
                authEnabled = authSwitch.isChecked,
                autoStart = autoStartSwitch.isChecked,
                publicBaseUrl = publicUrlEdit.text.toString(),
                tlsEnabled = tlsSwitch.isChecked,
                tlsFormat = tlsFormat,
                tlsP12Password = tlsP12PasswordEdit.text.toString(),
            ),
        )
        portEdit.setText(updated.port.toString())
        publicUrlEdit.setText(updated.publicBaseUrl)
        if (restartIfRunning && McpForegroundService.isRunning) {
            McpForegroundService.start(this)
        }
        renderMcpStatus()
        refreshTlsCertPreview()
    }

    private fun updateTlsFormatVisibility() {
        val isP12 = tlsP12Radio.isChecked
        tlsPemRow.visibility = if (isP12) View.GONE else View.VISIBLE
        tlsP12Container.visibility = if (isP12) View.VISIBLE else View.GONE
    }

    private fun importTlsUri(uri: Uri, importer: (Uri) -> McpTlsLoader.ImportResult) {
        worker.execute {
            val res = importer(uri)
            runOnUiThread {
                if (res.ok) {
                    toast(getString(R.string.toast_tls_import_ok, res.fileName))
                } else {
                    toast(getString(R.string.toast_tls_import_fail, res.fileName, res.error ?: "-"))
                }
                refreshTlsCertPreview()
            }
        }
    }

    private fun refreshTlsCertPreview() {
        val format = if (tlsP12Radio.isChecked) McpConfig.TLS_FORMAT_PKCS12 else McpConfig.TLS_FORMAT_PEM
        val password = tlsP12PasswordEdit.text.toString()
        val previewCfg = McpConfig.load(this).copy(tlsFormat = format, tlsP12Password = password)
        worker.execute {
            val filesLine = if (format == McpConfig.TLS_FORMAT_PKCS12) {
                getString(R.string.tls_files_p12_fmt, McpTlsLoader.hasPkcs12(this).toString())
            } else {
                getString(
                    R.string.tls_files_pem_fmt,
                    McpTlsLoader.hasPemCert(this).toString(),
                    McpTlsLoader.hasPemKey(this).toString(),
                )
            }
            val info = McpTlsLoader.inspect(this, previewCfg)
            val domains = (listOfNotNull(info.subjectCn) + info.sans).distinct().joinToString(", ").ifEmpty { "-" }
            val expires = if (info.notAfterMs > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(info.notAfterMs))
            } else "-"
            val statusLine = if (info.valid) {
                getString(R.string.tls_cert_ready_fmt, domains, info.issuerCn ?: "-", expires, info.chainLength)
            } else {
                val baseErr = getString(R.string.tls_cert_error_fmt, info.format.uppercase(Locale.US), info.error ?: "-")
                if (info.subjectCn != null || info.sans.isNotEmpty()) {
                    baseErr + getString(R.string.tls_cert_meta_fmt, domains, expires)
                } else {
                    baseErr
                }
            }
            val warnLine = if (info.selfSigned) getString(R.string.tls_cert_self_signed_warn) else ""
            val combined = "$filesLine\n$statusLine$warnLine"
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    tlsCertStatusText.text = combined
                }
            }
        }
    }

    private fun currentDisplayEndpoint(): String {
        val cfg = McpConfig.load(this)
        if (cfg.publicBaseUrl.isNotBlank()) return cfg.endpointUrl()
        return if (cfg.bindAddress == "0.0.0.0") {
            val lanIp = findLanIpv4()
            cfg.endpointUrl(lanIp ?: "127.0.0.1")
        } else {
            cfg.endpointUrl()
        }
    }

    private fun findLanIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }
            ?.firstOrNull { addr -> addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun renderMcpStatus() {
        val running = McpForegroundService.isRunning
        val err = McpForegroundService.lastError
        mcpStartStopBtn.text = getString(if (running) R.string.btn_stop_server else R.string.btn_start_server)
        mcpStatusText.text = when {
            running -> getString(R.string.mcp_status_running)
            err != null -> getString(R.string.mcp_status_error, err)
            else -> getString(R.string.mcp_status_stopped)
        }
        val cfg = McpConfig.load(this)
        val ep = currentDisplayEndpoint()
        mcpEndpointText.text = getString(R.string.mcp_endpoint_fmt, ep, cfg.bindAddress, cfg.port)
        val oauth = McpOAuthStore.get(this)
        mcpOAuthText.text = getString(R.string.mcp_oauth_status_fmt, oauth.clientCount(), oauth.tokenCount())
        tokenText.text = getString(R.string.token_fmt, cfg.token)
    }

    private fun renderOverlayControls() {
        suppressUiEvents = true
        try {
            val prefs = OverlayPrefs.read(this)
            overlayAutoFoldSwitch.isChecked = prefs.autoFold
            overlayEdgeGlowSwitch.isChecked = prefs.edgeGlow
            val pct = (prefs.idleOpacity * 100f).roundToInt()
            val nearest = listOf(30, 50, 70, 100).minByOrNull { kotlin.math.abs(it - pct) } ?: 70
            overlayOpacityGroup.check(7000 + nearest)
        } finally {
            suppressUiEvents = false
        }
    }

    private fun renderPolicyControls() {
        suppressUiEvents = true
        try {
            val p = control.policies()
            val targetId = when (p.confirmMode) {
                ConfirmMode.ASK -> 5000
                ConfirmMode.TASK -> 5001
                ConfirmMode.ALWAYS -> 5002
            }
            confirmModeGroup.check(targetId)
            unlockSystemSwitch.isChecked = p.unlocks.systemPages
            unlockSecretSwitch.isChecked = p.unlocks.secretFields
            unlockOwnSwitch.isChecked = p.unlocks.ownApp
            ocrSwitch.isChecked = MlKitLocalOcr.get(this).enabled
        } finally {
            suppressUiEvents = false
        }
    }

    private fun renderStatus(s: Map<String, Any?>) {
        suppressUiEvents = true
        try {
            masterSwitch.isChecked = s["enabled"] == true
            val a11y = s["a11y"] as? Map<*, *>
            val a11yEnabled = a11y?.get("enabled") == true
            val a11yConn = a11y?.get("serviceConnected") == true
            a11yStatusText.text = getString(R.string.a11y_status_fmt, a11yEnabled.toString(), a11yConn.toString())

            val keeper = s["a11yKeeper"] as? Map<*, *>
            val keeperGranted = keeper?.get("granted") == true
            val keeperPath = (keeper?.get("path") ?: "-").toString()
            keeperStatusText.text = getString(R.string.keeper_status_fmt, keeperGranted.toString(), keeperPath)

            val notifOk = s["notifications"] == true
            val calOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            val pm = getSystemService(PowerManager::class.java)
            val battOk = pm.isIgnoringBatteryOptimizations(packageName)
            permStatusText.text = getString(R.string.perm_status_fmt, notifOk.toString(), calOk.toString(), battOk.toString())

            val bg = s["background"] as? Map<*, *>
            val bgMode = (bg?.get("mode") as? String) ?: "off"
            val bgReady = bg?.get("ready") == true
            val bgReason = bg?.get("reason") as? String
            val bgKeep = bg?.get("keep") as? Map<*, *>
            val bgPreview = (bg?.get("preview") as? Map<*, *>)?.get("enabled") == true
            val bgPar = (bg?.get("parallelism") as? Map<*, *>)?.get("configuredLimit") as? Int ?: 1

            bgStatusText.text = getString(R.string.bg_status_fmt, bgMode, bgReady.toString()) +
                (bgReason?.let { getString(R.string.bg_reason_fmt, it) } ?: "")
            for (i in 0 until bgModeRadioGroup.childCount) {
                val rb = bgModeRadioGroup.getChildAt(i) as? RadioButton ?: continue
                if (rb.tag == bgMode) {
                    bgModeRadioGroup.check(rb.id)
                    break
                }
            }
            bgKeepSwitch.isChecked = bgKeep?.get("enabled") == true
            bgPreviewSwitch.isChecked = bgPreview
            bgParallelGroup.check(3000 + bgPar.coerceIn(1, 3))

            val shell = control.shell.status()
            val shEn = shell["enabled"] == true
            val shBackend = (shell["backend"] as? String) ?: "shizuku"
            val shReady = shell["ready"] == true
            val shUid = (shell["uid"] ?: "-").toString()
            val shReason = shell["reasonCode"]?.toString()
            shellEnableSwitch.isChecked = shEn
            shellShizukuRadio.isChecked = shBackend != "adb"
            shellAdbRadio.isChecked = shBackend == "adb"
            shellStatusText.text = getString(R.string.shell_status_fmt, shEn.toString(), shBackend, shReady.toString(), shUid) +
                (shReason?.let { getString(R.string.shell_reason_fmt, it) } ?: "")
        } finally {
            suppressUiEvents = false
        }
        renderPolicyControls()
    }

    private fun showHttpLog() {
        val items = McpHttpServer.recentLogs()
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val text = if (items.isEmpty()) getString(R.string.dialog_http_log_empty) else items.joinToString("\n") { e ->
            val t = fmt.format(Date(e.timeMs))
            "[$t] ${e.status} ${e.method} ${e.path}\n  ${e.note}"
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_http_log_title, items.size))
            .setMessage(text)
            .setPositiveButton(getString(R.string.dialog_ok), null)
            .show()
    }

    private fun showActionLog() {
        val items = control.log.toMaps(50)
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val text = if (items.isEmpty()) getString(R.string.dialog_log_empty) else items.joinToString("\n\n") { e ->
            val t = fmt.format(Date((e["time"] as? Long) ?: 0L))
            "[$t] ${e["tool"]} (${e["decision"]}) ${e["app"] ?: ""}\n${e["summary"]}"
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_log_title, items.size))
            .setMessage(text)
            .setPositiveButton(getString(R.string.dialog_ok), null)
            .show()
    }

    private fun ensureNotificationsPermissionIfNeeded(forcePrompt: Boolean = false) {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted || forcePrompt) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
    }

    private fun requestBatteryExemption() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName")),
            )
        }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun copyText(labelText: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(labelText, value))
        toast(getString(R.string.toast_copied_fmt, labelText))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun addCard(parent: LinearLayout, title: String): LinearLayout {
        val card = MaterialCardView(this).apply {
            radius = dp(12).toFloat()
            cardElevation = dp(1).toFloat()
            setCardBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        inner.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D263B"))
            setPadding(0, 0, 0, dp(8))
        })
        card.addView(inner)
        parent.addView(card)
        return inner
    }

    private fun addInfoText(parent: LinearLayout, initial: String): TextView =
        TextView(this).apply {
            text = initial
            textSize = 13f
            setTextColor(Color.parseColor("#3B4559"))
            setPadding(0, dp(2), 0, dp(6))
        }.also { parent.addView(it) }

    private fun label(textValue: String): TextView =
        TextView(this).apply {
            text = textValue
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4F5B73"))
            setPadding(0, dp(8), 0, dp(2))
        }

    private fun btn(title: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = title
            textSize = 11.5f
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    private fun rowOf(vararg buttons: Button): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            buttons.forEachIndexed { idx, b ->
                b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                addView(b)
            }
        }
}
