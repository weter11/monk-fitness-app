package com.monkfitness.app.ui.screens

import androidx.compose.animation.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.util.Log
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.monkfitness.app.R
import com.monkfitness.app.character.CharacterFeature
import com.monkfitness.app.character.CharacterStage
import com.monkfitness.app.data.model.Exercise
import com.monkfitness.app.ui.components.ExerciseHeroMedia
import com.monkfitness.app.ui.components.ExerciseMotionFallback
import com.monkfitness.app.ui.components.exerciseHeroHeight
import com.monkfitness.app.ui.components.exerciseRepTargetText
import com.monkfitness.app.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExerciseScreen(
    exercise: Exercise?,
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    LaunchedEffect(exercise) {
        Log.d("ExerciseScreen", "Opening ExerciseScreen with exercise: ${exercise?.id ?: "null"}")
        if (exercise != null) {
            Log.d("ExerciseScreen", "Exercise details: nameRes=${exercise.nameRes}, isTimerBased=${exercise.isTimerBased}")
            // Only reset if timer is NOT already running (prevents interrupting active workout)
            if (exercise.isTimerBased && !viewModel.isTimerRunning.value) {
                viewModel.resetTimer(exercise.durationSeconds)
            }
        }
    }

    if (exercise == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.previous)
                            )
                        }
                    }
                )
            }
        ) { padding ->
            Box(modifier = Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.description), style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }

    val timeLeft by viewModel.timeLeft.collectAsState()
    val isTimerRunning by viewModel.isTimerRunning.collectAsState()
    val difficultyAdjustment by viewModel.getExerciseDifficultyAdjustment(exercise.id).collectAsState(initial = 0)

    // One stage, two layouts. The stage is composed once and moved between the card and the overlay by
    // `movableContentOf`, so the engine, the surface, the camera and the rep survive the switch instead
    // of being rebuilt behind a black frame.
    var isFullscreen by rememberSaveable { mutableStateOf(false) }
    // A claim that failed keeps this viewport on the 2D motion for the rest of the visit: the stage's
    // slot would otherwise be the empty surface it could not fill. Held as the state object itself so a
    // remembered slot below can never write to a composition that has been replaced.
    val characterUnavailable = rememberSaveable { mutableStateOf(false) }
    val onToggleFullscreen = remember { { isFullscreen = !isFullscreen } }
    val heroStage = remember {
        movableContentOf<Exercise, Modifier, Boolean> { shown, stageModifier, full ->
            CharacterStage(
                animationId = shown.animationId,
                modifier = stageModifier,
                fullscreen = HeroFullscreen.showsFullBar(full),
                onToggleFullscreen = onToggleFullscreen,
                onUnavailable = { characterUnavailable.value = true }
            )
        }
    }
    val presentsCharacter = CharacterFeature.presentsLiveCharacter(
        liveCharacter = true,
        unavailable = characterUnavailable.value
    )
    // System back closes the overlay instead of popping to the list under it.
    BackHandler(enabled = HeroFullscreen.consumesBack(isFullscreen)) { isFullscreen = false }

    Box(modifier = Modifier.fillMaxSize()) {

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(exercise.nameRes), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.previous)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (HeroFullscreen.layoutOf(isFullscreen) == HeroStageLayout.OVERLAY) {
                // The card keeps the height the viewport had, so leaving fullscreen lands on the same
                // scroll position; the stage itself is drawn full bleed, never by both at once.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(exerciseHeroHeight(maxWidth))
                            .clip(RoundedCornerShape(20.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    )
                }
            } else {
                ExerciseHeroMedia(
                    exercise = exercise,
                    modifier = Modifier.fillMaxWidth(),
                    liveCharacter = presentsCharacter,
                    stage = if (presentsCharacter) {
                        ({ stageModifier -> heroStage(exercise, stageModifier, false) })
                    } else {
                        null
                    }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = stringResource(exercise.nameRes),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                InfoChip(
                    label = if (exercise.isTimerBased) stringResource(R.string.time) else stringResource(R.string.sets),
                    value = if (exercise.isTimerBased) stringResource(R.string.seconds_format, exercise.durationSeconds) else exercise.sets.toString()
                )
                if (!exercise.isTimerBased) {
                    InfoChip(label = stringResource(R.string.reps), value = exerciseRepTargetText(exercise))
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            DifficultyAdjustmentCard(
                adjustment = difficultyAdjustment,
                label = stringResource(viewModel.getDifficultyLevelLabel(difficultyAdjustment)),
                onDecrease = { viewModel.adjustExerciseDifficulty(exercise.id, -1) },
                onIncrease = { viewModel.adjustExerciseDifficulty(exercise.id, 1) }
            )

            Spacer(modifier = Modifier.height(24.dp))

            ExerciseSection(
                title = stringResource(R.string.label_description),
                content = if (exercise.descriptionRes != 0 && exercise.descriptionRes != R.string.description)
                    stringResource(exercise.descriptionRes) else stringResource(R.string.description)
            )

            Spacer(modifier = Modifier.height(24.dp))

            ExerciseSection(
                title = stringResource(R.string.label_steps),
                content = if (exercise.stepsRes != 0) stringResource(exercise.stepsRes) else stringResource(R.string.steps_default)
            )

            Spacer(modifier = Modifier.height(24.dp))

            ExerciseSection(
                title = stringResource(R.string.label_technique),
                content = if (exercise.techniqueRes != 0 && exercise.techniqueRes != R.string.technique)
                    stringResource(exercise.techniqueRes) else stringResource(R.string.technique)
            )

            Spacer(modifier = Modifier.height(24.dp))

            ExerciseSection(
                title = stringResource(R.string.label_mistakes),
                content = if (exercise.mistakesRes != 0) stringResource(exercise.mistakesRes) else stringResource(R.string.mistakes_default)
            )

            if (exercise.isTimerBased) {
                Spacer(modifier = Modifier.height(32.dp))
                TimerDisplay(
                    timeLeft = timeLeft,
                    isRunning = isTimerRunning,
                    onToggle = { viewModel.toggleTimer(exercise.durationSeconds) },
                    onReset = { viewModel.resetTimer(exercise.durationSeconds) }
                )
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

        if (isFullscreen) {
            // Full-bleed, over the screen and its bars: the same stage, in the same composition.
            Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                if (presentsCharacter) {
                    heroStage(exercise, Modifier.fillMaxSize(), true)
                } else {
                    ExerciseMotionFallback(exercise, Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
fun InfoChip(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.outline
        )
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
fun TimerDisplay(
    timeLeft: Int,
    isRunning: Boolean,
    onToggle: () -> Unit,
    onReset: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "%02d:%02d".format(timeLeft / 60, timeLeft % 60),
            style = MaterialTheme.typography.displayLarge,
            fontWeight = FontWeight.Bold,
            color = if (timeLeft < 10) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FilledIconButton(
                onClick = onToggle,
                modifier = Modifier.size(64.dp),
                shape = CircleShape
            ) {
                if (isRunning) {
                    Icon(
                        painter = painterResource(R.drawable.ic_pause),
                        contentDescription = stringResource(R.string.timer_pause),
                        modifier = Modifier.size(32.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.timer_start),
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            OutlinedIconButton(
                onClick = onReset,
                modifier = Modifier.size(64.dp),
                shape = CircleShape
            ) {
                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.timer_reset))
            }
        }
    }
}

@Composable
fun DifficultyAdjustmentCard(
    adjustment: Int,
    label: String,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.difficulty_level),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = onDecrease,
                    enabled = adjustment > -2,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(text = "−", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.easier))
                }
                Button(
                    onClick = onIncrease,
                    enabled = adjustment < 2,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.harder))
                }
            }
        }
    }
}

@Composable
fun ExerciseSection(title: String, content: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.secondary
        )
        Spacer(modifier = Modifier.height(8.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ) {
            Text(
                text = content,
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}
