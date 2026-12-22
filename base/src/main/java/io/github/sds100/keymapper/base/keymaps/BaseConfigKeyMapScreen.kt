package io.github.sds100.keymapper.base.keymaps

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_EXPANDED_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_MEDIUM_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_EXPANDED_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_MEDIUM_LOWER_BOUND
import io.github.sds100.keymapper.base.R
import io.github.sds100.keymapper.base.compose.KeyMapperTheme
import io.github.sds100.keymapper.base.utils.ui.compose.openUriSafe
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BaseConfigKeyMapScreen(
    modifier: Modifier = Modifier,
    state: ConfigKeyMapScreenState,
    onEditNameClick: () -> Unit = {},
    onConfirmNameClick: (String) -> Unit = {},
    onCancelEditNameClick: () -> Unit = {},
    onKeyMapEnabledChange: (Boolean) -> Unit = {},
    onUndoClick: () -> Unit = {},
    onRedoClick: () -> Unit = {},
    triggerScreen: @Composable () -> Unit,
    actionsScreen: @Composable () -> Unit,
    constraintsScreen: @Composable () -> Unit,
    optionsScreen: @Composable () -> Unit,
    onBackClick: () -> Unit = {},
    snackbarHostState: SnackbarHostState = SnackbarHostState(),
) {
    val scope = rememberCoroutineScope()

    // Store the name here while the user is typing instead of sending it to the view model state
    // because that would mean each character pushes on a new state for undo/redo.
    var nameDraft by remember { mutableStateOf(TextFieldValue(state.name)) }

    // Reset the draft whenever the saved name changes (e.g. undo/redo) or editing starts/stops.
    LaunchedEffect(state.name, state.isEditingName) {
        // Show the start of the name when not editing, and put the cursor at the end when editing.
        val cursor = if (state.isEditingName) state.name.length else 0
        nameDraft = TextFieldValue(state.name, selection = TextRange(cursor))
    }

    val triggerHelpUrl = stringResource(R.string.url_trigger_guide)
    val actionsHelpUrl = stringResource(R.string.url_action_guide)
    val constraintsHelpUrl = stringResource(R.string.url_constraints_guide)
    val optionsHelpUrl = stringResource(R.string.url_trigger_options_guide)

    // Back cancels editing the name instead of leaving the screen.
    val onBack = if (state.isEditingName) {
        onCancelEditNameClick
    } else {
        onBackClick
    }

    BackHandler(onBack = onBack)

    Scaffold(
        modifier.displayCutoutPadding(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            ConfigKeyMapAppBar(
                name = nameDraft,
                onNameChange = { nameDraft = it },
                isEditingName = state.isEditingName,
                onEditNameClick = onEditNameClick,
                onConfirmNameClick = { onConfirmNameClick(nameDraft.text) },
                isKeyMapEnabled = state.isEnabled,
                onKeyMapEnabledChange = onKeyMapEnabledChange,
                canUndo = state.undoRedo.canUndo,
                canRedo = state.undoRedo.canRedo,
                onUndoClick = onUndoClick,
                onRedoClick = onRedoClick,
                onBackClick = onBack,
            )
        },
    ) { innerPadding ->
        // Use the window size class rather than the available space because showing the
        // keyboard shrinks the available space. That would change the tabs and dismiss any
        // open dialog in the screens.
        val windowSizeClass = currentWindowAdaptiveInfoV2().windowSizeClass
        val tabs = determineTabs(windowSizeClass)
        val isVerticalTwoScreen =
            !windowSizeClass.isWidthAtLeastBreakpoint(WIDTH_DP_EXPANDED_LOWER_BOUND)
        val pagerState = rememberPagerState(pageCount = { tabs.size }, initialPage = 0)

        Column(
            Modifier
                .padding(innerPadding)
                .fillMaxSize(),
        ) {
            if (tabs.size > 1) {
                @Composable
                fun Tabs() {
                    for ((index, tab) in tabs.withIndex()) {
                        val tabModifier = if (tab == ConfigKeyMapTab.ACTIONS) {
                            val defaultBackgroundColor = MaterialTheme.colorScheme.surface
                            val pulseBackgroundColor =
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                            val animatedBackgroundColor =
                                remember { Animatable(defaultBackgroundColor) }

                            var finishedAnimation by rememberSaveable { mutableStateOf(false) }

                            LaunchedEffect(state.showActionPulse) {
                                var startedAnimation = false

                                repeat(10) {
                                    // Check at the start of each repeat so that it is
                                    // a smooth animation to the old position when it stops.
                                    val isActionsTabSelected = pagerState.targetPage == index

                                    if (!state.showActionPulse ||
                                        finishedAnimation ||
                                        isActionsTabSelected
                                    ) {
                                        return@repeat
                                    }

                                    startedAnimation = true

                                    animatedBackgroundColor.animateTo(
                                        pulseBackgroundColor,
                                        tween(700),
                                    )

                                    animatedBackgroundColor.animateTo(
                                        defaultBackgroundColor,
                                        tween(700),
                                    )
                                }

                                if (startedAnimation) {
                                    finishedAnimation = true
                                }
                            }

                            Modifier.background(
                                color = animatedBackgroundColor.value,
                                shape = RoundedCornerShape(8.dp),
                            )
                        } else {
                            Modifier
                        }

                        Tab(
                            modifier = tabModifier,
                            selected = pagerState.targetPage == index,
                            text = {
                                Text(
                                    text = getTabTitle(tab),
                                    maxLines = 1,
                                )
                            },
                            onClick = {
                                scope.launch {
                                    pagerState.animateScrollToPage(
                                        tabs.indexOf(tab),
                                    )
                                }
                            },
                        )
                    }
                }

                if (tabs.size == 2) {
                    // If only two tabs are showing then center them
                    PrimaryScrollableTabRow(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(IntrinsicSize.Max),
                        edgePadding = 0.dp,
                        selectedTabIndex = pagerState.targetPage,
                        divider = {},
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Tabs()
                    }
                } else {
                    PrimaryScrollableTabRow(
                        selectedTabIndex = pagerState.targetPage,
                        divider = {},
                        edgePadding = 16.dp,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Tabs()
                    }
                }
            }

            HorizontalPager(
                modifier = Modifier.fillMaxSize(),
                state = pagerState,
            ) { pageIndex ->
                when (tabs[pageIndex]) {
                    ConfigKeyMapTab.TRIGGER -> triggerScreen()

                    ConfigKeyMapTab.ACTIONS -> actionsScreen()

                    ConfigKeyMapTab.CONSTRAINTS -> constraintsScreen()

                    ConfigKeyMapTab.OPTIONS -> optionsScreen()

                    ConfigKeyMapTab.TRIGGER_AND_ACTIONS -> {
                        if (isVerticalTwoScreen) {
                            VerticalTwoScreens(
                                topTitle = stringResource(R.string.tab_trigger),
                                topHelpUrl = triggerHelpUrl,
                                topScreen = triggerScreen,
                                bottomTitle = stringResource(R.string.tab_actions),
                                bottomHelpUrl = actionsHelpUrl,
                                bottomScreen = actionsScreen,
                            )
                        } else {
                            HorizontalTwoScreens(
                                leftTitle = stringResource(R.string.tab_trigger),
                                leftHelpUrl = triggerHelpUrl,
                                leftScreen = triggerScreen,
                                rightTitle = stringResource(R.string.tab_actions),
                                rightHelpUrl = actionsHelpUrl,
                                rightScreen = actionsScreen,
                            )
                        }
                    }

                    ConfigKeyMapTab.CONSTRAINTS_AND_OPTIONS -> {
                        if (isVerticalTwoScreen) {
                            VerticalTwoScreens(
                                topTitle = stringResource(R.string.tab_constraints),
                                topHelpUrl = constraintsHelpUrl,
                                topScreen = constraintsScreen,
                                bottomTitle = stringResource(R.string.tab_options),
                                bottomHelpUrl = optionsHelpUrl,
                                bottomScreen = optionsScreen,
                            )
                        } else {
                            HorizontalTwoScreens(
                                leftTitle = stringResource(R.string.tab_constraints),
                                leftHelpUrl = constraintsHelpUrl,
                                leftScreen = constraintsScreen,
                                rightTitle = stringResource(R.string.tab_options),
                                rightHelpUrl = optionsHelpUrl,
                                rightScreen = optionsScreen,
                            )
                        }
                    }

                    ConfigKeyMapTab.ALL -> FourScreens(
                        topLeftTitle = stringResource(R.string.tab_trigger),
                        topLeftHelpUrl = triggerHelpUrl,
                        topLeftScreen = triggerScreen,
                        topRightTitle = stringResource(R.string.tab_actions),
                        topRightHelpUrl = actionsHelpUrl,
                        topRightScreen = actionsScreen,
                        bottomLeftTitle = stringResource(R.string.tab_constraints),
                        bottomLeftHelpUrl = constraintsHelpUrl,
                        bottomLeftScreen = constraintsScreen,
                        bottomRightTitle = stringResource(R.string.tab_options),
                        bottomRightHelpUrl = optionsHelpUrl,
                        bottomRightScreen = optionsScreen,
                    )
                }
            }
        }
    }
}

