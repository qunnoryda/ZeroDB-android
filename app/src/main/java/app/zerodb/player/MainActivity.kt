package app.zerodb.player

import android.content.Context
import android.content.Intent
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.Rational
import android.graphics.Color.TRANSPARENT
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.viewModels
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.ui.geometry.Rect
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.*
import app.zerodb.player.ui.theme.Dimens
import app.zerodb.player.ui.theme.LocalPalette
import app.zerodb.player.ui.theme.LocalReduceMotion
import app.zerodb.player.ui.theme.Motion
import app.zerodb.player.ui.theme.rememberReduceMotion
import app.zerodb.player.ui.theme.Palette
import app.zerodb.player.ui.theme.Type

class MainActivity : ComponentActivity() {
    private val account by viewModels<AccountViewModel>()
    private var callbackNumber by mutableIntStateOf(0)
    private var miniWindow by mutableStateOf(false)
    private var openPlayerRequested by mutableStateOf(false)

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        miniWindow = isInPictureInPictureMode
    }

    private fun showMiniWindow() {
        val parameters = PictureInPictureParams.Builder().setAspectRatio(Rational(2, 1)).build()
        if (!enterPictureInPictureMode(parameters)) {
            android.widget.Toast.makeText(this, R.string.mini_window_unavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleCallback(incoming: Intent) {
        if (incoming.action != Intent.ACTION_VIEW) return
        val uri = incoming.data ?: return
        incoming.data = null
        if (uri.scheme != "zerodb" || uri.encodedAuthority != "auth-callback") return
        account.callback(uri.toString())
        callbackNumber++
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleCallback(intent)
        if (intent.action == ACTION_OPEN_PLAYER) openPlayerRequested = true
    }

    override fun onStart() {
        super.onStart()
        (application as ZeroApplication).setScreenVisible(true)
        (application as ZeroApplication).audio.remoteVolume.settle()
    }

    override fun onStop() {
        (application as ZeroApplication).setScreenVisible(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(OPEN_PLAYER_PENDING, openPlayerRequested)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(wrapContextWithLanguage(newBase))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Android leaves the progress of the back gesture to the touches of the app, but OxygenOS keeps touches near
        // the edge to itself, and the page stands still under the finger. Applying the attributes once more clears
        // that mode of a new window, and the system reports the progress itself.
        window.decorView.post { window.attributes = window.attributes }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openPlayerRequested = savedInstanceState?.getBoolean(OPEN_PLAYER_PENDING)
            ?: (intent.action == ACTION_OPEN_PLAYER)
        if (savedInstanceState == null) handleCallback(intent)
        if (callbackNumber == 0) account.open()
        val prefs = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            WatchDeviceLibrary()
            val storage = (application as ZeroApplication).storage
            LaunchedEffect(storage) { storage.watch(account.collection) }
            var mode by remember { mutableStateOf(ThemeMode.restore(prefs.getString("theme", null))) }
            var language by remember { mutableStateOf(AppLanguage.restore(prefs.getString("language", null))) }
            var userReduceMotion by remember { mutableStateOf(prefs.getBoolean("reduce_motion", false)) }
            var backdrop by remember { mutableStateOf(BackdropSettings.restore(prefs)) }
            var dockIconsOnly by remember { mutableStateOf(prefs.getBoolean(DOCK_ICONS_ONLY, false)) }
            var playlistInsertPosition by remember {
                val saved = prefs.getString(PLAYLIST_INSERT_POSITION, null)
                mutableStateOf(PlaylistInsertPosition.entries.find { it.name == saved } ?: PlaylistInsertPosition.End)
            }
            val remoteMode = account.collection.snapshot.theme
            val remoteReduceMotion = account.collection.snapshot.reduceMotion
            LaunchedEffect(remoteMode) {
                if (remoteMode != null && remoteMode != mode) {
                    mode = remoteMode
                    prefs.edit { putString("theme", remoteMode.name) }
                }
            }
            LaunchedEffect(remoteReduceMotion) {
                if (remoteReduceMotion != null && remoteReduceMotion != userReduceMotion) {
                    userReduceMotion = remoteReduceMotion
                    prefs.edit { putBoolean("reduce_motion", remoteReduceMotion) }
                }
            }
            val dark = mode.isDark(isSystemInDarkTheme())
            val palette = remember(dark) { Palette(dark) }
            val effectiveReduceMotion = rememberReduceMotion() || userReduceMotion
            DisposableEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(TRANSPARENT)
                    else SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
                enableEdgeToEdge(bars, bars)
                onDispose {}
            }
            MaterialTheme(colorScheme = palette.scheme, typography = Type.typography, shapes = Dimens.shapes) {
                CompositionLocalProvider(
                    LocalCollection provides account.collection,
                    LocalPalette provides palette,
                    LocalGlassWindow provides window,
                    LocalReduceMotion provides effectiveReduceMotion,
                    LocalBackdropSettings provides backdrop,
                    LocalDockIconsOnly provides dockIconsOnly,
                    LocalPlaylistInsertPosition provides playlistInsertPosition,
                ) {
                    PlayerShell(
                        mode = mode,
                        dark = dark,
                        account = account,
                        callbackNumber = callbackNumber,
                        language = language,
                        reduceMotion = userReduceMotion,
                        miniWindow = miniWindow,
                        openPlayerRequested = openPlayerRequested,
                        onPlayerRequestHandled = { openPlayerRequested = false },
                        onMiniWindow = if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
                            ::showMiniWindow else null,
                        backdrop = backdrop,
                        selectTheme = {
                            mode = it
                            prefs.edit { putString("theme", it.name) }
                            account.collection.edit { theme(it) }
                        },
                        selectLanguage = {
                            if (language != it) {
                                language = it
                                applyAppLanguage(this@MainActivity, it)
                                if (Build.VERSION.SDK_INT < 33) recreate()
                            }
                        },
                        setReduceMotion = {
                            userReduceMotion = it
                            prefs.edit { putBoolean("reduce_motion", it) }
                            account.collection.edit { reduceMotion(it) }
                        },
                        setBackdrop = {
                            backdrop = it
                            it.save(prefs)
                        },
                        setDockIconsOnly = {
                            dockIconsOnly = it
                            prefs.edit { putBoolean(DOCK_ICONS_ONLY, it) }
                        },
                        setPlaylistInsertPosition = {
                            playlistInsertPosition = it
                            prefs.edit { putString(PLAYLIST_INSERT_POSITION, it.name) }
                        },
                    )
                }
            }
        }
    }
}

internal enum class Tab(val label: Int, val icon: Int) {
    Home(R.string.home, R.drawable.home),
    Search(R.string.search, R.drawable.search),
    Library(R.string.library, R.drawable.library),
}

/** The dock: the tabs, then the pages of the account. Each half folds into its first item. */
internal enum class DockItem(val route: String, val label: Int, val icon: Int) {
    Home(Tab.Home.name, Tab.Home.label, Tab.Home.icon),
    Search(Tab.Search.name, Tab.Search.label, Tab.Search.icon),
    Library(Tab.Library.name, Tab.Library.label, Tab.Library.icon),
    Account(ACCOUNT, R.string.profile, R.drawable.artist),
    History(HISTORY, R.string.history, R.drawable.history),
    Settings(SETTINGS, R.string.settings, R.drawable.settings_outline);

    val ofAccount get() = ordinal >= DockHalf

    companion object {
        fun of(route: String?) = entries.find { it.route == route }
    }
}

private const val SETTINGS = "settings"
private const val OFFLINE_PLAYLISTS = "offline-playlists"
private const val ONLINE_SOURCES = "online-sources"
private const val ACCOUNT = "account"
private const val HISTORY = "listening-history"
private const val PLAYER = "player"
internal const val ACTION_OPEN_PLAYER = "app.zerodb.player.OPEN_PLAYER"
private const val OPEN_PLAYER_PENDING = "openPlayerPending"
private const val ARTIST = "artist"
private const val ARTIST_ROUTE = "$ARTIST/{name}"

@Composable
private fun PlayerShell(
    mode: ThemeMode,
    dark: Boolean,
    account: AccountViewModel,
    callbackNumber: Int,
    language: AppLanguage,
    reduceMotion: Boolean,
    miniWindow: Boolean,
    openPlayerRequested: Boolean,
    onPlayerRequestHandled: () -> Unit,
    onMiniWindow: (() -> Unit)?,
    backdrop: BackdropSettings,
    selectTheme: (ThemeMode) -> Unit,
    selectLanguage: (AppLanguage) -> Unit,
    setReduceMotion: (Boolean) -> Unit,
    setBackdrop: (BackdropSettings) -> Unit,
    setDockIconsOnly: (Boolean) -> Unit,
    setPlaylistInsertPosition: (PlaylistInsertPosition) -> Unit,
) {
    val nav = rememberNavController()
    var homeRoot by rememberSaveable { mutableIntStateOf(0) }
    var searchRoot by rememberSaveable { mutableIntStateOf(0) }
    var libraryRoot by rememberSaveable { mutableIntStateOf(0) }
    var accountRoot by rememberSaveable { mutableIntStateOf(0) }
    val selectDockTab: (Tab) -> Unit = { tab ->
        if (nav.currentDestination?.route == tab.name) {
            when (tab) {
                Tab.Home -> homeRoot++
                Tab.Search -> searchRoot++
                Tab.Library -> libraryRoot++
            }
        } else nav.selectTab(tab)
    }
    val openLibrary = { nav.selectTab(Tab.Library) }
    val reduced by rememberUpdatedState(LocalReduceMotion.current)
    LaunchedEffect(callbackNumber) {
        if (callbackNumber > 0) nav.navigate(ACCOUNT) { launchSingleTop = true }
    }
    val playback = rememberPlayback()
    val deck = rememberDeck(playback)
    var devicesOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openPlayerRequested, playback) {
        if (openPlayerRequested && playback != null) {
            if (deck != null) nav.navigate(PLAYER) { launchSingleTop = true }
            onPlayerRequestHandled()
        }
    }
    val canvas = MaterialTheme.colorScheme.background
    val currentUri = deck?.covers?.firstOrNull()
    val drawPlaybackBackdrop = rememberPlaybackBackdrop(currentUri, canvas)
    val primaryVeil = if (dark) .80f else .84f
    val playerColor = canvas.copy(alpha = if (dark) .55f else .62f)
    val playerVeil = Brush.verticalGradient(
        0f to playerColor,
        .52f to playerColor,
        1f to canvas.copy(alpha = .85f),
    )

    val entry by nav.currentBackStackEntryAsState()
    val dockItem = DockItem.of(entry?.destination?.route)
    val accountOpen = entry?.destination?.route == ACCOUNT
    val density = LocalDensity.current
    val accountKeyboard = accountOpen && WindowInsets.ime.getBottom(density) > 0
    val floating = dockItem != null && !miniWindow && !accountKeyboard
    val scene = rememberGraphicsLayer()
    val pageBackdrop = rememberGraphicsLayer()
    val routeBack = remember { RouteBack() }
    val goBack: () -> Unit = { routeBack.press(reduced) { nav.popBackStack() } }
    val anchor = remember { mutableStateOf(Rect.Zero) }
    var dockHeight by remember { mutableIntStateOf(0) }

    fun NavGraphBuilder.shellScreen(route: String, content: @Composable (NavBackStackEntry) -> Unit) {
        composable(route) { entry ->
            SettleRouteBack(routeBack)
            val sheetBackdrop = pageBackdrop.takeIf { backdrop.enabled }
            CompositionLocalProvider(
                // The queue belongs to the player of this phone.
                LocalPlayback provides playback.takeIf { deck !is RemoteDeck },
                LocalPageBackdrop provides pageBackdrop,
                LocalPlayerAnchor provides anchor,
                LocalDockInset provides if (DockItem.of(route) != null && !(route == ACCOUNT && accountKeyboard))
                    with(density) { dockHeight.toDp() } else 0.dp,
            ) {
                Box(routeBack(routeBack, sheetBackdrop).fillMaxSize()) {
                    PageStack(sheetBackdrop, chrome = { opened, body ->
                        PlayerChrome(route, account, primaryVeil, goBack, opened, body)
                    }) { content(entry) }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().recordScene(pageBackdrop, backdrop.enabled)) { drawPlaybackBackdrop() }
        NavHost(nav, Tab.Home.name, Modifier.fillMaxSize().clipToBounds().recordScene(scene, floating && backdrop.enabled),
            enterTransition = { if (reduced) EnterTransition.None else fadeIn(tween(Motion.enter, easing = Motion.easeOutQuad)) },
            exitTransition = {
                if (reduced || targetState.destination.route == PLAYER) ExitTransition.None
                else fadeOut(tween(Motion.pop, easing = Motion.easeOutQuad))
            },
            popEnterTransition = {
                if (reduced || initialState.destination.route == PLAYER) EnterTransition.None
                else if (routeBack.active) fadeIn(tween(PageBackMs), initialAlpha = .999f)
                else fadeIn(tween(Motion.enter, easing = Motion.easeOutQuad))
            },
            popExitTransition = {
                when {
                    reduced -> ExitTransition.None
                    routeBack.active -> fadeOut(tween(PageBackMs), targetAlpha = .999f)
                    else -> fadeOut(tween(Motion.pop, easing = Motion.easeOutQuad))
                }
            },
            predictivePopEnterTransition = {
                if (reduced || initialState.destination.route == PLAYER) EnterTransition.None
                else {
                    routeBack.follow()
                    fadeIn(tween(PageBackMs, easing = LinearEasing), initialAlpha = .999f)
                }
            },
            // The routes draw the movement themselves; the fades only keep both of them on screen.
            predictivePopExitTransition = {
                when {
                    reduced -> ExitTransition.None
                    initialState.destination.route == PLAYER -> fadeOut(tween(PlayerCloseMs), targetAlpha = .999f)
                    else -> fadeOut(tween(PageBackMs, easing = LinearEasing), targetAlpha = .999f)
                }
            }) {
            shellScreen(Tab.Home.name) {
                HomeScreen(playback, account.nickname, rootRequest = homeRoot,
                    openLibrary = openLibrary,
                    openPlaylists = openLibrary,
                    openAccount = { nav.navigate(ACCOUNT) { launchSingleTop = true } },
                    openHistory = { nav.navigate(HISTORY) { launchSingleTop = true } })
            }
            shellScreen(Tab.Search.name) {
                SearchScreen(playback, rootRequest = searchRoot) { setup ->
                    nav.navigate(if (setup == SourcePage.Online) ONLINE_SOURCES else SettingsPage.Sources.route)
                }
            }
            shellScreen(Tab.Library.name) {
                CollectionScreen(playback, rootRequest = libraryRoot,
                    openAccount = { nav.navigate(ACCOUNT) { launchSingleTop = true } },
                    openSearch = { nav.selectTab(Tab.Search) })
            }
            composable(PLAYER,
                enterTransition = {
                    if (reduced) EnterTransition.None else fadeIn(tween(PlayerOpenMs), initialAlpha = .999f)
                },
                popExitTransition = {
                    if (reduced) ExitTransition.None else fadeOut(tween(PlayerCloseMs), targetAlpha = .999f)
                }) {
                SettleRouteBack(routeBack)
                val expansion = playerExpansion(routeBack)
                Box(routeBack(routeBack, null).fillMaxSize().expandFromTrack(expansion, anchor, canvas)) {
                    drawPlaybackBackdrop()
                    Box(Modifier.fillMaxSize().background(playerVeil)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                        if (deck != null) {
                            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                                NowPlaying(deck, expansion, close = { nav.popBackStack() }, onMiniWindow = onMiniWindow,
                                    openDevices = { devicesOpen = true }) { artist ->
                                    nav.navigate("$ARTIST/${Uri.encode(artist)}") { launchSingleTop = true }
                                }
                            }
                        } else if (playback == null) {
                            Text(stringResource(R.string.connecting), Modifier.align(Alignment.Center))
                        } else LaunchedEffect(playback) {
                            nav.popBackStack()
                        }
                    }
                }
            }
            shellScreen(ARTIST_ROUTE) { entry ->
                if (playback != null) {
                    PlayerArtist(entry.arguments?.getString("name").orEmpty(), playback, goBack)
                }
            }
            shellScreen(SETTINGS) {
                SettingsOverview(dark, language) { page -> nav.navigate(page.route) { launchSingleTop = true } }
            }
            shellScreen(SettingsPage.Appearance.route) {
                Appearance(
                    mode = mode,
                    select = selectTheme,
                    language = language,
                    selectLanguage = selectLanguage,
                    reduceMotion = reduceMotion,
                    setReduceMotion = setReduceMotion,
                    backdrop = backdrop,
                    setBackdrop = setBackdrop,
                    setDockIconsOnly = setDockIconsOnly,
                )
            }
            shellScreen(SettingsPage.Sources.route) { SourceSettings() }
            shellScreen(SettingsPage.Playlists.route) { PlaylistSettings(setPlaylistInsertPosition) }
            shellScreen(ONLINE_SOURCES) { SourceSettings(SourcePage.Online) }
            shellScreen(SettingsPage.Storage.route) {
                StorageSettings {
                    nav.navigate(OFFLINE_PLAYLISTS) { launchSingleTop = true }
                }
            }
            shellScreen(OFFLINE_PLAYLISTS) {
                CollectionScreen(playback, offlineOnly = true,
                    openAccount = { nav.navigate(ACCOUNT) { launchSingleTop = true } },
                    openSearch = { nav.selectTab(Tab.Search) })
            }
            shellScreen(SettingsPage.ListenBrainz.route) { ListenBrainzSettings() }
            shellScreen(SettingsPage.About.route) { AboutSection() }
            shellScreen(ACCOUNT) { AccountScreen(account, playback, accountRoot) }
            shellScreen(HISTORY) {
                val device by deviceLibraryStore().state.collectAsStateWithLifecycle()
                Column(Modifier.fillMaxSize()) {
                    CloudShelf(Shelf.History, device.library, playback, selectPlaylist = {}, openAlbum = {})
                }
            }
        }
        // The dock keeps its choice while it fades out over a page without it.
        val previousItem = remember { mutableStateOf(DockItem.Home) }
        if (dockItem != null) SideEffect { previousItem.value = dockItem }
        androidx.compose.animation.AnimatedVisibility(
            visible = floating,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reduced) EnterTransition.None else fadeIn(tween(65, delayMillis = PlayerCloseMs - 65)),
            exit = if (reduced) ExitTransition.None else fadeOut(tween(70)),
        ) {
            CompositionLocalProvider(LocalPlayerAnchor provides anchor) {
                FloatingDock(
                    dockItem ?: previousItem.value,
                    { item ->
                        when {
                            !item.ofAccount -> selectDockTab(Tab.valueOf(item.route))
                            item == DockItem.Account && dockItem == item -> accountRoot++
                            else -> nav.selectAccountPage(item.route)
                        }
                    },
                    account, deck, scene, pageBackdrop,
                    modifier = Modifier.onSizeChanged { dockHeight = it.height },
                    openDevices = { devicesOpen = true },
                    open = { nav.navigate(PLAYER) { launchSingleTop = true } },
                )
            }
        }
        TransferNotice()
        if (devicesOpen && !miniWindow) {
            DevicesSheet(openAccount = { nav.navigate(ACCOUNT) { launchSingleTop = true } }) { devicesOpen = false }
        }
        if (miniWindow) {
            Surface(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxSize().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Cover(deck?.track?.uri, Modifier.fillMaxHeight().aspectRatio(1f), coverUris = deck?.covers.orEmpty())
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(deck?.track?.title.orEmpty(), maxLines = 2, style = Type.body)
                        Text(deck?.track?.artist.orEmpty(), maxLines = 1, style = Type.cap)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerChrome(
    route: String,
    account: AccountViewModel,
    veil: Float,
    goBack: () -> Unit,
    opened: Boolean,
    content: @Composable () -> Unit,
) {
    val headingRes = when (route) {
        SETTINGS -> R.string.settings
        ONLINE_SOURCES -> R.string.sources
        OFFLINE_PLAYLISTS -> R.string.playlists
        ACCOUNT -> R.string.profile
        HISTORY -> R.string.listening_history
        ARTIST_ROUTE -> R.string.artists
        else -> SettingsPage.entries.find { it.route == route }?.title ?: R.string.app_name
    }
    val nested = headingRes != R.string.app_name
    val colors = MaterialTheme.colorScheme
    val canvasVeil = colors.background.copy(alpha = veil)
    val bottomInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val tab = Tab.entries.find { it.name == route }
    val onDock = DockItem.of(route) != null
    // An opened page picks its header after the first frame; until then the tab title must not flash.
    var detailHeader by remember(route) {
        mutableStateOf(if (opened) DetailHeaderMode.EdgeToEdge else DetailHeaderMode.Standard)
    }
    val showDetailHeader: (DetailHeaderMode) -> Unit = remember(route) { { detailHeader = it } }
    val headerControls = rememberHeaderControls()
    val headerScene = rememberGraphicsLayer()
    val edgeToEdgeDetail = detailHeader == DetailHeaderMode.EdgeToEdge
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = colors.onBackground,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            if (!edgeToEdgeDetail) HeaderGlass(headerScene, LocalPageBackdrop.current, canvasVeil) {
                Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top
                ))) {
                    if (detailHeader == DetailHeaderMode.Standard) {
                        if (nested) ScreenHeader(
                            stringResource(headingRes),
                            leading = { if (!onDock) BackButton(close = goBack) },
                            trailing = { if (route == ACCOUNT && account.signedIn) LogoutButton(account) },
                        ) else TabHeader(stringResource(tab?.label ?: headingRes))
                    }
                    headerControls.forEach { it() }
                }
            }
        },
        bottomBar = {
            if (nested && !onDock && !edgeToEdgeDetail) {
                Spacer(Modifier.fillMaxWidth().background(canvasVeil).windowInsetsBottomHeight(bottomInsets))
            }
        },
    ) { padding ->
        val headerInset = padding.calculateTopPadding()
        Box(Modifier.fillMaxSize()
            .padding(bottom = padding.calculateBottomPadding())
            .recordScene(headerScene, !edgeToEdgeDetail && LocalBackdropSettings.current.enabled)
            .background(canvasVeil)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .consumeWindowInsets(padding)) {
            CompositionLocalProvider(LocalDetailHeader provides showDetailHeader) {
                ProvideHeader(headerControls, headerInset, content)
            }
        }
    }
}

private fun NavHostController.selectTab(tab: Tab) {
    if (currentDestination?.route == HISTORY || currentDestination?.route == SETTINGS) popBackStack()
    if (currentDestination?.route == ACCOUNT) popBackStack()
    if (currentDestination?.route == tab.name) return
    navigate(tab.name) {
        popUpTo(Tab.Home.name) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/** The history and the settings lie on the account page, never on each other. */
private fun NavHostController.selectAccountPage(route: String) {
    if (currentDestination?.route == route) return
    if (currentDestination?.route == HISTORY || currentDestination?.route == SETTINGS) popBackStack()
    if (currentDestination?.route != route) navigate(route) { launchSingleTop = true }
}
