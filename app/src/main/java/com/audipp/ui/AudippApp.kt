package com.audipp.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import com.audipp.data.local.Artwork
import com.audipp.domain.model.VariantId
import com.audipp.ui.nowplaying.NowPlayingScreen
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.audipp.R
import com.audipp.domain.model.ThemeMode
import com.audipp.ui.audio.UpnpScreen
import com.audipp.ui.home.HomeScreen
import com.audipp.ui.home.LocalMusic
import com.audipp.ui.library.LibraryActions
import com.audipp.ui.library.LibraryScreen
import com.audipp.ui.library.LibraryUi
import com.audipp.ui.library.SourceScreen
import com.audipp.ui.library.libraryNotice
import com.audipp.ui.navigation.FolderRegistration
import com.audipp.ui.navigation.HomeSources
import com.audipp.playback.OutputConfirmationRequest
import com.audipp.ui.navigation.NavigationPlaybackBar
import com.audipp.ui.navigation.NavigationPlaybackState
import com.audipp.ui.navigation.PlaybackControl
import com.audipp.ui.navigation.RecentPlays
import com.audipp.ui.settings.DataHandlingContent
import com.audipp.ui.settings.DataTransferContent
import com.audipp.ui.settings.HelpContent
import com.audipp.ui.settings.LicensesScreen
import com.audipp.ui.settings.SettingsContent
import com.audipp.ui.settings.ThemeSettingsScreen
import com.audipp.ui.settings.ThemeSettingsState
import com.audipp.ui.theme.AudippSpacing

internal enum class NavigationTab(@param:StringRes val label: Int) {
    HOME(R.string.home), LIBRARY(R.string.navigation_library), SEARCH(R.string.navigation_search),
    VISUALIZER(R.string.navigation_visualizer),
}

internal enum class NavigationPage(@param:StringRes val label: Int) {
    SETTINGS(R.string.settings), APPEARANCE(R.string.appearance), UPNP(R.string.upnp_output),
    HELP(R.string.settings_help), DATA_HANDLING(R.string.settings_data_handling),
    LICENSES(R.string.settings_licenses), DATA_TRANSFER(R.string.data_transfer),
    QUEUE(R.string.navigation_queue), SOURCE(R.string.source_manage),
}

/** Full-screen layers over the tab and page being viewed; closing them returns to that screen. */
internal enum class NowPlayingLayer { PLAYER, QUEUE }

internal data class NavigationDestination(
    val tab: NavigationTab,
    val page: NavigationPage?,
    val nowPlaying: NowPlayingLayer? = null,
) {
    fun select(tab: NavigationTab) = NavigationDestination(tab, null)

    fun openNowPlaying() = copy(nowPlaying = NowPlayingLayer.PLAYER)

    fun back(): NavigationDestination? = when {
        nowPlaying == NowPlayingLayer.QUEUE -> copy(nowPlaying = NowPlayingLayer.PLAYER)
        nowPlaying == NowPlayingLayer.PLAYER -> copy(nowPlaying = null)
        else -> when (page) {
            NavigationPage.APPEARANCE, NavigationPage.UPNP, NavigationPage.HELP,
            NavigationPage.DATA_HANDLING, NavigationPage.LICENSES, NavigationPage.DATA_TRANSFER ->
                copy(page = NavigationPage.SETTINGS)
            NavigationPage.SETTINGS, NavigationPage.QUEUE, NavigationPage.SOURCE -> copy(page = null)
            null -> if (tab != NavigationTab.HOME) select(NavigationTab.HOME) else null
        }
    }
}

