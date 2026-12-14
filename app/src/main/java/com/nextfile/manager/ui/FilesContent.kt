package com.nextfile.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
import com.nextfile.manager.R

/** Files tab: one or two independent panes (adaptive to screen width) + selection bar. */
@Composable
fun FilesContent(vm: MainViewModel, modifier: Modifier = Modifier) {
    val config = LocalConfiguration.current
    val isWide = config.screenWidthDp >= 600 ||
        config.orientation == Configuration.ORIENTATION_LANDSCAPE

    // One logical selection across both panes (see MainViewModel.isSelecting).
    val anySelected = if (vm.dualPane) vm.isSelecting()
    else vm.stateOf(vm.activePane).selected.isNotEmpty()

    Column(modifier.fillMaxSize().background(paneBrush(0))) {
        if (vm.dualPane) {
            // The two panes are painted with two fixed lightness steps (level 0
            // and level 1) instead of inheriting the window background, so the
            // split stays clearly visible over solid *and* gradient themes.
            if (isWide) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    FileBrowserPane(PaneKey.LEFT, vm, Modifier.weight(1f).fillMaxHeight(), level = 0)
                    VerticalDivider(
                        thickness = 1.dp,
                        color = PanePalette.divider(MaterialTheme.colorScheme, 1),
                    )
                    FileBrowserPane(PaneKey.RIGHT, vm, Modifier.weight(1f).fillMaxHeight(), level = 1)
                }
            } else {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    FileBrowserPane(PaneKey.LEFT, vm, Modifier.weight(1f).fillMaxWidth(), level = 0)
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = PanePalette.divider(MaterialTheme.colorScheme, 1),
                    )
                    FileBrowserPane(PaneKey.RIGHT, vm, Modifier.weight(1f).fillMaxWidth(), level = 1)
                }
            }
        } else {
            FileBrowserPane(vm.activePane, vm, Modifier.weight(1f).fillMaxWidth(), level = 0)
        }
        if (anySelected) {
            SelectionBar(vm, isWide, Modifier.fillMaxWidth())
        }
    }
}

/** Bottom action bar shown while items are selected. */
@Composable
private fun SelectionBar(vm: MainViewModel, isWide: Boolean, modifier: Modifier = Modifier) {
    val key = vm.activePane
    // Selection belongs to the active pane only (see MainViewModel.claimSelection),
    // so the count and every action below cover exactly what is highlighted.
    val count = vm.selectionCount()
    var moreExpanded by remember { mutableStateOf(false) }
    // 局域网发送 opens the send screen. The selection is released only when that
    // screen reports a finished transfer; backing out keeps the rows ticked.
    val sendLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) vm.finishBatchAction()
    }
    // Shared container: one surface colour, one header, one padding — see
    // SelectionBarSurface. The four bars used to be drawn by hand and drifted.
    SelectionBarSurface(count = count, modifier = modifier) {
        SelectionBarRow {
                val tint = MaterialTheme.colorScheme.primary
                SelectionAction(
                    Icons.Outlined.SelectAll, R.string.action_select_all, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.selectAll(key) }
                SelectionAction(
                    Icons.Outlined.ContentCopy, R.string.action_copy, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.setClipboard(key, false) }
                SelectionAction(
                    Icons.Outlined.ContentCut, R.string.action_cut, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.setClipboard(key, true) }
                SelectionAction(
                    Icons.Outlined.Delete, R.string.btn_delete, tint,
                    modifier = Modifier.weight(1f),
                ) {
                    vm.deleteTarget = null
                    vm.deleteOpen = true
                }
                Box(Modifier.weight(1f)) {
                    SelectionAction(
                        Icons.Outlined.MoreVert, R.string.more_actions, tint,
                        modifier = Modifier.fillMaxWidth(),
                    ) { moreExpanded = true }
                    DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                        // 反选 / 取消选择 moved here: seven slots did not fit a
                        // 360 dp screen in German, and the bar clipped whatever
                        // came last — which was this very menu button.
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_select_inverse)) },
                            onClick = {
                                moreExpanded = false
                                vm.selectInverse(key)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_clear_selection)) },
                            onClick = {
                                moreExpanded = false
                                vm.clearAllSelections()
                            },
                        )
                        // Only meaningful with two panes on screen: with one
                        // pane the "other" one still holds a path, and copying
                        // into it would move files to a folder the user cannot
                        // see. Same guard the per-item menu uses.
                        if (vm.dualPane) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_copy_to_other)) },
                                onClick = {
                                    moreExpanded = false
                                    vm.copyToOtherPane(key)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_move_to_other)) },
                                onClick = {
                                    moreExpanded = false
                                    vm.moveToOtherPane(key)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_share)) },
                            onClick = {
                                moreExpanded = false
                                vm.shareSelected(key)
                            },
                        )
                        DropdownMenuItem(
                            // The whole selection, not just the first row: the
                            // old `selectedPaths().firstOrNull()` favorited one
                            // file and silently ignored the rest. Label follows
                            // the state — all favorites means this removes them.
                            text = {
                                Text(
                                    stringResource(
                                        if (vm.selectionAllFavorite()) R.string.action_remove_favorite
                                        else R.string.action_add_favorite
                                    )
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                vm.selectFavorite(vm.selectedPaths())
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_compress)) },
                            onClick = {
                                moreExpanded = false
                                vm.requestCompress(key, vm.selectedItems())
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_localsend_send)) },
                            onClick = {
                                moreExpanded = false
                                vm.localSendIntent(vm.selectedPaths())?.let { sendLauncher.launch(it) }
                            },
                        )
                    }
                }
            }
    }
}
