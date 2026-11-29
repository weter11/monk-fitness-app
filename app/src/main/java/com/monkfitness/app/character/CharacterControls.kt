package com.monkfitness.app.character

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
 * The controls the live viewport carries by default: the body, the haircut and its colour, the tone,
 * the garment, the room, and the X-ray muscle layer — one strip over the lower edge of the frame.
 *
 * It is deliberately not the debug overlay: no readout, no per-head table, no sliders — three rows of
 * chips a thumb can reach while the exercise animates, and a header that folds the strip away. The
 * labels are the presets' own ids, the same vocabulary the readout prints, so what the screen offers
 * and what the telemetry says the session draws cannot drift into two names for one thing.
 */
@Composable
internal fun CharacterControlStrip(
    session: CharacterSession,
    preset: CharacterPreset,
    appearance: Appearance,
    environment: CharacterEnvironment,
    state: CharacterControlsState,
    onPreset: (CharacterPreset) -> Unit,
    onHairStyle: (HairStyle) -> Unit,
    onHairColor: (HairColor) -> Unit,
    onSkin: (SkinTone) -> Unit,
    onApparel: (ApparelSet) -> Unit,
    onEnvironment: (CharacterEnvironment) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(state.expanded) }
    val layers = session.layers
    var showsMuscles by remember(session) { mutableStateOf(layers.selection.showsAnyLayer) }
    DisposableEffect(session) {
        onDispose(layers.observeSelection { showsMuscles = layers.selection.showsAnyLayer })
    }
    // Tokens, not copy: the header repeats the ids the readout prints, so nothing here needs a
    // translation that could disagree with the telemetry line beside it.
    val summary = "${if (expanded) "\u25BE" else "\u25B8"} ${preset.label} · ${appearance.hairStyle.id}" +
        " · ${appearance.apparel.id} · ${appearance.skinTone.id} · ${environment.id}"

    Column(
        modifier = modifier
            .background(Color(0xD90B0F14), RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = state.toggle() },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = summary,
                color = Color(0xFFB4C8DC),
                fontSize = 10.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
        }
        if (!expanded) return@Column

        ChipRow {
            CharacterPreset.entries.forEach { candidate ->
                StripChip(candidate.label, candidate == preset) { onPreset(candidate) }
            }
            CharacterEnvironment.entries.forEach { candidate ->
                StripChip(candidate.id, candidate == environment) { onEnvironment(candidate) }
            }
        }
        ChipRow {
            HairStyle.entries.forEach { style ->
                StripChip(style.id, style == appearance.hairStyle) { onHairStyle(style) }
            }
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
        }
        ChipRow {
            SkinTone.entries.forEach { tone ->
                StripChip(tone.id, tone == appearance.skinTone) { onSkin(tone) }
            }
            ApparelSet.entries.forEach { set ->
                StripChip(set.id, set == appearance.apparel) { onApparel(set) }
            }
            // A build without the muscle layers draws none, so the switch would only make the body
            // translucent over nothing; it is offered exactly when there is a layer to reveal.
            if (CharacterFeature.isEnabled) {
                StripChip("skin", !showsMuscles) { layers.setMusclesVisible(false) }
                StripChip("muscles", showsMuscles) { layers.setMusclesVisible(true) }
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
