package com.example

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.Dialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Parcelable
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.data.db.ChannelPagingSource
import com.example.data.db.ZenDatabaseHelper
import com.example.data.image.TvImageLoader
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.BeinChannelResolver
import com.example.data.matches.BeinChannelTarget
import com.example.data.matches.SportMatch
import com.example.data.network.NetworkClients
import com.example.data.model.CategorySummary
import com.example.data.model.Channel
import com.example.data.model.FavoriteCategory
import com.example.data.model.FavoriteCategorySort
import com.example.data.model.Playlist
import com.example.data.search.SearchMatcher
import com.example.data.settings.CategoryLockManager
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SavedBeinCategory
import com.example.data.settings.SettingsManager
import com.example.data.settings.StarterTab
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.player.PlayerActivity
import com.example.ui.adapter.CategoryAdapter
import com.example.ui.adapter.ChannelAdapter
import com.example.ui.adapter.FavoriteListItem
import com.example.ui.adapter.FavoritesAdapter
import com.example.ui.adapter.HomeSourceAdapter
import com.example.ui.adapter.HomeSourceItem
import com.example.ui.adapter.MatchesAdapter
import com.example.ui.adapter.PagedChannelAdapter
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.dialog.AddPlaylistDialog
import com.example.ui.dialog.AddSourceTypeDialog
import com.example.ui.dialog.MatchesSourceDialog
import com.example.ui.dialog.StarterTabPickerDialog
import com.example.ui.stalker.StalkerController
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import android.graphics.Rect
import android.view.animation.LinearInterpolator
import com.example.ui.util.MorphSearchPillDrawable
import com.example.ui.util.SquircleDrawable
import com.example.ui.util.TvGridLayoutManager
import com.example.ui.util.TvLinearLayoutManager
import com.example.ui.util.ZenMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.util.UUID

class MainActivity : FragmentActivity() {

    private lateinit var db: ZenDatabaseHelper
    private lateinit var settingsManager: SettingsManager

    private enum class HomeMode { ROOT, M3U, STALKER }
    private enum class SessionScope { HOME, FAVORITES, MATCHES, SETTINGS }

    // Side Navigation Rail & Adaptive Containers UI
    private lateinit var rootMainContainer: LinearLayout
    private lateinit var flPortraitOverlay: FrameLayout
    private lateinit var mobileTopChrome: LinearLayout
    private lateinit var navRail: LinearLayout
    private lateinit var llNavTopRow: LinearLayout
    private lateinit var llNavHeader: LinearLayout
    private lateinit var flLogoGlowHost: FrameLayout
    private lateinit var vLogoDarkGlow: View
    private lateinit var ivBrandLogo: ImageView
    private lateinit var vNavBrandTopSpacer: View
    private lateinit var vNavTopSpacer: View
    private lateinit var flMobileSearchSlot: FrameLayout
    private lateinit var btnMobileSearchToggle: View
    private lateinit var flNavTabsWrapper: FrameLayout
    private lateinit var vNavFocusPill: View
    private lateinit var vNavSlidingPill: View
    private lateinit var llNavTabsContainer: LinearLayout
    private lateinit var vNavSpacer: View
    private lateinit var mainContentContainer: LinearLayout
    private lateinit var llRailSearch: LinearLayout
    private lateinit var navTabHome: LinearLayout
    private lateinit var navTabFavorites: LinearLayout
    private lateinit var navTabMatches: LinearLayout
    private lateinit var navTabSettings: LinearLayout
    private lateinit var flNavIconHome: FrameLayout
    private lateinit var flNavIconFavorites: FrameLayout
    private lateinit var flNavIconMatches: FrameLayout
    private lateinit var flNavIconSettings: FrameLayout
    private lateinit var vNavIconPillHome: View
    private lateinit var vNavIconPillFavorites: View
    private lateinit var vNavIconPillMatches: View
    private lateinit var vNavIconPillSettings: View
    private lateinit var ivNavHome: ImageView
    private lateinit var ivNavFavorites: ImageView
    private lateinit var ivNavMatches: ImageView
    private lateinit var ivNavSettings: ImageView
    private lateinit var tvNavHome: TextView
    private lateinit var tvNavFavorites: TextView
    private lateinit var tvNavMatches: TextView
    private lateinit var tvNavSettings: TextView
    private lateinit var btnAddPlaylist: View

    // Docked Search in Side Rail
    private lateinit var etSearchQuery: EditText
    private lateinit var btnClearSearch: ImageView

    // Main Content UI
    private lateinit var contentFlipper: ViewFlipper
    private lateinit var contentTopBar: View
    private lateinit var btnPlaylistBack: LinearLayout
    private lateinit var tvBreadcrumb: TextView
    private lateinit var llMainTitleGroup: LinearLayout
    private lateinit var tvMainTitle: TextView
    private lateinit var tvBreadcrumbBadge: TextView
    private lateinit var btnRefreshMatches: View
    private lateinit var ivRefreshMatchesIcon: ImageView
    private lateinit var progressLoading: ProgressBar

    // Home (Playlists + Stalker) Panel UI
    private lateinit var flHomeContainer: FrameLayout
    private lateinit var layoutPlaylistEmpty: View
    private lateinit var tvPlaylistEmpty: TextView
    private lateinit var tvPlaylistEmptySub: TextView
    private lateinit var rvPlaylists: RecyclerView
    private lateinit var rvCategories: RecyclerView
    private lateinit var rvChannels: RecyclerView
    private lateinit var rvStalker: RecyclerView
    private lateinit var layoutHomeSkeleton: View
    private lateinit var stalkerController: StalkerController
    private lateinit var categoryLockManager: CategoryLockManager

    // Favorites Panel UI
    private lateinit var layoutFavoritesEmpty: View
    private lateinit var tvFavoritesEmpty: TextView
    private lateinit var rvFavorites: RecyclerView
    private lateinit var layoutFavoritesSkeleton: View

    // Matches Panel UI
    private lateinit var layoutMatchesEmpty: View
    private lateinit var tvMatchesEmpty: TextView
    private lateinit var rvMatches: RecyclerView
    private lateinit var layoutMatchesSkeleton: View
    private lateinit var ivMatchesLoadingBall: ImageView

    // Settings Panel UI
    private lateinit var rvPlayers: RecyclerView

    // Adapters
    private lateinit var homeSourceAdapter: HomeSourceAdapter
    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var channelAdapter: PagedChannelAdapter
    private lateinit var cachedCategoryAdapter: ChannelAdapter
    private lateinit var favoritesAdapter: FavoritesAdapter
    private lateinit var matchesAdapter: MatchesAdapter
    private lateinit var playerAdapter: PlayerAdapter

    // State tracking
    private var currentTab = -1 // 0 = Home, 1 = Favorites, 2 = Matches, 3 = Settings
    private var homeMode = HomeMode.ROOT
    private var sessionScope = SessionScope.HOME
    private var isLowRamDevice = false
    private var browseLevel = 0 // 0 = Home Sources, 1 = M3U Categories, 2 = M3U Channels
    private var activePlaylist: Playlist? = null
    private var activeCategory: String? = null
    private var showingCachedFavoriteCategory: FavoriteCategory? = null
    private var returnToFavoritesOnBack = false
    private var currentSearchQuery = ""
    private var searchJob: Job? = null
    private var pagingJob: Job? = null
    private var countJob: Job? = null
    private var openCategoryJob: Job? = null
    private var openFavoriteJob: Job? = null
    private var displayCachedFavJob: Job? = null
    private var matchesLoadJob: Job? = null
    private var matchesTickerJob: Job? = null
    private var channelPlayJob: Job? = null
    private var favoritesFilterJob: Job? = null
    private var settingsLoadJob: Job? = null
    private val pillScaleScratch = FloatArray(3)
    private val inFlightCategoryFavKeys = HashSet<String>()
    private val m3uCategoryCacheJobs = HashMap<String, Job>()
    private val pagedChannelsPool = RecyclerView.RecycledViewPool()
    private val cachedFavChannelsPool = RecyclerView.RecycledViewPool()
    private var m3uPlaylistLoadGen: Long = 0L
    private var m3uChannelLoadGen: Long = 0L
    private var m3uChannelLoadPendingEmit: Boolean = false
    private val rebuiltEmptyUrlPlaylistIds = HashSet<String>()

    private var awaitingPlayerReturn = false
    private var backKeyDownInWindow = false
    private var hasPendingBackExit = false
    private var lastBackExitPressMs = 0L
    private var isRestoringUi = false
    private var startupFocusGuardPending = false
    private var contentFocusLockActive = false
    private var patientReturnFocusLockActive = false
    private var contentFocusLockGeneration: Long = 0L
    private var pendingScrollFocusGeneration: Long = 0L
    private var activeScrollFocusCleanup: (() -> Unit)? = null
    private val releaseContentFocusLockRunnable = Runnable { endContentFocusLock() }
    private val updateViewportInsetsRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            updateContentViewportInsets()
        }
    }
    private var returnedFromPlayerElapsedMs = 0L
    private var lastPlayedChannelPos = RecyclerView.NO_POSITION
    private var lastPlayedChannelId: String? = null
    private var lastPlayedChannelOrder: Long = 0L
    private var lastPlayedInFavorites = false
    private var lastPlayedInStalker = false
    private var lastPlayedInMatches = false
    private var lastPlayedMatchPos = RecyclerView.NO_POSITION
    private var lastPlayedStalkerPos = RecyclerView.NO_POSITION
    private var lastPlayedStalkerId: String? = null
    private var lastSelectedPlaylistPos = RecyclerView.NO_POSITION
    private var lastSelectedPlaylistId: String? = null
    private var lastSelectedCategoryPos = RecyclerView.NO_POSITION
    private var lastSelectedCategoryName: String? = null
    private val lastCategoryPosByPlaylist = HashMap<String, Int>(4)
    private val lastCategoryNameByPlaylist = HashMap<String, String>(4)
    private var lastSelectedFavPos = RecyclerView.NO_POSITION
    private var lastSelectedFavId: String? = null
    private var pendingChannelFocusPos = RecyclerView.NO_POSITION
    private var pendingChannelFocusId: String? = null
    private var pendingSettingsFocusRowTag: String? = null

    private data class FavoriteRawData(
        val categories: List<FavoriteCategory>,
        val channels: List<Channel>,
        val stalkerFavs: List<StalkerFavorite>,
        val headersByPortal: Map<String, Map<String, String>>
    )

    private var cachedPlaylists: List<Playlist>? = null
    private var cachedPortals: List<StalkerPortal>? = null
    private var unfilteredHomeSources: List<HomeSourceItem> = emptyList()
    private lateinit var cachedCategoriesByPlaylist: LruCache<String, List<CategorySummary>>
    private var cachedFavoriteCategories: List<FavoriteCategory>? = null
    private lateinit var cachedM3uFavChannelsByCatId: LruCache<String, List<Channel>>
    private var unfilteredFavoritesData: FavoriteRawData? = null
    private var favoritesLoaded = false
    private var favoritesDirty = true

    private fun invalidateFavoriteMemoryCaches(favCatId: String? = null) {
        favoritesDirty = true
        cachedFavoriteCategories = null
        com.example.data.matches.BeinChannelResolver.clearCache()
        if (!::cachedM3uFavChannelsByCatId.isInitialized) return
        if (favCatId != null) {
            cachedM3uFavChannelsByCatId.remove(favCatId)
        } else {
            cachedM3uFavChannelsByCatId.evictAll()
        }
    }
    @Volatile
    private var unfilteredMatches: List<SportMatch> = emptyList()
    private var matchesVersion = 0
    private var lastMatchesFetchElapsedMs = 0L
    private var lastRenderedMatchesKey: String? = null
    private var cachedPlayersList: List<com.example.data.model.VideoPlayerApp>? = null
    private var latestConfig: Configuration? = null
    private var isMobileSearchExpanded = false
    private var mobileSearchUiShowingExpanded = false
    @androidx.annotation.VisibleForTesting
    internal var mobileSearchAnimator: Animator? = null
    private var mobileSearchZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    private var mobileSearchMorphDrawable: MorphSearchPillDrawable? = null
    private var mobileSearchMorphProgress = 0f
    private var mobileSearchMorphVelocity = 0f
    private var mobileSearchMorphHeightScale = 1f
    private val mobileSearchSpringOut = FloatArray(2)
    private val mobileSearchLiquidOut = FloatArray(3)
    private val mobileSearchClipRect = Rect()
    @androidx.annotation.VisibleForTesting
    internal var refreshSpinAnimator: ObjectAnimator? = null
    private var refreshSpinZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    @androidx.annotation.VisibleForTesting
    internal var isNavPillAnimating: Boolean = false
    @androidx.annotation.VisibleForTesting
    internal var pillSpringDurationMs: Long = 0L
    private var pillSpringAnimator: ValueAnimator? = null
    private var pillZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    private var pillSpringTargetX: Float = 0f
    private var pillSpringTargetY: Float = 0f
    private var pillStartX: Float = 0f
    private var pillStartY: Float = 0f
    private var pillPendingTargetW: Int = 0
    private var pillPendingTargetH: Int = 0
    private var navFocusPillAnimator: ValueAnimator? = null
    private var navFocusPillZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    private var navFocusPillPendingHideRunnable: Runnable? = null
    private var navFocusStartX: Float = 0f
    private var navFocusStartY: Float = 0f
    private val navTabLitWeights = floatArrayOf(0f, 1f, 0f, 0f)
    private val navTabStartLits = FloatArray(4)
    private var tabLoadDebounceJob: Job? = null
    private var pendingStaggerPreDrawTarget: ViewTreeObserver? = null
    private var pendingStaggerPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var matchesBallAnimator: ObjectAnimator? = null
    private var matchesBallZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    private var matchesBallSpinActive = false
    private var matchesBallPendingReveal: (() -> Unit)? = null
    private var matchesLoadEpoch = 0L
    private lateinit var navTabUiList: List<NavTabUi>
    private val lastTouchDownMsByTab = LongArray(4)
    private val savedScrollStateByTabKey = HashMap<String, Parcelable>(8)
    private val savedFocusPosByTabKey = HashMap<String, Int>(8)
    private var lastConfigRotationScrollPending = false
    private var tabTransitionEpoch = 0
    private var activeOutgoingTabChild: View? = null
    private var lastVisualTabIndex = -1
    private val deletingSourceIds = HashSet<String>()
    private var lastHeaderNavDepth = 0
    private var lastHeaderNavKey: String? = null
    private var lastInStalkerSectionsMenu: Boolean = false
    private var lastMainTitleSizeSp = -1f
    private var homeSourcesVersion = 0
    private var lastRenderedHomeKey: String? = null
    private var lastRenderedFavKey: String? = null
    private var lastRenderedSettingsKey: String? = null
    private var activeSettingsDialog: Dialog? = null
    private var isOpeningMatchesSourceDialog = false
    private var cachedAvailableUpdate: com.example.data.update.AppUpdateInfo? = null
    private var appUpdateCheckJob: Job? = null
    private var appUpdateRetryJob: Job? = null
    @Volatile
    private var appUpdateRetryCount: Int = 0
    private var splashOverlayView: FrameLayout? = null
    private var splashLogoView: ImageView? = null
    private var splashDismissRunnable: Runnable? = null
    private var splashFadeZeroScaleAnim: ZenMotion.ZeroScaleAnimHandle? = null
    private val unboundedRegular by lazy { ResourcesCompat.getFont(this, R.font.unbounded) }
    private val russoOne by lazy { ResourcesCompat.getFont(this, R.font.russo_one) }

    private var repeatDpadAwaitingFrame = false
    private var lastHeldDpadDispatchMs = 0L
    private var heldDpadResumePreloadPosted = false
    private val heldDpadFrameCallback = Choreographer.FrameCallback {
        repeatDpadAwaitingFrame = false
    }
    private val resumeDpadImagePreloadsRunnable = Runnable {
        heldDpadResumePreloadPosted = false
        if (!isFinishing && !isDestroyed) {
            TvImageLoader.get(this).setPreloadsPaused(false)
            if (::stalkerController.isInitialized) {
                stalkerController.sweepPosterPreloadsIfVisible()
            }
        }
    }

    private val navPrefs by lazy {
        getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
    }

    private val httpClient: OkHttpClient
        get() = NetworkClients.downloadClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                splashScreenView.remove()
            }
        }
        MobileScreenHelper.applySplashImmersive(window)
        ZenMotion.warmUp()
        setContentView(R.layout.activity_main)

        db = ZenDatabaseHelper.getInstance(this)
        settingsManager = SettingsManager(this)
        categoryLockManager = CategoryLockManager(this)
        isLowRamDevice = run {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            runCatching { am?.getMemoryInfo(memInfo) }
            am?.isLowRamDevice == true ||
                (am?.memoryClass ?: 128) <= 128 ||
                (memInfo.totalMem in 1L..(1536L * 1024L * 1024L))
        }
        val cacheCap = if (isLowRamDevice) 4 else 12
        cachedCategoriesByPlaylist = LruCache(cacheCap)
        cachedM3uFavChannelsByCatId = LruCache(if (isLowRamDevice) 4 else 16)

        initViews()
        setupAdapters()
        setupNavigation()
        setupBackHandler()
        MobileScreenHelper.applySplashImmersive(window)
        ZenMotion.warmUpAfterFirstFrame(rootMainContainer)

        val isLauncherColdStart = savedInstanceState == null &&
            intent?.action == Intent.ACTION_MAIN &&
            (intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true ||
                intent?.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER) == true)
        val incomingExternalIntent = if (savedInstanceState == null &&
            com.example.player.ExternalMediaIntentHelper.isExternalViewIntent(intent)
        ) {
            Intent(intent).also {
                intent?.action = null
                intent?.data = null
                intent?.setType(null)
                intent?.removeExtra(com.example.player.ExternalMediaIntentHelper.EXTRA_FORCE_IMPORT_PLAYLIST)
                setIntent(intent)
            }
        } else {
            null
        }
        val wasActiveSession = ZenTvApplication.hasActiveSession
        ZenTvApplication.hasActiveSession = true
        val rawAwaitingPlayer = navPrefs.getBoolean(KEY_AWAITING_PLAYER_RETURN, false)
        val awaitingTs = navPrefs.getLong(KEY_AWAITING_PLAYER_RETURN_TS, 0L)
        val awaitingFresh = rawAwaitingPlayer &&
            awaitingTs > 0L &&
            (System.currentTimeMillis() - awaitingTs) in 0L..AWAITING_PLAYER_MAX_AGE_MS
        val isInProcessRecreate = savedInstanceState != null && wasActiveSession
        val shouldRestoreFromPlayer = awaitingFresh && !isLauncherColdStart && incomingExternalIntent == null
        val shouldRestore = (isInProcessRecreate || shouldRestoreFromPlayer) && incomingExternalIntent == null
        if (!shouldRestore && rawAwaitingPlayer) {
            navPrefs.edit()
                .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
                .remove(KEY_AWAITING_PLAYER_RETURN_TS)
                .apply()
        }
        val showSplash = !shouldRestore && !ZenTvApplication.hasShownSplashScreen && incomingExternalIntent == null
        if (showSplash) {
            ZenTvApplication.hasShownSplashScreen = true
            showColdStartSplashOverlay()
        } else {
            MobileScreenHelper.applyImmersiveFullscreen(window, this)
        }

        if (incomingExternalIntent != null) {
            clearPersistedNavigationState()
            sessionScope = scopeForTab(TAB_HOME)
            startupFocusGuardPending = false
            selectTab(TAB_HOME, focusTarget = true, animateTabSlide = false)
            handleIncomingExternalIntent(incomingExternalIntent)
        } else if (shouldRestore) {
            restoreNavigationState(savedInstanceState)
        } else {
            clearPersistedNavigationState()
            val starterTab = settingsManager.getStarterTab()
            sessionScope = scopeForTab(starterTab.tabIndex)
            startupFocusGuardPending = MobileScreenHelper.isTelevisionDevice(this)
            selectTab(starterTab.tabIndex)
            val initialFocusTab = when (starterTab) {
                StarterTab.HOME -> navTabHome
                StarterTab.FAVORITES -> navTabFavorites
                StarterTab.MATCHES -> navTabMatches
                StarterTab.SETTINGS -> navTabSettings
            }
            initialFocusTab.requestFocus()
            if (startupFocusGuardPending) {
                val ensureInitialTvFocus = {
                    if (!isFinishing && !isDestroyed && startupFocusGuardPending &&
                        (currentFocus == null || (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible))
                    ) {
                        deactivateSearchCursor()
                        val target = activeSidebarTabView()
                        if (target.requestFocus() && rootMainContainer.width > 0) {
                            startupFocusGuardPending = false
                        }
                    }
                }
                rootMainContainer.post { ensureInitialTvFocus() }
                rootMainContainer.viewTreeObserver.addOnGlobalLayoutListener(
                    object : ViewTreeObserver.OnGlobalLayoutListener {
                        override fun onGlobalLayout() {
                            if (isFinishing || isDestroyed || !startupFocusGuardPending) {
                                rootMainContainer.viewTreeObserver.removeOnGlobalLayoutListener(this)
                                return
                            }
                            if (rootMainContainer.width > 0 && rootMainContainer.height > 0) {
                                rootMainContainer.viewTreeObserver.removeOnGlobalLayoutListener(this)
                                ensureInitialTvFocus()
                            }
                        }
                    }
                )
            }
            if (!navPrefs.getBoolean(KEY_STORAGE_PROMPTED, false)) {
                navPrefs.edit().putBoolean(KEY_STORAGE_PROMPTED, true).apply()
                checkAndRequestStoragePermission()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (com.example.player.ExternalMediaIntentHelper.isExternalViewIntent(intent)) {
            val copy = Intent(intent)
            intent.action = null
            intent.data = null
            intent.setType(null)
            intent.removeExtra(com.example.player.ExternalMediaIntentHelper.EXTRA_FORCE_IMPORT_PLAYLIST)
            setIntent(intent)
            cleanupSplashOverlayImmediately()
            MobileScreenHelper.applyImmersiveFullscreen(window, this)
            handleIncomingExternalIntent(copy)
        }
    }

    private fun showColdStartSplashOverlay() {
        val contentParent = findViewById<ViewGroup>(android.R.id.content) ?: return
        cleanupSplashOverlayImmediately()

        val dm = resources.displayMetrics
        val minDimPx = minOf(dm.widthPixels, dm.heightPixels)
        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val logoSizePx = minOf(
            (minDimPx * if (isTv) 0.51f else 0.66f),
            330f * dm.density,
            minDimPx * 0.92f
        ).toInt().coerceAtLeast(dpToPx(96f))

        val overlay = FrameLayout(this).apply {
            id = View.generateViewId()
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.zen_splash_bg))
            elevation = dpToPx(24f).toFloat()
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_splash_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = null
        }
        overlay.addView(
            logo,
            FrameLayout.LayoutParams(logoSizePx, logoSizePx, Gravity.CENTER)
        )
        contentParent.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        splashOverlayView = overlay
        splashLogoView = logo

        val splashShownAtMs = SystemClock.elapsedRealtime()
        val minSplashDurationMs = 1_000L
        val maxSplashCeilingMs = 7_500L

        val startFadeOut = Runnable {
            if (isFinishing || isDestroyed || splashOverlayView !== overlay) return@Runnable
            splashDismissRunnable = null
            splashFadeZeroScaleAnim?.cancel()
            splashFadeZeroScaleAnim = null
            overlay.animate().cancel()
            if (!isLowRamDevice && overlay.isAttachedToWindow && overlay.isHardwareAccelerated) {
                overlay.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            } else if (overlay.layerType != View.LAYER_TYPE_NONE) {
                overlay.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            if (ValueAnimator.areAnimatorsEnabled()) {
                overlay.animate()
                    .alpha(0f)
                    .setDuration(ZenMotion.SPLASH_FADE_DURATION_MS)
                    .setInterpolator(ZenMotion.SPLASH_FADE_INTERPOLATOR)
                    .withEndAction {
                        if (splashOverlayView === overlay) {
                            cleanupSplashOverlayImmediately()
                            if (!isFinishing && !isDestroyed) {
                                MobileScreenHelper.applyImmersiveFullscreen(window, this@MainActivity)
                            }
                        }
                    }
                    .start()
            } else {
                splashFadeZeroScaleAnim = ZenMotion.animateZeroScale(
                    durationMs = ZenMotion.SPLASH_FADE_DURATION_MS,
                    interpolator = ZenMotion.SPLASH_FADE_INTERPOLATOR,
                    onUpdate = { _, p ->
                        if (splashOverlayView === overlay) {
                            overlay.alpha = (1f - p).coerceIn(0f, 1f)
                        }
                    },
                    onEnd = {
                        splashFadeZeroScaleAnim = null
                        if (splashOverlayView === overlay) {
                            cleanupSplashOverlayImmediately()
                            if (!isFinishing && !isDestroyed) {
                                MobileScreenHelper.applyImmersiveFullscreen(window, this@MainActivity)
                            }
                        }
                    }
                )
            }
        }
        splashDismissRunnable = startFadeOut

        // Adaptive full app warmup: splash stays visible until warmup completes (bounded by safety ceiling)
        lifecycleScope.launch {
            try {
                withTimeoutOrNull(maxSplashCeilingMs) {
                    runFullAppWarmupDuringSplash()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("ZenTV", "Splash warmup partial error: ${t.message}")
            } finally {
                if (!isFinishing && !isDestroyed && splashOverlayView === overlay) {
                    val elapsed = SystemClock.elapsedRealtime() - splashShownAtMs
                    val remainingMin = (minSplashDurationMs - elapsed).coerceAtLeast(0L)
                    if (remainingMin > 0L) {
                        delay(remainingMin)
                    }
                    if (!isFinishing && !isDestroyed && splashOverlayView === overlay) {
                        overlay.post(startFadeOut)
                    }
                }
            }
        }
    }

    /**
     * Splash startup sequence:
     * 1. FIRST (before warmup starts): complete the single lightweight `releases.atom` update check
     *    (bounded timeout so offline devices never hang) + outdated APK cleanup.
     * 2. Warmup Pass 1: motion engine, fonts/drawables, dialog/popup specs & layouts, local SQLite
     *    metadata, all 4 tab adapters (including the update bar if found), and off-screen tab layout.
     * 3. Warmup Pass 2: second full pass across animations, popups/dialogs, and every tab child so
     *    ART/JIT, RecyclerView pools, ZenRiveSwitchView, and transition paths feel instant from tap 1.
     * 4. Background heavy caches (M3U fav caches, remaining matches + stroked logo preload, Stalker).
     */
    private suspend fun runFullAppWarmupDuringSplash() {
        val isTvNow = MobileScreenHelper.isTelevisionDevice(this)

        // STEP 1: Update check runs FIRST and completes BEFORE warmup begins.
        val updateJob = startAppUpdateCheckDuringWarmup()
        withTimeoutOrNull(3_500L) {
            updateJob?.join()
        }
        val detectedUpdate = com.example.data.update.GitHubReleaseUpdater.getCachedUpdate()
        if (detectedUpdate != null) {
            cachedAvailableUpdate = detectedUpdate
        }
        if (isFinishing || isDestroyed) return

        // Kick off early Matches EPG prefetch in parallel with local warmup reads
        val earlyMatchesPrefetch = if (unfilteredMatches.isEmpty()) {
            lifecycleScope.async(Dispatchers.IO) {
                runCatching {
                    com.example.player.FastDns.prewarm("www.beinsports.com")
                    com.example.player.FastDns.prewarm("site.api.espn.com")
                    com.example.player.FastDns.prewarm("al7omed.github.io")
                    com.example.player.FastDns.prewarm("raw.githubusercontent.com")
                    val directRes = withTimeoutOrNull(8_000L) {
                        com.example.data.matches.BeinArabicEpgRepository.fetchDirectBeinTodayMatches()
                    }
                    if (directRes != null && directRes.isSuccess) {
                        directRes.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }.getOrDefault(emptyList())
            }
        } else {
            null
        }

        // Parallel fast LOCAL-ONLY SQLite reads & single memoized PackageManager scan
        val starterTabAtLaunch = currentTab
        val playersDeferred = lifecycleScope.async(Dispatchers.IO) {
            cachedPlayersList ?: withTimeoutOrNull(1_250L) {
                runCatching { settingsManager.getInstalledVideoPlayers() }.getOrDefault(emptyList())
            }.orEmpty()
        }
        val homeDataDeferred = lifecycleScope.async(Dispatchers.IO) {
            val playlists = runCatching { db.getPlaylists() }.getOrDefault(emptyList())
            val portals = runCatching { db.getStalkerPortals() }.getOrDefault(emptyList())
            playlists to portals
        }
        val favoritesDeferred = lifecycleScope.async(Dispatchers.IO) {
            runCatching {
                val favCategories = db.getFavoriteCategories()
                val favChannels = db.getFavorites()
                val stkFavs = db.getStalkerFavorites()
                val portalsForHeaders = db.getStalkerPortals()
                val headersMap = if (stkFavs.isNotEmpty()) {
                    portalsForHeaders.associate { p -> p.id to StalkerPortalClient.buildImageHeaders(p) }
                } else {
                    emptyMap()
                }
                FavoriteRawData(favCategories, favChannels, stkFavs, headersMap)
            }.getOrNull()
        }

        val (playlists, portals) = homeDataDeferred.await()
        val players = playersDeferred.await()
        val rawFav = favoritesDeferred.await()
        val earlyMatches = if (earlyMatchesPrefetch != null) {
            withTimeoutOrNull(350L) { earlyMatchesPrefetch.await() }.orEmpty()
        } else {
            emptyList()
        }

        if (isFinishing || isDestroyed) return

        // Commit local caches cleanly onto Main thread
        cachedPlaylists = playlists
        cachedPortals = portals
        if (players.isNotEmpty()) {
            cachedPlayersList = players
        }
        if (rawFav != null) {
            unfilteredFavoritesData = rawFav
            cachedFavoriteCategories = rawFav.categories
            favoritesLoaded = true
            favoritesDirty = false
        }
        if (earlyMatches.isNotEmpty()) {
            matchesVersion++
            lastMatchesFetchElapsedMs = SystemClock.elapsedRealtime()
            lastRenderedMatchesKey = null
            unfilteredMatches = earlyMatches
        }

        // Populate adapters so ALL tabs (Home, Favorites, Matches, Settings) have warm data before splash fades
        runCatching {
            val combinedSources = ArrayList<HomeSourceItem>(playlists.size + portals.size).apply {
                playlists.forEach { add(HomeSourceItem.M3uItem(it)) }
                portals.forEach { add(HomeSourceItem.StalkerItem(it)) }
            }
            unfilteredHomeSources = combinedSources
            homeSourcesVersion++
            if (homeSourceAdapter.itemCount == 0 && combinedSources.isNotEmpty()) {
                layoutPlaylistEmpty.visibility = View.GONE
                rvPlaylists.visibility = View.VISIBLE
                homeSourceAdapter.submitList(combinedSources)
            }
        }
        runCatching {
            if (rawFav != null && favoritesAdapter.itemCount == 0) {
                val items = buildFavoriteItems(
                    rawFav.categories,
                    rawFav.channels,
                    rawFav.stalkerFavs,
                    rawFav.headersByPortal
                )
                if (items.isNotEmpty()) {
                    layoutFavoritesEmpty.visibility = View.GONE
                    rvFavorites.visibility = View.VISIBLE
                    (rvFavorites.layoutManager as? GridLayoutManager)?.spanSizeLookup?.let {
                        it.invalidateSpanIndexCache()
                        it.invalidateSpanGroupIndexCache()
                    }
                    favoritesAdapter.submitList(items)
                }
            }
        }
        runCatching {
            if (unfilteredMatches.isNotEmpty() && matchesAdapter.itemCount == 0) {
                layoutMatchesEmpty.visibility = View.GONE
                setSkeletonVisible(TAB_MATCHES, false)
                rvMatches.visibility = View.VISIBLE
                matchesAdapter.submitList(unfilteredMatches)
            }
        }
        runCatching {
            if (players.isNotEmpty()) {
                bindSettingsAdapter(players)
            } else if (detectedUpdate != null) {
                applyAvailableUpdateToUi(detectedUpdate)
            }
        }

        // Refresh active starter tab UI cleanly
        when (starterTabAtLaunch) {
            TAB_HOME -> if (homeMode == HomeMode.ROOT && browseLevel == 0) {
                applyHomeSourcesFilter(focusGrid = !isTvNow)
            }
            TAB_FAVORITES -> loadFavorites(focusGrid = !isTvNow)
            TAB_MATCHES -> if (unfilteredMatches.isNotEmpty()) {
                setSkeletonVisible(TAB_MATCHES, false)
                applyMatchesFilter(focusGrid = !isTvNow)
            }
            TAB_SETTINGS -> {
                if (players.isNotEmpty()) bindSettingsAdapter(players)
                if (isTvNow && currentFocus == null) {
                    navTabSettings.requestFocus()
                }
            }
        }

        if (::contentFlipper.isInitialized &&
            contentFlipper.displayedChild != currentTab &&
            currentTab in 0 until contentFlipper.childCount
        ) {
            contentFlipper.displayedChild = currentTab
        }

        // STEP 2 & STEP 3: Full TWO-PASS warmup for animations, liquid morphs, popups, interactions, and tabs.
        // Dialog XML inflation/measure runs once (pass 1) to prevent cold-start ANR/OOM on 1GB Android TV hardware.
        for (warmPass in 1..2) {
            if (isFinishing || isDestroyed) return
            ZenMotion.warmUp()
            warmUpDrawablesFontsAndDialogs(includeLayoutMeasure = warmPass == 1)
            preWarmTabsBehindSplash(forceRelayout = warmPass == 2 && !isLowRamDevice)
            warmUpViewAnimationsAndInteractions()
            if (warmPass == 1) {
                kotlinx.coroutines.delay(16L)
            }
        }

        // STEP 4: Launch network & heavy cache warmup strictly in background WITHOUT holding splash
        val favCategoriesSnapshot = rawFav?.categories.orEmpty()
        val stalkerFavsSnapshot = rawFav?.stalkerFavs.orEmpty()
        startPostSplashBackgroundWarmup(
            portals = portals,
            favCategories = favCategoriesSnapshot,
            stalkerFavorites = stalkerFavsSnapshot,
            needPlayers = players.isEmpty(),
            remainingMatchesPrefetch = if (earlyMatches.isEmpty()) earlyMatchesPrefetch else null
        )
    }

    private fun warmUpDrawablesFontsAndDialogs(includeLayoutMeasure: Boolean) {
        runCatching {
            ResourcesCompat.getFont(this, R.font.space_grotesk)
            ResourcesCompat.getFont(this, R.font.unbounded)
            com.example.ui.util.ArabicTypography.getCairoRegular(this)
            com.example.ui.util.ArabicTypography.getCairoBold(this)
            ContextCompat.getDrawable(this, R.drawable.bg_dialog)
            ContextCompat.getDrawable(this, R.drawable.bg_dialog_field)
            ContextCompat.getDrawable(this, R.drawable.bg_settings_row)
            ContextCompat.getDrawable(this, R.drawable.bg_settings_icon_box)
            ContextCompat.getDrawable(this, R.drawable.bg_button)
            ContextCompat.getDrawable(this, R.drawable.bg_button_secondary)
            ContextCompat.getDrawable(this, R.drawable.bg_search_rail)
            com.example.ui.dialog.ZenDialogSpec.of(this)
        }
        if (!includeLayoutMeasure) return
        val w = if (::contentFlipper.isInitialized && contentFlipper.width > 0) contentFlipper.width else resources.displayMetrics.widthPixels
        val h = if (::contentFlipper.isInitialized && contentFlipper.height > 0) contentFlipper.height else resources.displayMetrics.heightPixels
        if (w <= 0 || h <= 0) return
        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST)
        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST)
        val popupLayouts = intArrayOf(
            R.layout.dialog_starter_tab_picker,
            R.layout.dialog_app_update,
            R.layout.dialog_favorite_options,
            R.layout.dialog_matches_source,
            R.layout.dialog_rename_source,
            R.layout.dialog_add_source_type,
            R.layout.dialog_change_fav_image
        )
        val inflater = LayoutInflater.from(this)
        for (layoutRes in popupLayouts) {
            runCatching {
                val inflated = inflater.inflate(layoutRes, null, false)
                inflated.measure(wSpec, hSpec)
                inflated.layout(0, 0, inflated.measuredWidth, inflated.measuredHeight)
            }
        }
    }

    private fun warmUpViewAnimationsAndInteractions() {
        runCatching {
            val anchor = splashOverlayView ?: return@runCatching
            // Touch ViewPropertyAnimator lazily initialized holder & hardware layer path without visibly shifting splash
            anchor.animate()
                .setInterpolator(ZenMotion.SPRING_APPLE_GLIDE_INTERPOLATOR)
                .setDuration(1L)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .cancel()
            if (::contentFlipper.isInitialized) {
                for (i in 0 until contentFlipper.childCount) {
                    val child = contentFlipper.getChildAt(i) ?: continue
                    child.animate()
                        .setInterpolator(ZenMotion.CUBIC_BEZIER_GLIDE_INTERPOLATOR)
                        .setDuration(1L)
                        .translationX(0f)
                        .alpha(if (i == currentTab) child.alpha else 1f)
                        .cancel()
                }
            }
            if (::rvFavorites.isInitialized) {
                favoritesAdapter.resetVisibleCategoryBarScales(rvFavorites)
            }
            if (::rvChannels.isInitialized && ::cachedCategoryAdapter.isInitialized) {
                val targetCount = if (isLowRamDevice) 4 else 6
                val viewType = ChannelAdapter.VIEW_TYPE_FAV_CHANNEL_CARD
                val missing = (targetCount - cachedFavChannelsPool.getRecycledViewCount(viewType)).coerceAtLeast(0)
                repeat(missing) {
                    cachedFavChannelsPool.putRecycledView(
                        cachedCategoryAdapter.createViewHolder(rvChannels, viewType)
                    )
                }
            }
            if (::stalkerController.isInitialized) {
                stalkerController.preWarmFavoriteViewHolders()
            }
            com.example.player.MatchServerOverlayController.warmUp(this)
        }
    }

    /**
     * Measures and lays out every off-screen ViewFlipper tab child at the exact viewport size while the
     * opaque splash overlay covers the screen. This inflates visible ViewHolders, binds ZenRiveSwitchView,
     * resolves typefaces/drawables, and populates RecyclerView pools so the very first tap on Settings
     * or any other tab animates smoothly with zero inflation stall.
     */
    private fun preWarmTabsBehindSplash(forceRelayout: Boolean = false) {
        if (isFinishing || isDestroyed || !::contentFlipper.isInitialized) return
        val runWarmPass = {
            if (!isFinishing && !isDestroyed && ::contentFlipper.isInitialized) {
                if (contentFlipper.isInLayout) {
                    contentFlipper.post { preWarmTabsBehindSplash(forceRelayout) }
                } else {
                    val w = contentFlipper.width - contentFlipper.paddingLeft - contentFlipper.paddingRight
                    val h = contentFlipper.height - contentFlipper.paddingTop - contentFlipper.paddingBottom
                    if (w > 0 && h > 0) {
                        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                        for (i in 0 until contentFlipper.childCount) {
                            if (i == currentTab) continue
                            val child = contentFlipper.getChildAt(i) ?: continue
                            if (hasComputingRecyclerView(child)) continue
                            val wasVisibility = child.visibility
                            if (wasVisibility == View.GONE) {
                                child.visibility = View.INVISIBLE
                            }
                            runCatching {
                                if (forceRelayout) {
                                    child.forceLayout()
                                }
                                child.measure(wSpec, hSpec)
                                child.layout(
                                    contentFlipper.paddingLeft,
                                    contentFlipper.paddingTop,
                                    contentFlipper.paddingLeft + w,
                                    contentFlipper.paddingTop + h
                                )
                            }
                            if (child.visibility != wasVisibility) {
                                child.visibility = wasVisibility
                            }
                        }
                    }
                }
            }
        }
        if (contentFlipper.width > 0 && contentFlipper.height > 0 && !contentFlipper.isInLayout) {
            runWarmPass()
        } else {
            contentFlipper.post { runWarmPass() }
        }
    }

    private fun hasComputingRecyclerView(view: View): Boolean {
        if (view is RecyclerView && (view.isComputingLayout || view.isInLayout)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasComputingRecyclerView(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun startPostSplashBackgroundWarmup(
        portals: List<StalkerPortal>,
        favCategories: List<FavoriteCategory>,
        stalkerFavorites: List<StalkerFavorite>,
        needPlayers: Boolean,
        remainingMatchesPrefetch: kotlinx.coroutines.Deferred<List<SportMatch>>? = null
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            if (needPlayers) {
                val loadedPlayers = runCatching { settingsManager.getInstalledVideoPlayers() }.getOrDefault(emptyList())
                if (loadedPlayers.isNotEmpty() && !isFinishing && !isDestroyed) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            cachedPlayersList = loadedPlayers
                            bindSettingsAdapter(loadedPlayers)
                            if (splashOverlayView != null) {
                                preWarmTabsBehindSplash()
                            }
                        }
                    }
                }
            }

            // Warm M3U favorite category SQLite caches in the background
            if (favCategories.isNotEmpty()) {
                val favSem = Semaphore(if (isLowRamDevice) 2 else 3)
                for (fc in favCategories) {
                    if (isFinishing || isDestroyed) break
                    favSem.withPermit {
                        runCatching {
                            val chs = db.getCachedFavoriteCategoryM3uChannels(fc.id, null)
                            if (chs.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    if (!isFinishing && !isDestroyed) {
                                        cachedM3uFavChannelsByCatId.put(fc.id, chs)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Matches schedule + team logos preload in background
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val list = if (remainingMatchesPrefetch != null) {
                    runCatching { remainingMatchesPrefetch.await() }.getOrDefault(emptyList())
                } else if (unfilteredMatches.isNotEmpty()) {
                    unfilteredMatches
                } else {
                    com.example.player.FastDns.prewarm("www.beinsports.com")
                    com.example.player.FastDns.prewarm("site.api.espn.com")
                    com.example.player.FastDns.prewarm("al7omed.github.io")
                    com.example.player.FastDns.prewarm("raw.githubusercontent.com")
                    val directRes = withTimeoutOrNull(8_000L) {
                        com.example.data.matches.BeinArabicEpgRepository.fetchDirectBeinTodayMatches()
                    }
                    if (directRes != null && directRes.isSuccess) {
                        directRes.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
                if (list.isNotEmpty() && !isFinishing && !isDestroyed) {
                    if (remainingMatchesPrefetch != null || unfilteredMatches.isEmpty()) {
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                matchesVersion++
                                lastMatchesFetchElapsedMs = SystemClock.elapsedRealtime()
                                lastRenderedMatchesKey = null
                                unfilteredMatches = list
                                if (currentTab == TAB_MATCHES) {
                                    setSkeletonVisible(TAB_MATCHES, false)
                                    applyMatchesFilter(focusGrid = !MobileScreenHelper.isTelevisionDevice(this@MainActivity))
                                } else if (matchesAdapter.itemCount == 0) {
                                    layoutMatchesEmpty.visibility = View.GONE
                                    setSkeletonVisible(TAB_MATCHES, false)
                                    rvMatches.visibility = View.VISIBLE
                                    matchesAdapter.submitList(unfilteredMatches)
                                    if (splashOverlayView != null) {
                                        preWarmTabsBehindSplash()
                                    }
                                }
                            }
                        }
                    }
                    val logoUrls = ArrayList<String?>(list.size * 2)
                    for (m in list) {
                        logoUrls.add(m.homeLogo)
                        logoUrls.add(m.awayLogo)
                    }
                    TvImageLoader.get(this@MainActivity).preloadAllMatchTeamLogos(
                        context = this@MainActivity,
                        urls = logoUrls,
                        perLogoTimeoutMs = 3_000L
                    )
                }
            }
        }

        // Stalker portal root section caches & Stalker favorite category caches in background
        if (portals.isNotEmpty() || stalkerFavorites.isNotEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    stalkerController.warmUpForSplash(
                        portals = portals,
                        stalkerFavorites = stalkerFavorites,
                        perRequestTimeoutMs = 4_000L
                    )
                }
            }
        }
    }

    private fun startAppUpdateCheckDuringWarmup(isRetry: Boolean = false): Job? {
        val existing = com.example.data.update.GitHubReleaseUpdater.getCachedUpdate()
        if (existing != null) {
            applyAvailableUpdateToUi(existing)
        }
        if (com.example.data.update.GitHubReleaseUpdater.hasCheckedSuccessfully()) {
            appUpdateRetryJob?.cancel()
            appUpdateRetryJob = null
            return appUpdateCheckJob
        }
        if (appUpdateCheckJob?.isActive == true) {
            return appUpdateCheckJob
        }
        if (!isRetry) {
            appUpdateRetryJob?.cancel()
            appUpdateRetryJob = null
        }
        val appCtx = applicationContext
        val job = lifecycleScope.launch(Dispatchers.IO) {
            try {
                com.example.player.FastDns.prewarm("github.com")
                val found = com.example.data.update.GitHubReleaseUpdater.checkForUpdateOnce(appCtx)
                if (!isFinishing && !isDestroyed && found != null) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            applyAvailableUpdateToUi(found)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("ZenTV", "App update check failed safely: ${t.message}")
            }
            if (!isFinishing && !isDestroyed &&
                !com.example.data.update.GitHubReleaseUpdater.hasCheckedSuccessfully() &&
                appUpdateRetryCount < 3
            ) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed &&
                        !com.example.data.update.GitHubReleaseUpdater.hasCheckedSuccessfully() &&
                        appUpdateRetryCount < 3
                    ) {
                        val delayMs = when (appUpdateRetryCount) {
                            0 -> 3_000L
                            1 -> 8_000L
                            else -> 15_000L
                        }
                        appUpdateRetryCount++
                        appUpdateRetryJob?.cancel()
                        appUpdateRetryJob = lifecycleScope.launch {
                            kotlinx.coroutines.delay(delayMs)
                            if (!isFinishing && !isDestroyed &&
                                !com.example.data.update.GitHubReleaseUpdater.hasCheckedSuccessfully()
                            ) {
                                startAppUpdateCheckDuringWarmup(isRetry = true)
                            }
                        }
                    }
                }
            }
            runCatching {
                com.example.data.update.AppUpdateStorage.cleanupOutdatedUpdateApks(appCtx)
            }
        }
        appUpdateCheckJob = job
        return job
    }

    private fun refreshAppUpdateIfNeeded() {
        val cached = com.example.data.update.GitHubReleaseUpdater.getCachedUpdate()
        if (cached != null) {
            applyAvailableUpdateToUi(cached)
        }
        if (!com.example.data.update.GitHubReleaseUpdater.hasCheckedSuccessfully() &&
            appUpdateCheckJob?.isActive != true
        ) {
            appUpdateRetryCount = 0
            startAppUpdateCheckDuringWarmup()
        }
    }

    private fun revealUpdateBarAtTopIfAppropriate() {
        if (isFinishing || isDestroyed || !::rvPlayers.isInitialized || !::playerAdapter.isInitialized) return
        val performScroll = {
            if (!isFinishing && !isDestroyed &&
                ::rvPlayers.isInitialized && ::playerAdapter.isInitialized &&
                !rvPlayers.isComputingLayout && !rvPlayers.isInLayout &&
                playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE) >= 0
            ) {
                val lm = rvPlayers.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
                val firstVisible = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
                val nearTop = firstVisible == RecyclerView.NO_POSITION ||
                    firstVisible <= 1 ||
                    rvPlayers.computeVerticalScrollOffset() <= 0
                if (currentTab != TAB_SETTINGS || nearTop || !rvPlayers.hasFocus()) {
                    runCatching {
                        lm?.scrollToPositionWithOffset(0, 0) ?: rvPlayers.scrollToPosition(0)
                    }
                }
            }
        }
        performScroll()
        rvPlayers.post { performScroll() }
    }

    private fun applyAvailableUpdateToUi(found: com.example.data.update.AppUpdateInfo?) {
        if (isFinishing || isDestroyed) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { applyAvailableUpdateToUi(found) }
            return
        }
        val changed = cachedAvailableUpdate != found
        cachedAvailableUpdate = found
        if (::playerAdapter.isInitialized) {
            runCatching {
                val missingRow = found != null &&
                    currentSearchQuery.isBlank() &&
                    playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE) < 0
                if (changed || missingRow) {
                    playerAdapter.updateAvailableUpdate(found, this)
                    val rowPresent = found == null ||
                        currentSearchQuery.isNotBlank() ||
                        playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE) >= 0
                    // Never latch a clean settings key if DiffUtil deferred insertion mid-layout.
                    lastRenderedSettingsKey = if (rowPresent) buildCurrentSettingsKey() else null
                    if (found != null && ::rvPlayers.isInitialized) {
                        revealUpdateBarAtTopIfAppropriate()
                    }
                    if (splashOverlayView != null) {
                        preWarmTabsBehindSplash()
                    }
                }
            }.onFailure { err ->
                android.util.Log.w("ZenTV", "Failed applying update bar safely: ${err.message}")
            }
        }
    }

    private fun cleanupSplashOverlayImmediately() {
        splashFadeZeroScaleAnim?.cancel()
        splashFadeZeroScaleAnim = null
        val overlay = splashOverlayView
        splashOverlayView = null
        val runnable = splashDismissRunnable
        splashDismissRunnable = null
        if (overlay != null) {
            if (runnable != null) overlay.removeCallbacks(runnable)
            overlay.animate().cancel()
            overlay.setLayerType(View.LAYER_TYPE_NONE, null)
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        splashLogoView?.setImageDrawable(null)
        splashLogoView = null
    }

    override fun onResume() {
        super.onResume()
        if (splashOverlayView != null) {
            MobileScreenHelper.applySplashImmersive(window)
        } else {
            MobileScreenHelper.applyImmersiveFullscreen(window, this)
        }
        if (!MobileScreenHelper.isTelevisionDevice(this)) {
            val cfg = resources.configuration
            val prev = latestConfig
            if (prev == null ||
                prev.orientation != cfg.orientation ||
                prev.screenWidthDp != cfg.screenWidthDp ||
                prev.screenHeightDp != cfg.screenHeightDp
            ) {
                applyMobileAdaptiveLayout(cfg)
                updateAdaptiveGridSpans(cfg)
                if (::matchesAdapter.isInitialized) {
                    matchesAdapter.refreshLayoutTier(this)
                }
                if (::stalkerController.isInitialized) {
                    stalkerController.onConfigurationChanged(cfg)
                }
            }
        }
        backKeyDownInWindow = false
        val returningFromPlayer = awaitingPlayerReturn
        if (returningFromPlayer) {
            awaitingPlayerReturn = false
            returnedFromPlayerElapsedMs = SystemClock.elapsedRealtime()
            navPrefs.edit()
                .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
                .remove(KEY_AWAITING_PLAYER_RETURN_TS)
                .apply()
            if (::mainContentContainer.isInitialized) {
                val keepExistingFocus = isCurrentFocusOnLastPlayedTarget()
                beginContentFocusLock(
                    anchorView = if (keepExistingFocus) null else contentFlipper,
                    patientReturn = !keepExistingFocus
                )
            }
            cancelActiveGridAnimationsForReturn()
            restoreLastPlayedFocus(isPlayerReturn = true)
        }
        val epgExpired = BeinArabicEpgRepository.purgeExpiredCacheIfAny()
        val logosExpired = com.example.data.matches.FootballLogosCcRepository.purgeExpiredCacheIfAny()
        val hasExistingMatches = unfilteredMatches.isNotEmpty() ||
            (::matchesAdapter.isInitialized && matchesAdapter.itemCount > 0)
        if (epgExpired || logosExpired || BeinArabicEpgRepository.isDirectBeinUpdateDue()) {
            if (returningFromPlayer && hasExistingMatches) {
                BeinArabicEpgRepository.prefetchDirectBeinAsync()
                if (currentTab == TAB_MATCHES && (matchesTickerJob == null || matchesTickerJob?.isActive == false)) {
                    startMatchesAutoUpdateTicker()
                }
            } else {
                unfilteredMatches = emptyList()
                matchesVersion++
                lastMatchesFetchElapsedMs = 0L
                lastRenderedMatchesKey = null
                if (currentTab == TAB_MATCHES) {
                    loadTodayMatches(focusGrid = false)
                } else {
                    BeinArabicEpgRepository.prefetchDirectBeinAsync()
                }
            }
        } else if (currentTab == TAB_MATCHES && (matchesTickerJob == null || matchesTickerJob?.isActive == false)) {
            startMatchesAutoUpdateTicker()
        }
        if (splashOverlayView == null) {
            refreshAppUpdateIfNeeded()
        }
        if (currentTab == TAB_FAVORITES && ::rvFavorites.isInitialized && ::favoritesAdapter.isInitialized) {
            favoritesAdapter.resetVisibleCategoryBarScales(rvFavorites)
        }
    }

    override fun onPause() {
        super.onPause()
        resetHeldDpadPacing()
        cancelMatchesWork()
        if (awaitingPlayerReturn) {
            if (::rootMainContainer.isInitialized) {
                rootMainContainer.removeCallbacks(releaseContentFocusLockRunnable)
            }
            persistNavigationState(awaitingPlayer = true)
        }
    }

    override fun onDestroy() {
        cleanupSplashOverlayImmediately()
        resetHeldDpadPacing()
        cancelMatchesWork()
        appUpdateCheckJob?.cancel()
        appUpdateCheckJob = null
        appUpdateRetryJob?.cancel()
        appUpdateRetryJob = null
        tabLoadDebounceJob?.cancel()
        tabLoadDebounceJob = null
        channelPlayJob?.cancel()
        channelPlayJob = null
        favoritesFilterJob?.cancel()
        favoritesFilterJob = null
        settingsLoadJob?.cancel()
        settingsLoadJob = null
        cancelAllTabAnimations()
        stopAllSkeletons()
        pendingScrollFocusGeneration++
        activeScrollFocusCleanup?.invoke()
        activeScrollFocusCleanup = null
        if (::rootMainContainer.isInitialized) {
            rootMainContainer.removeCallbacks(releaseContentFocusLockRunnable)
        }
        if (::contentTopBar.isInitialized) {
            contentTopBar.removeCallbacks(updateViewportInsetsRunnable)
        }
        if (::rvPlaylists.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvPlaylists)
        if (::rvCategories.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvCategories)
        if (::rvChannels.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvChannels)
        if (::rvStalker.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvStalker)
        if (::rvFavorites.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvFavorites)
        if (::rvMatches.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvMatches)
        if (::rvPlayers.isInitialized) ZenMotion.cancelPendingPreDrawAnim(rvPlayers)
        pagingJob?.cancel()
        pagingJob = null
        countJob?.cancel()
        countJob = null
        openCategoryJob?.cancel()
        openCategoryJob = null
        openFavoriteJob?.cancel()
        openFavoriteJob = null
        displayCachedFavJob?.cancel()
        displayCachedFavJob = null
        if (::stalkerController.isInitialized) {
            stalkerController.onDestroy()
        }
        mobileSearchZeroScaleAnim?.cancel()
        mobileSearchZeroScaleAnim = null
        mobileSearchAnimator?.cancel()
        mobileSearchAnimator = null
        mobileSearchMorphDrawable = null
        refreshSpinZeroScaleAnim?.cancel()
        refreshSpinZeroScaleAnim = null
        refreshSpinAnimator?.cancel()
        refreshSpinAnimator = null
        cancelPillSpring()
        cancelNavFocusPill()
        activeSettingsDialog?.takeIf { it.isShowing }?.dismiss()
        activeSettingsDialog = null
        isOpeningMatchesSourceDialog = false
        if (isFinishing) {
            ZenTvApplication.hasShownSplashScreen = false
            ZenTvApplication.hasActiveSession = false
            navPrefs.edit()
                .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
                .remove(KEY_AWAITING_PLAYER_RETURN_TS)
                .apply()
        }
        super.onDestroy()
    }

    private fun resetHeldDpadPacing() {
        repeatDpadAwaitingFrame = false
        lastHeldDpadDispatchMs = 0L
        runCatching { Choreographer.getInstance().removeFrameCallback(heldDpadFrameCallback) }
        if (::rootMainContainer.isInitialized && heldDpadResumePreloadPosted) {
            rootMainContainer.removeCallbacks(resumeDpadImagePreloadsRunnable)
            heldDpadResumePreloadPosted = false
        }
        TvImageLoader.get(this).setPreloadsPaused(false)
        if (::stalkerController.isInitialized) {
            stalkerController.sweepPosterPreloadsIfVisible()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (splashOverlayView != null) {
                MobileScreenHelper.applySplashImmersive(window)
            } else {
                MobileScreenHelper.applyImmersiveFullscreen(window, this)
            }
            if (startupFocusGuardPending && !contentFocusLockActive) {
                val focusOnEmptyGrid =
                    (currentFocus === rvPlaylists && homeSourceAdapter.itemCount == 0) ||
                        (currentFocus === rvFavorites && favoritesAdapter.itemCount == 0)
                if (currentFocus == null ||
                    focusOnEmptyGrid ||
                    (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible)
                ) {
                    deactivateSearchCursor()
                    if (activeSidebarTabView().requestFocus() && rootMainContainer.width > 0) {
                        startupFocusGuardPending = false
                    }
                } else if (!etSearchQuery.hasFocus()) {
                    startupFocusGuardPending = false
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!MobileScreenHelper.isTelevisionDevice(this)) {
            val activeTabBeforeRotate = if (currentTab >= 0) currentTab else TAB_FAVORITES
            val prevFocus = currentFocus
            val focusedRvPos = captureFocusedRecyclerPosition(activeTabBeforeRotate, prevFocus)
            saveTabScrollAndFocus(activeTabBeforeRotate)

            MobileScreenHelper.applyImmersiveFullscreen(window, this)
            // Keep screen & data intact; update chrome + spans without replaying tab transitions
            applyMobileAdaptiveLayout(newConfig)
            updateAdaptiveGridSpans(newConfig)
            if (::matchesAdapter.isInitialized) {
                matchesAdapter.refreshLayoutTier(this)
            }
            if (::stalkerController.isInitialized) {
                stalkerController.onConfigurationChanged(newConfig)
            }
            com.example.ui.dialog.ZenDialogSpec.notifyConfigurationChanged(newConfig)

            val isPortraitNow = MobileScreenHelper.isPortrait(this, newConfig)
            ZenMotion.crossfadeChrome(navRail)
            if (isPortraitNow) {
                ZenMotion.crossfadeChrome(mobileTopChrome)
            }
            flNavTabsWrapper.post {
                if (!isFinishing && !isDestroyed) {
                    updateSlidingPill(activeTabBeforeRotate, animate = false, isPortrait = isPortraitNow)
                }
            }

            // Restore focus in landscape after layout settles (never jump focus mid-transition)
            if (activeTabBeforeRotate == TAB_SETTINGS && pendingSettingsFocusRowTag == null) {
                resetSettingsScrollToTop()
                rvPlayers.post {
                    if (!isFinishing && !isDestroyed && currentTab == TAB_SETTINGS && pendingSettingsFocusRowTag == null) {
                        resetSettingsScrollToTop()
                    }
                }
            }
            if (!isPortraitNow) {
                rootMainContainer.post {
                    if (isFinishing || isDestroyed) return@post
                    if (activeTabBeforeRotate == TAB_SETTINGS && pendingSettingsFocusRowTag == null) {
                        resetSettingsScrollToTop()
                        val rv = activeRecyclerViewForTab(TAB_SETTINGS)
                        if (rv != null && rv.visibility == View.VISIBLE && (rv.adapter?.itemCount ?: 0) > 0) {
                            scrollToPositionAndFocus(rv, 0)
                            return@post
                        }
                    }
                    if (focusedRvPos >= 0) {
                        val activeRv = activeRecyclerViewForTab(activeTabBeforeRotate)
                        if (activeRv != null && activeRv.visibility == View.VISIBLE) {
                            scrollToPositionAndFocus(activeRv, focusedRvPos)
                            return@post
                        }
                    }
                    if (prevFocus != null && prevFocus.isAttachedToWindow && prevFocus.isFocusable) {
                        prevFocus.requestFocus()
                    } else {
                        activeSidebarTabView().requestFocus()
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        cancelMatchesWork()
        stopAllSkeletons()
        if (awaitingPlayerReturn) {
            // Only trim aggressive caches on genuinely low-RAM devices; on normal TV/mobile keeping
            // already-decoded visible posters avoids reload flicker/popping on channel exit.
            if (isLowRamDevice) {
                TvImageLoader.get(this).releaseForPlayback()
                trimActivityMemoryCaches(fullTrim = true, keepActiveFav = true)
                if (NetworkClients.isPoolInitialized()) {
                    Thread { NetworkClients.evictAllIfInitialized() }.apply {
                        isDaemon = true
                        start()
                    }
                }
                SQLiteDatabase.releaseMemory()
            }
        }
    }

    @android.annotation.SuppressLint("RestrictedApi", "GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (SystemClock.elapsedRealtime() - returnedFromPlayerElapsedMs < PLAYER_RETURN_BACK_GUARD_MS) {
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                backKeyDownInWindow = true
            } else if (event.action == KeyEvent.ACTION_UP) {
                if (!backKeyDownInWindow) {
                    // Drop orphan ACTION_UP leaked when closing an external player window
                    return true
                }
                backKeyDownInWindow = false
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        ) {
            startupFocusGuardPending = false
            if (patientReturnFocusLockActive) {
                // Hold focus calmly nowhere while the exited item finishes loading/layout.
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_UP)
            ) {
                endContentFocusLock()
            }
            val focused = currentFocus
            val inSearchEdit = focused === etSearchQuery && etSearchQuery.isCursorVisible
            if (!inSearchEdit) {
                if (event.action == KeyEvent.ACTION_UP) {
                    resetHeldDpadPacing()
                } else if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        repeatDpadAwaitingFrame = false
                        lastHeldDpadDispatchMs = SystemClock.uptimeMillis()
                    } else {
                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - lastHeldDpadDispatchMs
                        if ((repeatDpadAwaitingFrame && elapsed < HELD_DPAD_FRAME_TIMEOUT_MS) ||
                            elapsed < HELD_DPAD_MIN_INTERVAL_MS
                        ) {
                            return true
                        }
                        lastHeldDpadDispatchMs = now
                        repeatDpadAwaitingFrame = true
                        Choreographer.getInstance().postFrameCallback(heldDpadFrameCallback)
                        TvImageLoader.get(this).setPreloadsPaused(true)
                        rootMainContainer.removeCallbacks(resumeDpadImagePreloadsRunnable)
                        heldDpadResumePreloadPosted = true
                        rootMainContainer.postDelayed(resumeDpadImagePreloadsRunnable, 220L)
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
        outState.putString(KEY_HOME_MODE, homeMode.name)
        outState.putString(KEY_SESSION_SCOPE, sessionScope.name)
        outState.putInt(KEY_LEVEL, browseLevel)
        outState.putString(KEY_PLAYLIST_ID, activePlaylist?.id)
        outState.putString(KEY_CATEGORY, activeCategory)
        outState.putBoolean(KEY_RETURN_TO_FAV, returnToFavoritesOnBack)
        outState.putString(KEY_SHOWING_FAV_CAT_ID, showingCachedFavoriteCategory?.id)
        outState.putString(KEY_SEARCH, currentSearchQuery)
        outState.putInt(KEY_CHANNEL_POS, lastPlayedChannelPos)
        outState.putString(KEY_CHANNEL_ID, lastPlayedChannelId)
        outState.putLong(KEY_CHANNEL_ORDER, lastPlayedChannelOrder)
        outState.putBoolean(KEY_IN_FAV_TAB, lastPlayedInFavorites)
        outState.putBoolean(KEY_IN_STALKER_TAB, lastPlayedInStalker)
        outState.putBoolean(KEY_IN_MATCHES_TAB, lastPlayedInMatches)
        outState.putInt(KEY_MATCH_POS, lastPlayedMatchPos)
        outState.putInt(KEY_STALKER_POS, lastPlayedStalkerPos)
        outState.putString(KEY_STALKER_ID, lastPlayedStalkerId)
        outState.putInt(KEY_SEL_PLAYLIST_POS, lastSelectedPlaylistPos)
        outState.putString(KEY_SEL_PLAYLIST_ID, lastSelectedPlaylistId)
        outState.putInt(KEY_SEL_CATEGORY_POS, lastSelectedCategoryPos)
        outState.putString(KEY_SEL_CATEGORY_NAME, lastSelectedCategoryName)
        outState.putInt(KEY_SEL_FAV_POS, lastSelectedFavPos)
        outState.putString(KEY_SEL_FAV_ID, lastSelectedFavId)
        val stalkerState = if (::stalkerController.isInitialized) {
            stalkerController.exportStateJson()
        } else {
            navPrefs.getString(KEY_STALKER_STATE, null)
        }
        outState.putString(KEY_STALKER_STATE, stalkerState)
        persistNavigationState(awaitingPlayer = awaitingPlayerReturn)
    }

    companion object {
        const val TAB_HOME = 0
        const val TAB_FAVORITES = 1
        const val TAB_MATCHES = 2
        const val TAB_SETTINGS = 3

        private const val KEY_TAB = "nav_tab"
        private const val KEY_HOME_MODE = "nav_home_mode"
        private const val KEY_SESSION_SCOPE = "nav_session_scope"
        private const val KEY_LEVEL = "nav_level"
        private const val KEY_PLAYLIST_ID = "nav_playlist_id"
        private const val KEY_CATEGORY = "nav_category"
        private const val KEY_RETURN_TO_FAV = "nav_return_to_fav"
        private const val KEY_SHOWING_FAV_CAT_ID = "nav_showing_fav_cat_id"
        private const val KEY_SEARCH = "nav_search"
        private const val KEY_CHANNEL_POS = "nav_channel_pos"
        private const val KEY_CHANNEL_ID = "nav_channel_id"
        private const val KEY_CHANNEL_ORDER = "nav_channel_order"
        private const val KEY_IN_FAV_TAB = "nav_in_fav_tab"
        private const val KEY_IN_STALKER_TAB = "nav_in_stalker_tab"
        private const val KEY_IN_MATCHES_TAB = "nav_in_matches_tab"
        private const val KEY_MATCH_POS = "nav_match_pos"
        private const val KEY_STALKER_POS = "nav_stalker_pos"
        private const val KEY_STALKER_ID = "nav_stalker_id"
        private const val KEY_SEL_PLAYLIST_POS = "nav_sel_playlist_pos"
        private const val KEY_SEL_PLAYLIST_ID = "nav_sel_playlist_id"
        private const val KEY_SEL_CATEGORY_POS = "nav_sel_category_pos"
        private const val KEY_SEL_CATEGORY_NAME = "nav_sel_category_name"
        private const val KEY_SEL_FAV_POS = "nav_sel_fav_pos"
        private const val KEY_SEL_FAV_ID = "nav_sel_fav_id"
        private const val KEY_STALKER_STATE = "nav_stalker_state"
        private const val KEY_AWAITING_PLAYER_RETURN = "nav_awaiting_player"
        private const val KEY_AWAITING_PLAYER_RETURN_TS = "nav_awaiting_player_ts"
        private const val AWAITING_PLAYER_MAX_AGE_MS = 30L * 60L * 1000L
        private const val KEY_STORAGE_PROMPTED = "storage_prompted_once"
        private const val SEARCH_COUNT_CAP = 10000
        private const val PLAYER_RETURN_BACK_GUARD_MS = 850L
        private const val PATIENT_RETURN_FOCUS_WAIT_MS = 8000L
        private const val PATIENT_RETURN_LOCK_TIMEOUT_MS = 8500L
        private const val NORMAL_SCROLL_FOCUS_WAIT_MS = 280L
        private const val SCROLL_FOCUS_POLL_INTERVAL_MS = 80L
        private const val DOUBLE_BACK_EXIT_WINDOW_MS = 2000L
        private const val HELD_DPAD_MIN_INTERVAL_MS = 32L
        private const val HELD_DPAD_FRAME_TIMEOUT_MS = 84L
    }

    private fun getPlaylistAndCategorySpanCount(
        config: Configuration = latestConfig ?: resources.configuration
    ): Int {
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
            return if (isLandscape) 2 else 1
        }
        val contentW = MobileScreenHelper.getEffectiveContentWidthDp(this, config)
        return if (contentW >= 520) 2 else 1
    }

    private fun getChannelSpanCount(
        config: Configuration = latestConfig ?: resources.configuration
    ): Int {
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (!isLandscape) return 1
            // 3 columns on TV/wide landscape (>= 700dp), 2 columns on narrower phone landscape so names never cut
            return if (config.screenWidthDp >= 700) 3 else 2
        }
        val contentW = MobileScreenHelper.getEffectiveContentWidthDp(this, config)
        return when {
            contentW >= 520 -> 3
            contentW >= 280 -> 2
            else -> 1
        }
    }

    private fun getFavoritesSpanCount(
        config: Configuration = latestConfig ?: resources.configuration
    ): Int {
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            val chSpan = getChannelSpanCount(config)
            return if (chSpan == 3) 6 else chSpan
        }
        val contentW = MobileScreenHelper.getEffectiveContentWidthDp(this, config)
        return when {
            contentW >= 520 -> 6
            contentW >= 280 -> 2
            else -> 1
        }
    }

    private fun dpToPx(dp: Float): Int = (dp * resources.displayMetrics.density).toInt()

    private fun applyMobileAdaptiveLayout(config: Configuration = resources.configuration) {
        if (MobileScreenHelper.isTelevisionDevice(this)) return
        latestConfig = Configuration(config)

        val isPortrait = MobileScreenHelper.isPortrait(this, config)
        val isShortLandscape = MobileScreenHelper.isShortLandscape(this, config)
        val screenWidthDp = MobileScreenHelper.getScreenWidthDp(this, config)

        val navTabs = navTabUiList

        if (isPortrait) {
            positionContainersForPortrait(isPortrait = true, screenWidthDp = screenWidthDp)
            mobileTopChrome.background = null
            mobileTopChrome.elevation = 0f
            mobileTopChrome.setPadding(dpToPx(14f), dpToPx(8f), dpToPx(14f), dpToPx(6f))

            if (llNavTopRow.parent !== mobileTopChrome) {
                (llNavTopRow.parent as? ViewGroup)?.removeView(llNavTopRow)
                mobileTopChrome.addView(llNavTopRow, 0)
            }
            llNavTopRow.setPadding(0, dpToPx(2f), 0, dpToPx(2f))

            // Keep ZenTV logo completely steady, unclipped, & proportional (16:9) across all tabs
            llNavHeader.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            llNavHeader.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            llNavHeader.setPadding(0, 0, 0, 0)
            val mobileLogoHeightPx = dpToPx(if (screenWidthDp < 340) 42f else 46f)
            val mobileLogoWidthPx = kotlin.math.round(mobileLogoHeightPx * (16f / 9f)).toInt()
            flLogoGlowHost.layoutParams = LinearLayout.LayoutParams(mobileLogoWidthPx, mobileLogoHeightPx)
            vLogoDarkGlow.visibility = View.VISIBLE
            vLogoDarkGlow.layoutParams = FrameLayout.LayoutParams(mobileLogoWidthPx, mobileLogoHeightPx, Gravity.CENTER)
            vLogoDarkGlow.scaleX = 1.75f
            vLogoDarkGlow.scaleY = 1.95f
            ivBrandLogo.layoutParams = FrameLayout.LayoutParams(
                mobileLogoWidthPx,
                mobileLogoHeightPx,
                Gravity.CENTER
            )
            ivBrandLogo.setPadding(0, 0, 0, 0)
            ivBrandLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            ivBrandLogo.adjustViewBounds = true

            val togglePx = dpToPx(if (screenWidthDp < 360) 42f else 44f)
            flMobileSearchSlot.visibility = View.VISIBLE
            flMobileSearchSlot.layoutParams = LinearLayout.LayoutParams(
                0,
                togglePx,
                1f
            ).apply {
                marginStart = dpToPx(10f)
            }
            if (btnAddPlaylist.parent !== flMobileSearchSlot) {
                (btnAddPlaylist.parent as? ViewGroup)?.removeView(btnAddPlaylist)
                flMobileSearchSlot.addView(btnAddPlaylist, 0)
            }
            btnAddPlaylist.layoutParams = FrameLayout.LayoutParams(
                togglePx,
                togglePx,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = togglePx + dpToPx(8f)
            }
            btnAddPlaylist.translationX = 0f
            btnAddPlaylist.translationY = 0f
            btnAddPlaylist.minimumWidth = togglePx
            btnAddPlaylist.minimumHeight = togglePx

            btnMobileSearchToggle.layoutParams = FrameLayout.LayoutParams(
                togglePx,
                togglePx,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            if (llRailSearch.parent !== flMobileSearchSlot) {
                (llRailSearch.parent as? ViewGroup)?.removeView(llRailSearch)
                flMobileSearchSlot.addView(llRailSearch)
            } else {
                // Keep expanding search pill above the collapsed action squares
                llRailSearch.bringToFront()
            }
            llRailSearch.setBackgroundResource(R.drawable.bg_mobile_search_pill)
            llRailSearch.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                togglePx,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            llRailSearch.setPadding(dpToPx(12f), 0, dpToPx(4f), 0)

            (btnRefreshMatches.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = togglePx
                lp.height = togglePx
                lp.marginStart = dpToPx(8f)
                btnRefreshMatches.layoutParams = lp
            }
            btnRefreshMatches.minimumWidth = togglePx
            btnRefreshMatches.minimumHeight = togglePx

            // Floating Obsidian Bottom Dock (Apple concentric 26dp radius around 16dp active pill + 10dp padding)
            vNavBrandTopSpacer.visibility = View.GONE
            vNavTopSpacer.visibility = View.GONE
            vNavSpacer.visibility = View.GONE
            navRail.setBackgroundResource(R.drawable.bg_mobile_bottom_nav)
            navRail.outlineProvider = ViewOutlineProvider.BACKGROUND
            navRail.elevation = dpToPx(12f).toFloat()
            navRail.translationZ = 0f
            navRail.setPadding(dpToPx(10f), dpToPx(10f), dpToPx(10f), dpToPx(10f))

            llNavTabsContainer.orientation = LinearLayout.HORIZONTAL
            val iconPx = dpToPx(22f)
            val pillW = dpToPx(46f)
            val pillH = dpToPx(28f)
            navTabs.forEachIndexed { idx, entry ->
                entry.tab.layoutParams = LinearLayout.LayoutParams(0, dpToPx(56f), 1f).apply {
                    marginEnd = if (idx < navTabs.lastIndex) dpToPx(4f) else 0
                    bottomMargin = 0
                }
                entry.tab.orientation = LinearLayout.VERTICAL
                entry.tab.gravity = Gravity.CENTER
                entry.tab.setPadding(dpToPx(4f), dpToPx(5f), dpToPx(4f), dpToPx(6.5f))

                entry.flIcon.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dpToPx(25f)
                )
                entry.iconPill.layoutParams = FrameLayout.LayoutParams(pillW, pillH, Gravity.CENTER)
                entry.icon.layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)

                entry.label.includeFontPadding = false
                entry.label.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = 0
                    topMargin = dpToPx(3f)
                }
                entry.label.textSize = 11.5f
                entry.label.maxLines = 1
                entry.label.ellipsize = TextUtils.TruncateAt.END
                entry.label.gravity = Gravity.CENTER
            }

            updateContentViewportInsets()

            val compactTopBar = screenWidthDp < 480
            (btnPlaylistBack.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = if (compactTopBar) dpToPx(36f) else dpToPx(38f)
                lp.marginEnd = dpToPx(if (compactTopBar) 8f else 12f)
                btnPlaylistBack.layoutParams = lp
            }
            tvBreadcrumb.maxWidth = if (compactTopBar) dpToPx(96f) else Int.MAX_VALUE
            tvBreadcrumb.maxLines = 1
            tvBreadcrumb.ellipsize = TextUtils.TruncateAt.END
        } else {
            mobileSearchZeroScaleAnim?.cancel()
            mobileSearchZeroScaleAnim = null
            mobileSearchAnimator?.cancel()
            mobileSearchAnimator = null
            resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_search_rail)
            isMobileSearchExpanded = false
            mobileSearchUiShowingExpanded = false
            positionContainersForPortrait(isPortrait = false, screenWidthDp = screenWidthDp)

            val railWidthPx = dpToPx(if (isShortLandscape) 186f else 216f)
            navRail.setBackgroundResource(R.drawable.bg_nav_rail)
            navRail.outlineProvider = null
            navRail.elevation = 0f
            navRail.translationZ = dpToPx(12f).toFloat()
            navRail.layoutParams = LinearLayout.LayoutParams(
                railWidthPx,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val bPad = dpToPx(if (isShortLandscape) 10f else 16f)
            val hPad = dpToPx(if (isShortLandscape) 10f else 12f)
            navRail.setPadding(hPad, 0, hPad, bPad)

            vNavBrandTopSpacer.visibility = View.VISIBLE
            if (navRail.indexOfChild(vNavBrandTopSpacer) != 0) {
                navRail.removeView(vNavBrandTopSpacer)
                navRail.addView(vNavBrandTopSpacer, 0)
            }

            if (llNavTopRow.parent !== navRail || navRail.indexOfChild(llNavTopRow) != 1) {
                (llNavTopRow.parent as? ViewGroup)?.removeView(llNavTopRow)
                navRail.addView(llNavTopRow, 1)
            }
            llNavTopRow.setPadding(0, 0, 0, 0)
            llNavHeader.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            llNavHeader.gravity = Gravity.CENTER
            llNavHeader.setPadding(0, 0, 0, 0)
            val railLogoWidthPx = dpToPx(if (isShortLandscape) 128f else 156f)
            val railLogoHeightPx = kotlin.math.round(railLogoWidthPx * (9f / 16f)).toInt()
            flLogoGlowHost.layoutParams = LinearLayout.LayoutParams(railLogoWidthPx, railLogoHeightPx).apply {
                gravity = Gravity.CENTER
            }
            vLogoDarkGlow.visibility = View.GONE
            vLogoDarkGlow.scaleX = 1f
            vLogoDarkGlow.scaleY = 1f
            ivBrandLogo.layoutParams = FrameLayout.LayoutParams(
                railLogoWidthPx,
                railLogoHeightPx,
                Gravity.CENTER
            )
            ivBrandLogo.setPadding(0, 0, 0, 0)
            ivBrandLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            ivBrandLogo.adjustViewBounds = true
            flMobileSearchSlot.visibility = View.GONE
            btnMobileSearchToggle.visibility = View.GONE
            btnMobileSearchToggle.alpha = 1f
            btnMobileSearchToggle.isClickable = true
            btnAddPlaylist.alpha = 1f
            btnAddPlaylist.isClickable = true

            vNavTopSpacer.visibility = View.VISIBLE
            if (navRail.indexOfChild(vNavTopSpacer) != 2) {
                navRail.removeView(vNavTopSpacer)
                navRail.addView(vNavTopSpacer, 2)
            }

            if (llRailSearch.parent !== navRail || navRail.indexOfChild(llRailSearch) != 3) {
                (llRailSearch.parent as? ViewGroup)?.removeView(llRailSearch)
                navRail.addView(llRailSearch, 3)
            }
            llRailSearch.alpha = 1f
            etSearchQuery.alpha = 1f
            llRailSearch.setBackgroundResource(R.drawable.bg_search_rail)
            llRailSearch.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpToPx(if (isShortLandscape) 36f else 42f)
            ).apply {
                topMargin = 0
                bottomMargin = dpToPx(if (isShortLandscape) 14f else 22f)
            }
            llRailSearch.setPadding(dpToPx(10f), 0, dpToPx(4f), 0)

            val actionSquarePx = dpToPx(48f)
            if (::flHomeContainer.isInitialized && btnAddPlaylist.parent === flHomeContainer) {
                // Apple HIG bottom-trailing placement: 16-20dp safe bottom margin, 20dp effective trailing margin
                // (mainContentContainer already applies 14dp sidePad -> +6dp = 20dp)
                btnAddPlaylist.layoutParams = FrameLayout.LayoutParams(
                    actionSquarePx,
                    actionSquarePx,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    bottomMargin = dpToPx(if (isShortLandscape) 16f else 20f)
                    marginEnd = dpToPx(6f)
                }
                btnAddPlaylist.elevation = dpToPx(6f).toFloat()
                btnAddPlaylist.bringToFront()
            } else {
                btnAddPlaylist.layoutParams = LinearLayout.LayoutParams(actionSquarePx, actionSquarePx).apply {
                    marginStart = dpToPx(10f)
                    marginEnd = 0
                    topMargin = 0
                    bottomMargin = 0
                }
            }
            btnAddPlaylist.translationX = 0f
            btnAddPlaylist.translationY = 0f
            btnAddPlaylist.minimumWidth = actionSquarePx
            btnAddPlaylist.minimumHeight = actionSquarePx
            if (::contentTopBar.isInitialized && contentTopBar is ViewGroup) {
                val topBarGroup = contentTopBar as ViewGroup
                topBarGroup.clipChildren = false
                topBarGroup.clipToPadding = false
            }
            (btnRefreshMatches.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = actionSquarePx
                lp.height = actionSquarePx
                lp.marginStart = dpToPx(10f)
                btnRefreshMatches.layoutParams = lp
            }
            btnRefreshMatches.minimumWidth = actionSquarePx
            btnRefreshMatches.minimumHeight = actionSquarePx
            vNavSpacer.visibility = View.VISIBLE

            llNavTabsContainer.orientation = LinearLayout.VERTICAL
            val tabHeightPx = dpToPx(if (isShortLandscape) 38f else 48f)
            val tabMarginPx = dpToPx(if (isShortLandscape) 4f else 6f)
            val iconPx = dpToPx(if (isShortLandscape) 20f else 23f)

            for ((idx, entry) in navTabs.withIndex()) {
                entry.tab.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    tabHeightPx
                ).apply {
                    marginEnd = 0
                    bottomMargin = if (idx < navTabs.lastIndex) tabMarginPx else 0
                }
                entry.tab.orientation = LinearLayout.HORIZONTAL
                entry.tab.gravity = Gravity.CENTER_VERTICAL
                entry.tab.setPadding(dpToPx(12f), 0, dpToPx(12f), 0)

                entry.flIcon.layoutParams = LinearLayout.LayoutParams(iconPx, iconPx)
                entry.icon.layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
                entry.iconPill.visibility = View.GONE

                entry.label.layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = dpToPx(12f)
                    topMargin = 0
                }
                entry.label.includeFontPadding = true
                entry.label.textSize = if (isShortLandscape) 12.5f else 13.5f
                entry.label.maxLines = 1
                entry.label.ellipsize = TextUtils.TruncateAt.END
                entry.label.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }

            updateContentViewportInsets()

            (btnPlaylistBack.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = dpToPx(38f)
                lp.marginEnd = dpToPx(12f)
                btnPlaylistBack.layoutParams = lp
            }
            tvBreadcrumb.maxWidth = Int.MAX_VALUE
        }

        val activeTabIdx = if (currentTab >= 0) currentTab else TAB_FAVORITES
        applyNavigationPillMode(isPortrait = isPortrait, selectedTabIndex = activeTabIdx)
        updateMobileChromeForTab(activeTabIdx, animate = false)
        updateMobileTabVisuals(activeTabIdx)
        if (::contentTopBar.isInitialized && currentTab >= 0) {
            updateContentTopBar()
        }
    }

    private data class NavTabUi(
        val index: Int,
        val tab: LinearLayout,
        val flIcon: FrameLayout,
        val iconPill: View,
        val icon: ImageView,
        val label: TextView
    )

    private fun canShowPortraitHomeAdd(): Boolean =
        currentTab == TAB_HOME &&
            homeMode == HomeMode.ROOT &&
            browseLevel == 0 &&
            (!::stalkerController.isInitialized || stalkerController.level == 0)

    private fun positionContainersForPortrait(isPortrait: Boolean, screenWidthDp: Int) {
        if (isPortrait) {
            rootMainContainer.orientation = LinearLayout.VERTICAL
            flPortraitOverlay.visibility = View.VISIBLE
            mobileTopChrome.visibility = View.VISIBLE

            if (mainContentContainer.parent !== flPortraitOverlay) {
                (mainContentContainer.parent as? ViewGroup)?.removeView(mainContentContainer)
                flPortraitOverlay.addView(mainContentContainer, 0)
            }
            mainContentContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            if (mobileTopChrome.parent !== flPortraitOverlay) {
                (mobileTopChrome.parent as? ViewGroup)?.removeView(mobileTopChrome)
                flPortraitOverlay.addView(mobileTopChrome, 1)
            }
            mobileTopChrome.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )

            if (navRail.parent !== flPortraitOverlay) {
                (navRail.parent as? ViewGroup)?.removeView(navRail)
                flPortraitOverlay.addView(navRail)
            }
            val sideMarginPx = dpToPx(if (screenWidthDp < 360) 12f else 16f)
            val bottomMarginPx = dpToPx(26f)
            navRail.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                marginStart = sideMarginPx
                marginEnd = sideMarginPx
                bottomMargin = bottomMarginPx
            }
        } else {
            rootMainContainer.orientation = LinearLayout.HORIZONTAL
            flPortraitOverlay.visibility = View.GONE
            mobileTopChrome.visibility = View.GONE

            if (mobileTopChrome.parent !== rootMainContainer) {
                (mobileTopChrome.parent as? ViewGroup)?.removeView(mobileTopChrome)
                rootMainContainer.addView(mobileTopChrome, 0)
            }
            mobileTopChrome.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )

            if (navRail.parent !== rootMainContainer || rootMainContainer.indexOfChild(navRail) != 1) {
                (navRail.parent as? ViewGroup)?.removeView(navRail)
                val navIdx = if (rootMainContainer.indexOfChild(mobileTopChrome) >= 0) 1 else 0
                rootMainContainer.addView(navRail, navIdx.coerceAtMost(rootMainContainer.childCount))
            }

            if (mainContentContainer.parent !== rootMainContainer || rootMainContainer.indexOfChild(mainContentContainer) != 2) {
                (mainContentContainer.parent as? ViewGroup)?.removeView(mainContentContainer)
                val overlayIdx = rootMainContainer.indexOfChild(flPortraitOverlay)
                val targetIdx = if (overlayIdx >= 0) overlayIdx else rootMainContainer.childCount
                rootMainContainer.addView(mainContentContainer, targetIdx)
            }
            mainContentContainer.layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f
            )

            // Mobile landscape: float + button directly over Home content so cards & bouncy scroll remain visible behind it
            if (::flHomeContainer.isInitialized) {
                if (btnAddPlaylist.parent !== flHomeContainer) {
                    (btnAddPlaylist.parent as? ViewGroup)?.removeView(btnAddPlaylist)
                    flHomeContainer.addView(btnAddPlaylist)
                }
                btnAddPlaylist.bringToFront()
            }
        }
    }

    private fun isInStalkerSectionsMenu(): Boolean =
        currentTab == TAB_HOME &&
            homeMode == HomeMode.STALKER &&
            ::stalkerController.isInitialized &&
            stalkerController.level == 1

    private fun applyRailSearchAvailability(@Suppress("UNUSED_PARAMETER") disabled: Boolean) {
        if (!::etSearchQuery.isInitialized || !::llRailSearch.isInitialized) return
        if (llRailSearch.alpha != 1f) llRailSearch.alpha = 1f
        if (etSearchQuery.alpha != 1f) etSearchQuery.alpha = 1f
        etSearchQuery.isEnabled = true
        etSearchQuery.isFocusable = !contentFocusLockActive
        llRailSearch.isClickable = true
        btnClearSearch.visibility = if (currentSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateMobileChromeForTab(
        tabIndex: Int,
        animate: Boolean = false,
        onExpandComplete: (() -> Unit)? = null
    ) {
        val inStalkerSections = isInStalkerSectionsMenu()
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            applyRailSearchAvailability(false)
            return
        }
        val cfg = latestConfig ?: resources.configuration
        val isPortrait = MobileScreenHelper.isPortrait(this, cfg)

        if (isPortrait) {
            val searchAvailable = (tabIndex == TAB_HOME || tabIndex == TAB_FAVORITES) && !inStalkerSections
            val expanded = searchAvailable &&
                (isMobileSearchExpanded || currentSearchQuery.isNotEmpty())
            val showAddAtRest = !expanded && canShowPortraitHomeAdd()
            val screenWidthDp = MobileScreenHelper.getScreenWidthDp(this, cfg)
            val togglePx = dpToPx(if (screenWidthDp < 360) 42f else 44f)

            if (!searchAvailable) {
                mobileSearchZeroScaleAnim?.cancel()
                mobileSearchZeroScaleAnim = null
                mobileSearchAnimator?.cancel()
                mobileSearchAnimator = null
                mobileSearchUiShowingExpanded = false
                if (etSearchQuery.hasFocus() || etSearchQuery.isCursorVisible) {
                    deactivateSearchCursor()
                    etSearchQuery.clearFocus()
                }
                resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_mobile_search_pill)
                // Keep INVISIBLE (not GONE) so the top header keeps consistent height & ZenTV stays left-anchored
                flMobileSearchSlot.visibility = View.INVISIBLE
                btnAddPlaylist.visibility = View.GONE
                btnAddPlaylist.alpha = 1f
                btnAddPlaylist.isClickable = true
                llRailSearch.visibility = View.GONE
                btnMobileSearchToggle.visibility = View.GONE
                btnClearSearch.visibility = View.GONE
                return
            }

            flMobileSearchSlot.clipChildren = false
            flMobileSearchSlot.clipToPadding = false
            llRailSearch.clipChildren = false
            llRailSearch.clipToPadding = false
            flMobileSearchSlot.visibility = View.VISIBLE
            val slotW = flMobileSearchSlot.width
            val canAnimate = animate &&
                mobileSearchUiShowingExpanded != expanded &&
                flMobileSearchSlot.isLaidOut &&
                slotW > togglePx

            if (!canAnimate) {
                mobileSearchZeroScaleAnim?.cancel()
                mobileSearchZeroScaleAnim = null
                mobileSearchAnimator?.cancel()
                mobileSearchAnimator = null
                mobileSearchUiShowingExpanded = expanded
                resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_mobile_search_pill)
                if (expanded) {
                    mobileSearchMorphProgress = 1f
                    mobileSearchMorphVelocity = 0f
                    mobileSearchMorphHeightScale = 1f
                    btnMobileSearchToggle.visibility = View.GONE
                    btnMobileSearchToggle.alpha = 1f
                    btnMobileSearchToggle.isClickable = true
                    btnAddPlaylist.visibility = View.GONE
                    btnAddPlaylist.alpha = 1f
                    btnAddPlaylist.isClickable = true
                    llRailSearch.visibility = View.VISIBLE
                    ensureMobileSearchRailMatchParent(togglePx)
                    llRailSearch.alpha = 1f
                    etSearchQuery.alpha = 1f
                    btnClearSearch.visibility = View.VISIBLE
                    onExpandComplete?.invoke()
                } else {
                    mobileSearchMorphProgress = 0f
                    mobileSearchMorphVelocity = 0f
                    mobileSearchMorphHeightScale = 1f
                    llRailSearch.visibility = View.GONE
                    ensureMobileSearchRailMatchParent(togglePx)
                    llRailSearch.alpha = 1f
                    etSearchQuery.alpha = 1f
                    btnMobileSearchToggle.visibility = View.VISIBLE
                    btnMobileSearchToggle.alpha = 1f
                    btnMobileSearchToggle.isClickable = true
                    btnAddPlaylist.visibility = if (showAddAtRest) View.VISIBLE else View.GONE
                    btnAddPlaylist.alpha = 1f
                    btnAddPlaylist.isClickable = true
                    btnClearSearch.visibility = if (currentSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                }
                return
            }

            // Capture exact live presentation state BEFORE canceling any in-flight spring
            // so mid-flight expand/collapse reversals blend seamlessly with zero jump.
            val wasAnimating = mobileSearchAnimator?.isRunning == true ||
                mobileSearchZeroScaleAnim?.isRunning == true
            val startP = if (wasAnimating) {
                mobileSearchMorphProgress
            } else {
                if (expanded) 0f else 1f
            }
            val startV = if (wasAnimating) {
                mobileSearchMorphVelocity
            } else {
                0f
            }
            val startHeightScale = if (wasAnimating) {
                mobileSearchMorphHeightScale
            } else {
                1f
            }

            mobileSearchZeroScaleAnim?.cancel()
            mobileSearchZeroScaleAnim = null
            mobileSearchAnimator?.cancel()
            mobileSearchAnimator = null
            mobileSearchUiShowingExpanded = expanded

            val targetP = if (expanded) 1f else 0f
            val travelFrac = kotlin.math.abs(targetP - startP).coerceIn(0.25f, 1f)
            val durationMs = if (expanded) ZenMotion.searchExpandDurationMs() else ZenMotion.searchCollapseDurationMs()
            val totalSec = durationMs / 1000f
            val omega = if (expanded) 17.8f else 19.6f
            val zeta = if (expanded) 0.72f else 0.70f

            // Keep llRailSearch at full slotW × togglePx ONCE — zero requestLayout() per frame!
            ensureMobileSearchRailMatchParent(togglePx)
            val density = resources.displayMetrics.density
            val morphDrawable = mobileSearchMorphDrawable ?: MorphSearchPillDrawable(
                fillColor = 0xFF1F1C17.toInt(),
                strokeColor = 0x44D4AF37,
                strokeWidthPx = 1f * density,
                cornerRadiusPx = 12f * density
            ).also { mobileSearchMorphDrawable = it }
            llRailSearch.background = morphDrawable
            llRailSearch.visibility = View.VISIBLE
            llRailSearch.alpha = 1f
            llRailSearch.bringToFront()

            // Cancel any lingering press-down scale on the toggle square and hand off seamlessly
            // to the exact same rounded-square shape + single icon inside llRailSearch.
            btnMobileSearchToggle.animate().cancel()
            btnMobileSearchToggle.scaleX = 1f
            btnMobileSearchToggle.scaleY = 1f
            btnMobileSearchToggle.visibility = View.INVISIBLE
            btnMobileSearchToggle.isClickable = false

            val addWasVisible = btnAddPlaylist.visibility == View.VISIBLE
            val shouldRevealAdd = !expanded && canShowPortraitHomeAdd()
            val showAddDuringAnim = if (expanded) addWasVisible else shouldRevealAdd
            if (showAddDuringAnim) {
                btnAddPlaylist.visibility = View.VISIBLE
                btnAddPlaylist.isClickable = false
            }

            btnClearSearch.visibility = View.VISIBLE
            val searchIconView = llRailSearch.getChildAt(0) as? ImageView
            val restIconCenterX = dpToPx(12f) + dpToPx(20f) * 0.5f
            val etLeftInRail = dpToPx(12f + 20f + 8f)
            val maxLeftOvershootPx = dpToPx(4.2f).toFloat()
            val maxPinchRightPx = dpToPx(3.6f).toFloat()
            val maxRightBreathePx = dpToPx(1.0f).toFloat()
            val maxAddShiftPx = dpToPx(12f).toFloat()
            val minW = (togglePx - maxPinchRightPx).coerceAtLeast(togglePx * 0.85f)
            val halfH = togglePx * 0.5f
            val toggleFloat = togglePx.toFloat()
            val slotFloat = slotW.toFloat()
            val stretchAmp = 0.23f * travelFrac   // dips height to ~0.89x mid-flight
            val compressAmp = (if (expanded) 0.14f else 0.18f) * travelFrac // swells to ~1.08–1.10x on impact
            val reboundAmp = 0.055f * travelFrac

            fun renderMorphFrame(rawFrac: Float) {
                val tSec = rawFrac * totalSec
                ZenMotion.evalDampedSpring(
                    x0 = startP,
                    v0 = startV,
                    target = targetP,
                    angularFreq = omega,
                    dampingRatio = zeta,
                    elapsedSec = tSec,
                    out = mobileSearchSpringOut
                )
                val p = mobileSearchSpringOut[0]
                val v = mobileSearchSpringOut[1]
                mobileSearchMorphProgress = p
                mobileSearchMorphVelocity = v

                // Volume-preserving 4-phase liquid squash & stretch blended smoothly from startHeightScale
                ZenMotion.evaluateLiquidPillScale(
                    timeFraction = rawFrac,
                    stretchAmt = stretchAmp,
                    compressAmt = compressAmp,
                    out = mobileSearchLiquidOut,
                    reboundAmt = reboundAmp
                )
                val lutHeightScale = mobileSearchLiquidOut[1]
                val blendIn = (rawFrac / 0.14f).coerceIn(0f, 1f)
                val smoothBlend = blendIn * blendIn * (3f - 2f * blendIn)
                val hScale = (startHeightScale + (lutHeightScale - startHeightScale) * smoothBlend)
                    .coerceIn(0.86f, 1.12f)
                mobileSearchMorphHeightScale = hScale

                // Compute morphing rounded-rect edges with right edge anchored at slotW
                val rawWidth = toggleFloat + (slotFloat - toggleFloat) * p
                val morphWidth = rawWidth.coerceIn(minW, slotFloat + maxLeftOvershootPx)
                val rightBreathe = if (p > 1f) {
                    ((p - 1f) * toggleFloat * 0.22f).coerceIn(0f, maxRightBreathePx)
                } else {
                    0f
                }
                val morphRight = slotFloat + rightBreathe
                val morphLeft = morphRight - morphWidth
                val morphHalfH = halfH * hScale
                val morphTop = halfH - morphHalfH
                val morphBottom = halfH + morphHalfH
                morphDrawable.setMorphBounds(morphLeft, morphTop, morphRight, morphBottom)

                val clampedP = p.coerceIn(0f, 1f)

                // Single real search icon rides continuously inside the stretching liquid square
                if (searchIconView != null) {
                    val iconOffsetFromLeft = toggleFloat * 0.5f + (restIconCenterX - toggleFloat * 0.5f) * clampedP
                    val targetIconCenterX = morphLeft + iconOffsetFromLeft
                    searchIconView.translationX = targetIconCenterX - restIconCenterX
                    // Subtle match from 22dp (toggle icon) -> 20dp (rail icon) with gentle liquid pulse
                    val baseIconScale = 1.10f - 0.10f * clampedP
                    val liquidPulse = 1f + (hScale - 1f) * 0.35f
                    searchIconView.scaleX = baseIconScale * liquidPulse
                    searchIconView.scaleY = baseIconScale * liquidPulse
                }

                // Clip & glide EditText strictly inside the morphing pill bounds (zero text overflow!)
                val etAlpha = if (expanded) {
                    ((clampedP - 0.26f) / 0.58f).coerceIn(0f, 1f)
                } else {
                    ((clampedP - 0.55f) / 0.45f).coerceIn(0f, 1f)
                }
                etSearchQuery.alpha = etAlpha
                etSearchQuery.translationX = (1f - clampedP) * dpToPx(14f).toFloat()
                val etW = etSearchQuery.width
                val etH = etSearchQuery.height
                if (etW > 0 && etH > 0) {
                    val clipLeft = (morphLeft + dpToPx(8f) - etLeftInRail).toInt().coerceIn(0, etW)
                    mobileSearchClipRect.set(clipLeft, 0, etW, etH)
                    etSearchQuery.clipBounds = mobileSearchClipRect
                }

                // Clear (×) button pops cleanly after the bar widens and exits early on collapse
                val clearProgress = if (expanded) {
                    ((clampedP - 0.44f) / 0.46f).coerceIn(0f, 1f)
                } else {
                    ((clampedP - 0.62f) / 0.36f).coerceIn(0f, 1f)
                }
                btnClearSearch.alpha = clearProgress
                val clearScale = 0.62f + 0.38f * clearProgress
                btnClearSearch.scaleX = clearScale
                btnClearSearch.scaleY = clearScale

                // Coordinate the adjacent '+' square button cleanly behind the sweeping liquid edge
                if (showAddDuringAnim) {
                    val addProgress = ((0.64f - clampedP) / 0.46f).coerceIn(0f, 1f)
                    btnAddPlaylist.alpha = addProgress
                    val addScale = 0.72f + 0.28f * addProgress
                    btnAddPlaylist.scaleX = addScale
                    btnAddPlaylist.scaleY = addScale
                    btnAddPlaylist.translationX = (1f - addProgress) * maxAddShiftPx
                }
            }

            fun finishMorphSettled() {
                if (expanded && isMobileSearchExpanded) {
                    mobileSearchMorphProgress = 1f
                    mobileSearchMorphVelocity = 0f
                    mobileSearchMorphHeightScale = 1f
                    resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_mobile_search_pill)
                    ensureMobileSearchRailMatchParent(togglePx)
                    llRailSearch.visibility = View.VISIBLE
                    llRailSearch.alpha = 1f
                    etSearchQuery.alpha = 1f
                    btnClearSearch.visibility = View.VISIBLE
                    btnMobileSearchToggle.visibility = View.GONE
                    btnMobileSearchToggle.alpha = 1f
                    btnMobileSearchToggle.isClickable = true
                    btnAddPlaylist.visibility = View.GONE
                    btnAddPlaylist.alpha = 1f
                    btnAddPlaylist.isClickable = true
                    onExpandComplete?.invoke()
                } else if (!expanded && !isMobileSearchExpanded) {
                    mobileSearchMorphProgress = 0f
                    mobileSearchMorphVelocity = 0f
                    mobileSearchMorphHeightScale = 1f
                    resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_mobile_search_pill)
                    llRailSearch.visibility = View.GONE
                    ensureMobileSearchRailMatchParent(togglePx)
                    llRailSearch.alpha = 1f
                    etSearchQuery.alpha = 1f
                    btnClearSearch.visibility = View.GONE
                    btnMobileSearchToggle.visibility = View.VISIBLE
                    btnMobileSearchToggle.alpha = 1f
                    btnMobileSearchToggle.isClickable = true
                    btnAddPlaylist.visibility = if (canShowPortraitHomeAdd()) View.VISIBLE else View.GONE
                    btnAddPlaylist.alpha = 1f
                    btnAddPlaylist.isClickable = true
                }
            }

            // Render frame 0 synchronously so there is zero single-frame gap when hiding btnMobileSearchToggle
            renderMorphFrame(0f)

            if (ValueAnimator.areAnimatorsEnabled()) {
                val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = durationMs
                    interpolator = LinearInterpolator()
                    var cancelled = false
                    addUpdateListener { va ->
                        renderMorphFrame(va.animatedValue as Float)
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (mobileSearchAnimator === animation) {
                                mobileSearchAnimator = null
                            }
                            if (!cancelled) {
                                finishMorphSettled()
                            }
                        }
                    })
                }
                mobileSearchAnimator = anim
                anim.start()
            } else {
                mobileSearchZeroScaleAnim = ZenMotion.animateZeroScale(
                    durationMs = durationMs,
                    interpolator = LinearInterpolator(),
                    onUpdate = { rawF, _ ->
                        renderMorphFrame(rawF)
                    },
                    onEnd = {
                        mobileSearchZeroScaleAnim = null
                        finishMorphSettled()
                    },
                    onCancel = {
                        mobileSearchZeroScaleAnim = null
                    }
                )
            }
        } else {
            mobileSearchZeroScaleAnim?.cancel()
            mobileSearchZeroScaleAnim = null
            mobileSearchAnimator?.cancel()
            mobileSearchAnimator = null
            mobileSearchUiShowingExpanded = false
            resetMobileSearchMorphVisuals(restoreBgRes = R.drawable.bg_search_rail)
            flMobileSearchSlot.visibility = View.GONE
            btnMobileSearchToggle.visibility = View.GONE
            btnMobileSearchToggle.alpha = 1f
            btnMobileSearchToggle.isClickable = true
            btnAddPlaylist.alpha = 1f
            btnAddPlaylist.isClickable = true
            llRailSearch.visibility = View.VISIBLE
            applyRailSearchAvailability(false)
        }
    }

    private fun ensureMobileSearchRailMatchParent(togglePx: Int) {
        val lp = llRailSearch.layoutParams
        if (lp !is FrameLayout.LayoutParams ||
            lp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            lp.height != togglePx ||
            lp.gravity != (Gravity.END or Gravity.CENTER_VERTICAL)
        ) {
            llRailSearch.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                togglePx,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        }
    }

    private fun resetMobileSearchMorphVisuals(restoreBgRes: Int? = null) {
        if (restoreBgRes != null && ::llRailSearch.isInitialized) {
            llRailSearch.setBackgroundResource(restoreBgRes)
        }
        if (::llRailSearch.isInitialized) {
            (llRailSearch.getChildAt(0) as? ImageView)?.let { icon ->
                icon.translationX = 0f
                icon.scaleX = 1f
                icon.scaleY = 1f
            }
        }
        if (::etSearchQuery.isInitialized) {
            etSearchQuery.clipBounds = null
            etSearchQuery.translationX = 0f
            etSearchQuery.alpha = 1f
        }
        if (::btnClearSearch.isInitialized) {
            btnClearSearch.scaleX = 1f
            btnClearSearch.scaleY = 1f
            btnClearSearch.alpha = 1f
        }
        if (::btnAddPlaylist.isInitialized) {
            btnAddPlaylist.scaleX = 1f
            btnAddPlaylist.scaleY = 1f
            btnAddPlaylist.translationX = 0f
            btnAddPlaylist.alpha = 1f
        }
        if (::btnMobileSearchToggle.isInitialized) {
            btnMobileSearchToggle.animate().cancel()
            btnMobileSearchToggle.scaleX = 1f
            btnMobileSearchToggle.scaleY = 1f
            btnMobileSearchToggle.alpha = 1f
        }
    }

    private fun cancelNavFocusPill() {
        navFocusPillPendingHideRunnable?.let { r ->
            if (::flNavTabsWrapper.isInitialized) flNavTabsWrapper.removeCallbacks(r)
        }
        navFocusPillPendingHideRunnable = null
        navFocusPillZeroScaleAnim?.let { anim ->
            navFocusPillZeroScaleAnim = null
            anim.cancel()
        }
        navFocusPillAnimator?.let { anim ->
            navFocusPillAnimator = null
            anim.cancel()
        }
        if (::vNavFocusPill.isInitialized) {
            vNavFocusPill.animate().cancel()
            if (vNavFocusPill.layerType != View.LAYER_TYPE_NONE) {
                vNavFocusPill.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        }
    }

    private fun updateNavFocusPill(focusedTab: View?, animate: Boolean) {
        if (!::vNavFocusPill.isInitialized || !::flNavTabsWrapper.isInitialized) return
        val isPortraitNow = !MobileScreenHelper.isTelevisionDevice(this) &&
            MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
        if (isPortraitNow) {
            cancelNavFocusPill()
            vNavFocusPill.visibility = View.GONE
            return
        }

        val isTvPill = MobileScreenHelper.isTelevisionDevice(this)
        if (focusedTab == null) {
            if (vNavFocusPill.visibility != View.VISIBLE) return
            cancelNavFocusPill()
            if (!animate || isRestoringUi) {
                vNavFocusPill.visibility = View.GONE
                vNavFocusPill.alpha = 1f
                vNavFocusPill.scaleX = 1f
                vNavFocusPill.scaleY = 1f
                if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                return
            }
            val startAlpha = vNavFocusPill.alpha
            val hideDurMs = ZenMotion.effectiveDurationMs(this, 130L, isTvPill)
            if (ValueAnimator.areAnimatorsEnabled()) {
                val fadeAnim = ValueAnimator.ofFloat(startAlpha, 0f).apply {
                    duration = hideDurMs
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR
                    addUpdateListener { va ->
                        val a = va.animatedValue as Float
                        vNavFocusPill.alpha = a
                        if (!isTvPill) {
                            val s = 0.96f + 0.04f * a
                            vNavFocusPill.scaleX = s
                            vNavFocusPill.scaleY = s
                        } else {
                            flNavTabsWrapper.postInvalidateOnAnimation()
                        }
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (navFocusPillAnimator === animation) {
                                navFocusPillAnimator = null
                                vNavFocusPill.visibility = View.GONE
                                vNavFocusPill.alpha = 1f
                                vNavFocusPill.scaleX = 1f
                                vNavFocusPill.scaleY = 1f
                                if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                            }
                        }
                        override fun onAnimationCancel(animation: Animator) {
                            if (navFocusPillAnimator === animation) {
                                navFocusPillAnimator = null
                            }
                            if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                        }
                    })
                }
                navFocusPillAnimator = fadeAnim
                fadeAnim.start()
            } else {
                navFocusPillZeroScaleAnim = ZenMotion.animateZeroScale(
                    durationMs = 130L,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        val a = startAlpha * (1f - p)
                        vNavFocusPill.alpha = a
                        if (!isTvPill) {
                            val s = 0.96f + 0.04f * a
                            vNavFocusPill.scaleX = s
                            vNavFocusPill.scaleY = s
                        } else {
                            flNavTabsWrapper.postInvalidateOnAnimation()
                        }
                    },
                    onEnd = {
                        navFocusPillZeroScaleAnim = null
                        vNavFocusPill.visibility = View.GONE
                        vNavFocusPill.alpha = 1f
                        vNavFocusPill.scaleX = 1f
                        vNavFocusPill.scaleY = 1f
                        if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                    },
                    onCancel = {
                        navFocusPillZeroScaleAnim = null
                        if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                    }
                )
            }
            return
        }

        if (!flNavTabsWrapper.isLaidOut || focusedTab.width <= 0 || focusedTab.height <= 0) {
            flNavTabsWrapper.post {
                if (!isFinishing && !isDestroyed && focusedTab.hasFocus()) {
                    updateNavFocusPill(focusedTab, animate = false)
                }
            }
            return
        }

        val targetX = llNavTabsContainer.x + focusedTab.left
        val targetY = llNavTabsContainer.y + focusedTab.top
        val targetW = focusedTab.width
        val targetH = focusedTab.height

        val lp = vNavFocusPill.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            vNavFocusPill.layoutParams = lp
        }

        val wasVisible = vNavFocusPill.visibility == View.VISIBLE && vNavFocusPill.width > 0
        cancelNavFocusPill()
        vNavFocusPill.visibility = View.VISIBLE
        vNavFocusPill.scaleX = 1f
        vNavFocusPill.scaleY = 1f

        if (!wasVisible || !animate || isRestoringUi) {
            vNavFocusPill.translationX = targetX
            vNavFocusPill.translationY = targetY
            if (!wasVisible && animate && !isRestoringUi) {
                vNavFocusPill.alpha = 0f
                if (!isTvPill) {
                    vNavFocusPill.scaleX = 0.95f
                    vNavFocusPill.scaleY = 0.95f
                }
                val showDurMs = ZenMotion.effectiveDurationMs(this, 190L, isTvPill)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    val fadeIn = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = showDurMs
                        interpolator = ZenMotion.SPRING_SNAPPY_INTERPOLATOR
                        addUpdateListener { va ->
                            val p = va.animatedValue as Float
                            vNavFocusPill.alpha = p.coerceIn(0f, 1f)
                            if (!isTvPill) {
                                val s = 0.95f + 0.05f * p
                                vNavFocusPill.scaleX = s
                                vNavFocusPill.scaleY = s
                            } else {
                                flNavTabsWrapper.postInvalidateOnAnimation()
                            }
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                if (navFocusPillAnimator === animation) {
                                    navFocusPillAnimator = null
                                }
                                vNavFocusPill.alpha = 1f
                                vNavFocusPill.scaleX = 1f
                                vNavFocusPill.scaleY = 1f
                                if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                            }
                            override fun onAnimationCancel(animation: Animator) {
                                if (navFocusPillAnimator === animation) {
                                    navFocusPillAnimator = null
                                }
                                if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                            }
                        })
                    }
                    navFocusPillAnimator = fadeIn
                    fadeIn.start()
                } else {
                    navFocusPillZeroScaleAnim = ZenMotion.animateZeroScale(
                        durationMs = 190L,
                        interpolator = ZenMotion.SPRING_SNAPPY_INTERPOLATOR,
                        onUpdate = { _, p ->
                            vNavFocusPill.alpha = p.coerceIn(0f, 1f)
                            if (!isTvPill) {
                                val s = 0.95f + 0.05f * p
                                vNavFocusPill.scaleX = s
                                vNavFocusPill.scaleY = s
                            } else {
                                flNavTabsWrapper.postInvalidateOnAnimation()
                            }
                        },
                        onEnd = {
                            navFocusPillZeroScaleAnim = null
                            vNavFocusPill.alpha = 1f
                            vNavFocusPill.scaleX = 1f
                            vNavFocusPill.scaleY = 1f
                            if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                        },
                        onCancel = {
                            navFocusPillZeroScaleAnim = null
                            if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                        }
                    )
                }
            } else {
                vNavFocusPill.alpha = 1f
                if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
            }
            return
        }

        val startX = vNavFocusPill.translationX
        val startY = vNavFocusPill.translationY
        val distPx = kotlin.math.hypot(targetX - startX, targetY - startY)
        if (distPx <= 0.5f && vNavFocusPill.alpha >= 0.99f) {
            vNavFocusPill.translationX = targetX
            vNavFocusPill.translationY = targetY
            vNavFocusPill.alpha = 1f
            vNavFocusPill.scaleX = 1f
            vNavFocusPill.scaleY = 1f
            return
        }

        val startAlpha = vNavFocusPill.alpha
        navFocusStartX = startX
        navFocusStartY = startY
        val deltaX = targetX - startX
        val deltaY = targetY - startY
        val focusDirY = if (deltaY >= 0f) 1f else -1f
        val rowJump = ((distPx / targetH.toFloat().coerceAtLeast(1f)) - 1f).coerceIn(0f, 3f)
        val durMs = ZenMotion.effectiveDurationMs(
            this,
            (255f + rowJump * 35f).toLong().coerceIn(245L, 345L),
            isTvPill
        )
        val focusStretchY = (0.08f + 0.018f * rowJump).coerceAtMost(0.13f)
        val focusCompressY = 0.042f
        val focusReboundY = 0.018f
        val focusLagScalePx = focusStretchY * targetH.toFloat().coerceAtLeast(1f) * 0.14f
        vNavFocusPill.pivotX = targetW * 0.5f
        vNavFocusPill.pivotY = targetH * 0.5f

        val applyFocusStep: (Float, Float) -> Unit = { rawT, p ->
            if (isTvPill) {
                // On Mali-450 TV keep pure translation (no non-uniform stroke scaling = zero vertical border slivers)
                vNavFocusPill.translationX = navFocusStartX + deltaX * p
                vNavFocusPill.translationY = navFocusStartY + deltaY * p
                flNavTabsWrapper.postInvalidateOnAnimation()
            } else {
                ZenMotion.evaluateLiquidPillScale(
                    timeFraction = rawT,
                    stretchAmt = focusStretchY,
                    compressAmt = focusCompressY,
                    out = pillScaleScratch,
                    reboundAmt = focusReboundY
                )
                val lagOffsetY = pillScaleScratch[2] * focusDirY * focusLagScalePx
                vNavFocusPill.translationX = navFocusStartX + deltaX * p
                vNavFocusPill.translationY = navFocusStartY + deltaY * p + lagOffsetY
                val availPadPerSide = (navRail.paddingLeft - dpToPx(2f)).coerceAtLeast(0)
                val maxFocusScaleX = if (targetW > 0) 1f + (availPadPerSide * 2f) / targetW.toFloat() else 1f
                vNavFocusPill.scaleY = pillScaleScratch[0]
                vNavFocusPill.scaleX = pillScaleScratch[1].coerceAtMost(maxFocusScaleX)
            }
            if (startAlpha < 0.99f) {
                vNavFocusPill.alpha = (startAlpha + (1f - startAlpha) * p).coerceIn(0f, 1f)
            }
        }

        // Zero FBO allocation: pure GPU translation + Apple spring LUT (locked 60fps on Mali-450)
        if (ValueAnimator.areAnimatorsEnabled()) {
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durMs
                interpolator = ZenMotion.SPRING_APPLE_PILL_INTERPOLATOR
                addUpdateListener { va ->
                    applyFocusStep(va.animatedFraction, va.animatedValue as Float)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (navFocusPillAnimator === animation) {
                            navFocusPillAnimator = null
                            vNavFocusPill.translationX = targetX
                            vNavFocusPill.translationY = targetY
                            vNavFocusPill.alpha = 1f
                            vNavFocusPill.scaleX = 1f
                            vNavFocusPill.scaleY = 1f
                            if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                        }
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        vNavFocusPill.scaleX = 1f
                        vNavFocusPill.scaleY = 1f
                        if (navFocusPillAnimator === animation) {
                            navFocusPillAnimator = null
                        }
                        if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                    }
                })
            }
            navFocusPillAnimator = anim
            anim.start()
        } else {
            navFocusPillZeroScaleAnim = ZenMotion.animateZeroScale(
                durationMs = (255f + rowJump * 35f).toLong().coerceIn(245L, 345L),
                interpolator = ZenMotion.SPRING_APPLE_PILL_INTERPOLATOR,
                onUpdate = { rawT, p -> applyFocusStep(rawT, p) },
                onEnd = {
                    navFocusPillZeroScaleAnim = null
                    vNavFocusPill.translationX = targetX
                    vNavFocusPill.translationY = targetY
                    vNavFocusPill.alpha = 1f
                    vNavFocusPill.scaleX = 1f
                    vNavFocusPill.scaleY = 1f
                    if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                },
                onCancel = {
                    vNavFocusPill.scaleX = 1f
                    vNavFocusPill.scaleY = 1f
                    navFocusPillZeroScaleAnim = null
                    if (isTvPill) flNavTabsWrapper.postInvalidateOnAnimation()
                }
            )
        }
    }

    private fun cancelPillSpring() {
        isNavPillAnimating = false
        pillZeroScaleAnim?.let { anim ->
            pillZeroScaleAnim = null
            anim.cancel()
        }
        pillSpringAnimator?.let { anim ->
            pillSpringAnimator = null
            anim.cancel()
        }
        if (::vNavSlidingPill.isInitialized) {
            vNavSlidingPill.animate().cancel()
            vNavSlidingPill.scaleX = 1f
            vNavSlidingPill.scaleY = 1f
            if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
                vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        }
    }

    private fun applyNavigationPillMode(isPortrait: Boolean, selectedTabIndex: Int) {
        if (!::vNavSlidingPill.isInitialized) return
        for (entry in navTabUiList) {
            if (entry.iconPill.visibility != View.GONE) {
                entry.iconPill.animate().cancel()
                entry.iconPill.visibility = View.GONE
            }
            entry.icon.scaleX = 1f
            entry.icon.scaleY = 1f
            if (isPortrait) {
                entry.tab.background = null
            } else {
                entry.tab.setBackgroundResource(R.drawable.bg_nav_item_focus_only)
            }
        }
        vNavSlidingPill.setBackgroundResource(
            if (isPortrait) R.drawable.bg_mobile_nav_pill_active else R.drawable.bg_nav_sliding_pill
        )
        vNavSlidingPill.visibility = View.VISIBLE
        updateSlidingPill(selectedTabIndex, animate = false, isPortrait = isPortrait)
        if (isPortrait) {
            cancelNavFocusPill()
            if (::vNavFocusPill.isInitialized) vNavFocusPill.visibility = View.GONE
        } else {
            val focusedTab = navTabUiList.firstOrNull { it.tab.hasFocus() }?.tab
            if (focusedTab != null) {
                updateNavFocusPill(focusedTab, animate = false)
            }
        }
    }

    private fun syncPortraitNavTabColorsImmediate(selectedTabIndex: Int) {
        if (!::navTabUiList.isInitialized) return
        val goldColor = ContextCompat.getColor(this, R.color.zen_gold)
        val primaryColor = ContextCompat.getColor(this, R.color.zen_text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.zen_text_secondary)
        for (entry in navTabUiList) {
            val active = entry.index == selectedTabIndex
            if (entry.index in navTabLitWeights.indices) {
                navTabLitWeights[entry.index] = if (active) 1f else 0f
            }
            entry.label.setTextColor(if (active) primaryColor else mutedColor)
            entry.icon.setColorFilter(if (active) goldColor else mutedColor)
        }
    }

    /**
     * Zero-allocation nav pill glide for `v_nav_sliding_pill`:
     * - Portrait mobile uses Ease-In-Out -> CubicBezier(0.22, 1, 0.36, 1) and binds icon/text gold
     *   transitions strictly to the glider's physical arrival over the destination button.
     * - TV & Landscape use CubicBezier(0.22, 1, 0.36, 1) with hardware layer strictly while animating
     *   and instantaneous position capture on rapid re-taps (zero exp() math, zero snap glitches).
     */
    private fun updateSlidingPill(selectedTabIndex: Int, animate: Boolean, isPortrait: Boolean) {
        if (!::vNavSlidingPill.isInitialized) return
        val targetEntry = navTabUiList.firstOrNull { it.index == selectedTabIndex } ?: return
        val targetView = targetEntry.tab
        if (!flNavTabsWrapper.isLaidOut || targetView.height <= 0 || targetView.width <= 0) {
            if (isPortrait) {
                syncPortraitNavTabColorsImmediate(selectedTabIndex)
            }
            flNavTabsWrapper.post {
                if (!isFinishing && !isDestroyed && currentTab == selectedTabIndex) {
                    val portraitNow = !MobileScreenHelper.isTelevisionDevice(this) &&
                        MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
                    updateSlidingPill(selectedTabIndex, animate = false, isPortrait = portraitNow)
                }
            }
            return
        }

        vNavSlidingPill.visibility = View.VISIBLE
        vNavSlidingPill.alpha = 1f
        vNavSlidingPill.scaleX = 1f
        vNavSlidingPill.scaleY = 1f

        val targetX = llNavTabsContainer.x + targetView.left
        val targetY = llNavTabsContainer.y + targetView.top
        val targetW = targetView.width
        val targetH = targetView.height

        val prevW = vNavSlidingPill.width
        val prevH = vNavSlidingPill.height

        val runningAnim = pillSpringAnimator
        val runningZeroScale = pillZeroScaleAnim
        val curX = vNavSlidingPill.translationX
        val curY = vNavSlidingPill.translationY

        val distPx = kotlin.math.hypot(targetX - curX, targetY - curY)
        val shouldAnimate = animate &&
            !isRestoringUi &&
            prevW > 0 &&
            prevH > 0 &&
            distPx > 0.5f

        val minorSizeDiffOnly = shouldAnimate &&
            kotlin.math.abs(prevW - targetW) <= 2 &&
            kotlin.math.abs(prevH - targetH) <= 2

        pillPendingTargetW = targetW
        pillPendingTargetH = targetH
        if (!minorSizeDiffOnly) {
            val lp = vNavSlidingPill.layoutParams
            if (lp.width != targetW || lp.height != targetH) {
                lp.width = targetW
                lp.height = targetH
                vNavSlidingPill.layoutParams = lp
            }
        }

        if (!shouldAnimate) {
            cancelPillSpring()
            pillSpringTargetX = targetX
            pillSpringTargetY = targetY
            vNavSlidingPill.translationX = targetX
            vNavSlidingPill.translationY = targetY
            if (isPortrait) {
                syncPortraitNavTabColorsImmediate(selectedTabIndex)
            }
            return
        }

        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val tabPitch = if (isPortrait) targetW.toFloat().coerceAtLeast(1f) else targetH.toFloat().coerceAtLeast(1f)
        val tabsCrossed = (distPx / tabPitch).coerceIn(0.4f, 3.2f)
        val jumpFactor = (tabsCrossed - 1f).coerceIn(0f, 2f)
        val baseDurMs = when {
            isPortrait -> (305f + jumpFactor * 52f).toLong().coerceIn(290L, 415L)
            isTv -> (245f + jumpFactor * 38f).toLong().coerceIn(235L, 325L)
            else -> (285f + jumpFactor * 46f).toLong().coerceIn(270L, 385L)
        }
        val durMs = ZenMotion.effectiveDurationMs(this, baseDurMs, isTv)

        pillSpringTargetX = targetX
        pillSpringTargetY = targetY
        pillStartX = curX
        pillStartY = curY
        pillSpringDurationMs = baseDurMs
        isNavPillAnimating = true

        if (runningZeroScale != null) {
            pillZeroScaleAnim = null
            runningZeroScale.cancel()
        }
        if (runningAnim != null) {
            pillSpringAnimator = null
            runningAnim.cancel()
        }
        isNavPillAnimating = true

        // Promote pill drawable to GPU hardware texture ONLY for portrait mobile (avoid Mali-450 FBO stalls on TV/landscape)
        if (isPortrait) {
            if (vNavSlidingPill.layerType != View.LAYER_TYPE_HARDWARE) {
                vNavSlidingPill.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            }
        } else if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
            vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
        }

        val deltaX = targetX - curX
        val deltaY = targetY - curY
        val targetCenterX = targetX + targetW * 0.5f
        val arrivalZonePx = (targetW * 0.62f).coerceAtLeast(1f)
        val halfPillW = targetW * 0.5f
        val goldColor = if (isPortrait) ContextCompat.getColor(this, R.color.zen_gold) else 0
        val primaryColor = if (isPortrait) ContextCompat.getColor(this, R.color.zen_text_primary) else 0
        val mutedColor = if (isPortrait) ContextCompat.getColor(this, R.color.zen_text_secondary) else 0
        if (isPortrait) {
            for (i in navTabLitWeights.indices) {
                navTabStartLits[i] = navTabLitWeights[i]
            }
        } else {
            ZenMotion.animateNavIconNudge(targetEntry.icon)
        }
        val interp = if (isPortrait) {
            ZenMotion.MOBILE_NAV_GLIDE_INTERPOLATOR
        } else {
            ZenMotion.SPRING_APPLE_PILL_INTERPOLATOR
        }

        val travelDir = if (isPortrait) {
            if (deltaX >= 0f) 1f else -1f
        } else {
            if (deltaY >= 0f) 1f else -1f
        }
        val pillStretchAmt = when {
            isPortrait -> (0.22f + 0.042f * jumpFactor).coerceAtMost(0.30f)
            isTv -> (0.10f + 0.022f * jumpFactor).coerceAtMost(0.15f)
            else -> (0.15f + 0.032f * jumpFactor).coerceAtMost(0.22f)
        }
        val pillCompressAmt = when {
            isPortrait -> (0.095f + 0.012f * jumpFactor).coerceAtMost(0.12f)
            isTv -> 0.046f
            else -> 0.068f
        }
        val pillReboundAmt = when {
            isPortrait -> (0.038f + 0.006f * jumpFactor).coerceAtMost(0.05f)
            isTv -> 0.019f
            else -> 0.028f
        }
        val lagScalePx = pillStretchAmt * tabPitch * 0.16f
        vNavSlidingPill.pivotX = targetW * 0.5f
        vNavSlidingPill.pivotY = targetH * 0.5f

        val applyStep: (Float, Float) -> Unit = { rawT, p ->
            ZenMotion.evaluateLiquidPillScale(
                timeFraction = rawT,
                stretchAmt = pillStretchAmt,
                compressAmt = pillCompressAmt,
                out = pillScaleScratch,
                reboundAmt = pillReboundAmt
            )
            val lagOffset = pillScaleScratch[2] * travelDir * lagScalePx

            if (isPortrait) {
                val curPillX = pillStartX + deltaX * p + lagOffset
                vNavSlidingPill.translationX = curPillX
                vNavSlidingPill.translationY = pillStartY + deltaY * p
                vNavSlidingPill.scaleX = pillScaleScratch[0]
                vNavSlidingPill.scaleY = pillScaleScratch[1]

                val pillCenterX = curPillX + halfPillW
                val distToTarget = kotlin.math.abs(pillCenterX - targetCenterX)
                val rawArrive = (1f - distToTarget / arrivalZonePx).coerceIn(0f, 1f)
                val smoothArrive = rawArrive * rawArrive * (3f - 2f * rawArrive)
                val rawDepart = (rawT / 0.45f).coerceIn(0f, 1f)
                val departDecay = 1f - rawDepart * rawDepart * (3f - 2f * rawDepart)

                for (entry in navTabUiList) {
                    val idx = entry.index
                    if (idx !in navTabLitWeights.indices) continue
                    val targetLit = if (idx == selectedTabIndex) {
                        maxOf(navTabStartLits[idx] * (1f - rawT), smoothArrive)
                    } else {
                        navTabStartLits[idx] * departDecay
                    }
                    if (kotlin.math.abs(targetLit - navTabLitWeights[idx]) > 0.004f) {
                        navTabLitWeights[idx] = targetLit
                        entry.icon.setColorFilter(ZenMotion.lerpArgb(mutedColor, goldColor, targetLit))
                        entry.label.setTextColor(ZenMotion.lerpArgb(mutedColor, primaryColor, targetLit))
                    }
                }
            } else if (isTv) {
                // Ultra-lightweight pure GPU RenderNode translation on TV (no full-wrapper invalidation)
                vNavSlidingPill.translationX = pillStartX + deltaX * p
                vNavSlidingPill.translationY = pillStartY + deltaY * p
            } else {
                vNavSlidingPill.translationX = pillStartX + deltaX * p
                vNavSlidingPill.translationY = pillStartY + deltaY * p + lagOffset
                val availPadPerSide = (navRail.paddingLeft - dpToPx(2f)).coerceAtLeast(0)
                val maxPillScaleX = if (targetW > 0) 1f + (availPadPerSide * 2f) / targetW.toFloat() else 1f
                vNavSlidingPill.scaleY = pillScaleScratch[0]
                vNavSlidingPill.scaleX = pillScaleScratch[1].coerceAtMost(maxPillScaleX)
            }
        }

        val snapToFinalTarget: () -> Unit = {
            val liveTarget = navTabUiList.firstOrNull { it.index == currentTab }?.tab
            val endX = if (liveTarget != null && liveTarget.width > 0) {
                llNavTabsContainer.x + liveTarget.left
            } else {
                pillSpringTargetX
            }
            val endY = if (liveTarget != null && liveTarget.height > 0) {
                llNavTabsContainer.y + liveTarget.top
            } else {
                pillSpringTargetY
            }
            val endW = liveTarget?.width?.takeIf { it > 0 } ?: pillPendingTargetW
            val endH = liveTarget?.height?.takeIf { it > 0 } ?: pillPendingTargetH
            vNavSlidingPill.translationX = endX
            vNavSlidingPill.translationY = endY
            vNavSlidingPill.scaleX = 1f
            vNavSlidingPill.scaleY = 1f
            val endLp = vNavSlidingPill.layoutParams
            if (endW > 0 && endH > 0 && (endLp.width != endW || endLp.height != endH)) {
                endLp.width = endW
                endLp.height = endH
                vNavSlidingPill.layoutParams = endLp
            }
            if (isPortrait) {
                syncPortraitNavTabColorsImmediate(currentTab)
            }
        }

        if (ValueAnimator.areAnimatorsEnabled()) {
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durMs
                interpolator = interp
                addUpdateListener { va ->
                    if (!isNavPillAnimating) return@addUpdateListener
                    applyStep(va.animatedFraction, va.animatedValue as Float)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
                            vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
                        }
                        if (pillSpringAnimator === animation && isNavPillAnimating) {
                            isNavPillAnimating = false
                            pillSpringAnimator = null
                            snapToFinalTarget()
                        }
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
                            vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
                        }
                        vNavSlidingPill.scaleX = 1f
                        vNavSlidingPill.scaleY = 1f
                        if (pillSpringAnimator === animation) {
                            pillSpringAnimator = null
                            isNavPillAnimating = false
                        }
                    }
                })
            }
            pillSpringAnimator = anim
            anim.start()
        } else {
            pillZeroScaleAnim = ZenMotion.animateZeroScale(
                durationMs = baseDurMs,
                interpolator = interp,
                onUpdate = { rawT, p ->
                    if (isNavPillAnimating) applyStep(rawT, p)
                },
                onEnd = {
                    if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
                        vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                    pillZeroScaleAnim = null
                    if (isNavPillAnimating) {
                        isNavPillAnimating = false
                        snapToFinalTarget()
                    }
                },
                onCancel = {
                    if (vNavSlidingPill.layerType != View.LAYER_TYPE_NONE) {
                        vNavSlidingPill.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                    vNavSlidingPill.scaleX = 1f
                    vNavSlidingPill.scaleY = 1f
                    pillZeroScaleAnim = null
                    isNavPillAnimating = false
                }
            )
        }
    }

    private fun updateMobileTabVisuals(selectedTabIndex: Int, animateSelection: Boolean = false) {
        val prevVisualTab = lastVisualTabIndex
        val changed = prevVisualTab != selectedTabIndex
        lastVisualTabIndex = selectedTabIndex
        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val isPortrait = !isTv && MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)

        if (isTv) {
            updateSlidingPill(selectedTabIndex, animate = animateSelection && changed, isPortrait = false)
            return
        }

        val goldColor = ContextCompat.getColor(this, R.color.zen_gold)
        val primaryColor = ContextCompat.getColor(this, R.color.zen_text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.zen_text_secondary)

        if (isPortrait) {
            updateSlidingPill(selectedTabIndex, animate = animateSelection && changed, isPortrait = true)
            for (entry in navTabUiList) {
                entry.icon.animate().cancel()
                entry.icon.scaleX = 1f
                entry.icon.scaleY = 1f
                if (!isNavPillAnimating) {
                    val active = entry.index == selectedTabIndex
                    if (entry.index in navTabLitWeights.indices) {
                        navTabLitWeights[entry.index] = if (active) 1f else 0f
                    }
                    entry.label.setTextColor(if (active) primaryColor else mutedColor)
                    entry.icon.setColorFilter(if (active) goldColor else mutedColor)
                }
            }
            return
        }

        // Mobile Landscape
        for (entry in navTabUiList) {
            val active = entry.index == selectedTabIndex
            val iconColor = if (active) goldColor else mutedColor
            val labelColor = if (active) goldColor else mutedColor
            entry.label.setTextColor(labelColor)
            entry.icon.setColorFilter(iconColor)
            if (changed) {
                entry.icon.animate().cancel()
                entry.icon.scaleX = 1.0f
                entry.icon.scaleY = 1.0f
            }
        }
        updateSlidingPill(selectedTabIndex, animate = animateSelection && changed, isPortrait = false)
    }

    private fun updateAdaptiveGridSpans(config: Configuration = resources.configuration) {
        if (MobileScreenHelper.isTelevisionDevice(this)) return

        val playlistSpan = getPlaylistAndCategorySpanCount(config)
        val channelSpan = getChannelSpanCount(config)
        val favSpan = getFavoritesSpanCount(config)

        (rvPlaylists.layoutManager as? GridLayoutManager)?.let { lm ->
            if (lm.spanCount != playlistSpan) {
                lm.spanCount = playlistSpan
                lm.requestLayout()
            }
        }
        (rvCategories.layoutManager as? GridLayoutManager)?.let { lm ->
            if (lm.spanCount != playlistSpan) {
                lm.spanCount = playlistSpan
                lm.requestLayout()
            }
        }
        (rvChannels.layoutManager as? GridLayoutManager)?.let { lm ->
            if (lm.spanCount != channelSpan) {
                lm.spanCount = channelSpan
                lm.requestLayout()
            }
        }
        (rvFavorites.layoutManager as? GridLayoutManager)?.let { lm ->
            if (lm.spanCount != favSpan) {
                lm.spanCount = favSpan
                lm.spanSizeLookup?.invalidateSpanIndexCache()
                lm.spanSizeLookup?.invalidateSpanGroupIndexCache()
                lm.requestLayout()
            }
        }
    }

    private fun initViews() {
        rootMainContainer = findViewById(R.id.root_main_container)
        flPortraitOverlay = findViewById(R.id.fl_portrait_overlay)
        mobileTopChrome = findViewById(R.id.mobile_top_chrome)
        navRail = findViewById(R.id.nav_rail)
        llNavTopRow = findViewById(R.id.ll_nav_top_row)
        llNavHeader = findViewById(R.id.ll_nav_header)
        flLogoGlowHost = findViewById(R.id.fl_logo_glow_host)
        vLogoDarkGlow = findViewById(R.id.v_logo_dark_glow)
        ivBrandLogo = findViewById(R.id.iv_brand_logo)
        vNavBrandTopSpacer = findViewById(R.id.v_nav_brand_top_spacer)
        vNavTopSpacer = findViewById(R.id.v_nav_top_spacer)
        flMobileSearchSlot = findViewById(R.id.fl_mobile_search_slot)
        btnMobileSearchToggle = findViewById(R.id.btn_mobile_search_toggle)
        llNavTabsContainer = findViewById(R.id.ll_nav_tabs_container)
        vNavSpacer = findViewById(R.id.v_nav_spacer)
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            val tvLogoW = dpToPx(160f)
            val tvLogoH = dpToPx(90f)
            flLogoGlowHost.layoutParams = LinearLayout.LayoutParams(tvLogoW, tvLogoH).apply {
                gravity = Gravity.CENTER
            }
            vLogoDarkGlow.visibility = View.GONE
            ivBrandLogo.layoutParams = FrameLayout.LayoutParams(tvLogoW, tvLogoH, Gravity.CENTER)
            ivBrandLogo.setPadding(0, 0, 0, 0)
            ivBrandLogo.scaleType = ImageView.ScaleType.FIT_CENTER
            ivBrandLogo.adjustViewBounds = true
        }
        mainContentContainer = findViewById(R.id.main_content_container)
        llRailSearch = findViewById(R.id.ll_rail_search)
        flNavTabsWrapper = findViewById(R.id.fl_nav_tabs_wrapper)
        vNavFocusPill = findViewById(R.id.v_nav_focus_pill)
        vNavSlidingPill = findViewById(R.id.v_nav_sliding_pill)
        navTabHome = findViewById(R.id.nav_tab_home)
        navTabFavorites = findViewById(R.id.nav_tab_favorites)
        navTabMatches = findViewById(R.id.nav_tab_matches)
        navTabSettings = findViewById(R.id.nav_tab_settings)
        flNavIconHome = findViewById(R.id.fl_nav_icon_home)
        flNavIconFavorites = findViewById(R.id.fl_nav_icon_favorites)
        flNavIconMatches = findViewById(R.id.fl_nav_icon_matches)
        flNavIconSettings = findViewById(R.id.fl_nav_icon_settings)
        vNavIconPillHome = findViewById(R.id.v_nav_icon_pill_home)
        vNavIconPillFavorites = findViewById(R.id.v_nav_icon_pill_favorites)
        vNavIconPillMatches = findViewById(R.id.v_nav_icon_pill_matches)
        vNavIconPillSettings = findViewById(R.id.v_nav_icon_pill_settings)
        ivNavHome = findViewById(R.id.iv_nav_home)
        ivNavFavorites = findViewById(R.id.iv_nav_favorites)
        ivNavMatches = findViewById(R.id.iv_nav_matches)
        ivNavSettings = findViewById(R.id.iv_nav_settings)
        tvNavHome = findViewById(R.id.tv_nav_home)
        tvNavFavorites = findViewById(R.id.tv_nav_favorites)
        tvNavMatches = findViewById(R.id.tv_nav_matches)
        tvNavSettings = findViewById(R.id.tv_nav_settings)
        navTabUiList = listOf(
            NavTabUi(TAB_HOME, navTabHome, flNavIconHome, vNavIconPillHome, ivNavHome, tvNavHome),
            NavTabUi(TAB_FAVORITES, navTabFavorites, flNavIconFavorites, vNavIconPillFavorites, ivNavFavorites, tvNavFavorites),
            NavTabUi(TAB_MATCHES, navTabMatches, flNavIconMatches, vNavIconPillMatches, ivNavMatches, tvNavMatches),
            NavTabUi(TAB_SETTINGS, navTabSettings, flNavIconSettings, vNavIconPillSettings, ivNavSettings, tvNavSettings)
        )
        llNavTabsContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (currentTab < 0 || isNavPillAnimating) return@addOnLayoutChangeListener
            val sizeChanged = (right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
            val targetView = navTabUiList.firstOrNull { it.index == currentTab }?.tab ?: return@addOnLayoutChangeListener
            val expectedX = llNavTabsContainer.x + targetView.left
            val expectedY = llNavTabsContainer.y + targetView.top
            val mismatch = sizeChanged ||
                vNavSlidingPill.width != targetView.width ||
                vNavSlidingPill.height != targetView.height ||
                kotlin.math.abs(vNavSlidingPill.translationX - expectedX) > 1f ||
                kotlin.math.abs(vNavSlidingPill.translationY - expectedY) > 1f
            if (mismatch && targetView.width > 0 && targetView.height > 0) {
                flNavTabsWrapper.post {
                    if (!isFinishing && !isDestroyed && currentTab >= 0 && !isNavPillAnimating) {
                        val portraitNow = !MobileScreenHelper.isTelevisionDevice(this) &&
                            MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
                        updateSlidingPill(currentTab, animate = false, isPortrait = portraitNow)
                        if (!portraitNow) {
                            val focusedTab = navTabUiList.firstOrNull { it.tab.hasFocus() }?.tab
                            if (focusedTab != null) {
                                updateNavFocusPill(focusedTab, animate = false)
                            }
                        }
                    }
                }
            }
        }
        btnAddPlaylist = findViewById(R.id.btn_add_playlist)

        etSearchQuery = findViewById(R.id.et_search_query)
        btnClearSearch = findViewById(R.id.btn_clear_search)

        contentFlipper = findViewById(R.id.content_flipper)
        contentFlipper.inAnimation = null
        contentFlipper.outAnimation = null
        contentFlipper.isFocusable = true
        contentFlipper.isFocusableInTouchMode = false
        contentFlipper.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            contentFlipper.defaultFocusHighlightEnabled = false
        }

        contentTopBar = findViewById(R.id.content_top_bar)
        btnPlaylistBack = findViewById(R.id.btn_playlist_back)
        tvBreadcrumb = findViewById(R.id.tv_breadcrumb)
        llMainTitleGroup = findViewById(R.id.ll_main_title_group)
        tvMainTitle = findViewById(R.id.tv_main_title)
        tvBreadcrumbBadge = findViewById(R.id.tv_breadcrumb_badge)
        btnRefreshMatches = findViewById(R.id.btn_refresh_matches)
        ivRefreshMatchesIcon = findViewById(R.id.iv_refresh_matches_icon)
        progressLoading = findViewById(R.id.progress_loading)

        flHomeContainer = findViewById(R.id.fl_home_container)
        layoutPlaylistEmpty = findViewById(R.id.layout_playlist_empty)
        tvPlaylistEmpty = findViewById(R.id.tv_playlist_empty)
        tvPlaylistEmptySub = findViewById(R.id.tv_playlist_empty_sub)

        rvPlaylists = findViewById(R.id.rv_playlists)
        rvCategories = findViewById(R.id.rv_categories)
        rvChannels = findViewById(R.id.rv_channels)
        rvStalker = findViewById(R.id.rv_stalker)
        layoutHomeSkeleton = findViewById(R.id.layout_home_skeleton)

        layoutFavoritesEmpty = findViewById(R.id.layout_favorites_empty)
        tvFavoritesEmpty = findViewById(R.id.tv_favorites_empty)
        rvFavorites = findViewById(R.id.rv_favorites)
        layoutFavoritesSkeleton = findViewById(R.id.layout_favorites_skeleton)

        layoutMatchesEmpty = findViewById(R.id.layout_matches_empty)
        tvMatchesEmpty = findViewById(R.id.tv_matches_empty)
        rvMatches = findViewById(R.id.rv_matches)
        layoutMatchesSkeleton = findViewById(R.id.layout_matches_skeleton)
        ivMatchesLoadingBall = findViewById(R.id.iv_matches_loading_ball)

        val squircleFill = 0xFF2B261D.toInt()
        val squircleStroke = 0x4AD4AF37.toInt()
        val squircleStrokePx = resources.displayMetrics.density * 1f
        listOf(
            R.id.fl_playlist_empty_icon_box,
            R.id.fl_favorites_empty_icon_box,
            R.id.fl_matches_empty_icon_box,
            R.id.fl_matches_loading_icon_box
        ).forEach { id ->
            findViewById<View>(id)?.background = SquircleDrawable(
                fillColor = squircleFill,
                strokeColor = squircleStroke,
                strokeWidthPx = squircleStrokePx,
                exponent = 4.4f
            )
        }
        contentTopBar.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                v.removeCallbacks(updateViewportInsetsRunnable)
                v.post(updateViewportInsetsRunnable)
            }
        }

        rvPlayers = findViewById(R.id.rv_players)

        // Apply mobile-only cutout/IME insets and adaptive portrait/landscape chrome before grid spans
        MobileScreenHelper.installCutoutAndImeInsets(this, rootMainContainer)
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            applyNavigationPillMode(
                isPortrait = false,
                selectedTabIndex = if (currentTab >= 0) currentTab else settingsManager.getStarterTab().tabIndex
            )
            updateContentViewportInsets()
        } else {
            applyMobileAdaptiveLayout(resources.configuration)
        }

        // Weighted smooth deceleration fling + lightweight rubber-band edge pull on mobile only
        if (!MobileScreenHelper.isTelevisionDevice(this)) {
            ZenMotion.attachSmoothScrollPhysics(rvPlaylists)
            ZenMotion.attachSmoothScrollPhysics(rvCategories)
            ZenMotion.attachSmoothScrollPhysics(rvChannels)
            ZenMotion.attachSmoothScrollPhysics(rvStalker)
            ZenMotion.attachSmoothScrollPhysics(rvFavorites)
            ZenMotion.attachSmoothScrollPhysics(rvMatches)
            ZenMotion.attachSmoothScrollPhysics(rvPlayers)

            ZenMotion.attachViewElasticBounce(layoutPlaylistEmpty)
            ZenMotion.attachViewElasticBounce(layoutFavoritesEmpty)
            ZenMotion.attachViewElasticBounce(layoutMatchesEmpty)
        }

        val playlistSpan = getPlaylistAndCategorySpanCount()
        val channelSpan = getChannelSpanCount()
        val sidebarProvider = { activeSidebarTabView() }
        val homeAddTopTarget = { if (btnAddPlaylist.visibility == View.VISIBLE) btnAddPlaylist else null }
        val homeBackTopTarget = { if (btnPlaylistBack.visibility == View.VISIBLE) btnPlaylistBack else null }
        val matchesRefreshTopTarget = { if (btnRefreshMatches.visibility == View.VISIBLE) btnRefreshMatches else null }

        rvPlaylists.layoutManager = TvGridLayoutManager(this, playlistSpan, sidebarProvider, homeAddTopTarget)
        rvPlaylists.setHasFixedSize(true)
        rvPlaylists.setItemViewCacheSize(if (isLowRamDevice) 2 else 6)
        rvPlaylists.itemAnimator = com.example.ui.util.ZenLightweightMoveItemAnimator()

        val catLm = TvGridLayoutManager(this, playlistSpan, sidebarProvider, homeBackTopTarget).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    // "All Channels" crowns top across full width when present
                    val span = getPlaylistAndCategorySpanCount()
                    val allLabel = getString(R.string.category_all)
                    val item = categoryAdapter.currentList.getOrNull(position)
                    return if (item?.name == allLabel) span else 1
                }
            }.apply {
                isSpanIndexCacheEnabled = true
                isSpanGroupIndexCacheEnabled = true
            }
        }
        rvCategories.layoutManager = catLm
        rvCategories.setHasFixedSize(true)
        rvCategories.setItemViewCacheSize(if (isLowRamDevice) 2 else 6)
        rvCategories.recycledViewPool.setMaxRecycledViews(0, if (isLowRamDevice) 8 else 14)
        rvCategories.itemAnimator = null

        // Tight pools & zero-animator rendering tuned for up to 1,000,000 channels with 60fps scrolling
        rvChannels.layoutManager = TvGridLayoutManager(this, channelSpan, sidebarProvider, homeBackTopTarget)
        rvChannels.setHasFixedSize(true)
        rvChannels.setItemViewCacheSize(if (isLowRamDevice) 3 else 8)
        pagedChannelsPool.setMaxRecycledViews(
            PagedChannelAdapter.VIEW_TYPE_PAGED_CHANNEL,
            if (isLowRamDevice) 10 else 16
        )
        cachedFavChannelsPool.setMaxRecycledViews(
            ChannelAdapter.VIEW_TYPE_FAV_CHANNEL_CARD,
            if (isLowRamDevice) 10 else 16
        )
        rvChannels.setRecycledViewPool(pagedChannelsPool)
        rvChannels.itemAnimator = null
        rvChannels.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                TvImageLoader.get(this@MainActivity)
                    .setPreloadsPaused(newState == RecyclerView.SCROLL_STATE_SETTLING)
            }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            rvPlaylists.defaultFocusHighlightEnabled = false
            rvCategories.defaultFocusHighlightEnabled = false
            rvChannels.defaultFocusHighlightEnabled = false
            rvStalker.defaultFocusHighlightEnabled = false
            rvFavorites.defaultFocusHighlightEnabled = false
        }

        val favSpanCount = getFavoritesSpanCount()
        val favLm = TvGridLayoutManager(
            context = this,
            spanCount = favSpanCount,
            sidebarTargetProvider = sidebarProvider,
            isPositionFocusable = { pos ->
                val type = favoritesAdapter.getItemViewType(pos)
                type != FavoritesAdapter.VIEW_TYPE_HEADER &&
                    type != FavoritesAdapter.VIEW_TYPE_SECTION_GAP
            },
            edgePaddingDp = if (MobileScreenHelper.isTelevisionDevice(this)) 24 else 14
        ).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val activeSpan = getFavoritesSpanCount()
                    if (position !in 0 until favoritesAdapter.itemCount) return activeSpan
                    return when (favoritesAdapter.getItemViewType(position)) {
                        FavoritesAdapter.VIEW_TYPE_HEADER,
                        FavoritesAdapter.VIEW_TYPE_SECTION_GAP -> activeSpan
                        FavoritesAdapter.VIEW_TYPE_CATEGORY -> when (activeSpan) {
                            6 -> 3
                            2 -> if (!MobileScreenHelper.isTelevisionDevice(this@MainActivity) &&
                                MobileScreenHelper.isPortrait(this@MainActivity)
                            ) 2 else 1
                            else -> 1
                        }
                        else -> if (activeSpan == 6) 2 else 1
                    }
                }
            }.apply {
                isSpanIndexCacheEnabled = true
                isSpanGroupIndexCacheEnabled = true
            }
        }
        rvFavorites.layoutManager = favLm
        rvFavorites.setHasFixedSize(false)
        rvFavorites.setItemViewCacheSize(if (isLowRamDevice) 3 else 8)
        rvFavorites.recycledViewPool.setMaxRecycledViews(FavoritesAdapter.VIEW_TYPE_HEADER, if (isLowRamDevice) 2 else 4)
        rvFavorites.recycledViewPool.setMaxRecycledViews(FavoritesAdapter.VIEW_TYPE_CATEGORY, if (isLowRamDevice) 6 else 10)
        rvFavorites.recycledViewPool.setMaxRecycledViews(FavoritesAdapter.VIEW_TYPE_CHANNEL, if (isLowRamDevice) 8 else 14)
        rvFavorites.recycledViewPool.setMaxRecycledViews(FavoritesAdapter.VIEW_TYPE_STALKER_POSTER, if (isLowRamDevice) 8 else 14)
        rvFavorites.itemAnimator = null
        rvFavorites.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val fastFling = newState == RecyclerView.SCROLL_STATE_SETTLING
                favoritesAdapter.setScrolling(fastFling)
                TvImageLoader.get(this@MainActivity).setPreloadsPaused(fastFling)
            }
        })

        rvPlayers.layoutManager = TvLinearLayoutManager(
            context = this,
            sidebarTargetProvider = sidebarProvider,
            isPositionFocusable = { pos -> playerAdapter.isRowFocusable(pos) }
        )
        rvPlayers.setHasFixedSize(false)
        rvPlayers.setItemViewCacheSize(if (isLowRamDevice) 4 else 10)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_PLAYER, if (isLowRamDevice) 5 else 8)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_HEADER, if (isLowRamDevice) 2 else 3)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_FOOTER, if (isLowRamDevice) 2 else 3)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_STARTER_TAB, if (isLowRamDevice) 1 else 2)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_MATCH_SOURCE, if (isLowRamDevice) 1 else 2)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_FULL_HLS, if (isLowRamDevice) 1 else 2)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_STALKERHEK, if (isLowRamDevice) 1 else 2)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_LOGGING, if (isLowRamDevice) 1 else 2)
        rvPlayers.recycledViewPool.setMaxRecycledViews(PlayerAdapter.VIEW_TYPE_SETTING_UPDATE, if (isLowRamDevice) 1 else 2)
        rvPlayers.preserveFocusAfterLayout = true
        rvPlayers.itemAnimator = null

        // Strict 2 matches per row grid tuned for zero-lag scrolling on low-RAM armv7a TVs & phones
        rvMatches.layoutManager = TvGridLayoutManager(this, 2, sidebarProvider, matchesRefreshTopTarget)
        rvMatches.setHasFixedSize(true)
        rvMatches.setItemViewCacheSize(if (isLowRamDevice) 3 else 8)
        rvMatches.recycledViewPool.setMaxRecycledViews(0, if (isLowRamDevice) 6 else 10)
        rvMatches.itemAnimator = null
        rvMatches.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val fastFling = newState == RecyclerView.SCROLL_STATE_SETTLING
                matchesAdapter.setScrolling(fastFling)
                TvImageLoader.get(this@MainActivity).setPreloadsPaused(fastFling)
            }
        })

        stalkerController = StalkerController(
            activity = this,
            db = db,
            stalkerClient = StalkerPortalClient(httpClient),
            rvStalker = rvStalker,
            layoutEmpty = layoutPlaylistEmpty,
            progressLoading = progressLoading,
            sidebarProvider = sidebarProvider,
            topBarTargetProvider = {
                if (btnPlaylistBack.visibility == View.VISIBLE) btnPlaylistBack
                else if (btnAddPlaylist.visibility == View.VISIBLE) btnAddPlaylist
                else null
            },
            onTopBarUpdate = { updateContentTopBar() },
            onBadgeUpdate = { _ ->
                if (tvBreadcrumbBadge.visibility != View.GONE) {
                    tvBreadcrumbBadge.visibility = View.GONE
                }
            },
            onOpenFromFavorites = {
                openCategoryJob?.cancel()
                openFavoriteJob?.cancel()
                displayCachedFavJob?.cancel()
                showingCachedFavoriteCategory = null
                sessionScope = SessionScope.FAVORITES
                returnToFavoritesOnBack = true
                homeMode = HomeMode.STALKER
                browseLevel = 0
                val prevTab = currentTab
                currentTab = TAB_HOME
                navTabHome.isSelected = false
                navTabFavorites.isSelected = true
                navTabMatches.isSelected = false
                navTabSettings.isSelected = false
                beginContentFocusLock(contentFlipper)
                rvPlaylists.visibility = View.GONE
                rvCategories.visibility = View.GONE
                rvChannels.visibility = View.GONE
                layoutPlaylistEmpty.visibility = View.GONE
                rvStalker.visibility = View.VISIBLE
                updateMobileChromeForTab(TAB_HOME)
                updateMobileTabVisuals(TAB_FAVORITES)
                updateContentTopBar()
                setFlipperChildSafely(TAB_HOME, prevChild = prevTab, animate = false)
                // Do NOT start drill open animation here before StalkerController commits items;
                // StalkerController triggers animateDrillWhenReady right when items are ready so
                // even the very first cold open animates smoothly at 60fps.
                rvStalker.alpha = 0f
            },
            onContentFocusLockStart = { beginContentFocusLock(contentFlipper) },
            onContentFocusReady = { endContentFocusLock() },
            onBeforeTargetFocusRequest = { prepareContentFlipperForTargetFocus() },
            onReturnToFavorites = {
                beginContentFocusLock(contentFlipper)
                clearHomeFavoriteSessionState()
                val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
                selectTab(
                    TAB_FAVORITES,
                    focusTarget = false,
                    animateTabSlide = false,
                    skipDispatchLoad = true
                )
                (rvFavorites.layoutManager as? GridLayoutManager)?.spanSizeLookup?.let {
                    it.invalidateSpanIndexCache()
                    it.invalidateSpanGroupIndexCache()
                }
                loadFavorites(
                    focusGrid = true,
                    restorePosition = lastSelectedFavPos,
                    restoreChannelId = lastSelectedFavId
                )
                ZenMotion.animateDrillWhenReady(rvFavorites, isTvNow, forward = false)
            },
            onFavoritesDirty = { invalidateFavoriteMemoryCaches() },
            onStateChanged = {
                persistNavigationState(awaitingPlayer = awaitingPlayerReturn)
                updateMobileChromeForTab(currentTab, animate = false)
            },
            unifiedHomeMode = true,
            onExitPortalToRoot = { exitPortalId ->
                resetSearchQuerySilently()
                clearHomeFavoriteSessionState()
                val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
                loadPlaylists(
                    focusGrid = true,
                    restorePlaylistId = exitPortalId ?: lastSelectedPlaylistId,
                    restorePosition = lastSelectedPlaylistPos
                )
                ZenMotion.animateDrillWhenReady(rvPlaylists, isTvNow, forward = false)
            },
            onPortalsChanged = { addedPortalId ->
                cachedPortals = null
                invalidateFavoriteMemoryCaches()
                if (currentTab != TAB_HOME) {
                    homeMode = HomeMode.ROOT
                    browseLevel = 0
                    stalkerController.resetToRoot()
                    selectTab(TAB_HOME, focusTarget = false)
                } else {
                    homeMode = HomeMode.ROOT
                    browseLevel = 0
                    stalkerController.resetToRoot()
                }
                loadPlaylists(focusGrid = true, restorePlaylistId = addedPortalId)
            },
            onClearSearchForNavigation = { resetSearchQuerySilently() },
            onLaunchPlayback = { streamUrl, headers, title, itemId, pos, fromFav, isVod, subtitleUrl, stalkerCtx, openDeadlineElapsedMs ->
                playStalkerStream(streamUrl, headers, title, itemId, pos, fromFav, isVod, subtitleUrl, stalkerCtx, openDeadlineElapsedMs)
            }
        )

        // Apply focus highlights with scale = 1.0f to guarantee zero overflow;
        // TV/Landscape sidebar focus glides vNavFocusPill smoothly on D-pad navigation.
        FocusUtils.applyFocusHighlight(navTabHome, scale = 1.0f)
        FocusUtils.applyFocusHighlight(navTabFavorites, scale = 1.0f)
        FocusUtils.applyFocusHighlight(navTabMatches, scale = 1.0f)
        FocusUtils.applyFocusHighlight(navTabSettings, scale = 1.0f)

        val onNavTabFocusChanged = View.OnFocusChangeListener { v, hasFocus ->
            if (!::flNavTabsWrapper.isInitialized || isFinishing || isDestroyed) return@OnFocusChangeListener
            navFocusPillPendingHideRunnable?.let { flNavTabsWrapper.removeCallbacks(it) }
            navFocusPillPendingHideRunnable = null
            val isPortraitNow = !MobileScreenHelper.isTelevisionDevice(this) &&
                MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
            if (isPortraitNow) {
                cancelNavFocusPill()
                if (::vNavFocusPill.isInitialized) vNavFocusPill.visibility = View.GONE
                return@OnFocusChangeListener
            }
            if (hasFocus) {
                updateNavFocusPill(v, animate = !isRestoringUi)
            } else {
                val hideRunnable = Runnable {
                    navFocusPillPendingHideRunnable = null
                    val stillOnNav = navTabHome.hasFocus() ||
                        navTabFavorites.hasFocus() ||
                        navTabMatches.hasFocus() ||
                        navTabSettings.hasFocus()
                    if (!stillOnNav) {
                        updateNavFocusPill(null, animate = true)
                    }
                }
                navFocusPillPendingHideRunnable = hideRunnable
                flNavTabsWrapper.post(hideRunnable)
            }
        }
        navTabHome.onFocusChangeListener = onNavTabFocusChanged
        navTabFavorites.onFocusChangeListener = onNavTabFocusChanged
        navTabMatches.onFocusChangeListener = onNavTabFocusChanged
        navTabSettings.onFocusChangeListener = onNavTabFocusChanged

        FocusUtils.applyFocusHighlight(btnAddPlaylist, scale = 1.0f)
        FocusUtils.applyPressFeedback(btnAddPlaylist, pressScale = 0.93f)
        FocusUtils.applyDpadPressFeedback(btnAddPlaylist, pressFactor = 0.93f)
        FocusUtils.applyFocusHighlight(btnMobileSearchToggle, scale = 1.0f)
        FocusUtils.applyPressFeedback(btnMobileSearchToggle, pressScale = 0.93f)
        FocusUtils.applyDpadPressFeedback(btnMobileSearchToggle, pressFactor = 0.93f)
        FocusUtils.applyFocusHighlight(btnPlaylistBack, scale = 1.0f)
        FocusUtils.applyPressFeedback(btnPlaylistBack, pressScale = 0.93f)
        FocusUtils.applyDpadPressFeedback(btnPlaylistBack, pressFactor = 0.93f)
        FocusUtils.applyFocusHighlight(btnRefreshMatches, scale = 1.0f)
        FocusUtils.applyPressFeedback(btnRefreshMatches, pressScale = 0.93f)
        FocusUtils.applyDpadPressFeedback(btnRefreshMatches, pressFactor = 0.93f)

        btnRefreshMatches.setOnClickListener {
            if (refreshSpinAnimator?.isRunning == true || refreshSpinZeroScaleAnim?.isRunning == true) {
                return@setOnClickListener
            }
            triggerMatchesRefreshSpin()
            lastMatchesFetchElapsedMs = 0L
            lastRenderedMatchesKey = null
            loadTodayMatches(focusGrid = false, forceUpdate = true)
        }
    }

    private fun triggerMatchesRefreshSpin() {
        refreshSpinZeroScaleAnim?.cancel()
        refreshSpinZeroScaleAnim = null
        refreshSpinAnimator?.cancel()
        refreshSpinAnimator = null
        ivRefreshMatchesIcon.rotation = 0f
        ivRefreshMatchesIcon.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val spinDur = ZenMotion.refreshSpinDurationMs()
        val spinInterp = ZenMotion.uiInterpolator(preferDecelerate = true)
        if (ValueAnimator.areAnimatorsEnabled()) {
            val spin = ObjectAnimator.ofFloat(ivRefreshMatchesIcon, View.ROTATION, 0f, 360f).apply {
                duration = spinDur
                interpolator = spinInterp
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        ivRefreshMatchesIcon.setLayerType(View.LAYER_TYPE_NONE, null)
                        ivRefreshMatchesIcon.rotation = 0f
                        if (refreshSpinAnimator === animation) {
                            refreshSpinAnimator = null
                        }
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        ivRefreshMatchesIcon.setLayerType(View.LAYER_TYPE_NONE, null)
                        ivRefreshMatchesIcon.rotation = 0f
                        if (refreshSpinAnimator === animation) {
                            refreshSpinAnimator = null
                        }
                    }
                })
            }
            refreshSpinAnimator = spin
            spin.start()
        } else {
            refreshSpinZeroScaleAnim = ZenMotion.animateZeroScale(
                durationMs = spinDur,
                interpolator = spinInterp,
                onUpdate = { _, p ->
                    ivRefreshMatchesIcon.rotation = 360f * p
                },
                onEnd = {
                    ivRefreshMatchesIcon.setLayerType(View.LAYER_TYPE_NONE, null)
                    ivRefreshMatchesIcon.rotation = 0f
                    refreshSpinZeroScaleAnim = null
                },
                onCancel = {
                    ivRefreshMatchesIcon.setLayerType(View.LAYER_TYPE_NONE, null)
                    ivRefreshMatchesIcon.rotation = 0f
                    refreshSpinZeroScaleAnim = null
                }
            )
        }
    }

    private fun setupAdapters() {
        homeSourceAdapter = HomeSourceAdapter(
            onM3uClick = { playlist -> openPlaylist(playlist) },
            onM3uLongClick = { playlist -> showM3uPlaylistOptionsMenu(playlist) },
            onStalkerClick = { portal -> openStalkerPortalFromHome(portal) },
            onStalkerLongClick = { portal -> showStalkerPortalOptionsMenu(portal) }
        )
        rvPlaylists.adapter = homeSourceAdapter

        categoryAdapter = CategoryAdapter(
            allChannelsLabel = getString(R.string.category_all),
            onCategoryClick = { category -> openCategory(category.name, category.count) },
            onCategoryLongClick = { category, pos -> toggleCategoryFavorite(category, pos) }
        )
        rvCategories.adapter = categoryAdapter

        channelAdapter = PagedChannelAdapter(
            onChannelClick = { channel, pos ->
                lastPlayedInFavorites = false
                lastPlayedChannelPos = pos
                lastPlayedChannelId = channel.id
                lastPlayedChannelOrder = channel.sortOrder
                playChannel(channel)
            },
            onChannelToggleFavorite = { channel, pos -> showChannelAddToFavoriteMenu(channel, pos) }
        )
        cachedCategoryAdapter = ChannelAdapter(
            persistLogosInStorage = true,
            hideFavoriteStars = true,
            onChannelClick = { channel ->
                if (channel.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
                    lifecycleScope.launch {
                        val resolved = withContext(Dispatchers.IO) {
                            db.getCachedFavoriteCategoryStalkerItemByRowId(channel.id)
                        }
                        if (resolved != null) {
                            val (portalId, stkItem) = resolved
                            stalkerController.playCachedRowFromExternal(
                                portalId = portalId,
                                item = stkItem,
                                fromFavorites = returnToFavoritesOnBack
                            )
                        }
                    }
                } else {
                    lastPlayedInFavorites = returnToFavoritesOnBack
                    lastPlayedChannelId = channel.id
                    lastPlayedChannelOrder = channel.sortOrder
                    playChannel(channel)
                }
            },
            onChannelToggleFavorite = { channel, pos ->
                val favCat = showingCachedFavoriteCategory
                if (favCat != null) {
                    showCachedFavoriteCategoryChannelOptionsMenu(favCat, channel, pos)
                } else {
                    showChannelAddToFavoriteMenu(channel, pos)
                }
            }
        )
        setChannelsAdapter(channelAdapter)

        channelAdapter.addLoadStateListener { loadStates ->
            if (browseLevel == 2 && currentTab == 0 && showingCachedFavoriteCategory == null) {
                when (val refresh = loadStates.refresh) {
                    is LoadState.NotLoading -> {
                        if (m3uChannelLoadPendingEmit) return@addLoadStateListener
                        val isEmpty = channelAdapter.itemCount == 0
                        if (isEmpty) {
                            layoutPlaylistEmpty.visibility = View.VISIBLE
                            if (currentSearchQuery.isNotEmpty()) {
                                tvPlaylistEmpty.text = getString(R.string.empty_search)
                                tvPlaylistEmptySub.visibility = View.VISIBLE
                                tvPlaylistEmptySub.text = getString(R.string.empty_search_sub)
                            } else {
                                tvPlaylistEmpty.text = getString(R.string.empty_channels)
                                tvPlaylistEmptySub.visibility = View.GONE
                            }
                            if (contentFocusLockActive) {
                                if (btnPlaylistBack.visibility == View.VISIBLE) {
                                    btnPlaylistBack.requestFocus()
                                } else {
                                    contentFlipper.requestFocus()
                                }
                                endContentFocusLock()
                            }
                        } else {
                            layoutPlaylistEmpty.visibility = View.GONE
                            val targetId = pendingChannelFocusId
                            val resolvedPos = when {
                                targetId != null -> {
                                    val byId = channelAdapter.findPositionByChannelId(targetId)
                                    if (byId != RecyclerView.NO_POSITION) byId else pendingChannelFocusPos
                                }
                                pendingChannelFocusPos >= 0 -> pendingChannelFocusPos
                                contentFocusLockActive -> 0
                                else -> RecyclerView.NO_POSITION
                            }
                            if (resolvedPos in 0 until channelAdapter.itemCount) {
                                pendingChannelFocusId = null
                                pendingChannelFocusPos = RecyclerView.NO_POSITION
                                scrollToPositionAndFocus(rvChannels, resolvedPos)
                            } else if (contentFocusLockActive && !(patientReturnFocusLockActive && pendingChannelFocusId != null)) {
                                endContentFocusLock()
                            }
                        }
                    }
                    is LoadState.Error -> {
                        m3uChannelLoadPendingEmit = false
                        Log.w("ZenTV", "Channel paging load error: ${refresh.error.message}")
                        layoutPlaylistEmpty.visibility = View.VISIBLE
                        tvPlaylistEmpty.text = getString(R.string.empty_channels)
                        tvPlaylistEmptySub.visibility = View.GONE
                        if (contentFocusLockActive) {
                            if (btnPlaylistBack.visibility == View.VISIBLE) {
                                btnPlaylistBack.requestFocus()
                            } else {
                                contentFlipper.requestFocus()
                            }
                            endContentFocusLock()
                        }
                    }
                    is LoadState.Loading -> Unit
                }
            }
        }

        favoritesAdapter = FavoritesAdapter(
            onCategoryClick = { favCat ->
                val openAction = {
                    val favPos = favoritesAdapter.findPositionByFavoriteCategoryId(favCat.id)
                    if (favPos >= 0) {
                        lastSelectedFavPos = favPos
                    }
                    lastSelectedFavId = favCat.id
                    openFavoriteCategory(favCat, fromFavoritesTab = true)
                }
                val lockKey = CategoryLockManager.m3uKey(favCat.id)
                if (categoryLockManager.isLocked(lockKey)) {
                    com.example.ui.dialog.CategoryPinDialog(
                        context = this@MainActivity,
                        mode = com.example.ui.dialog.CategoryPinDialog.Mode.VERIFY_OPEN,
                        categoryTitle = favCat.effectiveName(getString(R.string.category_all)),
                        verifyPin = { pin -> categoryLockManager.verifyPin(lockKey, pin) },
                        onSuccess = openAction
                    ).show()
                } else {
                    openAction()
                }
            },
            onCategoryLongClick = { favCat -> showFavoriteCategoryOptionsMenu(favCat) },
            onChannelClick = { channel, pos ->
                lastPlayedInFavorites = true
                lastPlayedInStalker = false
                lastPlayedChannelPos = pos
                lastPlayedChannelId = channel.id
                lastPlayedChannelOrder = channel.sortOrder
                lastSelectedFavPos = pos
                lastSelectedFavId = channel.id
                playChannel(channel)
            },
            onChannelToggleFavorite = { channel, pos -> toggleFavoriteInFavoritesTab(channel, pos) },
            onStalkerFavoriteClick = { fav, pos ->
                val openAction = {
                    lastPlayedInFavorites = true
                    lastPlayedInStalker = false
                    lastPlayedStalkerPos = pos
                    lastPlayedStalkerId = fav.id
                    lastSelectedFavPos = pos
                    lastSelectedFavId = fav.id
                    stalkerController.openFavorite(fav, pos)
                }
                val isCatOrFolder = fav.itemKind == StalkerItemKind.CATEGORY || fav.itemKind == StalkerItemKind.FOLDER
                val lockKey = CategoryLockManager.stalkerKey(fav.id)
                if (isCatOrFolder && categoryLockManager.isLocked(lockKey)) {
                    com.example.ui.dialog.CategoryPinDialog(
                        context = this@MainActivity,
                        mode = com.example.ui.dialog.CategoryPinDialog.Mode.VERIFY_OPEN,
                        categoryTitle = fav.name,
                        verifyPin = { pin -> categoryLockManager.verifyPin(lockKey, pin) },
                        onSuccess = openAction
                    ).show()
                } else {
                    openAction()
                }
            },
            onStalkerFavoriteRemove = { fav, _ -> removeStalkerFavoriteFromTab(fav) },
            onChannelLongClick = { channel, pos -> showFavoriteChannelOptionsMenu(channel, pos) },
            onStalkerFavoriteLongClick = { fav, pos -> showStalkerFavoriteOptionsMenu(fav, pos) }
        )
        rvFavorites.adapter = favoritesAdapter

        matchesAdapter = MatchesAdapter { match, position ->
            playMatch(match, position)
        }
        rvMatches.adapter = matchesAdapter

        playerAdapter = PlayerAdapter(
            onPlayerSelected = { selectedPlayer ->
                settingsManager.setPreferredPlayer(selectedPlayer)
                lastRenderedSettingsKey = buildCurrentSettingsKey()
            },
            onStarterTabClick = { showStarterTabPickerDialog() },
            onMatchSourceClick = { showMatchesSourcePickerDialog() },
            onFullHlsModeToggle = { enabled ->
                settingsManager.setFullHlsModeEnabled(enabled)
                lastRenderedSettingsKey = buildCurrentSettingsKey()
            },
            onStalkerhekToggle = { enabled ->
                settingsManager.setStalkerhekEnabled(enabled)
                lastRenderedSettingsKey = buildCurrentSettingsKey()
            },
            onLoggingClick = { toggleDiagnosticLogging() },
            onUpdateClick = { info -> showAppUpdateDialog(info) }
        )
        playerAdapter.onUpdateRowInserted = {
            lastRenderedSettingsKey = buildCurrentSettingsKey()
            revealUpdateBarAtTopIfAppropriate()
        }
        rvPlayers.adapter = playerAdapter
    }

    private fun scopeForTab(tabIndex: Int): SessionScope = when (tabIndex) {
        TAB_FAVORITES -> SessionScope.FAVORITES
        TAB_MATCHES -> SessionScope.MATCHES
        TAB_SETTINGS -> SessionScope.SETTINGS
        else -> SessionScope.HOME
    }

    private fun isViewingFavoriteSession(): Boolean =
        sessionScope == SessionScope.FAVORITES && currentTab == TAB_HOME

    private fun clearHomeFavoriteSessionState() {
        openCategoryJob?.cancel()
        openFavoriteJob?.cancel()
        displayCachedFavJob?.cancel()
        pagingJob?.cancel()
        countJob?.cancel()
        sessionScope = SessionScope.HOME
        returnToFavoritesOnBack = false
        showingCachedFavoriteCategory = null
        activePlaylist = null
        activeCategory = null
        homeMode = HomeMode.ROOT
        browseLevel = 0
        if (::stalkerController.isInitialized) {
            stalkerController.resetToRoot()
        }
        if (::rvChannels.isInitialized && ::channelAdapter.isInitialized) {
            setChannelsAdapter(channelAdapter)
        }
        if (::rvChannels.isInitialized) rvChannels.visibility = View.GONE
        if (::rvCategories.isInitialized) rvCategories.visibility = View.GONE
        if (::rvStalker.isInitialized) rvStalker.visibility = View.GONE
        if (::layoutPlaylistEmpty.isInitialized) layoutPlaylistEmpty.visibility = View.GONE
        lastRenderedHomeKey = null
    }

    private fun activateNavTab(targetTab: Int, sourceView: View) {
        startupFocusGuardPending = false
        val wasViewingFavoriteSession = currentTab == TAB_HOME && isViewingFavoriteSession()
        if (!sourceView.isInTouchMode && !sourceView.isFocused) {
            sourceView.requestFocus()
        }
        val isPortraitMobile = !MobileScreenHelper.isTelevisionDevice(this) &&
            MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)

        if (wasViewingFavoriteSession) {
            clearHomeFavoriteSessionState()
            if (targetTab == TAB_HOME) {
                exitToHomeRoot(focusGrid = false)
                return
            }
        }

        if (currentTab == targetTab) {
            if (targetTab == TAB_HOME && (homeMode != HomeMode.ROOT || browseLevel > 0 || stalkerController.level > 0)) {
                exitToHomeRoot(focusGrid = false)
            } else {
                ZenMotion.smoothScrollToTop(activeRecyclerViewForTab(targetTab))
            }
            return
        }

        if (isPortraitMobile) {
            ZenMotion.performLightTabHaptic(sourceView)
        }
        selectTab(targetTab, focusTarget = false)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupNavigation() {
        val navEntries = listOf(
            TAB_HOME to navTabHome,
            TAB_FAVORITES to navTabFavorites,
            TAB_MATCHES to navTabMatches,
            TAB_SETTINGS to navTabSettings
        )

        for ((tabIndex, tabView) in navEntries) {
            tabView.setOnTouchListener { v, event ->
                val isPortraitMobile = !MobileScreenHelper.isTelevisionDevice(this) &&
                    MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
                if (isPortraitMobile) {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        lastTouchDownMsByTab[tabIndex] = SystemClock.uptimeMillis()
                        activateNavTab(tabIndex, v)
                    } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        lastTouchDownMsByTab[tabIndex] = 0L
                    }
                    return@setOnTouchListener false
                }
                // Landscape/TV: crisp press feedback without interfering with click
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val interp = ZenMotion.uiInterpolator(preferDecelerate = true)
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(90L)
                                .setInterpolator(interp)
                                .start()
                        } else {
                            v.animate().cancel()
                            val sx = v.scaleX
                            val sy = v.scaleY
                            var hRef: ZenMotion.ZeroScaleAnimHandle? = null
                            val h = ZenMotion.animateZeroScale(
                                durationMs = 90L,
                                interpolator = interp,
                                onUpdate = { _, p ->
                                    v.scaleX = sx + (0.98f - sx) * p
                                    v.scaleY = sy + (0.98f - sy) * p
                                },
                                onEnd = {
                                    v.scaleX = 0.98f
                                    v.scaleY = 0.98f
                                    hRef?.let { ZenMotion.clearViewZeroScaleIfSame(v, it) }
                                }
                            )
                            hRef = h
                            ZenMotion.trackViewZeroScale(v, h)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val interp = ZenMotion.snappyInterpolator()
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(140L)
                                .setInterpolator(interp)
                                .start()
                        } else {
                            v.animate().cancel()
                            val sx = v.scaleX
                            val sy = v.scaleY
                            var hRef: ZenMotion.ZeroScaleAnimHandle? = null
                            val h = ZenMotion.animateZeroScale(
                                durationMs = 140L,
                                interpolator = interp,
                                onUpdate = { _, p ->
                                    v.scaleX = sx + (1.0f - sx) * p
                                    v.scaleY = sy + (1.0f - sy) * p
                                },
                                onEnd = {
                                    v.scaleX = 1.0f
                                    v.scaleY = 1.0f
                                    hRef?.let { ZenMotion.clearViewZeroScaleIfSame(v, it) }
                                }
                            )
                            hRef = h
                            ZenMotion.trackViewZeroScale(v, h)
                        }
                    }
                }
                false
            }

            tabView.setOnClickListener { v ->
                val isPortraitMobile = !MobileScreenHelper.isTelevisionDevice(this) &&
                    MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
                val downMs = lastTouchDownMsByTab[tabIndex]
                lastTouchDownMsByTab[tabIndex] = 0L
                if (isPortraitMobile &&
                    downMs > 0L &&
                    (SystemClock.uptimeMillis() - downMs) < 900L
                ) {
                    return@setOnClickListener
                }
                activateNavTab(tabIndex, v)
            }
        }

        // D-pad right from any navigation rail item jumps smoothly to active content;
        // D-pad center/enter gives crisp Apple press squish on TV sidebar items.
        val navKeyHandler = View.OnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                focusContentFromNav()
                true
            } else {
                FocusUtils.handleDpadPress(v, keyCode, event, pressFactor = 0.94f, restingScale = 1.0f)
                false
            }
        }
        navTabHome.setOnKeyListener(navKeyHandler)
        navTabFavorites.setOnKeyListener(navKeyHandler)
        navTabMatches.setOnKeyListener(navKeyHandler)
        navTabSettings.setOnKeyListener(navKeyHandler)

        btnAddPlaylist.setOnClickListener { showAddPlaylistDialog() }

        // Search Bar: cursor and IME strictly suppressed on TV until explicitly clicked / D-pad OK pressed
        etSearchQuery.isCursorVisible = false
        etSearchQuery.isFocusable = true
        etSearchQuery.isFocusableInTouchMode = false
        etSearchQuery.showSoftInputOnFocus = false

        val showSearchIme = { forceFallback: Boolean ->
            if (!isFinishing && !isDestroyed && etSearchQuery.isCursorVisible) {
                window.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                )
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                if (!etSearchQuery.hasFocus()) {
                    if (etSearchQuery.isInTouchMode) {
                        etSearchQuery.requestFocusFromTouch()
                    } else {
                        etSearchQuery.requestFocus()
                    }
                }
                val textLenNow = etSearchQuery.text?.length ?: 0
                if (etSearchQuery.selectionStart < 0 || etSearchQuery.selectionEnd < 0) {
                    etSearchQuery.setSelection(textLenNow)
                }
                imm?.restartInput(etSearchQuery)
                val shown = imm?.showSoftInput(etSearchQuery, 0) == true
                if (forceFallback && (!shown || imm?.isActive(etSearchQuery) != true)) {
                    @Suppress("DEPRECATION")
                    imm?.showSoftInput(etSearchQuery, InputMethodManager.SHOW_FORCED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowCompat.getInsetsController(window, etSearchQuery)
                        ?.show(WindowInsetsCompat.Type.ime())
                }
            }
        }

        val activateSearchInput = {
            startupFocusGuardPending = false
            endContentFocusLock()
            window.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
            etSearchQuery.isEnabled = true
            etSearchQuery.isFocusable = true
            etSearchQuery.showSoftInputOnFocus = true
            etSearchQuery.isFocusableInTouchMode = true
            etSearchQuery.isCursorVisible = true
            if (!etSearchQuery.hasFocus()) {
                if (etSearchQuery.isInTouchMode) {
                    etSearchQuery.requestFocusFromTouch()
                } else {
                    etSearchQuery.requestFocus()
                }
            }
            val textLen = etSearchQuery.text?.length ?: 0
            val curSelStart = etSearchQuery.selectionStart
            val curSelEnd = etSearchQuery.selectionEnd
            if (curSelStart < 0 || curSelEnd < 0) {
                etSearchQuery.setSelection(textLen)
            } else {
                etSearchQuery.setSelection(curSelStart, curSelEnd)
            }
            etSearchQuery.invalidate()
            showSearchIme(false)
            etSearchQuery.post {
                if (isFinishing || isDestroyed || !etSearchQuery.isCursorVisible) return@post
                endContentFocusLock()
                etSearchQuery.isEnabled = true
                etSearchQuery.isFocusable = true
                etSearchQuery.showSoftInputOnFocus = true
                etSearchQuery.isFocusableInTouchMode = true
                etSearchQuery.isCursorVisible = true
                showSearchIme(false)
            }
            etSearchQuery.postDelayed({
                if (isFinishing || isDestroyed || !etSearchQuery.isCursorVisible) return@postDelayed
                showSearchIme(true)
            }, 60L)
            etSearchQuery.postDelayed({
                if (isFinishing || isDestroyed || !etSearchQuery.isCursorVisible) return@postDelayed
                showSearchIme(true)
            }, 180L)
        }

        btnMobileSearchToggle.setOnClickListener {
            if (isInStalkerSectionsMenu()) return@setOnClickListener
            isMobileSearchExpanded = true
            updateMobileChromeForTab(
                tabIndex = if (currentTab >= 0) currentTab else TAB_FAVORITES,
                animate = true,
                onExpandComplete = { activateSearchInput() }
            )
        }

        llRailSearch.setOnClickListener { activateSearchInput() }
        etSearchQuery.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startupFocusGuardPending = false
                endContentFocusLock()
                etSearchQuery.isEnabled = true
                etSearchQuery.isFocusable = true
                etSearchQuery.showSoftInputOnFocus = true
                etSearchQuery.isFocusableInTouchMode = true
                etSearchQuery.isCursorVisible = true
            }
            false
        }
        etSearchQuery.setOnClickListener { activateSearchInput() }

        etSearchQuery.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_BUTTON_A -> {
                        if (event.repeatCount == 0) {
                            activateSearchInput()
                        }
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        focusContentFromNav()
                        return@setOnKeyListener true
                    }
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_BUTTON_A -> {
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }

        etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                deactivateSearchCursor()
                focusContentFromNav()
                true
            } else {
                false
            }
        }

        etSearchQuery.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                deactivateSearchCursor()
            }
        }

        etSearchQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim() ?: ""
                val isMobilePortraitExpanded = !MobileScreenHelper.isTelevisionDevice(this@MainActivity) &&
                    MobileScreenHelper.isPortrait(this@MainActivity, latestConfig ?: resources.configuration) &&
                    isMobileSearchExpanded
                btnClearSearch.visibility = if (query.isNotEmpty() || isMobilePortraitExpanded) View.VISIBLE else View.GONE
                if (isRestoringUi || query == currentSearchQuery) return

                searchJob?.cancel()
                val debounceMs = if (currentTab == TAB_HOME &&
                    homeMode == HomeMode.STALKER &&
                    stalkerController.level == 3
                ) {
                    60L
                } else {
                    150L
                }
                searchJob = lifecycleScope.launch {
                    delay(debounceMs)
                    currentSearchQuery = query
                    handleSearchQueryChanged()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearSearch.setOnClickListener {
            val hadQuery = !etSearchQuery.text.isNullOrEmpty() || currentSearchQuery.isNotEmpty()
            searchJob?.cancel()
            isRestoringUi = true
            etSearchQuery.setText("")
            isRestoringUi = false
            currentSearchQuery = ""
            deactivateSearchCursor()
            val isMobilePortrait = !MobileScreenHelper.isTelevisionDevice(this) &&
                MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
            if (isMobilePortrait) {
                isMobileSearchExpanded = false
                if (etSearchQuery.hasFocus()) {
                    etSearchQuery.clearFocus()
                }
                if (hadQuery) {
                    handleSearchQueryChanged()
                }
                updateMobileChromeForTab(if (currentTab >= 0) currentTab else TAB_FAVORITES, animate = true)
            } else {
                if (hadQuery) {
                    handleSearchQueryChanged()
                }
                btnClearSearch.visibility = View.GONE
            }
        }

        btnPlaylistBack.setOnClickListener {
            if (homeMode == HomeMode.STALKER && stalkerController.level > 0) {
                stalkerController.handleBack()
            } else {
                handleBackInsidePlaylists()
            }
        }
    }

    private fun activeSidebarTabView(): View {
        return when {
            currentTab == TAB_HOME && (returnToFavoritesOnBack || (homeMode == HomeMode.STALKER && stalkerController.returnToFavoritesOnBack)) -> navTabFavorites
            currentTab == TAB_HOME -> navTabHome
            currentTab == TAB_FAVORITES -> navTabFavorites
            currentTab == TAB_MATCHES -> navTabMatches
            else -> navTabSettings
        }
    }

    private fun prepareContentFlipperForTargetFocus() {
        if (::contentFlipper.isInitialized) {
            contentFlipper.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun beginContentFocusLock(
        anchorView: View? = null,
        patientReturn: Boolean = false
    ): Long {
        if (!::navRail.isInitialized || !::contentFlipper.isInitialized) return contentFocusLockGeneration
        rootMainContainer.removeCallbacks(releaseContentFocusLockRunnable)
        contentFocusLockActive = true
        val effectivePatientReturn = patientReturn || patientReturnFocusLockActive
        patientReturnFocusLockActive = effectivePatientReturn
        val token = ++contentFocusLockGeneration
        if (::etSearchQuery.isInitialized) {
            etSearchQuery.isFocusable = false
        }
        navRail.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (::contentTopBar.isInitialized) {
            (contentTopBar as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        if (effectivePatientReturn) {
            contentFlipper.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            if (currentFocus !== contentFlipper) {
                contentFlipper.requestFocus()
            }
        } else if (anchorView != null && anchorView.visibility == View.VISIBLE && anchorView.isFocusable) {
            anchorView.requestFocus()
        } else if (!mainContentContainer.hasFocus()) {
            contentFlipper.requestFocus()
        }
        val timeoutMs = when {
            effectivePatientReturn -> PATIENT_RETURN_LOCK_TIMEOUT_MS
            MobileScreenHelper.isTelevisionDevice(this) -> 2400L
            else -> 650L
        }
        rootMainContainer.postDelayed(releaseContentFocusLockRunnable, timeoutMs)
        return token
    }

    private fun endContentFocusLock(expectedToken: Long? = null) {
        if (expectedToken != null && expectedToken != contentFocusLockGeneration) return
        if (::rootMainContainer.isInitialized) {
            rootMainContainer.removeCallbacks(releaseContentFocusLockRunnable)
        }
        contentFocusLockActive = false
        patientReturnFocusLockActive = false
        prepareContentFlipperForTargetFocus()
        if (::etSearchQuery.isInitialized) {
            etSearchQuery.isFocusable = true
        }
        if (::navRail.isInitialized) {
            navRail.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (::contentTopBar.isInitialized) {
            (contentTopBar as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        // Never leave D-pad focus invisibly stranded on contentFlipper after unlocking.
        if (::contentFlipper.isInitialized && currentFocus === contentFlipper && !isFinishing && !isDestroyed) {
            val target = findLastPlayedViewHolderViewIfAttached()
            val landedOnTarget = target != null && target.isFocusable && target.requestFocus()
            if (!landedOnTarget) {
                val activeRv = activeRecyclerViewForTab(currentTab)
                val landedOnItem = activeRv != null &&
                    activeRv.visibility == View.VISIBLE &&
                    (activeRv.adapter?.itemCount ?: 0) > 0 &&
                    focusFirstVisibleItemOrRv(activeRv)
                if (!landedOnItem) {
                    if (::btnPlaylistBack.isInitialized && btnPlaylistBack.visibility == View.VISIBLE && btnPlaylistBack.isFocusable) {
                        btnPlaylistBack.requestFocus()
                    } else if (::navRail.isInitialized) {
                        activeSidebarTabView().requestFocus()
                    }
                }
            }
        }
    }

    private fun focusFirstVisibleItemOrRv(rv: RecyclerView): Boolean {
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            if (child.visibility == View.VISIBLE && child.isFocusable && child.requestFocus()) {
                return true
            }
        }
        return rv.requestFocus()
    }

    private fun deactivateSearchCursor() {
        etSearchQuery.isCursorVisible = false
        etSearchQuery.isFocusableInTouchMode = false
        etSearchQuery.showSoftInputOnFocus = false
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            window.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etSearchQuery.windowToken, 0)
        MobileScreenHelper.applyImmersiveFullscreen(window, this)
    }

    private fun showAddPlaylistDialog() {
        AddSourceTypeDialog(
            context = this,
            onSelectM3u = { hostDialog, hostContainer ->
                AddPlaylistDialog(
                    context = this,
                    hostDialog = hostDialog,
                    hostContainer = hostContainer,
                    onAddUrl = { name, url -> importPlaylistFromUrl(name, url) },
                    onAddFile = { name, file -> importPlaylistFromFile(name, file, autoOpen = true) }
                ).show()
            },
            onSelectStalker = { hostDialog, hostContainer ->
                stalkerController.showAddPortalDialog(
                    hostDialog = hostDialog,
                    hostContainer = hostContainer
                )
            }
        ).show()
    }

    private fun resetSearchQuerySilently(updateChrome: Boolean = true) {
        val hadAnyText = !etSearchQuery.text.isNullOrEmpty() || currentSearchQuery.isNotEmpty()
        val wasExpanded = isMobileSearchExpanded
        searchJob?.cancel()
        if (hadAnyText) {
            isRestoringUi = true
            etSearchQuery.setText("")
            isRestoringUi = false
        }
        currentSearchQuery = ""
        isMobileSearchExpanded = false
        deactivateSearchCursor()
        if (etSearchQuery.hasFocus()) {
            if (contentFocusLockActive) {
                contentFlipper.requestFocus()
            } else {
                etSearchQuery.clearFocus()
            }
        }
        if (::stalkerController.isInitialized) {
            stalkerController.syncSearchQuerySilently("")
        }
        if (updateChrome && (hadAnyText || wasExpanded)) {
            val activeTabIdx = if (currentTab >= 0) currentTab else TAB_FAVORITES
            updateMobileChromeForTab(activeTabIdx, animate = false)
        }
        if (hadAnyText) {
            btnClearSearch.visibility = View.GONE
        }
    }

    private fun handleSearchQueryChanged(forceFocusGrid: Boolean = false) {
        if (isInStalkerSectionsMenu()) return
        val searchFocused = !forceFocusGrid && (etSearchQuery.hasFocus() || etSearchQuery.isCursorVisible)
        val focusGrid = !searchFocused

        when (currentTab) {
            TAB_HOME -> {
                when (homeMode) {
                    HomeMode.STALKER -> {
                        stalkerController.handleSearch(currentSearchQuery, focusGrid = focusGrid)
                    }
                    HomeMode.ROOT -> {
                        applyHomeSourcesFilter(focusGrid = focusGrid)
                    }
                    HomeMode.M3U -> {
                        when (browseLevel) {
                            0 -> applyHomeSourcesFilter(focusGrid = focusGrid)
                            1 -> applyM3uCategoriesFilter(focusGrid = focusGrid)
                            else -> {
                                val cachedFavCat = showingCachedFavoriteCategory
                                if (cachedFavCat != null) {
                                    displayCachedM3uFavoriteCategory(cachedFavCat, focusGrid = focusGrid)
                                } else {
                                    loadChannelsForActiveSelection(focusGrid = focusGrid)
                                }
                            }
                        }
                    }
                }
            }
            TAB_FAVORITES -> {
                if (unfilteredFavoritesData == null) {
                    loadFavorites(focusGrid = focusGrid)
                } else {
                    applyFavoritesFilter(focusGrid = focusGrid)
                }
            }
            TAB_MATCHES -> {
                applyMatchesFilter(focusGrid = focusGrid)
            }
            TAB_SETTINGS -> {
                playerAdapter.applyFilter(this, currentSearchQuery)
            }
        }
    }

    private fun focusContentFromNav() {
        when (currentTab) {
            TAB_HOME -> {
                when {
                    homeMode == HomeMode.STALKER && rvStalker.visibility == View.VISIBLE && stalkerController.adapter.itemCount > 0 ->
                        rvStalker.requestFocus()
                    rvChannels.visibility == View.VISIBLE && (rvChannels.adapter?.itemCount ?: 0) > 0 ->
                        rvChannels.requestFocus()
                    rvCategories.visibility == View.VISIBLE && categoryAdapter.itemCount > 0 ->
                        rvCategories.requestFocus()
                    rvPlaylists.visibility == View.VISIBLE && homeSourceAdapter.itemCount > 0 ->
                        rvPlaylists.requestFocus()
                    btnAddPlaylist.visibility == View.VISIBLE ->
                        btnAddPlaylist.requestFocus()
                    btnPlaylistBack.visibility == View.VISIBLE ->
                        btnPlaylistBack.requestFocus()
                }
            }
            TAB_FAVORITES -> {
                if (rvFavorites.visibility == View.VISIBLE && favoritesAdapter.itemCount > 0) {
                    rvFavorites.requestFocus()
                }
            }
            TAB_MATCHES -> {
                if (rvMatches.visibility == View.VISIBLE && matchesAdapter.itemCount > 0) {
                    rvMatches.requestFocus()
                } else if (btnRefreshMatches.visibility == View.VISIBLE) {
                    btnRefreshMatches.requestFocus()
                }
            }
            TAB_SETTINGS -> {
                if (playerAdapter.itemCount > 0) {
                    rvPlayers.requestFocus()
                }
            }
        }
    }

    private fun resetPendingBackExit() {
        hasPendingBackExit = false
        lastBackExitPressMs = 0L
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (SystemClock.elapsedRealtime() - returnedFromPlayerElapsedMs < PLAYER_RETURN_BACK_GUARD_MS) {
                    return
                }
                if (etSearchQuery.isCursorVisible) {
                    resetPendingBackExit()
                    deactivateSearchCursor()
                    if (isMobileSearchExpanded &&
                        !MobileScreenHelper.isTelevisionDevice(this@MainActivity) &&
                        MobileScreenHelper.isPortrait(this@MainActivity, latestConfig ?: resources.configuration) &&
                        currentSearchQuery.isEmpty() &&
                        etSearchQuery.text.isNullOrEmpty()
                    ) {
                        isMobileSearchExpanded = false
                        if (etSearchQuery.hasFocus()) etSearchQuery.clearFocus()
                        updateMobileChromeForTab(if (currentTab >= 0) currentTab else TAB_FAVORITES, animate = true)
                    }
                    return
                }

                if (currentSearchQuery.isNotEmpty()) {
                    resetPendingBackExit()
                    searchJob?.cancel()
                    isRestoringUi = true
                    etSearchQuery.setText("")
                    isRestoringUi = false
                    currentSearchQuery = ""
                    isMobileSearchExpanded = false
                    if (etSearchQuery.hasFocus()) {
                        etSearchQuery.clearFocus()
                    }
                    btnClearSearch.visibility = View.GONE
                    updateMobileChromeForTab(if (currentTab >= 0) currentTab else TAB_FAVORITES, animate = true)
                    handleSearchQueryChanged(forceFocusGrid = true)
                    return
                }

                if (isMobileSearchExpanded &&
                    !MobileScreenHelper.isTelevisionDevice(this@MainActivity) &&
                    MobileScreenHelper.isPortrait(this@MainActivity, latestConfig ?: resources.configuration)
                ) {
                    resetPendingBackExit()
                    isMobileSearchExpanded = false
                    if (etSearchQuery.hasFocus()) etSearchQuery.clearFocus()
                    updateMobileChromeForTab(if (currentTab >= 0) currentTab else TAB_FAVORITES, animate = true)
                    return
                }

                if (currentTab == TAB_HOME && homeMode == HomeMode.STALKER && stalkerController.handleBack()) {
                    resetPendingBackExit()
                    return
                }

                if (currentTab == TAB_HOME && homeMode == HomeMode.M3U && browseLevel > 0) {
                    resetPendingBackExit()
                    handleBackInsidePlaylists()
                    return
                }

                // Root tab (main Home, Favorites, Matches, or Settings): require double-back to exit/kill the app.
                val now = SystemClock.elapsedRealtime()
                if (hasPendingBackExit && (now - lastBackExitPressMs) in 0L until DOUBLE_BACK_EXIT_WINDOW_MS) {
                    resetPendingBackExit()
                    finishAndRemoveTask()
                    return
                }
                hasPendingBackExit = true
                lastBackExitPressMs = now
                com.example.ui.util.ZenToast.show(
                    this@MainActivity,
                    getString(R.string.back_press_again_to_exit),
                    com.example.ui.util.ZenToast.LENGTH_SHORT
                )
            }
        })
    }

    private fun cancelMatchesWork() {
        matchesLoadEpoch++
        matchesBallPendingReveal = null
        matchesLoadJob?.cancel()
        matchesLoadJob = null
        matchesTickerJob?.cancel()
        matchesTickerJob = null
    }

    @androidx.annotation.VisibleForTesting
    internal var flipperTransitionCount: Int = 0

    private fun cancelAllTabAnimations() {
        val preDrawListener = pendingStaggerPreDrawListener
        if (preDrawListener != null) {
            pendingStaggerPreDrawTarget?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDrawListener)
            pendingStaggerPreDrawTarget = null
            pendingStaggerPreDrawListener = null
        }
        if (::contentFlipper.isInitialized) {
            for (i in 0 until contentFlipper.childCount) {
                val child = contentFlipper.getChildAt(i) ?: continue
                ZenMotion.cancelPendingPreDrawAnim(child)
                ZenMotion.cancelViewZeroScale(child)
                child.animate().cancel()
                if (child.translationZ != 0f) child.translationZ = 0f
                if (child.layerType != View.LAYER_TYPE_NONE) {
                    child.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                (child as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            }
        }
        if (::rvPlaylists.isInitialized) ZenMotion.resetRecyclerStagger(rvPlaylists)
        if (::rvCategories.isInitialized) ZenMotion.resetRecyclerStagger(rvCategories)
        if (::rvChannels.isInitialized) ZenMotion.resetRecyclerStagger(rvChannels)
        if (::rvStalker.isInitialized) ZenMotion.resetRecyclerStagger(rvStalker)
        if (::rvFavorites.isInitialized) ZenMotion.resetRecyclerStagger(rvFavorites)
        if (::rvMatches.isInitialized) ZenMotion.resetRecyclerStagger(rvMatches)
        if (::rvPlayers.isInitialized) ZenMotion.resetRecyclerStagger(rvPlayers)
        activeOutgoingTabChild = null
        TvImageLoader.get(this).setPreloadsPaused(false)
    }

    private fun setSkeletonVisible(tabIndex: Int, visible: Boolean) {
        if (::layoutHomeSkeleton.isInitialized && layoutHomeSkeleton.visibility != View.GONE) {
            layoutHomeSkeleton.animate().cancel()
            layoutHomeSkeleton.visibility = View.GONE
            layoutHomeSkeleton.alpha = 1f
        }
        if (::layoutFavoritesSkeleton.isInitialized && layoutFavoritesSkeleton.visibility != View.GONE) {
            layoutFavoritesSkeleton.animate().cancel()
            layoutFavoritesSkeleton.visibility = View.GONE
            layoutFavoritesSkeleton.alpha = 1f
        }
        if (tabIndex != TAB_MATCHES || !::layoutMatchesSkeleton.isInitialized) return
        if (!visible) {
            stopMatchesBallSpin()
            layoutMatchesSkeleton.visibility = View.GONE
            layoutMatchesSkeleton.alpha = 1f
            return
        }
        if (::layoutMatchesEmpty.isInitialized) {
            layoutMatchesEmpty.visibility = View.GONE
        }
        if (::rvMatches.isInitialized && matchesAdapter.itemCount == 0) {
            rvMatches.visibility = View.GONE
        }
        layoutMatchesSkeleton.alpha = 1f
        layoutMatchesSkeleton.visibility = View.VISIBLE
        startMatchesBallSpin()
    }

    private fun startMatchesBallSpin() {
        if (!::ivMatchesLoadingBall.isInitialized) return
        if (matchesBallSpinActive &&
            (matchesBallAnimator?.isRunning == true || matchesBallZeroScaleAnim?.isRunning == true)
        ) {
            return
        }
        matchesBallZeroScaleAnim?.cancel()
        matchesBallZeroScaleAnim = null
        matchesBallAnimator?.cancel()
        matchesBallAnimator = null
        matchesBallPendingReveal = null
        ivMatchesLoadingBall.rotation = 0f

        matchesBallSpinActive = true
        ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        if (ValueAnimator.areAnimatorsEnabled()) {
            val spin = ObjectAnimator.ofFloat(ivMatchesLoadingBall, View.ROTATION, 0f, 360f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = ZenMotion.MATCHES_BALL_SPIN_INTERPOLATOR
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationRepeat(animation: Animator) {
                        val pending = matchesBallPendingReveal ?: return
                        matchesBallPendingReveal = null
                        matchesBallSpinActive = false
                        if (matchesBallAnimator === animation) {
                            matchesBallAnimator = null
                        }
                        animation.cancel()
                        ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
                        ivMatchesLoadingBall.rotation = 0f
                        if (::layoutMatchesSkeleton.isInitialized) {
                            layoutMatchesSkeleton.visibility = View.GONE
                        }
                        pending.invoke()
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (matchesBallAnimator === animation) {
                            matchesBallAnimator = null
                        }
                        matchesBallSpinActive = false
                        ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
                        ivMatchesLoadingBall.rotation = 0f
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (matchesBallAnimator === animation) {
                            matchesBallAnimator = null
                        }
                        matchesBallSpinActive = false
                        ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                })
            }
            matchesBallAnimator = spin
            spin.start()
        } else {
            matchesBallZeroScaleAnim = ZenMotion.animateZeroScale(
                durationMs = 1000L,
                interpolator = ZenMotion.MATCHES_BALL_SPIN_INTERPOLATOR,
                repeatInfinite = true,
                onUpdate = { _, p ->
                    ivMatchesLoadingBall.rotation = 360f * p
                },
                onRepeat = {
                    val pending = matchesBallPendingReveal ?: return@animateZeroScale false
                    matchesBallPendingReveal = null
                    matchesBallSpinActive = false
                    matchesBallZeroScaleAnim = null
                    ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
                    ivMatchesLoadingBall.rotation = 0f
                    if (::layoutMatchesSkeleton.isInitialized) {
                        layoutMatchesSkeleton.visibility = View.GONE
                    }
                    pending.invoke()
                    true
                },
                onCancel = {
                    matchesBallZeroScaleAnim = null
                    matchesBallSpinActive = false
                    ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
                    ivMatchesLoadingBall.rotation = 0f
                }
            )
        }
    }

    private fun stopMatchesBallSpin() {
        matchesBallPendingReveal = null
        matchesBallSpinActive = false
        val zeroAnim = matchesBallZeroScaleAnim
        matchesBallZeroScaleAnim = null
        zeroAnim?.cancel()
        val anim = matchesBallAnimator
        matchesBallAnimator = null
        anim?.cancel()
        if (::ivMatchesLoadingBall.isInitialized) {
            ivMatchesLoadingBall.setLayerType(View.LAYER_TYPE_NONE, null)
            ivMatchesLoadingBall.rotation = 0f
        }
    }

    private fun runAfterCurrentMatchesSpinCycle(epoch: Long, revealAction: () -> Unit) {
        if (epoch != matchesLoadEpoch || currentTab != TAB_MATCHES || isFinishing || isDestroyed) return
        val animRunning = matchesBallSpinActive &&
            (matchesBallAnimator?.isRunning == true || matchesBallZeroScaleAnim?.isRunning == true) &&
            ::layoutMatchesSkeleton.isInitialized &&
            layoutMatchesSkeleton.visibility == View.VISIBLE
        if (animRunning) {
            matchesBallPendingReveal = {
                if (epoch == matchesLoadEpoch && currentTab == TAB_MATCHES && !isFinishing && !isDestroyed) {
                    revealAction()
                }
            }
        } else {
            matchesBallPendingReveal = null
            setSkeletonVisible(TAB_MATCHES, false)
            revealAction()
        }
    }

    private fun stopAllSkeletons() {
        stopMatchesBallSpin()
        if (::layoutHomeSkeleton.isInitialized) {
            layoutHomeSkeleton.visibility = View.GONE
            layoutHomeSkeleton.alpha = 1f
        }
        if (::layoutFavoritesSkeleton.isInitialized) {
            layoutFavoritesSkeleton.visibility = View.GONE
            layoutFavoritesSkeleton.alpha = 1f
        }
        if (::layoutMatchesSkeleton.isInitialized) {
            layoutMatchesSkeleton.visibility = View.GONE
            layoutMatchesSkeleton.alpha = 1f
        }
    }

    private fun activeRecyclerViewForTab(tabIndex: Int): RecyclerView? {
        if (!::rvPlaylists.isInitialized) return null
        return when (tabIndex) {
            TAB_HOME -> when {
                homeMode == HomeMode.STALKER && rvStalker.visibility == View.VISIBLE -> rvStalker
                homeMode == HomeMode.M3U && browseLevel == 2 && rvChannels.visibility == View.VISIBLE -> rvChannels
                homeMode == HomeMode.M3U && browseLevel == 1 && rvCategories.visibility == View.VISIBLE -> rvCategories
                rvPlaylists.visibility == View.VISIBLE -> rvPlaylists
                else -> when {
                    homeMode == HomeMode.STALKER -> rvStalker
                    browseLevel == 2 -> rvChannels
                    browseLevel == 1 -> rvCategories
                    else -> rvPlaylists
                }
            }
            TAB_FAVORITES -> rvFavorites
            TAB_MATCHES -> rvMatches
            TAB_SETTINGS -> rvPlayers
            else -> null
        }
    }

    private fun currentTabStateKey(tabIndex: Int): String = when (tabIndex) {
        TAB_HOME -> "home:${homeMode.name}:$browseLevel:${activePlaylist?.id.orEmpty()}:${activeCategory.orEmpty()}"
        TAB_FAVORITES -> "fav"
        TAB_MATCHES -> "matches"
        TAB_SETTINGS -> "settings"
        else -> "tab:$tabIndex"
    }

    private fun captureFocusedRecyclerPosition(tabIndex: Int, focusedView: View?): Int {
        if (focusedView == null) return RecyclerView.NO_POSITION
        val rv = activeRecyclerViewForTab(tabIndex) ?: return RecyclerView.NO_POSITION
        val holder = rv.findContainingViewHolder(focusedView) ?: return RecyclerView.NO_POSITION
        return holder.bindingAdapterPosition
    }

    private fun resetSettingsScrollToTop() {
        val key = currentTabStateKey(TAB_SETTINGS)
        savedScrollStateByTabKey.remove(key)
        savedFocusPosByTabKey.remove(key)
        if (!::rvPlayers.isInitialized || !::playerAdapter.isInitialized) return
        if (rvPlayers.isComputingLayout || rvPlayers.isInLayout) {
            rvPlayers.post {
                if (!isFinishing && !isDestroyed && pendingSettingsFocusRowTag == null) {
                    resetSettingsScrollToTop()
                }
            }
            return
        }
        runCatching {
            val lm = rvPlayers.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
            val firstVisible = lm?.findFirstCompletelyVisibleItemPosition() ?: RecyclerView.NO_POSITION
            if (rvPlayers.computeVerticalScrollOffset() != 0 ||
                (playerAdapter.itemCount > 0 && firstVisible != 0)
            ) {
                lm?.scrollToPositionWithOffset(0, 0)
                    ?: rvPlayers.scrollToPosition(0)
            }
        }
    }

    private fun saveTabScrollAndFocus(tabIndex: Int) {
        if (tabIndex < 0) return
        if (tabIndex == TAB_SETTINGS) {
            val key = currentTabStateKey(TAB_SETTINGS)
            savedScrollStateByTabKey.remove(key)
            savedFocusPosByTabKey.remove(key)
            return
        }
        val rv = activeRecyclerViewForTab(tabIndex) ?: return
        val key = currentTabStateKey(tabIndex)
        rv.layoutManager?.onSaveInstanceState()?.let { savedScrollStateByTabKey[key] = it }
        val focused = currentFocus
        if (focused != null) {
            val pos = rv.findContainingViewHolder(focused)?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
            if (pos >= 0) {
                savedFocusPosByTabKey[key] = pos
            }
        }
    }

    private fun restoreTabScrollPositionOnly(tabIndex: Int) {
        if (tabIndex < 0) return
        if (tabIndex == TAB_SETTINGS) {
            if (pendingSettingsFocusRowTag == null) {
                resetSettingsScrollToTop()
            }
            return
        }
        val rv = activeRecyclerViewForTab(tabIndex) ?: return
        val key = currentTabStateKey(tabIndex)
        savedScrollStateByTabKey[key]?.let { state ->
            rv.layoutManager?.onRestoreInstanceState(state)
        }
    }

    private fun restoreTabFocusAfterFade(tabIndex: Int, focusContent: Boolean) {
        if (!focusContent || currentTab != tabIndex || isFinishing || isDestroyed) return
        val rv = activeRecyclerViewForTab(tabIndex)
        if (tabIndex == TAB_SETTINGS && pendingSettingsFocusRowTag == null) {
            resetSettingsScrollToTop()
            if (rv != null && rv.visibility == View.VISIBLE && (rv.adapter?.itemCount ?: 0) > 0) {
                scrollToPositionAndFocus(rv, 0)
            } else {
                focusContentFromNav()
            }
            return
        }
        val key = currentTabStateKey(tabIndex)
        val savedPos = savedFocusPosByTabKey[key]
        if (rv != null && rv.visibility == View.VISIBLE && (rv.adapter?.itemCount ?: 0) > 0) {
            if (savedPos != null && savedPos in 0 until (rv.adapter?.itemCount ?: 0)) {
                scrollToPositionAndFocus(rv, savedPos)
            } else {
                focusContentFromNav()
            }
        } else {
            focusContentFromNav()
        }
    }

    private fun setFlipperChildSafely(
        targetChild: Int,
        prevChild: Int = contentFlipper.displayedChild,
        animate: Boolean = false,
        onFadeInComplete: (() -> Unit)? = null
    ) {
        if (targetChild !in 0 until contentFlipper.childCount) {
            onFadeInComplete?.invoke()
            return
        }
        val existingTarget = contentFlipper.getChildAt(targetChild)
        if (contentFlipper.displayedChild == targetChild &&
            activeOutgoingTabChild == null &&
            existingTarget != null &&
            existingTarget.visibility == View.VISIBLE &&
            existingTarget.alpha >= 0.99f
        ) {
            onFadeInComplete?.invoke()
            return
        }

        val epoch = ++tabTransitionEpoch
        val outgoing = if (prevChild in 0 until contentFlipper.childCount && prevChild != targetChild) {
            contentFlipper.getChildAt(prevChild)
        } else {
            null
        }
        val canAnimate = animate &&
            prevChild >= 0 &&
            prevChild != targetChild &&
            !isRestoringUi &&
            contentFlipper.isLaidOut &&
            contentFlipper.width > 0 &&
            contentFlipper.height > 0

        val startOutAlpha = if (canAnimate && outgoing != null && outgoing.visibility == View.VISIBLE) {
            outgoing.alpha.coerceIn(0f, 1f)
        } else {
            0f
        }
        val startOutTransX = if (canAnimate && outgoing != null) outgoing.translationX else 0f

        cancelAllTabAnimations()
        val incoming = contentFlipper.getChildAt(targetChild)
        val outgoingHadFocus = outgoing != null && outgoing.hasFocus()
        if (outgoingHadFocus) {
            beginContentFocusLock(incoming ?: contentFlipper)
        }
        for (i in 0 until contentFlipper.childCount) {
            val child = contentFlipper.getChildAt(i) ?: continue
            if (child.translationZ != 0f) child.translationZ = 0f
            if (i != targetChild) {
                if (child !== outgoing || !canAnimate || startOutAlpha <= 0.08f) {
                    if (child.alpha != 1f) child.alpha = 1f
                    if (child.translationX != 0f) child.translationX = 0f
                    if (child.translationY != 0f) child.translationY = 0f
                    if (child.scaleX != 1f) child.scaleX = 1f
                    if (child.scaleY != 1f) child.scaleY = 1f
                    if (child.visibility != View.GONE) child.visibility = View.GONE
                }
            }
        }

        if (contentFlipper.displayedChild != targetChild) {
            flipperTransitionCount++
            contentFlipper.displayedChild = targetChild
        }

        if (incoming == null) {
            endContentFocusLock()
            onFadeInComplete?.invoke()
            return
        }

        if (targetChild == TAB_FAVORITES && ::rvFavorites.isInitialized && ::favoritesAdapter.isInitialized) {
            favoritesAdapter.resetVisibleCategoryBarScales(rvFavorites)
        }

        if (!canAnimate) {
            incoming.visibility = View.VISIBLE
            incoming.alpha = 1f
            incoming.translationX = 0f
            incoming.translationY = 0f
            incoming.translationZ = 0f
            incoming.scaleX = 1f
            incoming.scaleY = 1f
            if (outgoing != null && outgoing.visibility != View.GONE) {
                outgoing.visibility = View.GONE
            }
            onFadeInComplete?.invoke()
            return
        }

        val forward = targetChild > prevChild
        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val isPortraitMobile = !isTv &&
            MobileScreenHelper.isPortrait(this, latestConfig ?: resources.configuration)
        val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()

        // ============================================================
        // TV: Calm, ultra-lightweight single-view compositor glide + soft fade.
        // Uses the exact same CubicBezier(0.22, 1, 0.36, 1) curve & ~300ms cadence
        // as the nav pill, with zero scale resampling, zero elevation rebuilds,
        // and zero dual full-screen FBO textures so low-end TVs never stutter.
        // ============================================================
        if (isTv) {
            for (i in 0 until contentFlipper.childCount) {
                val child = contentFlipper.getChildAt(i) ?: continue
                if (i != targetChild) {
                    child.visibility = View.GONE
                    child.alpha = 1f
                    child.translationX = 0f
                    child.translationY = 0f
                    child.translationZ = 0f
                    child.scaleX = 1f
                    child.scaleY = 1f
                    if (child.layerType != View.LAYER_TYPE_NONE) {
                        child.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                }
            }
            activeOutgoingTabChild = null
            incoming.visibility = View.VISIBLE
            if (incoming.outlineProvider != null) {
                incoming.outlineProvider = null
            }
            val tvSlidePx = dpToPx(ZenMotion.TV_SLIDE_DP).toFloat() * (if (forward) -1f else 1f)
            val tvDurMs = ZenMotion.effectiveDurationMs(this, ZenMotion.TV_SLIDE_MS, isTv = true)
            incoming.translationX = tvSlidePx
            incoming.translationY = 0f
            incoming.translationZ = 0f
            incoming.scaleX = 1f
            incoming.scaleY = 1f
            incoming.alpha = 0.08f

            var fadeNotified = false
            val finishTvIncoming = {
                if (incoming.layerType != View.LAYER_TYPE_NONE) {
                    incoming.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                incoming.alpha = 1f
                incoming.translationX = 0f
                incoming.translationY = 0f
                incoming.translationZ = 0f
                incoming.scaleX = 1f
                incoming.scaleY = 1f
                if (tabTransitionEpoch == epoch && !fadeNotified) {
                    fadeNotified = true
                    onFadeInComplete?.invoke()
                }
            }

            val startTvIncoming = {
                if (tabTransitionEpoch == epoch) {
                    if (animatorsEnabled) {
                        if (incoming.layerType != View.LAYER_TYPE_NONE) {
                            incoming.setLayerType(View.LAYER_TYPE_NONE, null)
                        }
                        val inAnim = incoming.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setDuration(tvDurMs)
                            .setInterpolator(ZenMotion.CUBIC_BEZIER_GLIDE_INTERPOLATOR)
                        inAnim.setListener(object : AnimatorListenerAdapter() {
                            private var handled = false
                            override fun onAnimationEnd(animation: Animator) {
                                if (handled) return
                                handled = true
                                inAnim.setListener(null)
                                finishTvIncoming()
                            }
                            override fun onAnimationCancel(animation: Animator) {
                                if (handled) return
                                handled = true
                                inAnim.setListener(null)
                                if (incoming.layerType != View.LAYER_TYPE_NONE) {
                                    incoming.setLayerType(View.LAYER_TYPE_NONE, null)
                                }
                                if (tabTransitionEpoch == epoch) {
                                    incoming.alpha = 1f
                                    incoming.translationX = 0f
                                }
                            }
                        })
                        inAnim.start()
                    } else {
                        var inHandleRef: ZenMotion.ZeroScaleAnimHandle? = null
                        val inHandle = ZenMotion.animateZeroScale(
                            durationMs = tvDurMs,
                            interpolator = ZenMotion.CUBIC_BEZIER_GLIDE_INTERPOLATOR,
                            onUpdate = { _, p ->
                                incoming.alpha = (0.08f + 0.92f * p).coerceIn(0f, 1f)
                                incoming.translationX = tvSlidePx * (1f - p)
                            },
                            onEnd = {
                                inHandleRef?.let { ZenMotion.clearViewZeroScaleIfSame(incoming, it) }
                                finishTvIncoming()
                            },
                            onCancel = {
                                incoming.alpha = 1f
                                incoming.translationX = 0f
                            }
                        )
                        inHandleRef = inHandle
                        ZenMotion.trackViewZeroScale(incoming, inHandle)
                    }
                }
            }

            if (incoming.isLaidOut && !incoming.isLayoutRequested && incoming.width > 0 && incoming.height > 0) {
                startTvIncoming()
            } else {
                val vto = incoming.viewTreeObserver
                if (vto.isAlive) {
                    var fired = false
                    val listener = object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (fired) return true
                            fired = true
                            if (vto.isAlive) vto.removeOnPreDrawListener(this)
                            else if (incoming.viewTreeObserver.isAlive) incoming.viewTreeObserver.removeOnPreDrawListener(this)
                            startTvIncoming()
                            return true
                        }
                    }
                    vto.addOnPreDrawListener(listener)
                    incoming.post {
                        if (!fired) {
                            fired = true
                            if (vto.isAlive) vto.removeOnPreDrawListener(listener)
                            else if (incoming.viewTreeObserver.isAlive) incoming.viewTreeObserver.removeOnPreDrawListener(listener)
                            startTvIncoming()
                        }
                    }
                } else {
                    startTvIncoming()
                }
            }
            return
        }

        // ============================================================
        // MOBILE (Portrait & Landscape):
        // Screen animates in the SAME direction as the navigation bar highlighter:
        //   - Moving to a tab on the RIGHT (forward = true): left -> right (-slidePx -> 0)
        //   - Moving to a tab on the LEFT  (forward = false): right -> left (+slidePx -> 0)
        // ============================================================
        val slideDp = if (isPortraitMobile) ZenMotion.PORTRAIT_SLIDE_DP else ZenMotion.LANDSCAPE_SLIDE_DP
        val fadeOutMs = if (isPortraitMobile) ZenMotion.PORTRAIT_FADE_OUT_MS else ZenMotion.LANDSCAPE_FADE_OUT_MS
        val slideMs = if (isPortraitMobile) ZenMotion.PORTRAIT_SLIDE_MS else ZenMotion.LANDSCAPE_SLIDE_MS
        val shiftPx = dpToPx(slideDp).toFloat() * (if (forward) -1f else 1f)

        val exitScale = if (isPortraitMobile) ZenMotion.TAB_FOCUS_EXIT_SCALE_MOBILE else 1f
        val enterScale = if (isPortraitMobile) ZenMotion.TAB_FOCUS_ENTER_SCALE_MOBILE else 1f
        val outDriftRatio = if (isPortraitMobile) 0.28f else 0.35f

        val hasVisibleOutgoing = outgoing != null && startOutAlpha > 0.08f

        if (hasVisibleOutgoing) {
            activeOutgoingTabChild = outgoing
            outgoing.visibility = View.VISIBLE
            outgoing.alpha = startOutAlpha
            val outW = if (outgoing.width > 0) outgoing.width else contentFlipper.width
            val outH = if (outgoing.height > 0) outgoing.height else contentFlipper.height
            outgoing.pivotX = outW * 0.5f
            outgoing.pivotY = outH * 0.5f
            outgoing.translationX = startOutTransX
            outgoing.translationY = 0f
            outgoing.translationZ = 0f
            outgoing.scaleX = 1f
            outgoing.scaleY = 1f
            if (outgoing.layerType != View.LAYER_TYPE_NONE) {
                outgoing.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            (outgoing as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            val outDurMs = (fadeOutMs * startOutAlpha).toLong().coerceAtLeast(48L)
            val endOutTransX = startOutTransX - shiftPx * outDriftRatio * startOutAlpha
            val finishOutgoing = {
                if (outgoing.layerType != View.LAYER_TYPE_NONE) {
                    outgoing.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (tabTransitionEpoch == epoch || activeOutgoingTabChild === outgoing) {
                    (outgoing as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                    outgoing.visibility = View.GONE
                    outgoing.alpha = 1f
                    outgoing.translationX = 0f
                    outgoing.translationY = 0f
                    outgoing.translationZ = 0f
                    outgoing.scaleX = 1f
                    outgoing.scaleY = 1f
                    if (activeOutgoingTabChild === outgoing) {
                        activeOutgoingTabChild = null
                    }
                }
            }
            if (animatorsEnabled) {
                val outAnim = outgoing.animate()
                    .alpha(0f)
                    .translationX(endOutTransX)
                    .setDuration(outDurMs)
                    .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                if (isPortraitMobile) {
                    outAnim.scaleX(exitScale).scaleY(exitScale)
                }
                outAnim.setListener(object : AnimatorListenerAdapter() {
                    private var handled = false
                    override fun onAnimationEnd(animation: Animator) {
                        if (handled) return
                        handled = true
                        outAnim.setListener(null)
                        finishOutgoing()
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        if (handled) return
                        handled = true
                        outAnim.setListener(null)
                        finishOutgoing()
                    }
                })
                outAnim.start()
            } else {
                var outHandleRef: ZenMotion.ZeroScaleAnimHandle? = null
                val outHandle = ZenMotion.animateZeroScale(
                    durationMs = outDurMs,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        outgoing.alpha = startOutAlpha * (1f - p)
                        outgoing.translationX = startOutTransX + (endOutTransX - startOutTransX) * p
                        if (isPortraitMobile) {
                            val s = 1f + (exitScale - 1f) * p
                            outgoing.scaleX = s
                            outgoing.scaleY = s
                        }
                    },
                    onEnd = {
                        outHandleRef?.let { ZenMotion.clearViewZeroScaleIfSame(outgoing, it) }
                        finishOutgoing()
                    },
                    onCancel = {
                        outgoing.scaleX = 1f
                        outgoing.scaleY = 1f
                        finishOutgoing()
                    }
                )
                outHandleRef = outHandle
                ZenMotion.trackViewZeroScale(outgoing, outHandle)
            }
        } else if (outgoing != null && outgoing.visibility != View.GONE) {
            outgoing.visibility = View.GONE
        }

        incoming.visibility = View.VISIBLE
        incoming.translationZ = 0f
        val startInAlpha = if (isPortraitMobile) 0.06f else 0.02f
        incoming.alpha = startInAlpha
        val inW = if (incoming.width > 0) incoming.width else contentFlipper.width
        val inH = if (incoming.height > 0) incoming.height else contentFlipper.height
        incoming.pivotX = inW * 0.5f
        incoming.pivotY = inH * 0.5f
        incoming.scaleX = enterScale
        incoming.scaleY = enterScale
        incoming.translationX = shiftPx
        incoming.translationY = 0f

        var fadeNotified = false
        val inInterp = if (isPortraitMobile) ZenMotion.SPRING_SMOOTH_INTERPOLATOR else ZenMotion.CUBIC_BEZIER_GLIDE_INTERPOLATOR
        val finishIncoming = {
            if (incoming.layerType != View.LAYER_TYPE_NONE) {
                incoming.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            if (tabTransitionEpoch == epoch) {
                incoming.alpha = 1f
                incoming.translationX = 0f
                incoming.translationY = 0f
                incoming.translationZ = 0f
                incoming.scaleX = 1f
                incoming.scaleY = 1f
                if (!fadeNotified) {
                    fadeNotified = true
                    onFadeInComplete?.invoke()
                }
            }
        }
        val startMobileIncoming = {
            if (tabTransitionEpoch == epoch) {
                val laidW = if (incoming.width > 0) incoming.width else contentFlipper.width
                val laidH = if (incoming.height > 0) incoming.height else contentFlipper.height
                incoming.pivotX = laidW * 0.5f
                incoming.pivotY = laidH * 0.5f
                if (incoming.layerType != View.LAYER_TYPE_NONE) {
                    incoming.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (animatorsEnabled) {
                    val inAnim = incoming.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .setDuration(slideMs)
                        .setInterpolator(inInterp)
                    if (isPortraitMobile) {
                        inAnim.scaleX(1f).scaleY(1f)
                    }
                    inAnim.setListener(object : AnimatorListenerAdapter() {
                        private var handled = false
                        override fun onAnimationEnd(animation: Animator) {
                            if (handled) return
                            handled = true
                            inAnim.setListener(null)
                            finishIncoming()
                        }
                        override fun onAnimationCancel(animation: Animator) {
                            if (handled) return
                            handled = true
                            inAnim.setListener(null)
                            if (incoming.layerType != View.LAYER_TYPE_NONE) {
                                incoming.setLayerType(View.LAYER_TYPE_NONE, null)
                            }
                        }
                    })
                    inAnim.start()
                } else {
                    var inHandleRef: ZenMotion.ZeroScaleAnimHandle? = null
                    val inHandle = ZenMotion.animateZeroScale(
                        durationMs = slideMs,
                        interpolator = inInterp,
                        onUpdate = { _, p ->
                            incoming.alpha = (startInAlpha + (1f - startInAlpha) * p).coerceIn(0f, 1f)
                            incoming.translationX = shiftPx * (1f - p)
                            if (isPortraitMobile) {
                                val s = enterScale + (1f - enterScale) * p
                                incoming.scaleX = s
                                incoming.scaleY = s
                            }
                        },
                        onEnd = {
                            inHandleRef?.let { ZenMotion.clearViewZeroScaleIfSame(incoming, it) }
                            finishIncoming()
                        },
                        onCancel = {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                        }
                    )
                    inHandleRef = inHandle
                    ZenMotion.trackViewZeroScale(incoming, inHandle)
                }
            }
        }

        if (incoming.isLaidOut && !incoming.isLayoutRequested && incoming.width > 0 && incoming.height > 0) {
            startMobileIncoming()
        } else {
            val vto = incoming.viewTreeObserver
            if (vto.isAlive) {
                var fired = false
                val listener = object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (fired) return true
                        fired = true
                        if (vto.isAlive) vto.removeOnPreDrawListener(this)
                        else if (incoming.viewTreeObserver.isAlive) incoming.viewTreeObserver.removeOnPreDrawListener(this)
                        startMobileIncoming()
                        return true
                    }
                }
                vto.addOnPreDrawListener(listener)
                incoming.post {
                    if (!fired) {
                        fired = true
                        if (vto.isAlive) vto.removeOnPreDrawListener(listener)
                        else if (incoming.viewTreeObserver.isAlive) incoming.viewTreeObserver.removeOnPreDrawListener(listener)
                        startMobileIncoming()
                    }
                }
            } else {
                startMobileIncoming()
            }
        }
    }

    private fun needsHeavyTabLoad(tabIndex: Int): Boolean = when (tabIndex) {
        TAB_HOME -> homeMode == HomeMode.ROOT && browseLevel == 0 &&
            (cachedPlaylists == null || cachedPortals == null)
        TAB_FAVORITES -> !favoritesLoaded || favoritesDirty || unfilteredFavoritesData == null
        TAB_MATCHES -> unfilteredMatches.isEmpty() ||
            (SystemClock.elapsedRealtime() - lastMatchesFetchElapsedMs) > 60_000L
        TAB_SETTINGS -> cachedPlayersList == null
        else -> false
    }

    private fun dispatchTabLoad(index: Int, focusContent: Boolean) {
        when (index) {
            TAB_HOME -> {
                if (homeMode == HomeMode.ROOT && browseLevel == 0) {
                    if (cachedPlaylists == null || cachedPortals == null) {
                        loadPlaylists(focusGrid = focusContent)
                    } else {
                        setSkeletonVisible(TAB_HOME, false)
                        applyHomeSourcesFilter(focusGrid = focusContent)
                    }
                } else {
                    setSkeletonVisible(TAB_HOME, false)
                    when {
                        homeMode == HomeMode.M3U && browseLevel == 1 ->
                            applyM3uCategoriesFilter(focusGrid = focusContent)
                        homeMode == HomeMode.M3U && browseLevel == 2 ->
                            loadChannelsForActiveSelection(focusGrid = focusContent)
                        homeMode == HomeMode.STALKER ->
                            stalkerController.handleSearch(currentSearchQuery, focusGrid = focusContent)
                    }
                }
            }
            TAB_FAVORITES -> loadFavorites(focusGrid = focusContent)
            TAB_MATCHES -> {
                val epgStale = BeinArabicEpgRepository.isDirectBeinUpdateDue()
                val matchesFresh = !epgStale && unfilteredMatches.isNotEmpty() &&
                    (SystemClock.elapsedRealtime() - lastMatchesFetchElapsedMs) <= 60_000L
                if (matchesFresh) {
                    setSkeletonVisible(TAB_MATCHES, false)
                    applyMatchesFilter(focusGrid = focusContent)
                    startMatchesAutoUpdateTicker()
                } else {
                    loadTodayMatches(focusGrid = focusContent)
                }
            }
            TAB_SETTINGS -> loadSettings(focusGrid = focusContent)
        }
    }

    private fun selectTab(
        index: Int,
        focusTarget: Boolean = true,
        animateTabSlide: Boolean = true,
        skipDispatchLoad: Boolean = false
    ) {
        resetPendingBackExit()
        if (currentTab == index) {
            if (index == TAB_HOME && (isViewingFavoriteSession() || homeMode != HomeMode.ROOT || browseLevel > 0 || stalkerController.level > 0)) {
                exitToHomeRoot(focusGrid = focusTarget)
            } else {
                ZenMotion.smoothScrollToTop(activeRecyclerViewForTab(index))
            }
            return
        }

        val prevTab = currentTab
        if (prevTab >= 0) {
            saveTabScrollAndFocus(prevTab)
        }
        if (prevTab == TAB_HOME && isViewingFavoriteSession()) {
            clearHomeFavoriteSessionState()
        } else {
            openFavoriteJob?.cancel()
            openCategoryJob?.cancel()
            displayCachedFavJob?.cancel()
            channelPlayJob?.cancel()
            channelPlayJob = null
        }
        if (prevTab >= 0 && !isRestoringUi) {
            resetSearchQuerySilently(updateChrome = false)
        }

        val wasInMatches = prevTab == TAB_MATCHES
        if (index != TAB_MATCHES) {
            cancelMatchesWork()
            if (wasInMatches) {
                progressLoading.visibility = View.GONE
            }
        }

        val shouldAnimate = animateTabSlide && prevTab >= 0 && !isRestoringUi
        currentTab = index
        sessionScope = scopeForTab(index)
        tabLoadDebounceJob?.cancel()
        tabLoadDebounceJob = null
        stopAllSkeletons()

        when (index) {
            TAB_HOME -> if (homeMode == HomeMode.ROOT && browseLevel == 0 &&
                (cachedPlaylists == null || cachedPortals == null) &&
                homeSourceAdapter.itemCount == 0
            ) {
                layoutPlaylistEmpty.visibility = View.GONE
            }
            TAB_FAVORITES -> if ((!favoritesLoaded || favoritesDirty || unfilteredFavoritesData == null) &&
                favoritesAdapter.itemCount == 0
            ) {
                layoutFavoritesEmpty.visibility = View.GONE
            }
            TAB_MATCHES -> if (unfilteredMatches.isEmpty() && matchesAdapter.itemCount == 0) {
                layoutMatchesEmpty.visibility = View.GONE
            }
        }

        navTabHome.isSelected = (index == TAB_HOME)
        navTabFavorites.isSelected = (index == TAB_FAVORITES)
        navTabMatches.isSelected = (index == TAB_MATCHES)
        navTabSettings.isSelected = (index == TAB_SETTINGS)
        updateMobileChromeForTab(index, animate = false)
        updateContentTopBar()
        updateMobileTabVisuals(index, animateSelection = shouldAnimate)

        var fadeCompleted = false
        var deferredFocusPending = false

        if (index == TAB_SETTINGS && pendingSettingsFocusRowTag == null) {
            resetSettingsScrollToTop()
        }

        if (shouldAnimate) {
            // ViewFlipper preserves RecyclerView scroll state cleanly in memory; only restore if reset to 0
            val activeRv = activeRecyclerViewForTab(index)
            if (index != TAB_SETTINGS &&
                activeRv != null && activeRv.computeVerticalScrollOffset() == 0 &&
                savedScrollStateByTabKey.containsKey(currentTabStateKey(index))
            ) {
                restoreTabScrollPositionOnly(index)
            }
            val isTvMode = MobileScreenHelper.isTelevisionDevice(this)
            val targetNeedsBind = needsHeavyTabLoad(index)
            // Defer warm/cached tab refreshes until after the tab transition settles across ALL form
            // factors (Portrait, Landscape, and TV) so zero diffing or relayout runs on Frame 1.
            val deferUntilSettled = !targetNeedsBind

            if (isTvMode && targetNeedsBind && index != TAB_MATCHES) {
                dispatchTabLoad(index, focusContent = false)
            }
            setFlipperChildSafely(index, prevChild = prevTab, animate = true) {
                fadeCompleted = true
                if (deferUntilSettled && currentTab == index && !isFinishing && !isDestroyed) {
                    dispatchTabLoad(index, focusContent = false)
                }
                if (focusTarget || deferredFocusPending) {
                    deferredFocusPending = false
                    restoreTabFocusAfterFade(index, focusContent = true)
                }
            }

            if (index == TAB_MATCHES && targetNeedsBind) {
                // Show lightweight skeleton placeholder only for network-backed Matches tab
                val hasVisibleData = activeRv != null && activeRv.visibility == View.VISIBLE &&
                    (activeRv.adapter?.itemCount ?: 0) > 0
                if (!hasVisibleData) {
                    setSkeletonVisible(TAB_MATCHES, true)
                }
                tabLoadDebounceJob = lifecycleScope.launch {
                    delay(ZenMotion.TAB_LOAD_DEBOUNCE_MS)
                    if (currentTab == index && !isFinishing && !isDestroyed) {
                        // Never steal focus mid-fade: focus only after fade-in finishes
                        val focusOnLoad = focusTarget && fadeCompleted
                        if (focusTarget && !fadeCompleted) {
                            deferredFocusPending = true
                        }
                        dispatchTabLoad(index, focusContent = focusOnLoad)
                    }
                }
            } else if (!deferUntilSettled && !isTvMode) {
                // On mobile (when targetNeedsBind or portrait), defer bind by one frame so frame 0 runs unblocked
                contentFlipper.post {
                    if (currentTab == index && !isFinishing && !isDestroyed) {
                        dispatchTabLoad(index, focusContent = false)
                    }
                }
            }
        } else {
            setFlipperChildSafely(index, prevChild = prevTab, animate = false) {
                fadeCompleted = true
            }
            if (!skipDispatchLoad) {
                dispatchTabLoad(index, focusContent = focusTarget)
            }
        }
    }

    private fun exitToHomeRoot(focusGrid: Boolean = true) {
        resetSearchQuerySilently()
        val lastId = activePlaylist?.id ?: stalkerController.activePortal?.id ?: lastSelectedPlaylistId
        clearHomeFavoriteSessionState()
        navTabHome.isSelected = true
        navTabFavorites.isSelected = false
        navTabMatches.isSelected = false
        navTabSettings.isSelected = false
        updateMobileChromeForTab(TAB_HOME, animate = false)
        updateMobileTabVisuals(TAB_HOME, animateSelection = true)
        loadPlaylists(
            focusGrid = focusGrid,
            restorePlaylistId = lastId,
            restorePosition = lastSelectedPlaylistPos
        )
    }

    private fun openStalkerPortalFromHome(portal: StalkerPortal, preserveSearch: Boolean = false) {
        if (!preserveSearch) {
            resetSearchQuerySilently()
        }
        homeMode = HomeMode.STALKER
        browseLevel = 0
        showingCachedFavoriteCategory = null
        returnToFavoritesOnBack = false
        lastSelectedPlaylistId = portal.id
        val pos = homeSourceAdapter.findPositionBySourceId(portal.id)
        if (pos >= 0) {
            lastSelectedPlaylistPos = pos
        }
        rvPlaylists.visibility = View.GONE
        rvCategories.visibility = View.GONE
        rvChannels.visibility = View.GONE
        layoutPlaylistEmpty.visibility = View.GONE
        rvStalker.visibility = View.VISIBLE
        stalkerController.openPortal(portal)
    }

    // ==========================================
    // UNIFIED HOME (M3U PLAYLISTS + STALKER PORTALS)
    // ==========================================
    private fun loadPlaylists(
        focusGrid: Boolean = false,
        restorePlaylistId: String? = null,
        restorePosition: Int = RecyclerView.NO_POSITION
    ) {
        openCategoryJob?.cancel()
        openFavoriteJob?.cancel()
        displayCachedFavJob?.cancel()
        pagingJob?.cancel()
        countJob?.cancel()
        homeMode = HomeMode.ROOT
        browseLevel = 0
        returnToFavoritesOnBack = false
        showingCachedFavoriteCategory = null
        activePlaylist = null
        activeCategory = null
        stalkerController.resetToRoot()
        val hasCachedSources = !cachedPlaylists.isNullOrEmpty() || !cachedPortals.isNullOrEmpty() || unfilteredHomeSources.isNotEmpty()
        if (focusGrid && (hasCachedSources || restorePlaylistId != null || restorePosition != RecyclerView.NO_POSITION)) {
            beginContentFocusLock(contentFlipper)
        }
        setChannelsAdapter(channelAdapter)
        updateContentTopBar()

        lifecycleScope.launch {
            val (playlists, portals, favCats) = withContext(Dispatchers.IO) {
                val pList = cachedPlaylists ?: db.getPlaylists().also { cachedPlaylists = it }
                val sList = cachedPortals ?: db.getStalkerPortals().also { cachedPortals = it }
                val fList = cachedFavoriteCategories ?: db.getFavoriteCategories()
                Triple(pList, sList, fList)
            }
            if (cachedFavoriteCategories == null) {
                cachedFavoriteCategories = favCats
            }
            val combined = ArrayList<HomeSourceItem>(playlists.size + portals.size).apply {
                playlists.forEach { add(HomeSourceItem.M3uItem(it)) }
                portals.forEach { add(HomeSourceItem.StalkerItem(it)) }
            }
            homeSourcesVersion++
            unfilteredHomeSources = combined
            lastRenderedHomeKey = null
            applyHomeSourcesFilter(
                focusGrid = focusGrid,
                restorePlaylistId = restorePlaylistId,
                restorePosition = restorePosition
            )
        }
    }

    private fun applyHomeSourcesFilter(
        focusGrid: Boolean = false,
        restorePlaylistId: String? = null,
        restorePosition: Int = RecyclerView.NO_POSITION
    ) {
        if (currentTab != TAB_HOME || homeMode != HomeMode.ROOT || browseLevel != 0) {
            endContentFocusLock()
            return
        }
        setSkeletonVisible(TAB_HOME, false)
        val query = currentSearchQuery.trim()
        val homeKey = "$homeSourcesVersion|$query"
        val alreadyRendered = lastRenderedHomeKey == homeKey &&
            (rvPlaylists.visibility == View.VISIBLE || layoutPlaylistEmpty.visibility == View.VISIBLE)
        if (alreadyRendered && restorePlaylistId == null && restorePosition == RecyclerView.NO_POSITION) {
            if (focusGrid && rvPlaylists.visibility == View.VISIBLE) {
                rvPlaylists.requestFocus()
            }
            endContentFocusLock()
            return
        }
        lastRenderedHomeKey = homeKey
        val visible = if (query.isEmpty()) {
            unfilteredHomeSources
        } else {
            SearchMatcher.filterAndRank(unfilteredHomeSources, query) { item ->
                when (item) {
                    is HomeSourceItem.M3uItem -> item.playlist.name
                    is HomeSourceItem.StalkerItem -> item.portal.name
                }
            }
        }

        if (visible.isEmpty()) {
            homeSourceAdapter.submitList(emptyList())
            layoutPlaylistEmpty.visibility = View.VISIBLE
            if (unfilteredHomeSources.isEmpty() || query.isEmpty()) {
                tvPlaylistEmpty.text = getString(R.string.empty_home_title)
                tvPlaylistEmptySub.visibility = View.VISIBLE
                tvPlaylistEmptySub.text = getString(R.string.empty_home_sub)
            } else {
                tvPlaylistEmpty.text = getString(R.string.empty_search)
                tvPlaylistEmptySub.visibility = View.GONE
            }
            rvPlaylists.visibility = View.GONE
            ZenMotion.animateEmptyStateFadeIn(layoutPlaylistEmpty)
            endContentFocusLock()
            if (focusGrid && (currentFocus == null || currentFocus === contentFlipper || (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible))) {
                deactivateSearchCursor()
                navTabHome.requestFocus()
            }
        } else {
            layoutPlaylistEmpty.visibility = View.GONE
            rvPlaylists.visibility = View.VISIBLE
            homeSourceAdapter.submitList(visible) {
                val targetPos = when {
                    query.isEmpty() && restorePlaylistId != null -> {
                        val byId = homeSourceAdapter.findPositionBySourceId(restorePlaylistId)
                        if (byId >= 0) byId else restorePosition
                    }
                    query.isEmpty() -> restorePosition
                    else -> RecyclerView.NO_POSITION
                }
                if (currentTab != TAB_HOME || homeMode != HomeMode.ROOT || browseLevel != 0) {
                    endContentFocusLock()
                    return@submitList
                }
                if (targetPos in visible.indices) {
                    scrollToPositionAndFocus(rvPlaylists, targetPos)
                } else if (focusGrid) {
                    if (query.isNotEmpty()) rvPlaylists.scrollToPosition(0)
                    if (rvPlaylists.childCount > 0) {
                        rvPlaylists.requestFocus()
                        endContentFocusLock()
                    } else {
                        if (currentFocus == null || (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible)) {
                            navTabHome.requestFocus()
                        }
                        rvPlaylists.post {
                            if (!isFinishing && !isDestroyed &&
                                currentTab == TAB_HOME &&
                                homeMode == HomeMode.ROOT &&
                                browseLevel == 0 &&
                                rvPlaylists.visibility == View.VISIBLE &&
                                homeSourceAdapter.itemCount > 0 &&
                                !etSearchQuery.isCursorVisible
                            ) {
                                rvPlaylists.requestFocus()
                            }
                            endContentFocusLock()
                        }
                    }
                } else {
                    if (query.isEmpty()) {
                        restoreTabScrollPositionOnly(TAB_HOME)
                    }
                    endContentFocusLock()
                }
            }
        }
        rvCategories.visibility = View.GONE
        rvChannels.visibility = View.GONE
        rvStalker.visibility = View.GONE
        updateContentTopBar()
    }

    private fun openPlaylist(
        playlist: Playlist,
        restoreCategoryPos: Int = RecyclerView.NO_POSITION,
        restoreCategoryName: String? = null,
        preserveSearch: Boolean = false,
        animateOpen: Boolean = true
    ) {
        if (!preserveSearch) {
            resetSearchQuerySilently()
        }
        pagingJob?.cancel()
        openCategoryJob?.cancel()
        displayCachedFavJob?.cancel()
        val playlistReqGen = ++m3uPlaylistLoadGen
        m3uChannelLoadGen++
        homeMode = HomeMode.M3U
        stalkerController.resetToRoot()
        showingCachedFavoriteCategory = null
        returnToFavoritesOnBack = false
        lastSelectedPlaylistId = playlist.id
        val plPos = homeSourceAdapter.findPositionBySourceId(playlist.id)
        if (plPos >= 0) {
            lastSelectedPlaylistPos = plPos
        }
        activePlaylist = playlist
        browseLevel = 1
        activeCategory = null
        channelAdapter.clearOverrides()
        m3uChannelLoadPendingEmit = true
        channelAdapter.submitData(lifecycle, androidx.paging.PagingData.empty())
        beginContentFocusLock(contentFlipper)

        val targetCatName = restoreCategoryName ?: lastCategoryNameByPlaylist[playlist.id]
        val targetCatPos = if (restoreCategoryPos >= 0) {
            restoreCategoryPos
        } else {
            lastCategoryPosByPlaylist[playlist.id] ?: RecyclerView.NO_POSITION
        }

        lifecycleScope.launch {
            val allLabel = getString(R.string.category_all)
            val memCached = cachedCategoriesByPlaylist.get(playlist.id)

            if (memCached == null) {
                val (categories, favCatIds, hasCached) = withContext(Dispatchers.IO) {
                    Triple(
                        db.getCategories(playlist.id),
                        db.getFavoriteCategoryIds(playlist.id),
                        db.hasCachedPlaylist(playlist.id)
                    )
                }
                if (playlistReqGen != m3uPlaylistLoadGen || isFinishing || isDestroyed ||
                    browseLevel != 1 || activePlaylist?.id != playlist.id
                ) {
                    return@launch
                }

                // If Android cleared app cache on critical storage while URL playlist exists, rebuild cache once
                if (!hasCached && playlist.channelCount > 0 && playlist.sourceType == "URL" &&
                    rebuiltEmptyUrlPlaylistIds.add(playlist.id)
                ) {
                    importPlaylistFromUrl(playlist.name, playlist.sourcePath, existingPlaylistId = playlist.id)
                    return@launch
                }

                val combinedCategories = ArrayList<CategorySummary>(categories.size + 1).apply {
                    val allId = db.buildFavoriteCategoryId(playlist.id, allLabel, isAllChannels = true)
                    add(CategorySummary(allLabel, playlist.channelCount, isFavorite = favCatIds.contains(allId)))
                    for (cat in categories) {
                        val catId = db.buildFavoriteCategoryId(playlist.id, cat.name, isAllChannels = false)
                        add(cat.copy(isFavorite = favCatIds.contains(catId)))
                    }
                }
                cachedCategoriesByPlaylist.put(playlist.id, combinedCategories)
            }

            if (playlistReqGen != m3uPlaylistLoadGen || isFinishing || isDestroyed ||
                browseLevel != 1 || activePlaylist?.id != playlist.id
            ) {
                return@launch
            }
            applyM3uCategoriesFilter(
                focusGrid = true,
                restoreCategoryPos = targetCatPos,
                restoreCategoryName = targetCatName
            )
            if (animateOpen) {
                val isTvNow = MobileScreenHelper.isTelevisionDevice(this@MainActivity)
                ZenMotion.animateDrillWhenReady(rvCategories, isTvNow, forward = true)
            } else {
                cancelActiveGridAnimationsForReturn()
            }
        }
    }

    private fun applyM3uCategoriesFilter(
        focusGrid: Boolean = true,
        restoreCategoryPos: Int = RecyclerView.NO_POSITION,
        restoreCategoryName: String? = null
    ) {
        val playlist = activePlaylist ?: return
        if (currentTab != TAB_HOME || homeMode != HomeMode.M3U || browseLevel != 1) return
        val fullCategories = cachedCategoriesByPlaylist.get(playlist.id) ?: return

        val query = currentSearchQuery.trim()
        val visibleCategories = if (query.isEmpty()) {
            fullCategories
        } else {
            SearchMatcher.filterAndRank(fullCategories, query) { it.name }
        }

        rvPlaylists.visibility = View.GONE
        rvChannels.visibility = View.GONE
        rvStalker.visibility = View.GONE

        (rvCategories.layoutManager as? GridLayoutManager)?.spanSizeLookup?.invalidateSpanIndexCache()
        if (visibleCategories.isEmpty()) {
            rvCategories.visibility = View.GONE
            categoryAdapter.submitList(emptyList())
            layoutPlaylistEmpty.visibility = View.VISIBLE
            tvPlaylistEmpty.text = if (query.isNotEmpty()) getString(R.string.empty_search) else getString(R.string.empty_channels)
            tvPlaylistEmptySub.visibility = View.GONE
            ZenMotion.animateEmptyStateFadeIn(layoutPlaylistEmpty)
        } else {
            layoutPlaylistEmpty.visibility = View.GONE
            rvCategories.visibility = View.VISIBLE
            categoryAdapter.submitList(visibleCategories) {
                val resolvedPos = if (query.isEmpty()) {
                    when {
                        restoreCategoryName != null -> {
                            val byName = categoryAdapter.findPositionByCategoryName(restoreCategoryName)
                            if (byName >= 0) byName else restoreCategoryPos
                        }
                        else -> restoreCategoryPos
                    }
                } else {
                    RecyclerView.NO_POSITION
                }
                if (resolvedPos in visibleCategories.indices && (resolvedPos > 0 || (query.isEmpty() && restoreCategoryName != null))) {
                    scrollToPositionAndFocus(rvCategories, resolvedPos)
                } else if (focusGrid) {
                    rvCategories.scrollToPosition(0)
                    rvCategories.requestFocus()
                    endContentFocusLock()
                }
            }
        }
        updateContentTopBar()
        if (tvBreadcrumbBadge.visibility != View.GONE) {
            tvBreadcrumbBadge.visibility = View.GONE
        }
    }

    private fun openCategory(categoryName: String, knownCount: Int? = null) {
        val playlist = activePlaylist
        val catPos = categoryAdapter.findPositionByCategoryName(categoryName)
        lastSelectedCategoryName = categoryName
        if (catPos >= 0) {
            lastSelectedCategoryPos = catPos
            playlist?.id?.let { pId -> lastCategoryPosByPlaylist[pId] = catPos }
        }
        playlist?.id?.let { pId -> lastCategoryNameByPlaylist[pId] = categoryName }

        resetSearchQuerySilently()

        val isAll = categoryName == getString(R.string.category_all)
        openCategoryJob?.cancel()
        beginContentFocusLock(contentFlipper)

        val enterNormalCategory = {
            showingCachedFavoriteCategory = null
            returnToFavoritesOnBack = false
            browseLevel = 2
            activeCategory = if (isAll) null else categoryName
            setChannelsAdapter(channelAdapter)
            rvCategories.visibility = View.GONE
            rvChannels.visibility = View.VISIBLE
            layoutPlaylistEmpty.visibility = View.GONE

            updateContentTopBar()
            loadChannelsForActiveSelection(focusGrid = true, knownTotalCount = knownCount)
            val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
            ZenMotion.animateDrillWhenReady(rvChannels, isTvNow, forward = true)
        }

        // Always open the original M3U playlist category inside Home so edits made to
        // Favorite Categories (removals, moves, renames, additions) never alter the playlist itself.
        enterNormalCategory()
    }

    private fun loadChannelsForActiveSelection(
        focusGrid: Boolean = true,
        knownTotalCount: Int? = null,
        restoreScrollPosition: Int = RecyclerView.NO_POSITION,
        restoreChannelId: String? = null,
        restoreSortOrder: Long = 0L
    ) {
        val cachedFav = showingCachedFavoriteCategory
        if (cachedFav != null) {
            displayCachedM3uFavoriteCategory(cachedFav, focusGrid = focusGrid)
            return
        }
        val playlist = activePlaylist ?: return
        val cat = activeCategory
        val query = currentSearchQuery.ifBlank { null }

        setChannelsAdapter(channelAdapter)
        pagingJob?.cancel()
        countJob?.cancel()
        displayCachedFavJob?.cancel()
        val channelReqGen = ++m3uChannelLoadGen
        val targetPlaylistId = playlist.id
        channelAdapter.clearOverrides()
        // Immediately clear stale rows from any previous playlist or category before loading new data
        m3uChannelLoadPendingEmit = true
        channelAdapter.submitData(lifecycle, androidx.paging.PagingData.empty())
        pendingChannelFocusPos = when {
            restoreScrollPosition >= 0 -> restoreScrollPosition
            focusGrid && restoreChannelId == null -> 0
            else -> RecyclerView.NO_POSITION
        }
        pendingChannelFocusId = restoreChannelId
        val initialAnchorOrder = if (restoreSortOrder > 0L) (restoreSortOrder - 15L).coerceAtLeast(0L) else 0L
        if (initialAnchorOrder == 0L) {
            rvChannels.scrollToPosition(if (restoreScrollPosition >= 0) restoreScrollPosition else 0)
        }

        if (tvBreadcrumbBadge.visibility != View.GONE) {
            tvBreadcrumbBadge.visibility = View.GONE
        }

        pagingJob = lifecycleScope.launch {
            Pager(
                config = PagingConfig(
                    pageSize = 24,
                    prefetchDistance = 12,
                    enablePlaceholders = false,
                    initialLoadSize = 36,
                    maxSize = 96
                ),
                pagingSourceFactory = {
                    ChannelPagingSource(
                        db = db,
                        playlistId = targetPlaylistId,
                        category = cat,
                        searchQuery = query,
                        initialAnchorOrder = initialAnchorOrder
                    )
                }
            ).flow.collectLatest { pagingData ->
                if (channelReqGen != m3uChannelLoadGen ||
                    showingCachedFavoriteCategory != null ||
                    activePlaylist?.id != targetPlaylistId ||
                    activeCategory != cat
                ) {
                    return@collectLatest
                }
                m3uChannelLoadPendingEmit = false
                channelAdapter.submitData(pagingData)
            }
        }
        if (focusGrid) {
            // Keep focus calmly locked until the new PagingData delivers and resolves the target channel
            beginContentFocusLock(contentFlipper)
        }
    }

    private fun handleBackInsidePlaylists() {
        resetSearchQuerySilently()
        openCategoryJob?.cancel()
        beginContentFocusLock(contentFlipper)
        if (returnToFavoritesOnBack) {
            returnToFavoritesOnBack = false
            showingCachedFavoriteCategory = null
            setChannelsAdapter(channelAdapter)
            pagingJob?.cancel()
            m3uChannelLoadGen++
            browseLevel = 0
            activePlaylist = null
            activeCategory = null
            val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
            selectTab(TAB_FAVORITES, focusTarget = false, animateTabSlide = false, skipDispatchLoad = true)
            (rvFavorites.layoutManager as? GridLayoutManager)?.spanSizeLookup?.let {
                it.invalidateSpanIndexCache()
                it.invalidateSpanGroupIndexCache()
            }
            loadFavorites(
                focusGrid = true,
                restorePosition = lastSelectedFavPos,
                restoreChannelId = lastSelectedFavId
            )
            ZenMotion.animateDrillWhenReady(rvFavorites, isTvNow, forward = false)
            return
        }
        val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
        if (browseLevel == 2) {
            val prevCatName = activeCategory ?: lastSelectedCategoryName ?: getString(R.string.category_all)
            val prevCatPos = lastSelectedCategoryPos
            val playlist = activePlaylist
            showingCachedFavoriteCategory = null
            setChannelsAdapter(channelAdapter)
            pagingJob?.cancel()
            m3uChannelLoadGen++
            browseLevel = 1
            activeCategory = null
            val cachedCats = playlist?.id?.let { cachedCategoriesByPlaylist.get(it) }
            if (cachedCats != null && cachedCats.isNotEmpty()) {
                applyM3uCategoriesFilter(
                    focusGrid = true,
                    restoreCategoryPos = prevCatPos,
                    restoreCategoryName = prevCatName
                )
                ZenMotion.animateDrillWhenReady(rvCategories, isTvNow, forward = false)
            } else if (playlist != null) {
                openPlaylist(
                    playlist = playlist,
                    restoreCategoryPos = prevCatPos,
                    restoreCategoryName = prevCatName
                )
                ZenMotion.animateDrillWhenReady(rvCategories, isTvNow, forward = false)
            } else {
                loadPlaylists(
                    focusGrid = true,
                    restorePlaylistId = lastSelectedPlaylistId,
                    restorePosition = lastSelectedPlaylistPos
                )
                ZenMotion.animateDrillWhenReady(rvPlaylists, isTvNow, forward = false)
            }
        } else if (browseLevel == 1) {
            loadPlaylists(
                focusGrid = true,
                restorePlaylistId = activePlaylist?.id ?: lastSelectedPlaylistId,
                restorePosition = lastSelectedPlaylistPos
            )
            ZenMotion.animateDrillWhenReady(rvPlaylists, isTvNow, forward = false)
        }
    }

    private fun setPaddingIfChanged(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        if (view.paddingLeft != left ||
            view.paddingTop != top ||
            view.paddingRight != right ||
            view.paddingBottom != bottom
        ) {
            view.setPadding(left, top, right, bottom)
        }
    }

    private fun setMainTitleSizeSp(sizeSp: Float) {
        if (lastMainTitleSizeSp != sizeSp) {
            lastMainTitleSizeSp = sizeSp
            tvMainTitle.textSize = sizeSp
        }
    }

    private fun updateContentTopBar() {
        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val cfg = latestConfig ?: resources.configuration
        val screenWidthDp = MobileScreenHelper.getScreenWidthDp(this, cfg)
        val isPortrait = !isTv && MobileScreenHelper.isPortrait(this, cfg)

        val showHomeAddTop = currentTab == TAB_HOME &&
            homeMode == HomeMode.ROOT &&
            browseLevel == 0 &&
            stalkerController.level == 0
        if (isPortrait) {
            val searchExpandedNow = isMobileSearchExpanded || currentSearchQuery.isNotEmpty()
            val addTargetVis = if (showHomeAddTop && !searchExpandedNow) View.VISIBLE else View.GONE
            if (mobileSearchAnimator == null && btnAddPlaylist.visibility != addTargetVis) {
                btnAddPlaylist.visibility = addTargetVis
            }
            if (addTargetVis == View.VISIBLE) {
                btnAddPlaylist.alpha = 1f
                btnAddPlaylist.isClickable = true
            }
        } else {
            val addTargetVis = if (showHomeAddTop) View.VISIBLE else View.GONE
            if (btnAddPlaylist.visibility != addTargetVis) {
                btnAddPlaylist.visibility = addTargetVis
            }
        }
        val isRtlLayout = contentTopBar.layoutDirection == View.LAYOUT_DIRECTION_RTL ||
            cfg.layoutDirection == View.LAYOUT_DIRECTION_RTL
        fun bindSidebarEdge(view: View, sidebarTabId: Int) {
            if (isRtlLayout) {
                view.nextFocusRightId = sidebarTabId
                view.nextFocusLeftId = view.id
            } else {
                view.nextFocusLeftId = sidebarTabId
                view.nextFocusRightId = view.id
            }
        }
        if (showHomeAddTop) {
            val hasHomeSources = rvPlaylists.visibility == View.VISIBLE && homeSourceAdapter.itemCount > 0
            val floatingBottomRight = !isTv && !isPortrait && ::flHomeContainer.isInitialized &&
                btnAddPlaylist.parent === flHomeContainer
            if (floatingBottomRight) {
                btnAddPlaylist.nextFocusUpId = if (hasHomeSources) R.id.rv_playlists else R.id.btn_add_playlist
                btnAddPlaylist.nextFocusDownId = R.id.btn_add_playlist
            } else {
                btnAddPlaylist.nextFocusDownId = if (hasHomeSources) R.id.rv_playlists else R.id.btn_add_playlist
                btnAddPlaylist.nextFocusUpId = R.id.btn_add_playlist
            }
            bindSidebarEdge(btnAddPlaylist, R.id.nav_tab_home)
        }

        val showRefreshMatchesTop = false
        val refreshTargetVis = View.GONE
        if (btnRefreshMatches.visibility != refreshTargetVis) {
            btnRefreshMatches.visibility = refreshTargetVis
        }

        when (currentTab) {
            TAB_HOME -> {
                val atHomeRoot = homeMode == HomeMode.ROOT &&
                    browseLevel == 0 &&
                    stalkerController.level == 0
                val wantHomeTopBar = !atHomeRoot || isTv
                val targetTopBarVis = if (wantHomeTopBar) View.VISIBLE else View.GONE
                if (contentTopBar.visibility != targetTopBarVis) {
                    contentTopBar.visibility = targetTopBarVis
                }
                if (showHomeAddTop && !isTv && !isPortrait && ::flHomeContainer.isInitialized &&
                    btnAddPlaylist.parent === flHomeContainer
                ) {
                    btnAddPlaylist.bringToFront()
                }
                setMainTitleHeight(ViewGroup.LayoutParams.WRAP_CONTENT)
                if (homeMode == HomeMode.STALKER && stalkerController.level > 0) {
                    setPaddingIfChanged(contentTopBar, 0, 0, 0, dpToPx(4f))
                    if (llMainTitleGroup.visibility != View.VISIBLE) llMainTitleGroup.visibility = View.VISIBLE
                    setMainTitleSizeSp(if (!isTv && screenWidthDp < 480) 16f else 18f)
                    val title = stalkerController.getTopBarTitle()
                    if (title.isBlank()) {
                        if (tvMainTitle.visibility != View.GONE) tvMainTitle.visibility = View.GONE
                        if (!tvMainTitle.text.isNullOrEmpty()) tvMainTitle.text = ""
                    } else {
                        if (tvMainTitle.visibility != View.VISIBLE) tvMainTitle.visibility = View.VISIBLE
                        if (ArabicTypography.containsArabic(title)) {
                            ArabicTypography.setText(tvMainTitle, title, bold = true)
                        } else {
                            if (tvMainTitle.typeface !== unboundedRegular) tvMainTitle.typeface = unboundedRegular
                            if (tvMainTitle.text?.toString() != title) tvMainTitle.text = title
                        }
                    }
                    val crumb = stalkerController.getBreadcrumbLabel()
                    if (tvBreadcrumb.text?.toString() != crumb) tvBreadcrumb.text = crumb
                    if (btnPlaylistBack.visibility != View.VISIBLE) btnPlaylistBack.visibility = View.VISIBLE
                    bindSidebarEdge(
                        btnPlaylistBack,
                        if (isViewingFavoriteSession()) R.id.nav_tab_favorites else R.id.nav_tab_home
                    )
                    btnPlaylistBack.nextFocusUpId = R.id.btn_playlist_back
                    btnPlaylistBack.nextFocusDownId = R.id.rv_stalker
                } else {
                    when (browseLevel) {
                        0 -> {
                            setPaddingIfChanged(contentTopBar, 0, 0, 0, 0)
                            if (llMainTitleGroup.visibility != View.INVISIBLE) llMainTitleGroup.visibility = View.INVISIBLE
                            if (!tvMainTitle.text.isNullOrEmpty()) tvMainTitle.text = ""
                            if (btnPlaylistBack.visibility != View.GONE) btnPlaylistBack.visibility = View.GONE
                            if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
                        }
                        1 -> {
                            setPaddingIfChanged(contentTopBar, 0, 0, 0, dpToPx(4f))
                            if (llMainTitleGroup.visibility != View.VISIBLE) llMainTitleGroup.visibility = View.VISIBLE
                            if (tvMainTitle.visibility != View.VISIBLE) tvMainTitle.visibility = View.VISIBLE
                            setMainTitleSizeSp(if (!isTv && screenWidthDp < 480) 16f else 18f)
                            val pName = activePlaylist?.name ?: ""
                            if (ArabicTypography.containsArabic(pName)) {
                                ArabicTypography.setText(tvMainTitle, pName, bold = true)
                            } else {
                                if (tvMainTitle.typeface !== unboundedRegular) tvMainTitle.typeface = unboundedRegular
                                if (tvMainTitle.text?.toString() != pName) tvMainTitle.text = pName
                            }
                            val homeLabel = getString(R.string.nav_home)
                            if (tvBreadcrumb.text?.toString() != homeLabel) tvBreadcrumb.text = homeLabel
                            if (btnPlaylistBack.visibility != View.VISIBLE) btnPlaylistBack.visibility = View.VISIBLE
                            bindSidebarEdge(btnPlaylistBack, R.id.nav_tab_home)
                            btnPlaylistBack.nextFocusUpId = R.id.btn_playlist_back
                            btnPlaylistBack.nextFocusDownId = R.id.rv_categories
                            if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
                        }
                        2 -> {
                            setPaddingIfChanged(contentTopBar, 0, 0, 0, dpToPx(4f))
                            if (llMainTitleGroup.visibility != View.VISIBLE) llMainTitleGroup.visibility = View.VISIBLE
                            if (tvMainTitle.visibility != View.VISIBLE) tvMainTitle.visibility = View.VISIBLE
                            setMainTitleSizeSp(if (!isTv && screenWidthDp < 480) 16f else 18f)
                            val allLabel = getString(R.string.category_all)
                            val nextTitle = showingCachedFavoriteCategory?.effectiveName(allLabel)
                                ?: activeCategory
                                ?: allLabel
                            if (ArabicTypography.containsArabic(nextTitle)) {
                                ArabicTypography.setText(tvMainTitle, nextTitle, bold = true)
                            } else {
                                if (tvMainTitle.typeface !== unboundedRegular) tvMainTitle.typeface = unboundedRegular
                                if (tvMainTitle.text?.toString() != nextTitle) tvMainTitle.text = nextTitle
                            }
                            val nextCrumb = if (isViewingFavoriteSession()) {
                                getString(R.string.nav_favorites)
                            } else {
                                "Categories"
                            }
                            if (tvBreadcrumb.text?.toString() != nextCrumb) tvBreadcrumb.text = nextCrumb
                            if (btnPlaylistBack.visibility != View.VISIBLE) btnPlaylistBack.visibility = View.VISIBLE
                            if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
                            bindSidebarEdge(
                                btnPlaylistBack,
                                if (isViewingFavoriteSession()) R.id.nav_tab_favorites else R.id.nav_tab_home
                            )
                            btnPlaylistBack.nextFocusUpId = R.id.btn_playlist_back
                            btnPlaylistBack.nextFocusDownId = R.id.rv_channels
                        }
                    }
                }
            }
            TAB_FAVORITES -> {
                lastHeaderNavDepth = 0
                lastHeaderNavKey = null
                if (contentTopBar.visibility != View.GONE) contentTopBar.visibility = View.GONE
                setMainTitleHeight(ViewGroup.LayoutParams.WRAP_CONTENT)
                if (!tvMainTitle.text.isNullOrEmpty()) tvMainTitle.text = ""
                if (btnPlaylistBack.visibility != View.GONE) btnPlaylistBack.visibility = View.GONE
                if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
            }
            TAB_MATCHES -> {
                lastHeaderNavDepth = 0
                lastHeaderNavKey = null
                if (contentTopBar.visibility != View.GONE) contentTopBar.visibility = View.GONE
                setMainTitleHeight(ViewGroup.LayoutParams.WRAP_CONTENT)
                if (!tvMainTitle.text.isNullOrEmpty()) tvMainTitle.text = ""
                if (btnPlaylistBack.visibility != View.GONE) btnPlaylistBack.visibility = View.GONE
                if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
            }
            TAB_SETTINGS -> {
                lastHeaderNavDepth = 0
                lastHeaderNavKey = null
                if (contentTopBar.visibility != View.GONE) contentTopBar.visibility = View.GONE
                setMainTitleHeight(ViewGroup.LayoutParams.WRAP_CONTENT)
                if (!tvMainTitle.text.isNullOrEmpty()) tvMainTitle.text = ""
                if (btnPlaylistBack.visibility != View.GONE) btnPlaylistBack.visibility = View.GONE
                if (tvBreadcrumbBadge.visibility != View.GONE) tvBreadcrumbBadge.visibility = View.GONE
            }
        }
        // Subtle Apple directional sync between header title/back pill and list push/pop motion
        if (currentTab == TAB_HOME) {
            val curDepth = if (homeMode == HomeMode.STALKER) stalkerController.level else browseLevel
            val curTitle = tvMainTitle.text?.toString().orEmpty()
            val curKey = "${homeMode.name}:$curDepth:$curTitle"
            if (curDepth == 0) {
                lastHeaderNavDepth = 0
                lastHeaderNavKey = null
            } else if (!isRestoringUi && curKey != lastHeaderNavKey) {
                val prevDepth = lastHeaderNavDepth
                val isFirstReveal = prevDepth == 0
                val forward = curDepth >= prevDepth
                lastHeaderNavDepth = curDepth
                lastHeaderNavKey = curKey
                if (contentTopBar.visibility == View.VISIBLE) {
                    ZenMotion.animateHeaderTitleShift(tvMainTitle, forward = forward, isTv = isTv)
                    if (isFirstReveal && btnPlaylistBack.visibility == View.VISIBLE) {
                        ZenMotion.animateButtonPopIn(btnPlaylistBack)
                    }
                }
            }
        }
        val inStalkerSectionsNow = isInStalkerSectionsMenu()
        if (inStalkerSectionsNow != lastInStalkerSectionsMenu) {
            lastInStalkerSectionsMenu = inStalkerSectionsNow
            if (inStalkerSectionsNow && !isTv && isPortrait) {
                searchJob?.cancel()
                deactivateSearchCursor()
                if (etSearchQuery.hasFocus()) etSearchQuery.clearFocus()
                isMobileSearchExpanded = false
            }
            updateMobileChromeForTab(currentTab, animate = false)
        } else if (isTv || !isPortrait) {
            applyRailSearchAvailability(false)
        }
        updateContentViewportInsets()
    }

    private fun updateContentViewportInsets() {
        if (!::mainContentContainer.isInitialized || !::contentFlipper.isInitialized) return
        val isTv = MobileScreenHelper.isTelevisionDevice(this)
        val cfg = latestConfig ?: resources.configuration
        val isPortrait = !isTv && MobileScreenHelper.isPortrait(this, cfg)
        val isShortLandscape = !isTv && MobileScreenHelper.isShortLandscape(this, cfg)

        val topBarVisible = contentTopBar.visibility == View.VISIBLE
        // Keep content_flipper and main_content_container unclipped so horizontal enter/close tab
        // glides never razor-slice card edges at the side padding gutter. Individual mobile lists
        // (rvChannels/rvCategories/rvStalker) still clip vertically so scrolled rows never bleed behind headers.
        val allowChildBleed = isTv
        if (contentFlipper.clipChildren) {
            contentFlipper.clipChildren = false
        }
        if (contentFlipper.clipToPadding) {
            contentFlipper.clipToPadding = false
        }
        // Keep mainContentContainer unclipped so top-bar action squares and horizontal tab glides never clip;
        // mobile scrolled-off rows stay vertically clipped inside their own RecyclerView bounds.
        if (mainContentContainer.clipChildren) {
            mainContentContainer.clipChildren = false
        }
        if (mainContentContainer.clipToPadding) {
            mainContentContainer.clipToPadding = false
        }
        if (::rvPlaylists.isInitialized && rvPlaylists.clipChildren != !allowChildBleed) rvPlaylists.clipChildren = !allowChildBleed
        if (::rvCategories.isInitialized && rvCategories.clipChildren != !allowChildBleed) rvCategories.clipChildren = !allowChildBleed
        if (::rvChannels.isInitialized && rvChannels.clipChildren != !allowChildBleed) rvChannels.clipChildren = !allowChildBleed
        if (::rvStalker.isInitialized && rvStalker.clipChildren != !allowChildBleed) rvStalker.clipChildren = !allowChildBleed
        if (::rvFavorites.isInitialized && rvFavorites.clipChildren != !allowChildBleed) rvFavorites.clipChildren = !allowChildBleed
        if (::rvMatches.isInitialized && rvMatches.clipChildren != !allowChildBleed) rvMatches.clipChildren = !allowChildBleed
        if (::rvPlayers.isInitialized && rvPlayers.clipChildren != !allowChildBleed) rvPlayers.clipChildren = !allowChildBleed
        val sidePad = dpToPx(
            when {
                isTv -> 18f
                isPortrait -> 12f
                else -> 14f
            }
        )
        val portraitHeaderInsetPx = if (isPortrait) {
            dpToPx(64f)
        } else {
            0
        }
        val portraitDockInsetPx = if (isPortrait) {
            dpToPx(110f)
        } else {
            0
        }

        val topContainerPad = when {
            isPortrait && topBarVisible -> portraitHeaderInsetPx + dpToPx(4f)
            topBarVisible -> dpToPx(
                when {
                    isTv -> 14f
                    isShortLandscape -> 10f
                    else -> 12f
                }
            )
            else -> 0
        }
        setPaddingIfChanged(mainContentContainer, sidePad, topContainerPad, sidePad, 0)

        val targetFlipperMarginTop = if (topBarVisible) dpToPx(4f) else 0
        (contentFlipper.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.topMargin != targetFlipperMarginTop) {
                lp.topMargin = targetFlipperMarginTop
                contentFlipper.layoutParams = lp
            }
        }

        val rootEdgeTopPad = if (isPortrait) {
            portraitHeaderInsetPx
        } else {
            dpToPx(
                when {
                    isTv -> 14f
                    isShortLandscape -> 10f
                    else -> 12f
                }
            )
        }
        val subEdgeTopPad = if (isPortrait && topBarVisible) dpToPx(6f) else rootEdgeTopPad
        val bottomScrollPad = if (isPortrait) portraitDockInsetPx else dpToPx(16f)
        val landscapeHomeBottomPad = if (!isTv && !isPortrait) {
            dpToPx(if (isShortLandscape) 80f else 88f)
        } else {
            bottomScrollPad
        }

        if (::rvPlaylists.isInitialized) {
            setPaddingIfChanged(rvPlaylists, 0, rootEdgeTopPad, 0, landscapeHomeBottomPad)
        }
        if (::rvCategories.isInitialized) {
            setPaddingIfChanged(rvCategories, 0, subEdgeTopPad, 0, bottomScrollPad)
        }
        if (::rvChannels.isInitialized) {
            setPaddingIfChanged(rvChannels, 0, subEdgeTopPad, 0, bottomScrollPad)
        }
        if (::rvStalker.isInitialized) {
            setPaddingIfChanged(rvStalker, 0, subEdgeTopPad, 0, bottomScrollPad)
        }
        if (::rvFavorites.isInitialized) {
            if (isTv) {
                setPaddingIfChanged(
                    rvFavorites,
                    dpToPx(28f),
                    dpToPx(20f),
                    dpToPx(28f),
                    dpToPx(24f)
                )
            } else {
                setPaddingIfChanged(rvFavorites, 0, rootEdgeTopPad, 0, bottomScrollPad)
            }
        }
        if (::rvMatches.isInitialized) {
            setPaddingIfChanged(rvMatches, 0, rootEdgeTopPad, 0, bottomScrollPad)
        }
        if (::rvPlayers.isInitialized) {
            setPaddingIfChanged(rvPlayers, 0, rootEdgeTopPad, 0, bottomScrollPad)
        }
        if (::layoutHomeSkeleton.isInitialized) {
            setPaddingIfChanged(layoutHomeSkeleton, 0, subEdgeTopPad, 0, bottomScrollPad)
        }
        if (::layoutFavoritesSkeleton.isInitialized) {
            setPaddingIfChanged(layoutFavoritesSkeleton, 0, rootEdgeTopPad, 0, bottomScrollPad)
        }
        // Align empty states (and Matches spinning ball loader) at identical screen vertical center across Home, Favorites, and Matches
        val emptySidePad = dpToPx(24f)
        val tvHomeTopBarCompPx = if (!isPortrait && topBarVisible && currentTab == TAB_HOME) {
            val barH = contentTopBar.height.takeIf { it > 0 } ?: dpToPx(46f)
            topContainerPad + barH + targetFlipperMarginTop
        } else {
            0
        }
        val emptyTopPad = if (isPortrait) emptySidePad + portraitHeaderInsetPx else emptySidePad
        val emptySharedBottomPad = if (isPortrait) emptySidePad + portraitDockInsetPx else emptySidePad
        if (::layoutPlaylistEmpty.isInitialized) {
            setPaddingIfChanged(
                layoutPlaylistEmpty,
                emptySidePad,
                emptyTopPad,
                emptySidePad,
                emptySharedBottomPad + tvHomeTopBarCompPx
            )
        }
        if (::layoutFavoritesEmpty.isInitialized) {
            setPaddingIfChanged(layoutFavoritesEmpty, emptySidePad, emptyTopPad, emptySidePad, emptySharedBottomPad)
        }
        if (::layoutMatchesEmpty.isInitialized) {
            setPaddingIfChanged(layoutMatchesEmpty, emptySidePad, emptyTopPad, emptySidePad, emptySharedBottomPad)
        }
        if (::layoutMatchesSkeleton.isInitialized) {
            setPaddingIfChanged(layoutMatchesSkeleton, emptySidePad, emptyTopPad, emptySidePad, emptySharedBottomPad)
        }
    }

    private fun setMainTitleHeight(heightPx: Int) {
        val lp = tvMainTitle.layoutParams ?: return
        if (lp.height != heightPx) {
            lp.height = heightPx
            tvMainTitle.layoutParams = lp
        }
    }

    private fun deletePlaylist(playlist: Playlist) {
        val itemId = "m3u:${playlist.id}"
        if (!deletingSourceIds.add(itemId)) return
        val currentList = homeSourceAdapter.currentList
        val removedIdx = homeSourceAdapter.findPositionBySourceId(itemId)
        val hadFocus = rvPlaylists.hasFocus()
        val remainingCount = (currentList.size - 1).coerceAtLeast(0)
        val nextFocusPos = if (remainingCount > 0) {
            (if (removedIdx >= 0) removedIdx else 0).coerceAtMost(remainingCount - 1)
        } else {
            RecyclerView.NO_POSITION
        }

        // Remove in-place immediately so DiffUtil emits a single removal event and
        // ZenLightweightMoveItemAnimator smoothly fades the card and slides remaining cards.
        unfilteredHomeSources = unfilteredHomeSources.filterNot { it.itemId == itemId }
        homeSourcesVersion++
        cachedPlaylists = cachedPlaylists?.filterNot { it.id == playlist.id }
        cachedCategoriesByPlaylist.remove(playlist.id)
        invalidateFavoriteMemoryCaches()
        if (currentTab == TAB_HOME && homeMode == HomeMode.ROOT && browseLevel == 0) {
            applyHomeSourcesFilter(
                focusGrid = hadFocus,
                restorePosition = nextFocusPos
            )
            if (remainingCount == 0 && hadFocus && btnAddPlaylist.visibility == View.VISIBLE) {
                btnAddPlaylist.requestFocus()
            }
        }

        lifecycleScope.launch {
            try {
                // Let the remove + smooth reposition animation finish before hitting SQLite / disk cache.
                kotlinx.coroutines.delay(420L)
                val removedLogos = withContext(Dispatchers.IO) {
                    db.deletePlaylist(playlist.id)
                }
                withContext(Dispatchers.IO) {
                    val loader = TvImageLoader.get(this@MainActivity)
                    for (logo in removedLogos) {
                        if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                            loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                        }
                    }
                }
                cachedPlaylists = null
                invalidateFavoriteMemoryCaches()
            } finally {
                deletingSourceIds.remove(itemId)
            }
        }
    }

    private fun deleteStalkerPortalAnimated(portal: StalkerPortal) {
        val itemId = "stalker:${portal.id}"
        if (!deletingSourceIds.add(itemId)) return
        val currentList = homeSourceAdapter.currentList
        val removedIdx = homeSourceAdapter.findPositionBySourceId(itemId)
        val hadFocus = rvPlaylists.hasFocus()
        val remainingCount = (currentList.size - 1).coerceAtLeast(0)
        val nextFocusPos = if (remainingCount > 0) {
            (if (removedIdx >= 0) removedIdx else 0).coerceAtMost(remainingCount - 1)
        } else {
            RecyclerView.NO_POSITION
        }

        // Remove in-place immediately for smooth fade+scale exit + spring slide of remaining portals/playlists
        unfilteredHomeSources = unfilteredHomeSources.filterNot { it.itemId == itemId }
        homeSourcesVersion++
        cachedPortals = cachedPortals?.filterNot { it.id == portal.id }
        invalidateFavoriteMemoryCaches()
        if (currentTab == TAB_HOME && homeMode == HomeMode.ROOT && browseLevel == 0) {
            applyHomeSourcesFilter(
                focusGrid = hadFocus,
                restorePosition = nextFocusPos
            )
            if (remainingCount == 0 && hadFocus && btnAddPlaylist.visibility == View.VISIBLE) {
                btnAddPlaylist.requestFocus()
            }
        }

        lifecycleScope.launch {
            // Defer portal DB deletion & logo eviction until after the 65ms+340ms move animation completes.
            kotlinx.coroutines.delay(420L)
            stalkerController.deletePortalPublic(portal) {
                cachedPortals = null
                deletingSourceIds.remove(itemId)
            }
        }
    }

    private fun showStalkerPortalOptionsMenu(portal: StalkerPortal) {
        stalkerController.showPortalOptionsMenuPublic(
            portal = portal,
            onDeleteOverride = { deleteStalkerPortalAnimated(portal) }
        )
    }

    private fun showM3uPlaylistOptionsMenu(playlist: Playlist) {
        if (isFinishing || isDestroyed) return
        com.example.ui.dialog.SourceMenuDialogs.showM3uPlaylistOptionsMenu(
            activity = this,
            playlist = playlist,
            onRename = { showRenamePlaylistDialog(playlist) },
            onDelete = { deletePlaylist(playlist) }
        )
    }

    private fun showRenamePlaylistDialog(playlist: Playlist) {
        if (isFinishing || isDestroyed) return
        com.example.ui.FavoriteMenuDialogs.showRenameDialog(
            activity = this,
            dialogTitle = getString(R.string.playlist_rename_dialog_title),
            inputLabel = getString(R.string.playlist_rename_input_label),
            currentName = playlist.name
        ) { newName ->
            lifecycleScope.launch {
                val finalName = withContext(Dispatchers.IO) {
                    db.renamePlaylist(playlist.id, newName)
                }
                cachedPlaylists = null
                invalidateFavoriteMemoryCaches()
                loadPlaylists(focusGrid = true, restorePlaylistId = playlist.id)
                if (finalName.isNotBlank() && finalName != newName.trim()) {
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        com.example.ui.util.ArabicTypography.formatLatin(
                            this@MainActivity,
                            R.string.source_renamed_unique_toast,
                            finalName
                        )
                    )
                }
            }
        }
    }

    // ==========================================
    // IMPORT PLAYLIST (URL / FILE / .ZEN BULK)
    // ==========================================
    private fun importPlaylistFromUrl(
        name: String,
        url: String,
        existingPlaylistId: String? = null
    ) {
        val cleanUrl = com.example.data.parser.ZenFileParser.sanitizeUrl(url)
        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val playlist = withContext(Dispatchers.IO) {
                    val executeImport: (String) -> Playlist? = { userAgent ->
                        val request = Request.Builder()
                            .url(cleanUrl)
                            .header("User-Agent", userAgent)
                            .header("Connection", "keep-alive")
                            .build()
                        com.example.data.network.NetworkClients.downloadClient.newCall(request).execute().use { response ->
                            if ((response.code == 403 || response.code == 406) && userAgent != "VLC/3.0.20 LibVLC/3.0.20") {
                                return@use null
                            }
                            if (!response.isSuccessful) {
                                throw Exception("HTTP ${response.code}")
                            }
                            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
                            if (contentType.contains("text/html") || contentType.contains("application/json")) {
                                throw Exception("Link returned an error page instead of an M3U playlist")
                            }
                            val body = response.body ?: throw Exception("Empty response body")
                            val newId = existingPlaylistId ?: UUID.randomUUID().toString()
                            java.io.BufferedInputStream(body.byteStream(), 512 * 1024).use { stream ->
                                db.insertPlaylistStreaming(
                                    playlistId = newId,
                                    name = name,
                                    sourceType = "URL",
                                    sourcePath = cleanUrl,
                                    inputStream = stream
                                )
                            }
                        }
                    }
                    executeImport("ZenTV/1.0 (Android TV)")
                        ?: executeImport("VLC/3.0.20 LibVLC/3.0.20")
                        ?: throw Exception("HTTP 403")
                }
                if (playlist.channelCount > 0) {
                    rebuiltEmptyUrlPlaylistIds.remove(playlist.id)
                }
                cachedPlaylists = null
                cachedCategoriesByPlaylist.remove(playlist.id)
                progressLoading.visibility = View.GONE
                openPlaylist(playlist)
            } catch (e: Exception) {
                Log.w("ZenTV", "URL playlist import failed: ${e.message}")
                progressLoading.visibility = View.GONE
                com.example.ui.util.ZenToast.show(
                    this@MainActivity,
                    e.message?.takeIf { it.isNotBlank() } ?: "Failed to add playlist URL",
                    com.example.ui.util.ZenToast.LENGTH_LONG
                )
            }
        }
    }

    private fun importPlaylistFromFile(name: String, file: File, autoOpen: Boolean) {
        if (com.example.data.parser.ZenFileParser.isZenFileName(file.name)) {
            importZenFile(file)
            return
        }
        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val playlist = withContext(Dispatchers.IO) {
                    val newId = UUID.randomUUID().toString()
                    java.io.BufferedInputStream(FileInputStream(file), 512 * 1024).use { stream ->
                        db.insertPlaylistStreaming(
                            playlistId = newId,
                            name = name,
                            sourceType = "FILE",
                            sourcePath = file.name,
                            inputStream = stream
                        )
                    }
                }
                cachedPlaylists = null
                cachedCategoriesByPlaylist.remove(playlist.id)
                progressLoading.visibility = View.GONE
                if (autoOpen) {
                    openPlaylist(playlist)
                } else {
                    loadPlaylists()
                }
            } catch (e: Exception) {
                Log.w("ZenTV", "File playlist import failed: ${e.message}")
                progressLoading.visibility = View.GONE
            }
        }
    }

    private fun importZenFile(file: File) {
        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val parseResult = withContext(Dispatchers.IO) {
                runCatching {
                    FileInputStream(file).use { stream ->
                        com.example.data.parser.ZenFileParser.parseStream(stream)
                    }
                }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            progressLoading.visibility = View.GONE
            if (parseResult == null) {
                com.example.ui.util.ZenToast.show(
                    this@MainActivity,
                    getString(R.string.zen_import_failed_toast),
                    com.example.ui.util.ZenToast.LENGTH_LONG
                )
                return@launch
            }
            runZenBulkImport(parseResult)
        }
    }

    private fun importZenFromUrl(url: String) {
        val cleanUrl = com.example.data.parser.ZenFileParser.sanitizeUrl(url)
        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val parseResult = withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder()
                        .url(cleanUrl)
                        .header("User-Agent", "ZenTV/1.0 (Android TV)")
                        .header("Connection", "keep-alive")
                        .build()
                    com.example.data.network.NetworkClients.bulkImportClient.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        val body = resp.body ?: return@runCatching null
                        body.byteStream().use { stream ->
                            com.example.data.parser.ZenFileParser.parseStream(stream)
                        }
                    }
                }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            progressLoading.visibility = View.GONE
            if (parseResult == null) {
                com.example.ui.util.ZenToast.show(
                    this@MainActivity,
                    getString(R.string.zen_import_failed_toast),
                    com.example.ui.util.ZenToast.LENGTH_LONG
                )
                return@launch
            }
            runZenBulkImport(parseResult)
        }
    }

    private fun runZenBulkImport(parseResult: com.example.data.parser.ZenParseResult) {
        if (isFinishing || isDestroyed) return
        if (parseResult.entries.isEmpty()) {
            com.example.ui.util.ZenToast.show(
                this,
                getString(R.string.zen_import_empty_toast),
                com.example.ui.util.ZenToast.LENGTH_LONG
            )
            return
        }

        val total = parseResult.entries.size
        val dialog = android.app.Dialog(this, R.style.Theme_ZenTV_Dialog)
        val view = layoutInflater.inflate(R.layout.dialog_zen_import_progress, null)
        dialog.setContentView(view)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val tvStatus = view.findViewById<TextView>(R.id.tv_zen_import_status)
        val pb = view.findViewById<android.widget.ProgressBar>(R.id.pb_zen_import)
        val tvCounts = view.findViewById<TextView>(R.id.tv_zen_import_counts)
        val tvProgress = view.findViewById<TextView>(R.id.tv_zen_import_progress)
        val btnCancel = view.findViewById<android.widget.Button>(R.id.btn_zen_import_cancel)

        pb.max = total
        pb.progress = 0
        tvProgress.text = com.example.ui.util.ArabicTypography.formatLatin(
            this,
            R.string.zen_import_progress,
            0,
            total
        )
        tvCounts.text = com.example.ui.util.ArabicTypography.formatLatin(
            this,
            R.string.zen_import_counts,
            0,
            0,
            0
        )

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)

        val unregisterOrientation = com.example.ui.dialog.ZenDialogSpec.registerActiveDialog(dialog) { newConfig ->
            dialog.window?.let { win ->
                val spec = com.example.ui.dialog.ZenDialogSpec.of(this, newConfig)
                val targetW = com.example.ui.dialog.ZenDialogSpec.computeDialogWidthPx(this, minOf(spec.maxWidthDp, 460f), newConfig)
                win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        dialog.setOnDismissListener { unregisterOrientation() }

        dialog.show()
        com.example.ui.util.ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { win ->
            val spec = com.example.ui.dialog.ZenDialogSpec.of(this)
            val targetW = com.example.ui.dialog.ZenDialogSpec.computeDialogWidthPx(this, minOf(spec.maxWidthDp, 460f))
            win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnCancel.post { btnCancel.requestFocus() }

        val lastUiUpdateMs = java.util.concurrent.atomic.AtomicLong(0L)
        var importJob: kotlinx.coroutines.Job? = null
        btnCancel.setOnClickListener {
            btnCancel.isEnabled = false
            importJob?.cancel()
        }

        importJob = lifecycleScope.launch {
            val summary = try {
                com.example.data.importer.ZenBulkImporter.importAll(
                    parseResult = parseResult,
                    db = db,
                    cacheDir = cacheDir,
                    isLowRamDevice = isLowRamDevice,
                    onProgress = { progress ->
                        val now = android.os.SystemClock.uptimeMillis()
                        val prev = lastUiUpdateMs.get()
                        if (progress.completed >= progress.total || now - prev >= 100L) {
                            if (lastUiUpdateMs.compareAndSet(prev, now)) {
                                runOnUiThread {
                                    if (!dialog.isShowing || isFinishing || isDestroyed) return@runOnUiThread
                                    pb.progress = progress.completed
                                    tvStatus.text = progress.activeLabel
                                    tvProgress.text = com.example.ui.util.ArabicTypography.formatLatin(
                                        this@MainActivity,
                                        R.string.zen_import_progress,
                                        progress.completed,
                                        progress.total
                                    )
                                    tvCounts.text = com.example.ui.util.ArabicTypography.formatLatin(
                                        this@MainActivity,
                                        R.string.zen_import_counts,
                                        progress.addedM3u,
                                        progress.addedStalker,
                                        progress.skipped
                                    )
                                }
                            }
                        }
                    }
                )
            } finally {
                if (!isFinishing && !isDestroyed && dialog.isShowing) {
                    runCatching { dialog.dismiss() }
                }
            }

            if (isFinishing || isDestroyed) return@launch
            cachedPlaylists = null
            cachedPortals = null
            if (::stalkerController.isInitialized) {
                stalkerController.invalidateMemoryCaches()
            }
            if (currentTab != TAB_HOME) {
                selectTab(TAB_HOME, focusTarget = true, animateTabSlide = false)
            }
            loadPlaylists(focusGrid = true)

            val toastMsg = when {
                summary.cancelled -> com.example.ui.util.ArabicTypography.formatLatin(
                    this@MainActivity,
                    R.string.zen_import_cancelled_toast,
                    summary.addedM3u,
                    summary.addedStalker
                )
                summary.skipped > 0 -> com.example.ui.util.ArabicTypography.formatLatin(
                    this@MainActivity,
                    R.string.zen_import_done_skipped_toast,
                    summary.addedM3u,
                    summary.addedStalker,
                    summary.skipped
                )
                else -> com.example.ui.util.ArabicTypography.formatLatin(
                    this@MainActivity,
                    R.string.zen_import_done_toast,
                    summary.addedM3u,
                    summary.addedStalker
                )
            }
            com.example.ui.util.ZenToast.show(
                this@MainActivity,
                toastMsg,
                com.example.ui.util.ZenToast.LENGTH_LONG
            )
        }
    }

    private sealed class ExternalImportResult {
        data class Imported(val playlist: Playlist) : ExternalImportResult()
        data class ZenParsed(val parseResult: com.example.data.parser.ZenParseResult) : ExternalImportResult()
        data class ForwardToPlayer(val displayName: String?) : ExternalImportResult()
        data object Empty : ExternalImportResult()
        data object ZenEmpty : ExternalImportResult()
        data object ReadFailed : ExternalImportResult()
        data object ZenReadFailed : ExternalImportResult()
    }

    private fun handleIncomingExternalIntent(incomingIntent: Intent) {
        val uri = incomingIntent.data ?: incomingIntent.dataString?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: return
        val forceImport = incomingIntent.getBooleanExtra(
            com.example.player.ExternalMediaIntentHelper.EXTRA_FORCE_IMPORT_PLAYLIST,
            false
        )
        val rawMime = incomingIntent.type?.takeIf { it.isNotBlank() }
            ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        val scheme = uri.scheme?.lowercase(java.util.Locale.US).orEmpty()

        if (scheme == "http" || scheme == "https") {
            val ext = com.example.player.ExternalMediaIntentHelper.extractExtension(uri.toString())
            if (com.example.player.ExternalMediaIntentHelper.isZenFileCandidate(uri, rawMime)) {
                importZenFromUrl(uri.toString())
            } else if (forceImport || ext == "m3u") {
                val name = com.example.data.model.SourceNameResolver.deriveDefaultPlaylistName(uri.toString())
                importPlaylistFromUrl(name, uri.toString())
            } else {
                val playIntent = Intent(this, PlayerActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    setDataAndType(uri, rawMime)
                    putExtra(com.example.player.ExternalMediaIntentHelper.EXTRA_FROM_EXTERNAL_INTENT, true)
                    if (!rawMime.isNullOrBlank()) {
                        putExtra(com.example.player.ExternalMediaIntentHelper.EXTRA_EXTERNAL_MIME_TYPE, rawMime)
                    }
                }
                runCatching { startActivity(playIntent) }
            }
            return
        }

        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val displayName = com.example.player.ExternalMediaIntentHelper.resolveDisplayName(this@MainActivity, uri)
                val isZen = com.example.player.ExternalMediaIntentHelper.isZenFileCandidate(uri, rawMime, displayName) ||
                    com.example.data.parser.ZenFileParser.isZenFileName(displayName)
                val playlistName = com.example.player.ExternalMediaIntentHelper.stripPlaylistExtension(displayName)
                val tempExt = if (isZen) "zen" else "m3u"
                val tempFile = File(cacheDir, "external_import_${System.nanoTime()}.$tempExt")
                try {
                    val input = com.example.player.ExternalMediaIntentHelper.openUriInputStream(this@MainActivity, uri)
                        ?: return@withContext if (isZen) ExternalImportResult.ZenReadFailed else ExternalImportResult.ReadFailed
                    input.use { src ->
                        java.io.BufferedOutputStream(java.io.FileOutputStream(tempFile), 64 * 1024).use { dst ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = src.read(buf)
                                if (read <= 0) break
                                dst.write(buf, 0, read)
                            }
                            dst.flush()
                        }
                    }

                    if (!tempFile.exists() || tempFile.length() == 0L) {
                        return@withContext if (isZen) ExternalImportResult.ZenEmpty else ExternalImportResult.Empty
                    }

                    if (isZen) {
                        val parsed = FileInputStream(tempFile).use { stream ->
                            com.example.data.parser.ZenFileParser.parseStream(stream)
                        }
                        return@withContext if (parsed.entries.isEmpty()) {
                            ExternalImportResult.ZenEmpty
                        } else {
                            ExternalImportResult.ZenParsed(parsed)
                        }
                    }

                    val headBytes = ByteArray(minOf(tempFile.length(), 32L * 1024L).toInt())
                    var headRead = 0
                    FileInputStream(tempFile).use { fis ->
                        while (headRead < headBytes.size) {
                            val r = fis.read(headBytes, headRead, headBytes.size - headRead)
                            if (r <= 0) break
                            headRead += r
                        }
                    }
                    val headText = String(headBytes, 0, headRead, Charsets.UTF_8).removePrefix("\uFEFF")
                    if (!forceImport && com.example.player.ExternalMediaIntentHelper.shouldPlayAsHlsManifest(headText)) {
                        return@withContext ExternalImportResult.ForwardToPlayer(displayName)
                    }

                    val newId = UUID.randomUUID().toString()
                    val playlist = java.io.BufferedInputStream(FileInputStream(tempFile), 512 * 1024).use { stream ->
                        db.insertPlaylistStreaming(
                            playlistId = newId,
                            name = playlistName,
                            sourceType = "FILE",
                            sourcePath = displayName ?: tempFile.name,
                            inputStream = stream
                        )
                    }
                    if (playlist.channelCount <= 0) {
                        db.deletePlaylist(playlist.id)
                        return@withContext ExternalImportResult.Empty
                    }
                    ExternalImportResult.Imported(playlist)
                } catch (e: Exception) {
                    Log.w("ZenTV", "External import failed: ${e.message}")
                    if (isZen) ExternalImportResult.ZenReadFailed else ExternalImportResult.ReadFailed
                } finally {
                    runCatching { if (tempFile.exists()) tempFile.delete() }
                }
            }

            if (isFinishing || isDestroyed) return@launch
            progressLoading.visibility = View.GONE
            when (result) {
                is ExternalImportResult.ZenParsed -> {
                    runZenBulkImport(result.parseResult)
                }
                ExternalImportResult.ZenEmpty -> {
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        getString(R.string.zen_import_empty_toast),
                        com.example.ui.util.ZenToast.LENGTH_LONG
                    )
                }
                ExternalImportResult.ZenReadFailed -> {
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        getString(R.string.zen_import_failed_toast),
                        com.example.ui.util.ZenToast.LENGTH_LONG
                    )
                }
                is ExternalImportResult.ForwardToPlayer -> {
                    val playIntent = Intent(this@MainActivity, PlayerActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        setDataAndType(uri, rawMime ?: "application/vnd.apple.mpegurl")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        putExtra(com.example.player.ExternalMediaIntentHelper.EXTRA_FROM_EXTERNAL_INTENT, true)
                        putExtra(
                            com.example.player.ExternalMediaIntentHelper.EXTRA_EXTERNAL_MIME_TYPE,
                            androidx.media3.common.MimeTypes.APPLICATION_M3U8
                        )
                        result.displayName?.let { putExtra(PlayerActivity.EXTRA_TITLE, it) }
                    }
                    runCatching { startActivity(playIntent) }
                }
                is ExternalImportResult.Imported -> {
                    val playlist = result.playlist
                    cachedPlaylists = null
                    cachedCategoriesByPlaylist.remove(playlist.id)
                    if (currentTab != TAB_HOME) {
                        selectTab(TAB_HOME, focusTarget = true, animateTabSlide = false)
                    }
                    openPlaylist(playlist)
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        com.example.ui.util.ArabicTypography.formatLatin(
                            this@MainActivity,
                            R.string.playlist_imported_toast,
                            playlist.name,
                            playlist.channelCount
                        ),
                        com.example.ui.util.ZenToast.LENGTH_LONG
                    )
                }
                ExternalImportResult.Empty -> {
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        getString(R.string.playlist_import_empty_toast),
                        com.example.ui.util.ZenToast.LENGTH_LONG
                    )
                }
                ExternalImportResult.ReadFailed -> {
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        getString(R.string.playlist_import_failed_toast),
                        com.example.ui.util.ZenToast.LENGTH_LONG
                    )
                }
            }
        }
    }

    // ==========================================
    // FAVORITES TAB & LONG CLICK TOGGLE
    // ==========================================
    private fun toggleCategoryFavorite(category: CategorySummary, position: Int) {
        val playlist = activePlaylist ?: return
        val isAll = category.name == getString(R.string.category_all)
        val favId = db.buildFavoriteCategoryId(
            playlistId = playlist.id,
            categoryName = if (isAll) "" else category.name,
            isAllChannels = isAll
        )
        if (!inFlightCategoryFavKeys.add(favId)) return

        lifecycleScope.launch {
            try {
                val (newState, oldLogos) = withContext(Dispatchers.IO) {
                    val cachedLogosBefore = db.getCachedCategoryLogoUrls(favId)
                    val toggled = db.toggleFavoriteCategory(
                        playlistId = playlist.id,
                        playlistName = playlist.name,
                        categoryName = if (isAll) "" else category.name,
                        isAllChannels = isAll,
                        channelCount = category.count
                    )
                    toggled to cachedLogosBefore
                }
                categoryAdapter.updateFavorite(position, newState)
                cachedCategoriesByPlaylist.get(playlist.id)?.let { existing ->
                    cachedCategoriesByPlaylist.put(
                        playlist.id,
                        existing.mapIndexed { idx, item ->
                            if (idx == position) item.copy(isFavorite = newState) else item
                        }
                    )
                }
                invalidateFavoriteMemoryCaches(favId)

                if (newState) {
                    cacheM3uFavoriteCategoryInBackground(
                        favCatId = favId,
                        playlistId = playlist.id,
                        categoryName = if (isAll) null else category.name
                    )
                } else {
                    m3uCategoryCacheJobs.remove(favId)?.cancel()
                    if (oldLogos.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            val loader = TvImageLoader.get(this@MainActivity)
                            for (logo in oldLogos) {
                                if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                                    loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                                }
                            }
                        }
                    }
                }
            } finally {
                inFlightCategoryFavKeys.remove(favId)
            }
        }
    }

    private fun cacheM3uFavoriteCategoryInBackground(
        favCatId: String,
        playlistId: String,
        categoryName: String?
    ) {
        m3uCategoryCacheJobs[favCatId]?.cancel()
        m3uCategoryCacheJobs[favCatId] = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val channels = db.playlistCache.getChannelsWithLogos(
                    playlistId = playlistId,
                    category = categoryName,
                    limit = 2000
                )
                if (channels.isNotEmpty()) {
                    db.saveCachedFavoriteCategoryM3uItems(favCatId, channels)
                    val materialized = db.getCachedFavoriteCategoryM3uChannels(favCatId, null)
                    com.example.data.matches.BeinChannelResolver.clearCache()
                    withContext(Dispatchers.Main) {
                        cachedM3uFavChannelsByCatId.put(favCatId, materialized)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort offline cache
            }
        }
    }

    private fun buildFavoriteItems(
        categories: List<FavoriteCategory>,
        channels: List<Channel>,
        stalkerFavorites: List<StalkerFavorite>,
        stalkerHeadersByPortal: Map<String, Map<String, String>>
    ): List<FavoriteListItem> {
        val stkCategoriesOrFolders = stalkerFavorites.filter {
            it.itemKind == StalkerItemKind.CATEGORY || it.itemKind == StalkerItemKind.FOLDER
        }
        val stkShows = stalkerFavorites
            .filter { it.itemKind == StalkerItemKind.SHOW }
            .sortedWith { a, b -> FavoriteCategorySort.compareTitles(a.name, b.name) }
        val stkChannels = stalkerFavorites.filter { it.itemKind == StalkerItemKind.CHANNEL }
        val stkVod = stalkerFavorites.filter {
            it.itemKind == StalkerItemKind.MOVIE || it.itemKind == StalkerItemKind.EPISODE
        }

        val items = ArrayList<FavoriteListItem>(
            categories.size + channels.size + stalkerFavorites.size + 4
        )
        val hasCategories = categories.isNotEmpty() || stkCategoriesOrFolders.isNotEmpty()
        if (hasCategories) {
            val allLabel = getString(R.string.category_all)
            val sortedBars = ArrayList<FavoriteListItem>(categories.size + stkCategoriesOrFolders.size).apply {
                for (cat in categories) {
                    add(FavoriteListItem.CategoryItem(cat, cat.effectiveName(allLabel)))
                }
                for (fav in stkCategoriesOrFolders) {
                    add(FavoriteListItem.StalkerCategoryOrFolder(fav))
                }
                sortWith { a, b ->
                    val titleA = when (a) {
                        is FavoriteListItem.CategoryItem -> a.displayTitle
                        is FavoriteListItem.StalkerCategoryOrFolder -> a.favorite.name
                        else -> ""
                    }
                    val titleB = when (b) {
                        is FavoriteListItem.CategoryItem -> b.displayTitle
                        is FavoriteListItem.StalkerCategoryOrFolder -> b.favorite.name
                        else -> ""
                    }
                    FavoriteCategorySort.compareTitles(titleA, titleB)
                }
            }
            items.addAll(sortedBars)
        }

        val hasMediaItems = stkShows.isNotEmpty() || channels.isNotEmpty() ||
            stkChannels.isNotEmpty() || stkVod.isNotEmpty()
        if (hasCategories && hasMediaItems) {
            items.add(FavoriteListItem.SectionGap("after_categories"))
        }
        if (stkShows.isNotEmpty()) {
            for (fav in stkShows) {
                val hdrs = stalkerHeadersByPortal[fav.portalId] ?: emptyMap()
                items.add(FavoriteListItem.StalkerMediaPosterItem(fav, hdrs))
            }
            if (channels.isNotEmpty() || stkChannels.isNotEmpty()) {
                items.add(FavoriteListItem.SectionGap("after_shows"))
            }
        }
        for (ch in channels) {
            items.add(FavoriteListItem.ChannelItem(ch))
        }
        for (fav in stkChannels) {
            val hdrs = stalkerHeadersByPortal[fav.portalId] ?: emptyMap()
            items.add(FavoriteListItem.StalkerChannelItem(fav, hdrs))
        }
        if ((channels.isNotEmpty() || stkChannels.isNotEmpty()) && stkVod.isNotEmpty()) {
            items.add(FavoriteListItem.SectionGap("before_vod"))
        }
        for (fav in stkVod) {
            val hdrs = stalkerHeadersByPortal[fav.portalId] ?: emptyMap()
            items.add(FavoriteListItem.StalkerMediaPosterItem(fav, hdrs))
        }
        return items
    }

    private fun loadFavorites(
        focusGrid: Boolean = true,
        restorePosition: Int = RecyclerView.NO_POSITION,
        restoreChannelId: String? = null
    ) {
        updateContentTopBar()
        val query = currentSearchQuery.trim()
        if (favoritesLoaded &&
            !favoritesDirty &&
            unfilteredFavoritesData != null &&
            lastRenderedFavKey == query &&
            restorePosition == RecyclerView.NO_POSITION &&
            restoreChannelId == null &&
            (rvFavorites.visibility == View.VISIBLE || layoutFavoritesEmpty.visibility == View.VISIBLE)
        ) {
            if (focusGrid && rvFavorites.visibility == View.VISIBLE) {
                rvFavorites.requestFocus()
            } else if (focusGrid && etSearchQuery.hasFocus()) {
                navTabFavorites.requestFocus()
            }
            return
        }
        if (favoritesLoaded && !favoritesDirty && unfilteredFavoritesData != null) {
            if (query.isEmpty() && lastRenderedFavKey == query && favoritesAdapter.itemCount > 0) {
                layoutFavoritesEmpty.visibility = View.GONE
                rvFavorites.visibility = View.VISIBLE
                favoritesAdapter.resetVisibleCategoryBarScales(rvFavorites)
                val targetPos = resolveFavoriteRestorePosition(query, restoreChannelId, restorePosition)
                if (targetPos in 0 until favoritesAdapter.itemCount) {
                    scrollToPositionAndFocus(rvFavorites, targetPos)
                } else if (focusGrid) {
                    rvFavorites.requestFocus()
                    endContentFocusLock()
                }
                return
            }
            applyFavoritesFilter(
                focusGrid = focusGrid,
                restorePosition = restorePosition,
                restoreChannelId = restoreChannelId
            )
            return
        }
        lifecycleScope.launch {
            val rawData = withContext(Dispatchers.IO) {
                val favCategories = db.getFavoriteCategories()
                val favChannels = db.getFavorites()
                val stkFavs = db.getStalkerFavorites()
                val headersMap = if (stkFavs.isNotEmpty()) {
                    db.getStalkerPortals().associate { p ->
                        p.id to StalkerPortalClient.buildImageHeaders(p)
                    }
                } else {
                    emptyMap()
                }
                FavoriteRawData(favCategories, favChannels, stkFavs, headersMap)
            }
            unfilteredFavoritesData = rawData
            cachedFavoriteCategories = rawData.categories
            favoritesLoaded = true
            favoritesDirty = false
            lastRenderedFavKey = null
            if (currentTab != TAB_FAVORITES) return@launch
            applyFavoritesFilter(
                focusGrid = focusGrid,
                restorePosition = restorePosition,
                restoreChannelId = restoreChannelId
            )
        }
    }

    private fun applyFavoritesFilter(
        focusGrid: Boolean = true,
        restorePosition: Int = RecyclerView.NO_POSITION,
        restoreChannelId: String? = null
    ) {
        if (currentTab != TAB_FAVORITES) return
        val raw = unfilteredFavoritesData ?: return
        setSkeletonVisible(TAB_FAVORITES, false)
        val query = currentSearchQuery.trim()
        lastRenderedFavKey = query
        val allLabel = getString(R.string.category_all)
        val lockToken = contentFocusLockGeneration

        favoritesFilterJob?.cancel()
        if (query.isEmpty()) {
            favoritesFilterJob = null
            val items = buildFavoriteItems(raw.categories, raw.channels, raw.stalkerFavs, raw.headersByPortal)
            renderFavoritesFilterResult(raw, items, query, focusGrid, restorePosition, restoreChannelId, lockToken)
            return
        }

        favoritesFilterJob = lifecycleScope.launch {
            val items = withContext(Dispatchers.Default) {
                val filteredCats = SearchMatcher.filterAndRank(raw.categories, query) { cat ->
                    val title = cat.effectiveName(allLabel)
                    if (cat.playlistName.isNotBlank()) "$title ${cat.playlistName}" else title
                }
                val filteredChs = SearchMatcher.filterAndRank(raw.channels, query) { it.name }
                val filteredStk = SearchMatcher.filterAndRank(raw.stalkerFavs, query) { it.name }
                buildFavoriteItems(filteredCats, filteredChs, filteredStk, raw.headersByPortal)
            }
            if (isFinishing || isDestroyed || currentTab != TAB_FAVORITES || currentSearchQuery.trim() != query) {
                return@launch
            }
            renderFavoritesFilterResult(raw, items, query, focusGrid, restorePosition, restoreChannelId, lockToken)
        }
    }

    private fun renderFavoritesFilterResult(
        raw: FavoriteRawData,
        items: List<FavoriteListItem>,
        query: String,
        focusGrid: Boolean,
        restorePosition: Int,
        restoreChannelId: String?,
        lockToken: Long
    ) {
        if (currentTab != TAB_FAVORITES) return
        val hasAnyUnfiltered = raw.categories.isNotEmpty() ||
            raw.channels.isNotEmpty() ||
            raw.stalkerFavs.isNotEmpty()
        val isEmpty = items.isEmpty()

        (rvFavorites.layoutManager as? GridLayoutManager)?.spanSizeLookup?.let {
            it.invalidateSpanIndexCache()
            it.invalidateSpanGroupIndexCache()
        }
        favoritesAdapter.submitList(items) {
            if (currentTab != TAB_FAVORITES) return@submitList
            if (isEmpty) {
                layoutFavoritesEmpty.visibility = View.VISIBLE
                tvFavoritesEmpty.text = if (query.isNotEmpty() && hasAnyUnfiltered) {
                    getString(R.string.empty_search)
                } else {
                    getString(R.string.empty_favorites_title)
                }
                rvFavorites.visibility = View.GONE
                endContentFocusLock(lockToken)
                if (focusGrid && (currentFocus == null || currentFocus === contentFlipper || (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible))) {
                    deactivateSearchCursor()
                    navTabFavorites.requestFocus()
                }
            } else {
                layoutFavoritesEmpty.visibility = View.GONE
                rvFavorites.visibility = View.VISIBLE
                val targetPos = resolveFavoriteRestorePosition(query, restoreChannelId, restorePosition)
                if (targetPos in items.indices) {
                    scrollToPositionAndFocus(rvFavorites, targetPos)
                } else if (focusGrid) {
                    if (query.isNotEmpty()) rvFavorites.scrollToPosition(0)
                    if (rvFavorites.childCount > 0) {
                        prepareContentFlipperForTargetFocus()
                        rvFavorites.requestFocus()
                        endContentFocusLock(lockToken)
                    } else if (patientReturnFocusLockActive) {
                        rvFavorites.post {
                            if (!isFinishing && !isDestroyed &&
                                currentTab == TAB_FAVORITES &&
                                rvFavorites.visibility == View.VISIBLE &&
                                favoritesAdapter.itemCount > 0 &&
                                !etSearchQuery.isCursorVisible
                            ) {
                                val retryPos = resolveFavoriteRestorePosition(query, restoreChannelId, restorePosition)
                                if (retryPos in items.indices) {
                                    scrollToPositionAndFocus(rvFavorites, retryPos)
                                } else {
                                    prepareContentFlipperForTargetFocus()
                                    rvFavorites.requestFocus()
                                    endContentFocusLock(lockToken)
                                }
                            } else if (lockToken == contentFocusLockGeneration) {
                                endContentFocusLock(lockToken)
                            }
                        }
                    } else {
                        if (currentFocus == null || (etSearchQuery.hasFocus() && !etSearchQuery.isCursorVisible)) {
                            endContentFocusLock(lockToken)
                            navTabFavorites.requestFocus()
                        }
                        rvFavorites.post {
                            if (!isFinishing && !isDestroyed &&
                                currentTab == TAB_FAVORITES &&
                                rvFavorites.visibility == View.VISIBLE &&
                                favoritesAdapter.itemCount > 0 &&
                                !etSearchQuery.isCursorVisible
                            ) {
                                prepareContentFlipperForTargetFocus()
                                rvFavorites.requestFocus()
                            }
                            endContentFocusLock(lockToken)
                        }
                    }
                } else if (query.isEmpty()) {
                    restoreTabScrollPositionOnly(TAB_FAVORITES)
                    endContentFocusLock(lockToken)
                }
            }
        }
    }

    private fun resolveFavoriteRestorePosition(
        query: String,
        restoreChannelId: String?,
        restorePosition: Int
    ): Int {
        if (query.isNotEmpty()) return RecyclerView.NO_POSITION
        if (restoreChannelId == null) return restorePosition
        val byCh = favoritesAdapter.findPositionByChannelId(restoreChannelId)
        if (byCh != RecyclerView.NO_POSITION) return byCh
        val byCat = favoritesAdapter.findPositionByFavoriteCategoryId(restoreChannelId)
        if (byCat != RecyclerView.NO_POSITION) return byCat
        val byStk = favoritesAdapter.findPositionByStalkerFavoriteId(restoreChannelId)
        return if (byStk != RecyclerView.NO_POSITION) byStk else restorePosition
    }

    private fun setChannelsAdapter(adapter: RecyclerView.Adapter<*>) {
        if (!::rvChannels.isInitialized) return
        val targetPool = if (adapter === cachedCategoryAdapter) cachedFavChannelsPool else pagedChannelsPool
        if (rvChannels.recycledViewPool !== targetPool) {
            rvChannels.setRecycledViewPool(targetPool)
        }
        if (rvChannels.adapter !== adapter) {
            rvChannels.adapter = adapter
        }
    }

    private fun displayCachedM3uFavoriteCategory(
        favCat: FavoriteCategory,
        focusGrid: Boolean,
        restorePosition: Int = RecyclerView.NO_POSITION,
        restoreChannelId: String? = null,
        animateOpen: Boolean = false,
        preloadedChannels: List<Channel>? = null
    ) {
        pagingJob?.cancel()
        countJob?.cancel()
        displayCachedFavJob?.cancel()
        m3uChannelLoadGen++
        val query = currentSearchQuery.ifBlank { null }
        setChannelsAdapter(cachedCategoryAdapter)
        if (tvBreadcrumbBadge.visibility != View.GONE) {
            tvBreadcrumbBadge.visibility = View.GONE
        }
        val effectivePreloaded = preloadedChannels ?: if (query == null) cachedM3uFavChannelsByCatId.get(favCat.id) else null
        val isTvNow = MobileScreenHelper.isTelevisionDevice(this)
        if (animateOpen) {
            // Hold off-screen cleanly before submitList so old items never flash before the push spring
            ZenMotion.cancelPendingPreDrawAnim(rvChannels)
            ZenMotion.cancelViewZeroScale(rvChannels)
            rvChannels.animate().cancel()
            rvChannels.alpha = 0f
        }
        val applyChannels: (List<Channel>) -> Unit = { channels ->
            if (isFinishing || isDestroyed ||
                currentTab != TAB_HOME ||
                homeMode != HomeMode.M3U ||
                browseLevel != 2 ||
                showingCachedFavoriteCategory?.id != favCat.id
            ) {
                // stale
            } else {
                if (tvBreadcrumbBadge.visibility != View.GONE) {
                    tvBreadcrumbBadge.visibility = View.GONE
                }
                if (channels.isEmpty()) {
                    layoutPlaylistEmpty.visibility = View.VISIBLE
                    tvPlaylistEmpty.text = if (query != null) getString(R.string.empty_search) else getString(R.string.empty_channels)
                    tvPlaylistEmptySub.visibility = View.GONE
                    rvChannels.visibility = View.GONE
                    ZenMotion.animateEmptyStateFadeIn(layoutPlaylistEmpty)
                    if (focusGrid && btnPlaylistBack.visibility == View.VISIBLE) {
                        btnPlaylistBack.requestFocus()
                    }
                    endContentFocusLock()
                } else {
                    layoutPlaylistEmpty.visibility = View.GONE
                    rvChannels.visibility = View.VISIBLE
                    cachedCategoryAdapter.submitList(channels) {
                        val targetPos = when {
                            restoreChannelId != null -> channels.indexOfFirst { it.id == restoreChannelId }
                                .takeIf { it >= 0 }
                                ?: restorePosition.takeIf { it >= 0 }?.coerceAtMost(channels.lastIndex)
                                ?: if (focusGrid) 0 else RecyclerView.NO_POSITION
                            restorePosition >= 0 -> restorePosition.coerceAtMost(channels.lastIndex)
                            focusGrid -> 0
                            else -> RecyclerView.NO_POSITION
                        }
                        if (!isFinishing && !isDestroyed && rvChannels.isAttachedToWindow && targetPos in channels.indices) {
                            rvChannels.scrollToPosition(targetPos)
                        }
                        if (animateOpen && !isFinishing && !isDestroyed) {
                            ZenMotion.animateDrillWhenReady(rvChannels, isTvNow, forward = true)
                        }
                        if (!isFinishing && !isDestroyed && rvChannels.isAttachedToWindow) {
                            if (targetPos in channels.indices) {
                                scrollToPositionAndFocus(rvChannels, targetPos)
                            } else if (focusGrid) {
                                prepareContentFlipperForTargetFocus()
                                rvChannels.scrollToPosition(0)
                                rvChannels.requestFocus()
                                endContentFocusLock()
                            } else {
                                endContentFocusLock()
                            }
                        } else {
                            endContentFocusLock()
                        }
                    }
                }
            }
        }
        if (effectivePreloaded != null && query == null) {
            applyChannels(effectivePreloaded)
            return
        }
        displayCachedFavJob = lifecycleScope.launch {
            val channels = withContext(Dispatchers.IO) {
                db.getCachedFavoriteCategoryM3uChannels(favCat.id, query)
            }
            if (query == null) {
                cachedM3uFavChannelsByCatId.put(favCat.id, channels)
            }
            applyChannels(channels)
        }
    }

    private fun openFavoriteCategory(
        favCat: FavoriteCategory,
        fromFavoritesTab: Boolean = true
    ) {
        openFavoriteJob?.cancel()
        val applyOpenFavoriteCategory = { playlist: Playlist?, preloadedChannels: List<Channel>? ->
            val prevTab = currentTab
            sessionScope = if (fromFavoritesTab) SessionScope.FAVORITES else SessionScope.HOME
            returnToFavoritesOnBack = fromFavoritesTab
            homeMode = HomeMode.M3U
            stalkerController.resetToRoot()
            currentTab = TAB_HOME
            navTabHome.isSelected = !fromFavoritesTab
            navTabFavorites.isSelected = fromFavoritesTab
            navTabMatches.isSelected = false
            navTabSettings.isSelected = false

            activePlaylist = playlist ?: Playlist(
                id = favCat.playlistId,
                name = favCat.playlistName,
                sourceType = "CACHED",
                sourcePath = "",
                channelCount = favCat.channelCount
            )
            browseLevel = 2
            activeCategory = if (favCat.isAllChannels) null else favCat.categoryName

            beginContentFocusLock(contentFlipper)
            rvPlaylists.visibility = View.GONE
            rvCategories.visibility = View.GONE
            rvStalker.visibility = View.GONE
            rvChannels.visibility = View.VISIBLE
            layoutPlaylistEmpty.visibility = View.GONE

            resetSearchQuerySilently()
            updateMobileChromeForTab(TAB_HOME)
            updateMobileTabVisuals(if (fromFavoritesTab) TAB_FAVORITES else TAB_HOME)
            showingCachedFavoriteCategory = favCat
            updateContentTopBar()
            if (::rvFavorites.isInitialized && ::favoritesAdapter.isInitialized) {
                favoritesAdapter.resetVisibleCategoryBarScales(rvFavorites)
            }
            if (fromFavoritesTab) {
                setFlipperChildSafely(TAB_HOME, prevChild = prevTab, animate = false)
                if (preloadedChannels == null) {
                    ZenMotion.cancelPendingPreDrawAnim(rvChannels)
                    ZenMotion.cancelViewZeroScale(rvChannels)
                    rvChannels.animate().cancel()
                    rvChannels.alpha = 0f
                }
            } else {
                setFlipperChildSafely(TAB_HOME, prevChild = prevTab, animate = true)
            }

            displayCachedM3uFavoriteCategory(
                favCat = favCat,
                focusGrid = true,
                animateOpen = true,
                preloadedChannels = preloadedChannels
            )
        }

        val memChannels = cachedM3uFavChannelsByCatId.get(favCat.id)
        if (memChannels != null) {
            val memPl = cachedPlaylists?.find { it.id == favCat.playlistId }
            applyOpenFavoriteCategory(memPl, memChannels)
            return
        }

        openFavoriteJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pl = db.getPlaylistById(favCat.playlistId)
                val cachedFlag = db.hasCachedFavoriteCategoryItems(favCat.id)
                val matFlag = db.isFavoriteCategoryMaterialized(favCat.id)
                val preloaded = if (matFlag) {
                    db.getCachedFavoriteCategoryM3uChannels(favCat.id, null)
                } else if (pl != null || cachedFlag) {
                    val channels = db.playlistCache.getChannelsWithLogos(
                        playlistId = favCat.playlistId,
                        category = if (favCat.isAllChannels) null else favCat.categoryName,
                        limit = 2000
                    )
                    if (channels.isNotEmpty()) {
                        db.saveCachedFavoriteCategoryM3uItems(favCat.id, channels, overwriteExisting = false)
                        db.getCachedFavoriteCategoryM3uChannels(favCat.id, null)
                    } else null
                } else null
                Triple(pl, cachedFlag || matFlag, preloaded)
            }
            val (playlist, hasAnyLocal, preloadedChannels) = loaded
            if (isFinishing || isDestroyed) {
                endContentFocusLock()
                return@launch
            }
            if (fromFavoritesTab && currentTab != TAB_FAVORITES) {
                endContentFocusLock()
                return@launch
            }
            if (!fromFavoritesTab && (currentTab != TAB_HOME || homeMode != HomeMode.M3U || activePlaylist?.id != favCat.playlistId)) {
                endContentFocusLock()
                return@launch
            }
            if (preloadedChannels != null) {
                cachedM3uFavChannelsByCatId.put(favCat.id, preloadedChannels)
            }
            if (playlist == null && !hasAnyLocal) {
                val removedLogos = withContext(Dispatchers.IO) { db.removeFavoriteCategory(favCat.id) }
                withContext(Dispatchers.IO) {
                    val loader = TvImageLoader.get(this@MainActivity)
                    for (logo in removedLogos) {
                        if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                            loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                        }
                    }
                }
                invalidateFavoriteMemoryCaches(favCat.id)
                endContentFocusLock()
                loadFavorites()
                return@launch
            }

            applyOpenFavoriteCategory(playlist, preloadedChannels)
        }
    }

    private fun removeStalkerFavoriteFromTab(fav: StalkerFavorite) {
        if (fav.itemKind == StalkerItemKind.CATEGORY) {
            stalkerController.cancelCategoryCacheJob(fav.id)
        }
        lifecycleScope.launch {
            val (removedLogo, catLogos) = withContext(Dispatchers.IO) {
                val catUrls = if (fav.itemKind == StalkerItemKind.CATEGORY) {
                    db.getCachedCategoryLogoUrls(fav.id)
                } else {
                    emptyList()
                }
                val logo = db.removeStalkerFavorite(fav.id)
                logo to catUrls
            }
            withContext(Dispatchers.IO) {
                val loader = TvImageLoader.get(this@MainActivity)
                if (!removedLogo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(removedLogo)) {
                    loader.evictLogo(removedLogo, deletePermanent = true, context = this@MainActivity)
                }
                for (logo in catLogos) {
                    if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                        loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                    }
                }
            }
            stalkerController.invalidateMemoryCaches(portalId = fav.portalId, favCatId = fav.id)
            invalidateFavoriteMemoryCaches()
            loadFavorites(focusGrid = false)
        }
    }

    private fun showFavoriteChannelOptionsMenu(channel: Channel, position: Int) {
        com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
            activity = this,
            title = channel.name,
            subtitle = "",
            isCategory = false,
            onChangeImage = {
                com.example.ui.FavoriteMenuDialogs.showChangeImageDialog(
                    activity = this,
                    channelName = channel.name,
                    currentLogoUrl = channel.logoUrl
                ) { newUrl ->
                    updateFavoriteChannelImage(channel, position, newUrl)
                }
            },
            onRename = {
                com.example.ui.FavoriteMenuDialogs.showRenameDialog(
                    activity = this,
                    dialogTitle = getString(R.string.fav_opt_rename_channel),
                    inputLabel = "Channel Name",
                    currentName = channel.name
                ) { newName ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            db.renameFavoriteChannel(channel.id, newName)
                        }
                        favoritesDirty = true
                        loadFavorites(
                            focusGrid = true,
                            restorePosition = position,
                            restoreChannelId = channel.id
                        )
                    }
                }
            },
            onCopyLink = if (channel.streamUrl.isBlank()) null else {
                {
                    com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(this, channel.streamUrl)
                }
            },
            onChangeUrl = {
                com.example.ui.FavoriteMenuDialogs.showChangeStreamUrlDialog(
                    activity = this,
                    channelName = channel.name,
                    currentStreamUrl = channel.streamUrl
                ) { newUrl ->
                    lifecycleScope.launch {
                        val updated = withContext(Dispatchers.IO) {
                            db.updateFavoriteChannelStreamUrl(channel.id, newUrl)
                        }
                        if (updated) {
                            favoritesDirty = true
                            com.example.ui.util.ZenToast.show(this@MainActivity, R.string.fav_url_updated_toast, com.example.ui.util.ZenToast.LENGTH_SHORT)
                            loadFavorites(
                                focusGrid = true,
                                restorePosition = position,
                                restoreChannelId = channel.id
                            )
                        }
                    }
                }
            },
            onRemove = {
                toggleFavoriteInFavoritesTab(channel, position)
            }
        )
    }

    private fun showCachedFavoriteCategoryChannelOptionsMenu(
        favCat: FavoriteCategory,
        channel: Channel,
        position: Int
    ) {
        lifecycleScope.launch {
            val destinations = withContext(Dispatchers.IO) {
                db.getFavoriteCategoryDestinations(favCat.id, getString(R.string.category_all))
            }
            if (isFinishing || isDestroyed) return@launch
            com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
                activity = this@MainActivity,
                title = channel.name,
                subtitle = "",
                isCategory = false,
                onChangeImage = {
                    com.example.ui.FavoriteMenuDialogs.showChangeImageDialog(
                        activity = this@MainActivity,
                        channelName = channel.name,
                        currentLogoUrl = channel.logoUrl
                    ) { newUrl ->
                        val oldUrl = channel.logoUrl
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.updateCachedFavoriteCategoryItemLogo(favCat.id, channel.id, newUrl)
                                val loader = TvImageLoader.get(this@MainActivity)
                                if (!oldUrl.isNullOrBlank() && oldUrl != newUrl && !db.isLogoUrlStillReferencedInFavorites(oldUrl)) {
                                    loader.evictLogo(oldUrl, deletePermanent = true, context = this@MainActivity)
                                }
                                loader.evictLogo(newUrl, deletePermanent = false, context = this@MainActivity)
                                val headers = if (channel.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
                                    val resolved = db.getCachedFavoriteCategoryStalkerItemByRowId(channel.id)
                                    val portal = resolved?.first?.let { db.getStalkerPortalById(it) }
                                    if (portal != null) StalkerPortalClient.buildImageHeaders(portal) else emptyMap()
                                } else {
                                    emptyMap()
                                }
                                loader.cacheFavoriteLogoPermanently(this@MainActivity, newUrl, headers)
                            }
                            invalidateFavoriteMemoryCaches(favCat.id)
                            displayCachedM3uFavoriteCategory(
                                favCat = favCat,
                                focusGrid = true,
                                restorePosition = position,
                                restoreChannelId = channel.id
                            )
                        }
                    }
                },
                onRename = {
                    com.example.ui.FavoriteMenuDialogs.showRenameDialog(
                        activity = this@MainActivity,
                        dialogTitle = getString(R.string.fav_opt_rename_channel),
                        inputLabel = "Channel Name",
                        currentName = channel.name
                    ) { newName ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.renameCachedFavoriteCategoryItem(favCat.id, channel.id, newName)
                            }
                            invalidateFavoriteMemoryCaches(favCat.id)
                            displayCachedM3uFavoriteCategory(
                                favCat = favCat,
                                focusGrid = true,
                                restorePosition = position,
                                restoreChannelId = channel.id
                            )
                        }
                    }
                },
                onCopyLink = if (channel.streamUrl.isBlank() && !channel.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
                    null
                } else {
                    {
                        copyCachedFavoriteChannelLink(channel)
                    }
                },
                onChangeUrl = {
                    com.example.ui.FavoriteMenuDialogs.showChangeStreamUrlDialog(
                        activity = this@MainActivity,
                        channelName = channel.name,
                        currentStreamUrl = channel.streamUrl
                    ) { newUrl ->
                        lifecycleScope.launch {
                            val updated = withContext(Dispatchers.IO) {
                                db.updateCachedFavoriteCategoryItemStreamUrl(favCat.id, channel.id, newUrl)
                            }
                            if (updated) {
                                invalidateFavoriteMemoryCaches(favCat.id)
                                com.example.ui.util.ZenToast.show(this@MainActivity, R.string.fav_url_updated_toast, com.example.ui.util.ZenToast.LENGTH_SHORT)
                                displayCachedM3uFavoriteCategory(
                                    favCat = favCat,
                                    focusGrid = true,
                                    restorePosition = position,
                                    restoreChannelId = channel.id
                                )
                            }
                        }
                    }
                },
                onMove = {
                    com.example.ui.FavoriteMenuDialogs.showMoveToCategoryDialog(
                        activity = this@MainActivity,
                        channelName = channel.name,
                        destinations = destinations,
                        onMoveOut = {
                            lifecycleScope.launch {
                                val moved = withContext(Dispatchers.IO) {
                                    db.moveCachedFavoriteCategoryItemOutToFavorites(favCat.id, channel.id)
                                }
                                if (moved) {
                                    invalidateFavoriteMemoryCaches(favCat.id)
                                    com.example.ui.util.ZenToast.show(this@MainActivity, R.string.fav_moved_out_toast, com.example.ui.util.ZenToast.LENGTH_SHORT)
                                    displayCachedM3uFavoriteCategory(
                                        favCat = favCat,
                                        focusGrid = true,
                                        restorePosition = position
                                    )
                                }
                            }
                        }
                    ) { target ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.moveCachedFavoriteCategoryItem(favCat.id, target.favCategoryId, channel.id)
                            }
                            invalidateFavoriteMemoryCaches(favCat.id)
                            cachedM3uFavChannelsByCatId.remove(target.favCategoryId)
                            stalkerController.invalidateMemoryCaches(favCatId = target.favCategoryId)
                            displayCachedM3uFavoriteCategory(
                                favCat = favCat,
                                focusGrid = true,
                                restorePosition = position
                            )
                        }
                    }
                },
                removeLabelRes = R.string.fav_opt_remove_from_category,
                onRemove = {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            val oldLogo = db.removeCachedFavoriteCategoryItem(favCat.id, channel.id)
                            if (!oldLogo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(oldLogo)) {
                                TvImageLoader.get(this@MainActivity)
                                    .evictLogo(oldLogo, deletePermanent = true, context = this@MainActivity)
                            }
                        }
                        invalidateFavoriteMemoryCaches(favCat.id)
                        displayCachedM3uFavoriteCategory(
                            favCat = favCat,
                            focusGrid = true,
                            restorePosition = position
                        )
                    }
                }
            )
        }
    }

    private fun copyCachedFavoriteChannelLink(channel: Channel) {
        if (!channel.id.startsWith(ZenDatabaseHelper.ENC_STK_ROW_PREFIX)) {
            com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(this, channel.streamUrl)
            return
        }
        lifecycleScope.launch {
            val resolvedUrl = withContext(Dispatchers.IO) {
                val resolved = db.getCachedFavoriteCategoryStalkerItemByRowId(channel.id)
                val portal = resolved?.first?.let { db.getStalkerPortalById(it) }
                val item = resolved?.second
                val customUrl = ZenDatabaseHelper.decodeCustomStreamUrl(item?.cmd)
                if (customUrl != null) {
                    customUrl
                } else if (portal != null && item != null) {
                    val (updatedPortal, url) = StalkerPortalClient().resolvePlaybackUrl(
                        portal = portal,
                        item = item,
                        preferLiveM3u8 = false
                    ) { hs ->
                        db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    if (!url.isNullOrBlank()) url else StalkerPortalClient.cleanCommandPrefix(item.cmd)
                } else {
                    channel.streamUrl
                }
            }
            if (!isFinishing && !isDestroyed) {
                com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(this@MainActivity, resolvedUrl)
            }
        }
    }

    private fun updateFavoriteChannelImage(channel: Channel, position: Int, newLogoUrl: String) {
        val oldUrl = channel.logoUrl
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                db.updateFavoriteChannelLogo(channel.id, newLogoUrl)
                val loader = TvImageLoader.get(this@MainActivity)
                if (!oldUrl.isNullOrBlank() && oldUrl != newLogoUrl && !db.isLogoUrlStillReferencedInFavorites(oldUrl)) {
                    loader.evictLogo(oldUrl, deletePermanent = true, context = this@MainActivity)
                }
                loader.evictLogo(newLogoUrl, deletePermanent = false, context = this@MainActivity)
                loader.cacheFavoriteLogoPermanently(this@MainActivity, newLogoUrl)
            }
            invalidateFavoriteMemoryCaches()
            loadFavorites(
                focusGrid = true,
                restorePosition = position,
                restoreChannelId = channel.id
            )
        }
    }

    private fun showFavoriteCategoryOptionsMenu(favCat: FavoriteCategory) {
        val currentDisplay = favCat.effectiveName(getString(R.string.category_all))
        val lockKey = CategoryLockManager.m3uKey(favCat.id)
        val isLocked = categoryLockManager.isLocked(lockKey)
        com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
            activity = this,
            title = currentDisplay,
            subtitle = "",
            isCategory = true,
            onRename = {
                com.example.ui.FavoriteMenuDialogs.showRenameDialog(
                    activity = this,
                    dialogTitle = getString(R.string.fav_opt_rename_category),
                    inputLabel = "Category Name",
                    currentName = currentDisplay
                ) { newName ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            db.renameFavoriteCategory(favCat.id, newName)
                        }
                        invalidateFavoriteMemoryCaches(favCat.id)
                        loadFavorites(focusGrid = true, restoreChannelId = favCat.id)
                    }
                }
            },
            onColor = {
                com.example.ui.FavoriteMenuDialogs.showCategoryColorDialog(
                    activity = this,
                    categoryName = currentDisplay,
                    currentColorKey = favCat.colorKey
                ) { colorKey ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            db.updateFavoriteCategoryColor(favCat.id, colorKey)
                        }
                        invalidateFavoriteMemoryCaches(favCat.id)
                        loadFavorites(focusGrid = true, restoreChannelId = favCat.id)
                    }
                }
            },
            isCategoryLocked = isLocked,
            onToggleLock = {
                showCategoryLockToggleDialog(lockKey = lockKey, categoryTitle = currentDisplay, isCurrentlyLocked = isLocked)
            },
            onRemove = {
                removeFavoriteCategoryFromTab(favCat)
            }
        )
    }

    private fun showStalkerFavoriteOptionsMenu(fav: StalkerFavorite, position: Int) {
        val isCategoryOrFolder = fav.itemKind == StalkerItemKind.CATEGORY || fav.itemKind == StalkerItemKind.FOLDER
        com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
            activity = this,
            title = fav.name,
            subtitle = "",
            isCategory = isCategoryOrFolder,
            onChangeImage = if (isCategoryOrFolder) null else {
                {
                    com.example.ui.FavoriteMenuDialogs.showChangeImageDialog(
                        activity = this,
                        channelName = fav.name,
                        currentLogoUrl = fav.logoUrl
                    ) { newUrl ->
                        updateStalkerFavoriteImage(fav, position, newUrl)
                    }
                }
            },
            onRename = {
                val renameTitle = if (isCategoryOrFolder) {
                    getString(R.string.fav_opt_rename_category)
                } else {
                    getString(R.string.fav_opt_rename_channel)
                }
                val inputLbl = if (isCategoryOrFolder) "Category Name" else "Channel Name"
                com.example.ui.FavoriteMenuDialogs.showRenameDialog(
                    activity = this,
                    dialogTitle = renameTitle,
                    inputLabel = inputLbl,
                    currentName = fav.name
                ) { newName ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            db.renameStalkerFavorite(fav.id, newName)
                        }
                        invalidateFavoriteMemoryCaches()
                        loadFavorites(
                            focusGrid = true,
                            restorePosition = position,
                            restoreChannelId = fav.id
                        )
                    }
                }
            },
            onCopyLink = if (isCategoryOrFolder) null else {
                {
                    copyStalkerFavoriteLink(fav)
                }
            },
            onChangeUrl = if (isCategoryOrFolder) null else {
                {
                    com.example.ui.FavoriteMenuDialogs.showChangeStreamUrlDialog(
                        activity = this,
                        channelName = fav.name,
                        currentStreamUrl = fav.cmd
                    ) { newUrl ->
                        lifecycleScope.launch {
                            val updated = withContext(Dispatchers.IO) {
                                db.updateStalkerFavoriteStreamUrl(fav.id, newUrl)
                            }
                            if (updated) {
                                invalidateFavoriteMemoryCaches()
                                com.example.ui.util.ZenToast.show(this@MainActivity, R.string.fav_url_updated_toast, com.example.ui.util.ZenToast.LENGTH_SHORT)
                                loadFavorites(
                                    focusGrid = true,
                                    restorePosition = position,
                                    restoreChannelId = fav.id
                                )
                            }
                        }
                    }
                }
            },
            onColor = if (!isCategoryOrFolder) null else {
                {
                    com.example.ui.FavoriteMenuDialogs.showCategoryColorDialog(
                        activity = this,
                        categoryName = fav.name,
                        currentColorKey = fav.colorKey
                    ) { colorKey ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                db.updateStalkerFavoriteColor(fav.id, colorKey)
                            }
                            invalidateFavoriteMemoryCaches()
                            loadFavorites(
                                focusGrid = true,
                                restorePosition = position,
                                restoreChannelId = fav.id
                            )
                        }
                    }
                }
            },
            isCategoryLocked = categoryLockManager.isLocked(CategoryLockManager.stalkerKey(fav.id)),
            onToggleLock = if (!isCategoryOrFolder) null else {
                {
                    val lockKey = CategoryLockManager.stalkerKey(fav.id)
                    showCategoryLockToggleDialog(
                        lockKey = lockKey,
                        categoryTitle = fav.name,
                        isCurrentlyLocked = categoryLockManager.isLocked(lockKey)
                    )
                }
            },
            onRemove = {
                removeStalkerFavoriteFromTab(fav)
            }
        )
    }

    private fun copyStalkerFavoriteLink(fav: StalkerFavorite) {
        lifecycleScope.launch {
            val resolvedUrl = withContext(Dispatchers.IO) {
                val customUrl = ZenDatabaseHelper.decodeCustomStreamUrl(fav.cmd)
                if (customUrl != null) return@withContext customUrl
                val portal = db.getStalkerPortalById(fav.portalId)
                val item = com.example.data.stalker.StalkerMediaItem(
                    id = fav.itemId,
                    portalId = fav.portalId,
                    mediaType = fav.mediaType,
                    kind = fav.itemKind,
                    name = fav.name,
                    cmd = fav.cmd,
                    parentCmd = fav.parentCmd,
                    logoUrl = fav.logoUrl,
                    categoryId = fav.categoryId,
                    movieId = fav.parentId,
                    seriesNumber = fav.seriesNumber,
                    isFavorite = true
                )
                if (portal != null) {
                    val (_, url) = StalkerPortalClient().resolvePlaybackUrl(
                        portal = portal,
                        item = item,
                        preferLiveM3u8 = false
                    ) { hs ->
                        db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    if (!url.isNullOrBlank()) url else StalkerPortalClient.cleanCommandPrefix(fav.cmd)
                } else {
                    StalkerPortalClient.cleanCommandPrefix(fav.cmd)
                }
            }
            if (!isFinishing && !isDestroyed) {
                com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(this@MainActivity, resolvedUrl)
            }
        }
    }

    private fun showCategoryLockToggleDialog(
        lockKey: String,
        categoryTitle: String,
        isCurrentlyLocked: Boolean
    ) {
        if (isCurrentlyLocked) {
            com.example.ui.dialog.CategoryPinDialog(
                context = this,
                mode = com.example.ui.dialog.CategoryPinDialog.Mode.VERIFY_UNLOCK,
                categoryTitle = categoryTitle,
                verifyPin = { pin -> categoryLockManager.verifyPin(lockKey, pin) },
                onSuccess = {
                    categoryLockManager.removeLock(lockKey)
                    com.example.ui.util.ZenToast.show(
                        this,
                        R.string.pin_unlocked_toast,
                        com.example.ui.util.ZenToast.LENGTH_SHORT
                    )
                }
            ).show()
        } else {
            com.example.ui.dialog.CategoryPinDialog(
                context = this,
                mode = com.example.ui.dialog.CategoryPinDialog.Mode.SET_NEW,
                categoryTitle = categoryTitle,
                onPinConfirmed = { newPin ->
                    categoryLockManager.setPin(lockKey, newPin)
                    com.example.ui.util.ZenToast.show(
                        this,
                        R.string.pin_locked_toast,
                        com.example.ui.util.ZenToast.LENGTH_SHORT
                    )
                }
            ).show()
        }
    }

    private fun showChannelAddToFavoriteMenu(channel: Channel, position: Int) {
        lifecycleScope.launch {
            val isFavNow: Boolean = withContext(Dispatchers.IO) {
                db.isChannelFavorite(channel.id)
            }
            if (isFinishing || isDestroyed) return@launch
            com.example.ui.FavoriteMenuDialogs.showAddToFavoriteMenu(
                activity = this@MainActivity,
                itemTitle = channel.name,
                itemSubtitle = "",
                isAlreadyFavorite = isFavNow,
                onToggleDirectFavorite = {
                    toggleChannelFavoritePaged(channel, position)
                },
                onAddToFavoriteCategory = {
                    showChooseFavoriteCategoryForM3uChannel(channel)
                },
                onCopyLink = if (channel.streamUrl.isBlank()) null else {
                    {
                        com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(
                            this@MainActivity,
                            channel.streamUrl
                        )
                    }
                }
            )
        }
    }

    private fun showChooseFavoriteCategoryForM3uChannel(channel: Channel) {
        lifecycleScope.launch {
            val destinations = withContext(Dispatchers.IO) {
                db.getFavoriteCategoryDestinations("", getString(R.string.category_all))
            }
            if (isFinishing || isDestroyed) return@launch
            com.example.ui.FavoriteMenuDialogs.showChooseFavoriteCategoryDialog(
                activity = this@MainActivity,
                channelName = channel.name,
                destinations = destinations
            ) { dest ->
                lifecycleScope.launch {
                    if (dest.sourceType == "STALKER") {
                        stalkerController.cancelCategoryCacheJob(dest.favCategoryId)
                        stalkerController.ensureCategoryMaterializedBeforeMutation(dest.favCategoryId)
                    }
                    val addRes = withContext(Dispatchers.IO) {
                        db.addM3uChannelToFavoriteCategory(dest.favCategoryId, channel)
                    }
                    if (addRes.alreadyExists) {
                        com.example.ui.util.ZenToast.show(
                            this@MainActivity,
                            getString(R.string.fav_already_in_category_toast, dest.title),
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                        return@launch
                    }
                    if (addRes.added) {
                        if (dest.sourceType == "STALKER") {
                            stalkerController.invalidateMemoryCaches(favCatId = dest.favCategoryId)
                        }
                        invalidateFavoriteMemoryCaches(dest.favCategoryId)
                        com.example.ui.util.ZenToast.show(
                            this@MainActivity,
                            getString(R.string.fav_added_to_category_toast, dest.title),
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                        val loader = TvImageLoader.get(this@MainActivity)
                        loader.cacheFavoriteLogo(this@MainActivity, addRes.logoUrl)
                        lifecycleScope.launch(Dispatchers.IO) {
                            loader.cacheFavoriteLogoPermanently(this@MainActivity, addRes.logoUrl)
                        }
                    }
                }
            }
        }
    }

    private fun updateStalkerFavoriteImage(fav: StalkerFavorite, position: Int, newLogoUrl: String) {
        val oldUrl = fav.logoUrl
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                db.updateStalkerFavoriteLogo(fav.id, newLogoUrl)
                val loader = TvImageLoader.get(this@MainActivity)
                if (!oldUrl.isNullOrBlank() && oldUrl != newLogoUrl && !db.isLogoUrlStillReferencedInFavorites(oldUrl)) {
                    loader.evictLogo(oldUrl, deletePermanent = true, context = this@MainActivity)
                }
                loader.evictLogo(newLogoUrl, deletePermanent = false, context = this@MainActivity)
                val portal = db.getStalkerPortalById(fav.portalId)
                val headers = if (portal != null) StalkerPortalClient.buildImageHeaders(portal) else emptyMap()
                loader.cacheFavoriteLogoPermanently(this@MainActivity, newLogoUrl, headers)
            }
            stalkerController.invalidateMemoryCaches(portalId = fav.portalId, favCatId = fav.id)
            invalidateFavoriteMemoryCaches()
            loadFavorites(
                focusGrid = true,
                restorePosition = position,
                restoreChannelId = fav.id
            )
        }
    }

    private fun removeFavoriteCategoryFromTab(favCat: FavoriteCategory) {
        m3uCategoryCacheJobs.remove(favCat.id)?.cancel()
        lifecycleScope.launch {
            val removedLogos = withContext(Dispatchers.IO) {
                db.removeFavoriteCategory(favCat.id)
            }
            withContext(Dispatchers.IO) {
                val loader = TvImageLoader.get(this@MainActivity)
                for (logo in removedLogos) {
                    if (!db.isLogoUrlStillReferencedInFavorites(logo)) {
                        loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                    }
                }
            }
            cachedCategoriesByPlaylist.remove(favCat.playlistId)
            invalidateFavoriteMemoryCaches(favCat.id)
            loadFavorites(focusGrid = false)
        }
    }

    private fun toggleChannelFavoritePaged(channel: Channel, position: Int) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                db.toggleFavoriteWithLogo(channel.id)
            }
            channel.isFavorite = result.isFavorite
            if (rvChannels.adapter === cachedCategoryAdapter) {
                cachedCategoryAdapter.updateFavorite(position, result.isFavorite)
            } else {
                channelAdapter.updateFavorite(position, channel.id, result.isFavorite)
            }
            invalidateFavoriteMemoryCaches()

            val loader = TvImageLoader.get(this@MainActivity)
            if (result.isFavorite) {
                loader.cacheFavoriteLogo(this@MainActivity, result.logoUrl)
                lifecycleScope.launch(Dispatchers.IO) {
                    loader.cacheFavoriteLogoPermanently(this@MainActivity, result.logoUrl)
                }
            } else {
                withContext(Dispatchers.IO) {
                    val logo = result.logoUrl ?: channel.logoUrl
                    if (!logo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(logo)) {
                        loader.evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                    }
                }
            }
        }
    }

    private fun toggleFavoriteInFavoritesTab(channel: Channel, position: Int) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                db.toggleFavoriteWithLogo(channel.id)
            }
            channel.isFavorite = result.isFavorite
            if (!result.isFavorite) {
                withContext(Dispatchers.IO) {
                    val logo = result.logoUrl ?: channel.logoUrl
                    if (!logo.isNullOrBlank() && !db.isLogoUrlStillReferencedInFavorites(logo)) {
                        TvImageLoader.get(this@MainActivity)
                            .evictLogo(logo, deletePermanent = true, context = this@MainActivity)
                    }
                }
            }
            invalidateFavoriteMemoryCaches()
            loadFavorites(focusGrid = false)
        }
    }

    // ==========================================
    // TODAY'S MATCHES TAB (REFRESH ON ENTER ONLY, ZERO BACKGROUND WORK)
    // ==========================================
    private fun loadTodayMatches(
        focusGrid: Boolean = true,
        restorePosition: Int = RecyclerView.NO_POSITION,
        forceUpdate: Boolean = false
    ) {
        updateContentTopBar()
        cancelMatchesWork()
        val epoch = matchesLoadEpoch
        progressLoading.visibility = View.GONE
        if (matchesAdapter.itemCount == 0) {
            setSkeletonVisible(TAB_MATCHES, true)
        }

        matchesLoadJob = lifecycleScope.launch {
            try {
                com.example.player.FastDns.prewarm("www.beinsports.com")
                com.example.player.FastDns.prewarm("site.api.espn.com")
                com.example.player.FastDns.prewarm("al7omed.github.io")
                com.example.player.FastDns.prewarm("raw.githubusercontent.com")
                val result = BeinArabicEpgRepository.fetchDirectBeinTodayMatches(forceUpdate = forceUpdate)
                if (currentTab != TAB_MATCHES || isFinishing || isDestroyed || epoch != matchesLoadEpoch) return@launch

                if (result.isSuccess) {
                    val list = result.getOrDefault(emptyList())
                    runAfterCurrentMatchesSpinCycle(epoch) {
                        val wasEmpty = matchesAdapter.itemCount == 0
                        matchesVersion++
                        lastMatchesFetchElapsedMs = SystemClock.elapsedRealtime()
                        lastRenderedMatchesKey = null
                        unfilteredMatches = list
                        applyMatchesFilter(
                            focusGrid = focusGrid && wasEmpty,
                            restorePosition = if (wasEmpty) restorePosition else RecyclerView.NO_POSITION
                        )
                        startMatchesAutoUpdateTicker()
                    }
                } else {
                    val err = result.exceptionOrNull()
                    Log.w("ZenTV", "Failed loading today matches: ${err?.message}")
                    runAfterCurrentMatchesSpinCycle(epoch) {
                        if (matchesAdapter.itemCount == 0) {
                            tvMatchesEmpty.text = getString(R.string.match_error_load)
                            layoutMatchesEmpty.visibility = View.VISIBLE
                            rvMatches.visibility = View.GONE
                            updateContentTopBar()
                        }
                        startMatchesAutoUpdateTicker()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (currentTab == TAB_MATCHES && epoch == matchesLoadEpoch) {
                    progressLoading.visibility = View.GONE
                }
            }
        }
    }

    private fun startMatchesAutoUpdateTicker() {
        matchesTickerJob?.cancel()
        if (currentTab != TAB_MATCHES || isFinishing || isDestroyed) return
        matchesTickerJob = lifecycleScope.launch {
            while (isActive && currentTab == TAB_MATCHES) {
                val nowMs = System.currentTimeMillis()
                val delayMs = BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(unfilteredMatches, nowMs)
                    ?: break
                delay(delayMs)
                if (!isActive || currentTab != TAB_MATCHES) break

                lastRenderedMatchesKey = null
                applyMatchesFilter(focusGrid = false)

                try {
                    val directResult = BeinArabicEpgRepository.fetchDirectBeinTodayMatches()
                    if (isActive && currentTab == TAB_MATCHES) {
                        directResult.onSuccess { directList ->
                            matchesVersion++
                            lastMatchesFetchElapsedMs = SystemClock.elapsedRealtime()
                            lastRenderedMatchesKey = null
                            unfilteredMatches = directList
                            applyMatchesFilter(focusGrid = false)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
    }

    private fun applyMatchesFilter(
        focusGrid: Boolean = false,
        restorePosition: Int = RecyclerView.NO_POSITION
    ) {
        if (currentTab != TAB_MATCHES) return
        setSkeletonVisible(TAB_MATCHES, false)
        val query = currentSearchQuery.trim()
        val minuteBucket = System.currentTimeMillis() / 60_000L
        val matchesKey = "$matchesVersion|bein|$query|$minuteBucket"
        val alreadyRendered = lastRenderedMatchesKey == matchesKey &&
            (rvMatches.visibility == View.VISIBLE || layoutMatchesEmpty.visibility == View.VISIBLE)
        if (alreadyRendered && restorePosition == RecyclerView.NO_POSITION) {
            if (focusGrid && rvMatches.visibility == View.VISIBLE) {
                rvMatches.requestFocus()
            }
            return
        }
        lastRenderedMatchesKey = matchesKey

        val visible = if (query.isEmpty()) {
            unfilteredMatches
        } else {
            SearchMatcher.filterAndRank(unfilteredMatches, query) { match ->
                "${match.homeName} ${match.awayName} ${match.channelLabel}"
            }
        }
        if (visible.isEmpty()) {
            tvMatchesEmpty.text = if (query.isNotEmpty() && unfilteredMatches.isNotEmpty()) {
                getString(R.string.empty_search)
            } else {
                getString(R.string.match_empty)
            }
            layoutMatchesEmpty.visibility = View.VISIBLE
            rvMatches.visibility = View.GONE
            matchesAdapter.submitMatches(emptyList()) {
                if (currentTab == TAB_MATCHES) updateContentTopBar()
            }
        } else {
            layoutMatchesEmpty.visibility = View.GONE
            rvMatches.visibility = View.VISIBLE
            matchesAdapter.submitMatches(visible) {
                if (currentTab == TAB_MATCHES && !isFinishing && !isDestroyed && rvMatches.isAttachedToWindow) {
                    val targetPos = if (query.isEmpty()) restorePosition else RecyclerView.NO_POSITION
                    if (targetPos in visible.indices) {
                        scrollToPositionAndFocus(rvMatches, targetPos)
                    } else if (focusGrid && !patientReturnFocusLockActive) {
                        rvMatches.scrollToPosition(0)
                        prepareContentFlipperForTargetFocus()
                        rvMatches.requestFocus()
                    } else if (focusGrid && patientReturnFocusLockActive) {
                        endContentFocusLock()
                    } else if (query.isEmpty() && rvMatches.computeVerticalScrollOffset() == 0 &&
                        savedScrollStateByTabKey.containsKey(currentTabStateKey(TAB_MATCHES))
                    ) {
                        restoreTabScrollPositionOnly(TAB_MATCHES)
                    }
                }
            }
        }
    }

    private fun playMatch(match: SportMatch, position: Int) {
        playBeinModeMatch(match, position)
    }

    private fun playBeinModeMatch(match: SportMatch, position: Int) {
        val catIds = settingsManager.getBeinFavoriteCategoryIds()
        if (catIds.isEmpty()) {
            com.example.ui.util.ZenToast.show(
                this,
                R.string.experimental_bein_no_channel_toast,
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
            return
        }

        val preMappedChannel = match.beinChannelNumber.takeIf { it in 1..9 }
        progressLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val chNum = preMappedChannel ?: withContext(Dispatchers.IO) {
                    BeinArabicEpgRepository.findBeinChannelForMatch(match)
                }

                if (isFinishing || isDestroyed) return@launch

                if (chNum == null || chNum !in 1..9) {
                    progressLoading.visibility = View.GONE
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        R.string.experimental_bein_no_channel_toast,
                        com.example.ui.util.ZenToast.LENGTH_SHORT
                    )
                    return@launch
                }

                val servers = withContext(Dispatchers.IO) {
                    BeinChannelResolver.resolveChannelsForMatch(
                        db = db,
                        selectedCategoryIds = catIds,
                        channelNumber = chNum
                    )
                }

                if (isFinishing || isDestroyed) return@launch

                if (servers.isEmpty()) {
                    progressLoading.visibility = View.GONE
                    com.example.ui.util.ZenToast.show(
                        this@MainActivity,
                        com.example.ui.util.ArabicTypography.formatLatin(
                            this@MainActivity,
                            R.string.experimental_bein_channel_missing_toast,
                            chNum
                        ),
                        com.example.ui.util.ZenToast.LENGTH_SHORT
                    )
                } else {
                    val savedKey = settingsManager.getSavedMatchServerKey(chNum)
                    val initial = com.example.player.MatchServerSpec.selectInitialServer(
                        servers = servers,
                        savedStableKey = savedKey,
                        keyProvider = { it.stableKey }
                    )
                    if (initial == null) {
                        progressLoading.visibility = View.GONE
                        com.example.ui.util.ZenToast.show(
                            this@MainActivity,
                            com.example.ui.util.ArabicTypography.formatLatin(
                                this@MainActivity,
                                R.string.experimental_bein_channel_missing_toast,
                                chNum
                            ),
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                    } else {
                        if (initial.shouldPersist) {
                            settingsManager.setSavedMatchServerKey(chNum, initial.item.stableKey)
                        }
                        val serversJson = com.example.player.MatchServerSpec.toJson(servers)
                        launchResolvedBeinServer(
                            target = initial.item.target,
                            position = position,
                            matchChannelNumber = chNum,
                            matchServersJson = serversJson,
                            activeMatchServerKey = initial.item.stableKey
                        )
                    }
                }
            } catch (ce: CancellationException) {
                progressLoading.visibility = View.GONE
                throw ce
            } catch (e: Throwable) {
                progressLoading.visibility = View.GONE
                Log.w("ZenTV", "beIN match check error: ${e.message}")
                com.example.ui.util.ZenToast.show(
                    this@MainActivity,
                    R.string.channel_open_timeout_toast,
                    com.example.ui.util.ZenToast.LENGTH_SHORT
                )
            }
        }
    }

    private suspend fun launchResolvedBeinServer(
        target: BeinChannelTarget,
        position: Int,
        matchChannelNumber: Int = 0,
        matchServersJson: String? = null,
        activeMatchServerKey: String? = null
    ) {
        try {
            val openDeadlineElapsedMs =
                SystemClock.elapsedRealtime() + com.example.player.PlayerActivity.CHANNEL_OPEN_TIMEOUT_MS
            when (target) {
                is BeinChannelTarget.M3uChannelTarget -> {
                    val ch = target.channel
                    val isDirectHls = com.example.player.LiveHlsUrlResolver.isProbablyHlsUrl(ch.streamUrl)
                    if (isFinishing || isDestroyed) return
                    progressLoading.visibility = View.GONE
                    val intent = settingsManager.buildStreamIntent(
                        streamUrl = ch.streamUrl,
                        forceNewTask = true,
                        isVod = false,
                        streamTitle = ch.name,
                        forceLiveM3u8 = isDirectHls,
                        fallbackTsUrl = null,
                        channelOpenDeadlineElapsedMs = openDeadlineElapsedMs,
                        matchChannelNumber = matchChannelNumber,
                        matchServersJson = matchServersJson,
                        activeMatchServerKey = activeMatchServerKey
                    )
                    if (intent != null) {
                        lastPlayedInMatches = true
                        lastPlayedInFavorites = false
                        lastPlayedInStalker = false
                        lastPlayedMatchPos = position
                        awaitingPlayerReturn = true
                        persistNavigationState(awaitingPlayer = true)
                        beginContentFocusLock(if (mainContentContainer.hasFocus()) null else contentFlipper)
                        startActivity(intent)
                    } else {
                        com.example.ui.util.ZenToast.show(
                            this@MainActivity,
                            R.string.channel_open_timeout_toast,
                            com.example.ui.util.ZenToast.LENGTH_SHORT
                        )
                    }
                }
                is BeinChannelTarget.StalkerChannelTarget -> {
                    val portalCancel = StalkerPortalClient.CancellationHandle()
                    var createdProxySid: String? = null
                    var launched = false
                    val completionHook = kotlin.coroutines.coroutineContext[Job]?.invokeOnCompletion {
                        portalCancel.cancel()
                        if (!launched) {
                            com.example.player.StalkerHlsProxyManager.stopSession(createdProxySid)
                        }
                    }
                    try {
                        val remainingPrelaunch =
                            (openDeadlineElapsedMs - SystemClock.elapsedRealtime() - 400L).coerceAtLeast(250L)
                        val tokenHandlingEnabled = settingsManager.isTokenHandlingEnabled()
                        val fullHlsEnabled = settingsManager.isFullHlsModeEnabled()
                        val prepared = withTimeoutOrNull(remainingPrelaunch) {
                            val (updatedPortal, streamUrl) = withContext(Dispatchers.IO) {
                                StalkerPortalClient.withCancellationHandle(portalCancel) {
                                    StalkerPortalClient().resolvePlaybackUrl(
                                        portal = target.portal,
                                        item = target.item,
                                        preferLiveM3u8 = fullHlsEnabled
                                    ) { hs ->
                                        db.updateStalkerPortalSession(target.portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                                    }
                                }
                            }
                            if (streamUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(streamUrl)) {
                                null
                            } else {
                                val seedHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                                    updatedPortal,
                                    streamUrl,
                                    includeLiveSessionAuth = tokenHandlingEnabled
                                )
                                val skipHlsProbe = !fullHlsEnabled ||
                                    com.example.player.LiveHlsUrlResolver.isProbablyHlsUrl(streamUrl)
                                val m3u8Url = if (skipHlsProbe) {
                                    streamUrl
                                } else {
                                    val probeBudget = (openDeadlineElapsedMs - SystemClock.elapsedRealtime() - 1_500L)
                                        .coerceIn(300L, 2_000L)
                                    withContext(Dispatchers.IO) {
                                        com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                                            originalUrl = streamUrl,
                                            headers = seedHeaders,
                                            fullHlsEnabled = true,
                                            totalBudgetMs = probeBudget
                                        )
                                    }.url
                                }
                                val headers = StalkerPortalClient.buildStreamPlaybackHeaders(
                                    updatedPortal,
                                    m3u8Url,
                                    includeLiveSessionAuth = tokenHandlingEnabled
                                )
                                val proxied = if (tokenHandlingEnabled) {
                                    withContext(Dispatchers.IO) {
                                        com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                                            context = applicationContext,
                                            portal = updatedPortal,
                                            item = target.item,
                                            resolvedUrl = m3u8Url,
                                            headers = headers
                                        )
                                    }?.also { createdProxySid = it.sessionId }
                                } else {
                                    null
                                }
                                Triple(updatedPortal, m3u8Url, proxied)
                            }
                        }
                        if (isFinishing || isDestroyed) {
                            portalCancel.cancel()
                            com.example.player.StalkerHlsProxyManager.stopSession(createdProxySid)
                            return
                        }
                        progressLoading.visibility = View.GONE
                        if (prepared == null) {
                            portalCancel.cancel()
                            com.example.player.StalkerHlsProxyManager.stopSession(createdProxySid)
                            com.example.ui.util.ZenToast.show(
                                this@MainActivity,
                                R.string.channel_open_timeout_toast,
                                com.example.ui.util.ZenToast.LENGTH_SHORT
                            )
                            return
                        }
                        val (updatedPortal, m3u8Url, proxied) = prepared
                        val headers = StalkerPortalClient.buildStreamPlaybackHeaders(
                            updatedPortal,
                            m3u8Url,
                            includeLiveSessionAuth = tokenHandlingEnabled
                        )
                        val launchUrl = proxied?.proxyUrl ?: m3u8Url
                        val launchHeaders = if (proxied != null) emptyMap() else headers
                        val playbackCtx = StalkerPlaybackContext.from(
                            portal = updatedPortal,
                            item = target.item,
                            watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updatedPortal.id),
                            proxySessionId = proxied?.sessionId,
                            upstreamUrl = m3u8Url
                        )
                        val intent = settingsManager.buildStreamIntent(
                            streamUrl = launchUrl,
                            forceNewTask = true,
                            headers = launchHeaders,
                            isVod = false,
                            streamTitle = target.item.name,
                            stalkerContextJson = playbackCtx.toJsonString(),
                            forceLiveM3u8 = fullHlsEnabled,
                            channelOpenDeadlineElapsedMs = openDeadlineElapsedMs,
                            matchChannelNumber = matchChannelNumber,
                            matchServersJson = matchServersJson,
                            activeMatchServerKey = activeMatchServerKey
                        )
                        if (intent != null) {
                            launched = true
                            lastPlayedInMatches = true
                            lastPlayedInFavorites = false
                            lastPlayedInStalker = false
                            lastPlayedMatchPos = position
                            awaitingPlayerReturn = true
                            persistNavigationState(awaitingPlayer = true)
                            beginContentFocusLock(if (mainContentContainer.hasFocus()) null else contentFlipper)
                            startActivity(intent)
                        } else {
                            com.example.player.StalkerHlsProxyManager.stopSession(createdProxySid)
                            com.example.ui.util.ZenToast.show(
                                this@MainActivity,
                                R.string.channel_open_timeout_toast,
                                com.example.ui.util.ZenToast.LENGTH_SHORT
                            )
                        }
                    } finally {
                        completionHook?.dispose()
                        if (!launched) {
                            portalCancel.cancel()
                            com.example.player.StalkerHlsProxyManager.stopSession(createdProxySid)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            progressLoading.visibility = View.GONE
            throw ce
        } catch (e: Throwable) {
            progressLoading.visibility = View.GONE
            Log.w("ZenTV", "beIN server launch error: ${e.message}")
            com.example.ui.util.ZenToast.show(
                this@MainActivity,
                R.string.channel_open_timeout_toast,
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
        }
    }

    // ==========================================
    // SETTINGS TAB
    // ==========================================
    private fun buildCurrentSettingsKey(
        players: List<com.example.data.model.VideoPlayerApp> = cachedPlayersList.orEmpty()
    ): String {
        val currentPref = settingsManager.getPreferredPlayerPackage()
        val starterTab = settingsManager.getStarterTab()
        val beinCatIds = settingsManager.getBeinFavoriteCategoryIds().joinToString(",")
        val beinCatName = settingsManager.getBeinFavoriteCategoryName()
        val fullHlsEnabled = settingsManager.isFullHlsModeEnabled()
        val stalkerhekEnabled = settingsManager.isStalkerhekEnabled()
        val isLogging = if (BuildConfig.LOG_EDITION) com.example.diagnostics.ZenLogRecorder.isLogging() else false
        val updateTag = (cachedAvailableUpdate ?: com.example.data.update.GitHubReleaseUpdater.getCachedUpdate())?.tagName.orEmpty()
        val query = currentSearchQuery.trim()
        return "$currentPref|${starterTab.name}|$beinCatIds|$beinCatName|$fullHlsEnabled|$stalkerhekEnabled|$isLogging|$updateTag|$query|${players.size}"
    }

    private fun restoreSettingsRowFocus(tag: String) {
        pendingSettingsFocusRowTag = null
        if (isFinishing || isDestroyed || currentTab != TAB_SETTINGS ||
            !::rvPlayers.isInitialized || !::playerAdapter.isInitialized
        ) return
        val targetPos = playerAdapter.findPositionByRowTag(tag)
        val focusExactRow = {
            if (!isFinishing && !isDestroyed && currentTab == TAB_SETTINGS &&
                ::rvPlayers.isInitialized && ::playerAdapter.isInitialized &&
                !rvPlayers.isComputingLayout && !rvPlayers.isInLayout
            ) {
                runCatching {
                    val holderView = if (targetPos >= 0) {
                        rvPlayers.findViewHolderForAdapterPosition(targetPos)?.itemView
                    } else {
                        null
                    }
                    val directView = holderView ?: rvPlayers.findViewWithTag<View>(tag)
                    if (directView != null && directView.isFocusable) {
                        directView.requestFocus()
                    } else if (targetPos >= 0) {
                        rvPlayers.scrollToPosition(targetPos)
                        rvPlayers.post {
                            if (!isFinishing && !isDestroyed && currentTab == TAB_SETTINGS &&
                                ::rvPlayers.isInitialized && !rvPlayers.isComputingLayout && !rvPlayers.isInLayout
                            ) {
                                runCatching {
                                    rvPlayers.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                }
                            }
                        }
                    }
                }
            }
        }
        focusExactRow()
        rvPlayers.post {
            if (!isFinishing && !isDestroyed && currentTab == TAB_SETTINGS &&
                ::rvPlayers.isInitialized && rvPlayers.focusedChild?.tag != tag
            ) {
                focusExactRow()
            }
        }
    }


    private fun bindSettingsAdapter(players: List<com.example.data.model.VideoPlayerApp>) {
        if (isFinishing || isDestroyed || !::playerAdapter.isInitialized) return
        runCatching {
            val currentPref = settingsManager.getPreferredPlayerPackage()
            val starterTab = settingsManager.getStarterTab()
            val beinCatName = settingsManager.getBeinFavoriteCategoryName()
            val fullHlsEnabled = settingsManager.isFullHlsModeEnabled()
            val stalkerhekEnabled = settingsManager.isStalkerhekEnabled()
            val query = currentSearchQuery.trim()
            val availableUpdate = cachedAvailableUpdate ?: com.example.data.update.GitHubReleaseUpdater.getCachedUpdate()
            val settingsKey = buildCurrentSettingsKey(players)
            val updateRowMissing = availableUpdate != null &&
                query.isEmpty() &&
                playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE) < 0
            if (lastRenderedSettingsKey != settingsKey || playerAdapter.itemCount == 0 || updateRowMissing) {
                playerAdapter.submitData(
                    newList = players,
                    currentPrefPackage = currentPref,
                    starterTab = starterTab,
                    matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
                    beinCategoryName = beinCatName,
                    fullHlsModeEnabled = fullHlsEnabled,
                    stalkerhekEnabled = stalkerhekEnabled,
                    isLogging = if (BuildConfig.LOG_EDITION) com.example.diagnostics.ZenLogRecorder.isLogging() else false,
                    availableUpdate = availableUpdate,
                    query = query
                )
                val rowReady = availableUpdate == null ||
                    query.isNotEmpty() ||
                    playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE) >= 0
                lastRenderedSettingsKey = if (rowReady) settingsKey else null
            }
        }.onFailure { err ->
            android.util.Log.w("ZenTV", "Failed binding settings adapter safely: ${err.message}")
        }
    }

    private fun toggleDiagnosticLogging() {
        val recorder = com.example.diagnostics.ZenLogRecorder
        if (!recorder.isLogging()) {
            recorder.startLogging(applicationContext)
            playerAdapter.updateLoggingState(true)
            lastRenderedSettingsKey = buildCurrentSettingsKey()
            com.example.ui.util.ZenToast.show(
                this,
                getString(R.string.setting_logging_started_toast),
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
            return
        }
        playerAdapter.updateLoggingState(false)
        lastRenderedSettingsKey = buildCurrentSettingsKey()
        val appCtx = applicationContext
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                recorder.stopLoggingAndSave(appCtx)
            }
            val msg = if (result.success) {
                com.example.ui.util.ArabicTypography.formatLatin(
                    this@MainActivity,
                    R.string.setting_logging_saved_toast,
                    result.locationLabel,
                    result.errorCount,
                    result.warningCount
                )
            } else {
                getString(
                    R.string.setting_logging_save_failed_toast,
                    result.errorMessage ?: "Unknown error"
                )
            }
            com.example.ui.util.ZenToast.show(this@MainActivity, msg, com.example.ui.util.ZenToast.LENGTH_LONG)
        }
    }

    private fun finishSettingsFocus(focusGrid: Boolean) {
        val pendingTag = pendingSettingsFocusRowTag
        if (pendingTag != null) {
            restoreSettingsRowFocus(pendingTag)
        } else {
            resetSettingsScrollToTop()
            if (focusGrid && !rvPlayers.hasFocus()) {
                rvPlayers.requestFocus()
            }
        }
    }

    private fun warmUpSettingsDuringSplash() {
        if (isFinishing || isDestroyed || cachedPlayersList != null || settingsLoadJob?.isActive == true) return
        settingsLoadJob = lifecycleScope.launch {
            val players = withContext(Dispatchers.IO) {
                settingsManager.getInstalledVideoPlayers()
            }
            if (isFinishing || isDestroyed) return@launch
            cachedPlayersList = players
            if (currentTab == TAB_SETTINGS) {
                bindSettingsAdapter(players)
                finishSettingsFocus(focusGrid = true)
            }
        }
    }

    private fun loadSettings(focusGrid: Boolean = true) {
        updateContentTopBar()
        refreshAppUpdateIfNeeded()
        val cached = cachedPlayersList
        if (cached != null) {
            bindSettingsAdapter(cached)
            finishSettingsFocus(focusGrid)
            return
        }
        // User tapped Settings before idle pre-warm finished: load PackageManager entries off the main thread
        if (settingsLoadJob?.isActive == true) return
        settingsLoadJob = lifecycleScope.launch {
            val players = withContext(Dispatchers.IO) {
                settingsManager.getInstalledVideoPlayers()
            }
            if (isFinishing || isDestroyed) return@launch
            cachedPlayersList = players
            if (currentTab == TAB_SETTINGS) {
                if (rvPlayers.alpha != 1f) rvPlayers.alpha = 1f
                bindSettingsAdapter(players)
                finishSettingsFocus(focusGrid)
            }
        }
    }

    private fun showMatchesSourcePickerDialog(focusCategoriesImmediately: Boolean = false) {
        if (isFinishing || isDestroyed) return
        if (isOpeningMatchesSourceDialog || activeSettingsDialog?.isShowing == true) return
        isOpeningMatchesSourceDialog = true
        val restoreTag = (rvPlayers.focusedChild?.tag as? String) ?: PlayerAdapter.TAG_MATCH_SOURCE
        pendingSettingsFocusRowTag = restoreTag
        lifecycleScope.launch {
            try {
                val categories = withContext(Dispatchers.IO) {
                    BeinChannelResolver.loadFavoriteCategoryOptions(db)
                }
                if (isFinishing || isDestroyed) return@launch
                if (activeSettingsDialog?.isShowing == true) return@launch
                val sheet = MatchesSourceDialog(
                    context = this@MainActivity,
                    currentBeinCategoryIds = settingsManager.getBeinFavoriteCategoryIds(),
                    favoriteCategories = categories,
                    onCategoriesSaved = { chosenCats ->
                        activeSettingsDialog = null
                        val savedCats = chosenCats.map { SavedBeinCategory(it.id, it.displayTitle) }
                        settingsManager.setBeinFavoriteCategories(savedCats)
                        BeinArabicEpgRepository.prefetchDirectBeinAsync()
                        val effectiveCatName = settingsManager.getBeinFavoriteCategoryName()
                        playerAdapter.updateMatchSource(
                            mode = MatchSourceMode.BEIN_SPORTS_AR,
                            categoryName = effectiveCatName
                        )
                        lastRenderedSettingsKey = buildCurrentSettingsKey()
                        if (savedCats.isEmpty()) {
                            com.example.ui.util.ZenToast.show(
                                this@MainActivity,
                                R.string.bein_no_category_selected_toast,
                                com.example.ui.util.ZenToast.LENGTH_SHORT
                            )
                        }
                        if (currentTab == TAB_SETTINGS) {
                            restoreSettingsRowFocus(pendingSettingsFocusRowTag ?: PlayerAdapter.TAG_MATCH_SOURCE)
                        } else if (currentTab == TAB_MATCHES) {
                            pendingSettingsFocusRowTag = null
                            loadTodayMatches(focusGrid = true)
                        }
                    },
                    onCancelled = {
                        activeSettingsDialog = null
                        if (currentTab == TAB_SETTINGS) {
                            restoreSettingsRowFocus(pendingSettingsFocusRowTag ?: PlayerAdapter.TAG_MATCH_SOURCE)
                        } else {
                            pendingSettingsFocusRowTag = null
                        }
                    }
                )
                activeSettingsDialog = sheet.getDialogForTest()
                sheet.show(focusCategoriesImmediately = focusCategoriesImmediately)
            } finally {
                isOpeningMatchesSourceDialog = false
            }
        }
    }

    private fun showStarterTabPickerDialog() {
        if (isFinishing || isDestroyed) return
        if (isOpeningMatchesSourceDialog || activeSettingsDialog?.isShowing == true) return
        val restoreTag = (rvPlayers.focusedChild?.tag as? String) ?: PlayerAdapter.TAG_STARTER_TAB
        pendingSettingsFocusRowTag = restoreTag
        val sheet = StarterTabPickerDialog(
            context = this,
            currentTab = settingsManager.getStarterTab(),
            onTabSelected = { chosen ->
                activeSettingsDialog = null
                settingsManager.setStarterTab(chosen)
                playerAdapter.updateStarterTab(chosen)
                lastRenderedSettingsKey = buildCurrentSettingsKey()
                restoreSettingsRowFocus(pendingSettingsFocusRowTag ?: PlayerAdapter.TAG_STARTER_TAB)
            },
            onCancelled = {
                activeSettingsDialog = null
                restoreSettingsRowFocus(pendingSettingsFocusRowTag ?: PlayerAdapter.TAG_STARTER_TAB)
            }
        )
        activeSettingsDialog = sheet.getDialogForTest()
        sheet.show()
    }

    private fun showAppUpdateDialog(updateInfo: com.example.data.update.AppUpdateInfo) {
        if (isFinishing || isDestroyed) return
        if (isOpeningMatchesSourceDialog || activeSettingsDialog?.isShowing == true) return
        val restoreTag = if (::rvPlayers.isInitialized) {
            (rvPlayers.focusedChild?.tag as? String) ?: PlayerAdapter.TAG_APP_UPDATE
        } else {
            PlayerAdapter.TAG_APP_UPDATE
        }
        pendingSettingsFocusRowTag = restoreTag
        runCatching {
            val sheet = com.example.ui.dialog.AppUpdateDialog(
                context = this,
                updateInfo = updateInfo,
                onDownloadLaunched = {
                    activeSettingsDialog = null
                },
                onDismissed = {
                    activeSettingsDialog = null
                    restoreSettingsRowFocus(pendingSettingsFocusRowTag ?: PlayerAdapter.TAG_APP_UPDATE)
                }
            )
            activeSettingsDialog = sheet.getDialogForTest()
            sheet.show()
        }.onFailure { err ->
            activeSettingsDialog = null
            android.util.Log.w("ZenTV", "Unable to open AppUpdateDialog safely: ${err.message}")
            com.example.ui.util.ZenToast.show(
                this,
                R.string.update_dialog_failed,
                com.example.ui.util.ZenToast.LENGTH_SHORT
            )
        }
    }

    // ==========================================
    // STREAM PLAYBACK & RETURN RESTORATION
    // ==========================================
    private fun playChannel(channel: Channel) {
        channelPlayJob?.cancel()
        channelPlayJob = null
        val openDeadlineElapsedMs =
            SystemClock.elapsedRealtime() + com.example.player.PlayerActivity.CHANNEL_OPEN_TIMEOUT_MS
        val effectiveUrl = channel.streamUrl
        val isDirectHls = com.example.player.LiveHlsUrlResolver.isProbablyHlsUrl(effectiveUrl)
        // HLS Mode and HLS Proxy are strictly for Stalker portals; play M3U streams directly as authored.
        launchChannelIntent(
            channel = channel,
            resolvedUrl = effectiveUrl,
            fallbackTsUrl = null,
            forceHls = isDirectHls,
            channelOpenDeadlineElapsedMs = openDeadlineElapsedMs
        )
    }

    private fun launchChannelIntent(
        channel: Channel,
        resolvedUrl: String,
        fallbackTsUrl: String?,
        forceHls: Boolean,
        channelOpenDeadlineElapsedMs: Long = 0L
    ) {
        val intent = settingsManager.buildStreamIntent(
            streamUrl = resolvedUrl,
            forceNewTask = true,
            isVod = false,
            streamTitle = channel.name,
            forceLiveM3u8 = forceHls,
            fallbackTsUrl = fallbackTsUrl,
            channelOpenDeadlineElapsedMs = channelOpenDeadlineElapsedMs
        )
        if (intent == null) {
            Log.w("ZenTV", "No player intent available for channel ${channel.name}")
            return
        }

        lastPlayedInStalker = false
        lastPlayedChannelId = channel.id
        lastPlayedChannelOrder = channel.sortOrder
        awaitingPlayerReturn = true
        persistNavigationState(awaitingPlayer = true)
        beginContentFocusLock(if (mainContentContainer.hasFocus()) null else contentFlipper)

        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("ZenTV", "Could not open channel stream ${channel.name}: ${e.message}")
            awaitingPlayerReturn = false
            navPrefs.edit()
                .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
                .remove(KEY_AWAITING_PLAYER_RETURN_TS)
                .apply()
            endContentFocusLock()
        }
    }

    private fun playStalkerStream(
        streamUrl: String,
        headers: Map<String, String>,
        title: String,
        itemId: String,
        position: Int,
        fromFavorites: Boolean,
        isVod: Boolean,
        subtitleUrl: String? = null,
        stalkerContext: com.example.data.stalker.StalkerPlaybackContext? = null,
        channelOpenDeadlineElapsedMs: Long = 0L
    ) {
        val intent = settingsManager.buildStreamIntent(
            streamUrl = streamUrl,
            forceNewTask = true,
            headers = headers,
            isVod = isVod,
            streamTitle = title,
            subtitleUrl = subtitleUrl,
            stalkerContextJson = stalkerContext?.toJsonString(),
            channelOpenDeadlineElapsedMs = if (isVod) 0L else channelOpenDeadlineElapsedMs
        )
        if (intent == null) {
            Log.w("ZenTV", "No player intent available for stream $title")
            return
        }

        val effectiveFromFavorites = fromFavorites ||
            sessionScope == SessionScope.FAVORITES ||
            (homeMode == HomeMode.STALKER && stalkerController.returnToFavoritesOnBack)
        lastPlayedInFavorites = effectiveFromFavorites
        lastPlayedInStalker = !effectiveFromFavorites
        lastPlayedStalkerPos = position
        lastPlayedStalkerId = itemId
        if (effectiveFromFavorites) {
            sessionScope = SessionScope.FAVORITES
            returnToFavoritesOnBack = true
            lastPlayedChannelPos = position
        }
        awaitingPlayerReturn = true
        persistNavigationState(awaitingPlayer = true)
        beginContentFocusLock(if (mainContentContainer.hasFocus()) null else contentFlipper)

        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("ZenTV", "Could not open stream $title: ${e.message}")
            awaitingPlayerReturn = false
            navPrefs.edit()
                .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
                .remove(KEY_AWAITING_PLAYER_RETURN_TS)
                .apply()
            endContentFocusLock()
        }
    }

    private fun clearPersistedNavigationState() {
        lastCategoryPosByPlaylist.clear()
        lastCategoryNameByPlaylist.clear()
        savedScrollStateByTabKey.clear()
        returnToFavoritesOnBack = false
        showingCachedFavoriteCategory = null
        lastSelectedPlaylistPos = RecyclerView.NO_POSITION
        lastSelectedPlaylistId = null
        lastSelectedCategoryPos = RecyclerView.NO_POSITION
        lastSelectedCategoryName = null
        lastSelectedFavPos = RecyclerView.NO_POSITION
        lastSelectedFavId = null
        lastPlayedChannelPos = RecyclerView.NO_POSITION
        lastPlayedChannelId = null
        lastPlayedChannelOrder = -1L
        lastPlayedInFavorites = false
        lastPlayedInStalker = false
        lastPlayedInMatches = false
        lastPlayedMatchPos = RecyclerView.NO_POSITION
        lastPlayedStalkerPos = RecyclerView.NO_POSITION
        lastPlayedStalkerId = null
        navPrefs.edit()
            .remove(KEY_TAB)
            .remove(KEY_HOME_MODE)
            .remove(KEY_SESSION_SCOPE)
            .remove(KEY_LEVEL)
            .remove(KEY_PLAYLIST_ID)
            .remove(KEY_CATEGORY)
            .remove(KEY_RETURN_TO_FAV)
            .remove(KEY_SHOWING_FAV_CAT_ID)
            .remove(KEY_SEARCH)
            .remove(KEY_CHANNEL_POS)
            .remove(KEY_CHANNEL_ID)
            .remove(KEY_CHANNEL_ORDER)
            .remove(KEY_IN_FAV_TAB)
            .remove(KEY_IN_STALKER_TAB)
            .remove(KEY_IN_MATCHES_TAB)
            .remove(KEY_MATCH_POS)
            .remove(KEY_STALKER_POS)
            .remove(KEY_STALKER_ID)
            .remove(KEY_SEL_PLAYLIST_POS)
            .remove(KEY_SEL_PLAYLIST_ID)
            .remove(KEY_SEL_CATEGORY_POS)
            .remove(KEY_SEL_CATEGORY_NAME)
            .remove(KEY_SEL_FAV_POS)
            .remove(KEY_SEL_FAV_ID)
            .remove(KEY_STALKER_STATE)
            .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
            .remove(KEY_AWAITING_PLAYER_RETURN_TS)
            .commit()
    }

    private fun persistNavigationState(awaitingPlayer: Boolean) {
        val stalkerState = if (::stalkerController.isInitialized) {
            stalkerController.exportStateJson()
        } else {
            navPrefs.getString(KEY_STALKER_STATE, null)
        }
        navPrefs.edit()
            .putInt(KEY_TAB, currentTab)
            .putString(KEY_HOME_MODE, homeMode.name)
            .putString(KEY_SESSION_SCOPE, sessionScope.name)
            .putInt(KEY_LEVEL, browseLevel)
            .putString(KEY_PLAYLIST_ID, activePlaylist?.id)
            .putString(KEY_CATEGORY, activeCategory)
            .putBoolean(KEY_RETURN_TO_FAV, returnToFavoritesOnBack)
            .putString(KEY_SHOWING_FAV_CAT_ID, showingCachedFavoriteCategory?.id)
            .putString(KEY_SEARCH, currentSearchQuery)
            .putInt(KEY_CHANNEL_POS, lastPlayedChannelPos)
            .putString(KEY_CHANNEL_ID, lastPlayedChannelId)
            .putLong(KEY_CHANNEL_ORDER, lastPlayedChannelOrder)
            .putBoolean(KEY_IN_FAV_TAB, lastPlayedInFavorites)
            .putBoolean(KEY_IN_STALKER_TAB, lastPlayedInStalker)
            .putBoolean(KEY_IN_MATCHES_TAB, lastPlayedInMatches)
            .putInt(KEY_MATCH_POS, lastPlayedMatchPos)
            .putInt(KEY_STALKER_POS, lastPlayedStalkerPos)
            .putString(KEY_STALKER_ID, lastPlayedStalkerId)
            .putInt(KEY_SEL_PLAYLIST_POS, lastSelectedPlaylistPos)
            .putString(KEY_SEL_PLAYLIST_ID, lastSelectedPlaylistId)
            .putInt(KEY_SEL_CATEGORY_POS, lastSelectedCategoryPos)
            .putString(KEY_SEL_CATEGORY_NAME, lastSelectedCategoryName)
            .putInt(KEY_SEL_FAV_POS, lastSelectedFavPos)
            .putString(KEY_SEL_FAV_ID, lastSelectedFavId)
            .putString(KEY_STALKER_STATE, stalkerState)
            .putBoolean(KEY_AWAITING_PLAYER_RETURN, awaitingPlayer)
            .apply {
                if (awaitingPlayer) {
                    putLong(KEY_AWAITING_PLAYER_RETURN_TS, System.currentTimeMillis())
                } else {
                    remove(KEY_AWAITING_PLAYER_RETURN_TS)
                }
            }
            .apply()
    }

    private fun restoreNavigationState(savedInstanceState: Bundle?) {
        val defaultTab = settingsManager.getStarterTab().tabIndex
        val tab = (savedInstanceState?.getInt(KEY_TAB, defaultTab) ?: navPrefs.getInt(KEY_TAB, defaultTab))
            .coerceIn(TAB_HOME, TAB_SETTINGS)
        val homeModeName = savedInstanceState?.getString(KEY_HOME_MODE) ?: navPrefs.getString(KEY_HOME_MODE, null)
        val restoredHomeMode = runCatching {
            homeModeName?.let { HomeMode.valueOf(it) }
        }.getOrNull() ?: HomeMode.ROOT
        val scopeName = savedInstanceState?.getString(KEY_SESSION_SCOPE) ?: navPrefs.getString(KEY_SESSION_SCOPE, null)
        val level = savedInstanceState?.getInt(KEY_LEVEL, 0) ?: navPrefs.getInt(KEY_LEVEL, 0)
        val playlistId = savedInstanceState?.getString(KEY_PLAYLIST_ID) ?: navPrefs.getString(KEY_PLAYLIST_ID, null)
        val category = savedInstanceState?.getString(KEY_CATEGORY) ?: navPrefs.getString(KEY_CATEGORY, null)
        val returnFav = savedInstanceState?.getBoolean(KEY_RETURN_TO_FAV, false)
            ?: navPrefs.getBoolean(KEY_RETURN_TO_FAV, false)
        val restoredShowingFavCatId = (savedInstanceState?.getString(KEY_SHOWING_FAV_CAT_ID)
            ?: navPrefs.getString(KEY_SHOWING_FAV_CAT_ID, null))?.takeIf { it.isNotBlank() }
        val savedSearch = savedInstanceState?.getString(KEY_SEARCH) ?: navPrefs.getString(KEY_SEARCH, "") ?: ""
        val channelPos = savedInstanceState?.getInt(KEY_CHANNEL_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_CHANNEL_POS, RecyclerView.NO_POSITION)
        val channelId = savedInstanceState?.getString(KEY_CHANNEL_ID)
            ?: navPrefs.getString(KEY_CHANNEL_ID, null)
        val channelOrder = savedInstanceState?.getLong(KEY_CHANNEL_ORDER, 0L)
            ?: navPrefs.getLong(KEY_CHANNEL_ORDER, 0L)
        val inFavTab = savedInstanceState?.getBoolean(KEY_IN_FAV_TAB, false)
            ?: navPrefs.getBoolean(KEY_IN_FAV_TAB, false)
        val inStalkerTab = savedInstanceState?.getBoolean(KEY_IN_STALKER_TAB, false)
            ?: navPrefs.getBoolean(KEY_IN_STALKER_TAB, false)
        val inMatchesTab = savedInstanceState?.getBoolean(KEY_IN_MATCHES_TAB, false)
            ?: navPrefs.getBoolean(KEY_IN_MATCHES_TAB, false)
        val matchPos = savedInstanceState?.getInt(KEY_MATCH_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_MATCH_POS, RecyclerView.NO_POSITION)
        val stalkerPos = savedInstanceState?.getInt(KEY_STALKER_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_STALKER_POS, RecyclerView.NO_POSITION)
        val stalkerId = savedInstanceState?.getString(KEY_STALKER_ID)
            ?: navPrefs.getString(KEY_STALKER_ID, null)
        val selPlaylistPos = savedInstanceState?.getInt(KEY_SEL_PLAYLIST_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_SEL_PLAYLIST_POS, RecyclerView.NO_POSITION)
        val selPlaylistId = savedInstanceState?.getString(KEY_SEL_PLAYLIST_ID)
            ?: navPrefs.getString(KEY_SEL_PLAYLIST_ID, null)
        val selCategoryPos = savedInstanceState?.getInt(KEY_SEL_CATEGORY_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_SEL_CATEGORY_POS, RecyclerView.NO_POSITION)
        val selCategoryName = savedInstanceState?.getString(KEY_SEL_CATEGORY_NAME)
            ?: navPrefs.getString(KEY_SEL_CATEGORY_NAME, null)
        val selFavPos = savedInstanceState?.getInt(KEY_SEL_FAV_POS, RecyclerView.NO_POSITION)
            ?: navPrefs.getInt(KEY_SEL_FAV_POS, RecyclerView.NO_POSITION)
        val selFavId = savedInstanceState?.getString(KEY_SEL_FAV_ID)
            ?: navPrefs.getString(KEY_SEL_FAV_ID, null)
        val stalkerStateJson = savedInstanceState?.getString(KEY_STALKER_STATE)
            ?: navPrefs.getString(KEY_STALKER_STATE, null)
        val stalkerObj = stalkerStateJson?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        val stalkerLevel = stalkerObj?.optInt("level", 0) ?: 0
        val stalkerReturnToFav = stalkerObj?.optBoolean("returnToFavoritesOnBack", false) ?: false

        // Single source of truth: SessionScope determines Favorites vs Home across all restore paths
        val restoredScope = runCatching { scopeName?.let { SessionScope.valueOf(it) } }.getOrNull()
            ?: when {
                tab == TAB_FAVORITES || returnFav || stalkerReturnToFav -> SessionScope.FAVORITES
                tab == TAB_MATCHES -> SessionScope.MATCHES
                tab == TAB_SETTINGS -> SessionScope.SETTINGS
                else -> SessionScope.HOME
            }
        val favoritesLocked = (restoredScope == SessionScope.FAVORITES)

        awaitingPlayerReturn = false
        returnedFromPlayerElapsedMs = SystemClock.elapsedRealtime()
        navPrefs.edit()
            .putBoolean(KEY_AWAITING_PLAYER_RETURN, false)
            .remove(KEY_AWAITING_PLAYER_RETURN_TS)
            .apply()

        lastPlayedChannelPos = channelPos
        lastPlayedChannelId = channelId
        lastPlayedChannelOrder = channelOrder
        lastPlayedInFavorites = inFavTab || favoritesLocked
        lastPlayedInStalker = if (favoritesLocked) false else inStalkerTab
        lastPlayedInMatches = inMatchesTab
        lastPlayedMatchPos = matchPos
        lastPlayedStalkerPos = stalkerPos
        lastPlayedStalkerId = stalkerId
        lastSelectedPlaylistPos = selPlaylistPos
        lastSelectedPlaylistId = selPlaylistId ?: playlistId
        lastSelectedCategoryPos = selCategoryPos
        lastSelectedCategoryName = selCategoryName ?: category
        if (playlistId != null && lastSelectedCategoryName != null) {
            lastCategoryNameByPlaylist[playlistId] = lastSelectedCategoryName!!
            if (selCategoryPos >= 0) {
                lastCategoryPosByPlaylist[playlistId] = selCategoryPos
            }
        }
        lastSelectedFavPos = selFavPos
        lastSelectedFavId = selFavId
        sessionScope = restoredScope
        returnToFavoritesOnBack = favoritesLocked && tab == TAB_HOME
        currentSearchQuery = savedSearch
        if (savedSearch.isNotEmpty()) {
            isRestoringUi = true
            etSearchQuery.setText(savedSearch)
            btnClearSearch.visibility = View.VISIBLE
            isRestoringUi = false
        } else if (MobileScreenHelper.isTelevisionDevice(this)) {
            startupFocusGuardPending = true
            deactivateSearchCursor()
        }

        // Lock navRail, search bar, and contentFlipper descendants immediately BEFORE any async
        // restore or tab swap so Android TV waits calmly with zero flicker until the exited card is ready.
        beginContentFocusLock(contentFlipper, patientReturn = true)

        val fallbackToFavoritesRoot: () -> Unit = {
            clearHomeFavoriteSessionState()
            sessionScope = SessionScope.FAVORITES
            currentTab = TAB_FAVORITES
            setFlipperChildSafely(TAB_FAVORITES)
            navTabHome.isSelected = false
            navTabFavorites.isSelected = true
            navTabMatches.isSelected = false
            navTabSettings.isSelected = false
            updateMobileChromeForTab(TAB_FAVORITES)
            updateMobileTabVisuals(TAB_FAVORITES)
            loadFavorites(
                focusGrid = true,
                restorePosition = if (tab == TAB_FAVORITES) channelPos else selFavPos,
                restoreChannelId = if (tab == TAB_FAVORITES) (stalkerId ?: channelId) else selFavId
            )
        }

        if (tab == TAB_FAVORITES) {
            fallbackToFavoritesRoot()
            return
        }

        if (tab == TAB_MATCHES) {
            homeMode = HomeMode.ROOT
            sessionScope = SessionScope.MATCHES
            currentTab = TAB_MATCHES
            setFlipperChildSafely(TAB_MATCHES)
            navTabHome.isSelected = false
            navTabFavorites.isSelected = false
            navTabMatches.isSelected = true
            navTabSettings.isSelected = false
            updateMobileChromeForTab(TAB_MATCHES)
            updateMobileTabVisuals(TAB_MATCHES)
            loadTodayMatches(focusGrid = true, restorePosition = matchPos)
            return
        }

        if (tab == TAB_SETTINGS) {
            homeMode = HomeMode.ROOT
            sessionScope = SessionScope.SETTINGS
            selectTab(TAB_SETTINGS, focusTarget = true, animateTabSlide = false)
            return
        }

        // tab == TAB_HOME (either Home portal/playlist OR an active Favorites category session)
        if (restoredHomeMode == HomeMode.STALKER) {
            if (favoritesLocked && stalkerLevel < 3) {
                fallbackToFavoritesRoot()
                return
            }
            if (stalkerLevel > 0) {
                homeMode = HomeMode.STALKER
                sessionScope = restoredScope
                returnToFavoritesOnBack = favoritesLocked
                currentTab = TAB_HOME
                setFlipperChildSafely(TAB_HOME)
                navTabHome.isSelected = !favoritesLocked
                navTabFavorites.isSelected = favoritesLocked
                navTabMatches.isSelected = false
                navTabSettings.isSelected = false
                rvPlaylists.visibility = View.GONE
                rvCategories.visibility = View.GONE
                rvChannels.visibility = View.GONE
                layoutPlaylistEmpty.visibility = View.GONE
                rvStalker.visibility = View.VISIBLE
                updateMobileChromeForTab(TAB_HOME)
                updateMobileTabVisuals(if (favoritesLocked) TAB_FAVORITES else TAB_HOME)
                stalkerController.restoreStateFromJson(
                    jsonText = stalkerStateJson,
                    focusGrid = true,
                    fallbackPos = stalkerPos,
                    fallbackId = stalkerId,
                    forceFavoritesScope = favoritesLocked
                )
                return
            }
        }

        if (favoritesLocked && (level != 2 || playlistId.isNullOrBlank() || restoredShowingFavCatId == null)) {
            fallbackToFavoritesRoot()
            return
        }

        currentTab = TAB_HOME
        sessionScope = restoredScope
        returnToFavoritesOnBack = favoritesLocked
        setFlipperChildSafely(TAB_HOME)
        navTabHome.isSelected = !favoritesLocked
        navTabFavorites.isSelected = favoritesLocked
        navTabMatches.isSelected = false
        navTabSettings.isSelected = false
        updateMobileChromeForTab(TAB_HOME)
        updateMobileTabVisuals(if (favoritesLocked) TAB_FAVORITES else TAB_HOME)

        if (level == 0 || playlistId.isNullOrBlank()) {
            loadPlaylists()
            return
        }

        lifecycleScope.launch {
            val playlist = withContext(Dispatchers.IO) { db.getPlaylistById(playlistId) }
            if (playlist == null) {
                if (favoritesLocked) {
                    fallbackToFavoritesRoot()
                } else {
                    selectTab(settingsManager.getStarterTab().tabIndex)
                }
                return@launch
            }
            homeMode = HomeMode.M3U
            activePlaylist = playlist
            if (level == 1) {
                if (favoritesLocked) {
                    fallbackToFavoritesRoot()
                    return@launch
                }
                openPlaylist(
                    playlist = playlist,
                    restoreCategoryPos = lastSelectedCategoryPos,
                    restoreCategoryName = lastSelectedCategoryName,
                    preserveSearch = savedSearch.isNotEmpty(),
                    animateOpen = false
                )
            } else {
                val restoredFavCat = if (restoredShowingFavCatId != null) {
                    withContext(Dispatchers.IO) {
                        db.getFavoriteCategories().firstOrNull { it.id == restoredShowingFavCatId }
                    }
                } else {
                    null
                }
                if (favoritesLocked && restoredFavCat == null) {
                    fallbackToFavoritesRoot()
                    return@launch
                }
                browseLevel = 2
                activeCategory = category
                showingCachedFavoriteCategory = restoredFavCat
                rvPlaylists.visibility = View.GONE
                rvCategories.visibility = View.GONE
                rvStalker.visibility = View.GONE
                rvChannels.visibility = View.VISIBLE
                layoutPlaylistEmpty.visibility = View.GONE
                updateContentTopBar()
                cancelActiveGridAnimationsForReturn()
                if (restoredFavCat != null) {
                    displayCachedM3uFavoriteCategory(
                        favCat = restoredFavCat,
                        focusGrid = true,
                        restorePosition = channelPos,
                        restoreChannelId = channelId,
                        animateOpen = false
                    )
                } else {
                    loadChannelsForActiveSelection(
                        focusGrid = true,
                        restoreScrollPosition = channelPos,
                        restoreChannelId = channelId,
                        restoreSortOrder = channelOrder
                    )
                }
            }
        }
    }

    private fun cancelActiveGridAnimationsForReturn() {
        val activeRv = when {
            currentTab == TAB_MATCHES -> rvMatches
            currentTab == TAB_FAVORITES -> rvFavorites
            currentTab == TAB_HOME && homeMode == HomeMode.STALKER -> rvStalker
            currentTab == TAB_HOME && browseLevel == 2 -> rvChannels
            currentTab == TAB_HOME && browseLevel == 1 -> rvCategories
            else -> rvPlaylists
        }
        ZenMotion.cancelPendingPreDrawAnim(activeRv)
        ZenMotion.cancelViewZeroScale(activeRv)
        activeRv.animate().cancel()
        activeRv.translationX = 0f
        activeRv.translationY = 0f
        activeRv.scaleX = 1f
        activeRv.scaleY = 1f
        activeRv.alpha = 1f
        activeRv.itemAnimator = null
    }

    private fun findLastPlayedViewHolderViewIfAttached(): View? {
        val targetId = lastPlayedChannelId
        return when {
            lastPlayedInMatches && currentTab == TAB_MATCHES && rvMatches.visibility == View.VISIBLE -> {
                if (lastPlayedMatchPos in 0 until matchesAdapter.itemCount) {
                    rvMatches.findViewHolderForAdapterPosition(lastPlayedMatchPos)?.itemView
                } else null
            }
            currentTab == TAB_HOME && homeMode == HomeMode.STALKER && rvStalker.visibility == View.VISIBLE &&
                (lastPlayedInStalker || stalkerController.returnToFavoritesOnBack) -> {
                stalkerController.findAttachedTargetView(lastPlayedStalkerPos, lastPlayedStalkerId)
            }
            lastPlayedInFavorites && currentTab == TAB_FAVORITES && rvFavorites.visibility == View.VISIBLE -> {
                val stkId = lastPlayedStalkerId
                val pos = when {
                    stkId != null -> {
                        val foundStk = favoritesAdapter.findPositionByStalkerFavoriteId(stkId)
                        if (foundStk != RecyclerView.NO_POSITION) foundStk else lastPlayedChannelPos
                    }
                    targetId != null -> {
                        val found = favoritesAdapter.findPositionByChannelId(targetId)
                        if (found != RecyclerView.NO_POSITION) found else lastPlayedChannelPos
                    }
                    else -> lastPlayedChannelPos
                }
                if (pos in 0 until favoritesAdapter.itemCount) {
                    rvFavorites.findViewHolderForAdapterPosition(pos)?.itemView
                } else null
            }
            currentTab == TAB_HOME && homeMode == HomeMode.M3U && browseLevel == 2 && rvChannels.visibility == View.VISIBLE -> {
                val adapterCount = rvChannels.adapter?.itemCount ?: 0
                val pos = if (targetId != null) {
                    val found = if (rvChannels.adapter === cachedCategoryAdapter) {
                        cachedCategoryAdapter.currentList.indexOfFirst { it.id == targetId }
                    } else {
                        channelAdapter.findPositionByChannelId(targetId)
                    }
                    if (found != RecyclerView.NO_POSITION && found >= 0) found else lastPlayedChannelPos
                } else {
                    lastPlayedChannelPos
                }
                if (pos in 0 until adapterCount) {
                    rvChannels.findViewHolderForAdapterPosition(pos)?.itemView
                } else null
            }
            else -> null
        }
    }

    private fun isCurrentFocusOnLastPlayedTarget(): Boolean {
        val targetView = findLastPlayedViewHolderViewIfAttached() ?: return false
        return targetView.hasFocus()
    }

    private fun restoreLastPlayedFocus(isPlayerReturn: Boolean = false) {
        val targetId = lastPlayedChannelId
        if (lastPlayedInMatches && currentTab == TAB_MATCHES) {
            if (matchesAdapter.itemCount > 0) {
                val safePos = lastPlayedMatchPos.coerceIn(0, matchesAdapter.itemCount - 1)
                scrollToPositionAndFocus(rvMatches, safePos)
            } else if (!isPlayerReturn || unfilteredMatches.isEmpty()) {
                loadTodayMatches(focusGrid = true, restorePosition = lastPlayedMatchPos)
            }
        } else if (currentTab == TAB_HOME && homeMode == HomeMode.STALKER && rvStalker.visibility == View.VISIBLE &&
            (lastPlayedInStalker || stalkerController.returnToFavoritesOnBack)
        ) {
            stalkerController.restoreFocus(lastPlayedStalkerPos, lastPlayedStalkerId)
        } else if (lastPlayedInFavorites && currentTab == TAB_FAVORITES && rvFavorites.visibility == View.VISIBLE) {
            val stkId = lastPlayedStalkerId
            val pos = when {
                stkId != null -> {
                    val foundStk = favoritesAdapter.findPositionByStalkerFavoriteId(stkId)
                    if (foundStk != RecyclerView.NO_POSITION) foundStk else lastPlayedChannelPos
                }
                targetId != null -> {
                    val found = favoritesAdapter.findPositionByChannelId(targetId)
                    if (found != RecyclerView.NO_POSITION) found else lastPlayedChannelPos
                }
                else -> lastPlayedChannelPos
            }
            if (pos >= 0 && favoritesAdapter.itemCount > 0) {
                scrollToPositionAndFocus(rvFavorites, pos)
            } else if (!patientReturnFocusLockActive || (favoritesAdapter.itemCount > 0 && pos < 0)) {
                endContentFocusLock()
            }
        } else if (currentTab == TAB_HOME && homeMode == HomeMode.M3U && browseLevel == 2 && rvChannels.visibility == View.VISIBLE) {
            val count = rvChannels.adapter?.itemCount ?: 0
            val pos = if (targetId != null) {
                val found = if (rvChannels.adapter === cachedCategoryAdapter) {
                    cachedCategoryAdapter.currentList.indexOfFirst { it.id == targetId }
                } else {
                    channelAdapter.findPositionByChannelId(targetId)
                }
                if (found != RecyclerView.NO_POSITION && found >= 0) found else lastPlayedChannelPos
            } else {
                lastPlayedChannelPos
            }
            if (pos >= 0 && count > 0) {
                scrollToPositionAndFocus(rvChannels, pos)
            } else if (!patientReturnFocusLockActive || (count > 0 && pos < 0)) {
                endContentFocusLock()
            }
        } else {
            endContentFocusLock()
        }
    }

    private fun scrollToPositionAndFocus(rv: RecyclerView, position: Int) {
        val count = rv.adapter?.itemCount ?: 0
        val isPatientWait = patientReturnFocusLockActive
        if (position !in 0 until count) {
            // During patient player return, keep waiting calmly while remaining pages load
            // instead of dropping focus early when page 1 doesn't contain the target yet.
            if (!isPatientWait) {
                endContentFocusLock()
            }
            return
        }
        activeScrollFocusCleanup?.invoke()
        activeScrollFocusCleanup = null
        val waitToken = ++pendingScrollFocusGeneration
        val timeoutMs = if (isPatientWait) PATIENT_RETURN_FOCUS_WAIT_MS else NORMAL_SCROLL_FOCUS_WAIT_MS
        val existingView = rv.findViewHolderForAdapterPosition(position)?.itemView
        if (existingView != null && rv.isAttachedToWindow && existingView.isFocusable) {
            prepareContentFlipperForTargetFocus()
            if (existingView.hasFocus() || existingView.requestFocus()) {
                rv.post {
                    if (!isFinishing && !isDestroyed && waitToken == pendingScrollFocusGeneration) {
                        endContentFocusLock()
                    }
                }
                return
            } else if (isPatientWait && ::contentFlipper.isInitialized) {
                contentFlipper.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
        rv.scrollToPosition(position)
        val tryFocusAndUnlock: (Boolean) -> Boolean = { allowFallback ->
            if (isFinishing || isDestroyed || !rv.isAttachedToWindow) {
                endContentFocusLock()
                true
            } else {
                val holder = rv.findViewHolderForAdapterPosition(position)
                val targetView = holder?.itemView
                if (targetView != null && targetView.isFocusable) {
                    prepareContentFlipperForTargetFocus()
                    val touchModeCannotFocus = targetView.isInTouchMode && !targetView.isFocusableInTouchMode
                    val focused = if (touchModeCannotFocus) true else (targetView.hasFocus() || targetView.requestFocus())
                    if (focused || allowFallback) {
                        if (!focused) focusFirstVisibleItemOrRv(rv)
                        endContentFocusLock()
                        true
                    } else {
                        if (isPatientWait && ::contentFlipper.isInitialized) {
                            contentFlipper.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        }
                        false
                    }
                } else if (allowFallback) {
                    prepareContentFlipperForTargetFocus()
                    focusFirstVisibleItemOrRv(rv)
                    endContentFocusLock()
                    true
                } else {
                    false
                }
            }
        }
        rv.post {
            if (waitToken != pendingScrollFocusGeneration) return@post
            if (tryFocusAndUnlock(false)) return@post
            rv.layoutManager?.scrollToPosition(position)
            var finished = false
            lateinit var layoutListener: View.OnLayoutChangeListener
            lateinit var pollRunnable: Runnable
            lateinit var timeoutRunnable: Runnable
            val cleanup = {
                rv.removeOnLayoutChangeListener(layoutListener)
                rv.removeCallbacks(pollRunnable)
                rv.removeCallbacks(timeoutRunnable)
                if (waitToken == pendingScrollFocusGeneration) {
                    activeScrollFocusCleanup = null
                }
            }
            activeScrollFocusCleanup = cleanup
            timeoutRunnable = Runnable {
                if (finished || waitToken != pendingScrollFocusGeneration) return@Runnable
                finished = true
                cleanup()
                tryFocusAndUnlock(true)
            }
            pollRunnable = Runnable {
                if (finished || waitToken != pendingScrollFocusGeneration) return@Runnable
                rv.layoutManager?.scrollToPosition(position)
                if (tryFocusAndUnlock(false)) {
                    finished = true
                    cleanup()
                } else {
                    rv.postDelayed(pollRunnable, SCROLL_FOCUS_POLL_INTERVAL_MS)
                }
            }
            layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (finished || waitToken != pendingScrollFocusGeneration) return@OnLayoutChangeListener
                if (tryFocusAndUnlock(false)) {
                    finished = true
                    cleanup()
                }
            }
            rv.addOnLayoutChangeListener(layoutListener)
            rv.postDelayed(pollRunnable, SCROLL_FOCUS_POLL_INTERVAL_MS)
            rv.postDelayed(timeoutRunnable, timeoutMs)
        }
    }

    // ==========================================
    // STORAGE PERMISSION
    // ==========================================
    private fun checkAndRequestStoragePermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasAccess = try {
                    Environment.isExternalStorageManager()
                } catch (_: Throwable) {
                    false
                }
                if (!hasAccess) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        try {
                            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        } catch (_: Exception) {}
                    }
                }
            } else {
                val readPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                val writePerm = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                if (readPerm != PackageManager.PERMISSION_GRANTED || writePerm != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                        1001
                    )
                }
            }
        } catch (_: Throwable) {
            // Gracefully ignore in testing or restricted environments
        }
    }

    private fun trimActivityMemoryCaches(fullTrim: Boolean, keepActiveFav: Boolean) {
        if (::cachedCategoriesByPlaylist.isInitialized) {
            cachedCategoriesByPlaylist.evictAll()
        }
        if (::cachedM3uFavChannelsByCatId.isInitialized) {
            val activeFavId = if (keepActiveFav) showingCachedFavoriteCategory?.id else null
            if (activeFavId == null) {
                cachedM3uFavChannelsByCatId.evictAll()
            } else {
                cachedM3uFavChannelsByCatId.snapshot().keys.forEach { key ->
                    if (key != activeFavId) cachedM3uFavChannelsByCatId.remove(key)
                }
            }
        }
        if (fullTrim || currentTab != TAB_SETTINGS) {
            cachedPlayersList = null
        }
        if ((fullTrim && !keepActiveFav && !awaitingPlayerReturn) || currentTab != TAB_MATCHES) {
            unfilteredMatches = emptyList()
            lastRenderedMatchesKey = null
        }
        if (fullTrim || currentTab != TAB_HOME || homeMode != HomeMode.ROOT) {
            cachedPlaylists = null
            cachedPortals = null
            unfilteredHomeSources = emptyList()
        }
        if ((fullTrim && !keepActiveFav) || (currentTab != TAB_FAVORITES && !isViewingFavoriteSession())) {
            cachedFavoriteCategories = null
            unfilteredFavoritesData = null
            favoritesLoaded = false
            favoritesDirty = true
        }
    }

    // ==========================================
    // LOW-RAM MEMORY TRIMMING (1GB MiTV STICK)
    // ==========================================
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        TvImageLoader.get(this).trimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            val fullTrim = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            trimActivityMemoryCaches(fullTrim = fullTrim, keepActiveFav = level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            SQLiteDatabase.releaseMemory()
            if (NetworkClients.isPoolInitialized()) {
                Thread { NetworkClients.evictAllIfInitialized() }.apply {
                    isDaemon = true
                    start()
                }
            }
            if (::rvPlaylists.isInitialized && rvPlaylists.visibility != View.VISIBLE) {
                rvPlaylists.recycledViewPool.clear()
            }
            if (::rvCategories.isInitialized && rvCategories.visibility != View.VISIBLE) {
                rvCategories.recycledViewPool.clear()
            }
            if (::rvChannels.isInitialized && (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || rvChannels.visibility != View.VISIBLE)) {
                pagedChannelsPool.clear()
                cachedFavChannelsPool.clear()
            }
            if (::rvFavorites.isInitialized && (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || currentTab != TAB_FAVORITES)) {
                rvFavorites.recycledViewPool.clear()
            }
            if (::stalkerController.isInitialized) {
                stalkerController.clearPoolOnTrim(
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || currentTab != TAB_HOME || homeMode != HomeMode.STALKER
                )
            }
            if (::rvMatches.isInitialized && (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || currentTab != TAB_MATCHES)) {
                rvMatches.recycledViewPool.clear()
            }
            if (::rvPlayers.isInitialized && (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || currentTab != TAB_SETTINGS)) {
                rvPlayers.recycledViewPool.clear()
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }
}
