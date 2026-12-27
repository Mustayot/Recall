package com.mustayot.recall.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import com.mustayot.recall.ui.theme.LocalReduceMotion
import com.mustayot.recall.ui.theme.MotionMillis
import com.mustayot.recall.ui.components.RecallMotion
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.data.SettingsRepository
import com.mustayot.recall.ui.home.HomeScreen
import com.mustayot.recall.ui.imports.ImportScreen
import com.mustayot.recall.ui.library.DeckDetailScreen
import com.mustayot.recall.ui.library.LibraryScreen
import com.mustayot.recall.ui.library.PromptFixScreen
import com.mustayot.recall.ui.library.SenseEditorScreen
import com.mustayot.recall.ui.library.TrashScreen
import com.mustayot.recall.ui.settings.SettingsScreen
import com.mustayot.recall.ui.stats.StatsScreen
import com.mustayot.recall.ui.study.StudyScreen
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import com.mustayot.recall.ui.theme.RecallTheme
import com.mustayot.recall.ui.theme.ThemeMode
import androidx.navigation.NavHostController
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.catch

/** 页面路由。学习页不出现在底部导航里，其余页面保留四栏。 */
object RecallRoutes {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val STATS = "stats"
    const val SETTINGS = "settings"
    const val STUDY = "study"
    const val DECK_DETAIL = "deck"
    const val SENSE_EDITOR = "sense"
    const val TRASH = "trash"
    const val IMPORT = "import"
    /** R06「待修正提示」清单。 */
    const val PROMPT_FIX = "promptfix"

    const val STUDY_PATTERN = "$STUDY?mode={mode}&resume={resume}&deckIds={deckIds}"
    const val DECK_DETAIL_PATTERN = "$DECK_DETAIL/{deckId}"
    const val SENSE_EDITOR_PATTERN = "$SENSE_EDITOR?senseId={senseId}&deckId={deckId}"

    fun deckDetail(deckId: String): String = "$DECK_DETAIL/$deckId"

    fun senseEditor(senseId: String?, deckId: String? = null): String =
        "$SENSE_EDITOR?senseId=${senseId ?: ""}&deckId=${deckId ?: ""}"

    fun study(mode: StudyMode, deckIds: Set<String>, resume: Boolean): String =
        "$STUDY?mode=${mode.code}&resume=$resume&deckIds=${deckIds.joinToString(",")}"
}

private data class BottomTab(val route: String, val label: String)

private val bottomTabs = listOf(
    BottomTab(RecallRoutes.HOME, "首页"),
    BottomTab(RecallRoutes.LIBRARY, "词库"),
    BottomTab(RecallRoutes.STATS, "统计"),
    BottomTab(RecallRoutes.SETTINGS, "设置"),
)

private val bottomTabRoutes = bottomTabs.map { it.route }.toSet()

