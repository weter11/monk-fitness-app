package com.monkfitness.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.content.Intent
import android.os.Build
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.compose.runtime.collectAsState
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.monkfitness.app.ui.navigation.ColdStart
import com.monkfitness.app.ui.screens.*
import com.monkfitness.app.domain.program.ProgramMode
import com.monkfitness.app.validation.ValidationPoseScreen
import com.monkfitness.app.ui.theme.MonkFitnessTheme
import com.monkfitness.app.viewmodel.MainViewModel
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The app's single Activity. It owns no language of its own: the app language is application-level and
 * applied by the platform, so a change recreates this Activity — the platform's own way of re-reading
 * resources, with no second mechanism needed to make the UI follow.
 */
class MainActivity : AppCompatActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super.onCreate: the window's decor must stop insetting the content for the scaffold to
        // receive real insets instead of zeroes.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Triggered here, not from the Application object: the app-locale API reaches the platform
        // through the *active* AppCompat-attached Activity, and asked any earlier it silently does
        // nothing on Android 13+ — the user's own choice would be lost on upgrade. It runs in a
        // coroutine, never `runBlocking` on the main thread: the hand-off reads and writes DataStore,
        // which notifies collectors through the dispatcher they were collected on (the main thread), so
        // blocking while a `viewModelScope` flow collects deadlocks the write.
        lifecycleScope.launch {
            viewModel.migrateLanguageSelectionIfNeeded()
        }

        // At target 33+ the platform no longer prompts when the reminder channel is created, so a
        // scheduled reminder would be posted into nothing. Asked once onboarding is behind the user,
        // where the request has context — and only from a fresh start, because every recreation
        // (rotation, a language change) would otherwise ask again while the grant is still missing.
        if (savedInstanceState == null) {
            lifecycleScope.launch {
                if (viewModel.isOnboardingCompleted.first { it }) requestNotificationPermissionIfNeeded()
            }
        }

        viewModel.handleNotificationIntent(intent)
        setContent {
            // Keeping the screen on belongs to the session screen — the only place that knows a workout
            // is running.
            MonkFitnessTheme {
                MainApp(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleNotificationIntent(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

sealed class Screen(val route: String, val titleRes: Int, val icon: ImageVector) {
    object Home : Screen(ColdStart.HOME, R.string.home, Icons.Default.Home)
    object Programs : Screen(MainViewModel.ROUTE_MY_PROGRAMS, R.string.programs_title, Icons.Default.List)
    object Nutrition : Screen("nutrition", R.string.nutrition, Icons.Default.Favorite)
    object Progress : Screen("progress", R.string.progress, Icons.Default.Star)
    object Posture : Screen("posture", R.string.exercises_tab, Icons.Default.Person)
}

/** Above this scale a five-item bar on a 325 dp screen cannot draw its labels whole. */
private const val NAV_LABEL_MAX_FONT_SCALE = 0.85f

/**
 * A tab name at the largest size that fits its item: an ellipsized or mid-word-broken tab name is not
 * readable, and the bar's five items leave less room than the longest localized names need.
 */
@Composable
private fun NavigationBarLabel(text: String) {
    val style = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer()
    BoxWithConstraints {
        val available = with(LocalDensity.current) { maxWidth.toPx() }
        val fontSize = remember(text, style, available) {
            val measured = measurer.measure(text, style, maxLines = 1, softWrap = false).size.width
            if (measured <= available) style.fontSize else style.fontSize * (available / measured)
        }
        Text(text = text, maxLines = 1, softWrap = false, style = style.copy(fontSize = fontSize))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainApp(viewModel: MainViewModel) {
    val isOnboardingCompleted by viewModel.isOnboardingCompleted.collectAsState()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val notificationDestination by viewModel.notificationDestination.collectAsState()

    LaunchedEffect(notificationDestination, isOnboardingCompleted) {
        val dest = notificationDestination
        if (dest != null && isOnboardingCompleted) {
            viewModel.clearNotificationDestination()
            navController.navigate(dest) {
                popUpTo(navController.graph.startDestinationId) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    Scaffold(
        bottomBar = {
            if (isOnboardingCompleted && (currentRoute == Screen.Home.route ||
                currentRoute == Screen.Programs.route ||
                currentRoute == Screen.Nutrition.route ||
                currentRoute == Screen.Progress.route ||
                currentRoute == Screen.Posture.route)) {
                val density = LocalDensity.current
                NavigationBar {
                    val screens = listOf(
                        Screen.Home,
                        Screen.Programs,
                        Screen.Nutrition,
                        Screen.Progress,
                        Screen.Posture
                    )
                    screens.forEach { screen ->
                        NavigationBarItem(
                            icon = { Icon(screen.icon, contentDescription = stringResource(screen.titleRes)) },
                            label = {
                                // A 325 dp bar gives each item ~51 dp of label room; the widest names any
                                // locale ships exceed that even with the 0.85 growth cap, so the label
                                // shrinks to fit instead of ellipsizing.
                                CompositionLocalProvider(
                                    LocalDensity provides Density(
                                        density.density,
                                        minOf(density.fontScale, NAV_LABEL_MAX_FONT_SCALE)
                                    )
                                ) {
                                    NavigationBarLabel(stringResource(screen.titleRes))
                                }
                            },
                            selected = currentRoute == screen.route,
                            onClick = {
                                navController.navigate(screen.route) {
                                    popUpTo(navController.graph.startDestinationId) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = ColdStart.route(isOnboardingCompleted),
            // The padding already keeps every destination clear of the bars; consuming it here is what
            // stops a destination's own Scaffold from insetting for the same bars a second time.
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
        ) {
            composable(ColdStart.ONBOARDING) {
                OnboardingScreen(onFinish = {
                    viewModel.setOnboardingCompleted()
                    navController.navigate(Screen.Home.route) {
                        popUpTo(ColdStart.ONBOARDING) { inclusive = true }
                    }
                })
            }
            composable(Screen.Home.route) {
                HomeScreen(
                    viewModel = viewModel,
                    onStartWorkout = { slotId ->
                        navController.navigate(MainViewModel.programSessionRoute(slotId))
                    },
                    onOpenPrograms = {
                        navController.navigate(Screen.Programs.route)
                    },
                    onOpenSettings = {
                        navController.navigate("settings")
                    },
                    onStartPostureWorkout = {
                        navController.navigate("posture-workout")
                    }
                )
            }
            composable(Screen.Nutrition.route) {
                NutritionScreen(
                    viewModel = viewModel,
                    onOpenTodayPlan = {
                        navController.navigate("nutrition-today")
                    },
                    onOpenShoppingList = {
                        navController.navigate("nutrition-shopping-list")
                    },
                    onNavigateToSettings = {
                        navController.navigate("settings") {
                            popUpTo(navController.graph.startDestinationId) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable(Screen.Progress.route) {
                ProgressScreen(viewModel)
            }
            composable(Screen.Posture.route) {
                PostureScreen(
                    viewModel = viewModel,
                    onExerciseClick = { exercise ->
                        navController.navigate("exercise/${exercise.id}?isPosture=true")
                    },
                    onValidationPoseClick = { pose ->
                        navController.navigate("validation/${pose.id}")
                    }
                )
            }
            composable("settings") {
                SettingsScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            // Destinations of the app's ONE NavHost. Addressed by stable identifiers — a `programId`, and
            // one of the two mode names — never by a domain object.
            composable(MainViewModel.ROUTE_PROGRAMS) {
                ProgramsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenMyPrograms = { navController.navigate(MainViewModel.ROUTE_MY_PROGRAMS) },
                    onOpenCreate = { navController.navigate(MainViewModel.ROUTE_PROGRAM_CREATE) },
                    onOpenImport = { navController.navigate(MainViewModel.ROUTE_PROGRAM_IMPORT) }
                )
            }
            composable(MainViewModel.ROUTE_MY_PROGRAMS) {
                MyProgramsScreen(
                    controller = viewModel.programs,
                    onBack = { navController.popBackStack() },
                    onOpenProgram = { programId ->
                        navController.navigate(MainViewModel.programDetailRoute(programId))
                    },
                    onCreateProgram = { navController.navigate(MainViewModel.ROUTE_PROGRAM_CREATE) },
                    onImportProgram = { navController.navigate(MainViewModel.ROUTE_PROGRAM_IMPORT) },
                    onOpenSettings = { navController.navigate("settings") }
                )
            }
            composable(MainViewModel.ROUTE_PROGRAM_CREATE) {
                ProgramCreateChoiceScreen(
                    onBack = { navController.popBackStack() },
                    onManual = {
                        navController.navigate(
                            MainViewModel.programEditorCreateRoute(ProgramMode.MANUAL.name)
                        )
                    },
                    onGenerated = {
                        navController.navigate(
                            MainViewModel.programEditorCreateRoute(ProgramMode.GENERATED.name)
                        )
                    }
                )
            }
            composable(
                route = MainViewModel.ROUTE_PROGRAM_DETAIL,
                arguments = listOf(navArgument("programId") { type = NavType.StringType })
            ) { backStackEntry ->
                val programId = backStackEntry.arguments?.getString("programId") ?: ""
                ProgramDetailScreen(
                    controller = viewModel.programs,
                    programId = programId,
                    onBack = { navController.popBackStack() },
                    onEditProgram = { id ->
                        navController.navigate(MainViewModel.programEditorEditRoute(id))
                    },
                    onCopyProgram = { id ->
                        navController.navigate(MainViewModel.programEditorCopyRoute(id))
                    }
                )
            }
            composable(
                route = MainViewModel.ROUTE_PROGRAM_EDITOR_CREATE,
                arguments = listOf(navArgument("mode") { type = NavType.StringType })
            ) { backStackEntry ->
                val mode = backStackEntry.arguments?.getString("mode") ?: ProgramMode.MANUAL.name
                ProgramEditorScreen(
                    controller = viewModel.programs,
                    seedKey = MainViewModel.ROUTE_PROGRAM_EDITOR_CREATE + mode,
                    seed = {
                        viewModel.programs.openCreateDraft(
                            ProgramMode.entries.firstOrNull { it.name == mode } ?: ProgramMode.MANUAL
                        )
                    },
                    onBack = { navController.popBackStack() },
                    onSaved = {
                        navController.navigate(MainViewModel.ROUTE_MY_PROGRAMS) {
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable(
                route = MainViewModel.ROUTE_PROGRAM_EDITOR_EDIT,
                arguments = listOf(navArgument("programId") { type = NavType.StringType })
            ) { backStackEntry ->
                val programId = backStackEntry.arguments?.getString("programId") ?: ""
                ProgramEditorScreen(
                    controller = viewModel.programs,
                    seedKey = MainViewModel.ROUTE_PROGRAM_EDITOR_EDIT + programId,
                    seed = { viewModel.programs.openEditDraft(programId) },
                    onBack = { navController.popBackStack() },
                    onSaved = {
                        navController.navigate(MainViewModel.ROUTE_MY_PROGRAMS) {
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable(
                route = MainViewModel.ROUTE_PROGRAM_EDITOR_COPY,
                arguments = listOf(navArgument("programId") { type = NavType.StringType })
            ) { backStackEntry ->
                val programId = backStackEntry.arguments?.getString("programId") ?: ""
                val copyLabel = stringResource(R.string.programs_copy_of)
                ProgramEditorScreen(
                    controller = viewModel.programs,
                    seedKey = MainViewModel.ROUTE_PROGRAM_EDITOR_COPY + programId,
                    seed = { viewModel.programs.openCopyDraft(programId, copyLabel) },
                    onBack = { navController.popBackStack() },
                    onSaved = {
                        navController.navigate(MainViewModel.ROUTE_MY_PROGRAMS) {
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable(MainViewModel.ROUTE_PROGRAM_IMPORT) {
                ProgramImportScreen(
                    controller = viewModel.programs,
                    onBack = { navController.popBackStack() },
                    onImported = {
                        navController.navigate(MainViewModel.ROUTE_MY_PROGRAMS) {
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable("nutrition-shopping-list") {
                NutritionShoppingListScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable("nutrition-today") {
                NutritionTodayScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                route = MainViewModel.ROUTE_PROGRAM_SESSION,
                arguments = listOf(navArgument("slotId") { type = NavType.StringType })
            ) { backStackEntry ->
                val slotId = backStackEntry.arguments?.getString("slotId") ?: ""
                ProgramSessionScreen(
                    controller = viewModel.programSession,
                    slotId = slotId,
                    vibrationEnabled = viewModel.vibrationEnabled.collectAsState().value,
                    onBack = { navController.popBackStack() },
                    onExerciseClick = { exerciseId ->
                        navController.navigate("exercise/$exerciseId")
                    },
                    now = viewModel::sessionNowMillis,
                    exerciseOf = { exerciseId -> viewModel.findExerciseById(exerciseId) },
                    onBeep = viewModel::beep
                )
            }
            composable("posture-workout") {
                PostureSessionScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "exercise/{exerciseId}",
                arguments = listOf(
                    navArgument("exerciseId") { type = NavType.StringType }
                )
            ) { backStackEntry ->
                val exerciseId = backStackEntry.arguments?.getString("exerciseId") ?: ""
                val difficultyAdjustments by viewModel.exerciseDifficultyAdjustments.collectAsState()
                val flexibilityFocusAreas by viewModel.flexibilityFocusAreas.collectAsState()

                val exercise = viewModel.findExerciseById(
                    exerciseId = exerciseId,
                    difficultyAdjustments = difficultyAdjustments,
                    focusAreas = flexibilityFocusAreas
                )

                ExerciseScreen(
                    exercise = exercise,
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "validation/{poseId}",
                arguments = listOf(navArgument("poseId") { type = NavType.StringType })
            ) { backStackEntry ->
                val poseId = backStackEntry.arguments?.getString("poseId") ?: ""
                val pose = viewModel.findValidationPoseById(poseId)
                ValidationPoseScreen(
                    pose = pose,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
