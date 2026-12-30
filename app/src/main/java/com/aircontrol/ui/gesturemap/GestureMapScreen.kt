package com.aircontrol.ui.gesturemap

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AdsClick
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.R
import com.aircontrol.accessibility.GestureAction
import com.aircontrol.accessibility.displayNameRes
import com.aircontrol.data.model.GestureMapEntry
import com.aircontrol.ui.Dimens
import com.aircontrol.ui.components.HandPoseIcon

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GestureMapScreen(
    onNavigateBack: () -> Unit,
    viewModel: GestureMapViewModel = hiltViewModel(),
) {
    val config by viewModel.gestureMapConfig.collectAsStateWithLifecycle()
    val showActionSheet by viewModel.showActionSheet.collectAsStateWithLifecycle()
    val selectedEntry by viewModel.selectedEntry.collectAsStateWithLifecycle()
    val conflictInfo by viewModel.conflictInfo.collectAsStateWithLifecycle()
    val showResetSnackbar by viewModel.showResetSnackbar.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    BackHandler(enabled = showActionSheet) {
        viewModel.dismissActionSheet()
    }

    // Resolve string resources in the composable scope (stringResource can't be
    // called inside LaunchedEffect, which is a suspend lambda).
    val resetSnackbarMessage = stringResource(R.string.gesture_map_reset_snackbar)
    val resetSnackbarUndoLabel = stringResource(R.string.gesture_map_undo)

    // Show undo snackbar after reset
    LaunchedEffect(showResetSnackbar) {
        if (showResetSnackbar) {
            val result = snackbarHostState.showSnackbar(
                message = resetSnackbarMessage,
                actionLabel = resetSnackbarUndoLabel,
            )
            if (result == SnackbarResult.ActionPerformed) {
                viewModel.undoReset()
            } else {
                viewModel.dismissSnackbar()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.gesture_map_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(
                                R.string.content_description_navigate_back,
                            ),
                        )
                    }
                },
                actions = {
                    OutlinedButton(
                        onClick = { viewModel.resetToDefaults() },
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.gesture_map_reset),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = Dimens.paddingLarge),
                verticalArrangement = Arrangement.spacedBy(Dimens.spacing8),
            ) {
                item {
                    Text(
                        text = stringResource(R.string.gesture_map_description),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = Dimens.spacing8),
                    )
                }

                items(
                    items = config.entries,
                    key = { it.key },
                ) { entry ->
                    GestureMapItem(
                        entry = entry,
                        onClick = { viewModel.onEntryClicked(entry) },
                    )
                }

                item {
                    Spacer(modifier = Modifier.height(Dimens.spacing64))
                }
            }

            // Scrim overlay - dismiss action sheet on tap outside
            AnimatedVisibility(
                visible = showActionSheet,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.gesture_map_dismiss_cd),
                        onClick = { viewModel.dismissActionSheet() },
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f)),
                )
            }

            // Bottom Sheet for Action Selection
            AnimatedVisibility(
                visible = showActionSheet,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                ActionSelectionSheet(
                    selectedEntry = selectedEntry,
                    conflictInfo = conflictInfo,
                    onActionSelected = { viewModel.onActionSelected(it) },
                    onConflictSwap = { viewModel.onConflictResolved(swap = true) },
                    onConflictCancel = { viewModel.onConflictResolved(swap = false) },
                    onDismiss = { viewModel.dismissActionSheet() },
                )
            }
        }
    }
}

