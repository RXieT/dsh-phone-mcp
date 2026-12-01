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
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.ccch1mneyyy.dsh_app.mcp.McpConfig
import io.github.ccch1mneyyy.dsh_app.mcp.McpForegroundService
import io.github.ccch1mneyyy.dsh_app.phone.ConfirmMode
import io.github.ccch1mneyyy.dsh_app.phone.Json
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.a11y.MlKitLocalOcr
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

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

    // MCP views
    private lateinit var mcpStatusText: TextView
    private lateinit var mcpEndpointText: TextView
    private lateinit var mcpStartStopBtn: Button
    private lateinit var bindLocalRadio: RadioButton
    private lateinit var bindAllRadio: RadioButton
    private lateinit var portEdit: EditText
    private lateinit var authSwitch: MaterialSwitch
    private lateinit var autoStartSwitch: MaterialSwitch
    private lateinit var tokenText: TextView

    // Phone control & permissions views
    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var a11yStatusText: TextView
    private lateinit var keeperStatusText: TextView
    private lateinit var permStatusText: TextView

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        control = PhoneControl.get(this)
        buildUi()
        control.prompts.handleOpenIntent(intent)
        loadConfigIntoInputs()
        renderMcpStatus()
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

        // Header
        root.addView(TextView(this).apply {
            text = "Phone MCP Server"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#182032"))
        })
        root.addView(TextView(this).apply {
            text = "Standalone MCP Streamable HTTP · Accessibility · Background Display (Root/Shizuku/Sui/ADB) · AGPL-3.0"
            textSize = 12f
            setTextColor(Color.parseColor("#5B6478"))
            setPadding(0, dp(4), 0, dp(14))
        })

        // 1. MCP Server Card
        val mcpCard = addCard(root, "1. MCP Streamable HTTP Server")
        mcpStatusText = addInfoText(mcpCard, "Status: Stopped")
        mcpEndpointText = addInfoText(mcpCard, "Endpoint: -")

        mcpStartStopBtn = Button(this).apply {
            text = "Start MCP Server"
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

        mcpCard.addView(label("Bind Address"))
        val bindGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        bindLocalRadio = RadioButton(this).apply { id = 1001; text = "127.0.0.1 (Local/ADB)" }
        bindAllRadio = RadioButton(this).apply { id = 1002; text = "0.0.0.0 (LAN/Tailscale)" }
        bindGroup.addView(bindLocalRadio)
        bindGroup.addView(bindAllRadio)
        mcpCard.addView(bindGroup)

        mcpCard.addView(label("Port (1024-65535)"))
        portEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "8765"
        }
        mcpCard.addView(portEdit)

        authSwitch = MaterialSwitch(this).apply { text = "Require Bearer / ?token= Auth" }
        mcpCard.addView(authSwitch)

        autoStartSwitch = MaterialSwitch(this).apply { text = "Auto-start on device boot" }
        mcpCard.addView(autoStartSwitch)

        tokenText = addInfoText(mcpCard, "Token: -")
        mcpCard.addView(rowOf(
            btn("Save & Apply") {
                saveMcpInputs(restartIfRunning = true)
                toast("MCP settings saved")
            },
            btn("Copy Token") {
                copyText("MCP Token", McpConfig.load(this).token)
            },
            btn("Regenerate") {
                McpConfig.regenerateToken(this)
                loadConfigIntoInputs()
                if (McpForegroundService.isRunning) McpForegroundService.start(this)
                renderMcpStatus()
                toast("Token regenerated")
            },
        ))
        mcpCard.addView(rowOf(
            btn("Copy MCP URL") {
                copyText("MCP URL", currentDisplayEndpoint())
            },
            btn("Copy JSON Config") {
                val cfg = McpConfig.load(this)
                val url = currentDisplayEndpoint()
                val json = if (cfg.authEnabled) {
                    """{"mcpServers":{"android-phone":{"type":"http","url":"$url","headers":{"Authorization":"Bearer ${cfg.token}"}}}}"""
                } else {
                    """{"mcpServers":{"android-phone":{"type":"http","url":"$url"}}}"""
                }
                copyText("MCP Client Config", json)
            },
        ))

        // 2. Phone Control & Permissions Card
        val ctrlCard = addCard(root, "2. Phone Control & Permissions")
        masterSwitch = MaterialSwitch(this).apply {
            text = "Enable Phone Control (Master Switch)"
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                worker.execute {
                    if (checked) control.background.preparePhoneEnable()
                    control.setEnabled(checked)
                }
            }
        }
        ctrlCard.addView(masterSwitch)
        a11yStatusText = addInfoText(ctrlCard, "Accessibility: -")
        keeperStatusText = addInfoText(ctrlCard, "Auto-Restore A11y (WRITE_SECURE_SETTINGS): -")
        permStatusText = addInfoText(ctrlCard, "Permissions: -")

        ctrlCard.addView(rowOf(
            btn("Accessibility Settings") { startActivity(control.accessibilitySettingsIntent()) },
            btn("App Info (Restricted)") { startActivity(control.appDetailsIntent()) },
        ))
        ctrlCard.addView(rowOf(
            btn("Grant Auto-Restore A11y") {
                toast("Granting WRITE_SECURE_SETTINGS...")
                worker.execute {
                    val res = control.grantSecureSettings { !isFinishing && !isDestroyed }
                    runOnUiThread {
                        val msg = if (res["ok"] == true) "Granted!" else (res["reason"]?.toString() ?: "Failed (connect Shizuku/ADB or run adb pm grant)")
                        toast(msg)
                    }
                }
            },
            btn("Test Screen Read") {
                worker.execute {
                    val res = control.testScreen()
                    runOnUiThread {
                        val title = if (res["ok"] == true) "Screen Read OK" else "Screen Read Failed"
                        val body = (res["text"] ?: res["reason"] ?: "Empty").toString()
                        AlertDialog.Builder(this).setTitle(title).setMessage(body.take(4000))
                            .setPositiveButton("OK", null).show()
                    }
                }
            },
        ))
        ctrlCard.addView(rowOf(
            btn("Notify Perm") { ensureNotificationsPermissionIfNeeded(forcePrompt = true) },
            btn("Calendar Perm") {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CALENDAR), 102)
            },
            btn("Battery Exempt") { requestBatteryExemption() },
        ))

        // 3. Background Virtual Display (不打扰模式)
        val bgCard = addCard(root, "3. Background Virtual Display (不打扰模式, Android 14+)")
        bgStatusText = addInfoText(bgCard, "Mode: off")
        bgModeRadioGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val modes = listOf("off" to "Off", "shizuku" to "Shizuku", "sui" to "Sui", "adb" to "Self-ADB (Wireless Debugging)", "root" to "Root (su)")
        modes.forEachIndexed { idx, (wire, labelText) ->
            val rb = RadioButton(this).apply {
                id = 2000 + idx
                tag = wire
                text = labelText
            }
            bgModeRadioGroup.addView(rb)
        }
        bgModeRadioGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val rb = group.findViewById<RadioButton>(checkedId) ?: return@setOnCheckedChangeListener
            val mode = rb.tag as? String ?: return@setOnCheckedChangeListener
            worker.execute {
                control.background.clearKeepForMode(mode)?.let { control.background.saveKeep(it) }
                val res = control.background.setBackgroundMode(mode) { !isFinishing && !isDestroyed }
                runOnUiThread {
                    if (res["ok"] != true) toast(res["reason"]?.toString() ?: "Mode switch returned false")
                }
            }
        }
        bgCard.addView(bgModeRadioGroup)

        bgCard.addView(rowOf(
            btn("Request Shizuku Perm") {
                worker.execute {
                    val ok = control.background.requestShizukuPermission(null)
                    runOnUiThread { toast(if (ok) "Shizuku permission requested/ok" else "Shizuku unavailable") }
                }
            },
            btn("Reconnect Mode") {
                val checked = bgModeRadioGroup.findViewById<RadioButton>(bgModeRadioGroup.checkedRadioButtonId)?.tag as? String ?: "off"
                worker.execute {
                    val res = control.background.setBackgroundMode(checked) { !isFinishing && !isDestroyed }
                    runOnUiThread { toast(if (res["ok"] == true) "Connected" else (res["reason"]?.toString() ?: "Failed")) }
                }
            },
        ))

        bgCard.addView(label("Self-ADB Wireless Pairing / Connect"))
        adbPairCodeEdit = EditText(this).apply { hint = "6-digit pairing code"; inputType = InputType.TYPE_CLASS_NUMBER }
        adbPairPortEdit = EditText(this).apply { hint = "Pairing port (optional)"; inputType = InputType.TYPE_CLASS_NUMBER }
        adbConnectPortEdit = EditText(this).apply { hint = "Connect port (optional)"; inputType = InputType.TYPE_CLASS_NUMBER }
        bgCard.addView(adbPairCodeEdit)
        bgCard.addView(adbPairPortEdit)
        bgCard.addView(rowOf(
            btn("Notif Pair Helper") {
                worker.execute {
                    val res = control.background.adbStartPairing()
                    runOnUiThread { toast(if (res["ok"] == true) "Check notification shade" else (res["reason"]?.toString() ?: "Failed")) }
                }
            },
            btn("Pair ADB") {
                val code = adbPairCodeEdit.text.toString().trim()
                val port = adbPairPortEdit.text.toString().trim().toIntOrNull()
                worker.execute {
                    val res = control.background.adbPair(code, port)
                    runOnUiThread { toast(if (res["ok"] == true) "Paired!" else (res["reason"]?.toString() ?: "Pair failed")) }
                }
            },
        ))
        bgCard.addView(adbConnectPortEdit)
        bgCard.addView(btn("Connect Self-ADB") {
            val port = adbConnectPortEdit.text.toString().trim().toIntOrNull()
            worker.execute {
                val res = control.background.adbConnect(port) { !isFinishing && !isDestroyed }
                runOnUiThread { toast(if (res["ok"] == true) "ADB Connected" else (res["reason"]?.toString() ?: "Connect failed")) }
            }
        })

        bgKeepSwitch = MaterialSwitch(this).apply {
            text = "Keep Background Channel Alive (Auto-Restore)"
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                val selected = bgModeRadioGroup.findViewById<RadioButton>(bgModeRadioGroup.checkedRadioButtonId)?.tag as? String ?: "off"
                worker.execute {
                    val (ticket, err) = control.background.changeKeep(selected, checked)
                    if (ticket != null) {
                        val res = control.background.saveKeep(ticket)
                        if (res["ok"] != true) runOnUiThread { toast(res["reason"]?.toString() ?: "Save failed") }
                    } else if (err != null) {
                        runOnUiThread { toast("Keep unavailable: $err") }
                    }
                }
            }
        }
        bgCard.addView(bgKeepSwitch)

        bgPreviewSwitch = MaterialSwitch(this).apply {
            text = "Background Screen Preview Window"
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                control.preview.setEnabled(checked)
            }
        }
        bgCard.addView(bgPreviewSwitch)

        bgCard.addView(label("Background Parallel Limit"))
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

        // 4. Android Shell Card
        val shellCard = addCard(root, "4. Android Shell (android_shell tool)")
        shellStatusText = addInfoText(shellCard, "Shell: -")
        shellEnableSwitch = MaterialSwitch(this).apply {
            text = "Enable Android Shell Tool"
            setOnCheckedChangeListener { _, checked ->
                if (suppressUiEvents) return@setOnCheckedChangeListener
                val backend = if (shellAdbRadio.isChecked) "adb" else "shizuku"
                worker.execute { control.shell.configure(checked, backend) }
            }
        }
        shellCard.addView(shellEnableSwitch)
        val shellGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        shellShizukuRadio = RadioButton(this).apply { id = 4001; text = "Shizuku / Sui" }
        shellAdbRadio = RadioButton(this).apply { id = 4002; text = "Self-ADB" }
        shellGroup.addView(shellShizukuRadio)
        shellGroup.addView(shellAdbRadio)
        shellGroup.setOnCheckedChangeListener { _, _ ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val backend = if (shellAdbRadio.isChecked) "adb" else "shizuku"
            worker.execute { control.shell.configure(shellEnableSwitch.isChecked, backend) }
        }
        shellCard.addView(shellGroup)
        shellCard.addView(rowOf(
            btn("Request Shizuku") {
                worker.execute {
                    val ok = control.shell.requestShizukuPermission()
                    runOnUiThread { toast(if (ok) "Requested/Granted" else "Shizuku unavailable") }
                }
            },
            btn("Connect Shell") {
                worker.execute {
                    val res = control.shell.connect()
                    runOnUiThread { toast(if (res["ok"] == true) "Shell connected" else (res["errorCode"]?.toString() ?: "Connect failed")) }
                }
            },
        ))

        // 5. Safety & Policy Card
        val safeCard = addCard(root, "5. Safety & Policy")
        safeCard.addView(label("Confirmation Mode"))
        confirmModeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(ConfirmMode.ASK to "Ask", ConfirmMode.TASK to "Per-Turn", ConfirmMode.ALWAYS to "Always Allow").forEachIndexed { idx, (m, labelText) ->
            confirmModeGroup.addView(RadioButton(this).apply { id = 5000 + idx; tag = m.wire; text = labelText })
        }
        confirmModeGroup.setOnCheckedChangeListener { group, checkedId ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            val wire = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            worker.execute { control.setPolicies(mapOf("confirmMode" to wire)) }
        }
        safeCard.addView(confirmModeGroup)

        unlockSystemSwitch = MaterialSwitch(this).apply {
            text = "Unlock: System Settings / Installers"
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("systemPages" to checked))) }
            }
        }
        unlockSecretSwitch = MaterialSwitch(this).apply {
            text = "Unlock: Password / OTP Fields"
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("secretFields" to checked))) }
            }
        }
        unlockOwnSwitch = MaterialSwitch(this).apply {
            text = "Unlock: Own App Control"
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("unlocks" to mapOf("ownApp" to checked))) }
            }
        }
        ocrSwitch = MaterialSwitch(this).apply {
            text = "Local Chinese OCR (ML Kit)"
            setOnCheckedChangeListener { _, checked ->
                if (!suppressUiEvents) worker.execute { control.setPolicies(mapOf("localOcrEnabled" to checked)) }
            }
        }
        safeCard.addView(unlockSystemSwitch)
        safeCard.addView(unlockSecretSwitch)
        safeCard.addView(unlockOwnSwitch)
        safeCard.addView(ocrSwitch)

        safeCard.addView(rowOf(
            btn("Stop All Tasks") {
                worker.execute {
                    control.stopAllTasks("用户在界面停止")
                    runOnUiThread { toast("All tasks stopped") }
                }
            },
            btn("Action Log") { showActionLog() },
        ))

        setContentView(scroll)
    }

    private fun loadConfigIntoInputs() {
        val cfg = McpConfig.load(this)
        bindLocalRadio.isChecked = cfg.bindAddress == "127.0.0.1"
        bindAllRadio.isChecked = cfg.bindAddress == "0.0.0.0"
        portEdit.setText(cfg.port.toString())
        authSwitch.isChecked = cfg.authEnabled
        autoStartSwitch.isChecked = cfg.autoStart
        tokenText.text = "Bearer Token: ${cfg.token}"
    }

    private fun saveMcpInputs(restartIfRunning: Boolean) {
        val prev = McpConfig.load(this)
        val bind = if (bindAllRadio.isChecked) "0.0.0.0" else "127.0.0.1"
        val port = portEdit.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: prev.port
        val updated = McpConfig.save(
            this,
            prev.copy(
                bindAddress = bind,
                port = port,
                authEnabled = authSwitch.isChecked,
                autoStart = autoStartSwitch.isChecked,
            ),
        )
        portEdit.setText(updated.port.toString())
        if (restartIfRunning && McpForegroundService.isRunning) {
            McpForegroundService.start(this)
        }
        renderMcpStatus()
    }

    private fun currentDisplayEndpoint(): String {
        val cfg = McpConfig.load(this)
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
        mcpStartStopBtn.text = if (running) "Stop MCP Server" else "Start MCP Server"
        mcpStatusText.text = when {
            running -> "Status: RUNNING"
            err != null -> "Status: ERROR ($err)"
            else -> "Status: STOPPED"
        }
        val cfg = McpConfig.load(this)
        val ep = currentDisplayEndpoint()
        mcpEndpointText.text = "Endpoint: $ep (bind=${cfg.bindAddress}:${cfg.port})"
        tokenText.text = "Bearer Token: ${cfg.token}"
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
            a11yStatusText.text = "Accessibility: enabled=$a11yEnabled · connected=$a11yConn"

            val keeper = s["a11yKeeper"] as? Map<*, *>
            val keeperGranted = keeper?.get("granted") == true
            val keeperPath = keeper?.get("path")
            keeperStatusText.text = "Auto-Restore A11y: granted=$keeperGranted · path=$keeperPath"

            val notifOk = s["notifications"] == true
            val calOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            val pm = getSystemService(PowerManager::class.java)
            val battOk = pm.isIgnoringBatteryOptimizations(packageName)
            permStatusText.text = "Permissions: notifications=$notifOk · calendar=$calOk · batteryExempt=$battOk"

            val bg = s["background"] as? Map<*, *>
            val bgMode = (bg?.get("mode") as? String) ?: "off"
            val bgReady = bg?.get("ready") == true
            val bgReason = bg?.get("reason") as? String
            val bgKeep = bg?.get("keep") as? Map<*, *>
            val bgPreview = (bg?.get("preview") as? Map<*, *>)?.get("enabled") == true
            val bgPar = (bg?.get("parallelism") as? Map<*, *>)?.get("configuredLimit") as? Int ?: 1

            bgStatusText.text = "Mode: $bgMode · ready=$bgReady" + (bgReason?.let { "\nReason: $it" } ?: "")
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
            val shUid = shell["uid"]
            val shReason = shell["reasonCode"]
            shellEnableSwitch.isChecked = shEn
            shellShizukuRadio.isChecked = shBackend != "adb"
            shellAdbRadio.isChecked = shBackend == "adb"
            shellStatusText.text = "Shell: enabled=$shEn · backend=$shBackend · ready=$shReady · uid=$shUid" +
                (shReason?.let { " · reason=$it" } ?: "")
        } finally {
            suppressUiEvents = false
        }
        renderPolicyControls()
    }

    private fun showActionLog() {
        val items = control.log.toMaps(50)
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val text = if (items.isEmpty()) "No actions recorded yet." else items.joinToString("\n\n") { e ->
            val t = fmt.format(Date((e["time"] as? Long) ?: 0L))
            "[$t] ${e["tool"]} (${e["decision"]}) ${e["app"] ?: ""}\n${e["summary"]}"
        }
        AlertDialog.Builder(this).setTitle("Recent Actions (${items.size})").setMessage(text).setPositiveButton("OK", null).show()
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
        toast("Copied $labelText")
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
            textSize = 12f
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
