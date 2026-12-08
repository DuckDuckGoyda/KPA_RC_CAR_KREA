package com.rccar.controller.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.rccar.controller.core.ButtonSpec
import com.rccar.controller.core.CommandException
import com.rccar.controller.core.FlatStep
import com.rccar.controller.core.GamepadState
import com.rccar.controller.core.KeyMap
import com.rccar.controller.core.Keys
import com.rccar.controller.core.Profile
import com.rccar.controller.core.ProfileException
import com.rccar.controller.core.ProfileWriter
import com.rccar.controller.core.loadProfile
import com.rccar.controller.core.mapGamepad
import com.rccar.controller.core.parseProfileText
import com.rccar.controller.platform.BluetoothTransport
import com.rccar.controller.platform.HandlerScheduler
import com.rccar.controller.platform.Storage
import com.rccar.controller.runtime.DriveController
import com.rccar.controller.runtime.EchoTester
import com.rccar.controller.runtime.KIND_BLUETOOTH
import com.rccar.controller.runtime.KIND_LOOP
import com.rccar.controller.runtime.LinkManager
import com.rccar.controller.runtime.LinkState
import com.rccar.controller.runtime.LogEntry
import com.rccar.controller.runtime.LoopbackTransport
import com.rccar.controller.runtime.MacroRunner
import com.rccar.controller.runtime.NotConnectedException
import com.rccar.controller.runtime.PortInfo
import com.rccar.controller.runtime.RoutingTransport
import com.rccar.controller.runtime.SessionCsv
import com.rccar.controller.runtime.SessionLogger
import com.rccar.controller.runtime.Transport
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val APP_VERSION = "0.1.0" // rc_controller/__init__.py

private const val STOP_BEFORE_CLOSE_MS = 150L
private const val ECHO_AFTER_STOP_MS = 400L
private const val MAX_IMPORT_BYTES = 1_000_000

private const val REQ_PERMISSION_LIST = 1
private const val REQ_PERMISSION_CONNECT = 2
private const val REQ_ENABLE_BT = 3
private const val REQ_EXPORT = 4
private const val REQ_IMPORT_PROFILE = 5
private const val REQ_IMPORT_MACRO = 6

private const val TAB_DRIVE = 0
private const val TAB_MACROS = 5
private val TAB_NAMES = listOf("Пульт", "Кнопки", "Телеметрия", "Журнал", "Терминал", "Макросы", "Эхо-тест")

private val GAMEPAD_BUTTON_NAMES = mapOf(
    KeyEvent.KEYCODE_BUTTON_A to "A",
    KeyEvent.KEYCODE_BUTTON_B to "B",
    KeyEvent.KEYCODE_BUTTON_X to "X",
    KeyEvent.KEYCODE_BUTTON_Y to "Y",
    KeyEvent.KEYCODE_BUTTON_L1 to "LB",
    KeyEvent.KEYCODE_BUTTON_R1 to "RB",
    KeyEvent.KEYCODE_BUTTON_SELECT to "BACK",
    KeyEvent.KEYCODE_BUTTON_START to "START",
)

/**
 * The phone version of rc_controller/gui/main_window.py: wires transport, link, drive loop,
 * macros, gamepad and panels together. Everything runs on the main thread; only Bluetooth I/O
 * has threads of its own (see BluetoothTransport).
 */
class MainActivity : Activity() {
    private lateinit var storage: Storage
    private val scheduler = HandlerScheduler()
    private val ui = Handler(Looper.getMainLooper())

    private var profileFile: File? = null // null: the bundled copy (storage not writable)
    private lateinit var profile: Profile
    private lateinit var driveKeys: KeyMap
    private lateinit var buttonKeys: KeyMap

    private lateinit var transport: RoutingTransport
    private lateinit var link: LinkManager
    private lateinit var drive: DriveController
    private lateinit var runner: MacroRunner
    private lateinit var echo: EchoTester
    private lateinit var sessionLog: SessionLogger

    private lateinit var connectionBar: ConnectionBar
    private lateinit var drivePanel: DrivePanel
    private lateinit var buttonPanel: ButtonPanel
    private lateinit var telemetryPanel: TelemetryPanel
    private lateinit var logPanel: LogPanel
    private lateinit var terminal: TerminalPanel
    private lateinit var macroPanel: MacroPanel
    private lateinit var echoPanel: EchoPanel
    private lateinit var profileLabel: TextView
    private val tabViews = mutableListOf<TextView>()
    private val tabContents = mutableListOf<View>()
    private var currentTab = TAB_DRIVE