@Composable
private fun VerticalTwoScreens(
    modifier: Modifier = Modifier,
    topTitle: String,
    topHelpUrl: String,
    topScreen: @Composable () -> Unit,
    bottomTitle: String,
    bottomHelpUrl: String,
    bottomScreen: @Composable () -> Unit,
) {
    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(8.dp))
        ScreenCard(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            topTitle,
            topHelpUrl,
            topScreen,
        )
        Spacer(modifier = Modifier.height(8.dp))
        ScreenCard(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            bottomTitle,
            bottomHelpUrl,
            bottomScreen,
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun HorizontalTwoScreens(
    modifier: Modifier = Modifier,
    leftTitle: String,
    leftHelpUrl: String,
    leftScreen: @Composable () -> Unit,
    rightTitle: String,
    rightHelpUrl: String,
    rightScreen: @Composable () -> Unit,
) {
    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(8.dp))
        Row(Modifier.weight(1f)) {
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(start = 8.dp),
                leftTitle,
                leftHelpUrl,
                leftScreen,
            )
            Spacer(modifier = Modifier.width(8.dp))
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(end = 8.dp),
                rightTitle,
                rightHelpUrl,
                rightScreen,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
fun FourScreens(
    modifier: Modifier = Modifier,
    topLeftTitle: String,
    topLeftHelpUrl: String,
    topLeftScreen: @Composable () -> Unit,
    topRightTitle: String,
    topRightHelpUrl: String,
    topRightScreen: @Composable () -> Unit,
    bottomLeftTitle: String,
    bottomLeftHelpUrl: String,
    bottomLeftScreen: @Composable () -> Unit,
    bottomRightTitle: String,
    bottomRightHelpUrl: String,
    bottomRightScreen: @Composable () -> Unit,
) {
    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(8.dp))
        Row(Modifier.weight(1f)) {
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(start = 8.dp),
                topLeftTitle,
                topLeftHelpUrl,
                topLeftScreen,
            )
            Spacer(modifier = Modifier.width(8.dp))
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(end = 8.dp),
                topRightTitle,
                topRightHelpUrl,
                topRightScreen,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(Modifier.weight(1f)) {
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(start = 8.dp),
                bottomLeftTitle,
                bottomLeftHelpUrl,
                bottomLeftScreen,
            )
            Spacer(modifier = Modifier.width(8.dp))
            ScreenCard(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(end = 8.dp),
                bottomRightTitle,
                bottomRightHelpUrl,
                bottomRightScreen,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun ScreenCard(
    modifier: Modifier = Modifier,
    title: String,
    helpUrl: String,
    screen: @Composable () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val ctx = LocalContext.current

    OutlinedCard(modifier = modifier) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                IconButton(onClick = { uriHandler.openUriSafe(ctx, helpUrl) }) {
                    Icon(
                        Icons.AutoMirrored.Rounded.HelpOutline,
                        contentDescription = stringResource(R.string.button_help),
                    )
                }
            }

            screen()
        }
    }
}

