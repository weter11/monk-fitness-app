package com.monkfitness.app.character

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The live viewport's controls: one state pill over the lower edge of the frame, and the secondary
 * controls — body, camera, layers, look and room — folded behind it.
 *
 * The card's viewport is the exercise, so nothing but the pill, one layer switch and the expand
 * button sits over it until the user asks for more. The fullscreen viewport has the height to keep the
 * whole bar open, and does. Labels are the presets' own ids, the vocabulary the telemetry line prints,
 * so the screen and the readout cannot drift into two names for one thing.
 */
@Composable
internal fun CharacterControlStrip(
    session: CharacterSession,
    preset: CharacterPreset,
    appearance: Appearance,
    environment: CharacterEnvironment,
    camera: CameraPreset,
    paused: Boolean,
    state: CharacterControlsState,
    fullscreen: Boolean,
    onPreset: (CharacterPreset) -> Unit,
    onHairStyle: (HairStyle) -> Unit,
    onHairColor: (HairColor) -> Unit,
    onSkin: (SkinTone) -> Unit,
    onApparel: (ApparelSet) -> Unit,
    onEnvironment: (CharacterEnvironment) -> Unit,
    onCamera: (CameraPreset) -> Unit,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier
) {
    val layers = session.layers
    var showsMuscles by remember(session) { mutableStateOf(layers.selection.showsAnyLayer) }
    DisposableEffect(session) {
        onDispose(layers.observeSelection { showsMuscles = layers.selection.showsAnyLayer })
    }
    // A fullscreen viewport has room for the whole bar; the card shows it only when asked for.
    val open = fullscreen || state.expanded
    val summary = "${if (open) "\u25BE" else "\u25B8"} ${preset.label} · ${camera.id}" +
        " · ${appearance.hairStyle.id} · ${appearance.apparel.id} · ${environment.id}"

    Column(
        modifier = modifier
            .background(Color(0xD90B0F14), RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = summary,
                color = Color(0xFFB4C8DC),
                fontSize = 10.sp,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .clickable(enabled = !fullscreen) { state.toggle() }
                    .padding(vertical = 8.dp)
            )
            // The one control worth one tap from the card: hide the body and show the muscles, or back.
            // Offered only when the build has a layer to reveal, because the switch alone would just
            // make the body translucent over nothing.
            if (CharacterFeature.isEnabled) {
                StripChip(if (showsMuscles) "muscles" else "skin", selected = showsMuscles) {
                    layers.setMusclesVisible(!showsMuscles)
                }
            }
            StripChip(if (paused) "play" else "pause", selected = paused, onClick = onTogglePause)
        }
        // The body is one tap away on every layout: it is the first thing a viewer changes, and a
        // chip behind the fold meant the monk could only be reached with two taps or a debug intent.
        ChipRow {
            CharacterPreset.entries.forEach { candidate ->
                StripChip(candidate.label, candidate == preset) { onPreset(candidate) }
            }
        }
        if (!open) return@Column

        ChipRow {
            CameraPreset.entries.forEach { candidate ->
                StripChip(candidate.id, candidate == camera) { onCamera(candidate) }
            }
            CharacterEnvironment.entries.forEach { candidate ->
                StripChip(candidate.id, candidate == environment) { onEnvironment(candidate) }
            }
        }
        ChipRow {
            HairStyle.entries.forEach { style ->
                StripChip(style.id, style == appearance.hairStyle) { onHairStyle(style) }
            }
        }
        ChipRow {
            HairColor.entries.forEach { colour ->
                StripChip(
                    label = colour.id,
                    selected = appearance.hairStyle != HairStyle.NONE && colour == appearance.hairColor,
                    tint = Color(
                        red = (colour.red * 2.6f).coerceIn(0f, 1f),
                        green = (colour.green * 2.6f).coerceIn(0f, 1f),
                        blue = (colour.blue * 2.6f).coerceIn(0f, 1f)
                    )
                ) { onHairColor(colour) }
            }
            SkinTone.entries.forEach { tone ->
                StripChip(tone.id, tone == appearance.skinTone) { onSkin(tone) }
            }
            ApparelSet.entries.forEach { set ->
                StripChip(set.id, set == appearance.apparel) { onApparel(set) }
            }
        }
    }
}

/** One scrolling row: the strip is wider than a phone, so a row scrolls rather than wraps. */
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = { content() }
    )
}

@Composable
private fun StripChip(
    label: String,
    selected: Boolean,
    tint: Color = Color.Unspecified,
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = Modifier.height(32.dp),
        label = { Text(label, fontSize = 10.sp, color = tint) }
    )
}
