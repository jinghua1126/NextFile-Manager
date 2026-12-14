package com.nextfile.manager.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.util.ViewMode

/**
 * The first frame: a static, read-only picture of the last file listing.
 *
 * No ViewModel, no database, no directory IO, no thumbnail decoding and no
 * click handlers. The real tree takes over two frames later (see MainActivity),
 * by which time the ViewModel has done its work off the launch path. Colours
 * still come from [PanePalette] only, so the handover does not flash a
 * different background or a different row height.
 */
@Composable
fun SnapshotFrame(data: LaunchSnapshot.Data) {
    val context = LocalContext.current
    NextFileTheme(
        accentId = Preferences.themeColor(context),
        modeKey = Preferences.themeMode(context),
    ) {
        val scheme = MaterialTheme.colorScheme
        val config = LocalConfiguration.current
        val isWide = config.screenWidthDp >= 600 ||
            config.orientation == Configuration.ORIENTATION_LANDSCAPE

        Column(Modifier.fillMaxSize().background(paneBrush(0))) {
            // Top bar: same height and fill as the real app bar.
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(PanePalette.top(scheme, 0, null)),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    stringResource(R.string.app_name),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }

            val panes = Modifier.weight(1f).fillMaxWidth()
            if (data.dualPane) {
                if (isWide) {
                    Row(panes) {
                        SnapshotPane(data.left, 0, data.viewMode, Modifier.weight(1f).fillMaxHeight())
                        VerticalDivider(
                            thickness = 1.dp,
                            color = PanePalette.divider(scheme, 1),
                        )
                        SnapshotPane(data.right, 1, data.viewMode, Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    Column(panes) {
                        SnapshotPane(data.left, 0, data.viewMode, Modifier.weight(1f).fillMaxWidth())
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = PanePalette.divider(scheme, 1),
                        )
                        SnapshotPane(data.right, 1, data.viewMode, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            } else {
                val pane = if (data.activePane == PaneKey.RIGHT) data.right else data.left
                SnapshotPane(pane, 0, data.viewMode, panes)
            }

            // Bottom bar: the tab row's footprint, painted with the same wash.
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(PanePalette.top(scheme, 1, null)),
            )
        }
    }
}

@Composable
private fun SnapshotPane(
    pane: LaunchSnapshot.Pane,
    level: Int,
    viewMode: ViewMode,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.background(paneBrush(level))) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(PanePalette.header(scheme, level, false, null))
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                pane.path,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (viewMode == ViewMode.GRID) SnapshotGrid(pane.entries)
        else {
            for (entry in pane.entries) SnapshotRow(entry, level)
        }
    }
}

/** Mirrors FileRow: 40 dp icon, 12 dp gutter, 6 dp vertical padding, hairline. */
@Composable
private fun SnapshotRow(entry: LaunchSnapshot.Entry, level: Int) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            iconFor(entry.type), null,
            modifier = Modifier.size(40.dp),
            tint = tintFor(entry.type),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            )
            Text(
                entry.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    HorizontalDivider(color = PanePalette.hairline(MaterialTheme.colorScheme, level))
}

/** Three across, same 52 dp icon and two-line name as GridItem. */
@Composable
private fun SnapshotGrid(entries: List<LaunchSnapshot.Entry>) {
    for (row in entries.chunked(3)) {
        Row(Modifier.fillMaxWidth()) {
            for (entry in row) {
                Column(
                    Modifier
                        .weight(1f)
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        iconFor(entry.type), null,
                        modifier = Modifier.size(52.dp),
                        tint = tintFor(entry.type),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        entry.name,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
