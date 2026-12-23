/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.PopupMenu
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment
import org.kde.kdeconnect.extensions.safeDrawingBottomPadding
import org.kde.kdeconnect.plugins.clipboard.ClipboardHistoryEntry
import org.kde.kdeconnect.plugins.clipboard.ClipboardHistoryRepository
import org.kde.kdeconnect.plugins.clipboard.ClipboardListener
import org.kde.kdeconnect_tp.R
import org.kde.kdeconnect.ui.compose.KdeTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClipboardHistoryFragment : Fragment() {
    private var openHistorySettings: (() -> Unit)? = null
    private var confirmHistoryClear: (() -> Unit)? = null
    private var historyActionsView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: android.view.MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        val actionView = TextView(requireContext()).apply {
            text = "⋮"
            textSize = 24f
            gravity = android.view.Gravity.CENTER
            minWidth = (48 * resources.displayMetrics.density).toInt()
            contentDescription = context.getString(R.string.clipboard_history_more_actions)
            setOnClickListener { anchor ->
                PopupMenu(requireContext(), anchor).apply {
                    this.menu.add(context.getString(R.string.clipboard_history_settings)).setOnMenuItemClickListener {
                        openHistorySettings?.invoke()
                        true
                    }
                    this.menu.add(context.getString(R.string.clipboard_history_clear_all)).setOnMenuItemClickListener {
                        confirmHistoryClear?.invoke()
                        true
                    }
                }.show()
            }
        }
        historyActionsView = actionView
        menu.add(getString(R.string.clipboard_history_more_actions)).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setActionView(actionView)
        }
    }

    override fun onCreateView(
        inflater: android.view.LayoutInflater,
        container: android.view.ViewGroup?,
        savedInstanceState: Bundle?
    ): View = ComposeView(requireContext()).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            KdeTheme(requireContext()) {
                ClipboardHistoryScreen { openSettings, clearHistory, primaryColor ->
                    openHistorySettings = openSettings
                    confirmHistoryClear = clearHistory
                    historyActionsView?.setTextColor(primaryColor)
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        (activity as? MainActivity)?.supportActionBar?.setTitle(R.string.clipboard_history_title)
        (activity as? MainActivity)?.supportActionBar?.subtitle = null
    }

    override fun onDestroyView() {
        openHistorySettings = null
        confirmHistoryClear = null
        historyActionsView = null
        super.onDestroyView()
    }
}

