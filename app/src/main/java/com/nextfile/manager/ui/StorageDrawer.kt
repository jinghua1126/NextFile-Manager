package com.nextfile.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.util.AppVersion
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.StorageUtils

/** Navigation drawer: storage roots + shortcuts. */
@Composable
fun StorageDrawer(
    vm: MainViewModel,
    onOpenTab: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val roots = remember { StorageUtils.getRoots() }
    // A drawer sheet does not scroll on its own. `verticalScroll` alone is not
    // enough either: a plain Column child is measured with an *unbounded*
    // height, so the scroll viewport would grow to match the content and the
    // scroll range would stay zero — the bottom rows would still be clipped.
    // `weight` is what gives the scrolling child a finite viewport. On a
    // tablet in landscape, in split screen, or with a large font, the shortcut
    // list is taller than that viewport and "Settings" (the last row) used to
    // be unreachable with no way to scroll to it.
    ModalDrawerSheet(modifier = Modifier.fillMaxHeight()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                Icon(
                    Icons.Outlined.Folder, null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.about_version, AppVersion.name(context)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()
            // System dashboard sits above the storage roots: it is a "read the
            // device" page, not a place inside the filesystem.
            DrawerRow(Icons.Outlined.Info, stringResource(R.string.nav_system), null) {
                onOpenTab(5)
                onClose()
            }
            Text(
                stringResource(R.string.storage_roots),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            roots.forEach { root ->
                val free = StorageUtils.freeSpace(root)
                val total = StorageUtils.totalSpace(root)
                DrawerRow(
                    icon = Icons.Outlined.Storage,
                    title = StorageUtils.name(root, context),
                    subtitle = if (total > 0) "${Formats.size(free)} / ${Formats.size(total)}" else null,
                    onClick = {
                        vm.navigate(vm.activePane, root.absolutePath)
                        onClose()
                    },
                )
            }
            HorizontalDivider()
            DrawerRow(Icons.Outlined.Cloud, stringResource(R.string.nav_network), null) {
                onOpenTab(1)
                onClose()
            }
            DrawerRow(Icons.Outlined.Category, stringResource(R.string.nav_categories), null) {
                onOpenTab(2)
                onClose()
            }
            DrawerRow(Icons.Outlined.Star, stringResource(R.string.nav_favorites), null) {
                onOpenTab(4)
                onClose()
            }
            DrawerRow(Icons.Outlined.Search, stringResource(R.string.nav_search), null) {
                onOpenTab(3)
                onClose()
            }
            DrawerRow(Icons.Outlined.Send, stringResource(R.string.nav_localsend), null) {
                onOpenTab(8)
                onClose()
            }
            DrawerRow(Icons.Outlined.DeleteSweep, stringResource(R.string.nav_recycle), null) {
                onOpenTab(6)
                onClose()
            }
            DrawerRow(Icons.Outlined.Settings, stringResource(R.string.nav_settings), null) {
                onOpenTab(7)
                onClose()
            }
        }
    }
}

@Composable
private fun DrawerRow(icon: ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
