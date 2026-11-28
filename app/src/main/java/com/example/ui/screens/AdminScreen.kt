package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.model.CatalogueCategory
import com.example.data.model.DuplicateCandidateDoc
import com.example.data.model.IngestionJobDoc
import com.example.data.model.ProviderId
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.AdminViewModel
import com.example.ui.viewmodel.CineVaultViewModel
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdminScreen(
    adminViewModel: AdminViewModel,
    cineVaultViewModel: CineVaultViewModel
) {
    val stats by adminViewModel.catalogueStats.collectAsStateWithLifecycle()
    val activeSync by adminViewModel.activeSync.collectAsStateWithLifecycle()
    val jobs by adminViewModel.ingestionJobs.collectAsStateWithLifecycle()
    val states by adminViewModel.ingestionStates.collectAsStateWithLifecycle()
    val duplicates by adminViewModel.duplicateCandidates.collectAsStateWithLifecycle()
    val selectedJobId by adminViewModel.selectedJobId.collectAsStateWithLifecycle()
    val selectedLogs by adminViewModel.selectedJobLogs.collectAsStateWithLifecycle()
    val serverConfig by cineVaultViewModel.serverConfig.collectAsStateWithLifecycle()

    val capabilities = remember(serverConfig) { adminViewModel.getProviderCapabilities() }
    var selectedProvider by remember { mutableStateOf(ProviderId.ANILIST) }
    var selectedCategory by remember { mutableStateOf(CatalogueCategory.ANIME) }
    var pagesToFetch by rememberSaveable { mutableIntStateOf(2) }
    var resumeFromCheckpoint by rememberSaveable { mutableStateOf(true) }
    var enrichDetails by rememberSaveable { mutableStateOf(false) }

    val availableCategories = when (selectedProvider) {
        ProviderId.ANILIST -> listOf(CatalogueCategory.ANIME)
        ProviderId.TMDB -> CatalogueCategory.entries.filter { it != CatalogueCategory.ALL }
        ProviderId.MOVIEBOX -> listOf(CatalogueCategory.ALL, CatalogueCategory.MOVIES, CatalogueCategory.TV_SERIES)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "admin_header") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AdminPanelSettings,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp)
                )
                Column {
                    Text(
                        text = "Catalogue & Ingestion Admin",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Owner-only sync orchestration, checkpoints & duplicate resolution",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Catalogue Health Overview Grid
        item(key = "stats_grid") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Cloud Catalogue Overview",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatChip("Total Titles", stats.totalTitles.toString())
                        StatChip("Movies", stats.moviesCount.toString())
                        StatChip("TV Series", stats.seriesCount.toString())
                        StatChip("Anime", stats.animeCount.toString())
                        StatChip("Dramas", stats.dramaCount.toString())
                        StatChip("Completeness", "${stats.averageCompleteness}%")
                        StatChip("Dupes Queue", stats.pendingDuplicates.toString())
                    }
                }
            }
        }

        // Provider Statuses
        item(key = "provider_cards") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Metadata Providers",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    capabilities.forEach { cap ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cap.provider.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = cap.statusDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (cap.configured) {
                                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)
                                } else {
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                                }
                            ) {
                                Text(
                                    text = if (cap.configured) "READY" else "SETUP",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (cap.configured) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Resumable Sync Controls Card
        item(key = "sync_controls") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Manual & Resumable Ingestion",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProviderId.entries.forEach { prov ->
                            FilterChip(
                                selected = selectedProvider == prov,
                                onClick = {
                                    selectedProvider = prov
                                    selectedCategory = when (prov) {
                                        ProviderId.ANILIST -> CatalogueCategory.ANIME
                                        ProviderId.TMDB -> CatalogueCategory.MOVIES
                                        ProviderId.MOVIEBOX -> CatalogueCategory.ALL
                                    }
                                },
                                label = { Text(prov.displayName) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("admin_provider_${prov.wireValue.lowercase()}")
                            )
                        }
                    }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(availableCategories) { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                                label = { Text(cat.label) }
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Pages:", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        listOf(1, 2, 5, 10).forEach { count ->
                            FilterChip(
                                selected = pagesToFetch == count,
                                onClick = { pagesToFetch = count },
                                label = { Text("$count") }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Resume from last checkpoint", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                        Switch(checked = resumeFromCheckpoint, onCheckedChange = { resumeFromCheckpoint = it })
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Enrich cast, crew & episodes (slower)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                        Switch(checked = enrichDetails, onCheckedChange = { enrichDetails = it })
                    }

                    if (activeSync.running || activeSync.statusMessage.isNotBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (activeSync.running) {
                                val frac = if (activeSync.maxPages > 0) {
                                    (activeSync.currentPage.toFloat() / activeSync.maxPages.toFloat()).coerceIn(0.05f, 1f)
                                } else 0.1f
                                LinearProgressIndicator(
                                    progress = { frac },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Text(
                                text = activeSync.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!activeSync.running) {
                            Button(
                                onClick = {
                                    adminViewModel.startLocalResumableSync(
                                        provider = selectedProvider,
                                        category = selectedCategory,
                                        pages = pagesToFetch,
                                        resumeFromCheckpoint = resumeFromCheckpoint,
                                        enrichDetails = enrichDetails
                                    )
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("admin_start_sync_button")
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (resumeFromCheckpoint) "Sync / Resume" else "Start Fresh")
                            }

                            OutlinedButton(
                                onClick = { adminViewModel.resetCheckpoint(selectedProvider, selectedCategory) },
                                modifier = Modifier.height(48.dp)
                            ) {
                                Icon(Icons.Filled.RestartAlt, contentDescription = "Reset checkpoint", modifier = Modifier.size(18.dp))
                            }
                        } else {
                            OutlinedButton(
                                onClick = { adminViewModel.pauseActiveSync() },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("admin_pause_sync_button")
                            ) {
                                Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pause")
                            }
                            OutlinedButton(
                                onClick = { adminViewModel.cancelActiveSync() },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("admin_cancel_sync_button")
                            ) {
                                Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Cancel")
                            }
                        }
                    }

                    if (serverConfig.isWorkerConfigured) {
                        OutlinedButton(
                            onClick = {
                                adminViewModel.triggerRemoteWorker(
                                    config = serverConfig,
                                    provider = selectedProvider,
                                    category = selectedCategory,
                                    pages = pagesToFetch
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .testTag("admin_trigger_cloud_worker")
                        ) {
                            Icon(Icons.Filled.CloudSync, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Dispatch to Cloud Run Worker")
                        }
                    }
                }
            }
        }

        // Duplicate Candidate Resolution Queue
        if (duplicates.isNotEmpty()) {
            item(key = "dupes_header") {
                Text(
                    text = "Pending Duplicate Candidates (${duplicates.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            items(duplicates, key = { it.id }) { cand: DuplicateCandidateDoc ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${cand.existingTitle}  ≈  ${cand.incomingTitle}",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Similarity ${String.format(Locale.US, "%.0f%%", cand.similarityScore * 100)} • ${cand.incomingProvider} (${cand.mediaType}, ${cand.incomingYear})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { adminViewModel.resolveDuplicate(cand, merge = true) }) {
                                Text("Merge")
                            }
                            OutlinedButton(onClick = { adminViewModel.resolveDuplicate(cand, merge = false) }) {
                                Text("Keep Separate")
                            }
                        }
                    }
                }
            }
        }

        // Saved Checkpoints
        if (states.isNotEmpty()) {
            item(key = "checkpoints_section") {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Ingestion Checkpoints",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        states.forEach { st ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${st.provider} • ${st.category}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Page ${st.lastCompletedPage} • ${st.totalSynced} synced (${st.lastStatus})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // Recent Jobs + Live Structured Logs
        item(key = "jobs_header") {
            Text(
                text = "Recent Ingestion Jobs (${jobs.size})",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        if (jobs.isEmpty()) {
            item(key = "no_jobs") {
                Text(
                    text = "No ingestion jobs run yet. Tap Sync / Resume above to populate your centralized Cloud Catalogue.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(jobs, key = { it.id }) { job: IngestionJobDoc ->
                val expanded = selectedJobId == job.id
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { adminViewModel.selectJobForLogs(job.id) }
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${job.provider} • ${job.category}",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = job.status,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = when (job.status) {
                                    "COMPLETED" -> MaterialTheme.colorScheme.tertiary
                                    "FAILED" -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                }
                            )
                        }
                        Text(
                            text = "Page ${job.currentPage}/${job.maxPages} • +${job.insertedCount} new • ${job.updatedCount} upd • ${job.duplicateCandidateCount} dupes • ${job.errorCount} err",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (job.lastError.isNotBlank()) {
                            Text(
                                text = job.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        TextButton(
                            onClick = { adminViewModel.selectJobForLogs(job.id) },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(if (expanded) "Hide Logs" else "View Structured Logs")
                        }
                        if (expanded) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            if (selectedLogs.isEmpty()) {
                                Text(
                                    text = "No logs recorded for this job.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                selectedLogs.take(20).forEach { log ->
                                    Text(
                                        text = "[${log.level} p${log.page}] ${log.message}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = if (log.level == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatChip(label: String, value: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
