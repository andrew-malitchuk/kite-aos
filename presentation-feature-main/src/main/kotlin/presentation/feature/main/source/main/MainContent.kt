package presentation.feature.main.source.main

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import domain.core.source.model.DockPositionModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import presentation.core.platform.source.service.MotionService
import presentation.core.styling.core.FormFactor
import presentation.core.styling.core.LocalFormFactor
import presentation.core.styling.core.Theme
import presentation.core.ui.source.kit.atom.container.SafeContainer
import presentation.core.ui.source.kit.atom.icon.IcLogo48
import presentation.core.ui.source.kit.atom.icon.IcOpen24
import presentation.core.ui.source.kit.atom.shape.SquircleShape
import presentation.core.ui.source.kit.atom.shimmer.ShimmerImage
import presentation.core.ui.source.kit.atom.snackbar.StackedSnakbarHostState
import presentation.core.ui.source.kit.atom.snackbar.rememberStackedSnackbarHostState
import presentation.feature.main.core.components.SideBar
import presentation.feature.main.source.drawer.ControlAction
import presentation.feature.main.source.drawer.ControlDrawer
import presentation.feature.main.source.screensaver.DarkOverlay
import presentation.feature.main.source.screensaver.ScreensaverOverlay
import presentation.feature.main.source.webview.EngineCommand
import presentation.feature.main.source.webview.KioskWebView
import presentation.feature.main.source.webview.rememberKioskEngineState
import kotlin.math.roundToInt

/**
 * The internal layout implementation for the Main screen.
 *
 * It orchestrates the [KioskWebView], the motion-activated FAB, and the [SideBar] drawer.
 * It also handles immersive mode management and motion detection service lifecycle.
 *
 * @param state The current [MainState].
 * @param onIntent Callback to dispatch [MainIntent] to the ViewModel. Supported actions include:
 *   [MainIntent.OnLoadIntent] for initial data loading,
 *   [MainIntent.OnSettingsClickAction] for navigating to settings,
 *   and [MainIntent.OnOpenApplicationIntent] for launching an external application.
 * @param snackbarHostState State for the Design System's snackbar.
 * @param openDrawerTrigger Incremented to raise the control drawer from outside the composition.
 * @param engineCommands Queue of one-shot instructions for the mounted kiosk engine, executed in
 *   the order they were dispatched.
 * @param onUserInteraction Reports deliberate user input, resetting the inactivity countdown.
 * @see MainScreen
 * @see MainViewModel
 * @see <a href="https://www.figma.com/design/STUB_REPLACE_ME">Figma</a>
 * @since 0.0.1
 */
