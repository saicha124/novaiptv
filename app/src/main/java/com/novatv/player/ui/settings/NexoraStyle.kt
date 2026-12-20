package com.novatv.player.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Palette & composants de réglages repris du design Nexora TV (vionix_native) :
 * cartes sombres à bordure translucide, focus D-pad net en bleu électrique,
 * en-tête dégradé bleu→violet, et listes déroulantes inline auto-focusées.
 */
object NexoraColors {
    val Bg = Color(0xFF0A0A0F)
    val BgCard = Color(0xFF12121A)
    val BgElevated = Color(0xFF1A1A25)
    val BgSurface = Color(0xFF16161F)
    val Blue = Color(0xFF007AFF)
    val Violet = Color(0xFF8B5CF6)
    val Cyan = Color(0xFF00D4FF)
    val Green = Color(0xFF10B981)
    val Red = Color(0xFFEF4444)
    val Orange = Color(0xFFF59E0B)
    val GlassBorder = Color(0x18FFFFFF)
    val TextPrimary = Color(0xFFEEEEF0)
    val TextSecondary = Color(0xFF8888A0)
    val TextMuted = Color(0xFF666682)

    fun accentFromId(id: String): Color = when (id) {
        "cyan" -> Cyan
        "violet" -> Violet
        "gold" -> Color(0xFFFFD700)
        "green" -> Green
        "red" -> Red
        else -> Blue
    }

    fun bgFromTheme(themeId: String, oled: Boolean): Color = when {
        oled || themeId == "oled" -> Color(0xFF000000)
        else -> Bg
    }
}

/**
 * Contour de focus visible à la télécommande. À placer avant le cliquable
 * (bouton, Surface, carte…) pour que l'état de focus soit bien observé.
 */
@Composable
fun Modifier.tvFocusBorder(
    accent: Color,
    shape: Shape = RoundedCornerShape(10.dp),
    idleWidth: Dp = 0.dp,
    idleColor: Color = Color.Transparent,
    focusedWidth: Dp = 2.dp
): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .border(
            width = if (focused) focusedWidth else idleWidth,
            color = if (focused) accent else idleColor,
            shape = shape
        )
}

/** Bouton d'icône avec contour et fond visibles quand la télécommande le sélectionne. */
@Composable
fun NexoraIconButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String?,
    tint: Color,
    accent: Color = NexoraColors.Blue,
    enabled: Boolean = true
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) accent else Color.Transparent,
                shape = shape
            )
            .background(
                color = if (focused) accent.copy(alpha = 0.28f) else Color.Transparent,
                shape = shape
            )
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = if (focused) Color.White else tint
        )
    }
}

@Composable
fun NexoraHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color = NexoraColors.Blue,
    trailing: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.horizontalGradient(
                    listOf(accent.copy(alpha = 0.14f), NexoraColors.Violet.copy(alpha = 0.06f))
                )
            )
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(
                    Brush.linearGradient(listOf(accent, NexoraColors.Violet)),
                    RoundedCornerShape(10.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = NexoraColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = NexoraColors.TextSecondary, fontSize = 12.sp)
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun SettSection(title: String, accent: Color = NexoraColors.Blue) {
    Text(
        text = title,
        color = accent,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp,
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 6.dp)
    )
}

@Composable
fun SettToggle(
    label: String,
    checked: Boolean,
    icon: ImageVector,
    subtitle: String? = null,
    accent: Color = NexoraColors.Blue,
    onChange: (Boolean) -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    Surface(
        onClick = { onChange(!checked) },
        color = if (isFocused) NexoraColors.BgElevated else NexoraColors.BgCard,
        shape = RoundedCornerShape(10.dp),
        border = if (isFocused) BorderStroke(1.5.dp, accent) else BorderStroke(1.dp, NexoraColors.GlassBorder),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .onFocusChanged { isFocused = it.isFocused }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (checked || isFocused) accent else NexoraColors.TextMuted,
                modifier = Modifier.size(21.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = NexoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = NexoraColors.TextSecondary, fontSize = 11.5.sp)
                }
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = checked,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = accent,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = NexoraColors.BgElevated,
                    uncheckedThumbColor = NexoraColors.TextSecondary
                )
            )
        }
    }
}

