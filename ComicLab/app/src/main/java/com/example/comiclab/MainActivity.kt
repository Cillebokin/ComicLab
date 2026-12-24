package com.example.comiclab

import com.example.comiclab.core.reader.ExportDocumentJournal
import com.example.comiclab.core.reader.ReaderDerivationPrivacy

import com.example.comiclab.ui.browser.organize.ComicOrganizeController
import com.example.comiclab.ui.browser.refresh.DirectoryRefreshController
import com.example.comiclab.core.concurrent.LatestTaskDispatcher
import com.example.comiclab.ui.browser.toolbar.RoundedPopupMenuItem
import com.example.comiclab.ui.browser.toolbar.SortAndSearchController
import com.example.comiclab.ui.browser.toolbar.showRoundedPopupMenu
import com.example.comiclab.ui.browser.panels.SidePanelController
import com.example.comiclab.ui.common.SystemBars
import com.example.comiclab.ui.common.createRounded
import com.example.comiclab.ui.common.showRounded
import com.example.comiclab.ui.common.showRoundedContent

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.format.Formatter
import android.view.View
import android.view.ViewStub
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.PrefsGateway
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.core.reader.translation.TranslationModels
import com.example.comiclab.core.nas.NasDirectoryEntry
import com.example.comiclab.core.nas.NasFailureClassifier
import com.example.comiclab.core.nas.NasFailureDetails
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.nas.NasDownloadCancellation
import com.example.comiclab.core.nas.NasPublicDownloadPartJournal
import com.example.comiclab.core.nas.NasArchiveSource
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasShareDirectoryBrowser
import com.example.comiclab.core.nas.NasShareProfile
import com.example.comiclab.core.nas.NasShareStore
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ebook.ReaderFileType
import com.example.comiclab.ui.browser.FileListAdapter
import com.example.comiclab.ui.browser.HomeBookAction
import com.example.comiclab.ui.browser.HomeContent
import com.example.comiclab.ui.browser.NasFileListAdapter
import com.example.comiclab.ui.browser.panels.captureOrdinaryBookTarget
import com.example.comiclab.ui.browser.panels.captureOrdinaryDirectoryTarget
import com.example.comiclab.ui.reader.enhance.ArchiveEnhancementDialog
import com.example.comiclab.ui.reader.translation.ArchiveTranslationDialog
import com.example.comiclab.core.archive.ComicConversionTarget
import com.example.comiclab.ui.reader.conversion.ComicFormatConversionDialog
import com.example.comiclab.ui.browser.DirectoryBrowserController
import com.example.comiclab.ui.browser.DirectoryChildCountCache
import com.example.comiclab.ui.browser.DirectoryScrollStateCache
import com.example.comiclab.ui.browser.FileListScrollState
import com.example.comiclab.ui.browser.model.FileItem
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacyAccessGuard.PRIVACY_VIRTUAL_ROOT_PATH
import com.example.comiclab.ui.privacy.PrivacyAuthDialogController
import com.example.comiclab.ui.privacy.PrivacyPullDownLayout
import com.example.comiclab.ui.privacy.PrivacySessionManager
import com.example.comiclab.ui.privacy.ReaderSourcePrivacy
import com.example.comiclab.ui.browser.transfer.FileTransferController
import com.example.comiclab.ui.browser.transfer.FileTransferWorkflowController
import com.example.comiclab.ui.browser.transfer.FileTransferMetadataUpdatePolicy
import com.example.comiclab.ui.browser.transfer.FileTransferMode
import com.example.comiclab.ui.browser.transfer.PendingFileTransfer
import com.example.comiclab.core.transfer.DirectoryFileTree
import com.example.comiclab.core.transfer.DirectoryTransferOperations
import com.example.comiclab.core.transfer.FileOperationProgress
import com.example.comiclab.core.transfer.FileOperationProgressPolicy
import com.example.comiclab.core.transfer.FileTransferOperations
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    internal data class FileOperationProgressViews(
        val dialog: AlertDialog,
        val status: TextView,
        val progressBar: ProgressBar,
        val count: TextView
    )

    private lateinit var linearLayoutPath: View
    private lateinit var linearLayoutTool: View
    private lateinit var fileListPanel: View
    private lateinit var homeContentRoot: View
    private lateinit var homeContent: HomeContent
    private lateinit var listView: ListView
    private lateinit var privacyPullDownLayout: PrivacyPullDownLayout
    private lateinit var etPath: EditText
    private lateinit var privacyEmptyView: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var btnIncognitoMode: ImageButton
    private lateinit var btnHelp: ImageButton
    private lateinit var btnOptions: ImageButton
    private lateinit var btnSort: ImageButton
    private lateinit var btnClassify: ImageButton
    private lateinit var btnSearch: ImageButton
    private lateinit var btnReadingHistory: ImageButton
    private lateinit var btnFavoriteComics: ImageButton
    private lateinit var btnFavoritePaths: ImageButton
    private lateinit var btnPasteFile: ImageButton
    private lateinit var btnCreateTransferDirectory: ImageButton
    private lateinit var btnExitFileTransfer: ImageButton
    private lateinit var btnTransferParent: ImageButton
    private lateinit var readingHistoryScrim: View
    private lateinit var nasPathStateSink: TextView
    private lateinit var nasEmptyState: View
    private lateinit var nasEmptyPlaceholder: View
    private lateinit var nasBrowserContent: View
    private lateinit var nasEmptyTitle: TextView
    private lateinit var nasEmptyMessage: TextView
    private lateinit var btnNasManageShares: Button
    private lateinit var nasDirectoryListView: ListView
    private lateinit var nasLoadingPanel: View
    private lateinit var nasDirectoryBody: View
    private lateinit var nasStatusPanel: View
    private lateinit var tvNasBrowserStatus: TextView
    private lateinit var tvNasEmptyHint: TextView
    private lateinit var btnNasRetry: Button
    private lateinit var btnNasCacheManagement: TextView
    private lateinit var btnNasCacheManagementEmpty: TextView
    private lateinit var btnNasSwitchShare: TextView
    private lateinit var sourceSwitchDock: View
    private lateinit var sourceSwitchTrack: View
    private lateinit var sourceSwitchThumb: View
    private lateinit var sourceSwitchButtons: View
    private lateinit var sourceNasButton: View
    private lateinit var sourceHomeButton: View
    private lateinit var sourceLocalButton: View
    private lateinit var sourceNasIcon: ImageView
    private lateinit var sourceHomeIcon: ImageView
    private lateinit var sourceLocalIcon: ImageView
    private lateinit var sourceNasLabel: TextView
    private lateinit var sourceHomeLabel: TextView
    private lateinit var sourceLocalLabel: TextView
    private var sourceSwitchLayoutListener: View.OnLayoutChangeListener? = null
    private var scrimAccessibilityListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private lateinit var fileListAdapter: FileListAdapter
    private lateinit var nasFileListAdapter: NasFileListAdapter

    private val fileItems = mutableListOf<FileItem>()
    private val nasDirectoryItems = mutableListOf<NasDirectoryEntry>()
    private val directoryLoadExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue()
    )
    private val latestDirectoryLoadDispatcher = LatestTaskDispatcher(directoryLoadExecutor)
    private val directoryChildCountExecutor = Executors.newSingleThreadExecutor()
    private val privacyMarkExecutor = Executors.newSingleThreadExecutor()
    private val directoryChildCountCache = DirectoryChildCountCache()
    private val directoryScrollStateCache = DirectoryScrollStateCache()
    private val privacyScrollStateCache = DirectoryScrollStateCache()
    private val pendingDirectoryChildCountPaths = Collections.synchronizedSet(
        mutableSetOf<DirectoryBrowserController.ChildCountRequest>()
    )
    private val classifyExecutor = Executors.newSingleThreadExecutor()
    private val fileTransferExecutor = Executors.newSingleThreadExecutor()
    private val nasDirectoryExecutor = Executors.newCachedThreadPool()
    private var nasDirectoryRequest: Future<*>? = null
    private var displayedNasDirectory: Pair<NasShareProfile, String>? = null
    private val nasDownloadExecutor = Executors.newSingleThreadExecutor()
    private val nasCacheExecutor = Executors.newSingleThreadExecutor()
    private val directoryLoadGeneration = AtomicInteger(0)
    private val nasDirectoryLoadGeneration = AtomicInteger(0)
    private val directoryBrowserController = DirectoryBrowserController(
        STORAGE_ROOT_PATH,
        latestDirectoryLoadDispatcher,
        directoryChildCountExecutor,
        directoryLoadGeneration,
        directoryChildCountCache,
        directoryScrollStateCache,
        pendingDirectoryChildCountPaths,
        this,
        privacyScrollStateCache
    )
    private val classifyGeneration = AtomicInteger(0)
    private val sidePanelController = SidePanelController(
        activity = this,
        scrimProvider = { readingHistoryScrim },
        onOpenMangaPreview = { file ->
            if (NasCachedArchiveStore.isMissingCacheFile(this, file)) reopenNasArchive(file)
            else openMangaPreview(file)
        },
        onJumpToDirectory = { path ->
            val file = File(path)
            if (NasCachedArchiveStore.isCacheFile(this, file)) reopenNasArchive(file, openArchive = false)
            else openDirectoryContainingTarget(path)
        },
        onNavigateToDirectory = { path -> navigateFromSidePanel(path) },
        onListChanged = { notifyListChanged() }
    )
    private val comicOrganizeController = ComicOrganizeController(
        activity = this,
        classifyExecutor = classifyExecutor,
        classifyGeneration = classifyGeneration,
        currentPathProvider = { currentPath },
        openManageAllFilesAccessSettings = { openManageAllFilesAccessSettings() },
        captureFileListScrollState = { captureFileListScrollState() },
        showMessageText = { message -> showMessage(message) },
        reloadCurrentDirectory = { loadCurrentDirectory() },
        reloadCurrentDirectoryWithScrollState = { state -> loadCurrentDirectory(scrollStateToRestore = state) }
    )
    private val sortAndSearchController = SortAndSearchController(
        activity = this,
        prefsProvider = { prefs },
        sortAnchorProvider = { btnSort },
        currentPathProvider = { currentPath },
        openManageAllFilesAccessSettings = { openManageAllFilesAccessSettings() },
        reloadCurrentDirectory = { loadCurrentDirectory() }
    )
    private val directoryRefreshController = DirectoryRefreshController(
        activity = this,
        listViewOrNull = { if (::listView.isInitialized) listView else null },
        pathInputProvider = { etPath },
        fileItems = fileItems,
        fileListAdapterProvider = { fileListAdapter },
        directoryBrowserController = directoryBrowserController,
        directoryLoadGeneration = directoryLoadGeneration,
        sortOrderProvider = { sortAndSearchController.currentDirectorySortOrder() },
        currentPathProvider = { currentPath },
        applyResolvedPath = ::applyCurrentPath,
        notifyListChanged = { notifyListChanged() },
        onDirectoryDisplayed = { path -> onDirectoryDisplayed(path) },
        isLocalPageActive = { isLocalPageSelected }
    )
    internal enum class MainPage {
        HOME,
        LOCAL,
        NAS
    }
    private var privacyBrowserActive = false
    private var replacingPrivateBrowser = false
    private var privacyBrowserPresentation = 0L
    private var waitingForSafePrivacyDraw = false
    private var safePrivacyDrawScheduled = false
    private var safePrivacyDrawListener: OneShotPreDrawListener? = null
    private var isActivityResumed = false
    private var pendingNormalReturnPath: String? = null
    private var localDirectoryInvalidatedWhileHidden = false
    private var localDirectoryLoadInProgress = false
    private var privacyAuthVisible = false
    private val privacyAuth by lazy {
        PrivacyAuthDialogController(this) { visible ->
            privacyAuthVisible = visible
            updatePrivacyWindowProtection()
        }
    }
    private val privacyLockListener = PrivacySessionManager.Listener { onPrivacyBrowserLocked() }
    private var privacyMarksListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val detachedNormalPasteListener: (List<File>) -> Unit = ::refreshAfterDetachedNormalPaste
    private var displayedPrivacyMarks = emptySet<String>()
    private var browserItemMenu: BottomSheetDialog? = null
    private var organizeMenu: PopupWindow? = null
    private var createFolderDialog: AlertDialog? = null
    private val browserOperationDialogs = mutableSetOf<AlertDialog>()
    private var browserInitialized = false
    private var skipNextResumeDirectoryReload = false
    private var pendingCenterTargetPath: String? = null
    private var pendingCenterTargetPrivacyEpoch: Long? = null
    @Volatile
    private var selectedPage: MainPage = MainPage.HOME
    private val isLocalPageSelected: Boolean
        get() = selectedPage == MainPage.LOCAL
    private val isNasSourceSelected: Boolean
        get() = selectedPage == MainPage.NAS
    private var sourceTransitionGeneration = 0
    private var lastHomeKnownStoragePermission: Boolean? = null
    private var homeOpenGeneration = 0
    private var activeHomeOpen: HomeOpenOperation? = null
    private var pendingLocalDownloadDirectory: File? = null
    private var currentPath = STORAGE_ROOT_PATH

    private data class HomeOpenOperation(
        val generation: Int,
        val epoch: Long,
        val target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
        val action: HomeBookAction,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var future: Future<*>? = null,
        @Volatile var launched: Boolean = false
    )

    private sealed interface HomeOpenOutcome {
        data class Ready(
            val directRead: Boolean,
            val finalVersion: ComicLabProgressFileVersion
        ) : HomeOpenOutcome

        data object ItemChangedOrMissing : HomeOpenOutcome
        data object Failed : HomeOpenOutcome
    }

    internal enum class NasOpenOrigin {
        HOME,
        BROWSER
    }

    internal enum class NasOpenPurpose {
        HOME_HISTORY_OPEN,
        HOME_FAVORITE_OPEN,
        BROWSER_OPEN
    }

    internal data class NasPreparedOpenResult(
        val file: File,
        val hasSavedProgress: Boolean
    )

    internal data class NasReopenOptions(
        val origin: NasOpenOrigin = NasOpenOrigin.BROWSER,
        val purpose: NasOpenPurpose = NasOpenPurpose.BROWSER_OPEN,
        val onHomeReady: ((NasPreparedOpenResult) -> Unit)? = null
    )

    internal data class NasArchiveOpenRequest(
        val actionGeneration: Int,
        val origin: NasOpenOrigin,
        val purpose: NasOpenPurpose,
        val shareId: String,
        val host: String,
        val shareName: String,
        val username: String,
        val directory: String,
        val relativePath: String,
        val expectedVersionSizeBytes: Long? = null,
        val expectedVersionModifiedAt: Long? = null,
        val isNewVersion: Boolean = false,
        val privacyEpoch: Long?,
        val onHomeReady: ((NasPreparedOpenResult) -> Unit)? = null
    ) {
        fun matchesProfile(profile: NasShareProfile): Boolean =
            profile.id == shareId &&
                profile.host == host &&
                profile.shareName == shareName &&
                profile.username == username
    }

    private var currentNasRelativePath = ""
    private var selectedNasProfile: NasShareProfile? = null
    private var pendingNasArchiveReopen: NasArchiveReopen? = null
    private data class NasArchiveReopen(
        val file: File,
        val source: NasArchiveSource,
        val directory: String,
        val profile: NasShareProfile,
        val actionGeneration: Int,
        val privacyEpoch: Long?,
        val origin: NasOpenOrigin,
        val purpose: NasOpenPurpose,
        val onHomeReady: ((NasPreparedOpenResult) -> Unit)? = null
    )
    private var availableNasProfiles: List<NasShareProfile> = emptyList()
    private var nasDirectoryLoadInProgress = false
    private var nasDownloadInProgress = false
    private var nasDownloadGeneration = 0
    private var nasActionGeneration = 0
    private var activeNasActionGeneration: Int? = null
    private var nasInteractionDialog: AlertDialog? = null
    private var nasInteractionDialogInput: EditText? = null
    private var nasActivityForeground = false
    private var preservingPendingNasReopenOnSwitch = false
    private var nasDownloadCancellation: NasDownloadCancellation? = null
    private var nasDownloadProgressDialog: AlertDialog? = null
    private var nasDownloadProgressStatus: TextView? = null
    private var nasDownloadProgressBar: ProgressBar? = null
    private var nasDownloadProgressCount: TextView? = null
    private var nasDownloadLastProgressUpdateAt = 0L
    private var nasCacheManagementInProgress = false
    private var nasCacheClearDialog: AlertDialog? = null
    private var nasCachedArchivePickerDialog: AlertDialog? = null
    private var nasCachedArchiveActionDialog: AlertDialog? = null
    private var nasCacheDeleteConfirmDialog: AlertDialog? = null
    private var interruptedExportNotice: AlertDialog? = null
    private var isNasProfileChooserShowing = false

    private sealed interface NasDirectoryLoadResult {
        data class Loaded(val entries: List<NasDirectoryEntry>) : NasDirectoryLoadResult
        data object PasswordUnavailable : NasDirectoryLoadResult
        data class Failed(val failure: NasFailureDetails) : NasDirectoryLoadResult
    }

    private sealed interface NasDownloadResult {
        data class Completed(
            val file: File,
            val openForReading: Boolean,
            val hasSavedProgress: Boolean = false
        ) : NasDownloadResult
        data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : NasDownloadResult
        data object Cancelled : NasDownloadResult
        data object RemoteVersionChanged : NasDownloadResult
        data object InvalidLocalPath : NasDownloadResult
        data class Failed(
            val exception: Exception,
            val failure: NasFailureDetails
        ) : NasDownloadResult
    }

    private sealed interface NasCacheClearOutcome {
        data class Completed(val result: NasShareArchiveDownloader.CacheClearResult) : NasCacheClearOutcome
        data class Failed(val exception: Exception) : NasCacheClearOutcome
    }

    private sealed interface NasCachedArchiveDeleteOutcome {
        data class Completed(val bytesFreed: Long) : NasCachedArchiveDeleteOutcome
        data class Failed(val exception: Exception) : NasCachedArchiveDeleteOutcome
    }


    private val fileTransferController = FileTransferController()
    private val pendingFileTransfer: PendingFileTransfer?
        get() = fileTransferController.pendingTransfer
    private val isFileTransferInProgress: Boolean
        get() = fileTransferController.isTransferInProgress
    private val browserPendingTransfer: PendingFileTransfer?
        get() = pendingFileTransfer?.takeUnless { transfer ->
            transfer.privacyEpoch?.let { !PrivacySessionManager.isCurrentSession(it) } == true
        }
    private val isBrowserTransferInProgress: Boolean
        get() = isFileTransferInProgress && browserPendingTransfer != null

    private val fileTransferWorkflowController by lazy(LazyThreadSafetyMode.NONE) {
        FileTransferWorkflowController(
            activity = this,
            stateController = fileTransferController,
            executor = fileTransferExecutor,
            showProgressCallback = { showFileOperationProgress() },
            createProgressReporterCallback = { views ->
                createFileOperationProgressReporter(views)
            },
            dismissProgressCallback = { views -> dismissFileOperationProgress(views) },
            currentPathProvider = { currentPath },
            captureScrollState = { captureFileListScrollState() },
            loadDirectory = { scrollState ->
                loadCurrentDirectory(scrollStateToRestore = scrollState)
            },
            invalidateChildCount = { directory -> invalidateDirectoryChildCount(directory) },
            showMessageCallback = { message -> showMessage(message) },
            updateToolbarCallback = { updateFileTransferToolbar() }
        )
    }

    private val prefs by lazy {
        PrefsGateway.open(this, PREFS_NAME)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        SystemBars.fitContentBelowSystemBars(
            this,
            findViewById<View>(R.id.main),
            findViewById<View>(R.id.statusBarBackground),
            statusBarColorResId = R.color.comiclab_file_picker_background,
            lightStatusBars = true
        )

        linearLayoutPath = findViewById(R.id.linearLayoutPath)
        linearLayoutTool = findViewById(R.id.linearLayoutTool)
        fileListPanel = findViewById(R.id.fileListPanel)
        listView = findViewById(R.id.listFiles)
        privacyPullDownLayout = findViewById(R.id.privacyPullDownLayout)
        privacyPullDownLayout.canTriggerPullDown = { canUnlockPrivacyFromBrowser() && !privacyAuthVisible }
        privacyPullDownLayout.onPullDownTriggered = {
            if (canUnlockPrivacyFromBrowser()) {
                privacyAuth.showUnlockPrompt { epoch ->
                    if (canUnlockPrivacyFromBrowser()) enterPrivacyBrowser(epoch)
                }
            }
        }
        etPath = findViewById(R.id.etPath)
        privacyEmptyView = findViewById(R.id.tvPrivacyBrowserEmpty)
        btnBack = findViewById(R.id.btnBack)
        btnIncognitoMode = findViewById(R.id.btnIncognitoMode)
        btnHelp = findViewById(R.id.btnHelp)
        btnOptions = findViewById(R.id.btnOptions)
        btnSort = findViewById(R.id.btnSort)
        btnClassify = findViewById(R.id.btnClassify)
        btnSearch = findViewById(R.id.btnSearch)
        btnReadingHistory = findViewById(R.id.btnReadingHistory)
        btnFavoriteComics = findViewById(R.id.btnFavoriteComics)
        btnFavoritePaths = findViewById(R.id.btnFavoritePaths)
        btnPasteFile = findViewById(R.id.btnPasteFile)
        btnCreateTransferDirectory = findViewById(R.id.btnCreateTransferDirectory)
        btnExitFileTransfer = findViewById(R.id.btnExitFileTransfer)
        btnTransferParent = findViewById(R.id.btnTransferParent)
        readingHistoryScrim = findViewById(R.id.readingHistoryScrim)
        nasPathStateSink = findViewById(R.id.nasPathStateSink)
        nasEmptyState = findViewById(R.id.nasEmptyState)
        nasEmptyPlaceholder = findViewById(R.id.nasEmptyPlaceholder)
        nasBrowserContent = findViewById(R.id.nasBrowserContent)
        nasEmptyTitle = findViewById(R.id.tvNasEmptyTitle)
        nasEmptyMessage = findViewById(R.id.tvNasEmptyMessage)
        btnNasManageShares = findViewById(R.id.btnNasManageShares)
        nasDirectoryListView = findViewById(R.id.listNasFiles)
        nasLoadingPanel = findViewById(R.id.nasLoadingPanel)
        nasDirectoryBody = findViewById(R.id.nasDirectoryBody)
        nasStatusPanel = findViewById(R.id.nasStatusPanel)
        tvNasBrowserStatus = findViewById(R.id.tvNasBrowserStatus)
        tvNasEmptyHint = findViewById(R.id.tvNasEmptyHint)
        btnNasRetry = findViewById(R.id.btnNasRetry)
        btnNasCacheManagement = findViewById(R.id.btnNasCacheManagement)
        btnNasCacheManagementEmpty = findViewById(R.id.btnNasCacheManagementEmpty)
        btnNasSwitchShare = findViewById(R.id.btnNasSwitchShare)
        sourceSwitchDock = findViewById(R.id.sourceSwitchDock)
        sourceSwitchTrack = findViewById(R.id.sourceSwitchTrack)
        sourceSwitchThumb = findViewById(R.id.sourceSwitchThumb)
        sourceSwitchButtons = findViewById(R.id.sourceSwitchButtons)
        sourceNasButton = findViewById(R.id.btnSourceNas)
        sourceHomeButton = findViewById(R.id.btnSourceHome)
        sourceLocalButton = findViewById(R.id.btnSourceLocal)
        sourceNasIcon = findViewById(R.id.ivSourceNasIcon)
        sourceHomeIcon = findViewById(R.id.ivSourceHomeIcon)
        sourceLocalIcon = findViewById(R.id.ivSourceLocalIcon)
        sourceNasLabel = findViewById(R.id.tvSourceNasLabel)
        sourceHomeLabel = findViewById(R.id.tvSourceHomeLabel)
        sourceLocalLabel = findViewById(R.id.tvSourceLocalLabel)
        sourceSwitchLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isFinishing && !isDestroyed) {
                sourceSwitchTrack.post {
                    if (!isFinishing && !isDestroyed) {
                        syncSourceSwitchTrackWidth()
                        alignSourceSwitchThumb(selectedPage, animate = false)
                    }
                }
            }
        }.also { listener ->
            sourceSwitchDock.addOnLayoutChangeListener(listener)
            sourceSwitchTrack.addOnLayoutChangeListener(listener)
            sourceSwitchButtons.addOnLayoutChangeListener(listener)
        }
        scrimAccessibilityListener = ViewTreeObserver.OnGlobalLayoutListener {
            syncScrimAccessibility()
        }.also { listener ->
            readingHistoryScrim.viewTreeObserver.addOnGlobalLayoutListener(listener)
        }

        fileListAdapter = FileListAdapter(
            context = this,
            items = fileItems,
            onCollectionCoverClick = { directory ->
                if (canUseBrowserItem(directory)) {
                    setCurrentPath(directory.absolutePath)
                    loadCurrentDirectory()
                }
            },
            onDirectoryLongClick = { directory ->
                if (canUseBrowserItem(directory)) showDirectoryMenu(directory)
                clearFileListTouchState()
            },
            onDirectoryChildCountRequested = directoryRefreshController::requestDirectoryChildCount,
            canShowCollectionSource = { file ->
                PrivacyAccessGuard.canAccessPath(this, file.path) &&
                    PrivacyStore.isUnderPrivacyDirectory(this, file) == PrivacySessionManager.isInPrivacySpace
            }
        )
        listView.adapter = fileListAdapter
        nasFileListAdapter = NasFileListAdapter(this, nasDirectoryItems)
        nasDirectoryListView.adapter = nasFileListAdapter
        nasDirectoryListView.setOnItemClickListener { _, view, position, _ ->
            val entry = nasDirectoryItems.getOrNull(position)
                ?: return@setOnItemClickListener
            when {
                entry.isParent -> goParent()
                entry.isDirectory -> {
                    invalidateNasInteractions()
                    currentNasRelativePath = entry.relativePath
                    loadNasDirectory()
                }
                else -> showNasArchiveActions(entry)
            }
            clearNasListTouchState(view)
        }
        sourceNasButton.setOnClickListener { selectFileSource(MainPage.NAS) }
        sourceHomeButton.setOnClickListener { selectFileSource(MainPage.HOME) }
        sourceLocalButton.setOnClickListener { selectFileSource(MainPage.LOCAL) }
        btnNasManageShares.setOnClickListener { openNasShareSettings() }
        btnNasSwitchShare.setOnClickListener {
            showNasProfilePicker(availableNasProfiles)
        }
        btnNasCacheManagement.setOnClickListener { showNasCacheManagementDialog() }
        btnNasCacheManagementEmpty.setOnClickListener { showNasCacheManagementDialog() }
        btnNasRetry.setOnClickListener {
            val pendingGeneration = pendingNasArchiveReopen?.actionGeneration
            val activeGeneration = pendingGeneration?.takeIf { it == nasActionGeneration }
            if (pendingGeneration != null && activeGeneration == null) {
                pendingNasArchiveReopen = null
            }
            loadNasDirectory(
                promptForPassword = true,
                explicitRetryActionGeneration = activeGeneration
            )
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleSystemBack()
            }
        })

        btnBack.setOnClickListener {
            if (!isBrowserTransferInProgress) {
                goParent()
            }
        }

        btnPasteFile.setOnClickListener {
            pastePendingFile()
        }

        btnCreateTransferDirectory.setOnClickListener {
            if (pendingFileTransfer != null && !isFileTransferInProgress) {
                showCreateDirectoryDialog()
            }
        }

        btnExitFileTransfer.setOnClickListener {
            exitPendingFileTransfer()
        }

        btnTransferParent.setOnClickListener {
            if (!isFileTransferInProgress) {
                goParent()
            }
        }

        btnIncognitoMode.setOnClickListener {
            toggleIncognitoMode()
        }
        updateIncognitoModeButton()

        btnOptions.setOnClickListener {
            openSettings()
        }

        btnHelp.setOnClickListener {
            openHelp()
        }

        btnReadingHistory.setOnClickListener {
            if (!isLocalPageSelected) return@setOnClickListener
            sidePanelController.showReadingHistoryPanel()
        }

        readingHistoryScrim.setOnClickListener {
            sidePanelController.dismissSidePanels()
            syncScrimAccessibility()
        }

        btnFavoriteComics.setOnClickListener {
            if (!isLocalPageSelected) return@setOnClickListener
            sidePanelController.showFavoriteComicsPanel()
        }

        btnFavoritePaths.setOnClickListener {
            if (!isLocalPageSelected) return@setOnClickListener
            sidePanelController.showFavoritePathsPanel()
        }

        btnSort.setOnClickListener {
            if (!isLocalPageSelected) return@setOnClickListener
            sortAndSearchController.showSortDialog()
        }

        btnClassify.setOnClickListener {
            if (!isLocalPageSelected) return@setOnClickListener
            showClassifyMenu()
        }

        btnSearch.setOnClickListener {
            if (!isLocalPageSelected || replacingPrivateBrowser) return@setOnClickListener
            sortAndSearchController.openSearch()
        }

        etPath.setOnLongClickListener {
            if (isNasSourceSelected) {
                val profile = selectedNasProfile ?: return@setOnLongClickListener true
                val relativePath = currentNasRelativePath
                    .takeIf(String::isNotBlank)
                    ?.let { "\\$it" }
                    .orEmpty()
                copyToClipboard(
                    label = getString(R.string.path_placeholder),
                    text = listOf("\\\\", profile.host, "\\", profile.shareName, relativePath)
                        .joinToString(""),
                    copiedMessage = getString(R.string.copied_path)
                )
                return@setOnLongClickListener true
            }
            if (!isLocalPageSelected || currentPath == PRIVACY_VIRTUAL_ROOT_PATH || replacingPrivateBrowser) {
                return@setOnLongClickListener true
            }
            copyToClipboard(
                label = getString(R.string.path_placeholder),
                text = currentPath,
                copiedMessage = getString(R.string.copied_path)
            )
            true
        }

        listView.setOnItemClickListener { _, view, position, _ ->
            val item = fileItems.getOrNull(position) ?: return@setOnItemClickListener

            if (item.isParent) {
                goParent()
                clearFileListTouchState(view)
                return@setOnItemClickListener
            }

            val file = item.file
            if (file == null || !canUseBrowserItem(file)) {
                clearFileListTouchState(view)
                return@setOnItemClickListener
            }
            if (file.isDirectory) {
                setCurrentPath(file.absolutePath)
                loadCurrentDirectory()
            } else if (ReaderFileDetector.isEbook(file) || ComicArchive.isArchive(file)) {
                showArchiveMenu(file)
            } else {
                openFile(file)
            }
            clearFileListTouchState(view)
        }

        listView.setOnItemLongClickListener { _, view, position, _ ->
            val item = fileItems.getOrNull(position) ?: return@setOnItemLongClickListener false
            if (item.isParent) {
                return@setOnItemLongClickListener false
            }

            val file = item.file
            if (file?.isDirectory != true || !canUseBrowserItem(file)) {
                return@setOnItemLongClickListener false
            }

            showDirectoryMenu(file)
            clearFileListTouchState(view)
            true
        }

        val restoredScrollState = savedInstanceState?.readFileListScrollState()
        directoryScrollStateCache.restore(
            savedInstanceState?.readFileListScrollStates().orEmpty().mapNotNull(::normalScrollState)
        )
        PrivacySessionManager.addListener(privacyLockListener)
        displayedPrivacyMarks = PrivacyStore.privacyDirectories(this)
        privacyMarksListener = PrivacyStore.registerDirectoryChangeListener(this) {
            runOnUiThread { if (!isFinishing && !isDestroyed) onPrivacyMarksChanged() }
        }
        FileTransferWorkflowController.addDetachedNormalPasteListener(detachedNormalPasteListener)
        commitInitialPageOnCreate(savedInstanceState, restoredScrollState)
    }

    private fun ensureHomeContent() {
        if (::homeContent.isInitialized) return
        homeContentRoot = findViewById<ViewStub>(R.id.homeContentStub).inflate()
        homeContentRoot.visibility = View.GONE
        homeContent = HomeContent(
            context = this,
            rootView = homeContentRoot,
            snapshotExecutor = nasCacheExecutor,
            callbacks = object : HomeContent.Callbacks {
                override fun isActive(): Boolean =
                    selectedPage == MainPage.HOME && isActivityResumed && !isFinishing && !isDestroyed

                override fun isNasFeatureEnabled(): Boolean = NasShareStore.isNasEnabled(this@MainActivity)

                override fun onOpenBook(
                    entry: com.example.comiclab.ui.browser.HomeBookEntry,
                    action: HomeBookAction
                ) {
                    if (action == HomeBookAction.LOCATE) {
                        locateHomeBook(entry.target)
                    } else {
                        openHomeBook(entry.target, action)
                    }
                }

                override fun onOpenFavoritePath(entry: com.example.comiclab.ui.browser.HomePathEntry) {
                    openFavoritePathFromHome(entry.target)
                }

                override fun onOpenAllHistory(ordinaryItems: List<ReadingHistoryStore.Item>) {
                    openAllHistoryFromHome(ordinaryItems)
                }

                override fun onOpenAllFavorites(ordinaryItems: List<FavoriteComicStore.Item>) {
                    openAllFavoritesFromHome(ordinaryItems)
                }

                override fun onOpenAllPaths(ordinaryItems: List<FavoritePathStore.Item>) {
                    openAllPathsFromHome(ordinaryItems)
                }

                override fun onBrowseLocal() {
                    selectFileSource(MainPage.LOCAL)
                }

                override fun onBrowseNas() {
                    if (NasShareStore.isNasEnabled(this@MainActivity)) {
                        selectFileSource(MainPage.NAS)
                    }
                }

                override fun onRequestStoragePermission() {
                    openManageAllFilesAccessSettings()
                }

                override fun onOrdinaryDataChanged() {
                    syncLocalFavoriteMarkersIfInitialized()
                }
            }
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(Intent(intent).also(::clearCenterTargetExtras))
        val hasCenterExtra = intent.hasExtra(EXTRA_CENTER_TARGET_PATH)
        if (!hasCenterExtra && !intent.hasExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH)) {
            return
        }
        val incomingTarget = intent.getStringExtra(EXTRA_CENTER_TARGET_PATH)
        val hasEpoch = intent.hasExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH)
        val incomingEpoch = if (hasEpoch) {
            intent.getLongExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH, Long.MIN_VALUE)
        } else {
            null
        }
        if (incomingTarget.isNullOrBlank()) {
            clearPendingCenterTarget()
            return
        }
        if (!Environment.isExternalStorageManager()) {
            if (incomingEpoch == null &&
                PrivacyAccessGuard.resolveLocalPathInMode(this, File(incomingTarget), false) != null
            ) {
                pendingCenterTargetPath = incomingTarget
                pendingCenterTargetPrivacyEpoch = null
                if (!isLocalPageSelected) {
                    selectFileSource(MainPage.LOCAL)
                } else if (!browserInitialized) {
                    initializeBrowserIfPermitted()
                    skipNextResumeDirectoryReload = true
                }
            } else {
                clearPendingCenterTarget()
            }
            return
        }
        pendingCenterTargetPath = incomingTarget
        pendingCenterTargetPrivacyEpoch = incomingEpoch
        sidePanelController.dismissSidePanels()
        if (openPendingCenteredTargetIfPresent()) {
            skipNextResumeDirectoryReload = true
        }
    }

    override fun onStart() {
        super.onStart()
        nasActivityForeground = true
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        nasActivityForeground = true
        if (activeHomeOpen?.launched == true) {
            activeHomeOpen = null
        }
        if (privacyBrowserActive && !Environment.isExternalStorageManager()) PrivacySessionManager.lock()
        val restorePath = PrivacySessionManager.consumePendingNormalRestorePath()
        if (restorePath != null) {
            if (isLocalPageSelected) {
                openNormalDirectoryAfterPrivacy(restorePath)
                skipNextResumeDirectoryReload = true
            } else {
                pendingNormalReturnPath = restorePath
            }
        }
        showInterruptedExportNotice()
        updateIncognitoModeButton()
        val pageBeforeSourceRefresh = selectedPage
        val generationBeforeSourceRefresh = directoryLoadGeneration.get()
        refreshSourceAvailability()
        if (directoryLoadGeneration.get() != generationBeforeSourceRefresh && isLocalPageSelected) {
            skipNextResumeDirectoryReload = true
        }
        clearFileListTouchState()
        syncScrimAccessibility()
        if (waitingForSafePrivacyDraw && !privacyBrowserActive && !replacingPrivateBrowser && !safePrivacyDrawScheduled) {
            scheduleSafePrivacyDraw()
            window.decorView.invalidate()
        }
        when (selectedPage) {
            MainPage.HOME -> {
                skipNextResumeDirectoryReload = false
                if (pageBeforeSourceRefresh == MainPage.HOME) {
                    val hasPermission = Environment.isExternalStorageManager()
                    if (lastHomeKnownStoragePermission != null &&
                        lastHomeKnownStoragePermission != hasPermission
                    ) {
                        homeContent.onHide()
                    }
                    lastHomeKnownStoragePermission = hasPermission
                    homeContent.onShow()
                }
            }
            MainPage.NAS -> {
                skipNextResumeDirectoryReload = false
                updateNasCacheSummary()
                updateNasEmptyState()
            }
            MainPage.LOCAL -> {
                if (skipNextResumeDirectoryReload) {
                    skipNextResumeDirectoryReload = false
                    return
                }
                if (prefs.getBoolean(KEY_STORAGE_PERMISSION_PROMPTED, false)) {
                    initializeBrowserIfPermitted(captureFileListScrollState() ?: directoryScrollStateCache.get(currentPath))
                }
            }
        }
    }

    private fun showInterruptedExportNotice() {
        if (interruptedExportNotice?.isShowing == true) return
        val journal = ExportDocumentJournal(this)
        val pending = journal.interruptedExports()
        if (pending.isEmpty()) return
        val named = pending.filter(journal::canShowName)
        val documents = named.map { record ->
            getString(if (record.writing) R.string.reader_export_check_written else R.string.reader_export_check_reserved,
                record.name)
        }.toMutableList()
        val hiddenCount = pending.size - named.size
        if (hiddenCount > 0) documents.add(getString(R.string.reader_export_hidden_count, hiddenCount))
        interruptedExportNotice = AlertDialog.Builder(this)
            .setTitle(R.string.reader_export_interrupted_title)
            .setMessage(getString(R.string.reader_export_interrupted_notice, documents.joinToString("\n")))
            .setPositiveButton(android.R.string.ok) { _, _ -> journal.acknowledge(pending) }
            .createRounded().apply {
                setOnDismissListener { if (interruptedExportNotice === this) interruptedExportNotice = null }
                show()
            }
    }

    override fun onPause() {
        isActivityResumed = false
        if (activeHomeOpen?.launched == true) {
            activeHomeOpen = null
        } else {
            cancelHomeOpenOperation()
        }
        if (waitingForSafePrivacyDraw && !privacyBrowserActive && !replacingPrivateBrowser) {
            cancelSafePrivacyDrawListener()
        }
        sidePanelController.dismissSidePanels()
        syncScrimAccessibility()
        clearFileListTouchState()
        saveCurrentPath()
        super.onPause()
    }

    override fun onStop() {
        nasActivityForeground = false
        cancelHomeOpenOperation()
        if (::homeContent.isInitialized) {
            homeContent.onStop()
        }
        invalidateNasInteractions()
        if (browserInitialized && !isLocalPageSelected) {
            localDirectoryInvalidatedWhileHidden = true
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SELECTED_PAGE, selectedPage.name)
        if (!Environment.isExternalStorageManager() && pendingCenterTargetPrivacyEpoch == null) {
            pendingCenterTargetPath?.takeIf { path ->
                path.isNotBlank() && PrivacyAccessGuard.resolveLocalPathInMode(this, File(path), false) != null
            }?.let { ordinaryPendingPath ->
                outState.putString(KEY_PENDING_CENTER_TARGET_PATH, ordinaryPendingPath)
            }
        }
        if (isLocalPageSelected && browserInitialized && !privacyBrowserActive && !replacingPrivateBrowser) {
            captureFileListScrollState()?.let(::normalScrollState)?.let { scrollState ->
                directoryScrollStateCache.save(scrollState)
                scrollState.writeTo(outState)
            }
        }
        outState.putParcelableArrayList(
            KEY_FILE_LIST_SCROLL_STATES,
            ArrayList(directoryScrollStateCache.snapshot().mapNotNull(::normalScrollState).map { scrollState ->
                Bundle().apply { scrollState.writeTo(this) }
            })
        )
        pendingFileTransfer?.takeIf { !isFileTransferInProgress && it.privacyEpoch == null &&
            PrivacyAccessGuard.resolveLocalPathInMode(this, File(it.sourcePath), false) != null
        }?.let { transfer ->
            outState.putString(KEY_PENDING_FILE_TRANSFER_PATH, transfer.sourcePath)
            outState.putString(KEY_PENDING_FILE_TRANSFER_MODE, transfer.mode.name)
            outState.putBoolean(KEY_PENDING_FILE_TRANSFER_IS_DIRECTORY, transfer.isDirectory)
        }
    }

    override fun onDestroy() {
        cancelSafePrivacyDrawListener()
        cancelHomeOpenOperation()
        if (::homeContent.isInitialized) {
            homeContent.destroy()
        }
        sourceSwitchLayoutListener?.let { listener ->
            if (::sourceSwitchDock.isInitialized) sourceSwitchDock.removeOnLayoutChangeListener(listener)
            if (::sourceSwitchTrack.isInitialized) sourceSwitchTrack.removeOnLayoutChangeListener(listener)
            if (::sourceSwitchButtons.isInitialized) sourceSwitchButtons.removeOnLayoutChangeListener(listener)
        }
        sourceSwitchLayoutListener = null
        scrimAccessibilityListener?.let { listener ->
            if (::readingHistoryScrim.isInitialized) {
                val observer = readingHistoryScrim.viewTreeObserver
                if (observer.isAlive) {
                    observer.removeOnGlobalLayoutListener(listener)
                }
            }
        }
        scrimAccessibilityListener = null
        privacyMarkExecutor.shutdownNow()
        FileTransferWorkflowController.removeDetachedNormalPasteListener(detachedNormalPasteListener)
        PrivacySessionManager.removeListener(privacyLockListener)
        privacyAuth.close()
        privacyMarksListener?.let { PrivacyStore.unregisterDirectoryChangeListener(this, it) }
        dismissBrowserItemMenu()
        dismissOrganizeUi()
        dismissBrowserOperationDialogs()
        fileTransferWorkflowController.dismissDialogs()
        interruptedExportNotice?.dismiss()
        directoryLoadGeneration.incrementAndGet()
        nasActivityForeground = false
        invalidateNasInteractions()
        cancelNasDirectoryRequest()
        nasDownloadGeneration++
        nasDownloadCancellation?.cancel()
        dismissNasDownloadProgress()
        nasCacheClearDialog?.dismiss()
        nasCacheClearDialog = null
        nasCachedArchivePickerDialog?.dismiss()
        nasCachedArchivePickerDialog = null
        nasCachedArchiveActionDialog?.dismiss()
        nasCachedArchiveActionDialog = null
        nasCacheDeleteConfirmDialog?.dismiss()
        nasCacheDeleteConfirmDialog = null
        directoryRefreshController.cancelPendingDirectoryPresentation()
        classifyGeneration.incrementAndGet()
        directoryLoadExecutor.shutdownNow()
        directoryChildCountExecutor.shutdownNow()
        pendingDirectoryChildCountPaths.clear()
        classifyExecutor.shutdownNow()
        fileTransferExecutor.shutdown()
        nasDirectoryExecutor.shutdownNow()
        nasDownloadExecutor.shutdownNow()
        nasCacheExecutor.shutdownNow()
        fileListAdapter.close()
        super.onDestroy()
    }

    private fun showStoragePermissionNoticeIfNeeded(): Boolean {
        if (prefs.getBoolean(KEY_STORAGE_PERMISSION_PROMPTED, false)) {
            return false
        }

        if (Environment.isExternalStorageManager()) {
            prefs.edit()
                .putBoolean(KEY_STORAGE_PERMISSION_PROMPTED, true)
                .apply()
            return false
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.storage_permission_title)
            .setMessage(R.string.storage_permission_message)
            .setPositiveButton(R.string.confirm) { _, _ ->
                prefs.edit()
                    .putBoolean(KEY_STORAGE_PERMISSION_PROMPTED, true)
                    .apply()
                openManageAllFilesAccessSettings()
            }
            .setCancelable(false)
            .showRounded()

        return true
    }

    private fun openManageAllFilesAccessSettings() {
        val appSettingsIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )

        try {
            startActivity(appSettingsIntent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun toggleIncognitoMode() {
        val enabled = !AppSettings.isIncognitoModeEnabled(this)
        AppSettings.setIncognitoModeEnabled(this, enabled)
        updateIncognitoModeButton()
        Toast.makeText(
            this,
            if (enabled) R.string.incognito_mode_enabled else R.string.incognito_mode_disabled,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateIncognitoModeButton() {
        val enabled = AppSettings.isIncognitoModeEnabled(this)
        btnIncognitoMode.isSelected = enabled
        if (enabled) {
            btnIncognitoMode.setBackgroundResource(R.drawable.bg_incognito_active)
        } else {
            val outValue = android.util.TypedValue()
            if (theme.resolveAttribute(
                    androidx.appcompat.R.attr.selectableItemBackgroundBorderless,
                    outValue,
                    true
                ) && outValue.resourceId != 0
            ) {
                btnIncognitoMode.setBackgroundResource(outValue.resourceId)
            } else {
                btnIncognitoMode.background = null
            }
        }
        val paddingPx = ((if (enabled) 5 else 4) * resources.displayMetrics.density).toInt()
        btnIncognitoMode.setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
        btnIncognitoMode.imageTintList = ColorStateList.valueOf(
            getColor(if (enabled) R.color.comiclab_text_on_accent else R.color.comiclab_icon)
        )
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openHelp() {
        startActivity(Intent(this, HelpActivity::class.java))
    }

    private fun showPendingFeature(labelResId: Int) {
        Toast.makeText(
            this,
            getString(R.string.feature_not_implemented, getString(labelResId)),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun clearCenterTargetExtras(targetIntent: Intent?) {
        targetIntent?.removeExtra(EXTRA_CENTER_TARGET_PATH)
        targetIntent?.removeExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH)
    }

    private fun clearPendingCenterTarget() {
        pendingCenterTargetPath = null
        pendingCenterTargetPrivacyEpoch = null
    }

    private fun commitInitialPageOnCreate(
        savedInstanceState: Bundle?,
        restoredScrollState: FileListScrollState?
    ) {
        val hasPermission = Environment.isExternalStorageManager()
        val nasEnabled = NasShareStore.isNasEnabled(this)
        val homeEnabled = AppSettings.isHomeEnabled(this)
        if (hasPermission) {
            restorePendingFileTransfer(savedInstanceState)
        }
        val rawPath: String?
        val rawEpoch: Long?
        if (savedInstanceState == null) {
            rawPath = intent.getStringExtra(EXTRA_CENTER_TARGET_PATH)
            rawEpoch = if (intent.hasExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH)) {
                intent.getLongExtra(EXTRA_CENTER_TARGET_PRIVACY_EPOCH, Long.MIN_VALUE)
            } else {
                null
            }
        } else {
            rawPath = savedInstanceState.getString(KEY_PENDING_CENTER_TARGET_PATH)
            rawEpoch = null
        }
        clearCenterTargetExtras(intent)

        val centerPrefersLocal = if (!rawPath.isNullOrBlank()) {
            if (!hasPermission) {
                if (rawEpoch == null &&
                    PrivacyAccessGuard.resolveLocalPathInMode(this, File(rawPath), false) != null
                ) {
                    pendingCenterTargetPath = rawPath
                    pendingCenterTargetPrivacyEpoch = null
                    true
                } else {
                    clearPendingCenterTarget()
                    false
                }
            } else {
                val epochValid = rawEpoch == null || PrivacySessionManager.isCurrentSession(rawEpoch)
                val validTarget = epochValid &&
                    PrivacyAccessGuard.canAccessPath(this, rawPath) &&
                    PrivacyAccessGuard.resolveLocalPath(File(rawPath)) != null
                if (validTarget) {
                    pendingCenterTargetPath = rawPath
                    pendingCenterTargetPrivacyEpoch = rawEpoch
                    true
                } else {
                    clearPendingCenterTarget()
                    false
                }
            }
        } else {
            clearPendingCenterTarget()
            false
        }

        val restoreFromSession = PrivacySessionManager.consumePendingNormalRestorePath()
        if (restoreFromSession != null && !centerPrefersLocal) {
            pendingNormalReturnPath = restoreFromSession
        }

        val savedPage = savedInstanceState?.getString(KEY_SELECTED_PAGE)?.let { name ->
            MainPage.entries.firstOrNull { it.name == name }
        }
        val validRestoredPage = when {
            savedPage == MainPage.HOME && !homeEnabled -> null
            savedPage == MainPage.NAS && !nasEnabled -> null
            else -> savedPage
        }
        val initialPage = when {
            centerPrefersLocal -> MainPage.LOCAL
            pendingFileTransfer != null ||
                PrivacySessionManager.isInPrivacySpace ||
                pendingNormalReturnPath != null -> MainPage.LOCAL
            validRestoredPage != null -> validRestoredPage
            homeEnabled -> MainPage.HOME
            else -> MainPage.LOCAL
        }

        selectedPage = initialPage
        updateSourceVisibility(homeEnabled, nasEnabled)
        applySelectedPageChrome(initialPage)
        updateSourceSwitchAppearance(initialPage, animate = false)
        updateFileTransferToolbar()
        syncScrimAccessibility()

        when (initialPage) {
            MainPage.HOME -> {
                updateSourcePathDisplay()
                showStoragePermissionNoticeIfNeeded()
            }
            MainPage.NAS -> {
                listView.visibility = View.GONE
                nasEmptyState.visibility = View.VISIBLE
                updateSourcePathDisplay()
                updateNasCacheSummary()
            }
            MainPage.LOCAL -> {
                listView.visibility = View.VISIBLE
                nasEmptyState.visibility = View.GONE
                if (!showStoragePermissionNoticeIfNeeded()) {
                    val restorePath = if (!centerPrefersLocal) pendingNormalReturnPath else null
                    if (restorePath != null && Environment.isExternalStorageManager()) {
                        openNormalDirectoryAfterPrivacy(restorePath)
                    } else {
                        initializeBrowserIfPermitted(restoredScrollState)
                    }
                    skipNextResumeDirectoryReload = true
                }
            }
        }
    }

    private fun initializeBrowserIfPermitted(scrollStateToRestore: FileListScrollState? = null) {
        if (!isLocalPageSelected) return
        if (!Environment.isExternalStorageManager()) {
            etPath.setText(R.string.storage_permission_required)
            fileItems.clear()
            notifyListChanged()
            completeSafePrivacyDrawIfReplacing()
            return
        }

        if (!browserInitialized && PrivacySessionManager.isInPrivacySpace && isLocalPageSelected) {
            showPrivacyBrowser()
        }

        if (openPendingCenteredTargetIfPresent()) {
            return
        }

        if (browserInitialized) {
            loadCurrentDirectory(scrollStateToRestore = scrollStateToRestore)
            return
        }

        browserInitialized = true
        currentPath = savedCurrentPath()
        loadCurrentDirectory(scrollStateToRestore = scrollStateToRestore)
    }

    private fun openPendingCenteredTargetIfPresent(): Boolean {
        val targetPath = pendingCenterTargetPath?.takeIf { it.isNotBlank() } ?: run {
            clearPendingCenterTarget()
            clearCenterTargetExtras(intent)
            return false
        }
        val expectedEpoch = pendingCenterTargetPrivacyEpoch
        clearPendingCenterTarget()
        clearCenterTargetExtras(intent)
        if (expectedEpoch != null && !PrivacySessionManager.isCurrentSession(expectedEpoch)) {
            return false
        }
        if (!openDirectoryContainingTarget(targetPath)) return false

        invalidateNasInteractions()
        browserInitialized = true
        pendingNormalReturnPath = null
        // 接受新的显式定位后，回到前台时不再恢复进入隐私区之前的目录。
        PrivacySessionManager.consumePendingNormalRestorePath()
        return true
    }

    private fun openDirectoryContainingTarget(targetPath: String): Boolean {
        if (!PrivacyAccessGuard.canAccessPath(this, targetPath)) return false
        val storageRoot = PrivacyAccessGuard.resolveLocalPath(File(STORAGE_ROOT_PATH)) ?: return false
        val target = PrivacyAccessGuard.resolveLocalPath(File(targetPath)) ?: return false
        val targetAbsolutePath = target.absolutePath
        val targetIsPrivate = PrivacyStore.isUnderPrivacyDirectory(this, target)
        val leftPrivacyBrowser = privacyBrowserActive && !targetIsPrivate
        if (leftPrivacyBrowser) PrivacySessionManager.exitPrivacySpace()

        val parentDirectory = target.parentFile
            ?.takeIf { it.isDirectory }
            ?: target.takeIf { it.isDirectory }
            ?: storageRoot
        val targetCurrentPath = when {
            targetAbsolutePath == storageRoot.absolutePath -> STORAGE_ROOT_PATH
            targetIsPrivate && !PrivacyStore.isUnderPrivacyDirectory(this, parentDirectory) -> PRIVACY_VIRTUAL_ROOT_PATH
            parentDirectory == storageRoot -> STORAGE_ROOT_PATH
            else -> parentDirectory.absolutePath
        }

        if (!isLocalPageSelected) {
            if (selectedPage == MainPage.HOME) {
                cancelHomeOpenOperation()
                if (::homeContent.isInitialized) {
                    homeContent.onHide()
                }
                sidePanelController.dismissSidePanelsImmediately()
                syncScrimAccessibility()
            }
            invalidateNasInteractions()
            cancelNasDirectoryRequest()
            pendingNormalReturnPath = null
            localDirectoryInvalidatedWhileHidden = false
            if (safePrivacyDrawScheduled) {
                cancelSafePrivacyDrawListener()
            }
            listView.animate().cancel()
            nasEmptyState.animate().cancel()
            sourceTransitionGeneration++
            listView.translationX = 0f
            listView.alpha = 1f
            nasEmptyState.translationX = 0f
            nasEmptyState.alpha = 1f
            selectedPage = MainPage.LOCAL
            clearBrowserRows()
            applySelectedPageChrome(MainPage.LOCAL)
            nasEmptyState.visibility = View.GONE
            updateSourceSwitchAppearance(MainPage.LOCAL, animate = false)
            if (waitingForSafePrivacyDraw && !privacyBrowserActive && !replacingPrivateBrowser && !safePrivacyDrawScheduled) {
                scheduleSafePrivacyDraw()
            }
        } else if (browserInitialized && !replacingPrivateBrowser) {
            captureFileListScrollState()?.let { state ->
                if (privacyBrowserActive) privacyScrollStateCache.save(state)
                else normalScrollState(state)?.let(directoryScrollStateCache::save)
            }
        }

        browserInitialized = true
        applyCurrentPath(if (targetCurrentPath == PRIVACY_VIRTUAL_ROOT_PATH) targetCurrentPath else File(targetCurrentPath).absolutePath)
        saveCurrentPath()
        updateSourcePathDisplay()
        updateFileTransferToolbar()
        if (targetAbsolutePath == storageRoot.absolutePath) {
            loadCurrentDirectory()
        } else {
            loadCurrentDirectory(targetAbsolutePath, highlightTarget = targetIsPrivate)
        }
        return true
    }

    private fun navigateFromSidePanel(path: String) {
        if (!PrivacyAccessGuard.canAccessPath(this, path)) return
        val directory = PrivacyAccessGuard.resolveLocalPath(File(path))?.takeIf(File::isDirectory) ?: return
        if (privacyBrowserActive && !PrivacyStore.isUnderPrivacyDirectory(this, directory)) {
            PrivacySessionManager.exitPrivacySpace()
            openNormalDirectoryAfterPrivacy(directory.path)
        } else {
            setCurrentPath(directory.path)
            loadCurrentDirectory()
        }
    }

    private fun canUnlockPrivacyFromBrowser(): Boolean =
        browserInitialized && isLocalPageSelected && !privacyBrowserActive && !replacingPrivateBrowser &&
            !PrivacySessionManager.isInPrivacySpace && pendingFileTransfer == null && !isFileTransferInProgress &&
            !nasDownloadInProgress && Environment.isExternalStorageManager() &&
            PrivacyStore.credentialState(this) != PrivacyStore.CredentialState.UNINITIALIZED

    internal fun enterPrivacyBrowser(verifiedEpoch: Long): Boolean {
        if (!isLocalPageSelected || !Environment.isExternalStorageManager() || isFileTransferInProgress) return false
        val entered = PrivacyStore.withStableDirectoryMarks {
            val normalDirectory = PrivacyAccessGuard.resolveNormalRestoreDirectory(this, currentPath)
                ?: return@withStableDirectoryMarks false
            PrivacySessionManager.enterPrivacySpace(normalDirectory.path, verifiedEpoch)
        }
        if (!entered) return false
        captureFileListScrollState()?.let(::normalScrollState)?.let(directoryScrollStateCache::save)
        showPrivacyBrowser()
        loadCurrentDirectory()
        return true
    }

    private fun showPrivacyBrowser() {
        cancelSafePrivacyDrawListener()
        browserInitialized = true
        privacyBrowserActive = true
        replacingPrivateBrowser = false
        privacyBrowserPresentation++
        waitingForSafePrivacyDraw = false
        updatePrivacyWindowProtection()
        sidePanelController.dismissSidePanelsImmediately()
        dismissBrowserItemMenu()
        dismissOrganizeUi()
        dismissBrowserOperationDialogs()
        fileTransferWorkflowController.dismissDialogs()
        directoryChildCountCache.clear()
        fileListAdapter.invalidateCollectionVisibility()
        clearBrowserRows()
        currentPath = PRIVACY_VIRTUAL_ROOT_PATH
        updateFileTransferToolbar()
    }

    private fun onPrivacyBrowserLocked() {
        cancelHomeOpenOperation()
        if (!preservingPendingNasReopenOnSwitch) {
            invalidateNasInteractions()
        }
        privacyPullDownLayout.cancelPull()
        sidePanelController.dismissSidePanelsImmediately()
        syncScrimAccessibility()
        if (selectedPage == MainPage.HOME && ::homeContent.isInitialized) {
            homeContent.invalidateAndConceal()
        }
        if (!privacyBrowserActive) return
        privacyBrowserActive = false
        replacingPrivateBrowser = true
        currentPath = STORAGE_ROOT_PATH
        directoryLoadGeneration.incrementAndGet()
        directoryRefreshController.cancelPendingDirectoryPresentation()
        dismissBrowserItemMenu()
        dismissOrganizeUi()
        dismissBrowserOperationDialogs()
        privacyScrollStateCache.restore(emptyList())
        directoryChildCountCache.clear()
        fileListAdapter.invalidateCollectionVisibility()
        clearBrowserRows()
        fileTransferWorkflowController.onPrivacyLocked()
        updateFileTransferToolbar()
    }

    private fun openNormalDirectoryAfterPrivacy(path: String) {
        if (!isLocalPageSelected) {
            pendingNormalReturnPath = path
            return
        }
        pendingNormalReturnPath = null
        browserInitialized = true
        val directory = PrivacyAccessGuard.resolveNormalRestoreDirectory(this, path)
        setCurrentPath(directory?.path ?: STORAGE_ROOT_PATH)
        loadCurrentDirectory(scrollStateToRestore = directoryScrollStateCache.get(currentPath))
    }

    private fun onPrivacyMarksChanged() {
        val marks = PrivacyStore.privacyDirectories(this)
        if (marks == displayedPrivacyMarks) return
        displayedPrivacyMarks = marks
        cancelHomeOpenOperation()
        interruptedExportNotice?.takeIf { it.isShowing }?.let { notice ->
            notice.window?.decorView?.visibility = View.INVISIBLE
            notice.dismiss()
            interruptedExportNotice = null
            if (!isFinishing && !isDestroyed) showInterruptedExportNotice()
        }
        directoryChildCountCache.updatePrivacyMarks(marks)
        fileListAdapter.invalidateCollectionVisibility()
        sidePanelController.dismissSidePanelsImmediately()
        syncScrimAccessibility()
        dismissBrowserItemMenu()
        dismissOrganizeUi()
        dismissBrowserOperationDialogs()
        fileTransferWorkflowController.onPrivacyMarksChanged()
        if (::homeContent.isInitialized) {
            homeContent.invalidateAndConceal()
        }
        if (!isLocalPageSelected) {
            if (browserInitialized) {
                localDirectoryInvalidatedWhileHidden = true
            }
            return
        }
        if (!browserInitialized || replacingPrivateBrowser) return
        val scrollState = captureFileListScrollState() ?: directoryScrollStateCache.get(currentPath)
        clearBrowserRows()
        loadCurrentDirectory(scrollStateToRestore = scrollState)
    }

    private fun clearBrowserRows() {
        if (isLocalPageSelected) {
            etPath.text.clear()
            etPath.clearFocus()
        }
        if (::listView.isInitialized) {
            listView.clearFocus()
            listView.visibility = View.INVISIBLE
        }
        privacyEmptyView.visibility = View.GONE
        fileItems.clear()
        notifyListChanged()
    }

    private fun onDirectoryDisplayed(path: String?) {
        if (!isLocalPageSelected) return
        localDirectoryLoadInProgress = false
        if (path == null) {
            localDirectoryInvalidatedWhileHidden = true
        }
        listView.visibility = View.VISIBLE
        privacyEmptyView.visibility = if (path == PRIVACY_VIRTUAL_ROOT_PATH && fileItems.isEmpty()) View.VISIBLE else View.GONE
        if (!completeSafePrivacyDrawIfReplacing() && privacyBrowserActive) {
            updateFileTransferToolbar()
        }
        if (path != null) saveCurrentPath()
    }

    private fun completeSafePrivacyDrawIfReplacing(): Boolean {
        if (privacyBrowserActive || !replacingPrivateBrowser) return false
        waitingForSafePrivacyDraw = true
        replacingPrivateBrowser = false
        updateFileTransferToolbar()
        updatePrivacyWindowProtection()
        scheduleSafePrivacyDraw()
        return true
    }

    private fun cancelSafePrivacyDrawListener() {
        safePrivacyDrawListener?.removeListener()
        safePrivacyDrawListener = null
        safePrivacyDrawScheduled = false
    }

    private fun scheduleSafePrivacyDraw() {
        if (!waitingForSafePrivacyDraw || privacyBrowserActive || replacingPrivateBrowser) return
        cancelSafePrivacyDrawListener()
        val presentation = privacyBrowserPresentation
        val pageGen = sourceTransitionGeneration
        safePrivacyDrawScheduled = true
        safePrivacyDrawListener = window.decorView.doOnPreDraw {
            safePrivacyDrawListener = null
            window.decorView.post {
                if (presentation == privacyBrowserPresentation &&
                    pageGen == sourceTransitionGeneration &&
                    waitingForSafePrivacyDraw &&
                    !privacyBrowserActive &&
                    !replacingPrivateBrowser &&
                    !isFinishing &&
                    !isDestroyed
                ) {
                    if (isActivityResumed && window.decorView.isAttachedToWindow) {
                        waitingForSafePrivacyDraw = false
                        safePrivacyDrawScheduled = false
                        updatePrivacyWindowProtection()
                    } else {
                        safePrivacyDrawScheduled = false
                    }
                }
            }
        }
    }

    private fun updatePrivacyWindowProtection() {
        if (privacyAuthVisible || privacyBrowserActive || replacingPrivateBrowser || waitingForSafePrivacyDraw) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun dismissBrowserItemMenu() {
        browserItemMenu?.let { dialog ->
            dialog.window?.decorView?.visibility = View.INVISIBLE
            dialog.dismiss()
        }
        browserItemMenu = null
    }

    private fun canUseBrowserItem(file: File): Boolean = !replacingPrivateBrowser &&
        PrivacyAccessGuard.canAccessPath(this, file.path) &&
        PrivacyStore.isUnderPrivacyDirectory(this, file) == privacyBrowserActive

    private fun browserOperationEpoch(): Long? = PrivacySessionManager.sessionEpoch.takeIf { privacyBrowserActive }

    private fun matchesBrowserOperationEpoch(epoch: Long?): Boolean =
        epoch?.let(PrivacySessionManager::isCurrentSession) ?: !PrivacySessionManager.isInPrivacySpace

    private fun inBrowserOperationScope(epoch: Long?): Boolean = !replacingPrivateBrowser && matchesBrowserOperationEpoch(epoch)

    private fun allowDirectoryOperation(directory: File, deleting: Boolean = false): Boolean {
        if (!inBrowserOperationScope(browserOperationEpoch())) return false
        val reason = PrivacyAccessGuard.directoryChangeRestriction(this, directory, privacyBrowserActive, deleting)
            ?: return true
        showBrowserOperationDialog(AlertDialog.Builder(this).setMessage(reason)
            .setPositiveButton(android.R.string.ok, null).createRounded())
        return false
    }

    private fun showBrowserOperationDialog(dialog: AlertDialog) {
        if (privacyBrowserActive) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        browserOperationDialogs.add(dialog)
        dialog.setOnDismissListener { browserOperationDialogs.remove(dialog) }
        dialog.show()
    }

    private fun dismissBrowserOperationDialogs() {
        browserOperationDialogs.toList().forEach { dialog ->
            if (dialog.isShowing) dialog.window?.decorView?.visibility = View.INVISIBLE
            dialog.dismiss()
        }
        browserOperationDialogs.clear()
    }

    private fun goParent() {
        if (replacingPrivateBrowser) return
        if (isNasSourceSelected) {
            if (currentNasRelativePath.isNotEmpty()) {
                invalidateNasInteractions()
                currentNasRelativePath =
                    NasShareDirectoryBrowser.parentPath(currentNasRelativePath)
                updateNasPathDisplay()
                loadNasDirectory()
            }
            return
        }

        if (!Environment.isExternalStorageManager()) {
            openManageAllFilesAccessSettings()
            return
        }

        if (currentPath == PRIVACY_VIRTUAL_ROOT_PATH) {
            PrivacySessionManager.exitPrivacySpace()?.let(::openNormalDirectoryAfterPrivacy)
            return
        }

        if (isAtStorageRoot()) {
            loadCurrentDirectory()
            return
        }

        val navigation = directoryBrowserController.parentNavigation(currentPath)
        setCurrentPath(navigation.path)
        loadCurrentDirectory(
            pathToCenter = navigation.pathToCenter,
            scrollStateToRestore = navigation.scrollState
        )
    }

    private fun goStorageRoot() {
        if (!Environment.isExternalStorageManager()) {
            openManageAllFilesAccessSettings()
            return
        }

        setCurrentPath(STORAGE_ROOT_PATH)
        loadCurrentDirectory()
    }

    private fun handleSystemBack() {
        if (isBrowserTransferInProgress) {
            return
        }
        if (sidePanelController.hasActivePanel()) {
            sidePanelController.dismissSidePanels()
            syncScrimAccessibility()
            return
        }
        if (browserPendingTransfer != null) {
            goParent()
            return
        }
        when (selectedPage) {
            MainPage.HOME -> finish()
            MainPage.NAS -> {
                if (currentNasRelativePath.isNotEmpty()) {
                    goParent()
                } else {
                    finish()
                }
            }
            MainPage.LOCAL -> {
                if (!Environment.isExternalStorageManager() || isAtStorageRoot()) {
                    finish()
                } else {
                    goParent()
                }
            }
        }
    }

    // 测试接口：返回最近一次恢复目录滚动时请求的 top 值，不参与运行时逻辑。
    internal val requestedScrollTopForTest: Int?
        get() = directoryRefreshController.requestedScrollTopForTest

    internal var currentPathForTest: String
        get() = currentPath
        set(value) {
            currentPath = value
        }

    internal val directoryLoadExecutorForTest: ThreadPoolExecutor
        get() = directoryLoadExecutor

    internal val directoryScrollStateCacheForTest: DirectoryScrollStateCache
        get() = directoryScrollStateCache

    internal fun loadCurrentDirectoryForTest() {
        loadCurrentDirectory()
    }

    internal val fileTransferControllerForTest: FileTransferController
        get() = fileTransferController

    internal val fileTransferExecutorForTest: ExecutorService
        get() = fileTransferExecutor

    internal val directoryLoadGenerationForTest: Int
        get() = directoryLoadGeneration.get()

    internal fun beginFileTransferForTest(file: File, mode: FileTransferMode) {
        beginFileTransfer(file, mode)
    }

    internal fun startFileTransferForTest(
        transfer: PendingFileTransfer,
        destinationDirectory: File,
        targetName: String
    ) {
        startFileTransfer(transfer, destinationDirectory, targetName)
    }

    internal fun updateFileTransferToolbarForTest() {
        updateFileTransferToolbar()
    }

    internal fun showFileOperationProgressForTest() {
        fileTransferWorkflowController.showFileOperationProgressForTest()
    }

    internal fun handleDirectoryTransferFailureForTest(
        transfer: PendingFileTransfer,
        result: DirectoryTransferOperations.Result,
        destinationDirectory: File
    ) {
        fileTransferWorkflowController.handleDirectoryTransferFailureForTest(
            transfer,
            result,
            destinationDirectory
        )
    }

    private fun isAtStorageRoot(): Boolean {
        return currentPath != PRIVACY_VIRTUAL_ROOT_PATH && File(currentPath).absolutePath == File(STORAGE_ROOT_PATH).absolutePath
    }

    private fun loadCurrentDirectory(
        pathToCenter: String? = null,
        scrollStateToRestore: FileListScrollState? = null,
        highlightTarget: Boolean = false
    ) {
        if (isLocalPageSelected) {
            localDirectoryLoadInProgress = true
        }
        directoryRefreshController.loadCurrentDirectory(pathToCenter, scrollStateToRestore, highlightTarget)
    }

    private fun invalidateDirectoryChildCount(directory: File?) {
        directory?.let { directoryChildCountCache.invalidate(it.absolutePath) }
    }

    private fun refreshAfterDetachedNormalPaste(changedDirectories: List<File>) {
        if (isDestroyed || isFinishing || !browserInitialized || !isLocalPageSelected || privacyBrowserActive ||
            !inBrowserOperationScope(null) || !Environment.isExternalStorageManager()
        ) return

        val currentDirectory = PrivacyAccessGuard.resolveLocalPathInMode(this, File(currentPath), false) ?: return
        val ordinaryChanges = changedDirectories.mapNotNull {
            PrivacyAccessGuard.resolveLocalPathInMode(this, it, false)
        }
        if (ordinaryChanges.isEmpty()) return
        ordinaryChanges.forEach(::invalidateDirectoryChildCount)
        if (!currentDirectory.isDirectory || ordinaryChanges.any { it == currentDirectory || it.parentFile == currentDirectory }) {
            val scrollState = captureFileListScrollState() ?: directoryScrollStateCache.get(currentPath)
            localDirectoryLoadInProgress = true
            directoryRefreshController.refreshCurrentDirectory(scrollState)
        }
    }

    private fun captureFileListScrollState(): FileListScrollState? = when {
        isNasSourceSelected -> directoryScrollStateCache.get(currentPath)
        isLocalPageSelected && browserInitialized && !localDirectoryLoadInProgress ->
            directoryRefreshController.captureFileListScrollState()
        else -> null
    }

    private fun showClassifyMenu() {
        val path = currentPath
        val privateMode = privacyBrowserActive
        val epoch = PrivacySessionManager.sessionEpoch
        fun isCurrentDirectory(): Boolean = !replacingPrivateBrowser && currentPath == path &&
            (if (privateMode) PrivacySessionManager.isCurrentSession(epoch) else !PrivacySessionManager.isInPrivacySpace) &&
            PrivacyAccessGuard.resolveLocalPathInMode(this, File(path), privateMode)?.isDirectory == true
        if (!isCurrentDirectory()) return
        fun item(label: Int, action: () -> Unit) = RoundedPopupMenuItem(getString(label)) {
            if (isCurrentDirectory()) action()
        }
        val items = listOfNotNull(
            item(R.string.create_directory_name) {
                showCreateDirectoryDialog()
            },
            item(R.string.classify_comics) {
                comicOrganizeController.confirmClassifyCurrentDirectory()
            },
            if (privateMode) null else item(R.string.comic_migration) {
                startComicMigration()
            },
            item(ComicOrganizeController.MENU_TITLE_MERGE_COMICS_NON_RECURSIVE) {
                comicOrganizeController.startMergeComicsNonRecursive()
            },
            item(ComicOrganizeController.MENU_TITLE_MERGE_FILES_NON_RECURSIVE) {
                comicOrganizeController.startMergeFilesNonRecursive()
            }
        )

        organizeMenu?.dismiss()
        organizeMenu = showRoundedPopupMenu(btnClassify, items, widthDp = 252)
    }

    private fun dismissOrganizeUi() {
        organizeMenu?.dismiss()
        organizeMenu = null
        dismissCreateFolderDialog()
        comicOrganizeController.onPrivacyScopeChanged()
    }

    private fun dismissCreateFolderDialog() {
        val dialog = createFolderDialog ?: return
        createFolderDialog = null
        if (dialog.isShowing) dialog.window?.decorView?.visibility = View.INVISIBLE
        dialog.dismiss()
    }

    private fun showCreateDirectoryDialog() {
        val parentPath = currentPath
        val parentDirectory = File(parentPath)
        if (!parentDirectory.isDirectory || !canUseBrowserItem(parentDirectory)) {
            showMessage(getString(R.string.message_invalid_directory))
            return
        }

        val input = EditText(this).apply {
            setSingleLine(true)
            hint = getString(R.string.create_directory_name_hint)
            setText(DirectoryTransferOperations.suggestedNewFolderName(parentDirectory))
            setSelection(text.length)
        }

        val privateMode = privacyBrowserActive
        val epoch = PrivacySessionManager.sessionEpoch
        createFolderDialog = AlertDialog.Builder(this)
            .setTitle(R.string.create_directory_name)
            .setView(input)
            .setPositiveButton(R.string.confirm) { dialog, _ ->
                val activeDialog = createFolderDialog ?: return@setPositiveButton
                if (dialog !== activeDialog || !activeDialog.isShowing || currentPath != parentPath) {
                    return@setPositiveButton
                }
                val name = input.text?.toString().orEmpty()
                val inSameMode = if (privateMode) PrivacySessionManager.isCurrentSession(epoch)
                    else !PrivacySessionManager.isInPrivacySpace
                if (inSameMode && canUseBrowserItem(parentDirectory)) createDirectory(parentDirectory, name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .createRounded().also { dialog ->
                if (privateMode) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.show()
            }
    }

    private fun createDirectory(parentDirectory: File, requestedName: String) {
        val name = requestedName.trim()
        if (DirectoryTransferOperations.directoryNameError(name) == null &&
            !PrivacyAccessGuard.allowsLocalChild(this, parentDirectory, File(parentDirectory, name), privacyBrowserActive)
        ) {
            showMessage(R.string.privacy_operation_denied)
            return
        }
        when (DirectoryTransferOperations.createDirectory(parentDirectory, requestedName)) {
            DirectoryTransferOperations.CreateDirectoryResult.SUCCESS -> {
                invalidateDirectoryChildCount(parentDirectory)
                loadCurrentDirectory(scrollStateToRestore = captureFileListScrollState())
            }

            DirectoryTransferOperations.CreateDirectoryResult.PARENT_NOT_DIRECTORY ->
                showMessage(getString(R.string.message_invalid_directory))

            DirectoryTransferOperations.CreateDirectoryResult.EMPTY_NAME ->
                showMessage(getString(R.string.create_directory_name_empty))

            DirectoryTransferOperations.CreateDirectoryResult.INVALID_NAME ->
                showMessage(getString(R.string.create_directory_name_invalid))

            DirectoryTransferOperations.CreateDirectoryResult.HIDDEN_NAME ->
                showMessage(R.string.directory_name_hidden)

            DirectoryTransferOperations.CreateDirectoryResult.TARGET_EXISTS ->
                showMessage(getString(R.string.create_directory_name_exists))

            DirectoryTransferOperations.CreateDirectoryResult.FAILED ->
                showMessage(getString(R.string.create_directory_name_failed))
        }
    }

    private fun startComicMigration() {
        if (!isLocalPageSelected || privacyBrowserActive || replacingPrivateBrowser || PrivacySessionManager.isInPrivacySpace) return
        if (!Environment.isExternalStorageManager()) {
            openManageAllFilesAccessSettings()
            return
        }

        if (comicOrganizeController.isClassifyingComics) {
            showMessage(getString(R.string.classify_comics_running))
            return
        }

        if (comicOrganizeController.isBuildingDirectorySimilarityReport) {
            showMessage(ComicOrganizeController.MESSAGE_FINDING_SIMILAR_DIRECTORY_NAMES)
            return
        }

        if (comicOrganizeController.isMergingComics) {
            showMessage(ComicOrganizeController.MESSAGE_MERGING_COMICS)
            return
        }

        if (comicOrganizeController.isMergingFiles) {
            showMessage(ComicOrganizeController.MESSAGE_MERGING_FILES)
            return
        }

        val sourceDirectory = File(currentPath)
        if (PrivacyAccessGuard.resolveLocalPathInMode(this, sourceDirectory, false)?.isDirectory != true) {
            showMessage(getString(R.string.message_invalid_directory))
            return
        }

        startActivity(
            Intent(this, ComicMigrationActivity::class.java).apply {
                putExtra(
                    ComicMigrationActivity.EXTRA_SOURCE_DIRECTORY_PATH,
                    sourceDirectory.absolutePath
                )
            }
        )
    }

    private fun openFile(file: File) {
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (_: IllegalArgumentException) {
            showMessage(getString(R.string.message_invalid_file))
            return
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, getMimeType(file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        try {
            startActivity(Intent.createChooser(intent, getString(R.string.open_with)))
        } catch (_: ActivityNotFoundException) {
            showMessage(getString(R.string.message_no_app_for_file))
        }
    }

    private fun privacyDirectoryAction(directory: File): Int? {
        if (!isLocalPageSelected || !Environment.isExternalStorageManager() || !canUseBrowserItem(directory) ||
            isFileTransferInProgress || containsPendingFileTransferSource(directory)
        ) return null
        val target = PrivacyAccessGuard.resolveLocalPath(directory, allowRoot = false) ?: return null
        if (!target.isDirectory) return null
        if (!privacyBrowserActive) {
            return R.string.privacy_set_directory.takeUnless { FileTransferWorkflowController.hasActivePasteTouching(target) }
        }
        if (!PrivacyStore.isPrivacyDirectoryMarked(this, directory.path)) return null
        return if (currentPath == PRIVACY_VIRTUAL_ROOT_PATH) R.string.privacy_remove_directory
        else R.string.privacy_clear_independent_mark
    }

    private fun applyPrivacyDirectoryAction(directory: File, action: Int) {
        val target = PrivacyAccessGuard.resolveLocalPath(directory, allowRoot = false) ?: return
        // A mark already submitted to PrivacyStore can reach its commit check after shutdownNow().
        fun canSaveMark() = !privacyMarkExecutor.isShutdown && !PrivacySessionManager.isInPrivacySpace &&
            Environment.isExternalStorageManager() &&
            PrivacyAccessGuard.resolveLocalPath(target, allowRoot = false) == target
        fun transferRestriction(): Int? = when {
            containsPendingFileTransferSource(target) -> R.string.file_transfer_source_in_use
            FileTransferWorkflowController.hasActivePasteTouching(target) -> R.string.file_transfer_in_progress
            else -> null
        }
        fun reportResult(saved: Boolean, failureMessage: Int = R.string.privacy_directory_write_failed) {
            if (saved) onPrivacyMarksChanged()
            showMessage(when {
                !saved -> failureMessage
                action == R.string.privacy_set_directory -> R.string.privacy_directory_marked
                action == R.string.privacy_remove_directory -> R.string.privacy_directory_removed
                else -> R.string.privacy_independent_mark_removed
            })
        }
        fun addMark() {
            if (privacyDirectoryAction(target) != action) return
            val context = applicationContext
            privacyMarkExecutor.execute {
                var restriction: Int? = null
                val saved = runCatching {
                    PrivacyStore.addPrivacyDirectory(context, target) {
                        restriction = transferRestriction()
                        restriction == null && canSaveMark()
                    }
                }.getOrDefault(false)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        reportResult(saved, restriction ?: R.string.privacy_directory_write_failed)
                    }
                }
            }
        }
        if (action != R.string.privacy_set_directory) {
            if (privacyDirectoryAction(target) == action) {
                reportResult(PrivacyStore.removePrivacyDirectory(this, target))
            }
            return
        }
        when (PrivacyStore.credentialState(this)) {
            PrivacyStore.CredentialState.UNINITIALIZED -> privacyAuth.startInitializationFlow(
                target, canCommit = { canSaveMark() && transferRestriction() == null }
            ) {
                onPrivacyMarksChanged()
                showMessage(R.string.privacy_first_mark_hint)
            }
            PrivacyStore.CredentialState.READY -> addMark()
            PrivacyStore.CredentialState.PIN_ONLY_RECOVERABLE -> privacyAuth.showPinRecoveryPatternFlow(::addMark)
            PrivacyStore.CredentialState.CORRUPTED_LOCKED -> privacyAuth.showCorruptedNotice()
        }
    }

    private fun showDirectoryMenu(directory: File) {
        if (!canUseBrowserItem(directory)) return
        val dialog = BottomSheetDialog(this)
        val epoch = browserOperationEpoch()
        fun canUseMenu() = dialog.isShowing && inBrowserOperationScope(epoch) && canUseBrowserItem(directory)
        val content = layoutInflater.inflate(R.layout.bottom_sheet_directory_actions, null)
        val tvDirectoryActionTitle = content.findViewById<TextView>(R.id.tvDirectoryActionTitle)
        val btnFavoritePath = content.findViewById<TextView>(R.id.btnFavoritePathAction)
        val btnPrivacyAction = content.findViewById<TextView>(R.id.btnPrivacyDirectoryAction)
        val btnBookcaseDirectory = content.findViewById<TextView>(R.id.btnBookcaseDirectoryAction)
        val btnSetChildDirectoriesAsBookcases =
            content.findViewById<TextView>(R.id.btnSetChildDirectoriesAsBookcases)
        val btnCancelChildDirectoriesAsBookcases =
            content.findViewById<TextView>(R.id.btnCancelChildDirectoriesAsBookcases)
        val btnCopyPathName = content.findViewById<TextView>(R.id.btnCopyPathName)
        val btnRenameDirectoryName = content.findViewById<TextView>(R.id.btnRenameDirectoryName)
        val btnCopyDirectory = content.findViewById<TextView>(R.id.btnCopyDirectory)
        val btnCutDirectory = content.findViewById<TextView>(R.id.btnCutDirectory)
        val btnDeleteDirectory = content.findViewById<TextView>(R.id.btnDeleteDirectory)
        val isFavorite = FavoritePathStore.isFavorite(this, directory)
        val isProtectedByPendingTransfer = containsPendingFileTransferSource(directory)
        val topLevelPrivate = privacyBrowserActive &&
            PrivacyAccessGuard.directoryChangeRestriction(this, directory, true) == R.string.privacy_top_level_operation_denied
        val canStartTransfer = pendingFileTransfer == null && !isFileTransferInProgress

        tvDirectoryActionTitle.text = directory.name
        sizeBottomSheetActionIcons(
            btnFavoritePath,
            btnPrivacyAction,
            btnBookcaseDirectory,
            btnSetChildDirectoriesAsBookcases,
            btnCancelChildDirectoriesAsBookcases,
            btnCopyPathName,
            btnRenameDirectoryName,
            btnCopyDirectory,
            btnCutDirectory,
            btnDeleteDirectory
        )
        btnFavoritePath.text = getString(
            if (isFavorite) R.string.cancel_favorite else R.string.favorite_path_action
        )
        val privacyAction = privacyDirectoryAction(directory)
        if (privacyAction != null) {
            btnPrivacyAction.visibility = View.VISIBLE
            btnPrivacyAction.setText(privacyAction)
            btnPrivacyAction.setOnClickListener {
                if (!canUseMenu() || privacyDirectoryAction(directory) != privacyAction) return@setOnClickListener
                dialog.dismiss()
                applyPrivacyDirectoryAction(directory, privacyAction)
            }
        }
        val isBookcase = AppSettings.isBookcaseDirectory(this, directory)
        btnBookcaseDirectory.text = getString(
            if (isBookcase) R.string.cancel_bookcase else R.string.set_as_bookcase
        )

        btnBookcaseDirectory.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            val enableBookcase = !AppSettings.isBookcaseDirectory(this, directory)
            AppSettings.setBookcaseDirectory(this, directory, enableBookcase)
            showMessage(
                getString(
                    if (enableBookcase) R.string.bookcase_enabled else R.string.bookcase_disabled
                )
            )
            dialog.setOnDismissListener {
                resetFileListState()
                listView.post {
                    if (!isFinishing && !isDestroyed) {
                        fileListAdapter.notifyDataSetChangedWhenIdle(listView)
                    }
                }
            }
            dialog.dismiss()
        }

        btnSetChildDirectoriesAsBookcases.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            updateChildDirectoryBookcases(directory, enabled = true)
        }

        btnCancelChildDirectoriesAsBookcases.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            updateChildDirectoryBookcases(directory, enabled = false)
        }

        btnFavoritePath.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            if (FavoritePathStore.isFavorite(this, directory)) {
                FavoritePathStore.remove(this, directory)
                showMessage(getString(R.string.favorite_path_removed))
                notifyListChanged()
                dialog.dismiss()
                return@setOnClickListener
            }

            val result = FavoritePathStore.record(this, directory)
            when (result) {
                FavoritePathStore.RecordResult.ADDED,
                FavoritePathStore.RecordResult.ALREADY_EXISTS -> {
                    showMessage(getString(R.string.favorite_path_added))
                    notifyListChanged()
                }

                FavoritePathStore.RecordResult.LIMIT_REACHED -> {
                    showMessage(getString(R.string.favorite_path_limit_reached))
                }

                FavoritePathStore.RecordResult.INVALID -> {
                    showMessage(getString(R.string.message_invalid_directory))
                }

                FavoritePathStore.RecordResult.STORAGE_ERROR -> {
                    showMessage(getString(R.string.stored_collection_unreadable))
                }
            }
            dialog.dismiss()
        }

        btnCopyPathName.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            copyToClipboard(
                label = getString(R.string.copy_path_name),
                text = directory.absolutePath,
                copiedMessage = getString(R.string.copied_path)
            )
            dialog.dismiss()
        }

        btnCopyDirectory.isEnabled = canStartTransfer
        btnCutDirectory.isEnabled = canStartTransfer
        btnCopyDirectory.alpha = if (canStartTransfer) 1f else 0.38f
        btnCutDirectory.alpha = if (canStartTransfer) 1f else 0.38f
        btnRenameDirectoryName.isEnabled = !isProtectedByPendingTransfer
        btnDeleteDirectory.isEnabled = !isProtectedByPendingTransfer
        btnRenameDirectoryName.alpha = if (isProtectedByPendingTransfer) 0.38f else 1f
        btnDeleteDirectory.alpha = if (isProtectedByPendingTransfer) 0.38f else 1f
        if (topLevelPrivate) {
            btnCopyDirectory.visibility = View.GONE
            btnCutDirectory.visibility = View.GONE
            btnRenameDirectoryName.visibility = View.GONE
        }

        btnCopyDirectory.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            beginFileTransfer(directory, FileTransferMode.COPY)
        }

        btnCutDirectory.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            beginFileTransfer(directory, FileTransferMode.CUT)
        }

        btnRenameDirectoryName.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            showRenameDirectoryDialog(directory)
        }

        btnDeleteDirectory.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            confirmDeleteDirectory(directory)
        }

        browserItemMenu = dialog
        if (privacyBrowserActive) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.showRoundedContent(content)
    }

    private fun updateChildDirectoryBookcases(directory: File, enabled: Boolean) {
        val epoch = browserOperationEpoch()
        if (!canUseBrowserItem(directory)) return
        directoryLoadExecutor.execute {
            if (!matchesBrowserOperationEpoch(epoch)) return@execute
            val childDirectories = try {
                if (PrivacyAccessGuard.resolveLocalPathInMode(applicationContext, directory, epoch != null)?.isDirectory != true) {
                    null
                } else {
                    directory.listFiles()
                        ?.filter { !it.name.startsWith(".") && it.isDirectory &&
                            PrivacyAccessGuard.resolveLocalPathInMode(applicationContext, it, epoch != null) != null }
                }
            } catch (_: SecurityException) {
                null
            }

            val changedCount = childDirectories?.takeIf { matchesBrowserOperationEpoch(epoch) }?.let {
                AppSettings.setBookcaseDirectories(this, it, enabled)
            }

            runOnUiThread {
                if (isFinishing || isDestroyed || !inBrowserOperationScope(epoch)) {
                    return@runOnUiThread
                }

                when {
                    childDirectories == null -> {
                        showMessage(getString(R.string.directory_read_failed))
                    }

                    childDirectories.isEmpty() -> {
                        showMessage(getString(R.string.no_visible_child_directories))
                    }

                    else -> {
                        val updatedCount = changedCount ?: 0
                        if (updatedCount > 0) {
                            fileListAdapter.notifyDataSetChangedWhenIdle(listView)
                        }
                        showMessage(
                            getString(
                                if (enabled) {
                                    R.string.child_bookcases_added
                                } else {
                                    R.string.child_bookcases_removed
                                },
                                updatedCount
                            )
                        )
                    }
                }
            }
        }
    }

    private fun showRenameDirectoryDialog(directory: File) {
        if (!allowDirectoryOperation(directory)) return
        if (!directory.isDirectory) {
            showMessage(getString(R.string.message_invalid_directory))
            return
        }

        val input = EditText(this).apply {
            setSingleLine(true)
            setText(directory.name)
            setSelection(text.length)
        }

        val epoch = browserOperationEpoch()
        showBrowserOperationDialog(AlertDialog.Builder(this)
            .setTitle(R.string.rename_directory_name_title)
            .setView(input)
            .setPositiveButton(R.string.confirm) { dialog, _ ->
                if (dialog in browserOperationDialogs && inBrowserOperationScope(epoch)) {
                    renameDirectory(directory, input.text?.toString().orEmpty())
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .createRounded())
    }

    private fun renameDirectory(directory: File, rawName: String) {
        if (!allowDirectoryOperation(directory)) return
        if (!directory.isDirectory) {
            showMessage(R.string.message_invalid_directory)
            return
        }
        if (containsPendingFileTransferSource(directory)) {
            showMessage(getString(R.string.file_transfer_source_in_use))
            return
        }
        val parent = directory.parentFile ?: run {
            showMessage(getString(R.string.rename_directory_name_failed))
            return
        }
        val trimmedName = rawName.trim()
        val nameErrorMessage = when (DirectoryTransferOperations.directoryNameError(trimmedName)) {
            null -> null
            DirectoryTransferOperations.CreateDirectoryResult.EMPTY_NAME -> R.string.rename_directory_name_empty
            DirectoryTransferOperations.CreateDirectoryResult.HIDDEN_NAME -> R.string.directory_name_hidden
            else -> R.string.rename_directory_name_invalid
        }
        if (nameErrorMessage != null) {
            showMessage(nameErrorMessage)
            return
        }
        if (trimmedName == directory.name) {
            return
        }

        val targetDirectory = File(parent, trimmedName)
        if (!PrivacyAccessGuard.allowsLocalChild(this, parent, targetDirectory, privacyBrowserActive) ||
            PrivacyStore.hasOwnOrDescendantPrivacyMark(this, targetDirectory.path)
        ) {
            showMessage(R.string.privacy_operation_denied)
            return
        }
        if (targetDirectory.exists()) {
            showMessage(getString(R.string.rename_directory_name_exists))
            return
        }

        val updateEbookProgress = EbookProgressStore.prepareMove(this, directory)
        val renamed = directory.renameTo(targetDirectory)
        if (!renamed) {
            showMessage(getString(R.string.rename_directory_name_failed))
            return
        }

        updateEbookProgress?.invoke(targetDirectory)
        FavoritePathStore.moveDirectory(this, directory, targetDirectory)
        FavoriteComicStore.moveDirectory(this, directory, targetDirectory)
        ReadingHistoryStore.moveDirectory(this, directory, targetDirectory)
        ReaderProgressStore.moveDirectory(this, directory, targetDirectory)
        AppSettings.renameBookcaseDirectory(this, directory, targetDirectory)

        invalidateDirectoryChildCount(parent)
        invalidateDirectoryChildCount(directory)
        showMessage(getString(R.string.rename_directory_name_success))
        loadCurrentDirectory(targetDirectory.absolutePath)
    }

    private fun isPendingFileTransferSource(file: File): Boolean =
        fileTransferController.isPendingTransferSource(file)

    private fun containsPendingFileTransferSource(directory: File): Boolean =
        fileTransferController.containsPendingTransferSource(directory)



    private fun restorePendingFileTransfer(savedInstanceState: Bundle?) {
        val state = savedInstanceState ?: return
        val sourcePath = state.getString(KEY_PENDING_FILE_TRANSFER_PATH)
            ?: return
        val modeName = state.getString(KEY_PENDING_FILE_TRANSFER_MODE)
            ?: return
        val mode = FileTransferMode.values().firstOrNull { it.name == modeName }
            ?: return
        val source = File(sourcePath)
        val isDirectory = state.getBoolean(KEY_PENDING_FILE_TRANSFER_IS_DIRECTORY)
        if (PrivacyAccessGuard.resolveLocalPathInMode(this, source, false) == null ||
            (isDirectory && PrivacyAccessGuard.directoryChangeRestriction(this, source, false) != null)
        ) return
        val sourceExists = if (isDirectory) source.isDirectory else source.isFile
        if (!sourceExists) {
            return
        }

        val transfer = PendingFileTransfer(sourcePath, mode, isDirectory)
        fileTransferController.restore(transfer, sourceExists)
    }

    private fun beginFileTransfer(file: File, mode: FileTransferMode) {
        fileTransferWorkflowController.beginFileTransfer(file, mode)
    }

    private fun updateFileTransferToolbar() {
        val transfer = browserPendingTransfer
        val isActive = transfer != null
        val canUseLocalSourceActions = isLocalPageSelected && !replacingPrivateBrowser
        val atPrivacyRoot = currentPath == PRIVACY_VIRTUAL_ROOT_PATH
        val pasteInCurrentArea = transfer?.let { inBrowserOperationScope(it.privacyEpoch) } == true && !atPrivacyRoot
        val normalToolbarButtons = arrayOf(
            btnFavoritePaths,
            btnFavoriteComics,
            btnReadingHistory,
            btnSort,
            btnClassify,
            btnSearch
        )
        normalToolbarButtons.forEach { button ->
            button.visibility = if (isActive) View.GONE else View.VISIBLE
            button.isEnabled = !isActive && canUseLocalSourceActions
            button.alpha = if (!isActive && canUseLocalSourceActions) 1f else 0.38f
        }
        if (privacyBrowserActive) {
            if (atPrivacyRoot) btnClassify.visibility = View.GONE
        }
        val canNavigateBack = isLocalPageSelected || (isNasSourceSelected && currentNasRelativePath.isNotEmpty())
        btnBack.contentDescription = getString(if (atPrivacyRoot) R.string.privacy_exit_space else R.string.back)
        btnBack.visibility = if (isActive) View.GONE else View.VISIBLE
        btnBack.isEnabled = !isActive && !nasDownloadInProgress && canNavigateBack &&
            !nasDirectoryLoadInProgress
        btnBack.alpha = if (btnBack.isEnabled) 1f else 0.38f

        val canSwitchSource = pendingFileTransfer == null && !nasDownloadInProgress
        sourceNasButton.isEnabled = canSwitchSource
        sourceHomeButton.isEnabled = canSwitchSource
        sourceLocalButton.isEnabled = canSwitchSource
        sourceNasButton.isSelected = isNasSourceSelected
        sourceHomeButton.isSelected = selectedPage == MainPage.HOME
        sourceLocalButton.isSelected = isLocalPageSelected
        sourceSwitchTrack.alpha = if (canSwitchSource) 1f else 0.45f

        btnIncognitoMode.isEnabled = !isActive && !nasDownloadInProgress
        btnHelp.isEnabled = !isActive && !nasDownloadInProgress
        btnOptions.isEnabled = !isActive && !nasDownloadInProgress
        btnIncognitoMode.alpha = if (isActive || nasDownloadInProgress) 0.38f else 1f
        btnHelp.alpha = if (isActive || nasDownloadInProgress) 0.38f else 1f
        btnOptions.alpha = if (isActive || nasDownloadInProgress) 0.38f else 1f

        btnPasteFile.visibility = if (pasteInCurrentArea) View.VISIBLE else View.GONE
        btnCreateTransferDirectory.visibility = if (pasteInCurrentArea) View.VISIBLE else View.GONE
        btnExitFileTransfer.visibility = if (isActive) View.VISIBLE else View.GONE
        btnTransferParent.visibility = if (isActive && !atPrivacyRoot) View.VISIBLE else View.GONE
        if (transfer != null) {
            btnPasteFile.setImageResource(
                if (transfer.mode == FileTransferMode.COPY) {
                    R.drawable.png_file_copy_icon
                } else {
                    R.drawable.png_file_cut_icon
                }
            )
        }

        val canInteract = isActive && !isBrowserTransferInProgress
        btnPasteFile.isEnabled = canInteract && pasteInCurrentArea
        btnCreateTransferDirectory.isEnabled = canInteract && pasteInCurrentArea
        btnExitFileTransfer.isEnabled = canInteract
        btnTransferParent.isEnabled = canInteract
        listView.isEnabled = !isBrowserTransferInProgress && canUseLocalSourceActions
        nasDirectoryListView.isEnabled = !isFileTransferInProgress &&
            !nasDirectoryLoadInProgress && !nasDownloadInProgress
    }

    private fun selectFileSource(targetPage: MainPage) {
        if (targetPage == selectedPage || pendingFileTransfer != null) return
        if (targetPage == MainPage.HOME && !sourceHomeButton.isVisible) return

        val previousPage = selectedPage
        var replacingLocal = false
        when (previousPage) {
            MainPage.HOME -> {
                if (!preservingPendingNasReopenOnSwitch) {
                    cancelHomeOpenOperation()
                }
                if (::homeContent.isInitialized) {
                    homeContent.onHide()
                }
                sidePanelController.dismissSidePanelsImmediately()
                syncScrimAccessibility()
            }
            MainPage.NAS -> {
                invalidateNasInteractions()
                cancelNasDirectoryRequest()
            }
            MainPage.LOCAL -> {
                if (!preservingPendingNasReopenOnSwitch) {
                    invalidateNasInteractions()
                }
                val restorePath = PrivacySessionManager.exitPrivacySpace()
                    ?: PrivacySessionManager.consumePendingNormalRestorePath()
                replacingLocal = replacingPrivateBrowser || restorePath != null
                if (restorePath != null) {
                    pendingNormalReturnPath = restorePath
                    localDirectoryLoadInProgress = false
                } else if (!replacingLocal) {
                    if (localDirectoryLoadInProgress) {
                        localDirectoryInvalidatedWhileHidden = true
                        localDirectoryLoadInProgress = false
                    } else {
                        captureFileListScrollState()?.let(::normalScrollState)?.let(directoryScrollStateCache::save)
                        saveCurrentPath()
                    }
                } else {
                    localDirectoryLoadInProgress = false
                }
                directoryLoadGeneration.incrementAndGet()
                directoryRefreshController.cancelPendingDirectoryPresentation()
                privacyPullDownLayout.cancelPull()
                sidePanelController.dismissSidePanelsImmediately()
                syncScrimAccessibility()
                dismissBrowserItemMenu()
                dismissOrganizeUi()
                dismissBrowserOperationDialogs()
                if (replacingLocal) {
                    clearBrowserRows()
                }
            }
        }

        if (safePrivacyDrawScheduled) {
            cancelSafePrivacyDrawListener()
        }
        val generation = ++sourceTransitionGeneration
        listView.animate().cancel()
        nasEmptyState.animate().cancel()
        listView.translationX = 0f
        listView.alpha = 1f
        nasEmptyState.translationX = 0f
        nasEmptyState.alpha = 1f
        listView.visibility = if (previousPage == MainPage.LOCAL && !replacingLocal) View.VISIBLE else View.GONE
        nasEmptyState.visibility = if (previousPage == MainPage.NAS) View.VISIBLE else View.GONE

        selectedPage = targetPage
        applySelectedPageChrome(targetPage)
        when (targetPage) {
            MainPage.HOME -> {
                updateSourcePathDisplay()
                completeSafePrivacyDrawIfReplacing()
                if (isActivityResumed && !isFinishing && !isDestroyed && ::homeContent.isInitialized) {
                    lastHomeKnownStoragePermission = Environment.isExternalStorageManager()
                    homeContent.onShow()
                }
            }
            MainPage.NAS -> {
                updateSourcePathDisplay()
                updateNasEmptyState(
                    reopenActionGeneration = if (preservingPendingNasReopenOnSwitch) {
                        pendingNasArchiveReopen?.actionGeneration
                    } else {
                        null
                    }
                )
                updateNasCacheSummary()
                completeSafePrivacyDrawIfReplacing()
            }
            MainPage.LOCAL -> {
                val returnPath = pendingNormalReturnPath
                pendingNormalReturnPath = null
                val invalidated = localDirectoryInvalidatedWhileHidden
                localDirectoryInvalidatedWhileHidden = false
                val downloadedDirectory = pendingLocalDownloadDirectory
                pendingLocalDownloadDirectory = null

                if (!Environment.isExternalStorageManager()) {
                    etPath.setText(R.string.storage_permission_required)
                    fileItems.clear()
                    notifyListChanged()
                    localDirectoryLoadInProgress = false
                    localDirectoryInvalidatedWhileHidden = true
                    completeSafePrivacyDrawIfReplacing()
                } else if (!browserInitialized) {
                    if (returnPath != null) {
                        if (!openPendingCenteredTargetIfPresent()) {
                            openNormalDirectoryAfterPrivacy(returnPath)
                        }
                    } else {
                        initializeBrowserIfPermitted(scrollStateToRestore = directoryScrollStateCache.get(savedCurrentPath()))
                    }
                } else {
                    var localPathChanged = false
                    val resolvedPath = PrivacyAccessGuard.resolveNormalRestoreDirectory(this, returnPath ?: currentPath)?.path
                        ?: STORAGE_ROOT_PATH
                    if (resolvedPath != currentPath) {
                        clearBrowserRows()
                        setCurrentPath(resolvedPath)
                        localPathChanged = true
                    } else if (invalidated) {
                        clearBrowserRows()
                    }
                    if (returnPath != null ||
                        localPathChanged ||
                        replacingPrivateBrowser ||
                        invalidated ||
                        downloadedDirectory?.path == currentPath
                    ) {
                        loadCurrentDirectory(scrollStateToRestore = directoryScrollStateCache.get(currentPath))
                    } else {
                        updateSourcePathDisplay()
                        syncLocalFavoriteMarkersIfInitialized()
                    }
                }
            }
        }
        if (waitingForSafePrivacyDraw && !privacyBrowserActive && !replacingPrivateBrowser && !safePrivacyDrawScheduled) {
            scheduleSafePrivacyDraw()
        }
        updateSourceSwitchAppearance(targetPage)
        updateFileTransferToolbar()

        val animateBetweenLocalAndNas =
            (previousPage == MainPage.LOCAL && targetPage == MainPage.NAS) ||
                (previousPage == MainPage.NAS && targetPage == MainPage.LOCAL)
        val width = findViewById<View>(R.id.fileListPanel).width.toFloat()
        if (replacingLocal || !animateBetweenLocalAndNas || width <= 0f) {
            listView.visibility = if (targetPage == MainPage.LOCAL) View.VISIBLE else View.GONE
            nasEmptyState.visibility = if (targetPage == MainPage.NAS) View.VISIBLE else View.GONE
            return
        }

        val isNas = targetPage == MainPage.NAS
        val outgoing = if (previousPage == MainPage.NAS) nasEmptyState else listView
        val incoming = if (isNas) nasEmptyState else listView
        incoming.translationX = if (isNas) width else -width
        incoming.alpha = 0.96f
        incoming.visibility = View.VISIBLE

        outgoing.animate()
            .translationX(if (isNas) -width else width)
            .alpha(0.96f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (generation == sourceTransitionGeneration) {
                    outgoing.visibility = View.GONE
                    outgoing.translationX = 0f
                    outgoing.alpha = 1f
                }
            }
            .start()
        incoming.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun updateSourceVisibility(homeEnabled: Boolean, nasEnabled: Boolean) {
        if (homeEnabled) ensureHomeContent()
        sourceHomeButton.isVisible = homeEnabled
        sourceNasButton.isVisible = nasEnabled
        sourceSwitchDock.isVisible = homeEnabled || nasEnabled
        listView.updatePadding(bottom = if (sourceSwitchDock.isVisible) sourceSwitchDock.layoutParams.height else 0)
    }

    private fun refreshSourceAvailability() {
        val homeEnabled = AppSettings.isHomeEnabled(this)
        val nasEnabled = NasShareStore.isNasEnabled(this)
        updateSourceVisibility(homeEnabled, nasEnabled)
        if (!nasEnabled) invalidateNasInteractions()
        if ((!homeEnabled && selectedPage == MainPage.HOME) || (!nasEnabled && isNasSourceSelected)) {
            selectFileSource(if (homeEnabled) MainPage.HOME else MainPage.LOCAL)
        }
        updateSourceSwitchAppearance(selectedPage, animate = false)
    }

    private fun applySelectedPageChrome(targetPage: MainPage) {
        val showBrowser = targetPage != MainPage.HOME
        val browserVisibility = if (showBrowser) View.VISIBLE else View.GONE
        linearLayoutPath.visibility = browserVisibility
        linearLayoutTool.visibility = browserVisibility
        fileListPanel.visibility = browserVisibility
        if (::homeContentRoot.isInitialized) homeContentRoot.isVisible = !showBrowser
        if (::sourceSwitchDock.isInitialized) {
            // 首页会滚到导航栏后方，按钮未处理的触摸由底栏接住。
            sourceSwitchDock.isClickable = !showBrowser
            syncScrimAccessibility()
            if (showBrowser) {
                sourceSwitchDock.background = null
            } else {
                sourceSwitchDock.setBackgroundResource(R.drawable.bg_home_dock_fade)
            }
        }
    }

    private fun syncScrimAccessibility() {
        if (!::sourceSwitchDock.isInitialized || !::readingHistoryScrim.isInitialized) return
        sourceSwitchDock.importantForAccessibility =
            if (readingHistoryScrim.isVisible) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            } else if (sourceSwitchDock.isClickable) {
                // 空白区域只挡触摸，不作为额外的无障碍按钮。
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
    }

    private fun sourceSwitchButtonFor(targetPage: MainPage): View = when (targetPage) {
        MainPage.NAS -> sourceNasButton
        MainPage.HOME -> sourceHomeButton
        MainPage.LOCAL -> sourceLocalButton
    }

    private fun syncSourceSwitchTrackWidth() {
        if (!::sourceSwitchTrack.isInitialized || !::sourceSwitchDock.isInitialized) return
        if (!sourceSwitchDock.isVisible) return
        val visibleCount = if (sourceHomeButton.isVisible && sourceNasButton.isVisible) 3 else 2
        val segmentWidthPx = resources.getDimensionPixelSize(R.dimen.file_source_switch_segment_width)
        val paddingPx = (sourceSwitchTrack.paddingStart + sourceSwitchTrack.paddingEnd)
            .takeIf { it > 0 }
            ?: (resources.getDimensionPixelSize(R.dimen.space_xs) * 2)
        val idealWidthPx = visibleCount * segmentWidthPx + paddingPx
        val dockAvailablePx = if (sourceSwitchDock.width > 0) {
            (sourceSwitchDock.width - sourceSwitchDock.paddingStart - sourceSwitchDock.paddingEnd).coerceAtLeast(1)
        } else {
            idealWidthPx
        }
        val targetWidth = minOf(idealWidthPx, dockAvailablePx)
        val params = sourceSwitchTrack.layoutParams
        if (params.width != targetWidth) {
            params.width = targetWidth
            sourceSwitchTrack.layoutParams = params
            sourceSwitchTrack.requestLayout()
        }
    }

    private fun alignSourceSwitchThumb(targetPage: MainPage, animate: Boolean) {
        if (!::sourceSwitchThumb.isInitialized || !::sourceSwitchTrack.isInitialized) return
        val selectedButton = sourceSwitchButtonFor(targetPage)
        if (selectedButton.width <= 0 || sourceSwitchTrack.width <= 0) {
            return
        }
        val targetThumbWidth = selectedButton.width
        val thumbParams = sourceSwitchThumb.layoutParams
        val widthChanged = thumbParams.width != targetThumbWidth
        if (widthChanged) {
            thumbParams.width = targetThumbWidth
            sourceSwitchThumb.layoutParams = thumbParams
        }
        val targetTranslationX =
            (sourceSwitchButtons.left + selectedButton.left - sourceSwitchThumb.left).toFloat()
        sourceSwitchThumb.animate().cancel()
        if (animate && !widthChanged && sourceSwitchTrack.isLaidOut) {
            sourceSwitchThumb.animate()
                .translationX(targetTranslationX)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            sourceSwitchThumb.translationX = targetTranslationX
        }
    }

    private fun updateSourceSwitchAppearance(targetPage: MainPage, animate: Boolean = true) {
        val isNas = targetPage == MainPage.NAS
        val isHome = targetPage == MainPage.HOME
        val isLocal = targetPage == MainPage.LOCAL
        val activeColor = getColor(R.color.home_blue)
        val inactiveColor = getColor(R.color.comiclab_text_secondary)
        val nasColor = if (isNas) activeColor else inactiveColor
        val homeColor = if (isHome) activeColor else inactiveColor
        val localColor = if (isLocal) activeColor else inactiveColor
        sourceNasLabel.setTextColor(nasColor)
        sourceNasIcon.setColorFilter(nasColor)
        sourceHomeLabel.setTextColor(homeColor)
        sourceHomeIcon.setColorFilter(homeColor)
        sourceLocalLabel.setTextColor(localColor)
        sourceLocalIcon.setColorFilter(localColor)
        sourceNasButton.isSelected = isNas
        sourceHomeButton.isSelected = isHome
        sourceLocalButton.isSelected = isLocal
        sourceNasButton.contentDescription = getString(R.string.source_nas)
        sourceHomeButton.contentDescription = getString(R.string.source_home)
        sourceLocalButton.contentDescription = getString(R.string.source_local)

        syncSourceSwitchTrackWidth()
        alignSourceSwitchThumb(targetPage, animate)
    }

    private fun updateSourcePathDisplay() {
        when (selectedPage) {
            MainPage.HOME -> etPath.text.clear()
            MainPage.NAS -> {
                val profile = selectedNasProfile
                if (profile == null) {
                    etPath.setText(R.string.nas_not_connected_path)
                } else {
                    val remotePathParts = currentNasRelativePath
                        .split('\\', '/')
                        .filter(String::isNotBlank)
                    etPath.setText(
                        (listOf("NAS", profile.name) + remotePathParts)
                            .joinToString("/")
                    )
                }
            }
            MainPage.LOCAL -> {
                if (Environment.isExternalStorageManager()) {
                    if (currentPath == PRIVACY_VIRTUAL_ROOT_PATH) etPath.setText(R.string.privacy_browser_title)
                    else etPath.setText(currentPath)
                } else {
                    etPath.setText(R.string.storage_permission_required)
                }
            }
        }
    }

    private fun updateNasEmptyState(reopenActionGeneration: Int? = null) {
        val profiles = runCatching { NasShareStore.load(this) }.getOrNull()
        if (profiles == null) {
            invalidateNasInteractions()
            availableNasProfiles = emptyList()
            selectedNasProfile = null
            showNasPlaceholder(
                R.string.nas_share_config_read_failed,
                R.string.nas_share_config_read_failed,
                R.string.nas_manage_shares
            )
            return
        }

        availableNasProfiles = profiles
        if (profiles.isEmpty()) {
            invalidateNasInteractions()
            selectedNasProfile = null
            currentNasRelativePath = ""
            showNasPlaceholder(
                R.string.nas_not_connected_title,
                R.string.nas_not_connected_message,
                R.string.nas_manage_shares
            )
            updateSourcePathDisplay()
            return
        }

        val previousProfile = selectedNasProfile
        val activeShareId = runCatching { NasShareStore.activeShareId(this) }.getOrNull()
        val profile = profiles.firstOrNull { it.id == activeShareId }
        if (profile != null) {
            val profileChanged = previousProfile == null || !matchesNasProfileIdentity(previousProfile, profile)
            if (profileChanged) {
                invalidateNasInteractions()
                currentNasRelativePath = ""
            }
            selectedNasProfile = profile
            showNasBrowserContent(profiles)
            updateNasPathDisplay()
            loadNasDirectory(
                explicitRetryActionGeneration = if (profileChanged) null else reopenActionGeneration
            )
            return
        }

        invalidateNasInteractions()
        currentNasRelativePath = ""
        selectedNasProfile = null
        showNasPlaceholder(
            R.string.nas_no_active_share_title,
            R.string.nas_no_active_share_message,
            R.string.nas_manage_shares
        )
    }

    private fun showNasPlaceholder(titleResId: Int, messageResId: Int, actionResId: Int) {
        nasBrowserContent.visibility = View.GONE
        nasEmptyPlaceholder.visibility = View.VISIBLE
        nasEmptyTitle.setText(titleResId)
        nasEmptyMessage.setText(messageResId)
        btnNasManageShares.setText(actionResId)
        btnNasManageShares.visibility = View.VISIBLE
        btnNasSwitchShare.visibility = View.GONE
        cancelNasDirectoryRequest()
        displayedNasDirectory = null
        updateSourcePathDisplay()
        updateFileTransferToolbar()
        updateNasCacheSummary()
    }

    private fun showNasBrowserContent(profiles: List<NasShareProfile>) {
        nasEmptyPlaceholder.visibility = View.GONE
        nasBrowserContent.visibility = View.VISIBLE
        btnNasSwitchShare.visibility = if (profiles.size > 1) View.VISIBLE else View.GONE
        updateNasCacheSummary()
    }

    private fun showNasProfilePicker(profiles: List<NasShareProfile>) {
        if (profiles.isEmpty()) {
            openNasShareSettings()
            return
        }
        if (profiles.size == 1) {
            selectNasProfile(profiles.single())
            return
        }
        if (isNasProfileChooserShowing || isFinishing || isDestroyed) {
            return
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_choose_share_title)
            .setItems(profiles.map(NasShareProfile::name).toTypedArray()) { _, index ->
                profiles.getOrNull(index)?.let(::selectNasProfile)
            }
            .setNegativeButton(R.string.cancel, null)
            .createRounded()
        isNasProfileChooserShowing = true
        dialog.setOnDismissListener {
            isNasProfileChooserShowing = false
        }
        dialog.show()
    }

    private fun matchesNasProfileIdentity(first: NasShareProfile, second: NasShareProfile): Boolean =
        first.id == second.id &&
            first.host == second.host &&
            first.shareName == second.shareName &&
            first.username == second.username

    private fun canShowNasDialog(): Boolean = nasActivityForeground && !isFinishing && !isDestroyed

    private fun dismissNasInteractionDialog(expectedDialog: AlertDialog? = null) {
        val dialog = nasInteractionDialog
        if (expectedDialog != null && dialog !== expectedDialog) {
            return
        }
        val input = nasInteractionDialogInput
        nasInteractionDialog = null
        nasInteractionDialogInput = null
        input?.text?.clear()
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
    }

    private fun invalidateNasActionIfCurrent(actionGeneration: Int) {
        if (activeNasActionGeneration == actionGeneration) {
            activeNasActionGeneration = null
        }
        pendingNasArchiveReopen = pendingNasArchiveReopen?.takeIf {
            it.actionGeneration != actionGeneration
        }
        if (nasActionGeneration == actionGeneration) {
            nasActionGeneration++
        }
    }

    private fun invalidateNasInteractions() {
        nasActionGeneration++
        activeNasActionGeneration = null
        pendingNasArchiveReopen = null
        dismissNasInteractionDialog()
    }

    private fun showNasInteractionDialog(
        actionGeneration: Int,
        dialog: AlertDialog,
        input: EditText? = null
    ): Boolean {
        dismissNasInteractionDialog()
        if (!canShowNasDialog() || actionGeneration != nasActionGeneration) {
            input?.text?.clear()
            return false
        }
        activeNasActionGeneration = actionGeneration
        nasInteractionDialog = dialog
        nasInteractionDialogInput = input
        dialog.setOnDismissListener {
            if (nasInteractionDialog === dialog) {
                nasInteractionDialog = null
                if (nasInteractionDialogInput === input) {
                    nasInteractionDialogInput = null
                }
            }
            input?.text?.clear()
            invalidateNasActionIfCurrent(actionGeneration)
        }
        return try {
            dialog.show()
            true
        } catch (_: Exception) {
            if (nasInteractionDialog === dialog) {
                nasInteractionDialog = null
                if (nasInteractionDialogInput === input) {
                    nasInteractionDialogInput = null
                }
            }
            input?.text?.clear()
            dialog.setOnDismissListener(null)
            invalidateNasActionIfCurrent(actionGeneration)
            false
        }
    }

    private fun selectNasProfile(profile: NasShareProfile) {
        try {
            NasShareStore.setActiveShare(this, profile.id)
        } catch (_: Exception) {
            showMessage(R.string.nas_share_enable_failed)
            return
        }
        invalidateNasInteractions()
        val targetChanged = selectedNasProfile?.let { !matchesNasProfileIdentity(it, profile) } ?: true
        selectedNasProfile = profile
        if (targetChanged) {
            currentNasRelativePath = ""
        }
        showNasBrowserContent(availableNasProfiles)
        updateNasPathDisplay()
        loadNasDirectory()
    }

    private fun showNasArchiveActions(entry: NasDirectoryEntry) {
        if (nasDownloadInProgress || isFinishing || isDestroyed) return

        val dialog = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.bottom_sheet_nas_archive_actions, null)
        content.findViewById<TextView>(R.id.tvNasArchiveActionTitle).text = entry.name
        val btnRead = content.findViewById<TextView>(R.id.btnReadNasArchive)
        val btnDownloadToLocal = content.findViewById<TextView>(R.id.btnDownloadNasArchiveToLocal)
        sizeBottomSheetActionIcons(btnRead, btnDownloadToLocal)
        btnRead.setOnClickListener {
            dialog.dismiss()
            startNasArchiveDownload(entry)
        }
        btnDownloadToLocal.setOnClickListener {
            dialog.dismiss()
            startNasArchiveDownload(entry, saveToLocal = true)
        }
        dialog.showRoundedContent(content)
    }

    private fun updateNasPathDisplay() {
        nasPathStateSink.text = currentNasRelativePath
        updateSourcePathDisplay()
    }

    private fun reopenNasArchive(
        file: File,
        openArchive: Boolean = true,
        openOptions: NasReopenOptions? = null
    ) {
        if (nasDownloadInProgress || pendingFileTransfer != null) return
        val source = NasCachedArchiveStore.source(this, file)
        if (source == null) {
            showMessage(R.string.nas_cache_source_unknown)
            return
        }
        val profile = runCatching { NasShareStore.load(this).firstOrNull(source::matches) }.getOrNull()
        if (profile == null || !NasShareStore.isNasEnabled(this)) {
            showMessage(R.string.nas_cache_share_unavailable)
            return
        }
        val directory = runCatching {
            NasShareDirectoryBrowser.parentPath(source.relativePath).also {
                NasShareStore.setActiveShare(this, profile.id)
            }
        }.getOrElse {
            showMessage(R.string.nas_cache_share_unavailable)
            return
        }
        invalidateNasInteractions()
        val actionGeneration = ++nasActionGeneration
        val origin = openOptions?.origin ?: NasOpenOrigin.BROWSER
        val purpose = openOptions?.purpose ?: NasOpenPurpose.BROWSER_OPEN
        val onHomeReady = openOptions?.onHomeReady
        val privacyEpoch: Long? = null
        pendingNasArchiveReopen = if (openArchive) {
            activeNasActionGeneration = actionGeneration
            NasArchiveReopen(
                file = file,
                source = source,
                directory = directory,
                profile = profile,
                actionGeneration = actionGeneration,
                privacyEpoch = privacyEpoch,
                origin = origin,
                purpose = purpose,
                onHomeReady = onHomeReady
            )
        } else {
            null
        }
        selectedNasProfile = profile
        currentNasRelativePath = directory
        if (isNasSourceSelected) {
            showNasBrowserContent(availableNasProfiles)
            loadNasDirectory(
                explicitRetryActionGeneration = actionGeneration.takeIf { openArchive }
            )
        } else {
            preservingPendingNasReopenOnSwitch = openArchive
            try {
                selectFileSource(MainPage.NAS)
            } finally {
                preservingPendingNasReopenOnSwitch = false
            }
        }
    }

    private fun resumeNasArchive(
        profile: NasShareProfile,
        entries: List<NasDirectoryEntry>,
        boundActionGeneration: Int?,
        boundPrivacyEpoch: Long?
    ) {
        val request = pendingNasArchiveReopen ?: return
        pendingNasArchiveReopen = null
        if (boundActionGeneration == null ||
            request.actionGeneration != boundActionGeneration ||
            request.actionGeneration != nasActionGeneration ||
            !canShowNasDialog() ||
            !isNasSourceSelected ||
            !matchesNasProfileIdentity(request.profile, profile) ||
            selectedNasProfile?.let { matchesNasProfileIdentity(it, profile) } != true ||
            currentNasRelativePath != request.directory ||
            !matchesBrowserOperationEpoch(request.privacyEpoch) ||
            boundPrivacyEpoch != request.privacyEpoch
        ) {
            invalidateNasActionIfCurrent(request.actionGeneration)
            boundActionGeneration?.let(::invalidateNasActionIfCurrent)
            return
        }
        val entry = entries.firstOrNull { !it.isDirectory && it.relativePath == request.source.relativePath }
        if (entry == null) {
            invalidateNasActionIfCurrent(request.actionGeneration)
            showMessage(R.string.nas_failure_remote_path_missing)
            return
        }
        val remoteVersion = NasShareArchiveDownloader.cacheFile(
            NasShareArchiveDownloader.cacheDirectory(cacheDir), profile, entry
        )
        fun createOpenRequest(isNewVersion: Boolean) = NasArchiveOpenRequest(
            actionGeneration = request.actionGeneration,
            origin = request.origin,
            purpose = request.purpose,
            shareId = profile.id,
            host = profile.host,
            shareName = profile.shareName,
            username = profile.username,
            directory = request.directory,
            relativePath = entry.relativePath,
            expectedVersionSizeBytes = entry.sizeBytes,
            expectedVersionModifiedAt = entry.modifiedAt,
            isNewVersion = isNewVersion,
            privacyEpoch = request.privacyEpoch,
            onHomeReady = request.onHomeReady
        )
        if (remoteVersion.absoluteFile == request.file.absoluteFile) {
            startNasArchiveDownload(
                entry,
                saveToLocal = false,
                openRequest = createOpenRequest(isNewVersion = false)
            )
        } else {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.nas_cache_archive_updated)
                .setMessage(R.string.nas_cache_archive_updated_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm, null)
                .createRounded()
            if (!showNasInteractionDialog(request.actionGeneration, dialog)) return
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                if (nasInteractionDialog !== dialog) {
                    dialog.setOnDismissListener(null)
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val stillValid = canShowNasDialog() &&
                    request.actionGeneration == nasActionGeneration &&
                    isNasSourceSelected &&
                    selectedNasProfile?.let { matchesNasProfileIdentity(it, profile) } == true &&
                    currentNasRelativePath == request.directory &&
                    matchesBrowserOperationEpoch(request.privacyEpoch)
                if (!stillValid) {
                    invalidateNasInteractions()
                    return@setOnClickListener
                }
                dismissNasInteractionDialog(dialog)
                startNasArchiveDownload(
                    entry,
                    saveToLocal = false,
                    openRequest = createOpenRequest(isNewVersion = true)
                )
            }
        }
    }

    private fun cancelNasDirectoryRequest() {
        nasDirectoryLoadGeneration.incrementAndGet()
        nasDirectoryRequest?.cancel(true)
        nasDirectoryRequest = null
        nasDirectoryLoadInProgress = false
    }

    private fun loadNasDirectory(
        promptForPassword: Boolean = false,
        explicitRetryActionGeneration: Int? = null
    ) {
        val profile = selectedNasProfile ?: return
        val requestedPath = currentNasRelativePath
        val boundActionGeneration = if (explicitRetryActionGeneration == null ||
            explicitRetryActionGeneration != nasActionGeneration
        ) {
            invalidateNasInteractions()
            null
        } else {
            pendingNasArchiveReopen = pendingNasArchiveReopen?.takeIf {
                it.actionGeneration == explicitRetryActionGeneration &&
                    it.source.matches(profile) &&
                    matchesNasProfileIdentity(it.profile, profile) &&
                    it.directory == requestedPath
            }
            explicitRetryActionGeneration
        }
        val boundPrivacyEpoch = pendingNasArchiveReopen?.privacyEpoch ?: browserOperationEpoch()
        cancelNasDirectoryRequest()
        val generation = nasDirectoryLoadGeneration.get()
        val target = profile to requestedPath
        val keepList = displayedNasDirectory == target && nasDirectoryItems.isNotEmpty()
        if (!keepList) displayedNasDirectory = null
        nasDirectoryLoadInProgress = true
        nasDirectoryBody.visibility = View.VISIBLE
        nasDirectoryListView.visibility = if (keepList) View.VISIBLE else View.GONE
        nasStatusPanel.visibility = View.GONE
        tvNasEmptyHint.visibility = View.GONE
        nasLoadingPanel.visibility = if (keepList) View.GONE else View.VISIBLE
        updateNasPathDisplay()
        updateFileTransferToolbar()

        nasDirectoryRequest = nasDirectoryExecutor.submit {
            if (generation != nasDirectoryLoadGeneration.get() || isDestroyed) {
                return@submit
            }
            val password = resolveNasAccessPassword(profile)
            val result = if (password == null) {
                NasDirectoryLoadResult.PasswordUnavailable
            } else try {
                NasDirectoryLoadResult.Loaded(
                    NasShareDirectoryBrowser.list(profile, password, requestedPath)
                )
            } catch (exception: Exception) {
                val failure = NasFailureClassifier.classify(exception)
                NasDirectoryLoadResult.Failed(failure)
            }

            runOnUiThread {
                if (isDestroyed || !isNasSourceSelected ||
                    generation != nasDirectoryLoadGeneration.get() ||
                    selectedNasProfile != profile || currentNasRelativePath != requestedPath
                ) {
                    return@runOnUiThread
                }
                nasDirectoryRequest = null
                nasDirectoryLoadInProgress = false
                nasLoadingPanel.visibility = View.GONE
                when (result) {
                    is NasDirectoryLoadResult.Loaded -> {
                        tvNasEmptyHint.visibility = if (
                            requestedPath.isNotEmpty() && result.entries.isEmpty()
                        ) {
                            View.VISIBLE
                        } else {
                            View.GONE
                        }
                        val visibleEntries = buildList {
                            if (requestedPath.isNotEmpty()) {
                                add(
                                    NasDirectoryEntry(
                                        name = "..",
                                        relativePath = NasShareDirectoryBrowser.parentPath(requestedPath),
                                        isDirectory = true,
                                        sizeBytes = 0L,
                                        modifiedAt = 0L,
                                        isParent = true
                                    )
                                )
                            }
                            addAll(result.entries)
                        }
                        val oldPosition = if (keepList) nasDirectoryListView.firstVisiblePosition else 0
                        val oldTop = if (keepList) {
                            (nasDirectoryListView.getChildAt(0)?.top ?: nasDirectoryListView.paddingTop) -
                                nasDirectoryListView.paddingTop
                        } else 0
                        val oldAnchor = if (keepList) nasDirectoryItems.getOrNull(oldPosition) else null
                        val replaceList = displayedNasDirectory != target || nasDirectoryItems != visibleEntries
                        if (replaceList) nasFileListAdapter.replaceItems(visibleEntries)
                        displayedNasDirectory = target
                        if (visibleEntries.isEmpty()) {
                            showNasDirectoryStatus(getString(R.string.nas_empty_directory), canRetry = false)
                        } else {
                            nasStatusPanel.visibility = View.GONE
                            nasDirectoryListView.visibility = View.VISIBLE
                            if (replaceList) {
                                val anchorPosition = oldAnchor?.let { anchor ->
                                    visibleEntries.indexOfFirst {
                                        it.relativePath == anchor.relativePath && it.isParent == anchor.isParent
                                    }
                                } ?: -1
                                nasDirectoryListView.setSelectionFromTop(
                                    if (anchorPosition >= 0) anchorPosition else oldPosition.coerceIn(visibleEntries.indices),
                                    oldTop
                                )
                            }
                        }
                        resumeNasArchive(profile, result.entries, boundActionGeneration, boundPrivacyEpoch)
                    }
                    NasDirectoryLoadResult.PasswordUnavailable -> {
                        displayedNasDirectory = null
                        val sessionPasswordNeeded = !profile.rememberPassword
                        showNasDirectoryStatus(
                            getString(
                                if (sessionPasswordNeeded) R.string.nas_session_password_required
                                else R.string.nas_directory_password_required
                            ),
                            canRetry = sessionPasswordNeeded
                        )
                        if (sessionPasswordNeeded) {
                            btnNasRetry.setText(R.string.nas_enter_password)
                            if (promptForPassword) {
                                val canPrompt = canShowNasDialog() &&
                                    matchesBrowserOperationEpoch(boundPrivacyEpoch) &&
                                    (boundActionGeneration == null || boundActionGeneration == nasActionGeneration)
                                if (canPrompt) {
                                    val dialogGeneration = boundActionGeneration ?: ++nasActionGeneration
                                    showNasSessionPasswordDialog(
                                        profile = profile,
                                        expectedPath = requestedPath,
                                        actionGeneration = dialogGeneration,
                                        privacyEpoch = boundPrivacyEpoch
                                    ) {
                                        loadNasDirectory(explicitRetryActionGeneration = dialogGeneration)
                                    }
                                } else {
                                    boundActionGeneration?.let(::invalidateNasActionIfCurrent)
                                }
                            }
                        } else {
                            boundActionGeneration?.let(::invalidateNasActionIfCurrent)
                        }
                    }
                    is NasDirectoryLoadResult.Failed -> {
                        password?.let { discardRejectedNasPassword(profile, it, result.failure) }
                        val preserve = keepList && when (result.failure.messageResId) {
                            R.string.nas_failure_network, R.string.nas_failure_timeout,
                            R.string.nas_failure_disconnected, R.string.nas_failure_unknown_host -> true
                            else -> false
                        }
                        if (!preserve) displayedNasDirectory = null
                        showNasDirectoryStatus(
                            NasFailureClassifier.format(this@MainActivity, result.failure),
                            canRetry = true,
                            keepList = preserve
                        )
                    }
                }
                updateFileTransferToolbar()
            }
        }
    }

    private fun resolveNasAccessPassword(profile: NasShareProfile): String? = try {
        NasShareStore.accessPassword(profile)
    } catch (_: Exception) {
        null
    }

    private fun discardRejectedNasPassword(profile: NasShareProfile, password: String, failure: NasFailureDetails) {
        if (failure.messageResId == R.string.nas_failure_credentials) {
            NasShareStore.discardRejectedSessionPassword(profile, password)
        }
    }

    private fun showNasSessionPasswordDialog(
        profile: NasShareProfile,
        expectedPath: String,
        actionGeneration: Int,
        privacyEpoch: Long?,
        retry: () -> Unit
    ) {
        if (!canShowNasDialog() || actionGeneration != nasActionGeneration) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_enter_password)
            .setMessage(getString(R.string.nas_session_password_prompt, profile.name))
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .createRounded()
        if (!showNasInteractionDialog(actionGeneration, dialog, input)) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (nasInteractionDialog !== dialog) {
                input.text.clear()
                dialog.setOnDismissListener(null)
                dialog.dismiss()
                return@setOnClickListener
            }
            val password = input.text.toString()
            if (password.isEmpty()) {
                input.error = getString(R.string.nas_enter_password)
                return@setOnClickListener
            }
            val stillValid = canShowNasDialog() &&
                actionGeneration == nasActionGeneration &&
                isNasSourceSelected &&
                selectedNasProfile?.let { matchesNasProfileIdentity(it, profile) } == true &&
                currentNasRelativePath == expectedPath &&
                matchesBrowserOperationEpoch(privacyEpoch)
            if (!stillValid) {
                invalidateNasInteractions()
                return@setOnClickListener
            }
            dismissNasInteractionDialog(dialog)
            NasShareStore.setSessionPassword(profile, password)
            retry()
        }
    }

    private fun startNasArchiveDownload(
        entry: NasDirectoryEntry,
        saveToLocal: Boolean = false,
        openRequest: NasArchiveOpenRequest? = null
    ) {
        val privacyEpoch = openRequest?.privacyEpoch ?: browserOperationEpoch()
        if (openRequest != null && (
                openRequest.actionGeneration != nasActionGeneration ||
                    !canShowNasDialog() ||
                    !isNasSourceSelected ||
                    !matchesBrowserOperationEpoch(privacyEpoch)
                )
        ) {
            invalidateNasActionIfCurrent(openRequest.actionGeneration)
            return
        }
        if (nasDownloadInProgress || entry.sizeBytes <= 0L) {
            openRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showMessage(
                if (saveToLocal) R.string.nas_download_to_local_failed
                else R.string.nas_download_failed
            )
            return
        }
        if (saveToLocal && !Environment.isExternalStorageManager()) {
            openRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            AlertDialog.Builder(this)
                .setTitle(R.string.storage_permission_title)
                .setMessage(R.string.storage_permission_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm) { _, _ ->
                    openManageAllFilesAccessSettings()
                }
                .showRounded()
            return
        }
        val cacheRoot = NasShareArchiveDownloader.cacheDirectory(cacheDir)
        val destinationDirectory = if (saveToLocal) {
            try {
                NasShareArchiveDownloader.resolveLocalDownloadDirectory(this, NasShareStore.downloadPath(this))
            } catch (_: Exception) {
                openRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
                showMessage(R.string.nas_download_path_choose_ordinary)
                return
            }
        } else cacheRoot
        val profile = selectedNasProfile ?: run {
            openRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showMessage(R.string.nas_directory_password_required)
            return
        }
        if (openRequest != null && (
                !openRequest.matchesProfile(profile) ||
                    currentNasRelativePath != openRequest.directory ||
                    openRequest.relativePath != entry.relativePath ||
                    (openRequest.expectedVersionSizeBytes != null &&
                        openRequest.expectedVersionSizeBytes != entry.sizeBytes) ||
                    (openRequest.expectedVersionModifiedAt != null &&
                        openRequest.expectedVersionModifiedAt != entry.modifiedAt)
                )
        ) {
            invalidateNasActionIfCurrent(openRequest.actionGeneration)
            return
        }
        val effectiveRequest = openRequest ?: if (!saveToLocal) {
            dismissNasInteractionDialog()
            val actionGeneration = ++nasActionGeneration
            activeNasActionGeneration = actionGeneration
            NasArchiveOpenRequest(
                actionGeneration = actionGeneration,
                origin = NasOpenOrigin.BROWSER,
                purpose = NasOpenPurpose.BROWSER_OPEN,
                shareId = profile.id,
                host = profile.host,
                shareName = profile.shareName,
                username = profile.username,
                directory = currentNasRelativePath,
                relativePath = entry.relativePath,
                expectedVersionSizeBytes = entry.sizeBytes,
                expectedVersionModifiedAt = entry.modifiedAt,
                isNewVersion = false,
                privacyEpoch = privacyEpoch
            )
        } else null
        val requestDirectory = effectiveRequest?.directory ?: currentNasRelativePath
        val requestGeneration = effectiveRequest?.actionGeneration ?: nasActionGeneration
        val password = resolveNasAccessPassword(profile)
        if (password == null) {
            if (profile.rememberPassword) {
                effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
                showMessage(R.string.nas_directory_password_required)
            } else {
                val promptGeneration = effectiveRequest?.actionGeneration ?: ++nasActionGeneration
                showNasSessionPasswordDialog(
                    profile = profile,
                    expectedPath = requestDirectory,
                    actionGeneration = promptGeneration,
                    privacyEpoch = privacyEpoch
                ) {
                    startNasArchiveDownload(entry, saveToLocal, effectiveRequest)
                }
            }
            return
        }
        val destination = try {
            if (saveToLocal) {
                NasShareArchiveDownloader.nonConflictingDestination(
                    destinationDirectory,
                    entry.name
                )
            } else {
                NasShareArchiveDownloader.cacheFile(cacheRoot, profile, entry)
            }
        } catch (exception: Exception) {
            val failure = NasFailureClassifier.classify(exception)
            val diagnostic = failure.diagnosticCode ?: exception.javaClass.simpleName
            android.util.Log.e("ComicLabNAS", "Invalid NAS archive path ($diagnostic)")
            effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showNasFailureDialog(failure)
            return
        }
        val cachedBeforeSubmit = !saveToLocal && destination.isFile && destination.length() == entry.sizeBytes
        try {
            if (saveToLocal) NasShareArchiveDownloader.requireOrdinaryLocalPath(this, destination)
            if (!cachedBeforeSubmit) NasShareArchiveDownloader.checkAvailableSpace(destinationDirectory, entry.sizeBytes)
        } catch (_: NasShareArchiveDownloader.LocalDownloadPathException) {
            effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showMessage(R.string.nas_download_path_choose_ordinary)
            return
        } catch (exception: NasShareArchiveDownloader.InsufficientStorageException) {
            effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showNasDownloadInsufficientSpace(exception.requiredBytes, exception.availableBytes)
            return
        } catch (exception: Exception) {
            val failure = if (saveToLocal) NasFailureClassifier.localPathFailure(exception)
            else NasFailureClassifier.classify(exception)
            val diagnostic = failure.diagnosticCode ?: exception.javaClass.simpleName
            android.util.Log.e("ComicLabNAS", "Could not prepare NAS download directory ($diagnostic)")
            effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showNasFailureDialog(failure)
            return
        }

        val expectedCacheCanonical = if (!saveToLocal) {
            runCatching { destination.canonicalFile }.getOrNull()
        } else null
        val cancellation = NasDownloadCancellation()
        val generation = ++nasDownloadGeneration
        nasDownloadCancellation = cancellation
        nasDownloadInProgress = true
        showNasDownloadProgress(entry, cancellation, effectiveRequest?.actionGeneration)
        updateFileTransferToolbar()
        try {
            nasDownloadExecutor.execute {
                var actuallyDownloaded = false
                val result = try {
                    val publicParts = if (saveToLocal) {
                        (NasPublicDownloadPartJournal.openIfWritable(applicationContext)
                            ?: throw SecurityException("Public storage is unavailable")).also { it.recover() }
                    } else null
                    val file = NasShareArchiveDownloader.download(
                        profile = profile,
                        password = password,
                        entry = entry,
                        destination = destination,
                        cancellation = cancellation,
                        cleanupRoot = if (saveToLocal) null else destinationDirectory,
                        replaceExisting = !saveToLocal,
                        publicParts = publicParts
                    ) { downloadedBytes, totalBytes ->
                        if (downloadedBytes > 0L) {
                            actuallyDownloaded = true
                        }
                        reportNasDownloadProgress(generation, entry.name, downloadedBytes, totalBytes)
                    }
                    if (!saveToLocal) {
                        NasCachedArchiveStore.prepareForReading(
                            applicationContext,
                            file,
                            profile,
                            entry,
                            downloaded = actuallyDownloaded
                        )
                    }
                    val hasSavedProgress = if (
                        !saveToLocal &&
                        effectiveRequest?.purpose == NasOpenPurpose.HOME_FAVORITE_OPEN &&
                        !effectiveRequest.isNewVersion
                    ) {
                        ReaderProgressStore.hasSavedReadingProgress(applicationContext, file)
                    } else {
                        false
                    }
                    NasDownloadResult.Completed(
                        file = file,
                        openForReading = !saveToLocal,
                        hasSavedProgress = hasSavedProgress
                    )
                } catch (exception: NasShareArchiveDownloader.InsufficientStorageException) {
                    NasDownloadResult.InsufficientSpace(
                        exception.requiredBytes,
                        exception.availableBytes
                    )
                } catch (_: NasShareArchiveDownloader.DownloadCancelledException) {
                    NasDownloadResult.Cancelled
                } catch (_: NasShareArchiveDownloader.RemoteVersionChangedException) {
                    NasDownloadResult.RemoteVersionChanged
                } catch (_: NasShareArchiveDownloader.LocalDownloadPathException) {
                    NasDownloadResult.InvalidLocalPath
                } catch (exception: Exception) {
                    val failure = NasFailureClassifier.classify(exception, localDownload = saveToLocal)
                    discardRejectedNasPassword(profile, password, failure)
                    NasDownloadResult.Failed(
                        exception = exception,
                        failure = failure
                    )
                }

                runOnUiThread {
                    if (generation != nasDownloadGeneration) return@runOnUiThread
                    nasDownloadInProgress = false
                    nasDownloadCancellation = null
                    dismissNasDownloadProgress()
                    updateFileTransferToolbar()
                    if (isDestroyed || isFinishing) {
                        effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
                        return@runOnUiThread
                    }

                    // 清理不依赖页面状态，只有仍属于当前目录的请求可以触发交互。
                    val sameDirectory = canShowNasDialog() && isActivityResumed && isNasSourceSelected &&
                        selectedNasProfile?.let { matchesNasProfileIdentity(it, profile) } == true &&
                        currentNasRelativePath == requestDirectory && matchesBrowserOperationEpoch(privacyEpoch)
                    val requestCurrent = sameDirectory && requestGeneration == nasActionGeneration
                    effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }

                    when (result) {
                        is NasDownloadResult.Completed -> {
                            if (result.openForReading) {
                                val requestValid = requestCurrent && effectiveRequest != null &&
                                    result.file.isFile &&
                                    expectedCacheCanonical != null &&
                                    runCatching {
                                        result.file.canonicalFile == expectedCacheCanonical
                                    }.getOrDefault(false) &&
                                    PrivacyAccessGuard.isOrdinaryBookPath(this, result.file)
                                if (!requestValid) {
                                    return@runOnUiThread
                                }
                                val validatedRequest = checkNotNull(effectiveRequest)
                                if (validatedRequest.origin == NasOpenOrigin.HOME) {
                                    validatedRequest.onHomeReady?.invoke(
                                        NasPreparedOpenResult(
                                            file = result.file,
                                            hasSavedProgress = result.hasSavedProgress
                                        )
                                    )
                                } else {
                                    openMangaPreview(result.file)
                                }
                            } else {
                                if (runCatching {
                                        NasShareArchiveDownloader.requireOrdinaryLocalPath(this, result.file)
                                    }.isFailure
                                ) {
                                    showMessage(R.string.nas_download_path_choose_ordinary)
                                    return@runOnUiThread
                                }
                                val downloadedDirectory = result.file.parentFile
                                invalidateDirectoryChildCount(downloadedDirectory)
                                pendingLocalDownloadDirectory = downloadedDirectory
                                showMessage(
                                    getString(R.string.nas_download_to_local_success, result.file.name)
                                )
                            }
                        }

                        is NasDownloadResult.InsufficientSpace -> {
                            if (requestCurrent) showNasDownloadInsufficientSpace(result.requiredBytes, result.availableBytes)
                        }

                        NasDownloadResult.Cancelled -> {
                            // 点击取消会立即作废打开请求，仍保留当前目录的取消反馈。
                            if (sameDirectory) showMessage(R.string.nas_download_cancelled)
                        }

                        NasDownloadResult.InvalidLocalPath -> {
                            if (requestCurrent) showMessage(R.string.nas_download_path_choose_ordinary)
                        }

                        NasDownloadResult.RemoteVersionChanged -> {
                            if (requestCurrent) showNasRemoteVersionChangedDialog(profile, requestDirectory, privacyEpoch)
                        }

                        is NasDownloadResult.Failed -> {
                            val diagnostic = result.failure.diagnosticCode ?: result.exception.javaClass.simpleName
                            android.util.Log.e(
                                "ComicLabNAS",
                                "NAS archive download failed ($diagnostic)"
                            )
                            if (requestCurrent) showNasFailureDialog(result.failure)
                        }
                    }
                }
            }
        } catch (exception: Exception) {
            nasDownloadInProgress = false
            nasDownloadCancellation = null
            dismissNasDownloadProgress()
            updateFileTransferToolbar()
            effectiveRequest?.let { invalidateNasActionIfCurrent(it.actionGeneration) }
            showNasFailureDialog(NasFailureClassifier.classify(exception, localDownload = saveToLocal))
        }
    }

    private fun showNasRemoteVersionChangedDialog(
        profile: NasShareProfile,
        expectedPath: String,
        privacyEpoch: Long?
    ) {
        if (!canShowNasDialog()) return
        val refreshGeneration = ++nasActionGeneration
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_cache_archive_updated)
            .setMessage(R.string.nas_download_version_changed)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.nas_refresh_directory, null)
            .createRounded()
        if (!showNasInteractionDialog(refreshGeneration, dialog)) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (nasInteractionDialog !== dialog) {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
                return@setOnClickListener
            }
            val stillValid = canShowNasDialog() &&
                refreshGeneration == nasActionGeneration &&
                isNasSourceSelected &&
                selectedNasProfile?.let { matchesNasProfileIdentity(it, profile) } == true &&
                currentNasRelativePath == expectedPath &&
                matchesBrowserOperationEpoch(privacyEpoch)
            if (!stillValid) {
                invalidateNasInteractions()
                return@setOnClickListener
            }
            dismissNasInteractionDialog(dialog)
            loadNasDirectory()
        }
    }

    private fun showNasDownloadProgress(
        entry: NasDirectoryEntry,
        cancellation: NasDownloadCancellation,
        actionGeneration: Int? = null
    ) {
        val content = layoutInflater.inflate(R.layout.dialog_file_operation_progress, null)
        nasDownloadProgressStatus = content.findViewById(R.id.tvFileOperationProgressStatus)
        nasDownloadProgressBar = content.findViewById(R.id.progressFileOperation)
        nasDownloadProgressCount = content.findViewById(R.id.tvFileOperationProgressCount)
        nasDownloadProgressStatus?.text = getString(R.string.nas_download_connecting, entry.name)
        nasDownloadProgressBar?.isIndeterminate = true
        nasDownloadProgressCount?.text = getString(
            R.string.nas_download_progress_count,
            Formatter.formatShortFileSize(this, 0L),
            Formatter.formatShortFileSize(this, entry.sizeBytes)
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_download_title)
            .setView(content)
            .setNegativeButton(R.string.nas_download_cancel, null)
            .setCancelable(false)
            .createRounded()
        nasDownloadProgressDialog = dialog
        nasDownloadLastProgressUpdateAt = 0L
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { button ->
            val accepted = cancellation.cancel()
            actionGeneration?.let(::invalidateNasActionIfCurrent)
            button.isEnabled = false
            nasDownloadProgressStatus?.setText(
                if (accepted) R.string.nas_download_cancelling else R.string.nas_download_finishing
            )
        }
    }

    private fun reportNasDownloadProgress(
        generation: Int,
        fileName: String,
        downloadedBytes: Long,
        totalBytes: Long
    ) {
        val now = SystemClock.uptimeMillis()
        val finished = totalBytes > 0L && downloadedBytes >= totalBytes
        if (!finished && now - nasDownloadLastProgressUpdateAt < NAS_DOWNLOAD_PROGRESS_UPDATE_INTERVAL_MS) {
            return
        }
        nasDownloadLastProgressUpdateAt = now
        runOnUiThread {
            if (generation != nasDownloadGeneration || isDestroyed || isFinishing ||
                nasDownloadProgressDialog?.isShowing != true ||
                nasDownloadCancellation?.isCancelled == true ||
                nasDownloadProgressDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled != true
            ) {
                return@runOnUiThread
            }
            nasDownloadProgressStatus?.text = getString(R.string.nas_download_progress_status, fileName)
            val progressBar = nasDownloadProgressBar ?: return@runOnUiThread
            progressBar.isIndeterminate = totalBytes <= 0L
            if (totalBytes > 0L) {
                progressBar.progress = (
                    downloadedBytes.coerceAtLeast(0L).toDouble() / totalBytes * 100.0
                    ).toInt().coerceIn(0, 100)
            }
            nasDownloadProgressCount?.text = getString(
                R.string.nas_download_progress_count,
                Formatter.formatShortFileSize(this, downloadedBytes.coerceAtLeast(0L)),
                Formatter.formatShortFileSize(this, totalBytes.coerceAtLeast(0L))
            )
        }
    }

    private fun dismissNasDownloadProgress() {
        nasDownloadProgressDialog?.dismiss()
        nasDownloadProgressDialog = null
        nasDownloadProgressStatus = null
        nasDownloadProgressBar = null
        nasDownloadProgressCount = null
    }

    private fun showNasDownloadInsufficientSpace(requiredBytes: Long, availableBytes: Long) {
        showMessage(
            getString(
                R.string.nas_download_insufficient_space,
                Formatter.formatShortFileSize(this, requiredBytes),
                Formatter.formatShortFileSize(this, availableBytes)
            )
        )
    }

    private fun updateNasCacheSummary() {
        if (!isNasSourceSelected ||
            !::btnNasCacheManagement.isInitialized ||
            !::btnNasCacheManagementEmpty.isInitialized
        ) {
            return
        }
        val summary = try {
            NasShareArchiveDownloader.cacheSummary(cacheDir)
        } catch (exception: Exception) {
            android.util.Log.e("ComicLabNAS", "Could not read NAS cache summary", exception)
            NasShareArchiveDownloader.CacheSummary(0, 0L)
        }
        val hasCache = summary.fileCount > 0 || summary.totalBytes > 0L
        btnNasCacheManagement.text = if (hasCache) {
            getString(
                R.string.nas_cache_button_usage,
                Formatter.formatShortFileSize(this, summary.totalBytes)
            )
        } else {
            getString(R.string.nas_cache_button_empty)
        }
        btnNasCacheManagement.isEnabled = !nasCacheManagementInProgress && !nasDownloadInProgress
        btnNasCacheManagementEmpty.isEnabled = btnNasCacheManagement.isEnabled
        btnNasCacheManagement.visibility = if (isNasSourceSelected && selectedNasProfile != null) {
            View.VISIBLE
        } else {
            View.GONE
        }
        btnNasCacheManagementEmpty.visibility = if (
            isNasSourceSelected && selectedNasProfile == null && hasCache
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun showNasCacheManagementDialog() {
        if (nasCacheManagementInProgress || nasDownloadInProgress) return
        val summary = try {
            NasShareArchiveDownloader.cacheSummary(cacheDir)
        } catch (exception: Exception) {
            android.util.Log.e("ComicLabNAS", "Could not read NAS cache summary", exception)
            showMessage(R.string.nas_cache_read_failed)
            return
        }
        val hasCache = summary.fileCount > 0 || summary.totalBytes > 0L
        val message = if (hasCache) {
            getString(
                R.string.nas_cache_summary,
                Formatter.formatShortFileSize(this, summary.totalBytes),
                summary.fileCount
            )
        } else {
            getString(R.string.nas_cache_empty_message)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.nas_cache_title)
            .setMessage(message)
        if (!hasCache) {
            builder.setPositiveButton(android.R.string.ok, null).showRounded()
            return
        }

        val dialog = builder
            .setPositiveButton(R.string.nas_cache_clear, null)
            .setNeutralButton(R.string.nas_cache_manage_archives, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .createRounded()
        nasCacheClearDialog = dialog
        dialog.setOnDismissListener {
            if (nasCacheClearDialog === dialog) {
                nasCacheClearDialog = null
            }
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (nasCacheManagementInProgress) return@setOnClickListener
            dialog.dismiss()
            showNasCachedArchivePickerDialog()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (nasCacheManagementInProgress) return@setOnClickListener
            nasCacheManagementInProgress = true
            updateNasCacheSummary()
            dialog.setMessage(getString(R.string.nas_cache_clearing))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
            nasCacheExecutor.execute {
                val outcome = try {
                    NasCacheClearOutcome.Completed(
                        NasShareArchiveDownloader.clearCache(cacheDir)
                    )
                } catch (exception: Exception) {
                    NasCacheClearOutcome.Failed(exception)
                }
                runOnUiThread {
                    nasCacheManagementInProgress = false
                    if (isDestroyed || isFinishing) {
                        if (dialog.isShowing) dialog.dismiss()
                        return@runOnUiThread
                    }
                    updateNasCacheSummary()
                    if (nasCacheClearDialog === dialog) nasCacheClearDialog = null
                    if (dialog.isShowing) dialog.dismiss()

                    when (outcome) {
                        is NasCacheClearOutcome.Completed -> {
                            val result = outcome.result
                            if (result.completed) {
                                showMessage(
                                    getString(
                                        R.string.nas_cache_clear_success,
                                        Formatter.formatShortFileSize(this, result.bytesFreed)
                                    )
                                )
                            } else if (result.bytesFreed > 0L) {
                                showMessage(
                                    getString(
                                        R.string.nas_cache_clear_partial,
                                        Formatter.formatShortFileSize(this, result.bytesFreed),
                                        Formatter.formatShortFileSize(this, result.bytesRemaining)
                                    )
                                )
                            } else {
                                showMessage(
                                    getString(
                                        R.string.nas_cache_clear_failed,
                                        Formatter.formatShortFileSize(this, result.bytesRemaining)
                                    )
                                )
                            }
                        }

                        is NasCacheClearOutcome.Failed -> {
                            android.util.Log.e(
                                "ComicLabNAS",
                                "Could not clear NAS cache",
                                outcome.exception
                            )
                            showMessage(R.string.nas_cache_clear_error)
                        }
                    }
                }
            }
        }
    }

    private fun showNasCachedArchivePickerDialog() {
        if (nasCacheManagementInProgress || nasDownloadInProgress || isDestroyed || isFinishing) {
            return
        }
        val archives = try {
            NasShareArchiveDownloader.cachedArchives(cacheDir)
        } catch (exception: Exception) {
            android.util.Log.e("ComicLabNAS", "Could not list cached NAS archives", exception)
            showMessage(R.string.nas_cache_read_failed)
            return
        }
        if (archives.isEmpty()) {
            updateNasCacheSummary()
            showMessage(R.string.nas_cache_empty_message)
            return
        }

        val duplicateNames = archives.groupingBy { it.name }.eachCount()
        val labels = archives.map { archive ->
            val duplicateIdentity = if ((duplicateNames[archive.name] ?: 0) > 1) {
                " · ${archive.cacheIdentity.take(8)}"
            } else {
                ""
            }
            "${archive.name} · ${Formatter.formatShortFileSize(this, archive.sizeBytes)}$duplicateIdentity"
        }
        var selectedArchive: NasShareArchiveDownloader.CachedArchive? = null
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_cache_archive_picker_title)
            .setItems(labels.toTypedArray()) { _, index ->
                selectedArchive = archives.getOrNull(index)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .createRounded()
        nasCachedArchivePickerDialog = dialog
        dialog.setOnDismissListener {
            if (nasCachedArchivePickerDialog === dialog) {
                nasCachedArchivePickerDialog = null
            }
            selectedArchive?.let { archive ->
                window.decorView.post {
                    if (!isDestroyed && !isFinishing) {
                        showNasCachedArchiveActionDialog(archive)
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showNasCachedArchiveActionDialog(
        archive: NasShareArchiveDownloader.CachedArchive
    ) {
        if (nasCacheManagementInProgress || nasDownloadInProgress || isDestroyed || isFinishing) {
            return
        }
        var selectedAction: Int? = null
        val dialog = AlertDialog.Builder(this)
            .setTitle(archive.name)
            .setItems(
                arrayOf(
                    getString(R.string.nas_cache_archive_read_action),
                    getString(R.string.nas_cache_archive_delete_action)
                )
            ) { _, index ->
                selectedAction = index
            }
            .setNegativeButton(android.R.string.cancel, null)
            .createRounded()
        nasCachedArchiveActionDialog = dialog
        dialog.setOnDismissListener {
            if (nasCachedArchiveActionDialog === dialog) {
                nasCachedArchiveActionDialog = null
            }
            selectedAction?.let { action ->
                window.decorView.post {
                    if (isDestroyed || isFinishing) return@post
                    when (action) {
                        0 -> {
                            if (archive.file.isFile && archive.file.length() > 0L) {
                                openMangaPreview(archive.file)
                            } else {
                                updateNasCacheSummary()
                                showMessage(R.string.nas_cache_archive_open_failed)
                            }
                        }

                        1 -> showNasCachedArchiveDeleteConfirmationDialog(archive)
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showNasCachedArchiveDeleteConfirmationDialog(
        archive: NasShareArchiveDownloader.CachedArchive
    ) {
        if (nasCacheManagementInProgress || nasDownloadInProgress || isDestroyed || isFinishing) {
            return
        }
        val message = getString(
            R.string.nas_cache_delete_confirm_message,
            archive.name,
            Formatter.formatShortFileSize(this, archive.sizeBytes)
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.nas_cache_delete_confirm_title)
            .setMessage(message)
            .setPositiveButton(R.string.nas_cache_delete_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .createRounded()
        nasCacheDeleteConfirmDialog = dialog
        dialog.setOnDismissListener {
            if (nasCacheDeleteConfirmDialog === dialog) {
                nasCacheDeleteConfirmDialog = null
            }
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                if (nasCacheManagementInProgress) return@setOnClickListener
                nasCacheManagementInProgress = true
                updateNasCacheSummary()
                dialog.setMessage(getString(R.string.nas_cache_deleting, archive.name))
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
                nasCacheExecutor.execute {
                    val outcome = try {
                        NasCachedArchiveDeleteOutcome.Completed(
                            NasShareArchiveDownloader.deleteCachedArchive(cacheDir, archive)
                        )
                    } catch (exception: Exception) {
                        NasCachedArchiveDeleteOutcome.Failed(exception)
                    }
                    runOnUiThread {
                        nasCacheManagementInProgress = false
                        if (isDestroyed || isFinishing) {
                            if (dialog.isShowing) dialog.dismiss()
                            return@runOnUiThread
                        }
                        updateNasCacheSummary()
                        if (nasCacheDeleteConfirmDialog === dialog) {
                            nasCacheDeleteConfirmDialog = null
                        }
                        if (dialog.isShowing) dialog.dismiss()
                        when (outcome) {
                            is NasCachedArchiveDeleteOutcome.Completed -> showMessage(
                                getString(
                                    R.string.nas_cache_delete_success,
                                    archive.name,
                                    Formatter.formatShortFileSize(this, outcome.bytesFreed)
                                )
                            )

                            is NasCachedArchiveDeleteOutcome.Failed -> {
                                android.util.Log.e(
                                    "ComicLabNAS",
                                    "Could not delete cached NAS archive: ${archive.name}",
                                    outcome.exception
                                )
                                showMessage(R.string.nas_cache_delete_error)
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showNasDirectoryStatus(message: CharSequence, canRetry: Boolean, keepList: Boolean = false) {
        nasDirectoryBody.visibility = if (keepList) View.VISIBLE else View.GONE
        nasDirectoryListView.visibility = if (keepList) View.VISIBLE else View.GONE
        tvNasEmptyHint.visibility = View.GONE
        tvNasBrowserStatus.text = message
        btnNasRetry.setText(R.string.retry)
        btnNasRetry.visibility = if (canRetry) View.VISIBLE else View.GONE
        nasStatusPanel.layoutParams = (nasStatusPanel.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (keepList) LinearLayout.LayoutParams.WRAP_CONTENT else 0
            weight = if (keepList) 0f else 1f
        }
        nasStatusPanel.visibility = View.VISIBLE
    }

    private fun showNasFailureDialog(failure: NasFailureDetails) {
        if (!canShowNasDialog()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.nas_failure_title)
            .setMessage(NasFailureClassifier.format(this, failure))
            .setPositiveButton(R.string.confirm, null)
            .createRounded()
            .show()
    }

    private fun clearNasListTouchState(view: View) {
        view.isPressed = false
        view.isSelected = false
        view.isActivated = false
        nasDirectoryListView.isPressed = false
        nasDirectoryListView.isSelected = false
    }

    private fun openNasShareSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_SETTINGS_SECTION, SettingsActivity.SETTINGS_SECTION_NAS)
        )
    }

    private fun pastePendingFile() {
        fileTransferWorkflowController.pastePendingFile()
    }













    private fun startFileTransfer(
        transfer: PendingFileTransfer,
        destinationDirectory: File,
        targetName: String
    ) {
        fileTransferWorkflowController.startFileTransfer(transfer, destinationDirectory, targetName)
    }





    private fun exitPendingFileTransfer() {
        fileTransferWorkflowController.exitPendingFileTransfer()
    }

    internal fun showFileOperationProgress(): FileOperationProgressViews {
        val content = layoutInflater.inflate(R.layout.dialog_file_operation_progress, null)
        val views = FileOperationProgressViews(
            dialog = AlertDialog.Builder(this)
                .setTitle(R.string.file_operation_progress_title)
                .setView(content)
                .setCancelable(false)
                .createRounded(),
            status = content.findViewById(R.id.tvFileOperationProgressStatus),
            progressBar = content.findViewById(R.id.progressFileOperation),
            count = content.findViewById(R.id.tvFileOperationProgressCount)
        )
        views.progressBar.isIndeterminate = true
        showBrowserOperationDialog(views.dialog)
        return views
    }

    internal fun createFileOperationProgressReporter(
        views: FileOperationProgressViews
    ): (FileOperationProgress) -> Unit {
        val epoch = browserOperationEpoch()
        var lastUpdateAt = 0L
        var lastPhase: FileOperationProgress.Phase? = null
        return { progress ->
            val now = SystemClock.uptimeMillis()
            val phaseChanged = progress.phase != lastPhase
            val operationComplete = progress.totalItems > 0 &&
                progress.completedItems >= progress.totalItems
            val timeToUpdate = now - lastUpdateAt >= PROGRESS_UI_UPDATE_INTERVAL_MS
            if (phaseChanged || operationComplete || timeToUpdate) {
                lastPhase = progress.phase
                lastUpdateAt = now
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && views.dialog.isShowing && inBrowserOperationScope(epoch)) {
                        updateFileOperationProgress(views, progress)
                    }
                }
            }
        }
    }

    private fun updateFileOperationProgress(
        views: FileOperationProgressViews,
        progress: FileOperationProgress
    ) {
        val itemName = progress.currentItemName.orEmpty()
        views.status.text = when (progress.phase) {
            FileOperationProgress.Phase.SCANNING -> if (itemName.isBlank()) {
                getString(R.string.file_operation_scanning)
            } else {
                getString(R.string.file_operation_scanning_item, itemName)
            }

            FileOperationProgress.Phase.COPYING -> if (itemName.isBlank()) {
                getString(R.string.file_operation_copying)
            } else {
                getString(R.string.file_operation_copying_item, itemName)
            }

            FileOperationProgress.Phase.MOVING -> if (itemName.isBlank()) {
                getString(R.string.file_operation_moving)
            } else {
                getString(R.string.file_operation_moving_item, itemName)
            }

            FileOperationProgress.Phase.PUBLISHING -> {
                getString(R.string.file_operation_publishing_copy)
            }

            FileOperationProgress.Phase.DELETING -> if (itemName.isBlank()) {
                getString(R.string.file_operation_deleting)
            } else {
                getString(R.string.file_operation_deleting_item, itemName)
            }
        }

        val percentage = FileOperationProgressPolicy.percentage(progress)
        views.progressBar.isIndeterminate = percentage == null
        if (percentage != null) {
            views.progressBar.progress = percentage
        }
        views.count.text = when {
            progress.phase == FileOperationProgress.Phase.SCANNING -> {
                getString(R.string.file_operation_scanned_items, progress.completedItems)
            }

            progress.phase == FileOperationProgress.Phase.COPYING && progress.totalBytes > 0 -> {
                getString(
                    R.string.file_operation_copy_progress,
                    Formatter.formatShortFileSize(this, progress.completedBytes.coerceAtLeast(0)),
                    Formatter.formatShortFileSize(this, progress.totalBytes),
                    progress.completedItems,
                    progress.totalItems
                )
            }

            progress.totalItems > 0 -> getString(
                if (progress.phase == FileOperationProgress.Phase.COPYING) {
                    R.string.file_operation_item_progress
                } else {
                    R.string.file_operation_deleted_items
                },
                progress.completedItems,
                progress.totalItems
            )

            else -> getString(R.string.file_operation_indeterminate)
        }
    }

    internal fun dismissFileOperationProgress(views: FileOperationProgressViews) {
        if (views.dialog.isShowing) {
            views.dialog.dismiss()
        }
    }

    private fun showArchiveMenu(file: File) {
        if (!canUseBrowserItem(file)) return
        val dialog = BottomSheetDialog(this)
        val epoch = browserOperationEpoch()
        fun canUseMenu() = dialog.isShowing && inBrowserOperationScope(epoch) && canUseBrowserItem(file)
        val content = layoutInflater.inflate(R.layout.bottom_sheet_archive_actions, null)
        val tvArchiveActionTitle = content.findViewById<TextView>(R.id.tvArchiveActionTitle)
        val btnCopyFileName = content.findViewById<TextView>(R.id.btnCopyFileName)
        val btnRenameFileName = content.findViewById<TextView>(R.id.btnRenameFileName)
        val btnCopyStartMarker = content.findViewById<TextView>(R.id.btnCopyStartMarker)
        val btnCopyFile = content.findViewById<TextView>(R.id.btnCopyFile)
        val btnCutFile = content.findViewById<TextView>(R.id.btnCutFile)
        val btnFavoriteComic = content.findViewById<TextView>(R.id.btnFavoriteComicAction)
        val btnRead = content.findViewById<TextView>(R.id.btnReadComic)
        val btnConvert = content.findViewById<TextView>(R.id.btnConvertComic)
        val btnEnhance = content.findViewById<TextView>(R.id.btnEnhanceComic)
        val btnTranslate = content.findViewById<TextView>(R.id.btnTranslateComic)
        val btnDeleteFile = content.findViewById<TextView>(R.id.btnDeleteFile)
        val isFavorite = FavoriteComicStore.isFavorite(this, file)

        tvArchiveActionTitle.text = file.name
        sizeBottomSheetActionIcons(
            btnRead,
            btnConvert,
            btnEnhance,
            btnTranslate,
            btnFavoriteComic,
            btnCopyFileName,
            btnRenameFileName,
            btnCopyStartMarker,
            btnCopyFile,
            btnCutFile,
            btnDeleteFile
        )
        val canStartTransfer = pendingFileTransfer == null && !isFileTransferInProgress
        val derivationPath = ReaderDerivationPrivacy.ordinaryPath(this, file)
        btnEnhance.visibility = if (derivationPath != null && ComicArchive.isSupportedArchive(file) &&
            !file.extension.equals("pdf", true)) View.VISIBLE else View.GONE
        btnTranslate.visibility = if (TranslationModels.isAvailable(this)) btnEnhance.visibility else View.GONE
        val conversionTarget = when {
            derivationPath == null -> null
            ComicArchive.isPdf(file) -> ComicConversionTarget.CBZ
            ComicArchive.isSupportedArchive(file) -> ComicConversionTarget.PDF
            else -> null
        }
        btnConvert.visibility = if (conversionTarget == null) View.GONE else View.VISIBLE
        conversionTarget?.let { target ->
            btnConvert.setText(
                if (target == ComicConversionTarget.PDF) R.string.comic_convert_to_pdf
                else R.string.comic_convert_to_cbz
            )
        }
        val isPendingSource = pendingFileTransfer?.sourcePath == file.absolutePath
        btnCopyFile.isEnabled = canStartTransfer
        btnCutFile.isEnabled = canStartTransfer
        btnCopyFile.alpha = if (canStartTransfer) 1f else 0.38f
        btnCutFile.alpha = if (canStartTransfer) 1f else 0.38f
        btnRenameFileName.isEnabled = !isPendingSource
        btnDeleteFile.isEnabled = !isPendingSource
        btnRenameFileName.alpha = if (isPendingSource) 0.38f else 1f
        btnDeleteFile.alpha = if (isPendingSource) 0.38f else 1f
        btnFavoriteComic.text = getString(
            if (isFavorite) R.string.cancel_favorite else R.string.favorite_comic_action
        )

        btnCopyFileName.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            copyToClipboard(
                label = getString(R.string.copy_file_name),
                text = file.name,
                copiedMessage = getString(R.string.copied_file_name)
            )
            dialog.dismiss()
        }

        btnRenameFileName.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            showRenameFileDialog(file)
        }

        btnCopyStartMarker.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            val marker = CommonFunc.extractStartMarker(
                file.name,
                AppSettings.getStartMarkerErrorTags(this)
            )
            if (marker.isEmpty()) {
                showMessage(getString(R.string.start_marker_not_found))
            } else {
                copyToClipboard(
                    label = getString(R.string.copy_start_marker),
                    text = marker,
                    copiedMessage = getString(R.string.copied_start_marker)
                )
            }
            dialog.dismiss()
        }

        btnFavoriteComic.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            if (!ReaderFileDetector.isSupported(file)) {
                showMessage(getString(R.string.unsupported_archive_format))
                dialog.dismiss()
                return@setOnClickListener
            }

            if (FavoriteComicStore.isFavorite(this, file)) {
                FavoriteComicStore.remove(this, file)
                showMessage(getString(R.string.favorite_comic_removed))
                notifyListChanged()
                dialog.dismiss()
                return@setOnClickListener
            }

            val result = FavoriteComicStore.record(this, file)
            when (result) {
                FavoriteComicStore.RecordResult.ADDED,
                FavoriteComicStore.RecordResult.ALREADY_EXISTS -> {
                    showMessage(getString(R.string.favorite_comic_added))
                    notifyListChanged()
                }

                FavoriteComicStore.RecordResult.LIMIT_REACHED -> {
                    showMessage(getString(R.string.favorite_comic_limit_reached))
                }

                FavoriteComicStore.RecordResult.INVALID -> {
                    showMessage(getString(R.string.unsupported_archive_format))
                }

                FavoriteComicStore.RecordResult.STORAGE_ERROR -> {
                    showMessage(getString(R.string.stored_collection_unreadable))
                }
            }
            dialog.dismiss()
        }

        btnRead.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            openMangaPreview(file)
        }

        btnConvert.setOnClickListener {
            if (!canUseMenu() || !ReaderDerivationPrivacy.allows(this, file, derivationPath)) return@setOnClickListener
            val target = conversionTarget ?: return@setOnClickListener
            dialog.dismiss()
            ComicFormatConversionDialog.show(this, file, target)
        }

        btnEnhance.setOnClickListener {
            if (!canUseMenu() || !ReaderDerivationPrivacy.allows(this, file, derivationPath)) return@setOnClickListener
            dialog.dismiss()
            ArchiveEnhancementDialog.show(this, file)
        }

        btnTranslate.setOnClickListener {
            if (!canUseMenu() || !ReaderDerivationPrivacy.allows(this, file, derivationPath)) return@setOnClickListener
            dialog.dismiss()
            ArchiveTranslationDialog.show(this, file)
        }

        btnCopyFile.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            beginFileTransfer(file, FileTransferMode.COPY)
        }

        btnCutFile.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            beginFileTransfer(file, FileTransferMode.CUT)
        }

        btnDeleteFile.setOnClickListener {
            if (!canUseMenu()) return@setOnClickListener
            dialog.dismiss()
            confirmDeleteFile(file)
        }

        browserItemMenu = dialog
        if (privacyBrowserActive) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.showRoundedContent(content)
    }

    private fun confirmDeleteFile(file: File) {
        if (!canUseBrowserItem(file)) return
        val epoch = browserOperationEpoch()
        showBrowserOperationDialog(AlertDialog.Builder(this)
            .setTitle(R.string.delete_file_title)
            .setMessage(R.string.delete_file_message)
            .setPositiveButton(R.string.yes) { dialog, _ ->
                if (dialog in browserOperationDialogs && inBrowserOperationScope(epoch)) deleteFileFromBrowser(file)
            }
            .setNegativeButton(R.string.no, null)
            .createRounded())
    }

    private fun deleteFileFromBrowser(file: File) {
        if (!canUseBrowserItem(file)) return
        if (isPendingFileTransferSource(file)) {
            showMessage(getString(R.string.file_transfer_source_in_use))
            return
        }
        if (!file.isFile) {
            showMessage(getString(R.string.message_invalid_file))
            loadCurrentDirectory(scrollStateToRestore = captureFileListScrollState())
            return
        }

        val scrollState = captureFileListScrollState()
        val epoch = browserOperationEpoch()
        val approved = PrivacyAccessGuard.resolveLocalPathInMode(this, file, epoch != null) ?: return
        val pathCheck = { PrivacyAccessGuard.resolveLocalPathInMode(applicationContext, file, epoch != null) == approved }
        val progressViews = showFileOperationProgress()
        val reportProgress = createFileOperationProgressReporter(progressViews)
        directoryLoadExecutor.execute {
            reportProgress(
                FileOperationProgress(
                    phase = FileOperationProgress.Phase.DELETING,
                    currentItemName = file.name
                )
            )
            var progressCleared = true
            val deleted = runCatching {
                if (!pathCheck() || !file.isFile) return@runCatching false
                val isEbook = ReaderFileDetector.isEbook(file)
                val progressIdentity = if (isEbook) EbookProgressStore.fileIdentity(file)
                    else ReaderProgressStore.readerArchiveKey(file)
                if (!file.delete()) return@runCatching false
                progressCleared = runCatching {
                    if (isEbook) EbookProgressStore.removeDeletedFileProgress(applicationContext, progressIdentity)
                    else ReaderProgressStore.removeDeletedFileProgress(applicationContext, progressIdentity)
                }.getOrDefault(false)
                true
            }.getOrDefault(false)
            if (deleted) {
                runCatching { FavoriteComicStore.remove(applicationContext, file) }
                runCatching { ReadingHistoryStore.remove(applicationContext, file) }
                invalidateDirectoryChildCount(file.parentFile)
                reportProgress(
                    FileOperationProgress(
                        phase = FileOperationProgress.Phase.DELETING,
                        completedItems = 1,
                        totalItems = 1,
                        currentItemName = file.name
                    )
                )
            }
            runOnUiThread {
                dismissFileOperationProgress(progressViews)
                if (isDestroyed || isFinishing || !inBrowserOperationScope(epoch) || !pathCheck()) {
                    return@runOnUiThread
                }
                if (deleted) {
                    showMessage(getString(if (progressCleared) R.string.delete_file_success
                        else R.string.delete_file_progress_cleanup_failed))
                    loadCurrentDirectory(scrollStateToRestore = scrollState)
                } else {
                    showMessage(getString(R.string.delete_file_failed))
                }
            }
        }
    }

    private fun confirmDeleteDirectory(directory: File) {
        if (!allowDirectoryOperation(directory, deleting = true)) return
        val epoch = browserOperationEpoch()
        showBrowserOperationDialog(AlertDialog.Builder(this)
            .setTitle(R.string.delete_directory_title)
            .setMessage(R.string.delete_directory_message)
            .setPositiveButton(R.string.yes) { dialog, _ ->
                if (dialog in browserOperationDialogs && inBrowserOperationScope(epoch)) deleteDirectoryFromBrowser(directory)
            }
            .setNegativeButton(R.string.no, null)
            .createRounded())
    }

    private fun deleteDirectoryFromBrowser(directory: File) {
        if (!allowDirectoryOperation(directory, deleting = true)) return
        if (!directory.isDirectory ||
            File(directory.absolutePath).absolutePath == File(STORAGE_ROOT_PATH).absolutePath
        ) {
            showMessage(getString(R.string.message_invalid_directory))
            loadCurrentDirectory(scrollStateToRestore = captureFileListScrollState())
            return
        }
        if (containsPendingFileTransferSource(directory)) {
            showMessage(getString(R.string.file_transfer_source_in_use))
            return
        }

        val scrollState = captureFileListScrollState()
        val epoch = browserOperationEpoch()
        val approved = PrivacyAccessGuard.resolveLocalPath(directory, allowRoot = false) ?: return
        val pathCheck = {
            PrivacyAccessGuard.resolveLocalPath(directory, allowRoot = false) == approved &&
                PrivacyAccessGuard.directoryChangeRestriction(applicationContext, directory, epoch != null, deleting = true) == null
        }
        val progressViews = showFileOperationProgress()
        val reportProgress = createFileOperationProgressReporter(progressViews)
        directoryLoadExecutor.execute {
            var deletedCount = 0
            val deletedDirectories = linkedMapOf<File, String?>()
            val deletedFiles = mutableSetOf<String>()
            val deletedMangaKeys = mutableSetOf<String>()
            val deletedEbookIdentities = mutableSetOf<String>()
            val affectedDirectories = mutableSetOf<File>()
            val deleted = DirectoryFileTree.deleteRecursively(
                directory = directory,
                canContinue = pathCheck,
                deleteOne = { entry ->
                    val isLink = Files.isSymbolicLink(entry.toPath())
                    val isDirectory = !isLink && entry.isDirectory
                    val privateDirectoryPath = if (isDirectory && epoch != null) PrivacyStore.resolveCanonicalPath(entry) else null
                    val readerType = if (isLink || isDirectory) null else ReaderFileDetector.typeOf(entry)
                    val progressIdentity = when (readerType) {
                        ReaderFileType.IMAGE_ARCHIVE, ReaderFileType.PDF -> ReaderProgressStore.readerArchiveKey(entry)
                        ReaderFileType.EPUB, ReaderFileType.MOBI, ReaderFileType.TXT -> EbookProgressStore.fileIdentity(entry)
                        null -> null
                    }
                    if (!entry.delete()) {
                        false
                    } else {
                        deletedCount++
                        entry.parentFile?.let(affectedDirectories::add)
                        if (isDirectory) {
                            deletedDirectories[entry] = privateDirectoryPath
                            affectedDirectories.add(entry)
                        } else {
                            deletedFiles.add(entry.absolutePath)
                        }
                        if (progressIdentity != null) {
                            when (readerType) {
                                ReaderFileType.IMAGE_ARCHIVE, ReaderFileType.PDF -> deletedMangaKeys.add(progressIdentity)
                                else -> deletedEbookIdentities.add(progressIdentity)
                            }
                        }
                        true
                    }
                },
                onProgress = reportProgress
            )
            var privacyMarksCleaned = true
            var fileProgressCleaned = true
            if (deletedCount > 0) {
                // A sync can restore a directory between deletion and cleanup, even after a complete deletion.
                runCatching { FavoritePathStore.removeAbsentDirectories(applicationContext, deletedDirectories.keys) }
                runCatching { AppSettings.removeAbsentBookcaseDirectories(applicationContext, deletedDirectories.keys) }
                if (epoch != null) {
                    val removedMarks = runCatching {
                        PrivacyStore.removeAbsentDirectoryMarks(
                            applicationContext,
                            deletedDirectories.values.filterNotNull().toSet(),
                            fullyDeletedRoot = approved.path.takeIf { deleted }
                        )
                    }.getOrDefault(false)
                    privacyMarksCleaned = removedMarks && deletedDirectories.none { (entry, privatePath) ->
                        privatePath == null && Files.notExists(entry.toPath(), NOFOLLOW_LINKS)
                    }
                }
                runCatching { FavoriteComicStore.removeFiles(applicationContext, deletedFiles) }
                runCatching { ReadingHistoryStore.removeFiles(applicationContext, deletedFiles) }
                val mangaCleaned = runCatching {
                    ReaderProgressStore.removeDeletedFilesProgress(applicationContext, deletedMangaKeys)
                }.getOrDefault(false)
                val ebookCleaned = runCatching {
                    EbookProgressStore.removeDeletedFilesProgress(applicationContext, deletedEbookIdentities)
                }.getOrDefault(false)
                fileProgressCleaned = mangaCleaned && ebookCleaned
            }
            affectedDirectories.forEach(::invalidateDirectoryChildCount)
            invalidateDirectoryChildCount(directory)
            runOnUiThread {
                dismissFileOperationProgress(progressViews)
                if (isDestroyed || isFinishing || !inBrowserOperationScope(epoch)) {
                    return@runOnUiThread
                }
                when {
                    deleted -> {
                        showMessage(when {
                            !privacyMarksCleaned -> R.string.privacy_directory_mark_cleanup_failed
                            !fileProgressCleaned -> R.string.delete_directory_progress_cleanup_failed
                            else -> R.string.delete_directory_success
                        })
                        loadCurrentDirectory(scrollStateToRestore = scrollState)
                    }
                    deletedCount > 0 -> {
                        val message = if (privacyMarksCleaned && fileProgressCleaned) R.string.delete_directory_partial
                            else R.string.delete_directory_partial_cleanup_failed
                        showMessage(getString(message, deletedCount))
                        loadCurrentDirectory(scrollStateToRestore = scrollState)
                    }
                    pathCheck() -> showMessage(R.string.delete_directory_failed)
                }
            }
        }
    }

    private fun showRenameFileDialog(file: File) {
        if (!canUseBrowserItem(file)) return
        if (!file.isFile) {
            showMessage(getString(R.string.message_invalid_file))
            return
        }

        val input = EditText(this).apply {
            setSingleLine(true)
            setText(file.nameWithoutExtension)
            setSelection(text.length)
        }

        val epoch = browserOperationEpoch()
        showBrowserOperationDialog(AlertDialog.Builder(this)
            .setTitle(R.string.rename_file_name_title)
            .setView(input)
            .setPositiveButton(R.string.confirm) { dialog, _ ->
                if (dialog in browserOperationDialogs && inBrowserOperationScope(epoch)) {
                    renameArchiveFile(file, input.text?.toString().orEmpty())
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .createRounded())
    }

    private fun renameArchiveFile(file: File, rawName: String) {
        if (!canUseBrowserItem(file)) return
        if (!file.isFile) {
            showMessage(R.string.message_invalid_file)
            return
        }
        if (isPendingFileTransferSource(file)) {
            showMessage(getString(R.string.file_transfer_source_in_use))
            return
        }
        val parent = file.parentFile ?: run {
            showMessage(getString(R.string.rename_file_name_failed))
            return
        }
        val trimmedName = rawName.trim()
        if (trimmedName.isEmpty()) {
            showMessage(getString(R.string.rename_file_name_empty))
            return
        }
        if (trimmedName.any { it.code < 32 || it in INVALID_FILE_NAME_CHARS }) {
            showMessage(getString(R.string.rename_file_name_invalid))
            return
        }

        val extension = file.extension
        val newFileName = when {
            extension.isBlank() -> trimmedName
            trimmedName.endsWith(".$extension", ignoreCase = true) -> trimmedName
            else -> "$trimmedName.$extension"
        }
        if (newFileName == file.name) {
            return
        }

        val targetFile = File(parent, newFileName)
        if (!PrivacyAccessGuard.allowsLocalChild(this, parent, targetFile, privacyBrowserActive)) {
            showMessage(R.string.privacy_operation_denied)
            return
        }
        if (targetFile.exists()) {
            showMessage(getString(R.string.rename_file_name_exists))
            return
        }

        val wasFavorite = FavoriteComicStore.isFavorite(this, file)
        val updateEbookProgress = EbookProgressStore.prepareMove(this, file)
        val renamed = file.renameTo(targetFile)
        if (!renamed) {
            showMessage(getString(R.string.rename_file_name_failed))
            return
        }

        updateEbookProgress?.invoke(targetFile)
        if (wasFavorite) {
            FavoriteComicStore.remove(this, file)
            FavoriteComicStore.record(this, targetFile)
        }
        ReadingHistoryStore.moveFile(this, file, targetFile)
        ReaderProgressStore.moveFile(this, file, targetFile)

        invalidateDirectoryChildCount(parent)
        showMessage(getString(R.string.rename_file_name_success))
        loadCurrentDirectory(targetFile.absolutePath)
    }

    private fun sizeBottomSheetActionIcons(vararg actions: TextView) {
        val iconSize = resources.getDimensionPixelSize(R.dimen.bottom_sheet_action_icon_size)
        actions.forEach { action ->
            val drawables = action.compoundDrawablesRelative
            val startDrawable = drawables[0] ?: return@forEach
            startDrawable.setBounds(0, 0, iconSize, iconSize)
            action.setCompoundDrawablesRelative(
                startDrawable,
                drawables[1],
                drawables[2],
                drawables[3]
            )
        }
    }

    private fun cancelHomeOpenOperation() {
        val current = activeHomeOpen ?: return
        activeHomeOpen = null
        current.cancelled.set(true)
        current.future?.cancel(false)
    }

    private fun openAllHistoryFromHome(ordinaryItems: List<ReadingHistoryStore.Item>) {
        sidePanelController.showReadingHistoryPanel(
            ordinaryOnly = true,
            ordinaryItems = ordinaryItems,
            isSourceValid = {
                selectedPage == MainPage.HOME && isActivityResumed && !isFinishing && !isDestroyed
            },
            onOrdinaryItemClick = { item ->
                val target = captureOrdinaryBookTarget(this, item.file)
                if (target == null) {
                    showMessage(R.string.home_item_removed_retry)
                    homeContent.requestRefresh()
                } else {
                    openHomeBook(target, HomeBookAction.HISTORY_RESUME)
                }
            },
            onOrdinaryJumpToPath = { item ->
                val target = captureOrdinaryBookTarget(this, item.file)
                if (target == null) {
                    showMessage(R.string.home_item_removed_retry)
                    homeContent.requestRefresh()
                } else {
                    locateHomeBook(target)
                }
            },
            onOrdinaryDataChanged = {
                if (selectedPage == MainPage.HOME && ::homeContent.isInitialized) {
                    homeContent.requestRefresh()
                }
                readingHistoryScrim.post(::syncScrimAccessibility)
            },
            isOrdinaryProgressAvailable = { file ->
                !NasCachedArchiveStore.isMissingCacheFile(this, file)
            }
        )
        syncScrimAccessibility()
    }

    private fun openAllFavoritesFromHome(ordinaryItems: List<FavoriteComicStore.Item>) {
        sidePanelController.showFavoriteComicsPanel(
            ordinaryOnly = true,
            ordinaryItems = ordinaryItems,
            isSourceValid = {
                selectedPage == MainPage.HOME && isActivityResumed && !isFinishing && !isDestroyed
            },
            onOrdinaryItemClick = { item ->
                val target = captureOrdinaryBookTarget(this, item.file)
                if (target == null) {
                    showMessage(R.string.home_item_removed_retry)
                    homeContent.requestRefresh()
                } else {
                    openHomeBook(target, HomeBookAction.FAVORITE_OPEN)
                }
            },
            onOrdinaryJumpToPath = { item ->
                val target = captureOrdinaryBookTarget(this, item.file)
                if (target == null) {
                    showMessage(R.string.home_item_removed_retry)
                    homeContent.requestRefresh()
                } else {
                    locateHomeBook(target)
                }
            },
            onOrdinaryDataChanged = {
                if (selectedPage == MainPage.HOME && ::homeContent.isInitialized) {
                    homeContent.requestRefresh()
                }
                syncLocalFavoriteMarkersIfInitialized()
                readingHistoryScrim.post(::syncScrimAccessibility)
            },
            isOrdinaryProgressAvailable = { file ->
                !NasCachedArchiveStore.isMissingCacheFile(this, file)
            }
        )
        syncScrimAccessibility()
    }

    private fun openAllPathsFromHome(ordinaryItems: List<FavoritePathStore.Item>) {
        sidePanelController.showFavoritePathsPanel(
            ordinaryOnly = true,
            ordinaryItems = ordinaryItems,
            isSourceValid = {
                selectedPage == MainPage.HOME && isActivityResumed && !isFinishing && !isDestroyed
            },
            onOrdinaryItemClick = { item ->
                val target = captureOrdinaryDirectoryTarget(this, item.directory)
                if (target == null) {
                    showMessage(R.string.home_item_removed_retry)
                    homeContent.requestRefresh()
                } else {
                    openFavoritePathFromHome(target)
                }
            },
            onOrdinaryDataChanged = {
                if (selectedPage == MainPage.HOME && ::homeContent.isInitialized) {
                    homeContent.requestRefresh()
                }
                syncLocalFavoriteMarkersIfInitialized()
                readingHistoryScrim.post(::syncScrimAccessibility)
            }
        )
        syncScrimAccessibility()
    }

    private fun openFavoritePathFromHome(target: PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget) {
        if (selectedPage != MainPage.HOME || !isActivityResumed || isFinishing || isDestroyed) return
        if (!Environment.isExternalStorageManager() ||
            !PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(this, target)
        ) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return
        }
        cancelHomeOpenOperation()
        if (::homeContent.isInitialized) {
            homeContent.onHide()
        }
        sidePanelController.dismissSidePanelsImmediately()
        syncScrimAccessibility()
        if (safePrivacyDrawScheduled) {
            cancelSafePrivacyDrawListener()
        }
        listView.animate().cancel()
        nasEmptyState.animate().cancel()
        sourceTransitionGeneration++
        listView.translationX = 0f
        listView.alpha = 1f
        nasEmptyState.translationX = 0f
        nasEmptyState.alpha = 1f
        selectedPage = MainPage.LOCAL
        clearBrowserRows()
        applySelectedPageChrome(MainPage.LOCAL)
        nasEmptyState.visibility = View.GONE
        updateSourceSwitchAppearance(MainPage.LOCAL, animate = false)
        browserInitialized = true
        pendingNormalReturnPath = null
        localDirectoryInvalidatedWhileHidden = false
        setCurrentPath(target.directory.absolutePath)
        updateSourcePathDisplay()
        updateFileTransferToolbar()
        loadCurrentDirectory(scrollStateToRestore = directoryScrollStateCache.get(currentPath))
        if (waitingForSafePrivacyDraw && !privacyBrowserActive && !replacingPrivateBrowser && !safePrivacyDrawScheduled) {
            scheduleSafePrivacyDraw()
        }
    }

    private fun locateHomeBook(target: PrivacyAccessGuard.OrdinaryBookRemovalTarget) {
        if (selectedPage != MainPage.HOME || !isActivityResumed || isFinishing || isDestroyed) return
        if (!PrivacyAccessGuard.verifyOrdinaryBookForRemoval(this, target)) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return
        }
        if (NasCachedArchiveStore.isCacheFile(this, target.file)) {
            cancelHomeOpenOperation()
            reopenNasArchive(target.file, openArchive = false)
            return
        }
        if (!Environment.isExternalStorageManager() || !openDirectoryContainingTarget(target.file.absolutePath)) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
        }
    }

    private fun openHomeBook(
        target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
        action: HomeBookAction
    ) {
        if (action == HomeBookAction.LOCATE) {
            locateHomeBook(target)
            return
        }
        if (selectedPage != MainPage.HOME ||
            !isActivityResumed ||
            isFinishing ||
            isDestroyed ||
            replacingPrivateBrowser ||
            pendingFileTransfer != null ||
            isFileTransferInProgress ||
            nasCacheManagementInProgress ||
            nasDownloadInProgress ||
            activeHomeOpen != null
        ) {
            return
        }

        val op = HomeOpenOperation(
            generation = ++homeOpenGeneration,
            epoch = PrivacySessionManager.sessionEpoch,
            target = target,
            action = action
        )
        activeHomeOpen = op

        if (target is PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache) {
            if (!PrivacyAccessGuard.verifyOrdinaryBookForRemoval(this, target)) {
                activeHomeOpen = null
                showMessage(R.string.home_item_removed_retry)
                if (::homeContent.isInitialized) {
                    homeContent.requestRefresh()
                }
                return
            }
            val source = NasCachedArchiveStore.source(this, target.file)
            if (source == null) {
                activeHomeOpen = null
                showMessage(R.string.nas_cache_source_unknown)
                return
            }
            val profile = runCatching { NasShareStore.load(this).firstOrNull(source::matches) }.getOrNull()
            if (profile == null || !NasShareStore.isNasEnabled(this)) {
                activeHomeOpen = null
                showMessage(R.string.nas_cache_share_unavailable)
                return
            }
            activeHomeOpen = null
            reopenNasArchive(
                file = target.file,
                openArchive = true,
                openOptions = NasReopenOptions(
                    origin = NasOpenOrigin.HOME,
                    purpose = if (action == HomeBookAction.FAVORITE_OPEN) {
                        NasOpenPurpose.HOME_FAVORITE_OPEN
                    } else {
                        NasOpenPurpose.HOME_HISTORY_OPEN
                    },
                    onHomeReady = { prepared ->
                        completeHomeNasReopen(action, op.epoch, target.file, prepared)
                    }
                )
            )
            return
        }

        val regularTarget = target as PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile
        val appContext = applicationContext
        try {
            op.future = nasCacheExecutor.submit {
                val outcome = try {
                    prepareRegularHomeOpenInBackground(appContext, op, regularTarget)
                } catch (_: Exception) {
                    HomeOpenOutcome.Failed
                } ?: return@submit
                if (op.cancelled.get()) return@submit
                runOnUiThread {
                    finishHomeOpenOnMain(op, outcome)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (activeHomeOpen === op) {
                activeHomeOpen = null
            }
        }
    }

    private fun prepareRegularHomeOpenInBackground(
        appContext: android.content.Context,
        op: HomeOpenOperation,
        target: PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile
    ): HomeOpenOutcome? {
        if (op.cancelled.get()) return null
        val resolved = PrivacyAccessGuard.resolveOrdinaryBook(appContext, target.file)
        if (resolved == null ||
            resolved.canonicalTarget != target.canonicalTarget ||
            !target.file.isFile ||
            !ReaderFileDetector.isSupported(target.file)
        ) {
            return HomeOpenOutcome.ItemChangedOrMissing
        }
        val initialReadVersion = ComicLabProgressFileVersion.read(target.file)
        if (initialReadVersion != target.fileVersion) {
            return HomeOpenOutcome.ItemChangedOrMissing
        }

        var finalVersion = target.fileVersion
        if (resolved.domain == PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE) {
            when (
                val repair = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                    context = appContext,
                    file = target.file,
                    expectedCanonicalTarget = target.canonicalTarget,
                    expectedVersion = target.fileVersion,
                    isActive = { !op.cancelled.get() }
                )
            ) {
                is NasCachedArchiveStore.OfflineTimestampResult.Ready -> {
                    finalVersion = repair.version
                }
                NasCachedArchiveStore.OfflineTimestampResult.Cancelled -> return null
                NasCachedArchiveStore.OfflineTimestampResult.VersionChangedOrUnavailable -> {
                    return HomeOpenOutcome.ItemChangedOrMissing
                }
                is NasCachedArchiveStore.OfflineTimestampResult.Failed -> {
                    return HomeOpenOutcome.Failed
                }
            }
        }

        if (op.cancelled.get()) return null
        val directRead = when (op.action) {
            HomeBookAction.PREVIEW -> false
            HomeBookAction.HISTORY_RESUME -> true
            HomeBookAction.FAVORITE_OPEN -> try {
                if (ReaderFileDetector.isEbook(target.file)) {
                    EbookProgressStore.load(appContext, target.file) != null
                } else {
                    ReaderProgressStore.hasSavedReadingProgress(appContext, target.file)
                }
            } catch (_: Exception) {
                return HomeOpenOutcome.Failed
            }
            HomeBookAction.LOCATE -> return null
        }
        if (op.cancelled.get()) return null
        return HomeOpenOutcome.Ready(directRead = directRead, finalVersion = finalVersion)
    }

    private fun finishHomeOpenOnMain(op: HomeOpenOperation, outcome: HomeOpenOutcome) {
        if (activeHomeOpen !== op || op.cancelled.get() || isFinishing || isDestroyed) {
            return
        }
        if (!isActivityResumed || selectedPage != MainPage.HOME || op.epoch != PrivacySessionManager.sessionEpoch) {
            activeHomeOpen = null
            return
        }
        when (outcome) {
            HomeOpenOutcome.ItemChangedOrMissing -> {
                activeHomeOpen = null
                showMessage(R.string.home_item_removed_retry)
                if (::homeContent.isInitialized) {
                    homeContent.requestRefresh()
                }
            }
            HomeOpenOutcome.Failed -> {
                activeHomeOpen = null
                showMessage(R.string.home_remove_failed)
            }
            is HomeOpenOutcome.Ready -> {
                val regularTarget = op.target as? PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile
                val resolved = regularTarget?.let { PrivacyAccessGuard.resolveOrdinaryBook(this, it.file) }
                val valid = regularTarget != null &&
                    resolved != null &&
                    resolved.canonicalTarget == regularTarget.canonicalTarget &&
                    regularTarget.file.isFile &&
                    ReaderFileDetector.isSupported(regularTarget.file) &&
                    ComicLabProgressFileVersion.read(regularTarget.file) == outcome.finalVersion
                if (!valid) {
                    activeHomeOpen = null
                    showMessage(R.string.home_item_removed_retry)
                    if (::homeContent.isInitialized) {
                        homeContent.requestRefresh()
                    }
                    return
                }
                if (launchHomePreviewOrDirect(checkNotNull(regularTarget).file, outcome.directRead)) {
                    op.launched = true
                } else {
                    activeHomeOpen = null
                }
            }
        }
    }

    private fun completeHomeNasReopen(
        action: HomeBookAction,
        expectedEpoch: Long,
        expectedMissingCacheFile: File,
        prepared: NasPreparedOpenResult
    ) {
        if (isFinishing || isDestroyed || !isActivityResumed || expectedEpoch != PrivacySessionManager.sessionEpoch) {
            return
        }
        if (!sourceHomeButton.isVisible) return
        if (selectedPage != MainPage.HOME) {
            selectFileSource(MainPage.HOME)
        }
        if (selectedPage != MainPage.HOME ||
            PrivacyAccessGuard.resolveOrdinaryBook(this, prepared.file) == null ||
            !prepared.file.isFile
        ) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return
        }
        val isNewVersion = prepared.file.absoluteFile != expectedMissingCacheFile.absoluteFile
        val directRead = when {
            isNewVersion -> false
            action == HomeBookAction.PREVIEW -> false
            action == HomeBookAction.HISTORY_RESUME -> true
            action == HomeBookAction.FAVORITE_OPEN -> prepared.hasSavedProgress
            else -> false
        }
        val target = captureOrdinaryBookTarget(this, prepared.file) ?: run {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return
        }
        if (launchHomePreviewOrDirect(prepared.file, directRead)) {
            activeHomeOpen = HomeOpenOperation(
                generation = ++homeOpenGeneration,
                epoch = expectedEpoch,
                target = target,
                action = action,
                launched = true
            )
        }
    }

    private fun launchHomePreviewOrDirect(file: File, directRead: Boolean): Boolean {
        if (PrivacyAccessGuard.resolveOrdinaryBook(this, file) == null || !file.isFile) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return false
        }
        val intent = if (!directRead) {
            when (ReaderFileDetector.typeOf(file)) {
                ReaderFileType.MOBI,
                ReaderFileType.EPUB,
                ReaderFileType.TXT -> Intent(this, EbookPreviewActivity::class.java).apply {
                    putExtra(EbookPreviewActivity.EXTRA_BOOK_PATH, file.absolutePath)
                }

                ReaderFileType.IMAGE_ARCHIVE,
                ReaderFileType.PDF -> Intent(this, MangaPreviewActivity::class.java).apply {
                    putExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
                }

                null -> {
                    showMessage(R.string.unsupported_archive_format)
                    return false
                }
            }
        } else {
            when (ReaderFileDetector.typeOf(file)) {
                ReaderFileType.IMAGE_ARCHIVE -> Intent(this, MangaReaderPrepareActivity::class.java).apply {
                    putExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
                    putExtra(MangaReaderActivity.EXTRA_START_FROM_BEGINNING, false)
                }

                ReaderFileType.PDF -> Intent(this, MangaReaderActivity::class.java).apply {
                    putExtra(MangaReaderActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
                    putExtra(MangaReaderActivity.EXTRA_START_FROM_BEGINNING, false)
                }

                ReaderFileType.MOBI,
                ReaderFileType.EPUB,
                ReaderFileType.TXT -> Intent(this, EbookReaderActivity::class.java).apply {
                    putExtra(EbookReaderActivity.EXTRA_BOOK_PATH, file.absolutePath)
                    putExtra(EbookReaderActivity.EXTRA_START_FROM_BEGINNING, false)
                }

                null -> {
                    showMessage(R.string.unsupported_archive_format)
                    return false
                }
            }
        }
        if (!ReaderSourcePrivacy.authorizeLaunch(this, intent, file)) {
            showMessage(R.string.home_item_removed_retry)
            if (::homeContent.isInitialized) {
                homeContent.requestRefresh()
            }
            return false
        }
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            showMessage(R.string.home_remove_failed)
            false
        }
    }

    private fun openMangaPreview(file: File) {
        val intent = when (ReaderFileDetector.typeOf(file)) {
            ReaderFileType.MOBI,
            ReaderFileType.EPUB,
            ReaderFileType.TXT -> Intent(this, EbookPreviewActivity::class.java).apply {
                putExtra(EbookPreviewActivity.EXTRA_BOOK_PATH, file.absolutePath)
            }

            ReaderFileType.IMAGE_ARCHIVE,
            ReaderFileType.PDF -> Intent(this, MangaPreviewActivity::class.java).apply {
                putExtra(MangaPreviewActivity.EXTRA_ARCHIVE_PATH, file.absolutePath)
            }

            null -> {
                showMessage(getString(R.string.unsupported_archive_format))
                return
            }
        }
        if (ReaderSourcePrivacy.authorizeLaunch(this, intent, file)) startActivity(intent)
    }

    private fun getMimeType(file: File): String {
        val extension = file.extension.lowercase()
        if (extension.isBlank()) {
            return "*/*"
        }

        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
    }

    private fun notifyListChanged() {
        fileListAdapter.notifyDataSetChanged()
    }

    private fun syncLocalFavoriteMarkersIfInitialized() {
        if (browserInitialized && ::fileListAdapter.isInitialized) {
            fileListAdapter.syncFavoriteMarkersIfChanged()
        }
    }

    private fun clearFileListTouchState(clickedView: View? = null) {
        if (clickedView == null) {
            resetFileListState()
            return
        }

        clickedView.postDelayed({
            resetFileListState(clickedView)
        }, CLEAR_CLICK_STATE_DELAY_MS)
    }

    private fun resetFileListState(clickedView: View? = null) {
        listView.clearChoices()
        listView.isPressed = false
        listView.isSelected = false
        listView.isActivated = false

        clickedView?.let { resetViewState(it) }
        for (index in 0 until listView.childCount) {
            resetViewState(listView.getChildAt(index))
        }
    }

    private fun resetViewState(view: View) {
        view.isPressed = false
        view.isSelected = false
    }

    private fun copyToClipboard(label: String, text: String, copiedMessage: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        showMessage(copiedMessage)
    }

    private fun dpToPx(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showMessage(@StringRes messageResId: Int) {
        showMessage(getString(messageResId))
    }

    private fun setCurrentPath(path: String) {
        if (!replacingPrivateBrowser) {
            captureFileListScrollState()?.let { state ->
                if (privacyBrowserActive) privacyScrollStateCache.save(state)
                else normalScrollState(state)?.let(directoryScrollStateCache::save)
            }
        }
        applyCurrentPath(if (path == PRIVACY_VIRTUAL_ROOT_PATH) path else File(path).absolutePath)
        saveCurrentPath()
        updateFileTransferToolbar()
    }

    private fun applyCurrentPath(path: String) {
        if (path == currentPath) return
        dismissCreateFolderDialog()
        currentPath = path
    }

    private fun saveCurrentPath() {
        if (!isLocalPageSelected ||
            !browserInitialized ||
            !Environment.isExternalStorageManager() ||
            privacyBrowserActive ||
            replacingPrivateBrowser ||
            PrivacyAccessGuard.resolveLocalPath(File(currentPath)) == null ||
            PrivacyStore.isUnderPrivacyDirectory(this, currentPath)
        ) return
        prefs.edit()
            .putString(KEY_CURRENT_PATH, currentPath)
            .apply()
    }

    private fun savedCurrentPath(): String = PrivacyAccessGuard.resolveNormalRestoreDirectory(
        this, prefs.getString(KEY_CURRENT_PATH, null)
    )?.absolutePath ?: STORAGE_ROOT_PATH

    private fun normalScrollState(state: FileListScrollState): FileListScrollState? {
        if (PrivacyAccessGuard.resolveLocalPath(File(state.directoryPath)) == null ||
            PrivacyStore.isUnderPrivacyDirectory(this, state.directoryPath)
        ) return null
        val anchor = state.anchorPath?.takeUnless { PrivacyStore.isUnderPrivacyDirectory(this, it) }
        return if (anchor == state.anchorPath) state else state.copy(anchorPath = anchor)
    }

    private fun Bundle.readFileListScrollState(): FileListScrollState? {
        val directoryPath = getString(KEY_FILE_LIST_SCROLL_DIRECTORY_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val firstVisiblePosition = getInt(KEY_FILE_LIST_SCROLL_POSITION, -1)
        if (firstVisiblePosition < 0) {
            return null
        }

        return FileListScrollState(
            directoryPath = directoryPath,
            firstVisiblePosition = firstVisiblePosition,
            firstVisibleTop = getInt(KEY_FILE_LIST_SCROLL_TOP, 0),
            anchorPath = getString(KEY_FILE_LIST_SCROLL_ANCHOR_PATH),
            anchorIsParent = getBoolean(KEY_FILE_LIST_SCROLL_ANCHOR_IS_PARENT, false)
        )
    }

    @Suppress("DEPRECATION")
    private fun Bundle.readFileListScrollStates(): List<FileListScrollState> {
        return getParcelableArrayList<Bundle>(KEY_FILE_LIST_SCROLL_STATES)
            .orEmpty()
            .mapNotNull { it.readFileListScrollState() }
    }

    private fun FileListScrollState.writeTo(outState: Bundle) {
        outState.putString(KEY_FILE_LIST_SCROLL_DIRECTORY_PATH, directoryPath)
        outState.putInt(KEY_FILE_LIST_SCROLL_POSITION, firstVisiblePosition)
        outState.putInt(KEY_FILE_LIST_SCROLL_TOP, firstVisibleTop)
        outState.putString(KEY_FILE_LIST_SCROLL_ANCHOR_PATH, anchorPath)
        outState.putBoolean(KEY_FILE_LIST_SCROLL_ANCHOR_IS_PARENT, anchorIsParent)
    }

    companion object {
        private const val PREFS_NAME = "saf_prefs"
        const val EXTRA_CENTER_TARGET_PATH = "center_target_path"
        internal const val EXTRA_CENTER_TARGET_PRIVACY_EPOCH = "center_target_privacy_epoch"
        private const val KEY_STORAGE_PERMISSION_PROMPTED = "storage_permission_prompted"
        private const val KEY_SELECTED_PAGE = "selected_page"
        private const val KEY_PENDING_CENTER_TARGET_PATH = "pending_center_target_path"
        private const val KEY_CURRENT_PATH = "current_path"
        private const val KEY_FILE_LIST_SCROLL_DIRECTORY_PATH = "file_list_scroll_directory_path"
        private const val KEY_FILE_LIST_SCROLL_POSITION = "file_list_scroll_position"
        private const val KEY_FILE_LIST_SCROLL_TOP = "file_list_scroll_top"
        private const val KEY_FILE_LIST_SCROLL_ANCHOR_PATH = "file_list_scroll_anchor_path"
        private const val KEY_FILE_LIST_SCROLL_ANCHOR_IS_PARENT = "file_list_scroll_anchor_is_parent"
        private const val KEY_FILE_LIST_SCROLL_STATES = "file_list_scroll_states"
        private const val KEY_PENDING_FILE_TRANSFER_PATH = "pending_file_transfer_path"
        private const val KEY_PENDING_FILE_TRANSFER_MODE = "pending_file_transfer_mode"
        private const val KEY_PENDING_FILE_TRANSFER_IS_DIRECTORY = "pending_file_transfer_is_directory"
        private const val CLEAR_CLICK_STATE_DELAY_MS = 240L
        private const val PROGRESS_UI_UPDATE_INTERVAL_MS = 120L
        private const val NAS_DOWNLOAD_PROGRESS_UPDATE_INTERVAL_MS = 250L
        private val INVALID_FILE_NAME_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        private const val MENU_CLASSIFY_BY_START_MARKER = 1
        private const val MENU_FIND_SIMILAR_DIRECTORY_NAMES = 2
        private const val MENU_MERGE_COMICS_NON_RECURSIVE = 3
        private const val MENU_MERGE_FILES_NON_RECURSIVE = 4
        private val STORAGE_ROOT_PATH: String
            get() {
                val root = Environment.getExternalStorageDirectory()
                return runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
            }
    }
}
