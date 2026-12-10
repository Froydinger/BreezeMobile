package com.froydinger.breeze

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import androidx.webkit.WebViewFeature
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.froydinger.breeze.core.*
import com.froydinger.breeze.data.EncryptedStateStore
import com.froydinger.breeze.data.TabThumbnailStore
import com.froydinger.breeze.sync.CloudAccountRepository
import com.froydinger.breeze.sync.CloudSyncCoordinator
import com.froydinger.breeze.sync.CloudSyncPreferences
import com.froydinger.breeze.notifications.ReminderRepeat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.mozilla.geckoview.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.security.MessageDigest
import kotlin.coroutines.resume

private const val PAGE_CONTROLS_EXTENSION_ID = "breeze-page-controls@froydinger.com"
private const val PAGE_CONTROLS_NATIVE_APP = "breeze.pageControls"
private const val MAX_HIDDEN_SELECTOR_LENGTH = 512
private const val MAX_HIDDEN_ELEMENTS_PER_SITE = 30
private const val SESSION_STATE_MAX_CHARS = 1_500_000
private const val BACKGROUND_SESSION_RETENTION_MS = 20 * 60 * 1000L
private const val MAX_CHROMIUM_STATE_BYTES = 64 * 1024
private const val PRIVATE_WEB_PROFILE = "breeze-private"
private fun safeWebAppManifestUrl(raw: String): String? = runCatching {
    val uri = Uri.parse(raw)
    raw.takeIf { it.length in 1..4096 && uri.scheme == "https" && !uri.host.isNullOrBlank() }
}.getOrNull()
private val HIDDEN_SELECTOR_PATTERN = Regex(
    "^[a-z][a-z0-9-]{0,63}(:nth-of-type\\([1-9][0-9]{0,4}\\))?(>[a-z][a-z0-9-]{0,63}(:nth-of-type\\([1-9][0-9]{0,4}\\))?){0,32}$",
)

class BreezeApplication : Application() {
    private val browserState = lazy { BrowserState(this) }
    val browser by browserState
    override fun onTrimMemory(level: Int) {
        if (browserState.isInitialized()) browser.onMemoryPressure(level)
        super.onTrimMemory(level)
    }
}