    private var inputManager: InputManager? = null
    private var gamepadConnected = false
    private var pendingConnect: PortInfo? = null
    private var pendingExport: ByteArray? = null
    private var devicesInitialised = false
    private var closing = false
    private var listRequestedByUser = false
    /** Counts connect attempts, so a delayed close cannot hit a connection made after it was scheduled. */
    private var connection = 0

    private val inputListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = updateGamepadStatus()
        override fun onInputDeviceRemoved(deviceId: Int) = updateGamepadStatus()
        override fun onInputDeviceChanged(deviceId: Int) = updateGamepadStatus()
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        storage = Storage(this)
        storage.seed()

        val (file, initial) = initialProfile()
        profileFile = file
        profile = initial
        keyMaps(initial).let { (d, b) -> driveKeys = d; buttonKeys = b }

        // ---- runtime
        val bluetooth = BluetoothTransport(this, scheduler)
        transport = RoutingTransport(mapOf(KIND_BLUETOOTH to bluetooth, KIND_LOOP to LoopbackTransport(scheduler)))
        link = LinkManager(transport, profile, scheduler)
        drive = DriveController(link, profile, scheduler)
        runner = MacroRunner(link, drive, scheduler)
        echo = EchoTester(transport, link, scheduler)
        sessionLog = SessionLogger(storage.logsDir)

        // ---- widgets
        connectionBar = ConnectionBar(this)
        drivePanel = DrivePanel(this)
        buttonPanel = ButtonPanel(this, profile)
        telemetryPanel = TelemetryPanel(this)
        logPanel = LogPanel(this)
        terminal = TerminalPanel(this, link)
        macroPanel = MacroPanel(this, storage.macrosDir, profile)
        echoPanel = EchoPanel(this, echo)
        setContentView(buildLayout().also { it.requestFocus() })

        wire()
        restoreSettings()
        applyProfileToWidgets()
        drivePanel.setLandscape(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)

        inputManager = getSystemService(InputManager::class.java)
        inputManager?.registerInputDeviceListener(inputListener, ui)
        updateGamepadStatus()
        registerBack()

