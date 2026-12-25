package com.atp.transfer.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.format.Formatter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.atp.transfer.AtpApplication
import com.atp.transfer.R
import com.atp.transfer.identity.DeviceIdentity
import com.atp.transfer.protocol.PartFiles
import com.atp.transfer.server.AtpHttpServer
import com.atp.transfer.service.AtpHostingService
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS_NAME = "atp_prefs"
        private const val KEY_LAST_URL = "last_server_url"
    }

    // Top Bar views
    private lateinit var txtTopIp: TextView
    private lateinit var statusIndicatorDot: View

    // Layout containers for tabs
    private lateinit var layoutOverview: ScrollView
    private lateinit var layoutConnect: ScrollView
    private lateinit var layoutHost: ScrollView
    private lateinit var layoutWeb: LinearLayout
    private lateinit var layoutVault: LinearLayout

    // Bottom Navigation views
    private lateinit var tabOverview: LinearLayout
    private lateinit var tabConnect: LinearLayout
    private lateinit var tabHost: LinearLayout
    private lateinit var tabConsole: LinearLayout
    private lateinit var tabVault: LinearLayout

    private lateinit var iconOverview: ImageView
    private lateinit var iconConnect: ImageView
    private lateinit var iconHost: ImageView
    private lateinit var iconConsole: ImageView
    private lateinit var iconVault: ImageView

    private lateinit var labelOverview: TextView
    private lateinit var labelConnect: TextView
    private lateinit var labelHost: TextView
    private lateinit var labelConsole: TextView
    private lateinit var labelVault: TextView

    // Mode A Views
    private lateinit var inputServerUrl: EditText
    private lateinit var btnScanQr: Button
    private lateinit var btnConnectManual: Button
    private lateinit var btnDiscoverDevices: Button
    private lateinit var progressDiscovery: ProgressBar
    private lateinit var txtDiscoveryStatus: TextView
    private lateinit var containerDiscoveredNodes: LinearLayout

    // Mode B Views
    private lateinit var switchServiceHosting: MaterialSwitch
    private lateinit var switchOverviewHost: MaterialSwitch
    private lateinit var txtHostStatusBadge: TextView
    private lateinit var txtHostIpDisplay: TextView
    private lateinit var txtHostClientCount: TextView
    private lateinit var txtHostNetworkWarning: TextView
    private lateinit var inputDeviceName: EditText
    private lateinit var btnSaveDeviceName: Button
    private lateinit var txtPairingPendingLabel: TextView
    private lateinit var containerPairingPending: LinearLayout
    private lateinit var txtPairingEmpty: TextView
    private lateinit var containerPairedDevices: LinearLayout
    private lateinit var cardQrContainer: LinearLayout
    private lateinit var imgHostQr: ImageView
    private lateinit var txtHostFullUrl: TextView
    private lateinit var btnCopyHostUrl: Button
    private lateinit var btnOpenLocalConsole: Button

    // Overview buttons
    private lateinit var btnOverviewScan: Button
    private lateinit var btnOverviewConnectTab: Button
    private lateinit var btnOverviewHostManage: Button

    // WebView views
    private lateinit var webView: WebView
    private lateinit var webProgressBar: ProgressBar
    private lateinit var txtWebCurrentUrl: TextView
    private lateinit var btnWebBack: ImageButton
    private lateinit var btnWebRefresh: ImageButton
    private lateinit var btnWebExternal: ImageButton
    private lateinit var consoleEmptyView: LinearLayout
    private lateinit var txtConsoleEmptyTitle: TextView
    private lateinit var txtConsoleEmptyMessage: TextView
    private lateinit var btnConsoleStartHosting: Button
    private lateinit var btnConsoleRetry: Button
    private lateinit var layoutCancelPairingBar: View
    private lateinit var btnCancelPairing: Button

    // Vault views
    private lateinit var vaultEmptyView: LinearLayout
    private lateinit var vaultScrollView: ScrollView
    private lateinit var containerVaultItems: LinearLayout
    private lateinit var btnVaultRefresh: ImageButton

    // State
    private var currentTab: String = "overview"
    private var currentServerUrl: String = "http://127.0.0.1:8000"
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var consolePageLoaded: Boolean = false
    private var consoleLoadFailed: Boolean = false
    private var consoleLoading: Boolean = false
    private var pairingRefreshJob: Job? = null

    // Activity Result Launchers
    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scannedText = result.data?.getStringExtra(QrScannerActivity.EXTRA_SCAN_RESULT)
            if (!scannedText.isNullOrBlank()) {
                handleScannedUrl(scannedText)
            }
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchQrScanner()
        } else {
            Toast.makeText(this, "Camera permission required to scan QR codes", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            toggleHostingService(true)
        } else {
            Toast.makeText(this, "Notification permission recommended for hosting in background", Toast.LENGTH_SHORT).show()
            toggleHostingService(true)
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (fileUploadCallback == null) return@registerForActivityResult
        var uris: Array<Uri>? = null
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let { data ->
                val clipData = data.clipData
                val singleUri = data.data
                uris = if (clipData != null) {
                    Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                } else if (singleUri != null) {
                    arrayOf(singleUri)
                } else {
                    null
                }
            }
        }
        fileUploadCallback?.onReceiveValue(uris)
        fileUploadCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        setupListeners()
        setupWebView()
        setupBackNavigation()
        observeHostingState()
        updateNetworkDisplay()

        // Handle intent extra (e.g. from notification)
        intent?.getStringExtra("tab")?.let { targetTab ->
            switchTab(targetTab)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent?.getStringExtra("tab")?.let { targetTab ->
            switchTab(targetTab)
        }
    }

    override fun onResume() {
        super.onResume()
        updateNetworkDisplay()
        if (currentTab == "vault") {
            refreshVaultList()
        }
        startPairingRefreshLoop()
    }

    override fun onPause() {
        pairingRefreshJob?.cancel()
        pairingRefreshJob = null
        super.onPause()
    }

    /**
     * Keep the Host tab pairing section current while the app is in
     * the foreground. Polling only renders when the Host tab is
     * visible; the hosting service notification covers the rest.
     */
    private fun startPairingRefreshLoop() {
        pairingRefreshJob?.cancel()
        pairingRefreshJob = lifecycleScope.launch {
            while (isActive) {
                if (currentTab == "host") {
                    refreshPairingSection()
                }
                delay(3000)
            }
        }
    }

    private fun initViews() {
        txtTopIp = findViewById(R.id.txt_top_ip)
        statusIndicatorDot = findViewById(R.id.status_indicator_dot)

        layoutOverview = findViewById(R.id.layout_overview)
        layoutConnect = findViewById(R.id.layout_connect)
        layoutHost = findViewById(R.id.layout_host)
        layoutWeb = findViewById(R.id.layout_web)
        layoutVault = findViewById(R.id.layout_vault)

        tabOverview = findViewById(R.id.tab_overview)
        tabConnect = findViewById(R.id.tab_connect)
        tabHost = findViewById(R.id.tab_host)
        tabConsole = findViewById(R.id.tab_console)
        tabVault = findViewById(R.id.tab_vault)

        iconOverview = findViewById(R.id.icon_nav_overview)
        iconConnect = findViewById(R.id.icon_nav_connect)
        iconHost = findViewById(R.id.icon_nav_host)
        iconConsole = findViewById(R.id.icon_nav_console)
        iconVault = findViewById(R.id.icon_nav_vault)

        labelOverview = findViewById(R.id.label_nav_overview)
        labelConnect = findViewById(R.id.label_nav_connect)
        labelHost = findViewById(R.id.label_nav_host)
        labelConsole = findViewById(R.id.label_nav_console)
        labelVault = findViewById(R.id.label_nav_vault)

        inputServerUrl = findViewById(R.id.input_server_url)
        btnScanQr = findViewById(R.id.btn_scan_qr)
        btnConnectManual = findViewById(R.id.btn_connect_manual)
        btnDiscoverDevices = findViewById(R.id.btn_discover_devices)
        progressDiscovery = findViewById(R.id.progress_discovery)
        txtDiscoveryStatus = findViewById(R.id.txt_discovery_status)
        containerDiscoveredNodes = findViewById(R.id.container_discovered_nodes)

        switchServiceHosting = findViewById(R.id.switch_service_hosting)
        switchOverviewHost = findViewById(R.id.switch_overview_host)
        txtHostStatusBadge = findViewById(R.id.txt_host_status_badge)
        txtHostIpDisplay = findViewById(R.id.txt_host_ip_display)
        txtHostClientCount = findViewById(R.id.txt_host_client_count)
        txtHostNetworkWarning = findViewById(R.id.txt_host_network_warning)
        inputDeviceName = findViewById(R.id.input_device_name)
        btnSaveDeviceName = findViewById(R.id.btn_save_device_name)
        txtPairingPendingLabel = findViewById(R.id.txt_pairing_pending_label)
        containerPairingPending = findViewById(R.id.container_pairing_pending)
        txtPairingEmpty = findViewById(R.id.txt_pairing_empty)
        containerPairedDevices = findViewById(R.id.container_paired_devices)
        cardQrContainer = findViewById(R.id.card_qr_container)
        imgHostQr = findViewById(R.id.img_host_qr)
        txtHostFullUrl = findViewById(R.id.txt_host_full_url)
        btnCopyHostUrl = findViewById(R.id.btn_copy_host_url)
        btnOpenLocalConsole = findViewById(R.id.btn_open_local_console)

        btnOverviewScan = findViewById(R.id.btn_overview_scan)
        btnOverviewConnectTab = findViewById(R.id.btn_overview_connect_tab)
        btnOverviewHostManage = findViewById(R.id.btn_overview_host_manage)

        webView = findViewById(R.id.web_view)
        webProgressBar = findViewById(R.id.web_progress_bar)
        txtWebCurrentUrl = findViewById(R.id.txt_web_current_url)
        btnWebBack = findViewById(R.id.btn_web_back)
        btnWebRefresh = findViewById(R.id.btn_web_refresh)
        btnWebExternal = findViewById(R.id.btn_web_external)
        consoleEmptyView = findViewById(R.id.console_empty_view)
        txtConsoleEmptyTitle = findViewById(R.id.txt_console_empty_title)
        txtConsoleEmptyMessage = findViewById(R.id.txt_console_empty_message)
        btnConsoleStartHosting = findViewById(R.id.btn_console_start_hosting)
        btnConsoleRetry = findViewById(R.id.btn_console_retry)
        layoutCancelPairingBar = findViewById(R.id.layout_cancel_pairing_bar)
        btnCancelPairing = findViewById(R.id.btn_cancel_pairing)

        vaultEmptyView = findViewById(R.id.vault_empty_view)
        vaultScrollView = findViewById(R.id.vault_scroll_view)
        containerVaultItems = findViewById(R.id.container_vault_items)
        btnVaultRefresh = findViewById(R.id.btn_vault_refresh)

        val lastUrl = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LAST_URL, null)
        if (!lastUrl.isNullOrBlank()) {
            inputServerUrl.setText(lastUrl)
        }

        inputDeviceName.setText(DeviceIdentity.getDeviceName(this))
    }

    private fun setupListeners() {
        tabOverview.setOnClickListener { switchTab("overview") }
        tabConnect.setOnClickListener { switchTab("connect") }
        tabHost.setOnClickListener { switchTab("host") }
        tabConsole.setOnClickListener { switchTab("console") }
        tabVault.setOnClickListener { switchTab("vault") }

        btnOverviewScan.setOnClickListener { checkCameraAndScan() }
        btnOverviewConnectTab.setOnClickListener { switchTab("connect") }
        btnOverviewHostManage.setOnClickListener { switchTab("host") }

        btnScanQr.setOnClickListener { checkCameraAndScan() }

        btnConnectManual.setOnClickListener {
            val input = inputServerUrl.text.toString().trim()
            if (input.isNotBlank()) {
                val formatted = normalizeUrl(input)
                saveLastUrl(formatted)
                loadUrlInConsole(formatted)
            } else {
                Toast.makeText(this, "Please enter a valid IP address or URL", Toast.LENGTH_SHORT).show()
            }
        }

        btnDiscoverDevices.setOnClickListener {
            startSubnetDiscovery()
        }

        switchServiceHosting.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != AtpHostingService.isServerRunning.value) {
                if (isChecked) {
                    checkNotificationPermissionAndStart()
                } else {
                    toggleHostingService(false)
                }
            }
        }

        switchOverviewHost.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != AtpHostingService.isServerRunning.value) {
                if (isChecked) {
                    checkNotificationPermissionAndStart()
                } else {
                    toggleHostingService(false)
                }
            }
        }

        btnSaveDeviceName.setOnClickListener {
            val saved = DeviceIdentity.setDeviceName(this, inputDeviceName.text.toString())
            if (saved == null) {
                Toast.makeText(
                    this,
                    "Enter a name (1–${DeviceIdentity.MAX_NAME_LENGTH} characters)",
                    Toast.LENGTH_SHORT
                ).show()
                inputDeviceName.setText(DeviceIdentity.getDeviceName(this))
            } else {
                inputDeviceName.setText(saved)
                inputDeviceName.clearFocus()
                // Keep the host pairing row in step with the new name.
                lifecycleScope.launch(Dispatchers.IO) {
                    AtpApplication.database.syncHostIdentity()
                }
                // Reflect the new name in presence immediately if hosting.
                if (AtpHostingService.isServerRunning.value) {
                    AtpApplication.database.recordHeartbeat(
                        deviceId = DeviceIdentity.getDeviceId(this),
                        deviceName = saved,
                        deviceType = "mobile",
                        clientIp = AtpHostingService.serverIp.value ?: "127.0.0.1"
                    )
                }
                Toast.makeText(this, "Device name saved: $saved", Toast.LENGTH_SHORT).show()
            }
        }

        btnCopyHostUrl.setOnClickListener {
            val ip = AtpHostingService.serverIp.value
            if (ip == null) {
                Toast.makeText(this, "No Wi-Fi/LAN address to copy yet", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val url = "http://$ip:8000"
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("ATP Hosting URL", url)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Copied $url to clipboard", Toast.LENGTH_SHORT).show()
        }

        btnOpenLocalConsole.setOnClickListener {
            val localUrl = "http://127.0.0.1:8000"
            loadUrlInConsole(localUrl)
        }

        btnWebBack.setOnClickListener {
            if (webView.canGoBack()) webView.goBack() else switchTab("overview")
        }

        btnWebRefresh.setOnClickListener {
            retryConsole()
        }

        btnConsoleRetry.setOnClickListener {
            retryConsole()
        }

        btnConsoleStartHosting.setOnClickListener {
            if (AtpHostingService.isServerRunning.value) {
                loadUrlInConsole("http://127.0.0.1:8000")
            } else {
                checkNotificationPermissionAndStart()
            }
        }

        btnWebExternal.setOnClickListener {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(currentServerUrl))
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "Cannot open external browser: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        btnVaultRefresh.setOnClickListener {
            refreshVaultList()
        }

        btnCancelPairing.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.cancel_pairing_title)
                .setMessage(R.string.cancel_pairing_message)
                .setPositiveButton(R.string.cancel_pairing_confirm) { _, _ ->
                    cancelPairingRequest()
                }
                .setNegativeButton(R.string.dialog_keep, null)
                .show()
        }
    }

    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100) {
                    webProgressBar.visibility = View.VISIBLE
                    webProgressBar.progress = newProgress
                } else {
                    webProgressBar.visibility = View.GONE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    txtWebCurrentUrl.text = title
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                fileChooserLauncher.launch(Intent.createChooser(intent, "Select Files to Transfer"))
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                consoleLoadFailed = false
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                // Only main-frame failures mean the console itself is unreachable;
                // subresource errors should not blank the whole console.
                if (request?.isForMainFrame == true) {
                    consoleLoadFailed = true
                    consolePageLoaded = false
                    consoleLoading = false
                    showConsoleEmpty(
                        title = "Couldn't reach the console",
                        message = "Nothing answered at $currentServerUrl. " +
                            "If this phone is the host, start hosting first. " +
                            "If you connected to a desktop, check it is running and on the same Wi-Fi."
                    )
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                url?.let {
                    val cleanUrl = stripSeededIdentity(it)
                    currentServerUrl = cleanUrl
                    txtWebCurrentUrl.text = cleanUrl
                }
                consoleLoading = false
                if (!consoleLoadFailed) {
                    consolePageLoaded = true
                    hideConsoleEmpty()
                }
                refreshCancelPairingBar()
            }
        }

        webView.setDownloadListener(object : DownloadListener {
            override fun onDownloadStart(
                url: String?,
                userAgent: String?,
                contentDisposition: String?,
                mimetype: String?,
                contentLength: Long
            ) {
                url?.let { downloadUrl ->
                    try {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            data = Uri.parse(downloadUrl)
                        }
                        startActivity(intent)
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "Download error: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == "console" && webView.canGoBack()) {
                    webView.goBack()
                } else if (currentTab != "overview") {
                    switchTab("overview")
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    fun switchTab(tab: String) {
        currentTab = tab

        layoutOverview.visibility = if (tab == "overview") View.VISIBLE else View.GONE
        layoutConnect.visibility = if (tab == "connect") View.VISIBLE else View.GONE
        layoutHost.visibility = if (tab == "host") View.VISIBLE else View.GONE
        layoutWeb.visibility = if (tab == "console") View.VISIBLE else View.GONE
        layoutVault.visibility = if (tab == "vault") View.VISIBLE else View.GONE

        val vermilion = ContextCompat.getColor(this, R.color.atp_vermilion)
        val muted = ContextCompat.getColor(this, R.color.atp_text_muted)

        labelOverview.setTextColor(if (tab == "overview") vermilion else muted)
        labelConnect.setTextColor(if (tab == "connect") vermilion else muted)
        labelHost.setTextColor(if (tab == "host") vermilion else muted)
        labelConsole.setTextColor(if (tab == "console") vermilion else muted)
        labelVault.setTextColor(if (tab == "vault") vermilion else muted)

        iconOverview.setColorFilter(if (tab == "overview") vermilion else muted)
        iconConnect.setColorFilter(if (tab == "connect") vermilion else muted)
        iconHost.setColorFilter(if (tab == "host") vermilion else muted)
        iconConsole.setColorFilter(if (tab == "console") vermilion else muted)
        iconVault.setColorFilter(if (tab == "vault") vermilion else muted)

        if (tab == "vault") {
            refreshVaultList()
        }

        if (tab == "host") {
            refreshPairingSection()
        }

        if (tab == "console" && !consolePageLoaded && !consoleLoading) {
            if (AtpHostingService.isServerRunning.value &&
                currentServerUrl.startsWith("http://127.0.0.1")
            ) {
                loadUrlInConsole(currentServerUrl)
            } else if (consoleEmptyView.visibility != View.VISIBLE) {
                showConsoleEmpty(
                    title = "Console is offline",
                    message = "Start hosting on this phone, or connect to a desktop node, " +
                        "to open the ATP console here."
                )
            }
        }
    }

    private fun showConsoleEmpty(title: String, message: String) {
        txtConsoleEmptyTitle.text = title
        txtConsoleEmptyMessage.text = message
        btnConsoleStartHosting.visibility =
            if (AtpHostingService.isServerRunning.value) View.GONE else View.VISIBLE
        consoleEmptyView.visibility = View.VISIBLE
        webView.visibility = View.GONE
        webProgressBar.visibility = View.GONE
    }

    private fun hideConsoleEmpty() {
        consoleEmptyView.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun retryConsole() {
        loadUrlInConsole(currentServerUrl)
    }

    private fun checkCameraAndScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchQrScanner()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchQrScanner() {
        val intent = Intent(this, QrScannerActivity::class.java)
        qrScanLauncher.launch(intent)
    }

    private fun handleScannedUrl(scanned: String) {
        val formatted = normalizeUrl(scanned)
        saveLastUrl(formatted)
        inputServerUrl.setText(formatted)
        Toast.makeText(this, "Connecting to $formatted", Toast.LENGTH_SHORT).show()
        loadUrlInConsole(formatted)
    }

    private fun loadUrlInConsole(url: String) {
        currentServerUrl = url
        txtWebCurrentUrl.text = url
        consoleLoadFailed = false
        consolePageLoaded = false
        consoleLoading = true
        hideConsoleEmpty()
        webView.loadUrl(withSeededIdentity(url))
        switchTab("console")
    }

    /**
     * Seed this phone's persistent native identity into the web console,
     * so it is one device with one name in both hosting modes (PC host
     * or phone host) instead of a separate browser identity per origin.
     * The web app stores it and strips the params from its URL.
     */
    private fun withSeededIdentity(url: String): String {
        return try {
            Uri.parse(url).buildUpon()
                .appendQueryParameter("atp_device_id", DeviceIdentity.getDeviceId(this))
                .appendQueryParameter("atp_device_name", DeviceIdentity.getDeviceName(this))
                .build()
                .toString()
        } catch (e: Exception) {
            url
        }
    }

    private fun stripSeededIdentity(url: String): String {
        return try {
            val uri = Uri.parse(url)
            if (uri.getQueryParameter("atp_device_id") == null &&
                uri.getQueryParameter("atp_device_name") == null
            ) {
                return url
            }
            val builder = uri.buildUpon().clearQuery()
            for (name in uri.queryParameterNames) {
                if (name != "atp_device_id" && name != "atp_device_name") {
                    builder.appendQueryParameter(name, uri.getQueryParameter(name))
                }
            }
            builder.build().toString()
        } catch (e: Exception) {
            url
        }
    }

    private fun normalizeUrl(raw: String): String {
        var str = raw.trim()
        if (!str.startsWith("http://") && !str.startsWith("https://")) {
            str = "http://$str"
        }
        val uri = Uri.parse(str)
        val port = uri.port
        if (port == -1) {
            // Append standard ATP port 8000 if omitted
            val host = uri.host ?: str.removePrefix("http://").removePrefix("https://").split("/").first()
            str = "http://$host:8000"
        }
        return str
    }

    private fun saveLastUrl(url: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_URL, url)
            .apply()
    }

    private fun checkNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        toggleHostingService(true)
    }

    private fun toggleHostingService(start: Boolean) {
        if (start) {
            AtpHostingService.startService(this)
            Toast.makeText(this, R.string.hosting_starting, Toast.LENGTH_SHORT).show()
        } else {
            AtpHostingService.stopService(this)
            Toast.makeText(this, R.string.hosting_stopping, Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeHostingState() {
        lifecycleScope.launch {
            AtpHostingService.isServerRunning.collect { isRunning ->
                switchServiceHosting.isChecked = isRunning
                switchOverviewHost.isChecked = isRunning

                if (isRunning) {
                    txtHostStatusBadge.text = "ACTIVE • PORT 8000/9000"
                    txtHostStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.atp_emerald))
                    statusIndicatorDot.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.atp_emerald))
                    // QR only makes sense with a reachable LAN address.
                    cardQrContainer.visibility =
                        if (AtpHostingService.serverIp.value != null) View.VISIBLE else View.GONE
                    updateHostQrCode()

                    // If the user was staring at the offline console, open it now.
                    if (currentTab == "console" && !consolePageLoaded && !consoleLoading &&
                        currentServerUrl.startsWith("http://127.0.0.1")
                    ) {
                        loadUrlInConsole(currentServerUrl)
                    }
                } else {
                    txtHostStatusBadge.text = "SERVER OFFLINE"
                    txtHostStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.atp_rose))
                    statusIndicatorDot.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.atp_text_muted))
                    cardQrContainer.visibility = View.GONE
                    updateNetworkDisplay()
                }
            }
        }

        lifecycleScope.launch {
            AtpHostingService.serverIp.collect { ip ->
                // The flow is null whenever hosting is off, regardless of
                // Wi-Fi state; only let it drive these fields while hosting.
                if (!AtpHostingService.isServerRunning.value) {
                    updateNetworkDisplay()
                    return@collect
                }
                txtHostIpDisplay.text = ip ?: "—"
                txtHostFullUrl.text = if (ip != null) {
                    "http://$ip:8000"
                } else {
                    "Connect to Wi-Fi or enable hotspot to share"
                }
                txtTopIp.text = ip ?: "No Wi-Fi"
                txtHostNetworkWarning.visibility = if (ip == null) View.VISIBLE else View.GONE
                if (AtpHostingService.isServerRunning.value) {
                    cardQrContainer.visibility = if (ip != null) View.VISIBLE else View.GONE
                    updateHostQrCode()
                }
            }
        }

        lifecycleScope.launch {
            AtpHostingService.activeDevices.collect { clients ->
                txtHostClientCount.text = "$clients Active"
            }
        }

        lifecycleScope.launch {
            AtpHostingService.pendingPairing.collect {
                if (currentTab == "host") {
                    refreshPairingSection()
                }
            }
        }
    }

    private fun updateHostQrCode() {
        val ip = AtpHostingService.serverIp.value ?: return
        val url = "http://$ip:8000"
        lifecycleScope.launch(Dispatchers.Default) {
            val qrBitmap = generateQrCodeBitmap(url, 500)
            withContext(Dispatchers.Main) {
                imgHostQr.setImageBitmap(qrBitmap)
            }
        }
    }

    private fun generateQrCodeBitmap(content: String, size: Int): Bitmap {
        val writer = MultiFormatWriter()
        val bitMatrix = writer.encode(content, BarcodeFormat.QR_CODE, size, size)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun updateNetworkDisplay() {
        // While hosting, the service flow owns these fields; otherwise
        // reflect the current LAN state so the header never shows a
        // stale or cellular address.
        if (AtpHostingService.isServerRunning.value) return
        val localIp = AtpHttpServer.getLocalIpAddress()
        txtTopIp.text = localIp ?: "No Wi-Fi"
        txtHostIpDisplay.text = localIp ?: "—"
        txtHostNetworkWarning.visibility = if (localIp == null) View.VISIBLE else View.GONE
    }

    private fun startSubnetDiscovery() {
        val myIp = AtpHttpServer.getLocalIpAddress()
        if (myIp == null) {
            Toast.makeText(this, "Connect to Wi-Fi to discover devices on network", Toast.LENGTH_SHORT).show()
            txtDiscoveryStatus.text = "Not connected to Wi-Fi. Join the same Wi-Fi as the desktop node, then scan again."
            return
        }

        val prefix = myIp.substringBeforeLast(".") + "."
        containerDiscoveredNodes.removeAllViews()
        progressDiscovery.visibility = View.VISIBLE
        txtDiscoveryStatus.text = "Scanning subnet $prefix* for active ATP nodes..."
        btnDiscoverDevices.isEnabled = false

        lifecycleScope.launch(Dispatchers.IO) {
            val foundList = mutableListOf<Pair<String, String>>()
            val myHostPart = myIp.substringAfterLast(".").toIntOrNull() ?: -1

            // Probe IP range in parallel batches of 25
            val ipRange = (1..254).filter { it != myHostPart }
            val batchSize = 25

            for (chunk in ipRange.chunked(batchSize)) {
                val tasks = chunk.map { i ->
                    async {
                        val testIp = "$prefix$i"
                        val testUrl = "http://$testIp:8000/api/health"
                        try {
                            val conn = (URL(testUrl).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 400
                                readTimeout = 400
                                requestMethod = "GET"
                            }
                            if (conn.responseCode == 200) {
                                val text = conn.inputStream.bufferedReader().use { it.readText() }
                                val json = JSONObject(text)
                                val name = json.optString("device_name", "ATP Desktop Node")
                                Pair(testIp, name)
                            } else null
                        } catch (e: Exception) {
                            null
                        }
                    }
                }

                val results = tasks.awaitAll().filterNotNull()
                foundList.addAll(results)
            }

            withContext(Dispatchers.Main) {
                progressDiscovery.visibility = View.GONE
                btnDiscoverDevices.isEnabled = true

                if (foundList.isEmpty()) {
                    txtDiscoveryStatus.text = "No ATP nodes found on subnet. Verify desktop start.py is running on port 8000."
                } else {
                    txtDiscoveryStatus.text = "Discovered ${foundList.size} active ATP node(s):"
                    for ((ip, name) in foundList) {
                        addDiscoveredNodeView(ip, name)
                    }
                }
            }
        }
    }

    private fun addDiscoveredNodeView(ip: String, name: String) {
        val itemView = LayoutInflater.from(this).inflate(R.layout.item_discovered_device, containerDiscoveredNodes, false)
        val txtName = itemView.findViewById<TextView>(R.id.txt_device_name)
        val txtAddress = itemView.findViewById<TextView>(R.id.txt_device_address)
        val btnConnect = itemView.findViewById<Button>(R.id.btn_connect_discovered)

        val fullUrl = "http://$ip:8000"
        txtName.text = name
        txtAddress.text = fullUrl

        btnConnect.setOnClickListener {
            saveLastUrl(fullUrl)
            loadUrlInConsole(fullUrl)
        }

        containerDiscoveredNodes.addView(itemView)
    }


    // ------------------------------------------------------------------
    // Mode A: cancel a pending pairing request to a desktop host.
    //
    // The waiting-for-approval screen itself is the web console's
    // PairingGate; the request secret lives in that origin's
    // localStorage (seeded identity = this phone). The native bar
    // above the console appears only while a secret is stored, i.e.
    // while this phone is actually waiting, and cancelling calls
    // POST /api/pairing/cancel {device_id, request_secret} on the
    // host, clears the secret and reloads the console unpaired.
    // ------------------------------------------------------------------

    private fun isRemoteConsole(): Boolean {
        val host = Uri.parse(currentServerUrl).host ?: return false
        return host != "127.0.0.1" && host != "localhost" && host != "::1"
    }

    private fun refreshCancelPairingBar() {
        if (!isRemoteConsole() || !consolePageLoaded) {
            layoutCancelPairingBar.visibility = View.GONE
            return
        }
        webView.evaluateJavascript(
            "(function(){try{return localStorage.getItem(" +
                "'atp_pairing_request_secret')!==null}catch(e){return false}})()"
        ) { result ->
            layoutCancelPairingBar.visibility =
                if (result == "true") View.VISIBLE else View.GONE
        }
    }

    private fun cancelPairingRequest() {
        webView.evaluateJavascript(
            "(function(){try{return JSON.stringify({" +
                "device_id:localStorage.getItem('atp_device_id')," +
                "request_secret:localStorage.getItem(" +
                "'atp_pairing_request_secret')})}catch(e){return null}})()"
        ) { result ->
            val payload = try {
                // evaluateJavascript returns a JSON-encoded string.
                val inner = JSONObject("{\"v\":" + (result ?: "null") + "}")
                    .optString("v", "")
                if (inner.isBlank()) null else JSONObject(inner)
            } catch (e: Exception) {
                null
            }
            val secret = payload?.optString("request_secret", "").orEmpty()
            if (secret.isBlank()) {
                Toast.makeText(
                    this, R.string.cancel_pairing_none, Toast.LENGTH_SHORT
                ).show()
                layoutCancelPairingBar.visibility = View.GONE
                return@evaluateJavascript
            }
            val deviceId = payload?.optString("device_id", "")
                ?.ifBlank { null } ?: DeviceIdentity.getDeviceId(this)
            val uri = Uri.parse(currentServerUrl)
            val origin = "${uri.scheme}://${uri.authority}"
            lifecycleScope.launch(Dispatchers.IO) {
                var error: String? = null
                try {
                    val conn = (URL("$origin/api/pairing/cancel")
                        .openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 5000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                    val body = JSONObject().apply {
                        put("device_id", deviceId)
                        put("request_secret", secret)
                    }.toString()
                    conn.outputStream.use { it.write(body.toByteArray()) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val detail = try {
                            val text = conn.errorStream?.bufferedReader()
                                ?.use { it.readText() }.orEmpty()
                            JSONObject(text).optString("detail", "")
                        } catch (e: Exception) {
                            ""
                        }
                        error = if (detail.isNotBlank()) {
                            "$code: $detail"
                        } else {
                            code.toString()
                        }
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    error = e.message ?: "network error"
                }
                withContext(Dispatchers.Main) {
                    if (error == null) {
                        webView.evaluateJavascript(
                            "localStorage.removeItem(" +
                                "'atp_pairing_request_secret')",
                            null
                        )
                        layoutCancelPairingBar.visibility = View.GONE
                        Toast.makeText(
                            this@MainActivity,
                            R.string.cancel_pairing_done,
                            Toast.LENGTH_SHORT
                        ).show()
                        // Reload unpaired: back to the request form.
                        loadUrlInConsole(currentServerUrl)
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.cancel_pairing_failed, error),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Host tab: pairing requests + paired devices
    // ------------------------------------------------------------------

    private fun refreshPairingSection() {
        lifecycleScope.launch(Dispatchers.IO) {
            val devices = try {
                AtpApplication.database.listPairedDevices()
            } catch (e: Exception) {
                Log.e(TAG, "Error loading paired devices: ${e.message}")
                emptyList()
            }
            withContext(Dispatchers.Main) {
                renderPairingSection(devices)
            }
        }
    }

    private fun renderPairingSection(
        devices: List<com.atp.transfer.db.AtpDatabase.PairedDevice>
    ) {
        val pending = devices.filter { it.status == "pending" && !it.isHost }
        val paired = devices.filter {
            !it.isHost && (it.status == "approved" || it.status == "approved_unclaimed")
        }

        txtPairingPendingLabel.visibility =
            if (pending.isEmpty()) View.GONE else View.VISIBLE
        txtPairingEmpty.visibility =
            if (pending.isEmpty() && paired.isEmpty()) View.VISIBLE else View.GONE
        if (pending.isEmpty() && paired.isEmpty()) {
            txtPairingEmpty.text = if (AtpHostingService.isServerRunning.value) {
                "No devices paired yet. When someone opens your hosting link, " +
                    "their request will appear here."
            } else {
                "No devices paired yet. Start hosting and share your link — " +
                    "requests to join will appear here for approval."
            }
        }

        containerPairingPending.removeAllViews()
        for (device in pending) {
            val itemView = LayoutInflater.from(this)
                .inflate(R.layout.item_pairing_pending, containerPairingPending, false)
            itemView.findViewById<TextView>(R.id.txt_pending_name).text =
                device.deviceName
            itemView.findViewById<TextView>(R.id.txt_pending_meta).text =
                "${device.deviceType} • ${device.clientIp ?: "unknown IP"}"
            itemView.findViewById<Button>(R.id.btn_pairing_approve)
                .setOnClickListener { pairingAction(device, "approve") }
            itemView.findViewById<Button>(R.id.btn_pairing_deny)
                .setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.deny_pairing_title, device.deviceName))
                        .setMessage(R.string.deny_pairing_message)
                        .setPositiveButton(R.string.deny_pairing_confirm) { _, _ ->
                            pairingAction(device, "deny")
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            containerPairingPending.addView(itemView)
        }

        containerPairedDevices.removeAllViews()
        for (device in paired) {
            val itemView = LayoutInflater.from(this)
                .inflate(R.layout.item_paired_device, containerPairedDevices, false)
            itemView.findViewById<TextView>(R.id.txt_paired_name).text =
                device.deviceName
            val stateText = when {
                device.status == "approved_unclaimed" -> "Approved — waiting to connect"
                device.active -> "Active now"
                else -> "Paired"
            }
            itemView.findViewById<TextView>(R.id.txt_paired_meta).text =
                "${device.deviceType} • $stateText"
            itemView.findViewById<Button>(R.id.btn_pairing_revoke)
                .setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle("Revoke ${device.deviceName}?")
                        .setMessage(
                            "They will be signed out immediately and must " +
                                "request approval again to rejoin."
                        )
                        .setPositiveButton("Revoke") { _, _ ->
                            pairingAction(device, "revoke")
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            containerPairedDevices.addView(itemView)
        }
    }

    private fun pairingAction(
        device: com.atp.transfer.db.AtpDatabase.PairedDevice,
        action: String
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AtpApplication.database
            val hostId = DeviceIdentity.getDeviceId(this@MainActivity)
            val ok = when (action) {
                "approve" -> db.approveDevice(device.deviceId, hostId)
                "deny" -> db.denyDevice(device.deviceId, hostId)
                else -> db.revokeDevice(device.deviceId, hostId)
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    Toast.makeText(
                        this@MainActivity,
                        when (action) {
                            "approve" -> "Approved ${device.deviceName}"
                            "deny" -> "Denied ${device.deviceName}"
                            else -> "Revoked ${device.deviceName}"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
                refreshPairingSection()
            }
        }
    }

    private data class VaultEntry(
        val file: File,
        val transferId: String?,
        val partiesLabel: String,
        val sha256: String,
        val receivedAtMillis: Long
    )

    /**
     * Native Vault: only transfers this phone's identity is a party to
     * (sender or broadcast-snapshot/direct recipient), newest first.
     * The hosting phone is a normal user here — other people's files
     * that happen to be stored on it are not listed. Vault files with
     * no transfer row are host-only synthetics.
     */
    private fun refreshVaultList() {
        val baseDir = getExternalFilesDir(null) ?: filesDir
        val vaultDir = File(baseDir, "atp/received")
        if (!vaultDir.exists()) vaultDir.mkdirs()
        val myId = DeviceIdentity.getDeviceId(this)
        val myName = DeviceIdentity.getDeviceName(this)

        lifecycleScope.launch(Dispatchers.IO) {
            val db = AtpApplication.database
            val entries = mutableListOf<VaultEntry>()
            val completed: JSONArray = try {
                db.getCompletedFilesForCaller(myId)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading vault transfers: ${e.message}")
                JSONArray()
            }
            for (i in 0 until completed.length()) {
                val entry = completed.getJSONObject(i)
                val fileName = File(entry.optString("name")).name
                val file = File(vaultDir, fileName)
                val senderName = entry.optString("sender_name", "Unknown sender")
                val isMine = entry.optString("sender_device_id") == myId
                val partiesLabel = when {
                    entry.optBoolean("is_broadcast") && isMine ->
                        "Broadcast by you • ${deliveryLabel(entry.optString("delivery_status"))}"
                    entry.optBoolean("is_broadcast") ->
                        "Broadcast from $senderName"
                    isMine ->
                        "To ${entry.optString("target_name", "recipient")} • " +
                            deliveryLabel(entry.optString("delivery_status"))
                    else -> "From $senderName • To $myName"
                }
                entries.add(
                    VaultEntry(
                        file = file,
                        transferId = entry.optString("transfer_id")
                            .ifBlank { null },
                        partiesLabel = partiesLabel,
                        sha256 = entry.optString("sha256_hash", ""),
                        receivedAtMillis = if (file.exists()) {
                            file.lastModified()
                        } else {
                            parseIsoMillis(entry.optString("received_at"))
                        }
                    )
                )
            }

            // Host-only synthetics: physical vault files no transfer
            // row claims (e.g. copied in manually, pre-Phase-2 leftovers).
            val knownNames = try {
                db.getFileNamesWithTransfers()
            } catch (e: Exception) {
                emptySet()
            }
            vaultDir.listFiles()
                ?.filter { it.isFile && !PartFiles.isPartFile(it.name) && it.name !in knownNames }
                ?.forEach { file ->
                    entries.add(
                        VaultEntry(
                            file = file,
                            transferId = null,
                            partiesLabel = "On this device only",
                            sha256 = db.getFileSha256(file.name) ?: "",
                            receivedAtMillis = file.lastModified()
                        )
                    )
                }

            entries.sortByDescending { it.receivedAtMillis }
            withContext(Dispatchers.Main) {
                renderVaultEntries(entries, myId)
            }
        }
    }

    private fun deliveryLabel(deliveryStatus: String): String = when (deliveryStatus) {
        "delivered" -> "Delivered"
        "partially_delivered" -> "Partially delivered"
        "failed" -> "Delivery failed"
        else -> "Awaiting download"
    }

    private fun parseIsoMillis(value: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            .parse(value)?.time ?: 0L
    } catch (e: Exception) {
        0L
    }

    private fun renderVaultEntries(entries: List<VaultEntry>, myId: String) {
        containerVaultItems.removeAllViews()

        if (entries.isEmpty()) {
            vaultEmptyView.visibility = View.VISIBLE
            vaultScrollView.visibility = View.GONE
            return
        }
        vaultEmptyView.visibility = View.GONE
        vaultScrollView.visibility = View.VISIBLE

        val sdf = SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.getDefault())

        for (entry in entries) {
            val file = entry.file
            val itemView = LayoutInflater.from(this)
                .inflate(R.layout.item_vault_file, containerVaultItems, false)
            val txtFileName = itemView.findViewById<TextView>(R.id.txt_file_name)
            val txtFileParties = itemView.findViewById<TextView>(R.id.txt_file_parties)
            val txtFileMeta = itemView.findViewById<TextView>(R.id.txt_file_meta)
            val txtSha256 = itemView.findViewById<TextView>(R.id.txt_sha256)
            val btnShare = itemView.findViewById<ImageButton>(R.id.btn_share)
            val btnDelete = itemView.findViewById<ImageButton>(R.id.btn_delete)

            txtFileName.text = file.name
            txtFileParties.text = entry.partiesLabel
            val sizeText = if (file.exists()) {
                formatFileSize(file.length())
            } else {
                "File missing from vault"
            }
            txtFileMeta.text = "$sizeText • ${sdf.format(Date(entry.receivedAtMillis))}"
            txtSha256.text = if (entry.sha256.isNotBlank()) {
                "SHA-256 Verified: ${entry.sha256.take(16)}..."
            } else {
                "SHA-256 Verified on arrival"
            }

            itemView.setOnClickListener {
                if (file.exists()) {
                    openFileWithSystem(file)
                } else {
                    Toast.makeText(
                        this, "File is no longer in the vault", Toast.LENGTH_SHORT
                    ).show()
                }
            }

            btnShare.contentDescription =
                getString(R.string.vault_share_named, file.name)
            btnDelete.contentDescription =
                getString(R.string.vault_delete_named, file.name)
            btnShare.setOnClickListener {
                if (file.exists()) {
                    shareFile(file)
                } else {
                    Toast.makeText(
                        this, R.string.vault_file_missing, Toast.LENGTH_SHORT
                    ).show()
                }
            }

            btnDelete.setOnClickListener {
                val message = if (entry.transferId == null) {
                    "Permanently remove '${file.name}' from this device?"
                } else {
                    "Remove '${file.name}' from your history? Other people " +
                        "in this transfer keep their copy until they delete it too."
                }
                AlertDialog.Builder(this)
                    .setTitle("Delete File")
                    .setMessage(message)
                    .setPositiveButton("Delete") { _, _ ->
                        deleteVaultEntry(entry, myId)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }

            containerVaultItems.addView(itemView)
        }
    }

    private fun deleteVaultEntry(entry: VaultEntry, myId: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AtpApplication.database
            val purged = if (entry.transferId == null) {
                // Synthetic host-only file: physical delete.
                if (entry.file.exists()) entry.file.delete()
                true
            } else {
                // Per-party delete; physical file goes only when the
                // last party deletes and no other row uses the name.
                val result = db.deleteTransferForCaller(entry.transferId, myId)
                if (result.purged && result.fileName != null &&
                    db.countTransfersForFile(result.fileName) == 0
                ) {
                    val physical = File(entry.file.parentFile, File(result.fileName).name)
                    if (physical.exists()) physical.delete()
                    entry.file.parentFile?.listFiles()
                        ?.filter {
                            it.isFile &&
                                PartFiles.isPartFileFor(it.name, result.fileName)
                        }
                        ?.forEach { it.delete() }
                }
                result.purged
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    if (purged) {
                        "Deleted ${entry.file.name}"
                    } else {
                        "Removed from your history"
                    },
                    Toast.LENGTH_SHORT
                ).show()
                refreshVaultList()
            }
        }
    }

    private fun openFileWithSystem(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "No app available to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = contentResolver.getType(uri) ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share via ATP"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