@Composable
internal fun AudippApp(
    androidVersion: String,
    themeState: ThemeSettingsState,
    sources: HomeSources,
    playback: NavigationPlaybackState,
    recentPlays: RecentPlays,
    registration: FolderRegistration,
    onAddMusic: () -> Unit,
    onRetryScan: (String) -> Unit,
    onCancelScan: () -> Unit,
    onRetryHistory: () -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onRetryTheme: () -> Unit,
    onRetrySources: () -> Unit,
    onRetryPlayback: () -> Unit,
    onTogglePlayback: (PlaybackControl) -> Unit,
    onConfirmOutput: (OutputConfirmationRequest) -> Unit,
    onSeek: (Long) -> Unit,
    loadArtwork: suspend (VariantId, Int) -> Artwork,
    openNowPlaying: Boolean,
    onOpenNowPlayingHandled: () -> Unit,
    library: LibraryUi = LibraryUi(),
    libraryActions: LibraryActions = object : LibraryActions {},
) {
    var tab by rememberSaveable { mutableStateOf(NavigationTab.HOME) }
    var page by rememberSaveable { mutableStateOf<NavigationPage?>(null) }
    var nowPlaying by rememberSaveable { mutableStateOf<NowPlayingLayer?>(null) }
    val destination = NavigationDestination(tab, page, nowPlaying)
    val screenState = rememberSaveableStateHolder()
    val previous = destination.back()
    fun navigate(next: NavigationDestination) {
        tab = next.tab
        page = next.page
        nowPlaying = next.nowPlaying
    }
    val onTab: (NavigationTab) -> Unit = { navigate(destination.select(it)) }
    val currentPage = page
    BackHandler(enabled = previous != null) { previous?.let(::navigate) }

    // A notification opens Now Playing, or Home when nothing is playing. Wait until the service answers.
    LaunchedEffect(openNowPlaying, playback) {
        if (!openNowPlaying || playback == NavigationPlaybackState.Connecting) return@LaunchedEffect
        navigate(
            if (playback is NavigationPlaybackState.Current) destination.openNowPlaying()
            else NavigationDestination(NavigationTab.HOME, null),
        )
        onOpenNowPlayingHandled()
    }
    // A song the service accepted from the library opens Now Playing once, also across recreation.
    var openedEntry by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(library.acceptedEntry) {
        val accepted = library.acceptedEntry?.value ?: return@LaunchedEffect
        if (accepted == openedEntry) return@LaunchedEffect
        openedEntry = accepted
        nowPlaying = NowPlayingLayer.PLAYER
    }
    val actions = object : LibraryActions by libraryActions {
        override fun addMusic() = onAddMusic()
        override fun manageSources() = navigate(NavigationDestination(NavigationTab.LIBRARY, NavigationPage.SOURCE))
        override fun retrySources() = onRetrySources()
        override fun retryScan(rootId: String) = onRetryScan(rootId)
        override fun cancelScan() = onCancelScan()
    }
    // Closing Now Playing hands focus back to the mini player that opened it.
    val miniFocus = remember { FocusRequester() }
    var wasNowPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(nowPlaying) {
        if (nowPlaying == null && wasNowPlaying && playback is NavigationPlaybackState.Current) {
            miniFocus.requestFocus()
        }
        wasNowPlaying = nowPlaying != null
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.safeDrawingPadding()) {
            if (nowPlaying == NowPlayingLayer.PLAYER) {
                NowPlayingScreen(
                    playback, loadArtwork,
                    onBack = { nowPlaying = null },
                    onQueue = { nowPlaying = NowPlayingLayer.QUEUE },
                    onTogglePlayback, onSeek, onConfirmOutput, onRetryPlayback,
                )
                return@BoxWithConstraints
            }
            if (nowPlaying == NowPlayingLayer.QUEUE) {
                Column(Modifier.fillMaxSize()) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        FlowRow(Modifier.fillMaxWidth().padding(horizontal = AudippSpacing.small)) {
                            TextButton(onClick = { nowPlaying = NowPlayingLayer.PLAYER }) { Text(stringResource(R.string.back)) }
                        }
                    }
                    ScreenColumn {
                        Text(
                            stringResource(R.string.navigation_queue),
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.headlineLarge,
                        )
                        QueueContent(playback)
                    }
                }
                return@BoxWithConstraints
            }
            val useRail = maxWidth >= 600.dp
            Column(Modifier.fillMaxSize()) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = AudippSpacing.small),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (currentPage != null && previous != null) {
                            TextButton(onClick = { navigate(previous) }) { Text(stringResource(R.string.back)) }
                        }
                        TextButton(onClick = { page = NavigationPage.QUEUE }) {
                            Text(stringResource(R.string.navigation_queue))
                        }
                        TextButton(onClick = { page = NavigationPage.SETTINGS }) {
                            Text(stringResource(R.string.settings))
                        }
                    }
                }
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (useRail) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(
                                Modifier.width(112.dp).verticalScroll(rememberScrollState()).selectableGroup(),
                            ) {
                                NavigationTab.entries.forEach {
                                    NavigationItem(it, tab == it && currentPage == null, onTab, Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                        screenState.SaveableStateProvider(currentPage?.name ?: tab.name) {
                            if (currentPage == NavigationPage.UPNP) {
                                UpnpScreen()
                            } else if (currentPage == NavigationPage.LICENSES) {
                                LicensesScreen()
                            } else if (currentPage == null && tab == NavigationTab.LIBRARY) {
                                LibraryScreen(library, libraryNotice(sources, registration, library.lastScan), actions, loadArtwork)
                            } else {
                                ScreenColumn {
                                    if (currentPage != NavigationPage.APPEARANCE) {
                                        Text(
                                            stringResource(currentPage?.label ?: tab.label),
                                            modifier = Modifier.semantics { heading() },
                                            style = MaterialTheme.typography.headlineLarge,
                                        )
                                    }
                                    when (currentPage) {
                                        NavigationPage.SETTINGS -> SettingsContent(androidVersion) { page = it }
                                        NavigationPage.APPEARANCE -> ThemeSettingsScreen(themeState, onTheme, onRetryTheme)
                                        NavigationPage.HELP -> HelpContent()
                                        NavigationPage.DATA_HANDLING -> DataHandlingContent()
                                        NavigationPage.DATA_TRANSFER -> DataTransferContent()
                                        NavigationPage.QUEUE -> QueueContent(playback)
                                        NavigationPage.SOURCE -> SourceScreen(
                                            sources, registration, library.lastScan,
                                            onAddMusic, onRetrySources, onRetryScan, onCancelScan,
                                        )
                                        NavigationPage.UPNP, NavigationPage.LICENSES -> Unit
                                        null -> when (tab) {
                                            NavigationTab.HOME, NavigationTab.LIBRARY -> {
                                                LocalMusic(sources, registration, onAddMusic, onRetrySources, onRetryScan, onCancelScan)
                                                HomeScreen(recentPlays, playback, onRetryHistory, onRetryPlayback)
                                            }
                                            NavigationTab.SEARCH -> {
                                                var query by rememberSaveable { mutableStateOf("") }
                                                OutlinedTextField(
                                                    value = query,
                                                    onValueChange = { query = it },
                                                    label = { Text(stringResource(R.string.navigation_search_query)) },
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                                if (sources is HomeSources.Ready && sources.summary.registered == 0L) {
                                                    LocalMusic(sources, registration, onAddMusic, onRetrySources, onRetryScan, onCancelScan)
                                                }
                                                Text(stringResource(R.string.navigation_search_unavailable))
                                            }
                                            NavigationTab.VISUALIZER ->
                                                Text(stringResource(R.string.navigation_visualizer_unavailable))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (playback is NavigationPlaybackState.Current) {
                    NavigationPlaybackBar(
                        playback, loadArtwork,
                        onExpand = { nowPlaying = NowPlayingLayer.PLAYER },
                        onTogglePlayback, onConfirmOutput, miniFocus,
                    )
                }
                if (!useRail) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
                            NavigationTab.entries.forEach {
                                NavigationItem(it, tab == it && currentPage == null, onTab, Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueContent(playback: NavigationPlaybackState) {
    when (playback) {
        NavigationPlaybackState.Idle, is NavigationPlaybackState.QueueIdle ->
            Text(stringResource(R.string.navigation_queue_empty))
        is NavigationPlaybackState.Current -> {
            Text(stringResource(R.string.navigation_queue_current), style = MaterialTheme.typography.titleLarge)
            Text(playback.title ?: stringResource(R.string.playback_unknown_title))
        }
        else -> Text(stringResource(R.string.navigation_queue_unavailable))
    }
}

@Composable
private fun NavigationItem(tab: NavigationTab, selected: Boolean, onTab: (NavigationTab) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.selectable(selected, role = Role.Tab, onClick = { onTab(tab) }),
        color = if (selected) colors.primary else colors.surfaceContainer,
        contentColor = if (selected) colors.onPrimary else colors.onSurface,
    ) {
        Box(
            modifier = Modifier.heightIn(min = AudippSpacing.minimumTouchTarget).padding(AudippSpacing.extraSmall),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(tab.label),
                style = MaterialTheme.typography.labelSmall.copy(lineBreak = LineBreak.Paragraph, hyphens = Hyphens.Auto),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .widthIn(max = AudippSpacing.contentMaxWidth)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AudippSpacing.extraLarge, vertical = AudippSpacing.screenVertical),
        verticalArrangement = Arrangement.spacedBy(AudippSpacing.large),
        content = content,
    )
}
