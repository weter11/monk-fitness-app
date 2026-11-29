package com.monkfitness.app.ui.components

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.monkfitness.app.R
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.character.CharacterFeature
import com.monkfitness.app.character.CharacterStage
import com.monkfitness.app.data.model.Exercise
import com.monkfitness.app.data.model.skeletonAnimation
import com.monkfitness.app.ui.character.ExerciseMuscleMap

@Composable
fun MonkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        shape = RoundedCornerShape(16.dp),
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            disabledContainerColor = containerColor.copy(alpha = 0.5f)
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 4.dp,
            pressedElevation = 8.dp
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            color = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.5f),
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun ExerciseVisualContent(
    exercise: Exercise,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    imagePadding: Dp = 16.dp,
    liveCharacter: Boolean = false
) {
    val skeletonAnimation = exercise.skeletonAnimation
    // The character only ever receives section indices: this is the one place that knows a motion
    // trains a named muscle, and a recomposition must not re-resolve it.
    val muscleHighlight = remember(exercise.animationId) {
        { instances: List<MuscleInstanceId> ->
            ExerciseMuscleMap.planFor(exercise.animationId, instances)
        }
    }

    if (skeletonAnimation != null) {
        // Only the active exercise view may own the live character; lists keep the 2D renderer.
        var characterUnavailable by remember(exercise.id) { mutableStateOf(false) }
        if (CharacterFeature.presentsLiveCharacter(liveCharacter, characterUnavailable)) {
            CharacterStage(
                animationId = exercise.animationId,
                modifier = modifier.padding(imagePadding),
                highlightFor = muscleHighlight,
                onUnavailable = { characterUnavailable = true }
            )
        } else {
            ExerciseAnimatedVisual(
                exerciseId = exercise.id,
                animationId = exercise.animationId,
                animation = skeletonAnimation,
                modifier = modifier.padding(imagePadding)
            )
        }
    } else {
        androidx.compose.foundation.Image(
            painter = painterResource(exercise.imageRes ?: R.drawable.ic_exercise_placeholder),
            contentDescription = null,
            modifier = modifier.padding(imagePadding),
            contentScale = contentScale
        )
    }
}

@Composable
fun ExerciseThumbnail(
    exercise: Exercise,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        ExerciseVisualContent(
            exercise = exercise,
            modifier = Modifier.fillMaxSize(),
            imagePadding = 8.dp
        )
    }
}

/**
 * The hero's height for a [width]-wide container: 4:3 of it, floored at 320 dp so a phone can read the
 * body and capped at 380 dp so a wide screen gets a card rather than a wall. Both bounds move the
 * height alone — the card keeps its full width instead of narrowing to hold the ratio.
 */
fun exerciseHeroHeight(width: Dp): Dp = (width * 0.75f).coerceIn(320.dp, 380.dp)

@Composable
fun ExerciseHeroMedia(
    exercise: Exercise,
    modifier: Modifier = Modifier,
    /** A caller that owns the height (a measured preview) pins it; null measures the width it is given. */
    height: Dp? = null,
    liveCharacter: Boolean = false,
    /** The live stage this viewport draws, when the caller owns one; it replaces the 2D preview. */
    stage: (@Composable (Modifier) -> Unit)? = null
) {
    if (height != null) {
        HeroCard(exercise, modifier.fillMaxWidth().height(height), liveCharacter, stage)
    } else {
        // Measured rather than expressed in the modifier chain: `aspectRatio` before `heightIn` leaves
        // both bounds inert, and `heightIn` before it narrows the card instead of capping the height.
        BoxWithConstraints(modifier.fillMaxWidth()) {
            HeroCard(exercise, Modifier.fillMaxWidth().height(exerciseHeroHeight(maxWidth)), liveCharacter, stage)
        }
    }
}

@Composable
private fun HeroCard(
    exercise: Exercise,
    modifier: Modifier,
    liveCharacter: Boolean,
    stage: (@Composable (Modifier) -> Unit)?
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (stage != null) {
            stage(Modifier.fillMaxSize())
        } else {
            ExerciseVisualContent(
                exercise = exercise,
                modifier = Modifier.fillMaxSize(),
                imagePadding = 16.dp,
                liveCharacter = liveCharacter
            )
        }
    }
}

/** The 2D motion a viewport draws when the live character cannot start, so its slot is never blank. */
@Composable
fun ExerciseMotionFallback(exercise: Exercise, modifier: Modifier = Modifier) {
    ExerciseVisualContent(
        exercise = exercise,
        modifier = modifier,
        imagePadding = 16.dp,
        liveCharacter = false
    )
}

@Composable
fun exerciseSummaryText(exercise: Exercise): String {
    return if (exercise.isTimerBased) {
        stringResource(R.string.seconds_format, exercise.durationSeconds)
    } else if (exercise.minReps > 0 && exercise.maxReps > 0 && exercise.minReps != exercise.maxReps) {
        stringResource(R.string.sets_reps_range_format, exercise.sets, exercise.minReps, exercise.maxReps)
    } else {
        stringResource(R.string.sets_reps_format, exercise.sets, exercise.maxReps.coerceAtLeast(exercise.reps))
    }
}

@Composable
fun exerciseRepTargetText(exercise: Exercise): String {
    return when {
        exercise.minReps > 0 && exercise.maxReps > 0 && exercise.minReps != exercise.maxReps ->
            stringResource(R.string.reps_range_format, exercise.minReps, exercise.maxReps)
        exercise.maxReps > 0 ->
            exercise.maxReps.toString()
        else ->
            exercise.reps.toString()
    }
}

@OptIn(ExperimentalAnimationApi::class)
@Composable
fun ExerciseItem(
    exercise: Exercise,
    isCompleted: Boolean,
    onInfo: () -> Unit,
    isCurrent: Boolean = false
) {
    val backgroundColor by animateColorAsState(
        targetValue = when {
            isCompleted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f)
            isCurrent -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
            else -> MaterialTheme.colorScheme.surface
        },
        label = "backgroundColor"
    )

    val borderStroke = if (isCurrent && !isCompleted) {
        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
    } else null

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = backgroundColor,
        border = borderStroke,
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExerciseThumbnail(exercise = exercise)

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(exercise.nameRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = exerciseSummaryText(exercise),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(onClick = onInfo) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = stringResource(R.string.label_description),
                        tint = MaterialTheme.colorScheme.outline
                    )
                }

                Box(
                    modifier = Modifier.size(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isCompleted) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MonkProgressIndicator(
    progress: Float,
    modifier: Modifier = Modifier
) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
        label = "progress"
    )

    Column(modifier = modifier) {
        LinearProgressIndicator(
            progress = { animatedProgress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
}