class LiveTab(val id: String = UUID.randomUUID().toString(), val private: Boolean = false) {
    var url by mutableStateOf("")
    var title by mutableStateOf("New tab")
    /** Parsed by GeckoView only when the active document exposes a valid Web App Manifest. */
    var webAppManifest by mutableStateOf<JSONObject?>(null)
    /** Secure manifest URL reported by the top-level document for Android's PWA installer. */
    var webAppManifestUrl by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var canBack by mutableStateOf(false)
    var canForward by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var session: GeckoSession? = null
    /** Live Chromium view retained while this tab is in the background. */
    var chromiumView: WebView? = null
    /** In-memory-only navigation stack captured before freeing an inactive WebView renderer. */
    var chromiumSavedState: Bundle? = null
    /** Incremented when Chromium kills this WebView's renderer so Compose replaces the dead view. */
    var chromiumRendererGeneration by mutableIntStateOf(0)
    /** Do not immediately reload a page whose renderer just crashed; wait for an explicit retry. */
    var chromiumRendererNeedsReload by mutableStateOf(false)
    /** Parent tab for a temporary window.open() tab; used to return after OAuth popups close. */
    var chromiumPopupOpenerId: String? = null
    /** Prevents late renderer callbacks from destroying a popup already queued for teardown. */
    var chromiumPopupClosing: Boolean = false
    var chromiumMedia: com.froydinger.breeze.browser.ChromiumMedia? = null
    var chromiumMediaPlaying: Boolean = false
    var chromiumPrivateProfileIsolated: Boolean = false
    var desktopSite: Boolean = false
    var chromiumLoadIssuedUrl: String = ""
    var chromiumPageLoadFailed: Boolean = false
    var chromiumRestoreScrollAfterLoad: Boolean = false
    var lastHistoryUrl: String = ""
    /** Encrypted at rest with the rest of the local browser snapshot; never persisted for private tabs. */
    var savedSessionState: String? = null
    /** True when the current GeckoSession was restored and the initial URL load must be skipped. */
    var restoredSessionState: Boolean = false
    var lastAccessedAt by mutableLongStateOf(System.currentTimeMillis())
    var thumbnail by mutableStateOf<android.graphics.Bitmap?>(null)
    var paintGeneration by mutableIntStateOf(0)
    var captureOverlay: (() -> Unit)? = null
    // Only the scroll delegate needs this value to detect toolbar direction changes.
    // It is not UI state, so publishing every scroll frame through Compose adds needless work.
    var scrollY: Int = 0
    var chromeCollapsed by mutableStateOf(false)
    var lastChromeTransitionAt: Long = 0L
    var zoomPercent by mutableIntStateOf(100)
    var findQuery: String = ""
    var videoPlaying by mutableStateOf(false)
    var videoWidth by mutableIntStateOf(0)
    var videoHeight by mutableIntStateOf(0)
    var videoFrameUrl by mutableStateOf("")
    var videoBoundsNormalized by mutableStateOf<android.graphics.RectF?>(null)
    var scrollDownDistance = 0
    var scrollUpDistance = 0
    var capture: ((onCaptured: () -> Unit) -> Unit)? = null
}
data class SavedPage(val id: String, val title: String, val url: String, val time: Long = System.currentTimeMillis())
data class ExternalAppLaunchPrompt(
    val appName: String,
    val host: String?,
    val intent: Intent,
    val fallbackUrl: String?,
    val fallbackInNewTab: Boolean,
)
private data class ExternalAppHandoff(
    val originAndPath: String,
    val startedAtElapsedMs: Long,
    val returnedToBreeze: Boolean = false,
)
data class PinnedSite(val id: String = UUID.randomUUID().toString(), val title: String, val url: String)
data class SavedDownload(val id: String, val name: String, val uri: String, val time: Long = System.currentTimeMillis())
data class LocalReminder(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val dueAt: Long,
    val repeat: ReminderRepeat = ReminderRepeat.NONE,
    val repeatDayOfMonth: Int = 0,
    /** One-time reminders stay in the library after notification delivery. */
    val deliveredAt: Long? = null,
)
private data class VideoFrameState(val playing: Boolean, val width: Int, val height: Int, val url: String)
/** Historical records kept for account data export; Breeze no longer opens or syncs chats. */
class LocalChat(val id: String = UUID.randomUUID().toString(), title: String, val time: Long = System.currentTimeMillis()) {
    var title by mutableStateOf(title)
    val messages = mutableStateListOf<Pair<String, String>>()
    val imagePreviews = mutableStateMapOf<Int, String>()
    val sources = mutableStateListOf<Pair<String, String>>()
    val finishedReplies = mutableStateListOf<Int>()
    var pendingReminderPrompt by mutableStateOf("")
}
class BrowserState(private val app: Application) {
    private val privacyPreferences = app.getSharedPreferences("breeze_privacy", Application.MODE_PRIVATE)
    val tabs = mutableStateListOf<LiveTab>()
    private var chromiumViewFactory: ((LiveTab) -> WebView)? = null
    private var privateProfileCleaner: (() -> Unit)? = null
    fun setChromiumViewFactory(factory: ((LiveTab) -> WebView)?) { chromiumViewFactory = factory }
    fun setPrivateProfileCleaner(cleaner: (() -> Unit)?) { privateProfileCleaner = cleaner }
    fun privateProfileSupported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    val history = mutableStateListOf<SavedPage>()
    val bookmarks = mutableStateListOf<SavedPage>()
    val pinnedSites = mutableStateListOf<PinnedSite>()
    val chats = mutableStateListOf<LocalChat>()
    val downloads = mutableStateListOf<SavedDownload>()
    val reminders = mutableStateListOf<LocalReminder>()
    var showExactAlarmPrompt by mutableStateOf(false)
        private set
    var httpsOnly by mutableStateOf(true)
    var selectedId by mutableStateOf("")
    var screen by mutableStateOf("browser")
    var isPictureInPicture by mutableStateOf(false)
    var preparingPictureInPicture by mutableStateOf(false)
        private set
    var pictureInPictureSourceRect by mutableStateOf<android.graphics.Rect?>(null)
    var isStandalonePwa by mutableStateOf(false)
    var pageToolsOpen by mutableStateOf(false)
    var overlayBackdrop by mutableStateOf<Bitmap?>(null)
    /** Initial filter used when the shared history page is opened from a specific shortcut. */
    var historyInitialFilter by mutableStateOf("All")
    var theme by mutableStateOf(ThemeMode.SYSTEM)
    var engine by mutableStateOf(SearchEngine.GOOGLE)
    var wallpaper by mutableStateOf("teal_facets")
    var glass by mutableStateOf(true)
    var trackingProtection by mutableStateOf(true)
    var cookieProtection by mutableStateOf(privacyPreferences.getBoolean("cookie_protection", true))
    var blockAllCookies by mutableStateOf(privacyPreferences.getBoolean("block_all_cookies", false))
    val siteProtectionOverrides = mutableStateMapOf<String, Boolean>()
    private val hiddenElementRules = mutableStateMapOf<String, List<String>>()
    private val elementPickerPorts = mutableMapOf<GeckoSession, WebExtension.Port>()
    private val pageControlPorts = mutableMapOf<GeckoSession, MutableSet<WebExtension.Port>>()
    private val videoPortStates = mutableMapOf<GeckoSession, LinkedHashMap<WebExtension.Port, VideoFrameState>>()
    private val pendingElementPicks = mutableSetOf<GeckoSession>()
    private var pageControlsExtension: WebExtension? = null
    private val pageControlsReady = CompletableDeferred<WebExtension?>()
    private val pageControlsDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            val session = port.sender.session ?: return
            val tab = tabs.firstOrNull { it.session === session } ?: return
            pageControlPorts.getOrPut(session) { linkedSetOf() }.add(port)
            if (port.sender.isTopLevel && protectionKey(port.sender.url) == protectionKey(tab.url)) {
                elementPickerPorts[session] = port
            }
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, activePort: WebExtension.Port) {
                    if (activePort.sender.session !== session || tabs.none { it === tab } || tab.session !== session) return
                    val json = message as? JSONObject ?: return
                    val host = protectionKey(tab.url) ?: return
                    if (json.optString("type") == "videoPlayback") {
                        val frameUrl = json.optString("frameUrl").takeIf {
                            it.length in 1..2048 && Uri.parse(it).scheme in listOf("http", "https")
                        } ?: activePort.sender.url
                        if (activePort.sender.isTopLevel && !isPictureInPicture && !preparingPictureInPicture) {
                            val viewportWidth = json.optDouble("viewportWidth", 0.0).toFloat()
                            val viewportHeight = json.optDouble("viewportHeight", 0.0).toFloat()
                            val left = json.optDouble("left", 0.0).toFloat()
                            val top = json.optDouble("top", 0.0).toFloat()
                            val width = json.optDouble("width", 0.0).toFloat()
                            val height = json.optDouble("height", 0.0).toFloat()
                            tab.videoBoundsNormalized = if (viewportWidth > 0 && viewportHeight > 0 && width > 0 && height > 0) {
                                android.graphics.RectF(left / viewportWidth, top / viewportHeight,
                                    (left + width) / viewportWidth, (top + height) / viewportHeight)
                            } else null
                        }
                        val states = videoPortStates.getOrPut(session) { linkedMapOf() }
                        states[activePort] = VideoFrameState(
                            playing = json.optBoolean("playing") && !tab.private,
                            width = json.optInt("videoWidth").coerceIn(0, 4096),
                            height = json.optInt("videoHeight").coerceIn(0, 4096),
                            url = frameUrl,
                        )
                        val activeVideo = states.values.lastOrNull { it.playing }
                            ?: states.values.lastOrNull { it.width > 0 && it.height > 0 }
                        tab.videoPlaying = activeVideo?.playing == true
                        tab.videoWidth = activeVideo?.width ?: 0
                        tab.videoHeight = activeVideo?.height ?: 0
                        tab.videoFrameUrl = activeVideo?.url.orEmpty()
                        return
                    }
                    if (!activePort.sender.isTopLevel || protectionKey(activePort.sender.url) != host) return
                    when (json.optString("type")) {
                        "ready" -> {
                            tab.webAppManifestUrl = safeWebAppManifestUrl(json.optString("manifestUrl"))
                            sendElementRules(tab, "sync", pendingElementPicks.contains(session))
                        }
                        "selected" -> {
                            val requestedHost = json.optString("host").lowercase().removePrefix("www.")
                            val selector = json.optString("selector")
                            if (tab.private || requestedHost != host || !isSafeElementSelector(selector)) {
                                pendingElementPicks.remove(session)
                                activePort.postMessage(JSONObject().put("type", "cancelPick"))
                                notice = "That page item could not be hidden safely. Try selecting it again."
                                return
                            }
                            val rules = hiddenElementRules[host].orEmpty().toMutableList()
                            if (selector !in rules && rules.size < MAX_HIDDEN_ELEMENTS_PER_SITE) rules.add(selector)
                            hiddenElementRules[host] = rules
                            pendingElementPicks.remove(session)
                            persist()
                            sendElementRules(tab)
                            notice = if (rules.size >= MAX_HIDDEN_ELEMENTS_PER_SITE) "This site has reached its limit of hidden page items." else "Page item hidden on $host."
                        }
                        "pickerError" -> {
                            pendingElementPicks.remove(session)
                            notice = "Couldn’t make a safe rule for that item. Try a larger banner or ad."
                        }
                        "pickerCancelled" -> pendingElementPicks.remove(session)
                    }
                }

                override fun onDisconnect(disconnectedPort: WebExtension.Port) {
                    if (elementPickerPorts[session] === disconnectedPort) elementPickerPorts.remove(session)
                    pageControlPorts[session]?.let { ports ->
                        ports.remove(disconnectedPort)
                        if (ports.isEmpty()) pageControlPorts.remove(session)
                    }
                    videoPortStates[session]?.let { states ->
                        states.remove(disconnectedPort)
                        val activeVideo = states.values.lastOrNull { it.playing }
                            ?: states.values.lastOrNull { it.width > 0 && it.height > 0 }
                        tab.videoPlaying = activeVideo?.playing == true && !tab.private
                        tab.videoWidth = activeVideo?.width ?: 0
                        tab.videoHeight = activeVideo?.height ?: 0
                        tab.videoFrameUrl = activeVideo?.url.orEmpty()
                        if (states.isEmpty()) videoPortStates.remove(session)
                    }
                    pendingElementPicks.remove(session)
                }
            })
            if (port.sender.isTopLevel && protectionKey(port.sender.url) == protectionKey(tab.url)) {
                sendElementRules(tab, "sync", pendingElementPicks.contains(session))
            }
        }
    }
    val selectedVideoIsPlaying: Boolean get() = selected?.let { it.videoPlaying && !it.private } == true
    /** Gecko can report about:blank for a fresh tab before its home surface is shown. */
    val isHomePage: Boolean get() = selected?.url.isNullOrBlank() || selected?.url.equals("about:blank", ignoreCase = true)
    var homeInputFocusTabId by mutableStateOf<String?>(null)
        private set

    var notice by mutableStateOf<String?>(null)
    var externalAppLaunchPrompt by mutableStateOf<ExternalAppLaunchPrompt?>(null)
        private set
    /** Brief guard for apps that immediately send their HTTPS link back to Breeze. */
    private var recentExternalAppHandoff: ExternalAppHandoff? = null
    var showFind by mutableStateOf(false)
    var ready by mutableStateOf(false)
    var credentials: com.froydinger.breeze.browser.BrowserCredentials? = null
    var chromiumCredentials: com.froydinger.breeze.browser.ChromiumCredentials? = null
    fun attachCredentials(value: com.froydinger.breeze.browser.BrowserCredentials?) {
        credentials = value
        if (tabs.any { it.session != null }) runtime.autocompleteStorageDelegate = value
        updateCredentialContext()
    }
    fun updateCredentialContext() {
        val tab = selected?.takeIf { screen == "browser" }
        credentials?.updatePageContext(tab?.session, tab?.url, tab?.private != false)
        chromiumCredentials?.updatePageContext(tab?.chromiumView, tab?.url, tab?.private != false)
    }
    fun unlockSitePasswords() {
        updateCredentialContext()
        credentials?.unlockForSite(selected?.url.orEmpty()) { ok ->
            notice = if (ok) "Vault unlocked for this site for 30 seconds. Tap its login field to choose a saved login." else "Saved logins are available only on a regular HTTPS page."
        }
    }
    fun fillSitePasswords() {
        updateCredentialContext()
        chromiumCredentials?.requestFill()
    }
    fun saveSitePassword() {
        updateCredentialContext()
        chromiumCredentials?.requestSaveCurrentPage()
    }
    fun canFillSitePasswords(): Boolean = chromiumCredentials?.canFillCurrentPage() == true
    var promptDelegate: GeckoSession.PromptDelegate? = null
        set(value) { field = value; tabs.forEach { it.session?.promptDelegate = value } }
    var permissionDelegate: GeckoSession.PermissionDelegate? = null
        set(value) { field = value; tabs.forEach { it.session?.permissionDelegate = value } }
    var downloadHandler: ((WebResponse, Boolean) -> Unit)? = null
    private var writeBlocked = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = EncryptedStateStore(app)
    val cloudAccount = CloudAccountRepository(app, BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY, BuildConfig.AUTH_CALLBACK_URI)
    var legalReturnScreen by mutableStateOf("settings")
        private set
    fun openLegalDocument(screen: String) {
        require(screen == "privacy-policy" || screen == "terms-of-service")
        legalReturnScreen = this.screen
        this.screen = screen
    }
    fun closeLegalDocument() { screen = legalReturnScreen }
    private val cloudSync = CloudSyncCoordinator(this, cloudAccount)
    private var cloudSyncJob: Job? = null
    private data class CloudEntryVersion(val fingerprint: String, val updatedAt: Long)
    private val cloudEntryVersions = mutableMapOf<String, CloudEntryVersion>()
    private val cloudDeletedIds = mutableMapOf<String, LinkedHashSet<String>>()
    private var applyingCloudSnapshot = false
    private val thumbnailStore = TabThumbnailStore(app)
    private val thumbnailLock = Mutex()
    private var saveJob: Job? = null
    private var appInForeground = false
    var foregroundGeneration by mutableIntStateOf(0)
        private set
    val isAppInForeground: Boolean get() = appInForeground
    private var backgroundedAt = 0L
    private var backgroundExpiryJob: Job? = null
    private val runtime by lazy {
        val behavior = cookieBehavior()
        GeckoRuntime.create(app, GeckoRuntimeSettings.Builder()
            .loginAutofillEnabled(true)
            .webManifest(true)
            .allowInsecureConnections(if (httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL)
            .contentBlocking(ContentBlocking.Settings.Builder()
                .antiTracking(ContentBlocking.AntiTracking.DEFAULT)
                .cookieBehavior(behavior)
                .cookieBehaviorPrivateMode(behavior)
                .cookiePurging(cookieProtection)
                .build())
            .build()).also { it.autocompleteStorageDelegate = credentials }
    }
    val selected: LiveTab? get() = tabs.firstOrNull { it.id == selectedId }
    val overlayBackdropRequested: Boolean
        get() = pageToolsOpen

    fun updateOverlayBackdrop(bitmap: Bitmap) {
        val previous = overlayBackdrop
        overlayBackdrop = bitmap
        if (previous != null && previous !== bitmap) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (overlayBackdrop !== previous && !previous.isRecycled) previous.recycle()
            }, 500)
        }
    }

    fun clearOverlayBackdrop() {
        val previous = overlayBackdrop
        overlayBackdrop = null
        if (previous != null) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (overlayBackdrop !== previous && !previous.isRecycled) previous.recycle()
            }, 500)
        }
    }

    init {
        scope.launch {
            try {
                restore(withContext(Dispatchers.IO) { store.load() })
                reminders.forEach { com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, it) }
            }
            catch (e: Exception) { writeBlocked = true; notice = "Saved data could not be opened. It has been preserved. ${e.javaClass.simpleName}" }
            if (tabs.isEmpty()) newTab(focusHomeInput = false)
            ready = true
            persist()
            if (cloudAccount.signedIn && cloudAccount.configured) {
                runCatching {
                    cloudAccount.loadPreferences()
                    cloudSync.syncNow()
                    registerReminderPushIfAllowed()
                }.onFailure { cloudAccount.syncStatus = "Waiting for a connection" }
            }
        }
    }
    private fun defaultPinnedSites() = listOf(
        PinnedSite(title = "Google", url = "https://google.com"),
        PinnedSite(title = "YouTube", url = "https://youtube.com"),
        PinnedSite(title = "Wikipedia", url = "https://wikipedia.org"),
        PinnedSite(title = "Reddit", url = "https://reddit.com"),
    )

    fun openHistory(filter: String = "All") {
        historyInitialFilter = filter.takeIf { it in setOf("All", "Web") } ?: "All"
        screen = "history"
    }

    fun pinSite(title: String, url: String): Boolean {
        val uri = Uri.parse(url)
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) return false
        if (pinnedSites.any { it.url.trimEnd('/').equals(url.trimEnd('/'), ignoreCase = true) }) return true
        pinnedSites.add(PinnedSite(title = title.ifBlank { uri.host.orEmpty().removePrefix("www.") }, url = url))
        persist()
        return true
    }

    fun pinCurrentSite(): Boolean {
        val tab = selected ?: return false
        if (tab.private) return false
        return pinSite(tab.title, tab.url)
    }

    fun unpinCurrentSite(): Boolean {
        val url = selected?.url ?: return false
        val pinned = pinnedSites.firstOrNull { it.url.trimEnd('/').equals(url.trimEnd('/'), ignoreCase = true) } ?: return false
        unpinSite(pinned.id)
        return true
    }

    fun isSitePinned(url: String): Boolean = pinnedSites.any { it.url.trimEnd('/').equals(url.trimEnd('/'), ignoreCase = true) }

    fun unpinSite(id: String) {
        if (pinnedSites.removeAll { it.id == id }) persist()
    }

    fun movePinnedSite(id: String, offset: Int): Boolean {
        val index = pinnedSites.indexOfFirst { it.id == id }
        val target = index + offset
        if (index < 0 || target !in pinnedSites.indices) return false
        val item = pinnedSites.removeAt(index)
        pinnedSites.add(target, item)
        persist()
        return true
    }
    fun newTab(private: Boolean = false, focusHomeInput: Boolean = true): LiveTab {
        selected?.let(::deactivateSession)
        val tab = LiveTab(private = private)
        tab.lastAccessedAt = System.currentTimeMillis()
        tabs.add(tab)
        selectedId = tab.id
        homeInputFocusTabId = tab.id.takeIf { focusHomeInput }
        screen = "browser"
        updateSessionPriorities()
        persist()
        return tab
    }
    fun consumeHomeInputFocus(tabId: String) {
        if (homeInputFocusTabId == tabId) homeInputFocusTabId = null
    }
    fun select(tab: LiveTab) {
        if (tabs.none { it === tab }) return
        selected?.takeIf { it !== tab }?.let(::deactivateSession)
        tab.chromeCollapsed = false
        tab.lastAccessedAt = System.currentTimeMillis()
        selectedId = tab.id
        tab.chromiumView?.onResume()
        homeInputFocusTabId = null
        screen = "browser"
        updateSessionPriorities()
        persist()
    }
    private fun shouldKeepActive(tab: LiveTab): Boolean =
        (appInForeground && (screen in setOf("browser", "tabs")) && selectedId == tab.id) ||
            ((isPictureInPicture || preparingPictureInPicture) && selectedId == tab.id && !tab.private)

    private fun deactivateSession(tab: LiveTab) {
        if (!tab.chromiumMediaPlaying) tab.chromiumView?.onPause()
        tab.session?.let { session ->
            session.setActive(false)
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
        }
    }

    private fun updateSessionPriorities() {
        tabs.forEach { tab ->
            val session = tab.session ?: return@forEach
            val active = shouldKeepActive(tab)
            session.setPriorityHint(if (active) GeckoSession.PRIORITY_HIGH else GeckoSession.PRIORITY_DEFAULT)
            session.setActive(active)
        }
    }

    /** Called from Activity lifecycle; no foreground service or wakelock is used. */
    fun onAppForegrounded() {
        if (!appInForeground) foregroundGeneration++
        appInForeground = true
        selected?.chromiumView?.onResume()
        backgroundedAt = 0L
        backgroundExpiryJob?.cancel()
        backgroundExpiryJob = null
        updateSessionPriorities()
        if (ready && com.froydinger.breeze.notifications.ReminderScheduler.notificationsAllowed(app)) {
            val now = System.currentTimeMillis()
            reminders.filter { it.deliveredAt == null && it.dueAt <= now }
                .forEach { com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, it) }
        }
    }

    fun preparePictureInPicture() {
        if (!selectedVideoIsPlaying || screen != "browser") return
        preparingPictureInPicture = true
        // Don't alter the page layout before Android captures it into the PiP window.
        // Some video sites pause playback when their player is restyled mid-transition.
        selected?.chromiumView?.onResume()
        updateSessionPriorities()
    }

    fun setPictureInPictureMode(enabled: Boolean) {
        // A paused video still belongs to the system PiP window and must retain its surface.
        isPictureInPicture = enabled
        preparingPictureInPicture = false
        if (enabled) selected?.chromiumView?.onResume()
        sendPictureInPictureMessage(enabled)
        updateSessionPriorities()
    }

    private fun sendPictureInPictureMessage(enabled: Boolean) {
        selected?.chromiumMedia?.setPictureInPicture(enabled)
        selected?.session?.let { session ->
            session.settings.suspendMediaWhenInactive = !enabled
            val message = JSONObject().put("type", "pipVideo").put("enabled", enabled)
                .put("frameUrl", selected?.videoFrameUrl.orEmpty())
            pageControlPorts[session]?.toList()?.forEach { port -> runCatching { port.postMessage(message) } }
        }
    }

    fun stopPictureInPicturePlayback() = sendVideoPlaybackCommand(false)

    fun controlPictureInPicturePlayback(play: Boolean) {
        if (!isPictureInPicture && !preparingPictureInPicture) return
        sendVideoPlaybackCommand(play)
    }

    private fun sendVideoPlaybackCommand(play: Boolean) {
        selected?.chromiumMedia?.setPlaying(play)
        selected?.session?.let { session ->
            val message = JSONObject().put("type", "pipPlayback").put("play", play)
                .put("frameUrl", selected?.videoFrameUrl.orEmpty())
            pageControlPorts[session]?.toList()?.forEach { port -> runCatching { port.postMessage(message) } }
        }
    }

    /** Let Gecko keep sessions for a short background window, then serialize and release them. */
    fun onAppBackgrounded() {
        appInForeground = false
        backgroundedAt = System.currentTimeMillis()
        tabs.forEach { tab ->
            val keepForPictureInPicture = tab === selected && !tab.private && (isPictureInPicture || preparingPictureInPicture)
            if (keepForPictureInPicture) tab.chromiumView?.onResume()
            else if (!(tab === selected && tab.chromiumMediaPlaying && !tab.private)) tab.chromiumView?.onPause()
            tab.session?.let { session ->
                val keepForPip = shouldKeepActive(tab)
                session.setActive(keepForPip)
                session.setPriorityHint(if (keepForPip) GeckoSession.PRIORITY_HIGH else GeckoSession.PRIORITY_DEFAULT)
                session.flushSessionState()
            }
        }
        persist()
        backgroundExpiryJob?.cancel()
        backgroundExpiryJob = scope.launch {
            delay(BACKGROUND_SESSION_RETENTION_MS)
            if (!appInForeground && System.currentTimeMillis() - backgroundedAt >= BACKGROUND_SESSION_RETENTION_MS) {
                releaseInactiveSessions()
            }
        }
    }

    /** Android memory hints let Gecko sleep hidden tabs, with full state retained for restoration. */
    fun onMemoryPressure(level: Int) {
        // UI_HIDDEN is numerically above RUNNING_CRITICAL. It is a normal app
        // background event, not permission to close every live Gecko session.
        val severe = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL &&
                level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        tabs.filterNot(::shouldKeepActive).forEach { tab ->
            tab.session?.let { session ->
                session.setActive(false)
                session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
                session.flushSessionState()
                if (severe) releaseSession(tab)
            }
            if (severe) releaseChromiumView(tab)
        }
        if (severe) persist()
    }

    private fun releaseInactiveSessions() {
        tabs.filterNot(::shouldKeepActive).forEach { tab ->
            releaseSession(tab)
            releaseChromiumView(tab)
        }
        persist()
    }

    private fun releaseSession(tab: LiveTab) {
        val session = tab.session ?: return
        session.setActive(false)
        session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
        session.flushSessionState()
        elementPickerPorts.remove(session)
        pageControlPorts.remove(session)?.toList()?.forEach { it.disconnect() }
        videoPortStates.remove(session)
        pendingElementPicks.remove(session)
        session.close()
        tab.session = null
        tab.restoredSessionState = false
    }
    fun close(tab: LiveTab) {
        if (tabs.none { it === tab }) return
        val wasSelected = selectedId == tab.id
        val privacy = tab.private
        if (!privacy) markCloudDeleted("tabs", tab.id)
        tab.session?.let { session ->
            elementPickerPorts.remove(session)
            pageControlPorts.remove(session)?.toList()?.forEach { it.disconnect() }
            videoPortStates.remove(session)
            pendingElementPicks.remove(session)
        }
        tab.chromiumView?.let { view ->
            tab.chromiumView = null
            runCatching { view.stopLoading(); view.loadUrl("about:blank"); view.clearHistory(); view.removeAllViews(); view.destroy() }
        }
        tab.session?.close(); tab.session = null; tab.savedSessionState = null; tabs.remove(tab); deleteThumbnail(tab)
        if (wasSelected) {
            homeInputFocusTabId = null
            isPictureInPicture = false
            val replacement = tabs.filter { it.private == privacy }.maxByOrNull { it.lastAccessedAt }
            if (replacement != null) selectedId = replacement.id else {
                selectedId = ""
                newTab(private = privacy, focusHomeInput = false)
            }
        }
        if (privacy && tabs.none { it.private && it.chromiumView != null }) runCatching { privateProfileCleaner?.invoke() }
        updateSessionPriorities()
        persist()
    }

    /**
     * WebView calls this while the popup's renderer is closing (for example, after an OAuth
     * provider calls window.close()). Remove the tab now, but defer WebView destruction until the
     * WebChromeClient callback has returned so teardown is not reentrant with Chromium.
     */
    fun closePopupWindow(tab: LiveTab) {
        if (tabs.none { it === tab }) return
        tab.chromiumPopupClosing = true
        val popupView = tab.chromiumView
        tab.chromiumView = null
        tab.chromiumMedia?.close()
        tab.chromiumMedia = null
        tab.chromiumMediaPlaying = false
        if (popupView != null) {
            Handler(Looper.getMainLooper()).post {
                runCatching { popupView.stopLoading() }
                runCatching { (popupView.parent as? android.view.ViewGroup)?.removeView(popupView) }
                runCatching { popupView.removeAllViews() }
                runCatching { popupView.destroy() }
            }
        }
        close(tab)
    }
    fun home() {
        val current = selected
        if (current?.url.isNullOrBlank() || current?.url.equals("about:blank", ignoreCase = true)) { screen = "browser"; return }
        val start = tabs.firstOrNull { it.private == current?.private && (it.url.isBlank() || it.url.equals("about:blank", ignoreCase = true)) }
        if (start != null) select(start) else newTab(current?.private == true, focusHomeInput = false)
    }
    /** Shared links open as a new tab; other shared text uses the selected search engine. */
    fun openSharedText(sharedText: String) {
        val text = sharedText.trim().takeIf(String::isNotEmpty) ?: return
        scope.launch {
            snapshotFlow { ready }.first { it }
            val url = extractDirectWebUrl(text) ?: when (val route = InputRouter.route(text, engine)) {
                is InputRoute.OpenUrl -> route.url
                is InputRoute.Search -> route.url
                null -> return@launch
            }
            navigate(url, new = true, privateMode = false)
        }
    }
    fun submit(text: String) {
        when (val route = InputRouter.route(text, engine)) {
            is InputRoute.OpenUrl -> navigate(route.url)
            is InputRoute.Search -> navigate(route.url)
            null -> Unit
        }
    }
    fun submitHomeInput(text: String) = submit(text)
    fun openExternalUrl(url: String, standalonePwa: Boolean = false) {
        scope.launch {
            snapshotFlow { ready }.first { it }
            isStandalonePwa = standalonePwa
            navigate(url, new = true)
        }
    }
    fun openExternalWebUrl(url: String, standalonePwa: Boolean = false) {
        val uri = Uri.parse(url)
        if (standalonePwa || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            openExternalUrl(url, standalonePwa)
            return
        }
        if (shouldOpenExternalAppReturnInBreeze(uri)) {
            openExternalUrl(url)
            return
        }
        scope.launch {
            val destination = withContext(Dispatchers.IO) {
                runCatching { com.froydinger.breeze.ui.nativeAppFor(app, uri) }.getOrNull()
            }
            if (destination == null) {
                openExternalUrl(url)
                return@launch
            }
            val target = Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setComponent(destination.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            askBeforeOpeningExternalApp(destination.name, uri.host, target, url, fallbackInNewTab = true)
        }
    }
    fun navigate(url: String, new: Boolean = false, privateMode: Boolean? = null) {
        val requestedUri = Uri.parse(url)
        if (requestedUri.scheme !in listOf("http", "https") || requestedUri.host.isNullOrBlank()) { notice = "Only valid HTTP and HTTPS pages can open here."; return }
        val targetUrl = if (httpsOnly && requestedUri.scheme == "http") {
            notice = "Breeze upgraded this link to HTTPS."
            requestedUri.buildUpon().scheme("https").build().toString()
        } else url
        val tab = if (new) newTab(privateMode ?: (selected?.private == true), focusHomeInput = false) else selected ?: newTab(privateMode ?: false, focusHomeInput = false)
        homeInputFocusTabId = null
        tab.lastAccessedAt = System.currentTimeMillis()
        tab.savedSessionState = null
        tab.restoredSessionState = false
        tab.chromiumSavedState = null
        tab.url = targetUrl; tab.error = null; tab.scrollY = 0; tab.chromeCollapsed = false; screen = "browser"
        tab.chromiumLoadIssuedUrl = ""
        tab.chromiumRendererNeedsReload = false
        loadTab(tab, targetUrl)
        persist()
    }
    fun loadTab(tab: LiveTab, url: String = tab.url) {
        if (tabs.none { it === tab } || tab.url != url || url.isBlank()) return
        // The WebView is created by AndroidView. Keep the requested URL on the logical tab
        // until that retained Chromium view is attached; do not create a parallel Gecko page.
        tab.loading = true
        val view = tab.chromiumView
        if (view != null) {
            if (selectedId == tab.id && screen == "browser") updateCredentialContext()
            // Loading while AndroidView is detached or zero-height can leave Chromium's
            // CSS viewport units at 0 even after the surface gets its final bounds.
            if (view.isAttachedToWindow && view.width > 0 && view.height > 0 &&
                view.url != url && tab.chromiumLoadIssuedUrl != url) {
                tab.chromiumLoadIssuedUrl = url
                view.loadUrl(url)
            }
        }
        // With no attached surface, retain only the logical destination. AndroidView creates
        // the single view when this tab becomes visible, then its update path loads the URL.
    }

    /** Attach the visible Android Chromium surface to its durable logical tab. */
    fun attachChromiumView(tab: LiveTab, view: WebView) {
        if (tabs.none { it === tab }) return
        tab.chromiumView = view
        if (selectedId == tab.id && screen == "browser") updateCredentialContext()
        view.setOnScrollChangeListener(android.view.View.OnScrollChangeListener { _, _, y, _, _ ->
            onChromiumScrollChanged(tab, y)
        })
        view.onResume()
        if (tab.private && !tab.chromiumPrivateProfileIsolated) {
            tab.loading = false
            tab.error = "Private tabs need an updated Android System WebView. Update Android System WebView in Play Store and try again."
            notice = "Private browsing could not be isolated on this device, so this page was not opened."
            return
        }
        // loadTab owns navigation requests so it can deduplicate the first request while
        // Compose attaches a newly-created AndroidView.
        if (BuildConfig.DEBUG) Log.d("BreezeEngine", "engine=android-webview-chromium tab=${tab.id.take(8)} url=${tab.url}")
        syncChromiumNavigation(tab)
    }

    /** AndroidView release detaches a surface, but retains its tab history and renderer state. */
    fun detachChromiumView(tab: LiveTab, view: WebView) {
        if (tab.chromiumView === view) view.onPause()
    }

    /**
     * WebViews keep their Activity context. Release them when the Activity is destroyed so
     * configuration changes and process recreation cannot retain a dead Activity. Logical
     * tabs, URLs, scroll offsets, and history remain in BrowserState and reattach lazily.
     */
    fun releaseChromiumViewsForActivityDestroy() {
        tabs.forEach(::releaseChromiumView)
    }

    /** Free an inactive WebView under memory pressure while retaining its navigation stack in RAM. */
    private fun releaseChromiumView(tab: LiveTab) {
        val view = tab.chromiumView ?: return
        val latestUrl = runCatching { view.url }.getOrNull()
        val savedState = Bundle()
        tab.chromiumSavedState = runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.SAVE_STATE)) return@runCatching null
            androidx.webkit.WebViewCompat.saveState(view, savedState, MAX_CHROMIUM_STATE_BYTES, true)
            savedState.takeUnless { it.isEmpty }
        }.getOrNull()
        latestUrl?.takeIf(::isHttpPage)?.let { tab.url = it }
        tab.scrollY = runCatching { view.scrollY.coerceAtLeast(0) }.getOrDefault(tab.scrollY)
        tab.canBack = runCatching { view.canGoBack() }.getOrDefault(false)
        tab.canForward = runCatching { view.canGoForward() }.getOrDefault(false)
        tab.chromiumView = null
        tab.chromiumLoadIssuedUrl = if (tab.chromiumSavedState != null) tab.url else ""
        tab.chromiumRendererNeedsReload = false
        tab.chromiumRestoreScrollAfterLoad = tab.scrollY > 0
        tab.chromiumRendererGeneration++
        tab.chromiumMedia?.close()
        tab.chromiumMedia = null
        tab.chromiumMediaPlaying = false
        tab.videoPlaying = false
        tab.capture = null
        tab.captureOverlay = null
        runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
        runCatching { view.stopLoading() }
        runCatching { view.removeAllViews() }
        runCatching { view.destroy() }
    }

    fun chromiumPageStarted(tab: LiveTab, view: WebView, url: String) {
        if (!isCurrentChromiumView(tab, view)) return
        tab.chromiumRendererNeedsReload = false
        tab.chromiumPageLoadFailed = false
        if (tab.url != url) {
            tab.webAppManifest = null
            tab.webAppManifestUrl = null
            tab.videoPlaying = false
            tab.chromiumMediaPlaying = false
            tab.videoWidth = 0
            tab.videoHeight = 0
            tab.videoFrameUrl = ""
        }
        tab.url = url
        tab.chromiumLoadIssuedUrl = url
        tab.loading = true
        tab.error = null
        tab.scrollY = 0
        tab.chromeCollapsed = false
        syncChromiumNavigation(tab)
        if (selectedId == tab.id) updateCredentialContext()
        persist()
    }

    fun chromiumPageFinished(tab: LiveTab, view: WebView, url: String) {
        if (!isCurrentChromiumView(tab, view) || tab.url != url) return
        tab.loading = false
        val loaded = !tab.chromiumPageLoadFailed
        tab.error = if (loaded) null else tab.error ?: "This page could not finish loading. Try reloading."
        syncChromiumNavigation(tab)
        if (loaded && isHttpPage(url)) {
            captureWebAppManifestUrl(tab, view, url)
            if (tab.chromiumRestoreScrollAfterLoad) {
                val restoreY = tab.scrollY
                tab.chromiumRestoreScrollAfterLoad = false
                view.post { if (isCurrentChromiumView(tab, view)) view.scrollTo(view.scrollX, restoreY) }
            }
            tab.paintGeneration++
            tab.capture?.invoke {}
            if (!tab.private) {
                if (tab.lastHistoryUrl != url) {
                    history.add(0, SavedPage(UUID.randomUUID().toString(), tab.title, url))
                    tab.lastHistoryUrl = url
                }
            }
            persist()
        }
    }

    private fun captureWebAppManifestUrl(tab: LiveTab, view: WebView, pageUrl: String) {
        if (tab.private) {
            tab.webAppManifestUrl = null
            return
        }
        val probe = "(function(){var links=Array.prototype.slice.call(document.querySelectorAll('link[rel]'));for(var i=0;i<links.length;i++){if(links[i].relList&&links[i].relList.contains('manifest'))return links[i].href;}return '';})()"
        view.evaluateJavascript(probe) { result ->
            if (!isCurrentChromiumView(tab, view) || tab.url != pageUrl) return@evaluateJavascript
            val rawUrl = runCatching { JSONTokener(result ?: "null").nextValue() as? String }.getOrNull().orEmpty()
            tab.webAppManifestUrl = safeWebAppManifestUrl(rawUrl)
        }
    }

    fun chromiumTitleChanged(tab: LiveTab, view: WebView, title: String?) {
        if (!isCurrentChromiumView(tab, view)) return
        tab.title = title?.takeIf { it.isNotBlank() } ?: tab.url.ifBlank { "New tab" }
        persist()
    }

    fun chromiumProgressChanged(tab: LiveTab, view: WebView, progress: Int) {
        if (!isCurrentChromiumView(tab, view)) return
        tab.loading = progress < 100
        syncChromiumNavigation(tab)
    }

    fun chromiumMainFrameError(tab: LiveTab, view: WebView, description: String) {
        if (!isCurrentChromiumView(tab, view)) return
        tab.loading = false
        tab.chromiumPageLoadFailed = true
        tab.error = description.take(160).ifBlank { "This page could not be loaded. Try again." }
    }

    private fun isCurrentChromiumView(tab: LiveTab, view: WebView): Boolean =
        tabs.any { it === tab } && tab.chromiumView === view

    /** Recover the browser process if Android terminates Chromium's isolated page renderer. */
    fun chromiumRendererGone(tab: LiveTab, view: WebView, didCrash: Boolean) {
        val isCurrent = isCurrentChromiumView(tab, view)
        if (!isCurrent) {
            if (!tab.chromiumPopupClosing) disposeTerminatedWebView(view)
            return
        }

        // Keep the last URL and scroll value already recorded by page/scroll callbacks. Android
        // says the terminated WebView itself must not be used again, even for recovery queries.
        tab.canBack = false
        tab.canForward = false
        tab.loading = false
        tab.error = if (didCrash) {
            "This page stopped unexpectedly. Tap Reload to try again."
        } else {
            "Android stopped this page to free memory. Tap Reload to reopen it."
        }
        tab.chromiumPageLoadFailed = true
        tab.chromiumRendererNeedsReload = true
        tab.chromiumLoadIssuedUrl = tab.url
        tab.chromiumRendererGeneration++
        tab.chromiumSavedState = null
        tab.chromiumMedia?.close()
        tab.chromiumMedia = null
        tab.chromiumMediaPlaying = false
        tab.videoPlaying = false
        tab.videoWidth = 0
        tab.videoHeight = 0
        tab.videoFrameUrl = ""
        tab.capture = null
        tab.captureOverlay = null
        tab.chromiumView = null
        tab.chromiumRestoreScrollAfterLoad = tab.scrollY > 0

        // A terminated renderer's WebView cannot be reused. Compose will replace it using the
        // incremented generation; release the dead surface and its Activity references now.
        Log.e("BreezeRenderer", "WebView renderer exited; crashed=${didCrash}, tab=${tab.id.take(8)}")
        disposeTerminatedWebView(view)
        persist()
    }

    private fun disposeTerminatedWebView(view: WebView) {
        runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
        runCatching { view.removeAllViews() }
        runCatching { view.destroy() }
    }

    private fun syncChromiumNavigation(tab: LiveTab) {
        tab.chromiumView?.let { view ->
            tab.canBack = view.canGoBack()
            tab.canForward = view.canGoForward()
        }
    }

    fun chromiumGoBack(tab: LiveTab? = selected) {
        tab?.chromiumView?.takeIf { it.canGoBack() }?.goBack()
    }

    fun chromiumGoForward(tab: LiveTab? = selected) {
        tab?.chromiumView?.takeIf { it.canGoForward() }?.goForward()
    }

    fun chromiumReload(tab: LiveTab? = selected) {
        tab ?: return
        val view = tab.chromiumView ?: return
        tab.error = null
        tab.loading = true
        if (tab.chromiumRendererNeedsReload) {
            tab.chromiumRendererNeedsReload = false
            tab.chromiumLoadIssuedUrl = ""
            loadTab(tab, tab.url)
            return
        }
        view.reload()
    }

    fun chromiumFind(tab: LiveTab, query: String) {
        val view = tab.chromiumView ?: return
        if (query != tab.findQuery) {
            tab.findQuery = query
            view.findAllAsync(query)
        }
    }

    fun chromiumFindNext(tab: LiveTab, forward: Boolean = true) { tab.chromiumView?.findNext(forward) }
    fun chromiumClearFind(tab: LiveTab) { tab.findQuery = ""; tab.chromiumView?.clearMatches() }

    private fun onChromiumScrollChanged(tab: LiveTab, scrollY: Int) {
        val delta = scrollY - tab.scrollY
        val now = android.os.SystemClock.uptimeMillis()
        val chromeSettled = now - tab.lastChromeTransitionAt >= 500L
        if (scrollY <= 4) {
            tab.scrollDownDistance = 0
            tab.scrollUpDistance = 0
            tab.chromeCollapsed = false
        } else if (delta > 2) {
            if (tab.chromeCollapsed) tab.scrollUpDistance = (tab.scrollUpDistance - delta * 2).coerceAtLeast(0)
            else tab.scrollDownDistance = (tab.scrollDownDistance + delta).coerceAtMost(500)
            if (!tab.chromeCollapsed && chromeSettled && scrollY > 96 && tab.scrollDownDistance >= 128) {
                tab.chromeCollapsed = true
                tab.lastChromeTransitionAt = now
                tab.scrollDownDistance = 0
                tab.scrollUpDistance = 0
            }
        } else if (delta < -2) {
            if (tab.chromeCollapsed) tab.scrollUpDistance = (tab.scrollUpDistance - delta).coerceAtMost(500)
            else tab.scrollDownDistance = (tab.scrollDownDistance + delta * 2).coerceAtLeast(0)
            if (tab.chromeCollapsed && chromeSettled && tab.scrollUpDistance >= 96) {
                tab.chromeCollapsed = false
                tab.lastChromeTransitionAt = now
                tab.scrollUpDistance = 0
                tab.scrollDownDistance = 0
            }
        }
        tab.scrollY = scrollY
    }

    fun session(tab: LiveTab): GeckoSession = createSession(tab, openImmediately = true)

    private fun newWindowSession(tab: LiveTab): GeckoSession = createSession(tab, openImmediately = false)

    private fun createSession(tab: LiveTab, openImmediately: Boolean): GeckoSession {
        tab.session?.let { existing ->
            pageControlsExtension?.let { attachPageControls(existing, it) }
            return existing
        }
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(tab.private)
            .useTrackingProtection(isSiteProtectionEnabled(tab.url))
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .build()
        val session = GeckoSession(settings)
        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                val delta = scrollY - tab.scrollY
                val now = android.os.SystemClock.uptimeMillis()
                val chromeSettled = now - tab.lastChromeTransitionAt >= 500L
                if (scrollY <= 4) {
                    tab.scrollDownDistance = 0
                    tab.scrollUpDistance = 0
                    tab.chromeCollapsed = false
                } else if (delta > 2) {
                    if (tab.chromeCollapsed) {
                        // A small reverse movement should not fight the collapsed toolbar.
                        tab.scrollUpDistance = (tab.scrollUpDistance - delta * 2).coerceAtLeast(0)
                    } else {
                        tab.scrollDownDistance = (tab.scrollDownDistance + delta).coerceAtMost(500)
                    }
                    if (!tab.chromeCollapsed && chromeSettled && scrollY > 96 && tab.scrollDownDistance >= 128) {
                        tab.chromeCollapsed = true
                        tab.lastChromeTransitionAt = now
                        tab.scrollDownDistance = 0
                        tab.scrollUpDistance = 0
                    }
                } else if (delta < -2) {
                    if (tab.chromeCollapsed) {
                        tab.scrollUpDistance = (tab.scrollUpDistance - delta).coerceAtMost(500)
                    } else {
                        tab.scrollDownDistance = (tab.scrollDownDistance + delta * 2).coerceAtLeast(0)
                    }
                    if (tab.chromeCollapsed && chromeSettled && tab.scrollUpDistance >= 96) {
                        tab.chromeCollapsed = false
                        tab.lastChromeTransitionAt = now
                        tab.scrollUpDistance = 0
                        tab.scrollDownDistance = 0
                    }
                }
                tab.scrollY = scrollY
            }
        }
        session.promptDelegate = promptDelegate
        session.permissionDelegate = permissionDelegate
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(session: GeckoSession, url: String?, perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>, hasUserGesture: Boolean) {
                if (url != null) {
                    if (tab.url != url) {
                        tab.webAppManifest = null
                        tab.videoPlaying = false
                        tab.videoWidth = 0
                        tab.videoHeight = 0
                        tab.videoFrameUrl = ""
                        videoPortStates[session]?.clear()
                    }
                    tab.url = url
                    tab.session?.settings?.useTrackingProtection = isSiteProtectionEnabled(url)
                    if (selectedId == tab.id) updateCredentialContext()
                    persist()
                }
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) { tab.canBack = canGoBack }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) { tab.canForward = canGoForward }
            override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                val scheme = Uri.parse(request.uri).scheme
                val unsolicitedWindow = request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW &&
                    !request.hasUserGesture && !request.isDirectNavigation
                if (scheme !in setOf("http", "https", "about") && request.hasUserGesture) launchExternalUri(request.uri)
                return GeckoResult.fromValue(if (scheme in listOf("http", "https", "about") && !unsolicitedWindow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (screen != "browser" || selectedId != tab.id) return null
                val newTab = newTab(tab.private, focusHomeInput = false); newTab.url = uri
                // GeckoView opens the session returned here; using the normal helper
                // pre-opens it and crashes when Gecko handles the new window request.
                return GeckoResult.fromValue(newWindowSession(newTab))
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) { tab.title = title ?: tab.url; persist() }
            override fun onFirstContentfulPaint(session: GeckoSession) {
                if (tab.session === session) tab.paintGeneration++
            }
            override fun onWebAppManifest(session: GeckoSession, manifest: JSONObject) {
                if (tab.session === session && !tab.private) tab.webAppManifest = manifest
            }
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                downloadHandler?.invoke(response, tab.private) ?: run { response.body?.close(); notice = "Download is unavailable while the browser is closed." }
            }
        }
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onSessionStateChange(session: GeckoSession, state: GeckoSession.SessionState) {
                if (tab.private || tab.session !== session || tabs.none { it === tab }) return
                val serialized = runCatching { state.toString() }.getOrNull()
                tab.savedSessionState = serialized?.takeIf { it.isNotBlank() && it.length <= SESSION_STATE_MAX_CHARS }
                persist()
            }
            override fun onPageStart(session: GeckoSession, url: String) {
                tab.webAppManifest = null
                tab.webAppManifestUrl = null
                tab.loading = true
                tab.error = null
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                tab.loading = false
                if (!success) tab.error = "This page could not finish loading. Try reloading."
                else {
                    tab.capture?.invoke {}
                    if (!tab.private && isHttpPage(tab.url)) {
                    history.add(0, SavedPage(UUID.randomUUID().toString(), tab.title, tab.url)); persist()
                    }
                }
            }
        }
        tab.session = session
        if (openImmediately) {
            session.open(runtime)
            session.setPriorityHint(if (shouldKeepActive(tab)) GeckoSession.PRIORITY_HIGH else GeckoSession.PRIORITY_DEFAULT)
            session.setActive(shouldKeepActive(tab))
            val serializedState = tab.savedSessionState
            if (!tab.private && !serializedState.isNullOrBlank()) {
                tab.restoredSessionState = runCatching {
                    val restored = GeckoSession.SessionState.fromString(serializedState)
                        ?: throw IllegalArgumentException("Invalid Gecko session state")
                    session.restoreState(restored)
                    true
                }.getOrElse {
                    tab.savedSessionState = null
                    false
                }
            }
            pageControlsExtension?.let { attachPageControls(session, it) }
        }
        return session
    }
    fun toggleDesktop() {
        val current = selected ?: return
        val view = current.chromiumView ?: run { notice = "Open a web page before changing its layout."; return }
        current.desktopSite = !current.desktopSite
        val mobileAgent = android.webkit.WebSettings.getDefaultUserAgent(app)
        view.settings.userAgentString = if (current.desktopSite) {
            mobileAgent.replace(Regex("\\s\\(Linux; Android[^)]*\\)"), " (X11; Linux x86_64)")
                .replace(" Mobile Safari/", " Safari/").replace("; wv)", ")")
        } else null
        view.settings.useWideViewPort = current.desktopSite
        view.settings.loadWithOverviewMode = current.desktopSite
        view.reload()
    }
    fun bookmark() {
        val tab = selected ?: return
        if (tab.url.isBlank()) return
        if (tab.private) { notice = "Bookmarks from private tabs are not saved in this development build."; return }
        if (bookmarks.none { it.url == tab.url }) bookmarks.add(0, SavedPage(UUID.randomUUID().toString(), tab.title, tab.url))
        persist(); notice = "Bookmark saved"
    }
    fun removeBookmark(url: String) {
        val removed = bookmarks.filter { it.url == url }
        removed.forEach { markCloudDeleted("bookmarks", it.id) }
        if (bookmarks.removeAll { it.url == url }) {
            persist()
            notice = "Bookmark removed"
        }
    }

    fun removeBookmarkEntry(page: SavedPage) {
        markCloudDeleted("bookmarks", page.id)
        bookmarks.remove(page)
        persist()
    }

    fun removeHistoryEntry(page: SavedPage) {
        markCloudDeleted("history", page.id)
        history.remove(page)
        persist()
    }

    fun clearHistory() {
        history.forEach { markCloudDeleted("history", it.id) }
        history.clear()
        tabs.forEach { it.session?.purgeHistory() }
        persist()
    }

    private fun extractDirectWebUrl(text: String): String? {
        val match = Regex("(?:https?://|www\\.)[^\\s<>\\[\\]{}]+|\\b(?:[a-z0-9-]+\\.)+[a-z]{2,}(?:/[^\\s<>\\[\\]{}]*)?", RegexOption.IGNORE_CASE)
            .find(text)?.value?.trimEnd('.', ',', ';', ')', ']', '"', '\'') ?: return null
        return normalizeOpenUrl(match)
    }

    private fun normalizeOpenUrl(value: String): String? {
        val candidate = value.trim().let { if (it.startsWith("www.", true) || !it.contains("://")) "https://$it" else it }
        val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: return null
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        return candidate
    }

    private fun isHttpPage(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank()
    }

    fun updateProtection(enabled: Boolean) {
        trackingProtection = enabled
        tabs.forEach { tab -> tab.session?.settings?.useTrackingProtection = siteProtectionOverrides[protectionKey(tab.url)] ?: enabled }
        persist()
    }
    fun isSiteProtectionEnabled(url: String = selected?.url.orEmpty()): Boolean = siteProtectionOverrides[protectionKey(url)] ?: trackingProtection
    fun setSiteProtectionEnabled(url: String, enabled: Boolean) {
        val key = protectionKey(url) ?: return
        siteProtectionOverrides[key] = enabled
        tabs.filter { protectionKey(it.url) == key }.forEach { tab -> tab.session?.settings?.useTrackingProtection = enabled }
        selected?.takeIf { protectionKey(it.url) == key }?.session?.reload()
        persist()
    }
    private fun protectionKey(url: String): String? = Uri.parse(url).host?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    fun updateCookieProtection(enabled: Boolean) {
        cookieProtection = enabled
        privacyPreferences.edit().putBoolean("cookie_protection", enabled).apply()
        applyCookieBehavior()
    }
    fun updateBlockAllCookies(enabled: Boolean) {
        blockAllCookies = enabled
        privacyPreferences.edit().putBoolean("block_all_cookies", enabled).apply()
        applyCookieBehavior()
    }
    private fun cookieBehavior(): Int = when {
        blockAllCookies -> ContentBlocking.CookieBehavior.ACCEPT_NONE
        cookieProtection -> ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS
        else -> ContentBlocking.CookieBehavior.ACCEPT_ALL
    }
    private fun applyCookieBehavior() {
        val settings = runtime.settings.contentBlocking
        val behavior = cookieBehavior()
        settings.setCookieBehavior(behavior)
        settings.setCookieBehaviorPrivateMode(behavior)
        settings.setCookiePurging(cookieProtection || blockAllCookies)
    }
    fun clearCurrentSiteData() {
        val host = selected?.url?.let { Uri.parse(it).host }?.takeIf { it.isNotBlank() }
        if (host == null) { notice = "Open a website before clearing its data."; return }
        runtime.storageController.clearDataFromHost(host, StorageController.ClearFlags.SITE_DATA).accept({
            notice = "Cookies and site data cleared for $host. Reload the page to apply."
            selected?.session?.reload()
        }, { notice = "Could not clear data for this site. Please try again." })
    }
    fun updateHttpsOnly(enabled: Boolean) {
        httpsOnly = enabled
        persist()
    }
    fun clearBrowsingData(history: Boolean = true, cache: Boolean = true, cookiesAndSiteData: Boolean = true) {
        var flags = 0L
        if (cache) flags = flags or StorageController.ClearFlags.ALL_CACHES
        if (cookiesAndSiteData) flags = flags or StorageController.ClearFlags.SITE_DATA
        fun finish() {
            if (history) {
                this.history.forEach { markCloudDeleted("history", it.id) }
                this.history.clear()
                tabs.forEach { it.session?.purgeHistory() }
            }
            if (cache) clearThumbnailCache()
            persist()
            notice = when {
                history && cache && cookiesAndSiteData -> "History, cache, cookies, and site data cleared."
                history && cache -> "History and cache cleared."
                history && cookiesAndSiteData -> "History, cookies, and site data cleared."
                cache && cookiesAndSiteData -> "Cache, cookies, and site data cleared."
                history -> "Browsing history cleared."
                cache -> "Cache cleared."
                cookiesAndSiteData -> "Cookies and site data cleared."
                else -> "Nothing was selected."
            }
        }
        if (flags == 0L) finish()
        else runtime.storageController.clearData(flags).accept({ finish() }, { notice = "Could not clear the selected site data. Please try again." })
    }
    fun requestHidePageElement() {
        val tab = selected
        val session = tab?.session
        val host = protectionKey(tab?.url.orEmpty())
        if (tab == null || session == null || host == null || !isHttpPage(tab.url)) {
            notice = "Open a website and wait for it to finish loading first."
            return
        }
        if (tab.private) {
            notice = "Page-item hiding is unavailable in private tabs."
            return
        }
        if (pageControlsExtension == null) {
            notice = "Page controls are still starting. Try again in a moment."
            return
        }
        pendingElementPicks.add(session)
        val port = elementPickerPorts[session]
        if (port != null) {
            port.postMessage(JSONObject().put("type", "pick"))
        } else {
            notice = "The page picker is connecting. It will appear when the page controls are ready."
        }
    }
    fun hiddenPageElements(url: String = selected?.url.orEmpty()): List<String> =
        protectionKey(url)?.let { hiddenElementRules[it].orEmpty() }.orEmpty()

    fun removeHiddenPageElement(url: String, selector: String) {
        val host = protectionKey(url) ?: return
        val rules = hiddenElementRules[host].orEmpty().filterNot { it == selector }
        if (rules.isEmpty()) hiddenElementRules.remove(host) else hiddenElementRules[host] = rules
        tabs.filter { protectionKey(it.url) == host }.forEach(::sendElementRules)
        persist()
    }

    fun adjustPageZoom(delta: Int) {
        val tab = selected ?: return
        if (delta != -10 && delta != 10) return
        tab.zoomPercent = (tab.zoomPercent + delta).coerceIn(50, 200)
        tab.chromiumView?.settings?.textZoom = tab.zoomPercent
    }

    fun resetPageZoom() {
        val tab = selected ?: return
        if (tab.zoomPercent == 100) return
        tab.zoomPercent = 100
        tab.chromiumView?.settings?.textZoom = 100
    }

    private fun initializePageControls() {
        try {
            runtime.webExtensionController.ensureBuiltIn(
                "resource://android/assets/breeze_page_controls/",
                PAGE_CONTROLS_EXTENSION_ID,
            ).accept({ extension ->
                pageControlsExtension = extension
                extension?.setMessageDelegate(pageControlsDelegate, PAGE_CONTROLS_NATIVE_APP)
                pageControlsReady.complete(extension)
                if (extension != null) tabs.forEach { tab -> tab.session?.let { attachPageControls(it, extension) } }
            }, {
                pageControlsReady.complete(null)
                notice = "Page controls could not start. Browser protection still works."
            })
        } catch (_: Exception) {
            pageControlsReady.complete(null)
            notice = "Page controls could not start. Browser protection still works."
        }
    }

    private fun attachPageControls(session: GeckoSession, extension: WebExtension) {
        runCatching {
            session.webExtensionController.setMessageDelegate(extension, pageControlsDelegate, PAGE_CONTROLS_NATIVE_APP)
        }
    }

    private fun sendElementRules(tab: LiveTab, messageType: String = "apply", pick: Boolean = false) {
        val host = protectionKey(tab.url) ?: return
        val session = tab.session ?: return
        val port = elementPickerPorts[session] ?: return
        runCatching {
            port.postMessage(
                JSONObject()
                    .put("type", messageType)
                    .put("host", Uri.parse(tab.url).host.orEmpty().lowercase())
                    .put("selectors", JSONArray(if (tab.private) emptyList() else hiddenElementRules[host].orEmpty()))
                    .put("zoomPercent", tab.zoomPercent.coerceIn(50, 200))
                    .put("pick", pick),
            )
        }
    }

    private fun isSafeElementSelector(selector: String): Boolean =
        selector.length <= MAX_HIDDEN_SELECTOR_LENGTH && HIDDEN_SELECTOR_PATTERN.matches(selector)
    fun closeAllTabs(private: Boolean) {
        val closing = tabs.filter { it.private == private }
        if (closing.isEmpty()) return
        val selectedWasClosed = closing.any { it.id == selectedId }
        closing.forEach { tab ->
            if (!tab.private) markCloudDeleted("tabs", tab.id)
            tab.chromiumView?.let { view ->
                tab.chromiumView = null
                runCatching { view.stopLoading(); view.loadUrl("about:blank"); view.clearHistory(); view.removeAllViews(); view.destroy() }
            }
            tab.session?.let { session ->
                elementPickerPorts.remove(session)
                pageControlPorts.remove(session)?.toList()?.forEach { it.disconnect() }
                videoPortStates.remove(session)
                pendingElementPicks.remove(session)
                session.close()
            }
            tab.session = null
            deleteThumbnail(tab)
        }
        tabs.removeAll { it.private == private }
        if (private) runCatching { privateProfileCleaner?.invoke() }
        if (selectedWasClosed) {
            selectedId = ""
            homeInputFocusTabId = null
            isPictureInPicture = false
            newTab(private, focusHomeInput = false)
        } else {
            updateSessionPriorities()
            persist()
        }
    }
    fun saveThumbnail(tab: LiveTab, bitmap: android.graphics.Bitmap) {
        if (tab.private || bitmap.isRecycled) return
        tab.thumbnail = bitmap
        val tabId = tab.id
        scope.launch {
            thumbnailLock.withLock {
                withContext(Dispatchers.IO) { thumbnailStore.save(tabId, bitmap) }
            }
        }
    }
    fun loadThumbnail(tab: LiveTab) {
        if (tab.private || tab.thumbnail != null) return
        val tabId = tab.id
        scope.launch {
            val bitmap = thumbnailLock.withLock { withContext(Dispatchers.IO) { thumbnailStore.load(tabId) } }
            if (bitmap != null && tab.thumbnail == null && tabs.any { it === tab } && !tab.private) tab.thumbnail = bitmap
        }
    }
    private fun deleteThumbnail(tab: LiveTab) {
        tab.thumbnail = null
        val tabId = tab.id
        scope.launch { thumbnailLock.withLock { withContext(Dispatchers.IO) { thumbnailStore.delete(tabId) } } }
    }
    private fun clearThumbnailCache() {
        tabs.forEach { it.thumbnail = null }
        scope.launch { thumbnailLock.withLock { withContext(Dispatchers.IO) { thumbnailStore.clear() } } }
    }
    fun saveDownload(uri: String, name: String) {
        // Private downloads are saved by explicit file picker, but never retained in browser history.
        downloads.add(0, SavedDownload(UUID.randomUUID().toString(), name, uri)); persist()
    }
    fun removeDownload(id: String) { downloads.removeAll { it.id == id }; persist() }
    fun resolveExactAlarmPrompt(openSettings: Boolean) {
        showExactAlarmPrompt = false
        privacyPreferences.edit().putBoolean("exact_alarm_prompt_seen", true).apply()
        if (openSettings) {
            val intent = com.froydinger.breeze.notifications.ReminderScheduler.exactAlarmSettingsIntent(app)
            if (intent != null) runCatching { app.startActivity(intent) }
                .onFailure { notice = "Open Android Settings → Apps → Breeze → Alarms & reminders to allow on-time reminders." }
        }
    }

    fun rescheduleReminders() {
        reminders.forEach { com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, it) }
    }

    suspend fun setCloudSyncEnabled(collection: String, enabled: Boolean): Int {
        cloudAccount.setPreference(collection, enabled)
        val synced = if (enabled) cloudSync.syncNow() else 0
        if (collection == "reminders") {
            if (enabled) registerReminderPushIfAllowed()
            else com.froydinger.breeze.notifications.ReminderPushRegistration.disable(app, cloudAccount)
        }
        return synced
    }

    suspend fun syncCloudNow(): Int = cloudSync.syncNow()

    suspend fun syncCloudCollection(collection: String): Int = cloudSync.syncCollection(collection)

    fun registerReminderPushIfAllowed() {
        com.froydinger.breeze.notifications.ReminderPushRegistration.registerIfAllowed(app, cloudAccount)
    }

    suspend fun signOutCloud() {
        com.froydinger.breeze.notifications.ReminderPushRegistration.disable(app, cloudAccount)
        cloudAccount.signOut()
        clearSyncedLocalData()
    }

    suspend fun deleteCloudAccount() {
        com.froydinger.breeze.notifications.ReminderPushRegistration.disable(app, cloudAccount)
        cloudAccount.deleteAccount()
        clearSyncedLocalData()
    }

    /** Clears synced browser data after sign-out while preserving the local password vault. */
    fun clearSyncedLocalData() {
        tabs.toList().forEach { tab ->
            tab.chromiumView?.let { view ->
                tab.chromiumView = null
                runCatching { view.stopLoading(); view.loadUrl("about:blank"); view.removeAllViews(); view.destroy() }
            }
            tab.session?.let { session ->
                elementPickerPorts.remove(session)
                pageControlPorts.remove(session)?.toList()?.forEach { it.disconnect() }
                videoPortStates.remove(session)
                pendingElementPicks.remove(session)
                session.close()
            }
            deleteThumbnail(tab)
        }
        tabs.clear()
        runCatching { privateProfileCleaner?.invoke() }
        reminders.forEach { com.froydinger.breeze.notifications.ReminderScheduler.cancel(app, it.id) }
        bookmarks.clear()
        history.clear()
        reminders.clear()
        chats.clear()
        selectedId = ""
        screen = "browser"
        historyInitialFilter = "All"
        cloudDeletedIds.clear()
        cloudEntryVersions.clear()
        newTab(focusHomeInput = false)
        persist()
    }

    /** Exports browser data only; the password vault, auth tokens and site credentials never enter this file. */
    fun exportAccountData(): JSONObject = snapshot().let { exported ->
        exported.put("exportedAt", System.currentTimeMillis())
        exported.put("exportNote", "Password vault contents and account tokens are excluded. Sync is optional and encrypted in transit.")
        exported.optJSONArray("tabs")?.let { rows ->
            for (index in 0 until rows.length()) rows.optJSONObject(index)?.remove("sessionState")
        }
        exported.optJSONArray("chats")?.let { rows ->
            for (index in 0 until rows.length()) rows.optJSONObject(index)?.remove("images")
        }
        exported
    }

    fun addReminder(title: String, dueAt: Long, repeat: ReminderRepeat = ReminderRepeat.NONE): LocalReminder {
        val repeatDay = java.time.Instant.ofEpochMilli(dueAt).atZone(java.time.ZoneId.systemDefault()).dayOfMonth
        val reminder = LocalReminder(title = title.trim(), dueAt = dueAt, repeat = repeat, repeatDayOfMonth = repeatDay)
        reminders.add(reminder)
        persist()
        com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, reminder)
        return reminder
    }
    fun removeReminder(id: String) {
        markCloudDeleted("reminders", id)
        reminders.removeAll { it.id == id }
        com.froydinger.breeze.notifications.ReminderScheduler.cancel(app, id)
        persist()
    }
    suspend fun completeReminder(id: String): Boolean {
        val index = reminders.indexOfFirst { it.id == id }
        if (index < 0) return false
        val reminder = reminders[index]
        if (reminder.repeat != ReminderRepeat.NONE) return false
        reminders[index] = reminder.copy(deliveredAt = System.currentTimeMillis())
        if (!persistImmediately()) {
            reminders[index] = reminder
            return false
        }
        com.froydinger.breeze.notifications.ReminderScheduler.cancel(app, id)
        return true
    }

    suspend fun advanceReminderOccurrence(id: String, dueAt: Long): Boolean {
        val index = reminders.indexOfFirst { it.id == id }
        if (index < 0) return false
        val previous = reminders[index]
        val updated = previous.copy(dueAt = dueAt)
        reminders[index] = updated
        if (!persistImmediately()) {
            reminders[index] = previous
            return false
        }
        com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, updated)
        return true
    }
    fun openDownload(entry: SavedDownload) {
        try {
            val uri = Uri.parse(entry.uri)
            app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, app.contentResolver.getType(uri) ?: "*/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { notice = "This file cannot be opened. It may have moved, or need another app." }
    }
    fun share(): Intent? = selected?.url?.takeIf { it.isNotBlank() }?.let { Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, it), "Share page") }
    fun resolveExternalAppPrompt(openApp: Boolean) {
        val prompt = externalAppLaunchPrompt ?: return
        externalAppLaunchPrompt = null
        if (openApp) {
            prompt.intent.dataString?.let(::noteExternalAppHandoff)
            runCatching { app.startActivity(prompt.intent) }
                .onFailure {
                    prompt.intent.dataString?.let(::clearExternalAppHandoff)
                    openPromptFallback(prompt)
                }
        } else {
            openPromptFallback(prompt)
        }
    }
    fun noteExternalAppHandoff(url: String) {
        val key = externalAppHandoffKey(Uri.parse(url)) ?: return
        recentExternalAppHandoff = ExternalAppHandoff(key, android.os.SystemClock.elapsedRealtime())
    }
    fun clearExternalAppHandoff(url: String) {
        val key = externalAppHandoffKey(Uri.parse(url)) ?: return
        if (recentExternalAppHandoff?.originAndPath == key) recentExternalAppHandoff = null
    }
    private fun shouldOpenExternalAppReturnInBreeze(uri: Uri): Boolean {
        val pending = recentExternalAppHandoff ?: return false
        val age = android.os.SystemClock.elapsedRealtime() - pending.startedAtElapsedMs
        if (age !in 0..120_000) {
            recentExternalAppHandoff = null
            return false
        }
        if (pending.originAndPath != externalAppHandoffKey(uri)) return false
        recentExternalAppHandoff = pending.copy(returnedToBreeze = true)
        return true
    }
    fun shouldSuppressOpenInAppBanner(url: String): Boolean {
        val pending = recentExternalAppHandoff ?: return false
        val age = android.os.SystemClock.elapsedRealtime() - pending.startedAtElapsedMs
        if (age !in 0..120_000) {
            recentExternalAppHandoff = null
            return false
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return pending.returnedToBreeze && pending.originAndPath == externalAppHandoffKey(uri)
    }
    private fun externalAppHandoffKey(uri: Uri): String? {
        val scheme = uri.scheme?.lowercase()?.takeIf { it in setOf("http", "https") } ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val path = uri.encodedPath.orEmpty().ifBlank { "/" }.trimEnd('/').ifBlank { "/" }
        return "$scheme://$host$path"
    }
    private fun openPromptFallback(prompt: ExternalAppLaunchPrompt) {
        val fallback = prompt.fallbackUrl ?: return
        if (prompt.fallbackInNewTab) openExternalUrl(fallback) else navigate(fallback)
    }
    private fun askBeforeOpeningExternalApp(
        appName: String,
        host: String?,
        intent: Intent,
        fallbackUrl: String?,
        fallbackInNewTab: Boolean,
    ) {
        if (externalAppLaunchPrompt != null) return
        externalAppLaunchPrompt = ExternalAppLaunchPrompt(
            appName = appName,
            host = host?.removePrefix("www."),
            intent = intent,
            fallbackUrl = fallbackUrl,
            fallbackInNewTab = fallbackInNewTab,
        )
    }
    private fun findExternalAppDestination(intent: Intent): com.froydinger.breeze.ui.NativeAppDestination? {
        val manager = app.packageManager
        val flags = android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        val mainPackage = app.packageName.removeSuffix(".dev")
        val breezePackages = setOf(mainPackage, "$mainPackage.dev")
        fun webIntent(uri: Uri) = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val browsers = runCatching {
            manager.queryIntentActivities(webIntent(Uri.parse("https://example.com/")), flags)
                .map { it.activityInfo.packageName }.toSet()
        }.getOrDefault(emptySet())
        val packageName = intent.`package`
        val queryIntent = Intent(intent)
        queryIntent.data?.takeIf {
            it.scheme in setOf("http", "https") && it.path.isNullOrEmpty()
        }?.let { queryIntent.data = it.buildUpon().encodedPath("/").build() }
        val resolved = runCatching {
            manager.queryIntentActivities(queryIntent, flags).asSequence()
                .filter { it.activityInfo.exported && it.activityInfo.enabled }
                .filter { it.activityInfo.packageName !in breezePackages && it.activityInfo.packageName !in browsers }
                .filter { packageName == null || it.activityInfo.packageName == packageName }
                .sortedByDescending { it.priority }
                .firstOrNull()
        }.getOrNull() ?: return null
        return com.froydinger.breeze.ui.NativeAppDestination(
            name = runCatching { resolved.loadLabel(manager).toString() }.getOrDefault("another app"),
            component = android.content.ComponentName(resolved.activityInfo.packageName, resolved.activityInfo.name),
        )
    }
    private fun promptForExternalApp(
        intent: Intent,
        host: String?,
        fallbackUrl: String?,
        fallbackInNewTab: Boolean,
    ) {
        scope.launch {
            val destination = withContext(Dispatchers.IO) {
                runCatching { findExternalAppDestination(intent) }.getOrNull()
            }
            if (destination == null) {
                if (fallbackUrl != null) {
                    if (fallbackInNewTab) openExternalUrl(fallbackUrl) else navigate(fallbackUrl)
                } else {
                    val packageLabel = intent.`package`?.let { packageName ->
                        runCatching { app.packageManager.getApplicationInfo(packageName, 0).loadLabel(app.packageManager).toString() }.getOrNull()
                    }
                    askBeforeOpeningExternalApp(packageLabel ?: "another app", host, intent, null, fallbackInNewTab)
                }
                return@launch
            }
            intent.component = destination.component
            askBeforeOpeningExternalApp(destination.name, host, intent, fallbackUrl, fallbackInNewTab)
        }
    }
    fun launchExternalUri(uriText: String) {
        val uri = Uri.parse(uriText)
        if (uri.scheme.equals("intent", ignoreCase = true)) {
            val parsed = runCatching { Intent.parseUri(uriText, Intent.URI_INTENT_SCHEME) }.getOrNull()
                ?: return
            val fallback = parsed.getStringExtra("browser_fallback_url")
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?.takeIf { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() }
            parsed.removeExtra("browser_fallback_url")
            parsed.component = null
            parsed.selector = null
            parsed.action = Intent.ACTION_VIEW
            if (parsed.data?.scheme?.lowercase() in setOf("javascript", "data", "file", "content", "about", "blob")) return
            parsed.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER
            parsed.addCategory(Intent.CATEGORY_BROWSABLE)
            val siteHost = fallback?.host ?: parsed.data?.host
            promptForExternalApp(parsed, siteHost, fallback?.toString(), fallbackInNewTab = false)
            return
        }
        val action = when (uri.scheme?.lowercase()) {
            "mailto", "sms" -> Intent.ACTION_SENDTO
            "tel" -> Intent.ACTION_DIAL
            "geo", "market" -> Intent.ACTION_VIEW
            "javascript", "data", "file", "content", "about", "blob" -> return
            else -> Intent.ACTION_VIEW
        }
        val intent = Intent(action, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .addCategory(Intent.CATEGORY_BROWSABLE)
        if (uri.scheme?.lowercase() !in setOf("mailto", "sms", "tel", "geo", "market")) {
            intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
            promptForExternalApp(intent, uri.host, null, fallbackInNewTab = false)
            return
        }
        runCatching { app.startActivity(intent) }.onFailure { notice = "No installed app can open this link." }
    }
    fun persist() {
        if (!ready || writeBlocked) return
        val syncAfterSave = !applyingCloudSnapshot
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(250)
            val state = snapshot()
            try {
                withContext(Dispatchers.IO) { store.save(state) }
                if (syncAfterSave) scheduleCloudSync(true)
            }
            catch (e: Exception) { notice = "Changes could not be saved. ${e.javaClass.simpleName}" }
        }
    }
    suspend fun persistImmediately(): Boolean {
        if (!ready || writeBlocked) return false
        val syncAfterSave = !applyingCloudSnapshot
        saveJob?.cancel()
        saveJob = null
        val current = snapshot()
        return try {
            withContext(Dispatchers.IO) { store.save(current) }
            if (syncAfterSave) scheduleCloudSync(true)
            true
        } catch (e: Exception) {
            notice = "Changes could not be saved. ${e.javaClass.simpleName}"
            false
        }
    }

    private fun markCloudDeleted(collection: String, id: String) {
        if (id.isBlank() || collection !in CloudSyncPreferences.COLLECTIONS) return
        cloudDeletedIds.getOrPut(collection) { linkedSetOf() }.add(id)
        cloudEntryVersions.remove("$collection:$id")
    }

    private fun versionCloudEntry(collection: String, raw: JSONObject): JSONObject {
        val id = raw.optString("id")
        if (id.isBlank()) return JSONObject(raw.toString())
        val fingerprint = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toString().toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        val key = "$collection:$id"
        val previous = cloudEntryVersions[key]
        val updatedAt = previous?.takeIf { it.fingerprint == fingerprint }?.updatedAt ?: System.currentTimeMillis()
        cloudEntryVersions[key] = CloudEntryVersion(fingerprint, updatedAt)
        return JSONObject(raw.toString()).put("_updatedAt", updatedAt)
    }

    private fun recordCloudVersion(collection: String, entry: JSONObject) {
        val raw = JSONObject(entry.toString()).also { it.remove("_updatedAt") }
        val id = raw.optString("id")
        if (id.isBlank()) return
        val fingerprint = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toString().toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        cloudEntryVersions["$collection:$id"] = CloudEntryVersion(fingerprint, entry.optLong("_updatedAt", System.currentTimeMillis()))
    }

    fun cloudCollectionSnapshot(collection: String): JSONObject {
        require(collection in CloudSyncPreferences.COLLECTIONS)
        val rawEntries = when (collection) {
            "bookmarks" -> bookmarks.map { page -> JSONObject().put("id", page.id).put("title", page.title).put("url", page.url).put("time", page.time) }
            "history" -> history.filter { isHttpPage(it.url) }.map { page -> JSONObject().put("id", page.id).put("title", page.title).put("url", page.url).put("time", page.time) }
            "tabs" -> tabs.filterNot { it.private }.map { tab -> JSONObject().put("id", tab.id).put("title", tab.title).put("url", tab.url.takeIf(::isCloudTabUrl).orEmpty()).put("lastAccessedAt", tab.lastAccessedAt) }
            "reminders" -> reminders.map { reminder -> JSONObject()
                .put("id", reminder.id).put("title", reminder.title).put("dueAt", reminder.dueAt)
                .put("repeat", reminder.repeat.name).put("repeatDayOfMonth", reminder.repeatDayOfMonth)
                .put("deliveredAt", reminder.deliveredAt ?: JSONObject.NULL) }
            else -> emptyList()
        }
        return JSONObject().put("formatVersion", 1)
            .put("entries", JSONArray().apply { rawEntries.forEach { put(versionCloudEntry(collection, it)) } })
            .put("deletedIds", JSONArray(cloudDeletedIds[collection].orEmpty().toList()))
    }

    /** Merges a selected cloud collection with local data and applies the result without losing either side. */
    fun mergeCloudCollection(collection: String, remote: JSONObject): JSONObject {
        require(collection in CloudSyncPreferences.COLLECTIONS)
        val local = cloudCollectionSnapshot(collection)
        val tombstones = linkedSetOf<String>().apply {
            local.optJSONArray("deletedIds")?.let { values -> for (i in 0 until values.length()) values.optString(i).takeIf(String::isNotBlank)?.let(::add) }
            remote.optJSONArray("deletedIds")?.let { values -> for (i in 0 until values.length()) values.optString(i).takeIf(String::isNotBlank)?.let(::add) }
        }
        val merged = linkedMapOf<String, JSONObject>()
        fun collect(source: JSONArray?) {
            if (source == null) return
            for (index in 0 until source.length()) {
                val entry = source.optJSONObject(index) ?: continue
                val id = entry.optString("id")
                if (id.isBlank() || id in tombstones || !validCloudEntry(collection, entry)) continue
                val previous = merged[id]
                merged[id] = if (previous == null) JSONObject(entry.toString()) else mergeCloudEntry(previous, entry)
            }
        }
        collect(local.optJSONArray("entries"))
        collect(remote.optJSONArray("entries"))
        tombstones.forEach { merged.remove(it) }
        tombstones.forEach { cloudEntryVersions.remove("$collection:$it") }
        val entries = merged.values.sortedByDescending { cloudSortTime(collection, it) }
        entries.forEach { recordCloudVersion(collection, it) }
        cloudDeletedIds[collection] = tombstones
        applyingCloudSnapshot = true
        try {
            applyCloudEntries(collection, entries, tombstones)
            persist()
        } finally {
            applyingCloudSnapshot = false
        }
        return JSONObject().put("formatVersion", 1)
            .put("entries", JSONArray().apply { entries.forEach { put(it) } })
            .put("deletedIds", JSONArray(tombstones.toList()))
    }

    private fun validCloudEntry(collection: String, entry: JSONObject): Boolean {
        val id = entry.optString("id")
        if (id.length !in 1..128) return false
        if (collection == "tabs" && entry.optString("url").isBlank()) return true
        if (collection in setOf("bookmarks", "history", "tabs")) return isCloudTabUrl(entry.optString("url"))
        if (collection == "reminders") return entry.optString("title").isNotBlank() && entry.optLong("dueAt") > 0L
        return true
    }

    private fun isCloudTabUrl(url: String): Boolean = url.length <= 4096 && runCatching {
        val parsed = Uri.parse(url)
        parsed.scheme in listOf("http", "https") && !parsed.host.isNullOrBlank()
    }.getOrDefault(false)

    private fun cloudSortTime(collection: String, entry: JSONObject): Long = when (collection) {
        "tabs" -> entry.optLong("lastAccessedAt")
        "reminders" -> entry.optLong("dueAt")
        else -> entry.optLong("time")
    }

    private fun mergeCloudEntry(local: JSONObject, remote: JSONObject): JSONObject {
        val newer = if (remote.optLong("_updatedAt") > local.optLong("_updatedAt")) remote else local
        return JSONObject(newer.toString())
    }

    private fun applyCloudEntries(collection: String, entries: List<JSONObject>, tombstones: Set<String>) {
        fun page(entry: JSONObject) = SavedPage(entry.optString("id"), entry.optString("title"), entry.optString("url"), entry.optLong("time", System.currentTimeMillis()))
        when (collection) {
            "bookmarks" -> {
                bookmarks.clear()
                entries.filter { isCloudTabUrl(it.optString("url")) }.forEach { bookmarks.add(page(it)) }
            }
            "history" -> {
                history.clear()
                entries.filter { isCloudTabUrl(it.optString("url")) }.forEach { history.add(page(it)) }
            }
            "tabs" -> {
                tabs.filter { !it.private && it.id in tombstones }.toList().forEach(::close)
                entries.filterNot { it.optString("id") in tombstones }.forEach { entry ->
                    val id = entry.optString("id")
                    val url = entry.optString("url")
                    val tab = tabs.firstOrNull { it.id == id && !it.private } ?: LiveTab(id).also { tabs.add(it) }
                    if (entry.optLong("lastAccessedAt") >= tab.lastAccessedAt || tab.url.isBlank()) {
                        tab.url = url
                        tab.title = entry.optString("title", "New tab").ifBlank { "New tab" }
                        tab.lastAccessedAt = entry.optLong("lastAccessedAt", System.currentTimeMillis())
                        tab.restoredSessionState = false
                        tab.savedSessionState = null
                    }
                }
                if (tabs.none { it.id == selectedId }) selectedId = tabs.firstOrNull { !it.private }?.id.orEmpty()
                if (tabs.isEmpty()) newTab(focusHomeInput = false)
                updateSessionPriorities()
            }
            "reminders" -> {
                val previousIds = reminders.mapTo(mutableSetOf()) { it.id }
                val parsed = entries.mapNotNull { entry ->
                    runCatching {
                        val due = entry.optLong("dueAt")
                        val repeat = runCatching { ReminderRepeat.valueOf(entry.optString("repeat", "NONE")) }.getOrDefault(ReminderRepeat.NONE)
                        val day = entry.optInt("repeatDayOfMonth").takeIf { it in 1..31 }
                            ?: java.time.Instant.ofEpochMilli(due).atZone(java.time.ZoneId.systemDefault()).dayOfMonth
                        val delivered = entry.optLong("deliveredAt").takeIf { it > 0L }
                        LocalReminder(entry.optString("id"), entry.optString("title"), due, repeat, day, delivered)
                    }.getOrNull()
                }
                reminders.clear(); reminders.addAll(parsed)
                (previousIds - parsed.map { it.id }.toSet()).forEach { com.froydinger.breeze.notifications.ReminderScheduler.cancel(app, it) }
                parsed.forEach { com.froydinger.breeze.notifications.ReminderScheduler.schedule(app, it) }
            }
        }
    }

    private fun scheduleCloudSync(allowed: Boolean) {
        if (!allowed || !cloudAccount.configured || !cloudAccount.signedIn ||
            CloudSyncPreferences.COLLECTIONS.none { cloudAccount.preferences.enabled(it) }) return
        cloudSyncJob?.cancel()
        cloudSyncJob = scope.launch {
            delay(1_500)
            runCatching { cloudSync.syncNow() }
                .onSuccess { cloudAccount.syncStatus = "Synced just now" }
                .onFailure { cloudAccount.syncStatus = "Sync paused until connected" }
        }
    }

    private fun snapshot(): JSONObject = JSONObject().apply {
        put("httpsOnly", httpsOnly)
        put("reminders", JSONArray().apply { reminders.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("dueAt", it.dueAt).put("repeat", it.repeat.name).put("repeatDayOfMonth", it.repeatDayOfMonth).put("deliveredAt", it.deliveredAt ?: JSONObject.NULL)) } })
        put("downloads", JSONArray().apply { downloads.forEach { put(JSONObject().put("id",it.id).put("name",it.name).put("uri",it.uri).put("time",it.time)) } })
        put("schema", 1); put("selectedId", selected?.takeUnless { it.private }?.id ?: "")
        put("theme", theme.name); put("engine", engine.id); put("wallpaper", wallpaper); put("glass", glass); put("protection", trackingProtection)
        put("tabs", JSONArray().apply {
            tabs.filterNot { it.private }.forEach { tab ->
                put(JSONObject()
                    .put("id", tab.id)
                    .put("url", tab.url)
                    .put("title", tab.title)
                    .put("lastAccessedAt", tab.lastAccessedAt)
                    .put("sessionState", tab.savedSessionState?.takeIf { it.length <= SESSION_STATE_MAX_CHARS } ?: JSONObject.NULL))
            }
        })
        fun pages(pages: List<SavedPage>) = JSONArray().apply { pages.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("url", it.url).put("time", it.time)) } }
        put("history", pages(history)); put("bookmarks", pages(bookmarks))
        put("pinnedSites", JSONArray().apply { pinnedSites.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("url", it.url)) } })
        put("siteProtectionOverrides", JSONObject().apply { siteProtectionOverrides.forEach { (site, enabled) -> put(site, enabled) } })
        put("hiddenElementRules", JSONObject().apply {
            hiddenElementRules.forEach { (site, selectors) -> put(site, JSONArray(selectors.filter(::isSafeElementSelector).take(MAX_HIDDEN_ELEMENTS_PER_SITE))) }
        })
        put("cloudDeletedIds", JSONObject().apply {
            cloudDeletedIds.forEach { (collection, ids) -> put(collection, JSONArray(ids.toList())) }
        })
        put("cloudEntryVersions", JSONObject().apply {
            cloudEntryVersions.forEach { (key, version) ->
                val separator = key.indexOf(':')
                if (separator <= 0) return@forEach
                val collection = key.substring(0, separator)
                val id = key.substring(separator + 1)
                val group = optJSONObject(collection) ?: JSONObject().also { put(collection, it) }
                group.put(id, JSONObject().put("fingerprint", version.fingerprint).put("updatedAt", version.updatedAt))
            }
        })
        put("chats", JSONArray().apply { chats.forEach { chat -> put(JSONObject().put("id", chat.id).put("title", chat.title).put("time", chat.time).put("pendingReminderPrompt", chat.pendingReminderPrompt).put("finishedReplies", JSONArray(chat.finishedReplies.toList())).put("messages", JSONArray().apply { chat.messages.forEach { put(JSONObject().put("role", it.first).put("text", it.second)) } }).put("images", JSONArray().apply { chat.imagePreviews.forEach { (index, uri) -> put(JSONObject().put("index", index).put("uri", uri)) } }).put("sources", JSONArray().apply { chat.sources.forEach { put(JSONObject().put("title",it.first).put("url",it.second)) } })) } })
    }
    private fun restore(state: JSONObject) {
        state.optJSONObject("cloudDeletedIds")?.let { groups ->
            val collections = groups.keys()
            while (collections.hasNext()) {
                val collection = collections.next()
                if (collection !in CloudSyncPreferences.COLLECTIONS) continue
                val ids = groups.optJSONArray(collection) ?: continue
                cloudDeletedIds[collection] = linkedSetOf<String>().apply {
                    for (i in 0 until ids.length()) ids.optString(i).takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
        state.optJSONObject("cloudEntryVersions")?.let { groups ->
            val collections = groups.keys()
            while (collections.hasNext()) {
                val collection = collections.next()
                if (collection !in CloudSyncPreferences.COLLECTIONS) continue
                val values = groups.optJSONObject(collection) ?: continue
                val ids = values.keys()
                while (ids.hasNext()) {
                    val id = ids.next()
                    val value = values.optJSONObject(id) ?: continue
                    val fingerprint = value.optString("fingerprint")
                    val updatedAt = value.optLong("updatedAt")
                    if (id.isNotBlank() && fingerprint.isNotBlank() && updatedAt > 0L) cloudEntryVersions["$collection:$id"] = CloudEntryVersion(fingerprint, updatedAt)
                }
            }
        }
        httpsOnly = state.optBoolean("httpsOnly", true)
        theme = runCatching { ThemeMode.valueOf(state.optString("theme")) }.getOrDefault(ThemeMode.SYSTEM)
        engine = SearchEngine.fromId(state.optString("engine")); wallpaper = state.optString("wallpaper", "teal_facets"); glass = state.optBoolean("glass", true); trackingProtection = state.optBoolean("protection", true)
        state.optJSONObject("siteProtectionOverrides")?.let { overrides ->
            val keys = overrides.keys()
            while (keys.hasNext()) {
                val site = keys.next()
                if (site.matches(Regex("[a-z0-9.-]{1,253}"))) siteProtectionOverrides[site] = overrides.optBoolean(site, true)
            }
        }
        state.optJSONObject("hiddenElementRules")?.let { sites ->
            val keys = sites.keys()
            while (keys.hasNext()) {
                val site = keys.next()
                if (!site.matches(Regex("[a-z0-9.-]{1,253}"))) continue
                val selectors = sites.optJSONArray(site) ?: continue
                val valid = buildList {
                    for (index in 0 until selectors.length()) {
                        val selector = selectors.optString(index)
                        if (isSafeElementSelector(selector) && selector !in this && size < MAX_HIDDEN_ELEMENTS_PER_SITE) add(selector)
                    }
                }
                if (valid.isNotEmpty()) hiddenElementRules[site] = valid
            }
        }
        fun JSONArray?.each(action: (JSONObject) -> Unit) { if (this != null) for (i in 0 until length()) optJSONObject(i)?.let(action) }
        state.optJSONArray("tabs").each { obj ->
            tabs.add(LiveTab(obj.getString("id")).apply {
                url = obj.optString("url")
                title = obj.optString("title", "New tab")
                lastAccessedAt = obj.optLong("lastAccessedAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
                savedSessionState = obj.optString("sessionState").takeIf { it.isNotBlank() && it != "null" && it.length <= SESSION_STATE_MAX_CHARS }
            })
        }
        tabs.sortByDescending { it.lastAccessedAt }
        selectedId = state.optString("selectedId").takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id.orEmpty()
        val nonPrivateTabs = tabs.filterNot { it.private }
        val selectedThumbnail = nonPrivateTabs.firstOrNull { it.id == selectedId }?.let(::listOf).orEmpty()
        val restoreThumbnails = (nonPrivateTabs.takeLast(5) + selectedThumbnail).distinctBy { it.id }
        scope.launch {
            val restored = thumbnailLock.withLock {
                withContext(Dispatchers.IO) {
                    thumbnailStore.retain(nonPrivateTabs.mapTo(mutableSetOf()) { it.id })
                    restoreThumbnails.mapNotNull { tab -> thumbnailStore.load(tab.id)?.let { tab to it } }
                }
            }
            restored.forEach { (tab, bitmap) ->
                if (tabs.any { it === tab } && tab.thumbnail == null && !tab.private) tab.thumbnail = bitmap
            }
        }
        fun pages(name: String, target: SnapshotStateList<SavedPage>) { state.optJSONArray(name).each { target.add(SavedPage(it.getString("id"), it.getString("title"), it.getString("url"), it.optLong("time"))) } }
        state.optJSONArray("downloads").each { downloads.add(SavedDownload(it.getString("id"),it.getString("name"),it.getString("uri"),it.optLong("time"))) }
        state.optJSONArray("reminders").each {
            val repeat = runCatching { ReminderRepeat.valueOf(it.optString("repeat", "NONE")) }.getOrDefault(ReminderRepeat.NONE)
            val dueAt = it.optLong("dueAt")
            val fallbackDay = runCatching { java.time.Instant.ofEpochMilli(dueAt).atZone(java.time.ZoneId.systemDefault()).dayOfMonth }.getOrDefault(1)
            val deliveredAt = it.optLong("deliveredAt").takeIf { value -> value > 0L }
            reminders.add(LocalReminder(it.getString("id"), it.getString("title"), dueAt, repeat, it.optInt("repeatDayOfMonth", fallbackDay), deliveredAt))
        }
        pages("history", history); pages("bookmarks", bookmarks)
        if (state.has("pinnedSites")) {
            state.optJSONArray("pinnedSites").each { obj ->
                val url = obj.optString("url")
                val uri = Uri.parse(url)
                if (uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank()) {
                    pinnedSites.add(PinnedSite(obj.optString("id", UUID.randomUUID().toString()), obj.optString("title", uri.host.orEmpty()), url))
                }
            }
        } else {
            pinnedSites.addAll(defaultPinnedSites())
        }
        state.optJSONArray("chats").each { obj -> chats.add(LocalChat(obj.getString("id"), obj.getString("title"), obj.optLong("time", System.currentTimeMillis())).apply { pendingReminderPrompt = obj.optString("pendingReminderPrompt"); obj.optJSONArray("finishedReplies")?.let { indices -> for (i in 0 until indices.length()) finishedReplies.add(indices.optInt(i)) }; obj.optJSONArray("messages").each { messages.add(it.getString("role") to it.getString("text")) }; obj.optJSONArray("images").each { image -> imagePreviews[image.optInt("index")] = image.optString("uri") }; obj.optJSONArray("sources").each { sources.add(it.getString("title") to it.getString("url")) } }) }
    }
}