@Composable
internal fun MainContent(
    state: MainState,
    onIntent: (MainIntent) -> Unit = {},
    snackbarHostState: StackedSnakbarHostState = rememberStackedSnackbarHostState(),
    openDrawerTrigger: Int = 0,
    engineCommands: ReceiveChannel<EngineCommand> = remember { Channel() },
    onUserInteraction: () -> Unit = {},
) {
    val context = LocalContext.current
    val isTv = LocalFormFactor.current == FormFactor.TV

    var isOpened by remember { mutableStateOf(false) }

    // TV: the touchless key combo (via RemoteCommandBus -> OpenDrawerEffect) raises this
    // trigger to open the control drawer, since there is no FAB to tap.
    LaunchedEffect(openDrawerTrigger) {
        if (openDrawerTrigger > 0) isOpened = true
    }

    // TV: BACK closes the open drawer (there is no scrim to tap). Enabled only while the
    // drawer is open so it takes priority over the global kiosk back-blocker; mobile is
    // unchanged (dismiss stays via the scrim tap).
    BackHandler(enabled = isTv && isOpened) {
        isOpened = false
    }

    val isBottom = state.dockPosition?.position == DockPositionModel.Position.Up

    val webViewState = rememberKioskEngineState()

    // Debounce the loading-hidden transition to suppress flicker caused by rapid
    // onPageStart / onPageStop cycles during auth redirects (especially GeckoView).
    var isPageLoading by remember { mutableStateOf(true) }
    LaunchedEffect(webViewState.isLoading) {
        if (webViewState.isLoading) {
            isPageLoading = true
        } else {
            delay(400)
            isPageLoading = false
        }
    }

    LaunchedEffect(Unit) {
        onIntent(MainIntent.OnLoadIntent)
    }

    LaunchedEffect(state.isMoveDetectorEnabled, state.isStreamingEnabled) {
        if (state.isMoveDetectorEnabled || state.isStreamingEnabled) {
            startSelectedService(context)
        } else {
            stopSelectedService(context)
        }
    }

    LaunchedEffect(state.dashboardUrls) {
        state.dashboardUrls?.let {
            webViewState.url = it.dashboardUrl
            webViewState.whitelist = listOf(it.whitelistUrl)
            webViewState.trustAllSsl = it.trustAllSsl
        }
    }

    // Drains the queue in dispatch order, so every command runs: repeating an action (two reloads,
    // navigating twice to the same URL) acts twice, and RESUME followed by RELOAD after an outage
    // resumes the paused page before reloading it instead of reloading a page that stays paused.
    // The effect outlives recompositions, so it reads the home URL through rememberUpdatedState.
    val homeUrl by rememberUpdatedState(state.dashboardUrls?.dashboardUrl)
    LaunchedEffect(engineCommands) {
        for (command in engineCommands) {
            when (command.action) {
                EngineCommand.Action.RELOAD -> webViewState.reload()
                EngineCommand.Action.CLEAR_CACHE -> webViewState.clearCache()
                EngineCommand.Action.PAUSE -> webViewState.pause()
                EngineCommand.Action.RESUME -> webViewState.resume()
                // Assigning `url` rather than calling reload() is the difference that matters for both
                // navigation actions — the whole point is to discard the page currently shown.
                EngineCommand.Action.NAVIGATE_HOME ->
                    homeUrl?.let { home -> webViewState.url = home }

                EngineCommand.Action.NAVIGATE ->
                    command.value.takeIf { it.isNotEmpty() }?.let { url -> webViewState.url = url }

                EngineCommand.Action.BACK -> webViewState.goBack()
                EngineCommand.Action.FORWARD -> webViewState.goForward()
                EngineCommand.Action.EVALUATE_JS -> webViewState.evaluateJs(command.value)
            }
        }
    }

    // Feed page-load failures to the connection monitor via the ViewModel.
    LaunchedEffect(webViewState.isError) {
        if (webViewState.isError) onIntent(MainIntent.OnPageErrorIntent)
    }

    // Publish the URL to MQTT whenever the WebView finishes loading a new page.
    LaunchedEffect(webViewState.currentUrl) {
        if (webViewState.currentUrl.isNotEmpty()) {
            onIntent(MainIntent.OnPageLoadedIntent(webViewState.currentUrl))
        }
    }

    val activity = LocalActivity.current
    val window = (activity)?.window

    if (window != null) {
        // Manage system UI visibility for an immersive kiosk experience.
        val controller =
            remember(window) {
                WindowCompat.getInsetsController(window, window.decorView)
            }

        LaunchedEffect(Unit) {
            // Hide both status bar and navigation bar to maximize screen real estate.
            controller.hide(WindowInsetsCompat.Type.systemBars())
            // Configure the system to show bars temporarily when the user swipes from edges.
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // Re-apply immersive mode when returning from an external app (auto-return behaviour).
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    SafeContainer(
        modifier =
        Modifier
            .fillMaxSize(),
        snackbarHostState = snackbarHostState,
    ) {
        SideBar(
            modifier =
            Modifier
                .fillMaxSize(),
            isBottom = isBottom,
            isDrawerOpen = isOpened,
            onDismiss = {
                isOpened = false
            },
            drawer = {
                val sideModifier =
                    Modifier.then(
                        when (isBottom) {
                            true -> Modifier.fillMaxWidth()
                            false -> Modifier.fillMaxSize()
                        },
                    )

                Box(
                    modifier =
                    Modifier
                        .then(sideModifier),
                ) {
                    ControlDrawer(
                        isBottom = isBottom,
                        applications = state.chosenApps,
                        canGoBack = webViewState.canGoBack,
                        canGoForward = webViewState.canGoForward,
                        requestInitialFocus = isTv && isOpened,
                    ) { action ->
                        when (action) {
                            ControlAction.OnReloadAction -> {
                                isOpened = false
                                webViewState.reload()
                            }

                            ControlAction.OnSettingAction -> onIntent(MainIntent.OnSettingsClickAction)
                            ControlAction.OnBackAction -> {
                                isOpened = false
                                webViewState.goBack()
                            }

                            ControlAction.OnForwardAction -> {
                                isOpened = false
                                webViewState.goForward()
                            }

                            is ControlAction.OnApplicationAction -> {
                                isOpened = false
                                onIntent(MainIntent.OnOpenApplicationIntent(action.packageName))
                            }
                        }
                    }
                }
            },
            content = {
                Box(
                    modifier =
                    Modifier
                        .fillMaxSize(),
                ) {
                    Box(
                        modifier =
                        Modifier
                            .fillMaxSize()
                            .alpha(if (isPageLoading) 0f else 1f),
                    ) {
                        KioskWebView(
                            modifier =
                            Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            // Initial pass + never consuming: this observes the
                                            // touch on its way down and lets it through untouched,
                                            // so the dashboard still receives every gesture. A
                                            // normal gesture detector here would swallow them.
                                            awaitPointerEvent(PointerEventPass.Initial)
                                            onUserInteraction()
                                        }
                                    }
                                },
                            state = webViewState,
                            engineType = state.webEngine,
                        )

                        // Track the drag offset of the FAB to allow user repositioning.
                        var fabOffset by rememberSaveable(stateSaver = IntOffsetSaver) {
                            mutableStateOf(
                                IntOffset.Zero,
                            )
                        }

                        AnimatedVisibility(
                            // No FAB on TV — the drawer opens via the remote key combo.
                            visible = state.isFabVisible && !isTv,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier =
                            Modifier
                                .align(
                                    when (isBottom) {
                                        true -> Alignment.BottomEnd
                                        false -> Alignment.CenterStart
                                    },
                                )
                                .offset { fabOffset }
                                .padding(Theme.spacing.sizeL),
                        ) {
                            FloatingActionButton(
                                shape = SquircleShape(Theme.size.sizeXL),
                                onClick = {
                                    isOpened = true
                                },
                                containerColor = Theme.color.canvas,
                                modifier =
                                Modifier
                                    .pointerInput(Unit) {
                                        // Handle drag gestures to move the FAB across the screen.
                                        detectDragGestures { change, dragAmount ->
                                            change.consume()
                                            fabOffset +=
                                                IntOffset(
                                                    dragAmount.x.roundToInt(),
                                                    dragAmount.y.roundToInt(),
                                                )
                                        }
                                    },
                            ) {
                                Icon(
                                    imageVector = IcOpen24,
                                    contentDescription = "main_fab",
                                    tint = Theme.color.inkMain,
                                )
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = isPageLoading,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.Center),
                    ) {
                        ShimmerImage(
                            modifier = Modifier.size(256.dp),
                            imageVector = IcLogo48,
                        )
                    }
                }
            },
        )

        ScreensaverOverlay(
            isVisible = state.isScreensaverVisible,
            source = state.screensaverSource,
            folderUri = state.screensaverFolderUri,
            slideIntervalSeconds = state.screensaverSlideInterval,
            showClock = state.screensaverShowClock,
        )

        DarkOverlay(isVisible = state.isDarkOverlayVisible)
    }
}

/**
 * Starts the [MotionService] as a foreground service for camera-based motion detection.
 *
 * @param context The Android [Context] used to start the service.
 * @since 0.0.1
 */
private fun startSelectedService(context: Context) {
    val intent = Intent(context, MotionService::class.java)
    try {
        ContextCompat.startForegroundService(context, intent)
    } catch (e: Exception) {
        Toast.makeText(context, "SWW", Toast.LENGTH_LONG).show()
    }
}

/**
 * Stops the [MotionService] foreground service.
 *
 * @param context The Android [Context] used to stop the service.
 * @since 0.0.1
 */
private fun stopSelectedService(context: Context) {
    val intent = Intent(context, MotionService::class.java)
    context.stopService(intent)
}

/**
 * Custom [Saver] for [IntOffset] to persist the FAB drag position across configuration changes.
 */
private val IntOffsetSaver =
    Saver<IntOffset, Pair<Int, Int>>(
        save = { it.x to it.y },
        restore = { IntOffset(it.first, it.second) },
    )
