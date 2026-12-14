package com.nextfile.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R

/**
 * One slot of a bottom selection bar.
 *
 * Pass `Modifier.weight(1f)` as [modifier]: every slot then takes an equal share
 * of the row. That is the whole point of this component — the bars used to place
 * their slots side by side at their *intrinsic* width with `SpaceEvenly`, so a
 * language with long labels (German "Alle auswählen / Ausschneiden", French
 * "Tout sélectionner", Spanish "Seleccionar todo") produced a row wider than the
 * screen. The overflow was clipped at the end, which is why the last slot (更多)
 * was simply missing outside Chinese and English: the button was there, just
 * off-screen.
 *
 * Labels wrap to two lines and ellipsize on their own line, so the set of
 * buttons is the same in every language and the bar never spills over.
 */
@Composable
fun SelectionAction(
    icon: ImageVector,
    labelRes: Int,
    tint: Color,
    modifier: Modifier = Modifier,
    labelColor: Color = Color.Unspecified,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 1.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The icon sits in a fixed 24 dp box and the row aligns its slots to the
        // top, so every icon shares one baseline. Centring each slot instead
        // made a one-line label (中文 "复制") and a two-line one (de "Alle
        // auswählen") sit at different heights — the icons came out staggered
        // in German, French, Spanish and Japanese.
        Box(Modifier.height(24.dp), contentAlignment = Alignment.Center) {
            Icon(icon, stringResource(labelRes), tint = tint)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(labelRes),
            style = MaterialTheme.typography.labelSmall,
            color = labelColor,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The row itself: no `SpaceEvenly`, the slots divide the width via weight. */
@Composable
fun SelectionBarRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        // Top, not centre: the slots have different heights once a label wraps,
        // and centring them is what staggered the icons.
        verticalAlignment = Alignment.Top,
        content = content,
    )
}

/**
 * The bar around [SelectionBarRow]: one surface colour, one header, one padding.
 *
 * Four screens (files, categories, network, search) each drew this by hand and
 * they had drifted apart: the network bar was a tonal `Surface` with shadow and
 * elevation (so it composited against the list behind it and came out a
 * different shade), the category bar had no "N selected" line at all, and the
 * label colours were three different palette entries. Same structure now, so
 * switching pages does not change the bar's look or its height.
 *
 * [count] is null only for bars that genuinely have nothing to count.
 */
@Composable
fun SelectionBarSurface(
    count: Int?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier,
        // Opaque and pane-derived: a tonal surface would composite against
        // whatever list is scrolled underneath and shift colour.
        color = paneHeader(true, 1),
        contentColor = paneHeaderContent(true),
    ) {
        Column {
            if (count != null) {
                Text(
                    stringResource(R.string.item_selected_count, count),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // One line, ellipsised: at a large system font the old
                    // unbounded text wrapped and pushed the row down by a whole
                    // line, which is a second way the bars looked uneven.
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                )
            }
            content()
        }
    }
}