private fun determineTabs(windowSizeClass: WindowSizeClass): List<ConfigKeyMapTab> {
    val isWidthExpanded = windowSizeClass.isWidthAtLeastBreakpoint(WIDTH_DP_EXPANDED_LOWER_BOUND)
    val isWidthMedium = windowSizeClass.isWidthAtLeastBreakpoint(WIDTH_DP_MEDIUM_LOWER_BOUND)
    val isHeightExpanded =
        windowSizeClass.isHeightAtLeastBreakpoint(HEIGHT_DP_EXPANDED_LOWER_BOUND)
    val isHeightMedium = windowSizeClass.isHeightAtLeastBreakpoint(HEIGHT_DP_MEDIUM_LOWER_BOUND)

    return when {
        isWidthExpanded && isHeightExpanded -> listOf(ConfigKeyMapTab.ALL)

        (isWidthExpanded && isHeightMedium) ||
            // Stacking on top of each other should require more height than when landscape
            (isWidthMedium && isHeightExpanded) -> listOf(
            ConfigKeyMapTab.TRIGGER_AND_ACTIONS,
            ConfigKeyMapTab.CONSTRAINTS_AND_OPTIONS,
        )

        else -> listOf(
            ConfigKeyMapTab.TRIGGER,
            ConfigKeyMapTab.ACTIONS,
            ConfigKeyMapTab.CONSTRAINTS,
            ConfigKeyMapTab.OPTIONS,
        )
    }
}

