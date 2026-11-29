package com.meeragram.app

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.net.URLEncoder
import java.security.PrivateKey
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey

class MainActivity : AppCompatActivity() {

    private enum class FilterTab { ALL, UNREAD, ENCRYPTED }
    private enum class ConnMode(val label: String, val colorHex: String) {
        NORMAL("Normal", "#22C55E"),
        LOW("Low Data", "#F59E0B"),
        SUPER_LOW("Super Low", "#EF4444")
    }
    private enum class ConnPolicy(val id: String, val label: String) {
        AUTO("auto", "Auto (Smart)"),
        NORMAL("normal", "1. Normal Mode"),
        LOW("low", "2. Low Connectivity"),
        SUPER_LOW("super_low", "3. Super Low Connectivity")
    }

    private data class ThemePalette(
        val id: String,
        val label: String,
        val bg: String,
        val chatBg: String,
        val surface: String,
        val surfaceAlt: String,
        val text: String,
        val subtext: String,
        val stroke: String,
        val bubbleOther: String,
        val bubbleMine: String,
        val accent: String,
        val accentWarm: String,
        val lightBars: Boolean
    )

    // Two-color system: Deep Pine Teal (#0F766E) + Warm Amber (#D97706 / #F59E0B) on 60-30-10 neutrals
    private val themeLight = ThemePalette(
        "light", "Light", "#F7F6F2", "#F7F6F2", "#FFFFFF", "#ECEAE4",
        "#14171A", "#646A73", "#E2DFD7", "#FFFFFF", "#0F766E", "#0F766E", "#D97706", true
    )
    private val themeDark = ThemePalette(
        "dark", "Dark", "#111315", "#111315", "#181B1F", "#23272D",
        "#F1F3F5", "#8E95A0", "#2B3038", "#181B1F", "#0F766E", "#14B8A6", "#F59E0B", false
    )
    private val themeAmoled = ThemePalette(
        "amoled", "AMOLED", "#000000", "#000000", "#0E1013", "#181B20",
        "#F5F7FA", "#8E95A0", "#22262E", "#12151A", "#0F766E", "#14B8A6", "#F59E0B", false
    )
    private var currentTheme = themeLight

    private lateinit var db: ChatDb
    private lateinit var contactsScreen: LinearLayout
    private lateinit var chatScreen: LinearLayout
    private lateinit var chatsTitle: TextView
    private lateinit var chatHeader: LinearLayout
    private lateinit var composerBar: LinearLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var tabAll: TextView
    private lateinit var tabUnread: TextView
    private lateinit var tabEncrypted: TextView
    private lateinit var homeStatusLabel: TextView
    private lateinit var searchInput: EditText
    private lateinit var contactsRecycler: RecyclerView
    private lateinit var contactsEmpty: TextView

    private lateinit var chatAvatar: TextView
    private lateinit var chatTitle: TextView
    private lateinit var netLabel: TextView
    private lateinit var e2eeBtn: ImageView
    private lateinit var msgInput: EditText
    private lateinit var chatRecycler: RecyclerView
    private lateinit var chatEmpty: TextView
    private lateinit var scrollDownBtn: ImageView
    private lateinit var replyBar: LinearLayout
    private lateinit var replyPreview: TextView
    private lateinit var msgBudgetLabel: TextView
    private var replyingSnippet: String? = null