@Composable
fun SettAction(
    label: String,
    subtitle: String? = null,
    icon: ImageVector,
    iconTint: Color = NexoraColors.Blue,
    value: String? = null,
    showChevron: Boolean = true,
    accent: Color = NexoraColors.Blue,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        color = if (isFocused) NexoraColors.BgElevated else NexoraColors.BgCard,
        shape = RoundedCornerShape(10.dp),
        border = if (isFocused) BorderStroke(1.5.dp, accent) else BorderStroke(1.dp, NexoraColors.GlassBorder),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .onFocusChanged { isFocused = it.isFocused }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = NexoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = NexoraColors.TextSecondary, fontSize = 11.5.sp)
                }
            }
            if (!value.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(value, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            if (showChevron) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = if (isFocused) accent else NexoraColors.TextMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
fun SettChoice(
    label: String,
    current: String,
    options: List<String>,
    icon: ImageVector? = null,
    subtitle: String? = null,
    accent: Color = NexoraColors.Blue,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var isHeaderFocused by remember { mutableStateOf(false) }
    val selectedFocusRequester = remember { FocusRequester() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
    ) {
        Surface(
            onClick = { expanded = !expanded },
            color = if (isHeaderFocused) NexoraColors.BgElevated else NexoraColors.BgCard,
            shape = RoundedCornerShape(10.dp),
            border = if (isHeaderFocused || expanded) BorderStroke(1.5.dp, accent) else BorderStroke(1.dp, NexoraColors.GlassBorder),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { isHeaderFocused = it.isFocused }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = if (isHeaderFocused || expanded) accent else NexoraColors.TextMuted,
                        modifier = Modifier.size(21.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(label, color = NexoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, color = NexoraColors.TextSecondary, fontSize = 11.5.sp)
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(current, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(6.dp))
                Icon(
                    if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = if (isHeaderFocused || expanded) accent else NexoraColors.TextMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (expanded) {
            LaunchedEffect(Unit) {
                runCatching { selectedFocusRequester.requestFocus() }
            }
            Spacer(Modifier.height(4.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                options.forEach { opt ->
                    var isOptFocused by remember { mutableStateOf(false) }
                    val isSelected = opt == current
                    Surface(
                        onClick = {
                            onSelect(opt)
                            expanded = false
                        },
                        color = when {
                            isOptFocused -> accent.copy(alpha = 0.28f)
                            isSelected -> accent.copy(alpha = 0.12f)
                            else -> NexoraColors.BgSurface
                        },
                        shape = RoundedCornerShape(8.dp),
                        border = when {
                            isOptFocused -> BorderStroke(1.5.dp, accent)
                            isSelected -> BorderStroke(1.dp, accent.copy(alpha = 0.55f))
                            else -> BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (isSelected) Modifier.focusRequester(selectedFocusRequester) else Modifier)
                            .onFocusChanged { isOptFocused = it.isFocused }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                opt,
                                color = if (isSelected || isOptFocused) Color.White else NexoraColors.TextSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected || isOptFocused) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.weight(1f)
                            )
                            if (isSelected) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
fun NxField(
    label: String,
    value: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    placeholder: String = "",
    visualTransformation: VisualTransformation = VisualTransformation.None,
    accent: Color = NexoraColors.Blue,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = if (placeholder.isNotBlank()) ({ Text(placeholder, color = NexoraColors.TextMuted) }) else null,
        singleLine = true,
        visualTransformation = visualTransformation,
        modifier = modifier,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = accent,
            unfocusedBorderColor = NexoraColors.GlassBorder,
            focusedLabelColor = accent,
            unfocusedLabelColor = NexoraColors.TextSecondary,
            cursorColor = accent,
            focusedTextColor = NexoraColors.TextPrimary,
            unfocusedTextColor = NexoraColors.TextPrimary,
            focusedContainerColor = NexoraColors.BgCard,
            unfocusedContainerColor = NexoraColors.BgCard
        ),
        shape = RoundedCornerShape(10.dp)
    )
}