@Composable
private fun GestureMapItem(
    entry: GestureMapEntry,
    onClick: () -> Unit,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val successColor = MaterialTheme.colorScheme.secondary
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable(
                role = Role.Button,
                onClick = onClick,
            ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        shape = RoundedCornerShape(Dimens.cardCornerRadius),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimens.paddingMedium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Hand pose icon
            HandPoseIcon(
                poseKey = entry.key,
                size = 44.dp,
                color = if (entry.action != GestureAction.NONE) primaryColor else mutedColor,
            )

            Spacer(modifier = Modifier.width(Dimens.spacing16))

            // Gesture name and action
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = localizedTriggerLabel(entry.key, entry.label),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = formatActionName(entry.action),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.action != GestureAction.NONE) primaryColor else mutedColor,
                )
            }

            // Active indicator
            if (entry.action != GestureAction.NONE) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(successColor),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionSelectionSheet(
    selectedEntry: GestureMapEntry?,
    conflictInfo: ConflictInfo?,
    onActionSelected: (GestureAction) -> Unit,
    onConflictSwap: () -> Unit,
    onConflictCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val warningColor = MaterialTheme.colorScheme.tertiary
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = Dimens.cardCornerRadius, topEnd = Dimens.cardCornerRadius),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(Dimens.paddingLarge),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedEntry?.let { localizedTriggerLabel(it.key, it.label) }
                            ?: stringResource(R.string.gesture_map_select_action_prompt),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.gesture_map_select_action),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                }
            }

            Spacer(modifier = Modifier.height(Dimens.spacing16))

            // Conflict warning
            AnimatedVisibility(
                visible = conflictInfo != null,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                if (conflictInfo != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = warningColor.copy(alpha = 0.12f),
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(Dimens.paddingMedium),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = warningColor,
                                    modifier = Modifier.size(Dimens.iconMedium),
                                )
                                Spacer(modifier = Modifier.width(Dimens.spacing8))
                                Text(
                                    text = stringResource(R.string.gesture_map_conflict_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = warningColor,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                )
                            }
                            Spacer(modifier = Modifier.height(Dimens.spacing4))
                            Text(
                                text = stringResource(
                                    R.string.gesture_map_conflict_message,
                                    localizedTriggerLabel(conflictInfo.existingKey, conflictInfo.existingLabel),
                                    formatActionName(conflictInfo.existingAction),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(Dimens.spacing8))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8),
                                verticalArrangement = Arrangement.spacedBy(Dimens.spacing8),
                            ) {
                                OutlinedButton(
                                    onClick = onConflictSwap,
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Icon(
                                        Icons.Default.SwapHoriz,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.gesture_map_swap))
                                }
                                OutlinedButton(
                                    onClick = onConflictCancel,
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text(stringResource(R.string.gesture_map_cancel))
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(Dimens.spacing12))
                }
            }

            // Action list
            val actions = GestureAction.entries
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(Dimens.spacing4),
            ) {
                items(
                    items = actions,
                    key = { it.name },
                ) { action ->
                    ActionOption(
                        action = action,
                        isSelected = action == selectedEntry?.action,
                        onClick = { onActionSelected(action) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionOption(
    action: GestureAction,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (isSelected) primaryColor.copy(alpha = 0.12f)
                else MaterialTheme.colorScheme.surface,
            )
            .clickable(
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = Dimens.paddingMedium, vertical = Dimens.spacing12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = actionIcon(action),
            contentDescription = null,
            tint = if (isSelected) primaryColor else mutedColor,
            modifier = Modifier.size(Dimens.iconMedium),
        )
        Spacer(modifier = Modifier.width(Dimens.spacing12))
        Text(
            text = formatActionName(action),
            style = MaterialTheme.typography.bodyLarge,
            color = if (isSelected) primaryColor else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (isSelected) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = stringResource(R.string.gesture_map_selected_cd),
                tint = primaryColor,
                modifier = Modifier.size(Dimens.iconMedium),
            )
        }
    }
}

@Composable
private fun localizedTriggerLabel(key: String, fallback: String): String {
    val resId = when (key) {
        "swipe_left" -> R.string.gesture_trigger_swipe_left
        "swipe_right" -> R.string.gesture_trigger_swipe_right
        "swipe_up" -> R.string.gesture_trigger_swipe_up
        "swipe_down" -> R.string.gesture_trigger_swipe_down
        "pose_pinch" -> R.string.gesture_trigger_pose_pinch
        "pose_pointing" -> R.string.gesture_trigger_pose_pointing
        "pose_victory" -> R.string.gesture_trigger_pose_victory
        "pose_thumb_up" -> R.string.gesture_trigger_pose_thumb_up
        "pose_thumb_down" -> R.string.gesture_trigger_pose_thumb_down
        "pose_three_fingers" -> R.string.gesture_trigger_pose_three_fingers
        "pose_pinch_hold" -> R.string.gesture_trigger_pose_pinch_hold
        "palm_home" -> R.string.gesture_trigger_palm_home
        else -> return fallback
    }
    return stringResource(resId)
}

@Composable
private fun formatActionName(action: GestureAction): String =
    stringResource(action.displayNameRes())

private fun actionIcon(action: GestureAction): ImageVector = when (action) {
    GestureAction.NONE -> Icons.Default.Close
    GestureAction.SCROLL_UP -> Icons.Default.ArrowUpward
    GestureAction.SCROLL_DOWN -> Icons.Default.ArrowDownward
    GestureAction.SCROLL_LEFT -> Icons.AutoMirrored.Filled.KeyboardArrowLeft
    GestureAction.SCROLL_RIGHT -> Icons.AutoMirrored.Filled.KeyboardArrowRight
    GestureAction.BACK -> Icons.AutoMirrored.Filled.ArrowBack
    GestureAction.HOME -> Icons.Default.Home
    GestureAction.RECENTS -> Icons.Default.History
    GestureAction.NOTIFICATIONS -> Icons.Default.Notifications
    GestureAction.QUICK_SETTINGS -> Icons.Default.Tune
    GestureAction.VOLUME_UP -> Icons.AutoMirrored.Filled.VolumeUp
    GestureAction.VOLUME_DOWN -> Icons.AutoMirrored.Filled.VolumeDown
    GestureAction.MEDIA_PLAY_PAUSE -> Icons.Default.PlayArrow
    GestureAction.SCREENSHOT -> Icons.Default.Screenshot
    GestureAction.LOCK_SCREEN -> Icons.Default.Lock
    GestureAction.TAP -> Icons.Default.TouchApp
    GestureAction.DOUBLE_TAP -> Icons.Default.AdsClick
    GestureAction.LONG_PRESS -> Icons.Default.PanTool
    GestureAction.DRAG -> Icons.Default.OpenWith
}