    private var unlockedPrivPkcs8 = ""

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                val cur = msgInput.text.toString()
                msgInput.setText(if (cur.isBlank()) spoken else "$cur $spoken")
                msgInput.setSelection(msgInput.text.length)
            }
        }
    }

    private val qrScannerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val raw = res.data?.getStringExtra("qr_raw") ?: return@registerForActivityResult
            handleScannedQr(raw)
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            qrScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
        } else {
            homeStatusLabel.text = "Camera permission needed to scan QR"
        }
    }

    private val contactsAdapter = ContactsAdapter()
    private val msgAdapter = MessageAdapter(
        onDeleteMessage = { localKey ->
            db.deleteMessage(localKey)
            renderMessages()
        },
        onReplyMessage = { snippet ->
            replyingSnippet = snippet.replace("\n", " ").take(60)
            replyPreview.text = "Replying to: $replyingSnippet"
            replyBar.visibility = View.VISIBLE
        },
        onToggleStar = { localKey, starred ->
            db.setMessageStarred(localKey, starred)
            renderMessages()
        }
    )

    private val ioExec = Executors.newSingleThreadExecutor()
    private val sseExec = Executors.newSingleThreadExecutor()
    private val inboxExec = Executors.newSingleThreadExecutor()
    private val rng = SecureRandom()
    private val syncing = AtomicBoolean(false)
    @Volatile private var syncAgain = false
    private val sharedKeyCache = ConcurrentHashMap<String, SecretKey>()

    @Volatile private var simOffline = false
    @Volatile private var sseStopped = false
    @Volatile private var inboxStopped = false
    @Volatile private var activeConnMode = ConnMode.NORMAL
    @Volatile private var autoLinkMode = ConnMode.NORMAL
    @Volatile private var isNetworkOffline = false
    @Volatile private var consecutiveSyncFails = 0
    private var connPolicy = ConnPolicy.AUTO
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var activeFilter = FilterTab.ALL
    private var currentRoomId = ""
    private var currentPeerHandle = ""
    private var currentPeerPubKey = ""
    private var myUserId = ""
    private var myPubKeyB64 = ""
    private var myPrivateKey: PrivateKey? = null
    private var relayUrl = "http://10.0.2.2:3777"
    private var lastSeenSeq = 0
    private var failedAttempts = 0
    private var lockedUntil = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        db = ChatDb(this)
        db.deduplicateMessages()
        db.purgeExpiredMessages()
        createNotificationChannel()

        contactsScreen = findViewById(R.id.contactsScreen)
        chatScreen = findViewById(R.id.chatScreen)
        chatsTitle = findViewById(R.id.chatsTitle)
        chatHeader = findViewById(R.id.chatHeader)
        composerBar = findViewById(R.id.composerBar)
        tabBar = findViewById(R.id.tabBar)
        tabAll = findViewById(R.id.tabAll)
        tabUnread = findViewById(R.id.tabUnread)
        tabEncrypted = findViewById(R.id.tabEncrypted)
        homeStatusLabel = findViewById(R.id.homeStatusLabel)
        searchInput = findViewById(R.id.searchInput)
        contactsRecycler = findViewById(R.id.contactsRecycler)
        contactsEmpty = findViewById(R.id.contactsEmpty)

        chatAvatar = findViewById(R.id.chatAvatar)
        chatTitle = findViewById(R.id.chatTitle)
        netLabel = findViewById(R.id.netLabel)
        e2eeBtn = findViewById(R.id.e2eeBtn)
        msgInput = findViewById(R.id.msgInput)
        chatRecycler = findViewById(R.id.chatRecycler)
        chatEmpty = findViewById(R.id.chatEmpty)
        scrollDownBtn = findViewById(R.id.scrollDownBtn)
        replyBar = findViewById(R.id.replyBar)
        replyPreview = findViewById(R.id.replyPreview)
        msgBudgetLabel = findViewById(R.id.msgBudgetLabel)
        msgBudgetLabel.setOnClickListener { showSecretCodeSendDialog() }
        scrollDownBtn.background = pillDrawable("#FFFFFF", 100f, elevated = true)
        scrollDownBtn.setOnClickListener {
            val cnt = msgAdapter.itemCount
            if (cnt > 0) chatRecycler.smoothScrollToPosition(cnt - 1)
        }
        findViewById<View>(R.id.replyCancelBtn).setOnClickListener {
            replyingSnippet = null
            replyBar.visibility = View.GONE
        }
        chatRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                scrollDownBtn.visibility = if (rv.canScrollVertically(1)) View.VISIBLE else View.GONE
            }
        })
        homeStatusLabel.setOnClickListener { shareMyId() }

        val addContactBtn = findViewById<ImageView>(R.id.addContactBtn)
        val settingsBtn = findViewById<ImageView>(R.id.settingsBtn)
        val sendBtn = findViewById<ImageView>(R.id.sendBtn)
        addContactBtn.background = pillDrawable("#FFFFFF", 100f, elevated = true)
        settingsBtn.background = pillDrawable("#FFFFFF", 100f, elevated = true)
        searchInput.background = pillDrawable("#FFFFFF", 36f, elevated = true)
        msgInput.background = pillDrawable("#F7F6F2", 56f)
        sendBtn.background = pillDrawable("#0F766E", 100f)

        val prefs = getSharedPreferences("meeragram_prefs", MODE_PRIVATE)
        relayUrl = prefs.getString("relay_url", "http://10.0.2.2:3777") ?: "http://10.0.2.2:3777"
        connPolicy = ConnPolicy.values().find { it.id == prefs.getString("conn_policy", "auto") } ?: ConnPolicy.AUTO
        currentTheme = when (prefs.getString("theme_mode", "light")) {
            "dark" -> themeDark
            "amoled" -> themeAmoled
            else -> themeLight
        }
        netLabel.setOnClickListener { showConnModeDialog() }
        registerNetworkMonitor()
        applyTheme()

        tabBar.background = pillDrawable("#E2E8F0", 44f)
        contactsRecycler.layoutManager = LinearLayoutManager(this)
        contactsRecycler.adapter = contactsAdapter
        chatRecycler.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        chatRecycler.adapter = msgAdapter

        tabAll.setOnClickListener { activeFilter = FilterTab.ALL; renderContacts() }
        tabUnread.setOnClickListener { activeFilter = FilterTab.UNREAD; renderContacts() }
        tabEncrypted.setOnClickListener { activeFilter = FilterTab.ENCRYPTED; renderContacts() }

        addContactBtn.setOnClickListener { showAddContactDialog() }
        settingsBtn.setOnClickListener { showSettingsDialog() }
        findViewById<View>(R.id.backBtn).setOnClickListener { showContactsScreen() }
        e2eeBtn.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Automatic E2EE Active")
                .setMessage("Your ID: @$myUserId\nMessages are encrypted automatically with ECDH P-256 + AES-256-GCM. Sender metadata is hidden on the wire.")
                .setPositiveButton("OK", null)
                .show()
        }
        findViewById<View>(R.id.syncBtn).setOnClickListener { burstSync() }
        sendBtn.setOnClickListener { sendMessage() }
        sendBtn.setOnLongClickListener {
            showSecretCodeSendDialog()
            true
        }
        findViewById<View>(R.id.starBtn).setOnClickListener { showStarredMessagesDialog() }
        findViewById<View>(R.id.clearChatBtn).setOnClickListener { showChatOptionsDialog() }
        findViewById<View>(R.id.micBtn).setOnClickListener {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak message (offline supported)")
            }
            try {
                speechLauncher.launch(intent)
            } catch (_: Exception) {
                netLabel.text = "Voice input unavailable on this device"
            }
        }
        msgInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val txt = s?.toString() ?: ""
                if (currentRoomId.isNotEmpty()) db.saveDraft(currentRoomId, txt)
                updateMsgBudget(txt)
            }
        })
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                renderContacts(s?.toString() ?: "")
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (chatScreen.visibility == View.VISIBLE) {
                    showContactsScreen()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val splashScreen = findViewById<LinearLayout>(R.id.splashScreen)
        val splashLogo = findViewById<ImageView>(R.id.splashLogo)
        val splashTitle = findViewById<TextView>(R.id.splashTitle)
        splashLogo.scaleX = 0.6f
        splashLogo.scaleY = 0.6f
        splashLogo.alpha = 0f
        splashTitle.alpha = 0f

        splashLogo.animate()
            .scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(550)
            .setInterpolator(OvershootInterpolator(1.3f))
            .start()
        splashTitle.animate()
            .alpha(1f)
            .setStartDelay(200)
            .setDuration(400)
            .start()

        splashScreen.postDelayed({
            splashScreen.animate()
                .alpha(0f)
                .setDuration(250)
                .withEndAction {
                    splashScreen.visibility = View.GONE
                    showMandatoryAuthDialog()
                }
                .start()
        }, 1250)
    }

    override fun onDestroy() {
        super.onDestroy()
        sseStopped = true
        inboxStopped = true
        netCallback?.let { cb ->
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
        }
        ioExec.shutdownNow()
        sseExec.shutdownNow()
        inboxExec.shutdownNow()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("meeragram_msg", "Messages", NotificationManager.IMPORTANCE_DEFAULT)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun showLocalNotification(title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val n = NotificationCompat.Builder(this, "meeragram_msg")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() and 0x7FFF).toInt(), n)
    }

    private fun showMandatoryAuthDialog() {
        val existing = db.getAuth()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val passEt = EditText(this).apply {
            hint = "Mandatory Password / PIN (min 4 chars)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val errTv = TextView(this).apply { setTextColor(Color.parseColor("#DC2626")); textSize = 12f }
        layout.addView(passEt)
        layout.addView(errTv)

        val dlgBuilder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Create Offline Secure ID" else "Unlock @${existing.userId}")
            .setMessage(
                if (existing == null)
                    "Your unique 6-char ID is auto-generated offline (ECDH P-256). Set a mandatory PIN/Password."
                else
                    "Enter your mandatory Password / PIN to unlock."
            )
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton(if (existing == null) "Generate ID & Enter" else "Unlock", null)

        if (existing != null && BiometricHelper.isAvailable(this) && BiometricHelper.isEnrolled(this)) {
            dlgBuilder.setNeutralButton("Biometric Unlock", null)
        }
        val dlg = dlgBuilder.create()

        dlg.setOnShowListener {
            if (existing != null && BiometricHelper.isAvailable(this) && BiometricHelper.isEnrolled(this)) {
                dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                    BiometricHelper.unlock(
                        this,
                        onSuccess = { privB64 ->
                            unlockedPrivPkcs8 = privB64
                            myUserId = existing.userId
                            myPubKeyB64 = existing.pubKeyB64
                            myPrivateKey = CryptoHelper.importPrivateKeyB64(privB64)
                            failedAttempts = 0
                            dlg.dismiss()
                            onUnlocked()
                        },
                        onError = { msg -> errTv.text = msg }
                    )
                }
            }
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pass = passEt.text.toString()
                if (existing == null) {
                    if (pass.length < 4) {
                        errTv.text = "Password / PIN must be at least 4 characters"
                        return@setOnClickListener
                    }
                    val id = CryptoHelper.generateIdentityKeyPair()
                    val salt = CryptoHelper.randomBytes(16)
                    val wrapKey = CryptoHelper.deriveWrapKey(pass, salt)
                    val cipherWithIv = CryptoHelper.encryptPayload(wrapKey, id.privPkcs8B64.toByteArray(Charsets.UTF_8), "auth", id.userId)
                    val iv = cipherWithIv.copyOfRange(0, 12)
                    val cipher = cipherWithIv.copyOfRange(12, cipherWithIv.size)
                    db.saveAuth(ChatDb.AuthRecord(id.userId, id.pubKeyB64, salt, iv, cipher))
                    unlockedPrivPkcs8 = id.privPkcs8B64
                    myUserId = id.userId
                    myPubKeyB64 = id.pubKeyB64
                    myPrivateKey = id.privateKey
                    dlg.dismiss()
                    onUnlocked()
                } else {
                    if (System.currentTimeMillis() < lockedUntil) {
                        errTv.text = "Too many attempts. Wait ${(lockedUntil - System.currentTimeMillis()) / 1000}s"
                        return@setOnClickListener
                    }
                    try {
                        val wrapKey = CryptoHelper.deriveWrapKey(pass, existing.salt)
                        val combined = existing.iv + existing.cipher
                        val plain = CryptoHelper.decryptPayload(wrapKey, combined, "auth", existing.userId)
                        val privB64 = plain.toString(Charsets.UTF_8)
                        unlockedPrivPkcs8 = privB64
                        myUserId = existing.userId
                        myPubKeyB64 = existing.pubKeyB64
                        myPrivateKey = CryptoHelper.importPrivateKeyB64(privB64)
                        failedAttempts = 0
                        dlg.dismiss()
                        onUnlocked()
                    } catch (_: Exception) {
                        failedAttempts += 1
                        if (failedAttempts >= 5) {
                            lockedUntil = System.currentTimeMillis() + 30_000L
                            failedAttempts = 0
                        }
                        errTv.text = "Wrong Password / PIN"
                    }
                }
            }
        }
        dlg.show()
    }

    private fun onUnlocked() {
        renderContacts()
        ioExec.execute {
            if (!simOffline) {
                try { RelayClient.registerUser(relayUrl, myUserId, myPubKeyB64) } catch (_: Exception) {}
            }
        }
        startInboxLoop()
    }

    private fun pillDrawable(hex: String, radius: Float, elevated: Boolean = false): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.parseColor(hex))
            if (elevated) setStroke(1, Color.parseColor(currentTheme.stroke))
        }
    }

    private fun applyTheme() {
        val t = currentTheme
        window.statusBarColor = Color.parseColor(t.bg)
        window.navigationBarColor = Color.parseColor(t.chatBg)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = t.lightBars
            isAppearanceLightNavigationBars = t.lightBars
        }
        contactsScreen.setBackgroundColor(Color.parseColor(t.bg))
        chatScreen.setBackgroundColor(Color.parseColor(t.chatBg))
        chatsTitle.setTextColor(Color.parseColor(t.text))
        chatHeader.setBackgroundColor(Color.parseColor(t.surface))
        composerBar.setBackgroundColor(Color.parseColor(t.surface))
        msgBudgetLabel.setBackgroundColor(Color.parseColor(t.surface))
        replyBar.setBackgroundColor(Color.parseColor(t.bg))
        replyPreview.setTextColor(Color.parseColor(t.subtext))

        val addContactBtn = findViewById<ImageView>(R.id.addContactBtn)
        val settingsBtn = findViewById<ImageView>(R.id.settingsBtn)
        addContactBtn.background = pillDrawable(t.surface, 100f, elevated = true)
        addContactBtn.setColorFilter(Color.parseColor(t.text))
        settingsBtn.background = pillDrawable(t.surface, 100f, elevated = true)
        settingsBtn.setColorFilter(Color.parseColor(t.text))

        searchInput.background = pillDrawable(t.surface, 36f, elevated = true)
        searchInput.setTextColor(Color.parseColor(t.text))
        searchInput.setHintTextColor(Color.parseColor(t.subtext))
        searchInput.compoundDrawablesRelative.firstOrNull()?.setTint(Color.parseColor(t.subtext))

        msgInput.background = pillDrawable(t.bg, 56f, elevated = true)
        msgInput.setTextColor(Color.parseColor(t.text))
        msgInput.setHintTextColor(Color.parseColor(t.subtext))

        findViewById<ImageView>(R.id.backBtn).setColorFilter(Color.parseColor(t.accent))
        e2eeBtn.setColorFilter(Color.parseColor(t.accent))
        findViewById<ImageView>(R.id.starBtn).setColorFilter(Color.parseColor(t.accentWarm))
        findViewById<ImageView>(R.id.clearChatBtn).setColorFilter(Color.parseColor(t.subtext))
        findViewById<ImageView>(R.id.syncBtn).setColorFilter(Color.parseColor(t.accent))
        findViewById<ImageView>(R.id.micBtn).setColorFilter(Color.parseColor(t.subtext))
        findViewById<ImageView>(R.id.replyCancelBtn).setColorFilter(Color.parseColor(t.subtext))
        findViewById<ImageView>(R.id.sendBtn).apply {
            background = pillDrawable(t.accent, 100f)
            setColorFilter(Color.WHITE)
        }

        tabBar.background = pillDrawable(t.surfaceAlt, 32f)
        homeStatusLabel.setTextColor(Color.parseColor(t.subtext))
        contactsEmpty.setTextColor(Color.parseColor(t.subtext))
        chatTitle.setTextColor(Color.parseColor(t.text))
        chatEmpty.setTextColor(Color.parseColor(t.subtext))
        scrollDownBtn.background = pillDrawable(t.surface, 100f, elevated = true)
        scrollDownBtn.setColorFilter(Color.parseColor(t.text))

        renderContacts()
        updateMsgBudget(msgInput.text?.toString() ?: "")
        if (currentRoomId.isNotEmpty()) renderMessages()
    }

    private fun updateMsgBudget(text: String) {
        val maxNormal = 2800
        val normalLeft = (maxNormal - text.length).coerceAtLeast(0)
        val senderLen = myUserId.ifEmpty { "000000" }.toByteArray(Charsets.UTF_8).size
        val smsChars = SecretCode.estimateEncodedLength(text, senderLen)
        val smsLeft = 160 - smsChars
        val smsPart = if (smsLeft >= 0) "$smsLeft left (1 SMS)" else "${(smsChars + 159) / 160} SMS ($smsChars chars)"
        msgBudgetLabel.text = when {
            simOffline || isNetworkOffline -> "Offline • 1-SMS: $smsPart (tap for Offline SMS / MG1)"
            activeConnMode == ConnMode.SUPER_LOW -> "Super Low (Max Binary) • $normalLeft left • 1-SMS: $smsPart"
            activeConnMode == ConnMode.LOW -> "Low Data (Compressed) • $normalLeft left • 1-SMS: $smsPart"
            else -> "$normalLeft left • Secret/SMS: $smsPart"
        }
        val colorHex = when {
            normalLeft <= 100 -> "#EF4444"
            smsLeft < 0 -> "#F59E0B"
            else -> currentTheme.subtext
        }
        msgBudgetLabel.setTextColor(Color.parseColor(colorHex))
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        autoLinkMode = evaluateCapabilities(cm.getNetworkCapabilities(cm.activeNetwork))
        recomputeConnMode(restartStreams = false)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                consecutiveSyncFails = 0
                autoLinkMode = evaluateCapabilities(cm.getNetworkCapabilities(network))
                runOnUiThread { recomputeConnMode(restartStreams = true) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                autoLinkMode = evaluateCapabilities(caps)
                runOnUiThread { recomputeConnMode(restartStreams = true) }
            }

            override fun onLost(network: Network) {
                autoLinkMode = evaluateCapabilities(cm.getNetworkCapabilities(cm.activeNetwork))
                runOnUiThread { recomputeConnMode(restartStreams = true) }
            }
        }
        netCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Exception) {}
    }

    private fun evaluateCapabilities(caps: NetworkCapabilities?): ConnMode {
        val offline = simOffline || caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        isNetworkOffline = offline
        if (offline) return ConnMode.SUPER_LOW
        if (caps!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.linkDownstreamBandwidthKbps >= 1500) {
            return ConnMode.NORMAL
        }
        if (caps.linkDownstreamBandwidthKbps in 1..349) {
            return ConnMode.SUPER_LOW
        }
        return ConnMode.LOW
    }

    private fun recomputeConnMode(restartStreams: Boolean = true) {
        val next = when (connPolicy) {
            ConnPolicy.AUTO -> if (simOffline || isNetworkOffline) ConnMode.SUPER_LOW else autoLinkMode
            ConnPolicy.NORMAL -> ConnMode.NORMAL
            ConnPolicy.LOW -> ConnMode.LOW
            ConnPolicy.SUPER_LOW -> ConnMode.SUPER_LOW
        }
        val changed = next != activeConnMode
        activeConnMode = next
        val prefix = if (connPolicy == ConnPolicy.AUTO) "Auto" else "Manual"
        if (simOffline || isNetworkOffline) {
            netLabel.text = "Offline • Use SMS/MG1 ▾"
            netLabel.setTextColor(Color.parseColor("#EF4444"))
        } else {
            netLabel.text = "$prefix • ${next.label} ▾"
            netLabel.setTextColor(Color.parseColor(next.colorHex))
        }
        updateMsgBudget(msgInput.text?.toString() ?: "")

        if (restartStreams && changed) {
            when (next) {
                ConnMode.NORMAL -> {
                    startInboxLoop()
                    if (currentRoomId.isNotEmpty() && chatScreen.visibility == View.VISIBLE) {
                        startSseLoop()
                        burstSync()
                    }
                }
                ConnMode.LOW -> {
                    inboxStopped = true
                    if (currentRoomId.isNotEmpty() && chatScreen.visibility == View.VISIBLE) {
                        startSseLoop()
                    }
                }
                ConnMode.SUPER_LOW -> {
                    sseStopped = true
                    inboxStopped = true
                }
            }
        }
    }

    private fun showConnModeDialog() {
        val policies = ConnPolicy.values()
        val labels = policies.map { p ->
            val mark = if (p == connPolicy) "✓ " else ""
            "$mark${p.label}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Connectivity Mode (Current: ${activeConnMode.label})")
            .setItems(labels) { _, idx ->
                connPolicy = policies[idx]
                getSharedPreferences("meeragram_prefs", MODE_PRIVATE).edit()
                    .putString("conn_policy", connPolicy.id)
                    .apply()
                if (connPolicy == ConnPolicy.AUTO) {
                    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    autoLinkMode = evaluateCapabilities(cm?.getNetworkCapabilities(cm.activeNetwork))
                }
                recomputeConnMode(restartStreams = true)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun avatarColor(name: String): String {
        val palette = arrayOf("#0F766E", "#115E59", "#334155", "#B45309", "#1E3A5F", "#475569")
        return palette[(name.hashCode() and 0x7FFFFFFF) % palette.size]
    }

    private fun dmRoomFor(a: String, b: String): String {
        val pair = listOf(a.lowercase(), b.lowercase()).sorted()
        return "dm:${pair[0]}:${pair[1]}"
    }

    private fun showContactsScreen() {
        sseStopped = true
        chatScreen.visibility = View.GONE
        contactsScreen.visibility = View.VISIBLE
        renderContacts()
    }

    private fun shareMyId() {
        if (myUserId.isEmpty()) return
        val shareText = "Message me on meeragram! My ID: $myUserId"
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("meeragram ID", myUserId))
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        startActivity(Intent.createChooser(intent, "Share My meeragram ID"))
    }

    private fun openContact(c: ChatDb.Contact) {
        db.purgeExpiredMessages()
        currentRoomId = c.roomId
        currentPeerHandle = c.peerHandle
        currentPeerPubKey = c.peerPubKey
        lastSeenSeq = db.getMaxSeq(c.roomId)
        db.clearUnread(c.roomId)

        chatTitle.text = "@${c.name}"
        chatAvatar.text = c.name.take(1).uppercase(Locale.getDefault())
        chatAvatar.background = pillDrawable(avatarColor(c.name), 100f)
        msgInput.setText(db.getDraft(c.roomId))
        msgInput.setSelection(msgInput.text.length)
        updateMsgBudget(msgInput.text.toString())

        contactsScreen.visibility = View.GONE
        chatScreen.visibility = View.VISIBLE
        renderMessages()
        burstSync()
        startSseLoop()
    }

    private fun renderContacts(query: String = searchInput.text.toString()) {
        val t = currentTheme
        tabAll.background = if (activeFilter == FilterTab.ALL) pillDrawable(t.surface, 36f) else null
        tabAll.setTextColor(Color.parseColor(if (activeFilter == FilterTab.ALL) t.text else t.subtext))
        tabUnread.background = if (activeFilter == FilterTab.UNREAD) pillDrawable(t.surface, 36f) else null
        tabUnread.setTextColor(Color.parseColor(if (activeFilter == FilterTab.UNREAD) t.text else t.subtext))
        tabEncrypted.background = if (activeFilter == FilterTab.ENCRYPTED) pillDrawable(t.surface, 36f) else null
        tabEncrypted.setTextColor(Color.parseColor(if (activeFilter == FilterTab.ENCRYPTED) t.text else t.subtext))

        val all = db.getContacts()
        val totalUnread = all.sumOf { it.unreadCount }
        tabUnread.text = if (totalUnread > 0) "Unread ($totalUnread)" else "Unread"

        val q = query.trim().lowercase()
        val msgHitRooms = if (q.isNotEmpty()) db.searchMessages(q).map { it.roomId }.toSet() else emptySet()
        val filtered = all.filter { c ->
            val tabOk = if (activeFilter == FilterTab.UNREAD) c.unreadCount > 0 else true
            val searchOk = q.isEmpty() || c.name.lowercase().contains(q) || msgHitRooms.contains(c.roomId)
            tabOk && searchOk
        }
        contactsAdapter.submit(filtered, currentRoomId)
        contactsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        homeStatusLabel.text = if (q.isNotEmpty()) {
            "Offline search: ${filtered.size} chat(s) matched"
        } else {
            "My ID: @$myUserId • Tap to share"
        }
    }

    private fun showAddContactDialog() {
        val peerEt = EditText(this).apply { hint = "Friend's 6-char ID (yours: $myUserId)" }
        val nickEt = EditText(this).apply { hint = "Nickname (optional, stored locally)" }
        val statusTv = TextView(this).apply { textSize = 12f; text = "Loading online IDs..." }
        val qrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val scanQrBtn = Button(this).apply {
            text = "Scan QR Code"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val myQrBtn = Button(this).apply {
            text = "My QR Code"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showMyQrDialog() }
        }
        qrRow.addView(scanQrBtn)
        qrRow.addView(myQrBtn)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(qrRow)
            addView(peerEt)
            addView(nickEt)
            addView(statusTv)
        }
        ioExec.execute {
            val users = try { RelayClient.fetchUsers(relayUrl).filter { it != myUserId } } catch (_: Exception) { emptyList() }
            runOnUiThread {
                statusTv.text = if (users.isEmpty()) "Enter friend's 6-char ID or scan QR offline" else "Online: ${users.take(6).joinToString(", ")}"
            }
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("New Encrypted Chat")
            .setView(layout)
            .setPositiveButton("Start Chat") { _, _ ->
                val peer = peerEt.text.toString().trim().lowercase()
                val nick = nickEt.text.toString().trim().ifEmpty { peer }
                if (peer.isEmpty() || peer == myUserId) return@setPositiveButton
                ioExec.execute {
                    val pubKey = try { RelayClient.fetchPubKey(relayUrl, peer) } catch (_: Exception) { "" }
                    runOnUiThread {
                        if (pubKey.isEmpty()) {
                            homeStatusLabel.text = "Could not fetch public key for @$peer"
                        } else {
                            val roomId = dmRoomFor(myUserId, peer)
                            val c = ChatDb.Contact(roomId, nick, peer, pubKey, 0)
                            db.saveContact(c)
                            openContact(c)
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        scanQrBtn.setOnClickListener {
            dlg.dismiss()
            launchQrScanner()
        }
        dlg.show()
    }

    private fun launchQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            qrScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun handleScannedQr(raw: String) {
        val uri = try { Uri.parse(raw) } catch (_: Exception) { null } ?: return
        val peer = uri.getQueryParameter("id")?.trim()?.lowercase() ?: ""
        val pubKey = uri.getQueryParameter("pub")?.trim() ?: ""
        if (peer.isEmpty() || pubKey.isEmpty() || peer == myUserId) {
            homeStatusLabel.text = "Invalid meeragram QR code"
            return
        }
        val roomId = dmRoomFor(myUserId, peer)
        val existing = db.getContacts(includeBlocked = true).find { it.roomId == roomId }
        val contact = ChatDb.Contact(roomId, existing?.name ?: peer, peer, pubKey, existing?.unreadCount ?: 0, existing?.muted ?: false, false, existing?.ttlSeconds ?: 0L)
        db.saveContact(contact)
        homeStatusLabel.text = "Paired @$peer offline via QR"
        openContact(contact)
    }

    private fun showMyQrDialog() {
        if (myUserId.isEmpty() || myPubKeyB64.isEmpty()) return
        val payload = "meeragram://pair?id=${URLEncoder.encode(myUserId, "UTF-8")}&pub=${URLEncoder.encode(myPubKeyB64, "UTF-8")}"
        val size = 512
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            setPadding(36, 36, 36, 16)
        }
        val tv = TextView(this).apply {
            text = "My ID: @$myUserId\nScan with another meeragram phone — 100% offline"
            gravity = Gravity.CENTER
            setPadding(24, 0, 24, 24)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(img)
            addView(tv)
        }
        AlertDialog.Builder(this)
            .setTitle("My Offline Pairing QR")
            .setView(box)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showStarredMessagesDialog() {
        if (currentRoomId.isEmpty()) return
        val starred = db.getStarredMessages(currentRoomId)
        if (starred.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Starred Messages")
                .setMessage("No starred messages in this chat yet.\nLong-press any message to star it.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val items = starred.map { m ->
            val who = if (m.sender == myUserId) "You" else "@${m.sender}"
            "★ $who: ${m.text.replace("\n", " ").take(80)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Starred Messages (${starred.size})")
            .setItems(items) { _, idx ->
                val target = starred[idx]
                AlertDialog.Builder(this)
                    .setTitle("Starred Message")
                    .setMessage(target.text)
                    .setPositiveButton("Copy") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("message", target.text))
                    }
                    .setNeutralButton("Unstar") { _, _ ->
                        db.setMessageStarred(target.localKey, false)
                        renderMessages()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showChatOptionsDialog() {
        if (currentRoomId.isEmpty()) return
        val contact = db.getContacts(includeBlocked = true).find { it.roomId == currentRoomId }
        val ttlLabel = when (contact?.ttlSeconds ?: 0L) {
            86_400L -> "24 Hours"
            604_800L -> "7 Days"
            else -> "Off"
        }
        AlertDialog.Builder(this)
            .setTitle("Chat Options")
            .setItems(arrayOf(
                "Send as Secret Code / SMS (MG1:)",
                "Decode Secret Code (MG1:)",
                "Disappearing Messages: $ttlLabel",
                "Clear Chat History"
            )) { _, which ->
                when (which) {
                    0 -> showSecretCodeSendDialog()
                    1 -> showSecretCodeDecodeDialog()
                    2 -> {
                        val labels = arrayOf("Off", "24 Hours", "7 Days")
                        val values = longArrayOf(0L, 86_400L, 604_800L)
                        AlertDialog.Builder(this)
                            .setTitle("Local Disappearing Timer")
                            .setItems(labels) { _, idx ->
                                db.setContactTtl(currentRoomId, values[idx])
                                db.purgeExpiredMessages()
                                renderMessages()
                            }
                            .show()
                    }
                    3 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Clear Chat?")
                            .setMessage("Delete all local messages in this chat?")
                            .setPositiveButton("Clear") { _, _ ->
                                db.clearRoomMessages(currentRoomId)
                                renderMessages()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSecretCodeSendDialog() {
        if (currentRoomId.isEmpty() || currentPeerPubKey.isEmpty()) return
        val rawText = msgInput.text.toString().trim()
        if (rawText.isEmpty()) {
            netLabel.text = "Type a message first to encode as MG1:"
            return
        }
        val sharedKey = getSharedKey(currentRoomId, currentPeerPubKey) ?: return
        val code = try {
            SecretCode.encodeMessage(sharedKey, currentRoomId, myUserId, rawText)
        } catch (_: Exception) {
            netLabel.text = "Could not encode message"
            return
        }
        val smsCount = (code.length + 159) / 160
        AlertDialog.Builder(this)
            .setTitle("Secret Code (${code.length}/160 chars • $smsCount SMS)")
            .setMessage(code)
            .setPositiveButton("Send via SMS") { _, _ ->
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")).apply {
                    putExtra("sms_body", code)
                }
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("MG1 Secret Code", code))
                    netLabel.text = "No SMS app found — code copied"
                }
            }
            .setNeutralButton("Copy Code") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("MG1 Secret Code", code))
                netLabel.text = "Secret code copied"
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSecretCodeDecodeDialog() {
        if (currentRoomId.isEmpty() || currentPeerPubKey.isEmpty()) return
        val et = EditText(this).apply { hint = "Paste MG1:... secret code here" }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
        if (clip.startsWith("MG1:")) et.setText(clip)

        AlertDialog.Builder(this)
            .setTitle("Decode Secret Code")
            .setView(et)
            .setPositiveButton("Decode") { _, _ ->
                val raw = et.text.toString().trim()
                val sharedKey = getSharedKey(currentRoomId, currentPeerPubKey) ?: return@setPositiveButton
                try {
                    val decoded = SecretCode.decodeMessage(sharedKey, currentRoomId, raw)
                    AlertDialog.Builder(this)
                        .setTitle("From @${decoded.sender}")
                        .setMessage(decoded.text)
                        .setPositiveButton("Save to Chat") { _, _ ->
                            val cid = rng.nextInt().toLong() and 0xFFFFFFFFL
                            db.saveMessage(
                                ChatDb.ChatMessage(
                                    "$currentRoomId-sms-$cid",
                                    currentRoomId,
                                    cid,
                                    0,
                                    decoded.sender,
                                    decoded.text,
                                    System.currentTimeMillis()
                                )
                            )
                            renderMessages()
                        }
                        .setNeutralButton("Copy") { _, _ ->
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("message", decoded.text))
                        }
                        .setNegativeButton("Close", null)
                        .show()
                } catch (_: Exception) {
                    AlertDialog.Builder(this)
                        .setTitle("Decode Failed")
                        .setMessage("Could not verify or decrypt this MG1 code for this chat.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val idTv = TextView(this).apply { text = "My Unique ID: @$myUserId"; textSize = 14f }
        val relayEt = EditText(this).apply { setText(relayUrl); hint = "Relay URL (e.g. http://192.168.0.113:3777)" }
        val offlineCb = CheckBox(this).apply { text = "Offline Mode"; isChecked = simOffline }
        layout.addView(idTv)
        layout.addView(relayEt)
        layout.addView(offlineCb)
        val qrBtn = Button(this).apply {
            text = "My Offline Pairing QR"
            setOnClickListener { showMyQrDialog() }
        }
        layout.addView(qrBtn)
        val themeBtn = Button(this).apply {
            text = "Theme: ${currentTheme.label}"
            setOnClickListener {
                val themes = arrayOf(themeLight, themeDark, themeAmoled)
                val labels = themes.map { it.label }.toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Choose Theme")
                    .setItems(labels) { _, idx ->
                        currentTheme = themes[idx]
                        getSharedPreferences("meeragram_prefs", MODE_PRIVATE).edit()
                            .putString("theme_mode", currentTheme.id)
                            .apply()
                        text = "Theme: ${currentTheme.label}"
                        applyTheme()
                    }
                    .show()
            }
        }
        layout.addView(themeBtn)
        val connBtn = Button(this).apply {
            text = "Connectivity: ${connPolicy.label}"
            setOnClickListener { showConnModeDialog() }
        }
        layout.addView(connBtn)
        if (BiometricHelper.isAvailable(this) && unlockedPrivPkcs8.isNotEmpty()) {
            val bioBtn = Button(this).apply {
                text = if (BiometricHelper.isEnrolled(this@MainActivity)) "Re-bind Biometric Unlock" else "Enable Biometric Unlock"
                setOnClickListener {
                    BiometricHelper.enroll(
                        this@MainActivity,
                        unlockedPrivPkcs8,
                        onSuccess = { homeStatusLabel.text = "Biometric unlock enabled" },
                        onError = { msg -> homeStatusLabel.text = msg }
                    )
                }
            }
            layout.addView(bioBtn)
        }
        val blockedList = db.getContacts(includeBlocked = true).filter { it.blocked }
        if (blockedList.isNotEmpty()) {
            val blockedBtn = Button(this).apply {
                text = "Blocked Contacts (${blockedList.size}) • Tap to Unblock"
                setOnClickListener {
                    val names = blockedList.map { "${it.name} (@${it.peerHandle})" }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Tap Contact to Unblock")
                        .setItems(names) { _, idx ->
                            db.setContactBlocked(blockedList[idx].roomId, false)
                            renderContacts()
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
            layout.addView(blockedBtn)
        }

        AlertDialog.Builder(this)
            .setTitle("Profile & Settings")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                relayUrl = relayEt.text.toString().trim().trimEnd('/').ifEmpty { "http://10.0.2.2:3777" }
                simOffline = offlineCb.isChecked
                getSharedPreferences("meeragram_prefs", MODE_PRIVATE).edit().putString("relay_url", relayUrl).apply()
                recomputeConnMode(restartStreams = true)
                renderContacts()
                ioExec.execute {
                    if (!simOffline) {
                        try { RelayClient.registerUser(relayUrl, myUserId, myPubKeyB64) } catch (_: Exception) {}
                    }
                }
                startInboxLoop()
            }
            .setNeutralButton("Lock App") { _, _ ->
                myPrivateKey = null
                sharedKeyCache.clear()
                sseStopped = true
                inboxStopped = true
                showMandatoryAuthDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getSharedKey(roomId: String, peerPubB64: String): SecretKey? {
        val priv = myPrivateKey ?: return null
        if (peerPubB64.isEmpty()) return null
        val key = "$roomId\u0000$peerPubB64"
        return sharedKeyCache.getOrPut(key) {
            val pub = CryptoHelper.importPublicKeyB64(peerPubB64)
            CryptoHelper.deriveEcdhSharedKey(priv, pub, roomId)
        }
    }

    private fun renderMessages() {
        val msgs = db.getMessages(currentRoomId)
        val pending = db.getOutboxIds()
        msgAdapter.submit(msgs, pending, myUserId)
        chatEmpty.visibility = if (msgs.isEmpty()) View.VISIBLE else View.GONE
        if (msgs.isNotEmpty()) chatRecycler.scrollToPosition(msgs.size - 1)
    }

    private fun sendMessage() {
        val rawText = msgInput.text.toString().trim()
        if (rawText.isEmpty() || currentRoomId.isEmpty() || currentPeerPubKey.isEmpty()) return
        val text = if (!replyingSnippet.isNullOrEmpty()) "> $replyingSnippet\n$rawText" else rawText
        replyingSnippet = null
        replyBar.visibility = View.GONE
        val roomId = currentRoomId
        val peerPub = currentPeerPubKey
        val clientMsgId = rng.nextInt().toLong() and 0xFFFFFFFFL
        msgInput.setText("")
        db.saveDraft(roomId, "")

        val isOfflineNow = simOffline || isNetworkOffline
        ioExec.execute {
            try {
                val sharedKey = getSharedKey(roomId, peerPub) ?: return@execute
                val sBytes = myUserId.toByteArray(Charsets.UTF_8)
                val rawUtf8 = text.toByteArray(Charsets.UTF_8)
                val (isCompressed, tBytes) = when (activeConnMode) {
                    ConnMode.NORMAL -> Pair(false, rawUtf8)
                    ConnMode.LOW -> {
                        val compressed = MicroPacket.compressText(text)
                        if (compressed.size < rawUtf8.size) Pair(true, compressed) else Pair(false, rawUtf8)
                    }
                    ConnMode.SUPER_LOW -> MicroPacket.compressMax(text)
                }
                val plain = ByteArray(1 + sBytes.size + tBytes.size).apply {
                    this[0] = (sBytes.size and 0xFF).toByte()
                    System.arraycopy(sBytes, 0, this, 1, sBytes.size)
                    System.arraycopy(tBytes, 0, this, 1 + sBytes.size, tBytes.size)
                }
                val cipher = CryptoHelper.encryptPayload(sharedKey, plain, roomId, "a")
                val frame = MicroPacket.encodeFrame(
                    roomId = roomId, seqId = 0, clientMsgId = clientMsgId,
                    sender = "a", encrypted = true, isCompressed = isCompressed, ciphertext = cipher
                )
                db.enqueueOutbox(clientMsgId, roomId, frame)
                OutboxSyncJobService.schedule(this@MainActivity)
                db.saveMessage(
                    ChatDb.ChatMessage("$roomId-$myUserId-$clientMsgId", roomId, clientMsgId, 0, myUserId, text, System.currentTimeMillis())
                )
                runOnUiThread {
                    renderMessages()
                    if (isOfflineNow) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Offline — Queued in Outbox")
                            .setMessage("Your message will auto-send when internet returns.\n\nNeed to send it right now via an offline SMS app?")
                            .setPositiveButton("Send via Offline SMS (MG1:)") { _, _ ->
                                val code = SecretCode.encodeMessage(sharedKey, roomId, myUserId, text)
                                val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")).apply {
                                    putExtra("sms_body", code)
                                }
                                try {
                                    startActivity(smsIntent)
                                } catch (_: Exception) {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("MG1 Secret Code", code))
                                    netLabel.text = "No SMS app — MG1 code copied"
                                }
                            }
                            .setNegativeButton("Keep Queued", null)
                            .show()
                    }
                }
                burstSync()
            } catch (_: Exception) {
                runOnUiThread { netLabel.text = "Message too long" }
            }
        }
    }

    private fun syncRoomSync(roomId: String, peerPub: String, wakeupTo: String): Int {
        val outbox = db.getOutbox(roomId)
        val sinceSeq = if (roomId == currentRoomId) maxOf(lastSeenSeq, db.getMaxSeq(roomId)) else db.getMaxSeq(roomId)
        val reqBytes = MicroPacket.encodeSyncRequest(roomId, sinceSeq, outbox.map { it.frame })
        val resBytes = RelayClient.postSync(relayUrl, reqBytes, if (outbox.isNotEmpty()) wakeupTo else "")
        val res = MicroPacket.decodeSyncResponse(resBytes)
        if (roomId == currentRoomId && res.latestSeq > lastSeenSeq) lastSeenSeq = res.latestSeq
        for (o in outbox) db.deleteOutbox(o.clientMsgId)

        val sharedKey = getSharedKey(roomId, peerPub) ?: return 0
        var count = 0
        for (msg in res.frames) {
            if (!msg.encrypted) continue
            try {
                val plain = CryptoHelper.decryptPayload(sharedKey, msg.ciphertext!!, roomId, "a")
                val sLen = plain[0].toInt() and 0xFF
                val sender = plain.copyOfRange(1, 1 + sLen).toString(Charsets.UTF_8)
                val tSlice = plain.copyOfRange(1 + sLen, plain.size)
                val text = if (msg.isCompressed) MicroPacket.decompressSmart(tSlice) else tSlice.toString(Charsets.UTF_8)
                val contact = db.getContacts(includeBlocked = true).find { it.roomId == roomId }
                if (contact?.blocked == true) continue
                val isNew = db.saveMessage(
                    ChatDb.ChatMessage("$roomId-$sender-${msg.clientMsgId}", roomId, msg.clientMsgId, msg.seqId, sender, text, System.currentTimeMillis() + msg.seqId)
                )
                if (isNew && sender != myUserId) {
                    count++
                    if ((chatScreen.visibility != View.VISIBLE || roomId != currentRoomId) && contact?.muted != true) {
                        val label = contact?.name ?: "@$sender"
                        showLocalNotification(label, text)
                    }
                }
            } catch (_: Exception) {}
        }
        return count
    }

    private fun burstSync() {
        if (simOffline || currentRoomId.isEmpty() || currentPeerPubKey.isEmpty()) return
        if (!syncing.compareAndSet(false, true)) {
            syncAgain = true
            return
        }
        ioExec.execute {
            try {
                do {
                    syncAgain = false
                    val roomId = currentRoomId
                    val peerPub = currentPeerPubKey
                    val peer = currentPeerHandle
                    if (roomId.isEmpty() || peerPub.isEmpty()) break
                    syncRoomSync(roomId, peerPub, peer)
                } while (syncAgain && !simOffline)
                consecutiveSyncFails = 0
                runOnUiThread {
                    if (connPolicy == ConnPolicy.AUTO) {
                        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                        autoLinkMode = evaluateCapabilities(cm?.getNetworkCapabilities(cm.activeNetwork))
                        recomputeConnMode(restartStreams = false)
                    } else {
                        recomputeConnMode(restartStreams = false)
                    }
                    renderMessages()
                }
            } catch (_: Exception) {
                consecutiveSyncFails++
                if (connPolicy == ConnPolicy.AUTO) {
                    autoLinkMode = if (consecutiveSyncFails >= 2) ConnMode.SUPER_LOW else ConnMode.LOW
                }
                runOnUiThread {
                    recomputeConnMode(restartStreams = true)
                }
            } finally {
                syncing.set(false)
            }
        }
    }

    private fun startSseLoop() {
        sseStopped = true
        if (activeConnMode == ConnMode.SUPER_LOW) return
        val roomId = currentRoomId
        val url = relayUrl
        if (roomId.isEmpty()) return
        sseExec.execute {
            sseStopped = false
            val baseBackoff = if (activeConnMode == ConnMode.LOW) 12000L else 3000L
            var backoffMs = baseBackoff
            while (!sseStopped && !simOffline && activeConnMode != ConnMode.SUPER_LOW) {
                var hadError = false
                val sseUrl = "${url.trimEnd('/')}/events?roomId=${URLEncoder.encode(roomId, "UTF-8")}"
                RelayClient.streamSse(sseUrl, { sseStopped || simOffline || activeConnMode == ConnMode.SUPER_LOW }, { ev, data ->
                    if (ev == "sync") {
                        backoffMs = baseBackoff
                        val remoteSeq = data.toIntOrNull() ?: 0
                        if (remoteSeq > lastSeenSeq) burstSync()
                    }
                }, { hadError = true })
                if (sseStopped || simOffline || activeConnMode == ConnMode.SUPER_LOW) break
                if (hadError) {
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    backoffMs = minOf(backoffMs * 2, 60000L)
                }
            }
        }
    }

    private fun startInboxLoop() {
        inboxStopped = true
        if (activeConnMode != ConnMode.NORMAL) return
        val handle = myUserId
        val url = relayUrl
        if (handle.isEmpty()) return
        inboxExec.execute {
            inboxStopped = false
            var backoffMs = 3000L
            while (!inboxStopped && !simOffline && activeConnMode == ConnMode.NORMAL) {
                var hadError = false
                val sseUrl = "${url.trimEnd('/')}/inbox-events?handle=${URLEncoder.encode(handle, "UTF-8")}"
                RelayClient.streamSse(sseUrl, { inboxStopped || simOffline || activeConnMode != ConnMode.NORMAL }, { ev, _ ->
                    backoffMs = 3000L
                    if (ev == "dm") {
                        for (c in db.getContacts()) {
                            if (c.roomId != currentRoomId && c.peerPubKey.isNotEmpty()) {
                                val added = try { syncRoomSync(c.roomId, c.peerPubKey, "") } catch (_: Exception) { 0 }
                                if (added > 0) db.incrementUnread(c.roomId, added)
                            }
                        }
                        runOnUiThread { renderContacts() }
                    }
                }, { hadError = true })
                if (inboxStopped || simOffline || activeConnMode != ConnMode.NORMAL) break
                if (hadError) {
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    backoffMs = minOf(backoffMs * 2, 60000L)
                }
            }
        }
    }

    private inner class ContactsAdapter : RecyclerView.Adapter<ContactsAdapter.VH>() {
        private var items: List<ChatDb.Contact> = emptyList()
        private var activeRoom: String = ""

        fun submit(list: List<ChatDb.Contact>, active: String) {
            items = list; activeRoom = active; notifyDataSetChanged()
        }

        inner class VH(val root: View) : RecyclerView.ViewHolder(root) {
            val rowRoot: LinearLayout = root.findViewById(R.id.contactRowRoot)
            val avatar: TextView = root.findViewById(R.id.contactAvatar)
            val name: TextView = root.findViewById(R.id.contactName)
            val time: TextView = root.findViewById(R.id.contactTime)
            val sub: TextView = root.findViewById(R.id.contactSub)
            val badge: TextView = root.findViewById(R.id.unreadBadge)
        }
        private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_contact, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            val t = currentTheme
            val selected = c.roomId == activeRoom
            holder.rowRoot.background = if (selected) pillDrawable(t.surface, 28f, elevated = true) else null
            holder.rowRoot.elevation = if (selected) 6f else 0f
            holder.avatar.text = c.name.take(1).uppercase(Locale.getDefault())
            holder.avatar.background = pillDrawable(avatarColor(c.name), 100f)
            holder.name.text = if (c.muted) "${c.name} (Muted)" else c.name
            holder.name.setTextColor(Color.parseColor(t.text))
            holder.sub.setTextColor(Color.parseColor(t.subtext))
            holder.time.setTextColor(Color.parseColor(t.subtext))

            val last = db.getLastMessage(c.roomId)
            if (last != null) {
                holder.sub.text = if (last.sender == myUserId) "You: ${last.text}" else last.text
                holder.time.text = timeFmt.format(Date(last.ts))
            } else {
                holder.sub.text = "@${c.peerHandle}"
                holder.time.text = ""
            }
            if (c.unreadCount > 0) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = if (c.unreadCount > 99) "99+" else c.unreadCount.toString()
                holder.badge.background = pillDrawable(t.accent, 36f)
            } else {
                holder.badge.visibility = View.GONE
            }
            holder.rowRoot.setOnClickListener { openContact(c) }
            holder.rowRoot.setOnLongClickListener {
                val opts = arrayOf(
                    "Rename Nickname",
                    if (c.muted) "Unmute Notifications" else "Mute Notifications",
                    "Block Contact",
                    "Delete Chat"
                )
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(c.name)
                    .setItems(opts) { _, which ->
                        when (which) {
                            0 -> {
                                val et = EditText(this@MainActivity).apply { setText(c.name) }
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("Rename Contact")
                                    .setView(et)
                                    .setPositiveButton("Save") { _, _ ->
                                        val n = et.text.toString().trim()
                                        if (n.isNotEmpty()) {
                                            db.renameContact(c.roomId, n)
                                            renderContacts()
                                        }
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                            1 -> { db.setContactMuted(c.roomId, !c.muted); renderContacts() }
                            2 -> { db.setContactBlocked(c.roomId, true); renderContacts() }
                            3 -> { db.deleteContact(c.roomId); renderContacts() }
                        }
                    }
                    .show()
                true
            }
        }
    }

    private inner class MessageAdapter(
        private val onDeleteMessage: (String) -> Unit,
        private val onReplyMessage: (String) -> Unit,
        private val onToggleStar: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<MessageAdapter.VH>() {
        private var items: List<ChatDb.ChatMessage> = emptyList()
        private var pendingIds: Set<Long> = emptySet()
        private var myId: String = ""
        private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        private val dayKeyFmt = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
        private val dateLabelFmt = SimpleDateFormat("MMM d", Locale.getDefault())

        fun submit(list: List<ChatDb.ChatMessage>, pending: Set<Long>, me: String) {
            items = list; pendingIds = pending; myId = me; notifyDataSetChanged()
        }

        inner class VH(val root: View) : RecyclerView.ViewHolder(root) {
            val dateHeader: TextView = root.findViewById(R.id.dateHeader)
            val bubble: LinearLayout = root.findViewById(R.id.msgBubble)
            val body: TextView = root.findViewById(R.id.msgBody)
            val meta: TextView = root.findViewById(R.id.msgMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = items[position]
            val t = currentTheme
            val curDay = dayKeyFmt.format(Date(m.ts))
            val prevDay = if (position > 0) dayKeyFmt.format(Date(items[position - 1].ts)) else ""
            if (curDay != prevDay) {
                val today = dayKeyFmt.format(Date())
                val yesterday = dayKeyFmt.format(Date(System.currentTimeMillis() - 86_400_000L))
                holder.dateHeader.text = when (curDay) {
                    today -> "Today"
                    yesterday -> "Yesterday"
                    else -> dateLabelFmt.format(Date(m.ts))
                }
                holder.dateHeader.setTextColor(Color.parseColor(t.subtext))
                holder.dateHeader.background = GradientDrawable().apply {
                    cornerRadius = 24f
                    setColor(Color.parseColor(t.surfaceAlt))
                }
                holder.dateHeader.visibility = View.VISIBLE
            } else {
                holder.dateHeader.visibility = View.GONE
            }

            val mine = m.sender == myId
            val timeStr = timeFmt.format(Date(m.ts))
            holder.body.text = m.text
            holder.body.setTextColor(Color.parseColor(if (mine) "#FFFFFF" else t.text))
            val receipt = if (pendingIds.contains(m.clientMsgId)) "..." else "✓"
            val starTag = if (m.starred) "Starred • " else ""
            holder.meta.text = if (mine) "$starTag$timeStr  $receipt" else "$starTag$timeStr"
            holder.meta.setTextColor(Color.parseColor(if (mine) "#CCFBF1" else t.subtext))
            (holder.bubble.layoutParams as LinearLayout.LayoutParams).gravity = if (mine) Gravity.END else Gravity.START
            holder.bubble.background = GradientDrawable().apply {
                cornerRadii = if (mine) {
                    floatArrayOf(46f, 46f, 46f, 46f, 12f, 12f, 46f, 46f)
                } else {
                    floatArrayOf(46f, 46f, 46f, 46f, 46f, 46f, 12f, 12f)
                }
                setColor(Color.parseColor(if (mine) t.bubbleMine else t.bubbleOther))
                if (!mine) setStroke(1, Color.parseColor(t.stroke))
            }
            holder.bubble.setOnLongClickListener {
                val ctx = holder.root.context
                val starOpt = if (m.starred) "Unstar Message" else "Star Message"
                AlertDialog.Builder(ctx)
                    .setItems(arrayOf("Reply", "Copy", starOpt, "Delete")) { _, which ->
                        when (which) {
                            0 -> onReplyMessage(m.text)
                            1 -> {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("message", m.text))
                            }
                            2 -> onToggleStar(m.localKey, !m.starred)
                            3 -> onDeleteMessage(m.localKey)
                        }
                    }
                    .show()
                true
            }
        }
    }
}