@Composable
private fun ClipboardHistoryScreen(
    onRegisterActions: (openSettings: () -> Unit, clearHistory: () -> Unit, primaryColor: Int) -> Unit
) {
    val context = LocalContext.current
    val repository = remember { ClipboardHistoryRepository.get(context) }
    var selectedTab by remember { mutableStateOf(0) }
    var selectedFilter by remember { mutableStateOf("all") }
    var entries by remember { mutableStateOf(emptyList<ClipboardHistoryEntry>()) }
    var showSettings by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var includePinnedWhenClearing by remember { mutableStateOf(false) }

    fun refresh() {
        val type = when (selectedFilter) {
            "text" -> ClipboardHistoryRepository.TYPE_TEXT
            "image" -> ClipboardHistoryRepository.TYPE_IMAGE
            else -> "all"
        }
        entries = repository.getEntries(selectedTab == 1, type)
    }

    LaunchedEffect(selectedTab, selectedFilter) { refresh() }
    val primaryColor = MaterialTheme.colorScheme.primary.toArgb()
    SideEffect {
        onRegisterActions(
            { showSettings = true },
            { includePinnedWhenClearing = false; confirmClear = true },
            primaryColor
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(repository, lifecycleOwner, selectedTab, selectedFilter) {
        val listener: () -> Unit = { Handler(Looper.getMainLooper()).post { refresh() } }
        repository.addChangeListener(listener)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            repository.removeChangeListener(listener)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab, modifier = Modifier.fillMaxWidth()) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text(stringResource(R.string.clipboard_history_all)) })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text(stringResource(R.string.clipboard_history_pinned)) })
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(selected = selectedFilter == "all", onClick = { selectedFilter = "all" }, label = { Text(stringResource(R.string.clipboard_history_all)) })
            FilterChip(selected = selectedFilter == "text", onClick = { selectedFilter = "text" }, label = { Text(stringResource(R.string.clipboard_history_text)) })
            FilterChip(selected = selectedFilter == "image", onClick = { selectedFilter = "image" }, label = { Text(stringResource(R.string.clipboard_history_images)) })
        }

        if (!repository.isEnabled()) {
            Text(
                stringResource(R.string.clipboard_history_disabled),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        if (entries.isEmpty()) {
            Text(
                if (selectedTab == 1) stringResource(R.string.clipboard_history_empty_pinned) else stringResource(R.string.clipboard_history_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(32.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 4.dp),
                contentPadding = safeDrawingBottomPadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(entries, key = { it.id }) { entry ->
                    ClipboardHistoryCard(
                        entry = entry,
                        onCopy = {
                            try {
                                if (entry.type == ClipboardHistoryRepository.TYPE_TEXT) {
                                    ClipboardListener.instance(context).restoreText(entry.text.orEmpty())
                                } else {
                                    val imageFile = File(entry.imagePath.orEmpty())
                                    if (!imageFile.isFile) throw IllegalStateException(context.getString(R.string.clipboard_history_image_missing))
                                    ClipboardListener.instance(context).restoreImage(
                                        imageFile,
                                        entry.mimeType ?: "image/*"
                                    )
                                }
                                Toast.makeText(context, R.string.clipboard_history_copied, Toast.LENGTH_SHORT).show()
                            } catch (error: Exception) {
                                Toast.makeText(context, R.string.clipboard_history_copy_failed, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onPin = {
                            repository.setPinned(entry.id, !entry.pinned)
                            refresh()
                        },
                        onDelete = {
                            repository.delete(entry.id)
                            refresh()
                        }
                    )
                }
            }
        }
    }

    if (showSettings) {
        ClipboardHistorySettingsDialog(
            repository = repository,
            onDismiss = { showSettings = false },
            onSaved = { showSettings = false; refresh() }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.clipboard_history_clear_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.clipboard_history_clear_description))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = includePinnedWhenClearing,
                            onCheckedChange = { includePinnedWhenClearing = it }
                        )
                        Text(stringResource(R.string.clipboard_history_delete_pinned))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    repository.clearHistory(includePinnedWhenClearing)
                    confirmClear = false
                    refresh()
                }) { Text(stringResource(R.string.clipboard_history_clear)) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

@Composable
private fun ClipboardHistoryCard(
    entry: ClipboardHistoryEntry,
    onCopy: () -> Unit,
    onPin: () -> Unit,
    onDelete: () -> Unit
) {
    val timestamp = SimpleDateFormat("dd.MM.yyyy  HH:mm", Locale.getDefault())
        .format(Date(entry.timestamp))
    val isImage = entry.type == ClipboardHistoryRepository.TYPE_IMAGE
    val sourceLabel = if (entry.source == ClipboardHistoryRepository.LOCAL_SOURCE ||
        entry.source == ClipboardHistoryRepository.LEGACY_LOCAL_SOURCE
    ) stringResource(R.string.clipboard_history_this_device) else entry.source

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isImage) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    val imageFile = entry.imagePath?.let(::File)
                    if (imageFile?.isFile == true) {
                        AndroidView(
                            factory = {
                                ImageView(it).apply {
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                }
                            },
                            update = { image ->
                                image.setImageURI(android.net.Uri.fromFile(imageFile))
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text(
                            stringResource(R.string.clipboard_history_image_preview_unavailable),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center).padding(16.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .fillMaxWidth(0.72f)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.Black.copy(alpha = 0.82f),
                                        Color.Black.copy(alpha = 0.56f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )

                    Column(
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            stringResource(R.string.clipboard_history_image),
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White
                        )
                        Text(
                            sourceLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.96f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            timestamp,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.88f)
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "T",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(40.dp).padding(4.dp)
                    )
                    Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(
                            entry.text.orEmpty(),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 4
                        )
                        Text(
                            sourceLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            timestamp,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(onClick = onCopy) {
                    Text(stringResource(R.string.clipboard_history_copy))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onPin) {
                        Text(
                            if (entry.pinned) "📌" else "＋",
                            color = if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.clipboard_history_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipboardHistorySettingsDialog(
    repository: ClipboardHistoryRepository,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    var enabled by remember { mutableStateOf(repository.isEnabled()) }
    var limit by remember { mutableStateOf(repository.getLimit()) }
    var retention by remember { mutableStateOf(repository.getRetentionDays()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.clipboard_history_settings)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.clipboard_history_enable), modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.clipboard_history_max_entries), style = MaterialTheme.typography.titleSmall)
                listOf(5, 10, 25, 50, 100).forEach { value ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = limit == value, onClick = { limit = value })
                        Text(value.toString())
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.clipboard_history_retention), style = MaterialTheme.typography.titleSmall)
                listOf(7, 14, 30, 90, 180, 365, 0).forEach { value ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = retention == value, onClick = { retention = value })
                        Text(if (value == 0) stringResource(R.string.clipboard_history_unlimited) else stringResource(R.string.clipboard_history_days, value))
                    }
                }
                Text(
                    stringResource(R.string.clipboard_history_pinned_exempt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                repository.setEnabled(enabled)
                repository.setLimit(limit)
                repository.setRetentionDays(retention)
                onSaved()
            }) { Text(stringResource(R.string.clipboard_history_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}
