package com.meeragram.app

import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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

    private lateinit var db: ChatDb
    private lateinit var contactsScreen: LinearLayout
    private lateinit var chatScreen: LinearLayout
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
    private lateinit var e2eeBtn: TextView
    private lateinit var msgInput: EditText
    private lateinit var chatRecycler: RecyclerView
    private lateinit var chatEmpty: TextView
    private lateinit var scrollDownBtn: TextView
    private lateinit var replyBar: LinearLayout
    private lateinit var replyPreview: TextView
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
        }
    )

    private val ioExec = Executors.newSingleThreadExecutor()
    private val sseExec = Executors.newSingleThreadExecutor()
    private val inboxExec = Executors.newSingleThreadExecutor()
    private val rng = SecureRandom()
    private val syncing = AtomicBoolean(false)
    private val sharedKeyCache = ConcurrentHashMap<String, SecretKey>()

    @Volatile private var simOffline = false
    @Volatile private var sseStopped = false
    @Volatile private var inboxStopped = false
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
        createNotificationChannel()

        contactsScreen = findViewById(R.id.contactsScreen)
        chatScreen = findViewById(R.id.chatScreen)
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

        val addContactBtn = findViewById<TextView>(R.id.addContactBtn)
        val settingsBtn = findViewById<TextView>(R.id.settingsBtn)
        val sendBtn = findViewById<TextView>(R.id.sendBtn)
        addContactBtn.background = pillDrawable("#FFFFFF", 100f, elevated = true)
        settingsBtn.background = pillDrawable("#FFFFFF", 100f, elevated = true)
        searchInput.background = pillDrawable("#FFFFFF", 48f, elevated = true)
        msgInput.background = pillDrawable("#EEF2F7", 48f)
        sendBtn.background = pillDrawable("#0A84FF", 100f)

        val prefs = getSharedPreferences("meeragram_prefs", MODE_PRIVATE)
        relayUrl = prefs.getString("relay_url", "http://10.0.2.2:3777") ?: "http://10.0.2.2:3777"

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
        findViewById<View>(R.id.clearChatBtn).setOnClickListener {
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
                if (currentRoomId.isNotEmpty()) db.saveDraft(currentRoomId, s?.toString() ?: "")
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
            dlgBuilder.setNeutralButton("👆 Biometric", null)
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
            if (elevated) setStroke(1, Color.parseColor("#E2E8F0"))
        }
    }

    private fun avatarColor(name: String): String {
        val palette = arrayOf("#E11D48", "#3B82F6", "#10B981", "#8B5CF6", "#F59E0B", "#06B6D4")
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
        currentRoomId = c.roomId
        currentPeerHandle = c.peerHandle
        currentPeerPubKey = c.peerPubKey
        lastSeenSeq = db.getMaxSeq(c.roomId)
        db.clearUnread(c.roomId)

        chatTitle.text = "@${c.name}"
        chatAvatar.text = c.name.take(1).uppercase(Locale.getDefault())
        chatAvatar.background = pillDrawable(avatarColor(c.name), 100f)
        e2eeBtn.text = "🔒"
        msgInput.setText(db.getDraft(c.roomId))
        msgInput.setSelection(msgInput.text.length)

        contactsScreen.visibility = View.GONE
        chatScreen.visibility = View.VISIBLE
        renderMessages()
        burstSync()
        startSseLoop()
    }

    private fun renderContacts(query: String = searchInput.text.toString()) {
        tabAll.background = if (activeFilter == FilterTab.ALL) pillDrawable("#FFFFFF", 36f) else null
        tabAll.setTextColor(Color.parseColor(if (activeFilter == FilterTab.ALL) "#0F172A" else "#64748B"))
        tabUnread.background = if (activeFilter == FilterTab.UNREAD) pillDrawable("#FFFFFF", 36f) else null
        tabUnread.setTextColor(Color.parseColor(if (activeFilter == FilterTab.UNREAD) "#0F172A" else "#64748B"))
        tabEncrypted.background = if (activeFilter == FilterTab.ENCRYPTED) pillDrawable("#FFFFFF", 36f) else null
        tabEncrypted.setTextColor(Color.parseColor(if (activeFilter == FilterTab.ENCRYPTED) "#0F172A" else "#64748B"))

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
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(peerEt)
            addView(nickEt)
            addView(statusTv)
        }
        ioExec.execute {
            val users = try { RelayClient.fetchUsers(relayUrl).filter { it != myUserId } } catch (_: Exception) { emptyList() }
            runOnUiThread {
                statusTv.text = if (users.isEmpty()) "Enter friend's 6-char ID" else "Online: ${users.take(6).joinToString(", ")}"
            }
        }

        AlertDialog.Builder(this)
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
        if (BiometricHelper.isAvailable(this) && unlockedPrivPkcs8.isNotEmpty()) {
            val bioBtn = Button(this).apply {
                text = if (BiometricHelper.isEnrolled(this@MainActivity)) "👆 Re-bind Biometric Unlock" else "👆 Enable Biometric Unlock"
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
                renderContacts()
                ioExec.execute {
                    if (!simOffline) {
                        try { RelayClient.registerUser(relayUrl, myUserId, myPubKeyB64) } catch (_: Exception) {}
                    }
                }
                startInboxLoop()
            }
            .setNeutralButton("🔒 Lock App") { _, _ ->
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

        ioExec.execute {
            try {
                val sharedKey = getSharedKey(roomId, peerPub) ?: return@execute
                val sBytes = myUserId.toByteArray(Charsets.UTF_8)
                val rawUtf8 = text.toByteArray(Charsets.UTF_8)
                val compressed = MicroPacket.compressText(text)
                val isCompressed = compressed.size < rawUtf8.size
                val tBytes = if (isCompressed) compressed else rawUtf8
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
                db.saveMessage(
                    ChatDb.ChatMessage("$roomId-$myUserId-$clientMsgId", roomId, clientMsgId, 0, myUserId, text, System.currentTimeMillis())
                )
                runOnUiThread { renderMessages() }
                burstSync()
            } catch (_: Exception) {
                runOnUiThread { netLabel.text = "Message too long" }
            }
        }
    }

    private fun syncRoomSync(roomId: String, peerPub: String, wakeupTo: String): Int {
        val outbox = db.getOutbox(roomId)
        val reqBytes = MicroPacket.encodeSyncRequest(roomId, lastSeenSeq, outbox.map { it.frame })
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
                val text = if (msg.isCompressed) MicroPacket.decompressText(tSlice) else tSlice.toString(Charsets.UTF_8)
                val contact = db.getContacts(includeBlocked = true).find { it.roomId == roomId }
                if (contact?.blocked == true) continue
                db.saveMessage(
                    ChatDb.ChatMessage("$roomId-$sender-${msg.clientMsgId}-${msg.seqId}", roomId, msg.clientMsgId, msg.seqId, sender, text, System.currentTimeMillis() + msg.seqId)
                )
                count++
                if ((chatScreen.visibility != View.VISIBLE || roomId != currentRoomId) && sender != myUserId && contact?.muted != true) {
                    val label = contact?.name ?: "@$sender"
                    showLocalNotification(label, text)
                }
            } catch (_: Exception) {}
        }
        return count
    }

    private fun burstSync() {
        if (simOffline || currentRoomId.isEmpty() || currentPeerPubKey.isEmpty()) return
        if (!syncing.compareAndSet(false, true)) return
        val roomId = currentRoomId
        val peerPub = currentPeerPubKey
        val peer = currentPeerHandle
        ioExec.execute {
            try {
                syncRoomSync(roomId, peerPub, peer)
                runOnUiThread { netLabel.text = "Online"; renderMessages() }
            } catch (_: Exception) {
                runOnUiThread { netLabel.text = "Reconnecting…" }
            } finally {
                syncing.set(false)
            }
        }
    }

    private fun startSseLoop() {
        sseStopped = true
        val roomId = currentRoomId
        val url = relayUrl
        if (roomId.isEmpty()) return
        sseExec.execute {
            sseStopped = false
            var backoffMs = 3000L
            while (!sseStopped && !simOffline) {
                var hadError = false
                val sseUrl = "${url.trimEnd('/')}/events?roomId=${URLEncoder.encode(roomId, "UTF-8")}"
                RelayClient.streamSse(sseUrl, { sseStopped || simOffline }, { ev, data ->
                    if (ev == "sync") {
                        backoffMs = 3000L
                        val remoteSeq = data.toIntOrNull() ?: 0
                        if (remoteSeq > lastSeenSeq) burstSync()
                    }
                }, { hadError = true })
                if (sseStopped || simOffline) break
                if (hadError) {
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    backoffMs = minOf(backoffMs * 2, 60000L)
                }
            }
        }
    }

    private fun startInboxLoop() {
        inboxStopped = true
        val handle = myUserId
        val url = relayUrl
        if (handle.isEmpty()) return
        inboxExec.execute {
            inboxStopped = false
            while (!inboxStopped && !simOffline) {
                val sseUrl = "${url.trimEnd('/')}/inbox-events?handle=${URLEncoder.encode(handle, "UTF-8")}"
                RelayClient.streamSse(sseUrl, { inboxStopped || simOffline }, { ev, _ ->
                    if (ev == "dm") {
                        for (c in db.getContacts()) {
                            if (c.roomId != currentRoomId && c.peerPubKey.isNotEmpty()) {
                                val added = try { syncRoomSync(c.roomId, c.peerPubKey, "") } catch (_: Exception) { 0 }
                                if (added > 0) db.incrementUnread(c.roomId, added)
                            }
                        }
                        runOnUiThread { renderContacts() }
                    }
                }, {
                    try { Thread.sleep(5000) } catch (_: InterruptedException) {}
                })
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
            val selected = c.roomId == activeRoom
            holder.rowRoot.background = if (selected) pillDrawable("#FFFFFF", 28f, elevated = true) else null
            holder.rowRoot.elevation = if (selected) 6f else 0f
            holder.avatar.text = c.name.take(1).uppercase(Locale.getDefault())
            holder.avatar.background = pillDrawable(avatarColor(c.name), 100f)
            holder.name.text = if (c.muted) "${c.name} 🔕" else c.name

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
                holder.badge.background = pillDrawable("#EF4444", 36f)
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

    private class MessageAdapter(
        private val onDeleteMessage: (String) -> Unit,
        private val onReplyMessage: (String) -> Unit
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

        class VH(val root: View) : RecyclerView.ViewHolder(root) {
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
                holder.dateHeader.background = GradientDrawable().apply {
                    cornerRadius = 24f
                    setColor(Color.parseColor("#E2E8F0"))
                }
                holder.dateHeader.visibility = View.VISIBLE
            } else {
                holder.dateHeader.visibility = View.GONE
            }

            val mine = m.sender == myId
            val timeStr = timeFmt.format(Date(m.ts))
            holder.body.text = m.text
            holder.body.setTextColor(Color.parseColor(if (mine) "#FFFFFF" else "#0F172A"))
            val receipt = if (pendingIds.contains(m.clientMsgId)) "🕒" else "✓"
            holder.meta.text = if (mine) "$timeStr  $receipt" else timeStr
            holder.meta.setTextColor(Color.parseColor(if (mine) "#DBEAFE" else "#64748B"))
            (holder.bubble.layoutParams as LinearLayout.LayoutParams).gravity = if (mine) Gravity.END else Gravity.START
            holder.bubble.background = GradientDrawable().apply {
                cornerRadii = if (mine) {
                    floatArrayOf(42f, 42f, 42f, 42f, 12f, 12f, 42f, 42f)
                } else {
                    floatArrayOf(42f, 42f, 42f, 42f, 42f, 42f, 12f, 12f)
                }
                setColor(Color.parseColor(if (mine) "#0A84FF" else "#FFFFFF"))
            }
            holder.bubble.setOnLongClickListener {
                val ctx = holder.root.context
                AlertDialog.Builder(ctx)
                    .setItems(arrayOf("Reply", "Copy", "Delete")) { _, which ->
                        when (which) {
                            0 -> onReplyMessage(m.text)
                            1 -> {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("message", m.text))
                            }
                            2 -> onDeleteMessage(m.localKey)
                        }
                    }
                    .show()
                true
            }
        }
    }
}
