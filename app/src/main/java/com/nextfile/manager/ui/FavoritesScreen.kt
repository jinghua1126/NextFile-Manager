package com.nextfile.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.Formats
import java.io.File

/** Sentinel for the fixed "常用" group. It starts with NUL so it can never
 *  collide with a tag the user types. */
private const val TAG_FREQUENT = "\u0000frequent"

/** Favorites tab: local + network entries in one list (badged), shared tags. */
@Composable
fun FavoritesScreen(
    vm: MainViewModel,
    onOpenDir: (String) -> Unit,
    onOpenNet: (NetFavorite) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // null = all favorites, "" = uncategorized, other = specific tag
    var selectedTag by remember { mutableStateOf<String?>(null) }
    var tagTarget by remember { mutableStateOf<String?>(null) }
    var tagTargetNet by remember { mutableStateOf<NetFavorite?>(null) }
    var newTagLocal by remember { mutableStateOf<String?>(null) }
    var newTagNet by remember { mutableStateOf<NetFavorite?>(null) }
    var deleteTarget by remember { mutableStateOf<String?>(null) }
    var netDeleteTarget by remember { mutableStateOf<NetFavorite?>(null) }
    var showNewTagDialog by remember { mutableStateOf(false) }
    var newTagName by remember { mutableStateOf("") }

    // Tag chips come from BOTH local (path->tag) and network (fav.tag) favorites.
    val tags = remember(vm.favoriteTags, vm.netFavorites) {
        (vm.favoriteTags.values + vm.netFavorites.mapNotNull { it.tag })
            .filter { it.isNotBlank() }
            .toSortedSet()
            .toList()
    }

    val filtered = remember(vm.favorites, selectedTag, vm.favoriteTags, vm.frequentFavoriteKeys) {
        when (selectedTag) {
            null -> vm.favorites
            // 常用 is derived from open counts; the item keeps its own tag too.
            TAG_FREQUENT -> vm.favorites.filter { it in vm.frequentFavoriteKeys }
            "" -> vm.favorites.filter { vm.favoriteTags[it].isNullOrBlank() }
            else -> vm.favorites.filter { vm.favoriteTags[it] == selectedTag }
        }
    }

    val netFiltered = remember(vm.netFavorites, selectedTag, vm.frequentFavoriteKeys) {
        when (selectedTag) {
            null -> vm.netFavorites
            TAG_FREQUENT -> vm.netFavorites.filter { it.key in vm.frequentFavoriteKeys }
            "" -> vm.netFavorites.filter { it.tag.isNullOrBlank() }
            else -> vm.netFavorites.filter { it.tag == selectedTag }
        }
    }

    Column(modifier.fillMaxSize()) {
        // Favorites is a main tab (bottom navigation already labels it), so
        // the in-page title row was removed to avoid a duplicated "收藏".

        if (vm.favorites.isEmpty() && vm.netFavorites.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Outlined.Star, null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.outlineVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.favorites_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
        // ---- Tag chips (plain Row + horizontal scroll, NO LazyRow: a second
        // subcomposition changing in the same frame as the list is what
        // corrupts the composition stack on old Compose runtimes) ----
        if (vm.favorites.isNotEmpty() || vm.netFavorites.isNotEmpty()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TagChip(
                stringResource(R.string.favorite_tag_all),
                selectedTag == null,
                onClick = { selectedTag = null },
            )
            // Fixed group: filled automatically from open counts, never
            // assigned by hand and never removes an item from its own tag.
            TagChip(
                stringResource(R.string.favorite_tag_frequent),
                selectedTag == TAG_FREQUENT,
                onClick = { selectedTag = TAG_FREQUENT },
            )
            TagChip(
                stringResource(R.string.favorite_tag_none),
                selectedTag == "",
                onClick = { selectedTag = "" },
            )
            tags.forEach { tag ->
                TagChip(
                    tag,
                    selectedTag == tag,
                    onClick = { selectedTag = tag },
                )
            }
        }
        }

        // ---- Favorites list (local + network merged, no section header) ----
        // Empty state lives INSIDE the LazyColumn: removing the LazyColumn
        // (subcomposition) from the tree in the same frame the chips change
        // is what corrupts the composition stack. With the empty state as an
        // item, the LazyColumn is never disposed, only its items change.
        LazyColumn(Modifier.weight(1f)) {
            if (filtered.isEmpty() && netFiltered.isEmpty()) {
                item {
                    Box(
                        Modifier.fillParentMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(
                                if (selectedTag == TAG_FREQUENT) R.string.favorite_frequent_empty
                                else R.string.favorite_tag_none
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                items(filtered, key = { it }) { path ->
                    // `exists` is checked on every composition (a stat on a row
                    // that is on screen is free) and is part of the remember
                    // key: otherwise a file deleted from this row's own menu
                    // kept its old FileItem and still looked openable.
                    val exists = File(path).exists()
                    val item = remember(path, exists) {
                        if (exists) FileItem.from(File(path)) else null
                    }
                    val tagOf = remember(path, vm.favoriteTags) { vm.favoriteTags[path] }
                    Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = item != null) {
                            if (item != null) {
                                // Counts one "use": this is what promotes the
                                // entry into 常用 after enough opens.
                                vm.noteFavoriteOpen(path)
                                if (item.isDir) onOpenDir(path) else vm.openPath(path)
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item != null) {
                        FileIcon(item, 36.dp)
                    } else {
                        Icon(
                            Icons.Outlined.Star, null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            item?.name ?: File(path).name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (item == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            path,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (item != null && !item.isDir) {
                        Text(
                            Formats.size(item.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    // Source badge: local favorites carry a "local" tag.
                    Text(
                        stringResource(R.string.fav_local_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(paneChip())
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    // Tag button (plain text, no chip background)
                    IconButton(onClick = { tagTarget = path }) {
                        Text(
                            tagOf ?: stringResource(R.string.favorite_tag_none),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (tagOf == null) MaterialTheme.colorScheme.outline
                            else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    IconButton(onClick = { deleteTarget = path }) {
                        Icon(
                            Icons.Outlined.Close, null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // No per-item menu here on purpose: the favorites list is a
                    // shortlist, not a file manager. Opening (row tap), tagging
                    // and removing from favorites (the ✕) are the only actions;
                    // rename/delete/share live in the file pages, so a stray tap
                    // cannot delete the real file from a list that only meant to
                    // "unpin" it.
                }
            }
            }
            // ---- Network favorites (merged into the same list, no header) ----
            items(netFiltered, key = { it.key }) { fav ->
                NetFavRow(
                    vm, fav,
                    onOpenNet = {
                        vm.noteFavoriteOpen(fav.key)
                        onOpenNet(fav)
                    },
                    onTag = { tagTargetNet = fav },
                    onDelete = { netDeleteTarget = fav },
                )
            }
        }
    }
    }

    // ---- Remove-from-favorites confirmation ----
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.favorite_remove_message)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.removeFavorite(deleteTarget!!)
                    deleteTarget = null
                }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    // ---- Remove-from-network-favorites confirmation ----
    if (netDeleteTarget != null) {
        AlertDialog(
            onDismissRequest = { netDeleteTarget = null },
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.favorite_remove_message)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.removeNetFavorite(netDeleteTarget!!)
                    netDeleteTarget = null
                }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { netDeleteTarget = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    // ---- Network favorite target unreachable (expired) ----
    if (vm.netFavExpired != null) {
        AlertDialog(
            onDismissRequest = { vm.resolveNetFavExpired(false) },
            title = { Text(stringResource(R.string.fav_net_expired_title)) },
            text = { Text(stringResource(R.string.fav_net_expired_msg)) },
            confirmButton = {
                TextButton(onClick = { vm.resolveNetFavExpired(true) }) {
                    Text(
                        stringResource(R.string.fav_net_expired_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.resolveNetFavExpired(false) }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    // ---- Tag picker for a specific item ----
    if (tagTarget != null) {
        val current = vm.favoriteTags[tagTarget]
        // Snapshot the tag list at open time: the dialog must not re-structure
        // its content in the same frame it is disposed (subcomposition stack
        // corruption on old Compose runtimes).
        val dialogTags = remember(tagTarget) { vm.favoriteTags.values.toSortedSet().toList() }
        AlertDialog(
            onDismissRequest = { tagTarget = null },
            title = { Text(stringResource(R.string.favorite_tag_set)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Plain Row + horizontal scroll instead of FlowRow:
                    // FlowRow is built on SubcomposeLayout and can race with
                    // dialog disposal (composition-stack corruption). A regular
                    // Row has no subcomposition at all.
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TagChip(
                            stringResource(R.string.favorite_tag_none),
                            current == null,
                            onClick = {
                                val p = tagTarget ?: return@TagChip
                                tagTarget = null
                                vm.setFavoriteTag(p, null)
                            },
                        )
                        dialogTags.forEach { t ->
                            TagChip(
                                t,
                                current == t,
                                onClick = {
                                    val p = tagTarget ?: return@TagChip
                                    tagTarget = null
                                    vm.setFavoriteTag(p, t)
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = {
                        newTagLocal = tagTarget
                        tagTarget = null
                        newTagName = ""
                        showNewTagDialog = true
                    }) {
                        Text(stringResource(R.string.favorite_tag_new))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tagTarget = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    // ---- Tag picker for a network favorite ----
    if (tagTargetNet != null) {
        val fav = tagTargetNet!!
        val current = fav.tag
        // Snapshot the merged tag list at open time (same anti-corruption rule
        // as the local dialog).
        val dialogTags = remember(tagTargetNet) {
            (vm.favoriteTags.values + vm.netFavorites.mapNotNull { it.tag })
                .filter { it.isNotBlank() }
                .toSortedSet()
                .toList()
        }
        AlertDialog(
            onDismissRequest = { tagTargetNet = null },
            title = { Text(stringResource(R.string.favorite_tag_set)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TagChip(
                            stringResource(R.string.favorite_tag_none),
                            current == null,
                            onClick = {
                                val f = tagTargetNet ?: return@TagChip
                                tagTargetNet = null
                                vm.setNetFavoriteTag(f, null)
                            },
                        )
                        dialogTags.forEach { t ->
                            TagChip(
                                t,
                                current == t,
                                onClick = {
                                    val f = tagTargetNet ?: return@TagChip
                                    tagTargetNet = null
                                    vm.setNetFavoriteTag(f, t)
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = {
                        newTagNet = tagTargetNet
                        tagTargetNet = null
                        newTagName = ""
                        showNewTagDialog = true
                    }) {
                        Text(stringResource(R.string.favorite_tag_new))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { tagTargetNet = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    // ---- New tag dialog ----
    if (showNewTagDialog) {
        AlertDialog(
            onDismissRequest = { showNewTagDialog = false },
            title = { Text(stringResource(R.string.favorite_tag_new)) },
            text = {
                OutlinedTextField(
                    value = newTagName,
                    onValueChange = { newTagName = it },
                    label = { Text(stringResource(R.string.favorite_tag_name_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = newTagName.trim()
                        if (name.isNotEmpty()) {
                            val nf = newTagNet
                            val lf = newTagLocal
                            if (nf != null) vm.setNetFavoriteTag(nf, name)
                            else if (lf != null) vm.setFavoriteTag(lf, name)
                        }
                        newTagLocal = null
                        newTagNet = null
                        showNewTagDialog = false
                    },
                    enabled = newTagName.trim().isNotEmpty(),
                ) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewTagDialog = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
    }
}

/** One row of a network favorite: icon, name + share/path, "network" badge, tag, delete. */
@Composable
private fun NetFavRow(
    vm: MainViewModel,
    fav: NetFavorite,
    onOpenNet: (NetFavorite) -> Unit,
    onTag: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpenNet(fav) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (fav.isDir) Icons.Outlined.Folder else Icons.Outlined.InsertDriveFile,
            null,
            modifier = Modifier.size(36.dp),
            tint = if (fav.isDir) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                fav.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "${fav.share.name} · ${fav.remotePath}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.fav_net_badge),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(paneChip(accent = true))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        // Tag button (same plain-text style as local favorites)
        IconButton(onClick = onTag) {
            Text(
                fav.tag ?: stringResource(R.string.favorite_tag_none),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                color = if (fav.tag == null) MaterialTheme.colorScheme.outline
                else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Outlined.Close, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Tag chip shared by the filter row and the tag-picker dialog.
 *  Selected: primary border + transparent background + primary text;
 *  unselected: no border, no background, dim text. Single-choice semantics
 *  enforced by the callers (exactly one chip can be selected). */
@Composable
private fun TagChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    // Build two complete modifier chains instead of toggling a .then(if)
    // mid-chain: keeps every recomposition on a fixed modifier structure.
    val mod = if (selected) {
        Modifier
            .clip(shape)
            .border(1.5.dp, MaterialTheme.colorScheme.primary, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    } else {
        Modifier
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    }
    Box(mod) {
        Text(
            label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