/**
 * 应用外壳：主题（跟随设置） + 底部四栏 + 页面栈。
 *
 * 主题模式从 `container.settings` 读取，设置页改动后立即生效；学习页隐藏底部导航，
 * 系统返回键由 Navigation 栈处理，学习中的正式会话保留在数据库里，返回首页后可继续。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun RecallApp(
    container: AppContainer,
    onRequestNotificationPermission: () -> Unit = {},
) {
    // 恢复备份会替换数据库文件（进程内实例需重建），这里对读失败做兜底，界面不至于直接崩溃。
    val settingsFlow = remember(container) {
        container.settings.observe().catch { emit(SettingsRepository.DEFAULT) }
    }
    val settings by settingsFlow.collectAsStateWithLifecycle(initialValue = SettingsRepository.DEFAULT)
    val themeMode = when (settings.themeMode) {
        "light" -> ThemeMode.LIGHT
        "dark" -> ThemeMode.DARK
        else -> ThemeMode.SYSTEM
    }

    RecallTheme(themeMode = themeMode) {
        val colors = LocalRecallColors.current
        val reduceMotion = LocalReduceMotion.current
        val tabEnterOffset = with(LocalDensity.current) { 6.dp.roundToPx() }
        val navController = rememberNavController()
        val activeEntry = navController.currentBackStackEntryAsState()
        val currentRoute = activeEntry.value?.destination?.route
        val showBottomBar = currentRoute != RecallRoutes.STUDY_PATTERN && !WindowInsets.isImeVisible
        var editorTabGuard by remember { mutableStateOf<Pair<NavBackStackEntry, (String) -> Boolean>?>(null) }

        Scaffold(
            containerColor = colors.background,
            bottomBar = {
                if (showBottomBar) {
                    RecallBottomBar(
                        currentRoute = currentRoute,
                        onSelect = { route ->
                            val currentEntry = navController.currentBackStackEntry
                            val guarded = editorTabGuard?.takeIf { it.first == currentEntry }
                            if (currentEntry?.destination?.route != route && guarded?.second?.invoke(route) != true) {
                                navController.selectTab(route)
                            }
                        },
                    )
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                NavHost(
                    navController = navController,
                    startDestination = RecallRoutes.HOME,
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    enterTransition = {
                        when {
                            reduceMotion -> EnterTransition.None
                            isBottomTabChange() -> fadeIn(
                                animationSpec = tween(MotionMillis.tab, easing = RecallMotion.Ease),
                                initialAlpha = .65f,
                            ) + slideInVertically(
                                animationSpec = tween(MotionMillis.tab, easing = RecallMotion.Ease),
                                initialOffsetY = { tabEnterOffset },
                            )
                            else -> fadeIn(tween(160, easing = RecallMotion.Ease))
                        }
                    },
                    exitTransition = {
                        if (reduceMotion || isBottomTabChange()) ExitTransition.None
                        else fadeOut(tween(90))
                    },
                ) {
                    tabDestination(RecallRoutes.HOME, activeEntry) { entry ->
                        HomeScreen(
                            container = container,
                            onStartStudy = { mode, deckIds, resume ->
                                navController.openPage(entry, RecallRoutes.study(mode, deckIds, resume))
                            },
                            onOpenLibrary = { navController.selectTab(RecallRoutes.LIBRARY) },
                            onOpenImport = { navController.openPage(entry, RecallRoutes.IMPORT) },
                        )
                    }
                    tabDestination(RecallRoutes.LIBRARY, activeEntry) { entry ->
                        LibraryScreen(
                            container = container,
                            onOpenDeck = { deckId -> navController.openPage(entry, RecallRoutes.deckDetail(deckId)) },
                            onEditSense = { senseId -> navController.openPage(entry, RecallRoutes.senseEditor(senseId)) },
                            onCreateDeck = { navController.openPage(entry, RecallRoutes.senseEditor(null)) },
                            onOpenImport = { navController.openPage(entry, RecallRoutes.IMPORT) },
                            onOpenTrash = { navController.openPage(entry, RecallRoutes.TRASH) },
                            onOpenPromptFixes = { navController.openPage(entry, RecallRoutes.PROMPT_FIX) },
                        )
                    }
                    composable(RecallRoutes.PROMPT_FIX) { entry ->
                        PromptFixScreen(
                            container = container,
                            onBack = { navController.closePage(entry) },
                            onEditSense = { senseId -> navController.openPage(entry, RecallRoutes.senseEditor(senseId)) },
                        )
                    }
                    composable(
                        route = RecallRoutes.DECK_DETAIL_PATTERN,
                        arguments = listOf(navArgument("deckId") { type = NavType.StringType }),
                    ) { entry ->
                        val deckId = entry.arguments?.getString("deckId").orEmpty()
                        DeckDetailScreen(
                            container = container,
                            deckId = deckId,
                            onBack = { navController.closePage(entry) },
                            onEditSense = { senseId -> navController.openPage(entry, RecallRoutes.senseEditor(senseId, deckId)) },
                            onAddSense = { navController.openPage(entry, RecallRoutes.senseEditor(null, deckId)) },
                        )
                    }
                    composable(
                        route = RecallRoutes.SENSE_EDITOR_PATTERN,
                        arguments = listOf(
                            navArgument("senseId") { type = NavType.StringType; defaultValue = "" },
                            navArgument("deckId") { type = NavType.StringType; defaultValue = "" },
                        ),
                    ) { entry ->
                        val registerTabGuard = remember(entry) {
                            { guard: ((String) -> Boolean)? ->
                                if (guard != null) editorTabGuard = entry to guard
                                else if (editorTabGuard?.first == entry) editorTabGuard = null
                            }
                        }
                        SenseEditorScreen(
                            container = container,
                            senseId = entry.arguments?.getString("senseId")?.takeIf { it.isNotEmpty() },
                            initialDeckId = entry.arguments?.getString("deckId")?.takeIf { it.isNotEmpty() },
                            onTabGuardChanged = registerTabGuard,
                            onDone = { tab ->
                                if (navController.currentBackStackEntry == entry) {
                                    navController.popBackStack()
                                    if (tab != null) navController.selectTab(tab)
                                }
                            },
                        )
                    }
                    composable(RecallRoutes.TRASH) { entry ->
                        TrashScreen(
                            container = container,
                            onBack = { navController.closePage(entry) },
                        )
                    }
                    composable(RecallRoutes.IMPORT) { entry ->
                        ImportScreen(
                            container = container,
                            onBack = { navController.closePage(entry) },
                            // R06：导入完成后的「去修正」直接跳词义编辑器。
                            onOpenSense = { senseId -> navController.openPage(entry, RecallRoutes.senseEditor(senseId)) },
                        )
                    }
                    tabDestination(RecallRoutes.STATS, activeEntry) {
                        StatsScreen(container = container)
                    }
                    tabDestination(RecallRoutes.SETTINGS, activeEntry) { entry ->
                        SettingsScreen(
                            container = container,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onOpenImport = { navController.openPage(entry, RecallRoutes.IMPORT) },
                        )
                    }
                    composable(
                        route = RecallRoutes.STUDY_PATTERN,
                        arguments = listOf(
                            navArgument("mode") { type = NavType.StringType; defaultValue = StudyMode.FORMAL.code },
                            navArgument("resume") { type = NavType.BoolType; defaultValue = false },
                            navArgument("deckIds") { type = NavType.StringType; defaultValue = "" },
                        ),
                    ) { entry ->
                        val mode = entry.arguments?.getString("mode")?.let { code ->
                            StudyMode.entries.firstOrNull { it.code == code }
                        } ?: StudyMode.FORMAL
                        val resume = entry.arguments?.getBoolean("resume") ?: false
                        val deckIds = entry.arguments?.getString("deckIds").orEmpty()
                            .split(",")
                            .filter { it.isNotBlank() }
                            .toSet()
                        StudyScreen(
                            container = container,
                            mode = mode,
                            deckIds = deckIds,
                            resume = resume,
                            onExit = { navController.closePage(entry) },
                        )
                    }
                }
            }
        }
    }
}

private fun androidx.compose.animation.AnimatedContentTransitionScope<NavBackStackEntry>.isBottomTabChange(): Boolean =
    initialState.destination.route in bottomTabRoutes && targetState.destination.route in bottomTabRoutes

private fun NavGraphBuilder.tabDestination(
    route: String,
    activeEntry: State<NavBackStackEntry?>,
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route) { entry ->
        Box(Modifier.fillMaxSize().drawWithContent {
            val current = activeEntry.value
            // 导航过渡仍可能持有旧页面；四栏切换时只绘制目标页。
            if (current?.id == entry.id || current?.destination?.route !in bottomTabRoutes) {
                drawContent()
            }
        }) {
            content(entry)
        }
    }
}

private fun NavHostController.openPage(from: NavBackStackEntry, route: String) {
    if (currentBackStackEntry == from) navigate(route) { launchSingleTop = true }
}

private fun NavHostController.closePage(from: NavBackStackEntry) {
    if (currentBackStackEntry == from) popBackStack()
}

private fun NavHostController.selectTab(route: String) {
    if (currentDestination?.route == route) return
    // Home is the root. Restoring the saved stack here can reopen the page just left.
    if (route == RecallRoutes.HOME && popBackStack(RecallRoutes.HOME, inclusive = false)) return
    navigate(route) {
        popUpTo(RecallRoutes.HOME) { inclusive = false }
        launchSingleTop = true
    }
}

/**
 * 底部四栏导航：surface 底 + 上边线，选中态用**浅紫指示背景** + 强调色线性图标与文字，
 * 触控目标 48dp，固定安全区域（V1.1 §3 / §6.1）。
 */