@Composable
private fun getTabTitle(tab: ConfigKeyMapTab): String {
    return when (tab) {
        ConfigKeyMapTab.TRIGGER -> stringResource(R.string.tab_trigger)
        ConfigKeyMapTab.ACTIONS -> stringResource(R.string.tab_actions)
        ConfigKeyMapTab.CONSTRAINTS -> stringResource(R.string.tab_constraints)
        ConfigKeyMapTab.OPTIONS -> stringResource(R.string.tab_options)
        ConfigKeyMapTab.TRIGGER_AND_ACTIONS -> stringResource(R.string.tab_trigger_and_actions)
        ConfigKeyMapTab.CONSTRAINTS_AND_OPTIONS -> stringResource(R.string.tab_constraints_and_more)
        ConfigKeyMapTab.ALL -> ""
    }
}

private enum class ConfigKeyMapTab {
    TRIGGER,
    ACTIONS,
    CONSTRAINTS,
    OPTIONS,
    TRIGGER_AND_ACTIONS,
    CONSTRAINTS_AND_OPTIONS,
    ALL,
}

@Preview(device = Devices.PIXEL, showSystemUi = true)
@Composable
private fun SmallScreenPreview() {
    KeyMapperTheme {
        BaseConfigKeyMapScreen(
            modifier = Modifier.fillMaxSize(),
            state = ConfigKeyMapScreenState(isEnabled = false),
            triggerScreen = {},
            actionsScreen = {},
            constraintsScreen = {},
            optionsScreen = {},
        )
    }
}

@Preview(device = Devices.NEXUS_7_2013, showSystemUi = true)
@Composable
private fun MediumScreenPreview() {
    KeyMapperTheme {
        BaseConfigKeyMapScreen(
            modifier = Modifier.fillMaxSize(),
            state = ConfigKeyMapScreenState(isEnabled = true),
            triggerScreen = {},
            actionsScreen = {},
            constraintsScreen = {},
            optionsScreen = {},
        )
    }
}

@Preview(device = Devices.FOLDABLE, showSystemUi = true)
@Composable
private fun MediumScreenLandscapePreview() {
    KeyMapperTheme {
        BaseConfigKeyMapScreen(
            modifier = Modifier.fillMaxSize(),
            state = ConfigKeyMapScreenState(isEnabled = true),
            triggerScreen = {},
            actionsScreen = {},
            constraintsScreen = {},
            optionsScreen = {},
        )
    }
}

@Preview(device = Devices.NEXUS_10, showSystemUi = true)
@Composable
private fun LargeScreenPreview() {
    KeyMapperTheme {
        BaseConfigKeyMapScreen(
            modifier = Modifier.fillMaxSize(),
            state = ConfigKeyMapScreenState(isEnabled = true),
            triggerScreen = {},
            actionsScreen = {},
            constraintsScreen = {},
            optionsScreen = {},
        )
    }
}
