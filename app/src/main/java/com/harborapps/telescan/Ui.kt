package com.harborapps.telescan

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Colours from the workbench: blued steel, a brushed steel rule, and tape-measure yellow. */
val Ink = Color(0xFF17303D); val InkSoft = Color(0xFF244656); val Steel = Color(0xFFDCE4E7); val Paper = Color(0xFFF4F7F8); val Mid = Color(0xFF4D6671); val Tape = Color(0xFFF7C325); val Mark = Color(0xFFB93A2B); val Pale = Color(0xFFBFD0D7)
val Rule = FontFamily(Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Bold), Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Normal))

@Composable fun TeleTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = lightColorScheme(primary = Ink, onPrimary = Paper, secondary = Tape, onSecondary = Ink, background = Steel, onBackground = Ink, surface = Paper, onSurface = Ink, surfaceVariant = Steel, onSurfaceVariant = Mid, error = Mark, primaryContainer = Tape, onPrimaryContainer = Ink, secondaryContainer = Tape, onSecondaryContainer = Ink, outline = Mid, surfaceContainerHigh = Paper, surfaceContainer = Paper),
    typography = Typography(headlineLarge = TextStyle(fontFamily = Rule, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 38.sp), headlineSmall = TextStyle(fontFamily = Rule, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 27.sp), titleMedium = TextStyle(fontFamily = Rule, fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 23.sp), bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp), bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp), labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 15.sp)),
    content = content)

@Composable fun Primary(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) = Button(onClick, modifier.heightIn(min = 52.dp), enabled, RoundedCornerShape(6.dp), ButtonDefaults.buttonColors(containerColor = Tape, contentColor = Ink, disabledContainerColor = Pale, disabledContentColor = Mid)) { Text(text, style = MaterialTheme.typography.titleMedium) }
@Composable fun Quiet(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, dark: Boolean = false, onClick: () -> Unit) = TextButton(onClick, modifier.heightIn(min = 48.dp), enabled, RoundedCornerShape(6.dp), ButtonDefaults.textButtonColors(contentColor = if (dark) Paper else Ink, disabledContentColor = Mid)) { Text(text, style = MaterialTheme.typography.labelLarge) }

@Composable fun TopLine(title: String, dark: Boolean = false, onBack: () -> Unit, action: (@Composable () -> Unit)? = null) = Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    val c = if (dark) Paper else Ink
    Box(Modifier.size(52.dp).clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClickLabel = "Go back", onClick = onBack), contentAlignment = Alignment.Center) { Canvas(Modifier.size(18.dp)) { val s = 2.4.dp.toPx(); drawLine(c, Offset(size.width * .7f, 0f), Offset(size.width * .2f, size.height / 2), s); drawLine(c, Offset(size.width * .2f, size.height / 2), Offset(size.width * .7f, size.height), s) } }
    Text(title, Modifier.weight(1f), color = c, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis); action?.invoke()
}

/** The scan's progress, drawn as a tape measure paying out: one small tick per photo, a number every ten. */
@Composable fun TapeStrip(count: Int, turn: Float, goal: Int, modifier: Modifier = Modifier) { val tm = rememberTextMeasurer()
    Canvas(modifier.fillMaxWidth().height(46.dp)) { val total = maxOf(goal, count + 6); val step = size.width / total; val end = (count + turn) * step
        drawRect(InkSoft, size = size); drawRect(Tape, size = Size(end, size.height)); drawRect(Mark, Offset(end, 0f), Size(3.dp.toPx(), size.height))
        for (i in 1..total) { val x = i * step; val on = x <= end; val c = if (on) Ink else Mid; drawLine(c, Offset(x, 0f), Offset(x, size.height * if (i % 10 == 0) .55f else if (i % 5 == 0) .42f else .26f), 1.4.dp.toPx())
            if (i % 10 == 0) { val t = tm.measure("$i", TextStyle(fontFamily = Rule, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = c)); val tx = x - t.size.width - 3.dp.toPx(); if (tx > 0) drawText(t, topLeft = Offset(tx, size.height - t.size.height - 1.dp.toPx())) } } } }

@Composable fun Choice(options: List<String>, selected: Int, modifier: Modifier = Modifier, dark: Boolean = false, onPick: (Int) -> Unit) = Row(modifier.clip(RoundedCornerShape(6.dp)).background(if (dark) InkSoft else Paper)) {
    options.forEachIndexed { i, o -> Box(Modifier.weight(1f).heightIn(min = 46.dp).background(if (i == selected) Tape else Color.Transparent).clickable(role = Role.Tab) { onPick(i) }.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) { Text(o, color = if (i == selected) Ink else if (dark) Pale else Mid, style = MaterialTheme.typography.labelLarge, maxLines = 1) } } }