@Composable
private fun RecallBottomBar(
    currentRoute: String?,
    onSelect: (String) -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Surface(
        color = colors.surface,
        shape = RoundedCornerShape(26.dp),
        border = BorderStroke(RecallDimens.borderWidth, colors.outline),
        shadowElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(6.dp)) {
            val selectedIndex = bottomTabs.indexOfFirst { it.route == currentRoute }
            val reduce = LocalReduceMotion.current
            val gap = 4.dp
            val tabRadius = 22.dp
            val tabShape = RoundedCornerShape(tabRadius)
            val tabWidth = (maxWidth - gap * 3) / 4
            val indicatorX by animateDpAsState(
                (tabWidth + gap) * selectedIndex.coerceAtLeast(0),
                animationSpec = if (reduce) snap() else tween(MotionMillis.tab, easing = RecallMotion.Ease),
                label = "navigation selection position",
            )
            if (selectedIndex >= 0) {
                Box(Modifier.matchParentSize()) {
                    Box(
                        Modifier.width(tabWidth).fillMaxHeight()
                            .graphicsLayer { translationX = indicatorX.toPx() }
                            .background(colors.brandContainer, tabShape),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                bottomTabs.forEach { tab ->
                    val selected = currentRoute == tab.route
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val focused by interaction.collectIsFocusedAsState()
                    val hovered by interaction.collectIsHoveredAsState()
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = RecallDimens.minTouchTarget)
                            .drawBehind {
                                val opacity = when {
                                    pressed -> .16f
                                    focused -> .13f
                                    hovered -> .08f
                                    else -> 0f
                                }
                                if (opacity > 0f) {
                                    drawRoundRect(
                                        color = colors.accent.copy(alpha = opacity),
                                        cornerRadius = CornerRadius(tabRadius.toPx()),
                                    )
                                }
                            }
                            .selectable(
                                selected = selected,
                                role = Role.Tab,
                                interactionSource = interaction,
                                indication = null,
                                onClick = { onSelect(tab.route) },
                            )
                            .semantics(mergeDescendants = true) {
                                contentDescription = if (selected) "${tab.label}，已选中" else tab.label
                            }
                            .padding(vertical = RecallDimens.spacing8),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = RecallDimens.spacing4),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            TabGlyph(
                                route = tab.route,
                                tint = if (selected) colors.accent else colors.onSurfaceSecondary,
                            )
                            Text(
                                text = tab.label,
                                color = if (selected) colors.accent else colors.onSurfaceSecondary,
                                style = typography.caption.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 四个根页面统一的**线性图标**（1.7dp 描边，21dp 画布，只用主题强调色/辅助色）。
 *
 * 不引入图标库也不改应用图标：与原型一致地手工描线，保证四栏视觉统一。
 */
@Composable
private fun TabGlyph(route: String, tint: Color) {
    Canvas(modifier = Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.7.dp.toPx()

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(w * x1, h * y1), Offset(w * x2, h * y2), stroke)
        }

        fun rect(x: Float, y: Float, rw: Float, rh: Float) {
            drawRect(
                color = tint,
                topLeft = Offset(w * x, h * y),
                size = Size(w * rw, h * rh),
                style = Stroke(stroke),
            )
        }

        when (route) {
            RecallRoutes.HOME -> {
                line(0.10f, 0.45f, 0.50f, 0.10f)
                line(0.50f, 0.10f, 0.90f, 0.45f)
                line(0.20f, 0.40f, 0.20f, 0.90f)
                line(0.80f, 0.40f, 0.80f, 0.90f)
                line(0.20f, 0.90f, 0.80f, 0.90f)
                line(0.42f, 0.90f, 0.42f, 0.64f)
                line(0.58f, 0.90f, 0.58f, 0.64f)
                line(0.42f, 0.64f, 0.58f, 0.64f)
            }

            RecallRoutes.LIBRARY -> {
                rect(0.18f, 0.12f, 0.64f, 0.76f)
                line(0.34f, 0.12f, 0.34f, 0.88f)
                line(0.45f, 0.35f, 0.70f, 0.35f)
                line(0.45f, 0.53f, 0.70f, 0.53f)
            }

            RecallRoutes.STATS -> {
                line(0.20f, 0.86f, 0.20f, 0.48f)
                line(0.50f, 0.86f, 0.50f, 0.15f)
                line(0.80f, 0.86f, 0.80f, 0.36f)
            }

            else -> {
                drawCircle(tint, radius = w * 0.17f, style = Stroke(stroke))
                drawCircle(tint, radius = w * 0.36f, style = Stroke(stroke))
                line(0.50f, 0.02f, 0.50f, 0.15f)
                line(0.50f, 0.85f, 0.50f, 0.98f)
                line(0.02f, 0.50f, 0.15f, 0.50f)
                line(0.85f, 0.50f, 0.98f, 0.50f)
            }
        }
    }
}

/** 供其他页面做返回/导航时复用：安全的 popBackStack 包装。 */
internal fun NavHostController.backOrIgnore() {
    if (previousBackStackEntry != null) popBackStack()
}