        link.logEvent("RC Controller $APP_VERSION (Android), профиль «${profile.name}»")
        refreshPorts(askPermission = true)
    }

    private fun buildLayout(): View {
        val root = vertical()
        // The root holds the focus, so keys from a hardware keyboard reach the controls rather
        // than clicking whichever button happened to be focused.
        root.isFocusableInTouchMode = true
        root.defaultFocusHighlightEnabled = false
        root.add(connectionBar)

        val tabs = horizontal()
        TAB_NAMES.forEachIndexed { index, name ->
            val tab = label(name, 15f).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { selectTab(index) }
            }
            tabViews.add(tab)
            tabs.add(tab, margin = dp(2))
        }
        profileLabel = hint("").apply { setPadding(dp(12), 0, dp(8), 0) }
        tabs.add(profileLabel)
        root.add(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        })

        val content = FrameLayout(this)
        tabContents += listOf(drivePanel, buttonPanel, telemetryPanel, logPanel, terminal, macroPanel, echoPanel) // each scrolls itself
        for (view in tabContents) content.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        root.add(content, MATCH, 0, 1f)

        // Android 15+ draws apps edge-to-edge: keep clear of the status/navigation bars and the keyboard.
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        return root
    }

    private fun wire() {
        val bar = connectionBar
        bar.onConnect = { connect(it) }
        bar.onDisconnect = { disconnect() }
        bar.onRefresh = {
            listRequestedByUser = true
            refreshPorts(askPermission = true)
        }
        bar.onKeepalive = { link.setKeepaliveEnabled(it) }
        bar.onMenu = { showMenu(it) }
        bar.onStop = { emergencyStop() }

        transport.openFailed.connect { onOpenFailed(it) }
        transport.dataReceived.connect { terminal.onRx(it) }
        link.stateChanged.connect { onLinkState(it) }
        link.statsChanged.connect { bar.setStats(it) }
        link.logEntry.connect { onLogEntry(it) }
        link.replyReceived.connect { telemetryPanel.onReply(it) }

        drive.outputChanged.connect { drivePanel.setOutput(it) }
        drive.emergency.connect {
            if (echo.running) echo.stop("аварийная остановка")
            drivePanel.releaseStick() // a finger still on the pad must lift and touch again
            toast("Аварийная остановка")
        }
        drivePanel.onStop = { emergencyStop() }
        drivePanel.onTouch = { throttle, steer -> drive.setTouch(throttle, steer) }
        drivePanel.onSpeedLimit = { fraction ->
            drive.setSpeedLimit(fraction)
            prefs().putInt("speed_limit", drivePanel.speedLimitPercent).apply()
        }
        drivePanel.onSensitivity = { throttle, steer ->
            drive.setSensitivity(throttle, steer)
            prefs().putInt("sens_throttle", drivePanel.throttlePercent).putInt("sens_steer", drivePanel.steerPercent).apply()
        }

        macroPanel.onRun = { steps, name -> runMacro(steps, name) }
        macroPanel.onStopRequested = { runner.abort("остановлен") }
        macroPanel.onImportRequested = { openDocument(REQ_IMPORT_MACRO) }
        macroPanel.onExportRequested = { name, text -> createDocument(name, "text/plain", text.toByteArray(Charsets.UTF_8)) }
        runner.started.connect { name ->
            macroPanel.onStarted(name)
            link.logEvent("макрос «$name» запущен", "macro")
        }
        runner.stepStarted.connect { (index, step) -> macroPanel.onStep(index, step) }
        runner.progress.connect { (elapsed, total) -> macroPanel.onProgress(elapsed, total) }
        runner.finished.connect { (ok, message) ->
            macroPanel.onFinished(ok, message)
            link.logEvent("макрос $message", "macro", if (ok) "ok" else "warn")
        }
        echoPanel.onFinished = { text, ok -> link.logEvent(text, "echo", if (ok) "ok" else "warn") }
        echoPanel.beforeStart = {
            if (runner.running || !drive.output.values.isZero) {
                // The test pauses the link, which would drop a queued stop: send it now and let
                // the car's reply arrive before the first echo block.
                runner.abort("эхо-тест")
                if (transport.isOpen) {
                    drive.emergencyStop()
                    link.sendStopNow()
                }
                ECHO_AFTER_STOP_MS
            } else {
                0L
            }
        }

        buttonPanel.onTrigger = { pressButton(it) }
        buttonPanel.onChange = { saveButtons(it) }
        logPanel.onSave = { entries -> saveLog(entries) }

        // Typing into a field must not leave a driving key "held" (its release goes to the field).
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, new ->
            if (new is EditText) drive.releaseAll()
        }
    }

    private fun prefs() = storage.settings.edit()

    private fun restoreSettings() {
        val s = storage.settings
        drivePanel.setSpeedLimit(s.getInt("speed_limit", 100))
        drivePanel.setSensitivity(s.getInt("sens_throttle", 100), s.getInt("sens_steer", 100))
        selectTab(s.getInt("tab", TAB_DRIVE).coerceIn(0, TAB_NAMES.size - 1))
    }

    private fun selectTab(index: Int) {
        currentTab = index
        tabViews.forEachIndexed { i, tab ->
            val selected = i == index
            tab.setTextColor(if (selected) 0xFFFFFFFF.toInt() else Palette.TEXT)
            tab.background = if (selected) rounded(Palette.BLUE, dp(16).toFloat()) else null
        }
        tabContents.forEachIndexed { i, view -> view.visibility = if (i == index) View.VISIBLE else View.GONE }
        if (index != TAB_DRIVE) drivePanel.releaseStick()
        prefs().putInt("tab", index).apply()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        drivePanel.setLandscape(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        updateGamepadStatus() // keyboard / gamepad plugged in also arrive as configuration changes
    }

    // ------------------------------------------------------------------ profile

    private fun initialProfile(): Pair<File?, Profile> {
        val name = storage.settings.getString("profile", "default.toml") ?: "default.toml"
        val candidates = listOf(File(storage.profilesDir, name), File(storage.profilesDir, "default.toml")).distinct()
        for (file in candidates) {
            if (file.isFile) readProfile(file)?.let { return file to it }
        }
        // Fall back to the bundled copy, which is covered by the tests.
        return null to bundledProfile()
    }

    private fun bundledProfile(): Profile = parseProfileText(storage.assetText(Storage.BUNDLED_PROFILE), Storage.BUNDLED_PROFILE_SOURCE)

    private fun keyMaps(profile: Profile): Pair<KeyMap, KeyMap> {
        val drive = profile.keys.asMap()
        return KeyMap(drive) to Keys.buttonKeyMap(profile.buttons.map { it.key }, drive)
    }

    /** The error text for a profile, or null if it loads (used by the editor and the import). */
    private fun profileProblem(text: String, source: String): String? = try {
        keyMaps(parseProfileText(text.removePrefix("﻿"), source))
        null
    } catch (e: IllegalArgumentException) {
        e.message ?: e.toString()
    }

    private fun readProfile(file: File): Profile? {
        val profile = try {
            loadProfile(file).also { keyMaps(it) }
        } catch (e: IllegalArgumentException) {
            AlertDialog.Builder(this)
                .setTitle("Ошибка в профиле")
                .setMessage("Файл ${file.name}:\n\n${e.message}\n\nИсправьте файл и загрузите профиль снова (⋮ → Профиль).")
                .setPositiveButton("OK", null)
                .setNeutralButton("Исправить…") { _, _ -> editProfile(file) }
                .show()
            return null
        }
        return profile
    }

    private fun reloadProfile() {
        val file = profileFile
        if (file == null) {
            info("Профиль", "Сейчас используется встроенный профиль: файлов профилей нет или они недоступны.")
            return
        }
        switchProfile(file)
    }

    private fun switchProfile(file: File) {
        val newProfile = readProfile(file) ?: return
        val moving = runner.running || !drive.output.values.isZero
        runner.abort("профиль перезагружен")
        // Stop with the commands the car understands now: the new profile may speak differently.
        if (moving && transport.isOpen) link.sendStopNow()
        profileFile = file
        profile = newProfile
        keyMaps(newProfile).let { (d, b) -> driveKeys = d; buttonKeys = b }
        link.setProfile(newProfile)
        link.setKeepaliveEnabled(connectionBar.keepaliveCheck.isChecked)
        drive.setProfile(newProfile)
        terminal.setProfile(newProfile)
        macroPanel.setProfile(newProfile)
        buttonPanel.setProfile(newProfile)
        prefs().putString("profile", file.name).apply()
        applyProfileToWidgets()
        link.logEvent("профиль загружен: «${newProfile.name}» (${file.name})", level = "ok")
        if (moving && transport.isOpen) drive.emergencyStop() // with the new profile's stop commands
        toast("Профиль «${newProfile.name}» загружен")
    }

    private fun applyProfileToWidgets() {
        profileLabel.text = "профиль: ${profile.name}"
        drivePanel.setProfile(profile)
        connectionBar.setKeepalive(link.keepaliveEnabled, profile.link.keepaliveCommand.isNotEmpty())
        updateGamepadStatus()
    }

    private fun editProfile(target: File? = profileFile) {
        val file = target ?: File(storage.profilesDir, "default.toml").also { f ->
            if (!f.exists()) {
                try {
                    storage.profilesDir.mkdirs()
                    f.writeText(storage.assetText(Storage.BUNDLED_PROFILE), Charsets.UTF_8)
                } catch (e: IOException) {
                    info("Профиль", "Не удалось создать файл профиля:\n${e.message}")
                    return
                }
            }
        }
        showProfileEditor(this, file, check = { profileProblem(it, file.path) }, onSaved = { switchProfile(file) })
    }

    private fun restoreStandardProfile() {
        confirm("Стандартный профиль", "Записать в default.toml профиль, который поставляется с программой? Изменения в default.toml (в том числе кнопки) пропадут.", "Записать") {
            val file = File(storage.profilesDir, "default.toml")
            try {
                storage.profilesDir.mkdirs()
                ProfileWriter.writeAtomically(file, storage.assetText(Storage.BUNDLED_PROFILE).toByteArray(Charsets.UTF_8))
            } catch (e: Exception) {
                info("Профиль", "Не удалось записать файл:\n${e.message}")
                return@confirm
            }
            switchProfile(file)
        }
    }

    // ------------------------------------------------------------------ menu

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val menu = popup.menu
        val profiles = menu.addSubMenu("Профиль: ${profile.name}")
        val files = storage.profileFiles()
        for (file in files) {
            profiles.add(file.nameWithoutExtension).apply {
                isCheckable = true
                isChecked = file.absoluteFile == profileFile?.absoluteFile
                setOnMenuItemClickListener { switchProfile(file); true }
            }
        }
        if (files.isEmpty()) profiles.add("(нет файлов профилей)").isEnabled = false
        profiles.add("Перезагрузить").setOnMenuItemClickListener { reloadProfile(); true }
        profiles.add("Редактировать…").setOnMenuItemClickListener { editProfile(); true }
        profiles.add("Импорт…").setOnMenuItemClickListener { openDocument(REQ_IMPORT_PROFILE); true }
        profiles.add("Экспорт…").setOnMenuItemClickListener { exportProfile(); true }
        profiles.add("Восстановить стандартный…").setOnMenuItemClickListener { restoreStandardProfile(); true }
        menu.add("Настройки Bluetooth (сопряжение)").setOnMenuItemClickListener { openBluetoothSettings(); true }
        menu.add("Журналы сеансов…").setOnMenuItemClickListener { showSessionLogs(); true }
        menu.add("Справка").setOnMenuItemClickListener { showHelp(this, storage, profile); true }
        menu.add("О программе").setOnMenuItemClickListener { about(); true }
        menu.add("Выход").setOnMenuItemClickListener { requestExit(); true }
        popup.show()
    }

    private fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            toast("Не удалось открыть настройки Bluetooth")
        }
    }

    private fun about() {
        info(
            "О программе",
            "RC Controller $APP_VERSION (Android)\n\n" +
                "Пульт управления радиоуправляемой машинкой по Bluetooth (HC-05). " +
                "Тот же протокол, профили и макросы, что у программы для ПК.\n" +
                "Курс «Конструирование РЭА».\n\n" +
                "Папка с файлами: ${storage.home}\n" +
                "Профиль: ${profileFile?.name ?: Storage.BUNDLED_PROFILE_SOURCE}\n" +
                "Журнал сеанса: ${sessionLog.file?.name ?: "—"}",
        )
    }

    private fun showSessionLogs() {
        val files = storage.logFiles()
        if (files.isEmpty()) {
            info("Журналы сеансов", "Журналов пока нет. Они появляются в ${storage.logsDir} после первого подключения.")
            return
        }
        val names = files.map { "${it.name}  (${(it.length() + 1023) / 1024} КБ)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Журналы сеансов — сохранить копию")
            .setItems(names) { _, which ->
                val file = files[which]
                try {
                    createDocument(file.name, "text/csv", file.readBytes())
                } catch (e: IOException) {
                    info("Журналы сеансов", "Не удалось прочитать файл:\n${e.message}")
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    // ------------------------------------------------------------------ devices and connection

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothAdapter(): BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter

    private fun refreshPorts(askPermission: Boolean) {
        if (link.state != LinkState.CLOSED && devicesInitialised) return
        val ports = mutableListOf<PortInfo>()
        val adapter = bluetoothAdapter()
        val hint = when {
            adapter == null -> "На телефоне нет Bluetooth — доступна только петля."
            !hasBluetoothPermission() -> {
                if (askPermission) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_PERMISSION_LIST)
                "Нет разрешения на Bluetooth — нажмите ⟳."
            }
            !adapter.isEnabled -> "Bluetooth выключен."
            else -> {
                ports += BluetoothTransport.pairedDevices(this)
                if (ports.isEmpty()) "Нет сопряжённых устройств: сопрягите HC-05 в настройках Bluetooth (⋮)." else ""
            }
        }
        ports += PortInfo.LOOP
        val select = if (devicesInitialised) null else storage.settings.getString("device", null)
        devicesInitialised = true
        connectionBar.setPorts(ports, select, hint)
    }

    private fun connect(port: PortInfo) {
        if (port.kind == KIND_BLUETOOTH) {
            if (!hasBluetoothPermission()) {
                pendingConnect = port
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_PERMISSION_CONNECT)
                return
            }
            val adapter = bluetoothAdapter()
            if (adapter == null) {
                info("Подключение", "На этом устройстве нет Bluetooth.")
                return
            }
            if (!adapter.isEnabled) {
                pendingConnect = port
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
                } catch (e: Exception) {
                    info("Подключение", "Bluetooth выключен. Включите его и подключитесь снова.")
                }
                return
            }
        }
        pendingConnect = null
        prefs().putString("device", port.device).apply()
        connection += 1
        transport.open(port)
    }

    private fun disconnect() {
        if (transport.isConnecting) {
            transport.cancelOpen()
            return
        }
        val moving = runner.running || !drive.output.values.isZero
        runner.abort("порт закрыт")
        echo.stop("порт закрыт")
        if (transport.isOpen) {
            // Tell the car to stop, bypassing any reply still awaited, and give the bytes a
            // moment to leave before closing.
            if (moving) drive.emergencyStop()
            link.sendStopNow()
            val session = connection
            scheduler.schedule(STOP_BEFORE_CLOSE_MS) { if (session == connection) transport.close() } // not a newer one
        } else {
            transport.close()
        }
    }

    private fun onLinkState(state: LinkState) {
        connectionBar.setState(state, transport.port)
        if (state == LinkState.OPEN) telemetryPanel.clear() // a new session: old values would only mislead
        if (state == LinkState.CLOSED) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            refreshPorts(askPermission = false)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun onOpenFailed(message: String) {
        if (message == Transport.CANCELLED || closing) return
        info(
            "Подключение",
            "Не удалось подключиться:\n$message\n\n" +
                "Машинка должна быть включена, а HC-05 — сопряжён с телефоном (⋮ → Настройки Bluetooth). " +
                "Если к модулю уже подключён компьютер или другой телефон, сначала отключите его.",
        )
    }

    private fun onLogEntry(entry: LogEntry) {
        logPanel.append(entry)
        sessionLog.write(entry)
    }

    // ------------------------------------------------------------------ driving

    private fun emergencyStop() {
        link.sendStopNow() // at once, even while a reply to an earlier command is still awaited
        drive.emergencyStop() // the queued stop is retried until the car confirms; also ends an echo test
    }

    private fun runMacro(steps: List<FlatStep>, name: String) {
        if (echo.running) {
            info("Макрос", "Сначала дождитесь окончания эхо-теста.")
            return
        }
        try {
            runner.run(steps, name)
        } catch (e: NotConnectedException) {
            info("Макрос", e.message.orEmpty().replaceFirstChar { it.uppercase() } + ".")
        } catch (e: IllegalStateException) {
            info("Макрос", e.message.orEmpty())
        }
    }

    private fun pressButton(index: Int) {
        val spec = profile.buttons.getOrNull(index) ?: return
        buttonPanel.flash(index)
        for (line in spec.command) {
            try {
                link.sendCommand(line, "button")
            } catch (e: CommandException) {
                toast("«${spec.title}»: ${e.message}")
                return
            } catch (e: NotConnectedException) {
                toast("«${spec.title}»: ${e.message}")
                return
            }
        }
    }

    private fun saveButtons(buttons: List<ButtonSpec>) {
        val file = profileFile
        if (file == null) {
            info("Кнопки", "Встроенный профиль нельзя изменить. Восстановите стандартный профиль (⋮ → Профиль) и добавьте кнопки снова.")
            buttonPanel.setProfile(profile)
            return
        }
        try {
            ProfileWriter.saveButtons(file, buttons)
        } catch (e: ProfileException) {
            info("Кнопки", "Файл ${file.name}:\n\n${e.message}")
            buttonPanel.setProfile(profile)
            return
        } catch (e: IOException) {
            info("Кнопки", "Файл ${file.name}:\n\n${e.message}")
            buttonPanel.setProfile(profile)
            return
        }
        switchProfile(file)
        toast("Кнопки сохранены в ${file.name}")
    }

    // ------------------------------------------------------------------ gamepad

    private fun findGamepad(): InputDevice? = InputDevice.getDeviceIds().asSequence()
        .mapNotNull { InputDevice.getDevice(it) }
        .firstOrNull { d ->
            !d.isVirtual && (d.supportsSource(InputDevice.SOURCE_GAMEPAD) || d.supportsSource(InputDevice.SOURCE_JOYSTICK))
        }

    private fun updateGamepadStatus() {
        if (!::drivePanel.isInitialized) return
        val pad = findGamepad()
        val connected = pad != null
        if (connected != gamepadConnected) {
            gamepadConnected = connected
            link.logEvent(if (pad != null) "геймпад подключён (${pad.name})" else "геймпад отключён")
        }
        if (!connected || !profile.gamepad.enabled) drive.setGamepad(0.0, 0.0)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.actionMasked == MotionEvent.ACTION_MOVE) {
            if (profile.gamepad.enabled) {
                val (throttle, steer) = mapGamepad(gamepadState(event), profile.gamepad)
                drive.setGamepad(throttle, steer)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    /** Android axes -> the XInput-style state the PC code maps (+y = up). */
    private fun gamepadState(event: MotionEvent): GamepadState {
        fun axis(a: Int) = event.getAxisValue(a).toDouble()
        // Most pads put the right stick on Z/RZ; some on RX/RY (where others have their triggers).
        val rightOnZ = event.device?.getMotionRange(MotionEvent.AXIS_Z, event.source) != null
        return GamepadState(
            lt = maxOf(axis(MotionEvent.AXIS_LTRIGGER), axis(MotionEvent.AXIS_BRAKE)).coerceIn(0.0, 1.0),
            rt = maxOf(axis(MotionEvent.AXIS_RTRIGGER), axis(MotionEvent.AXIS_GAS)).coerceIn(0.0, 1.0),
            lx = axis(MotionEvent.AXIS_X),
            ly = -axis(MotionEvent.AXIS_Y),
            rx = if (rightOnZ) axis(MotionEvent.AXIS_Z) else axis(MotionEvent.AXIS_RX),
            ry = -(if (rightOnZ) axis(MotionEvent.AXIS_RZ) else axis(MotionEvent.AXIS_RY)),
        )
    }

    // ------------------------------------------------------------------ keyboard

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP
        val first = down && event.repeatCount == 0

        GAMEPAD_BUTTON_NAMES[code]?.let { name ->
            if (event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
                if (first && profile.gamepad.enabled && name == profile.gamepad.stopButton) emergencyStop()
                return true // B would otherwise also mean "back" and close the program
            }
        }
        if (!down && !up) return super.dispatchKeyEvent(event)
        val focus = currentFocus
        val typing = focus is EditText

        if (code == KeyEvent.KEYCODE_ESCAPE) {
            if (first) {
                emergencyStop()
                if (typing) {
                    hideKeyboard(focus)
                    focus.clearFocus()
                }
            }
            return true
        }
        if (first) {
            when {
                code == KeyEvent.KEYCODE_F1 -> { showHelp(this, storage, profile); return true }
                code == KeyEvent.KEYCODE_F5 && currentTab == TAB_MACROS -> { macroPanel.runCurrent(); return true }
                event.isCtrlPressed && code == KeyEvent.KEYCODE_R -> { reloadProfile(); return true }
                event.isCtrlPressed && code == KeyEvent.KEYCODE_S && currentTab == TAB_MACROS -> { macroPanel.save(); return true }
                event.isCtrlPressed && code == KeyEvent.KEYCODE_Q -> { requestExit(); return true }
            }
        }

        if (isSoftKeyboard(event)) return super.dispatchKeyEvent(event)
        val combo = keyComboFor(event) ?: return super.dispatchKeyEvent(event)
        if (!typing && down) {
            buttonKeys.actionFor(combo)?.let { button ->
                if (first) pressButton(button.toInt() - 1)
                return true
            }
        }
        val action = driveKeys.actionFor(combo) ?: return super.dispatchKeyEvent(event)
        if (up) {
            drive.release(action)
            return if (typing) super.dispatchKeyEvent(event) else true
        }
        if (typing) return super.dispatchKeyEvent(event)
        if (first) drive.press(action)
        return true
    }

    private fun hideKeyboard(view: View) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    // ------------------------------------------------------------------ files (system file picker)

    private fun createDocument(name: String, mime: String, bytes: ByteArray) {
        pendingExport = bytes
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime)
            .putExtra(Intent.EXTRA_TITLE, name)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORT)
        } catch (e: ActivityNotFoundException) {
            pendingExport = null
            info("Сохранение", "На телефоне нет приложения для выбора файлов.")
        }
    }

    private fun openDocument(request: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, request)
        } catch (e: ActivityNotFoundException) {
            info("Импорт", "На телефоне нет приложения для выбора файлов.")
        }
    }

    private fun exportProfile() {
        val file = profileFile
        try {
            val bytes = file?.readBytes() ?: storage.assetText(Storage.BUNDLED_PROFILE).toByteArray(Charsets.UTF_8)
            createDocument(file?.name ?: "default.toml", "application/toml", bytes)
        } catch (e: IOException) {
            info("Экспорт профиля", "Не удалось прочитать файл:\n${e.message}")
        }
    }

    private fun saveLog(entries: List<LogEntry>) {
        val out = ByteArrayOutputStream()
        OutputStreamWriter(out, Charsets.UTF_8).use { SessionCsv.write(it, entries) }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        createDocument("журнал_$stamp.csv", "text/csv", out.toByteArray())
    }

    private fun readDocument(uri: Uri): Pair<String, String>? {
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "файл"
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > MAX_IMPORT_BYTES) throw IOException("файл слишком большой")
                }
                buffer.toByteArray()
            }
        } catch (e: Exception) {
            info("Импорт", "Не удалось прочитать $name:\n${e.message}")
            return null
        } ?: return null
        return name to bytes.toString(Charsets.UTF_8).removePrefix("﻿")
    }

    private fun importProfile(uri: Uri) {
        val (name, text) = readDocument(uri) ?: return
        val base = name.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "profile" }
        val target = File(storage.profilesDir, "$base.toml")
        val problem = profileProblem(text, target.path)
        if (problem != null) {
            info("Импорт профиля", "Файл $name:\n\n$problem")
            return
        }
        val write = {
            try {
                storage.profilesDir.mkdirs()
                ProfileWriter.writeAtomically(target, text.toByteArray(Charsets.UTF_8))
                switchProfile(target)
            } catch (e: Exception) {
                info("Импорт профиля", "Не удалось записать файл:\n${e.message}")
            }
        }
        if (target.exists()) confirm("Импорт профиля", "Профиль ${target.name} уже есть. Заменить его?", "Заменить") { write() } else write()
    }

    @Deprecated("Activity result API of the framework Activity; no AndroidX here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        when (requestCode) {
            REQ_ENABLE_BT -> {
                val port = pendingConnect
                pendingConnect = null
                refreshPorts(askPermission = false)
                if (resultCode == RESULT_OK && port != null) connect(port)
            }
            REQ_EXPORT -> {
                val bytes = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || uri == null || bytes == null) return
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IOException("файл недоступен")
                    toast("Сохранено")
                } catch (e: Exception) {
                    info("Сохранение", "Не удалось сохранить файл:\n${e.message}")
                }
            }
            REQ_IMPORT_PROFILE -> if (resultCode == RESULT_OK && uri != null) importProfile(uri)
            REQ_IMPORT_MACRO -> if (resultCode == RESULT_OK && uri != null) {
                val (name, text) = readDocument(uri) ?: return
                macroPanel.importMacro(name.substringBeforeLast('.').ifBlank { "макрос" }, text)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        refreshPorts(askPermission = false)
        val byUser = requestCode == REQ_PERMISSION_CONNECT || listRequestedByUser
        listRequestedByUser = false
        val port = if (requestCode == REQ_PERMISSION_CONNECT) pendingConnect else null
        if (requestCode == REQ_PERMISSION_CONNECT) pendingConnect = null
        if (granted && port != null) {
            connect(port)
        } else if (!granted && byUser) {
            // Once refused for good, Android answers at once without asking: say where to grant it.
            info(
                "Bluetooth",
                "Без разрешения «Устройства поблизости» программа не видит сопряжённые устройства и не может " +
                    "подключиться. Его можно выдать в настройках приложения (Разрешения).",
            )
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        refreshPorts(askPermission = false) // a device may have been paired meanwhile
        updateGamepadStatus()
    }

    override fun onPause() {
        super.onPause()
        // Key and stick releases go elsewhere once we are not in front.
        drive.releaseAll()
        drivePanel.releaseStick()
        drive.setGamepad(0.0, 0.0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            // Key releases and finger lifts now go to another window: let go of everything.
            drive.releaseAll()
            drivePanel.releaseStick()
            drive.setGamepad(0.0, 0.0)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations || closing) return
        // In the background nobody watches the car: no macro, no echo test, no movement.
        if (runner.running) runner.abort("программа свёрнута")
        if (echo.running) echo.stop("программа свёрнута")
        if (transport.isOpen && !drive.output.values.isZero) drive.emergencyStop()
    }

    override fun onDestroy() {
        closing = true
        inputManager?.unregisterInputDeviceListener(inputListener)
        runner.abort("программа закрыта")
        echo.stop("программа закрыта")
        val finish = {
            transport.close()
            drive.dispose()
            sessionLog.close()
            sessionLog.enabled = false
        }
        if (transport.isOpen) {
            // onStop may already have zeroed the output, and its stop may still be queued
            // behind a reply: send one that does not wait.
            if (!drive.output.values.isZero) drive.emergencyStop()
            link.sendStopNow()
            scheduler.schedule(STOP_BEFORE_CLOSE_MS) { finish() }
        } else {
            transport.cancelOpen()
            finish()
        }
        super.onDestroy()
    }

    private fun registerBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
    }

    @Deprecated("Android 12 and older; newer versions use the OnBackInvokedCallback above")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        if (currentTab != TAB_DRIVE) {
            selectTab(TAB_DRIVE)
            return
        }
        requestExit()
    }

    private fun requestExit() {
        macroPanel.confirmDiscard {
            if (transport.isOpen || transport.isConnecting) {
                confirm("Выход", "Отключиться от машинки и закрыть программу?", "Выйти") { finish() }
            } else {
                finish()
            }
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
