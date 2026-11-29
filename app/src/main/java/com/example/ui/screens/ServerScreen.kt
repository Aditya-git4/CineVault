package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.model.EndpointPaths
import com.example.data.model.ServerDiagnostics
import com.example.data.model.StreamRoutingMode
import com.example.data.playback.BackendHealthReport
import com.example.data.playback.ProviderHealthItem
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.CineVaultViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerScreen(
    isAuthenticated: Boolean,
    userEmail: String,
    userName: String,
    viewModel: CineVaultViewModel,
    onSignInClick: () -> Unit,
    onOpenAuthScreen: () -> Unit,
    onSignOutClick: () -> Unit,
    onTestMedia3Player: () -> Unit = {}
) {
    val config by viewModel.serverConfig.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val backendHealth by viewModel.backendHealth.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current

    var baseUrlInput by remember { mutableStateOf(config.baseUrl) }
    var authTokenInput by remember { mutableStateOf(config.authToken) }
    var workerUrlInput by remember { mutableStateOf(config.workerBaseUrl) }
    var secondaryWorkerUrlInput by remember { mutableStateOf(config.secondaryWorkerBaseUrl) }
    var routingMode by remember { mutableStateOf(config.routingMode) }
    var endpoints by remember { mutableStateOf(config.endpoints) }
    var hydratedFromStore by remember { mutableStateOf(config.isConfigured || config.hasAnyCloudBackend) }
    var showToken by remember { mutableStateOf(false) }
    var showOverrides by remember { mutableStateOf(false) }
    var expandedGuideIdx by remember { mutableStateOf(0) }

    LaunchedEffect(
        config.baseUrl,
        config.authToken,
        config.workerBaseUrl,
        config.secondaryWorkerBaseUrl,
        config.routingMode,
        config.endpoints
    ) {
        if (!hydratedFromStore && (config.baseUrl.isNotBlank() || config.workerBaseUrl.isNotBlank() || config.secondaryWorkerBaseUrl.isNotBlank() || config.authToken.isNotBlank())) {
            baseUrlInput = config.baseUrl
            authTokenInput = config.authToken
            workerUrlInput = config.workerBaseUrl
            secondaryWorkerUrlInput = config.secondaryWorkerBaseUrl
            hydratedFromStore = true
        } else {
            if (baseUrlInput.isBlank() && config.baseUrl.isNotBlank()) baseUrlInput = config.baseUrl
            if (authTokenInput.isBlank() && config.authToken.isNotBlank()) authTokenInput = config.authToken
            if (workerUrlInput.isBlank() && config.workerBaseUrl.isNotBlank()) workerUrlInput = config.workerBaseUrl
            if (secondaryWorkerUrlInput.isBlank() && config.secondaryWorkerBaseUrl.isNotBlank()) secondaryWorkerUrlInput = config.secondaryWorkerBaseUrl
        }
        routingMode = config.routingMode
        endpoints = config.endpoints
    }

    val copyCommand: (String, String) -> Unit = { label, command ->
        clipboard.setText(AnnotatedString(command))
        viewModel.emitNotice("Copied $label command")
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item(key = "header") {
            Column {
                Text(
                    text = "Server & Remote Hosting",
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Connect CineVault to your consolidated Cloud Playback API (MovieBox, MX Player, AniFlow, optional HiAnime) or direct MovieBox FastAPI server.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Connection Manager Card
        item(key = "connection_card") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Dns,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Backend & Server Connection",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    OutlinedTextField(
                        value = workerUrlInput,
                        onValueChange = { workerUrlInput = it },
                        label = { Text("Primary Cloud Playback API URL (AWS EC2 / Tunnel)") },
                        placeholder = {
                            Text(
                                text = "https://api.yourdomain.com or https://*.trycloudflare.com",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("worker_url_input")
                    )

                    OutlinedTextField(
                        value = secondaryWorkerUrlInput,
                        onValueChange = { secondaryWorkerUrlInput = it },
                        label = { Text("Optional Secondary Backend URL (Failover)") },
                        placeholder = {
                            Text(
                                text = "https://backup-api.yourdomain.com (optional)",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("secondary_worker_url_input")
                    )

                    OutlinedTextField(
                        value = authTokenInput,
                        onValueChange = { authTokenInput = it },
                        label = { Text("Optional Auth / Bearer Token") },
                        placeholder = { Text("Leave blank if using Google Sign-In / Firebase Auth") },
                        leadingIcon = { Icon(Icons.Filled.Key, contentDescription = null) },
                        trailingIcon = {
                            Text(
                                text = if (showToken) "Hide" else "Show",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clickable { showToken = !showToken }
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        },
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("server_token_input")
                    )

                    OutlinedTextField(
                        value = baseUrlInput,
                        onValueChange = { baseUrlInput = it },
                        label = { Text("Optional Direct MovieBox FastAPI URL (Legacy)") },
                        placeholder = {
                            Text(
                                text = "http://100.x.y.z:8000 (leave blank when using Cloud Playback API)",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("server_url_input")
                    )

                    Text(
                        text = "Default Stream Routing",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StreamRoutingMode.entries.forEach { mode ->
                            FilterChip(
                                selected = routingMode == mode,
                                onClick = { routingMode = mode },
                                label = {
                                    Text(
                                        when (mode) {
                                            StreamRoutingMode.DIRECT -> "Direct CDN"
                                            StreamRoutingMode.PROXY_MEDIA -> "/proxy-media"
                                            StreamRoutingMode.PLAY_COMPAT -> "/play-compat"
                                        }
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("routing_chip_${mode.key.lowercase()}")
                            )
                        }
                    }

                    Text(
                        text = routingMode.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // Collapsible Endpoint Path Overrides
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .clickable { showOverrides = !showOverrides }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Endpoint Path Overrides (Advanced)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Icon(
                            imageVector = if (showOverrides) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = "Toggle endpoint overrides",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(visible = showOverrides) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            EndpointRow("Home", endpoints.homePath) { endpoints = endpoints.copy(homePath = it) }
                            EndpointRow("Search", endpoints.searchPath) { endpoints = endpoints.copy(searchPath = it) }
                            EndpointRow("Detail", endpoints.detailPath) { endpoints = endpoints.copy(detailPath = it) }
                            EndpointRow("Episodes", endpoints.episodesPath) { endpoints = endpoints.copy(episodesPath = it) }
                            EndpointRow("Stream", endpoints.streamPath) { endpoints = endpoints.copy(streamPath = it) }
                            EndpointRow("Subtitles", endpoints.subtitlesPath) { endpoints = endpoints.copy(subtitlesPath = it) }
                            EndpointRow("Proxy", endpoints.proxyMediaPath) { endpoints = endpoints.copy(proxyMediaPath = it) }
                            EndpointRow("Compat", endpoints.playCompatPath) { endpoints = endpoints.copy(playCompatPath = it) }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                viewModel.testServerConnection(
                                    baseUrl = baseUrlInput,
                                    authToken = authTokenInput,
                                    routingMode = routingMode,
                                    endpoints = endpoints,
                                    workerBaseUrl = workerUrlInput,
                                    secondaryWorkerBaseUrl = secondaryWorkerUrlInput
                                )
                            },
                            enabled = !diagnostics.isChecking,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("test_connection_button")
                        ) {
                            if (diagnostics.isChecking) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(Icons.Filled.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_test_connection))
                        }

                        Button(
                            onClick = {
                                viewModel.saveServerConfig(
                                    baseUrl = baseUrlInput,
                                    authToken = authTokenInput,
                                    routingMode = routingMode,
                                    endpoints = endpoints,
                                    workerBaseUrl = workerUrlInput,
                                    secondaryWorkerBaseUrl = secondaryWorkerUrlInput
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("save_server_button")
                        ) {
                            Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_save_settings))
                        }
                    }

                    if (diagnostics.reachable != null || diagnostics.isChecking) {
                        DiagnosticsPanel(diagnostics = diagnostics)
                    }

                    val health = backendHealth
                    if (health != null) {
                        BackendHealthDashboard(report = health)
                    }
                }
            }
        }

        // Native Media3 Player Diagnostic Verification Card
        item(key = "media3_diagnostic_card") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.PlayCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Media3 Player Diagnostics",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = "Verify native ExoPlayer HLS playback, Picture-in-Picture, speed controls, and fullscreen rotation independently using a publicly authorized CC-BY test stream (Big Buck Bunny). Does not affect your catalogue or watch history.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = onTestMedia3Player,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("test_media3_sample_button")
                    ) {
                        Icon(Icons.Filled.PlayCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Test Native Media3 Player (Sample HLS)")
                    }
                }
            }
        }

        // In-App Hosting Guide ("Use Anywhere")
        item(key = "hosting_guide_section") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.hosting_guide_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Run moviebox_api_server.py once and expose it securely so CineVault works over Wi-Fi or 5G anywhere.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                HostingGuideCard(
                    icon = Icons.Filled.Cloud,
                    title = "1. Cloudflare Tunnel (Recommended — Free HTTPS)",
                    badge = "Easiest",
                    expanded = expandedGuideIdx == 0,
                    onToggle = { expandedGuideIdx = if (expandedGuideIdx == 0) -1 else 0 },
                    steps = listOf(
                        "Clone solo12345689/moviebox-internal-api and start the FastAPI backend on port 8000.",
                        "Run cloudflared tunnel to create an instant encrypted HTTPS URL with zero router port forwarding.",
                        "Paste the https://*.trycloudflare.com (or custom domain) URL above and tap Test Connection."
                    ),
                    commandLabel = "Cloudflare Tunnel",
                    command = "git clone https://github.com/solo12345689/moviebox-internal-api.git\ncd moviebox-internal-api && pip install -r requirements.txt\npython moviebox_api_server.py &\ncloudflared tunnel --url http://localhost:8000",
                    onCopy = copyCommand
                )

                HostingGuideCard(
                    icon = Icons.Filled.VpnLock,
                    title = "2. Tailscale Private Mesh VPN",
                    badge = "Most Private",
                    expanded = expandedGuideIdx == 1,
                    onToggle = { expandedGuideIdx = if (expandedGuideIdx == 1) -1 else 1 },
                    steps = listOf(
                        "Install Tailscale on both the computer running moviebox_api_server.py and this Android phone.",
                        "Bind FastAPI to 0.0.0.0:8000 so it listens on your private Tailscale IP (100.x.y.z).",
                        "Enter http://<your-tailscale-ip>:8000 above—your server stays completely private off the public internet."
                    ),
                    commandLabel = "Tailscale + Uvicorn",
                    command = "tailscale up\nuvicorn moviebox_api_server:app --host 0.0.0.0 --port 8000",
                    onCopy = copyCommand
                )

                HostingGuideCard(
                    icon = Icons.Filled.Terminal,
                    title = "3. Cloud VPS / 24/7 Always-On Server",
                    badge = "24/7 Uptime",
                    expanded = expandedGuideIdx == 2,
                    onToggle = { expandedGuideIdx = if (expandedGuideIdx == 2) -1 else 2 },
                    steps = listOf(
                        "Deploy on any Linux VPS (Ubuntu/Debian) or cloud container with Python 3.10+ and FFmpeg installed (needed for /play-compat).",
                        "Run Uvicorn behind Caddy or Nginx for automatic Let's Encrypt HTTPS certificates.",
                        "Point CineVault at https://api.yourdomain.com and enable Direct CDN or /proxy-media streaming."
                    ),
                    commandLabel = "VPS Setup",
                    command = "sudo apt update && sudo apt install -y python3-pip ffmpeg\ngit clone https://github.com/solo12345689/moviebox-internal-api.git\ncd moviebox-internal-api && pip install -r requirements.txt\nnohup uvicorn moviebox_api_server:app --host 0.0.0.0 --port 8000 &",
                    onCopy = copyCommand
                )

                HostingGuideCard(
                    icon = Icons.Filled.Cloud,
                    title = "4. Cloud Run Playback API & Catalogue Worker",
                    badge = "Always-On Cloud",
                    expanded = expandedGuideIdx == 3,
                    onToggle = { expandedGuideIdx = if (expandedGuideIdx == 3) -1 else 3 },
                    steps = listOf(
                        "Deploy the included /backend/ingestion-worker Node.js service to Google Cloud Run for both 24/7 Cloud Playback resolution (/api/playback/*) and scheduled TMDB + AniList ingestion.",
                        "Set MOVIEBOX_BASE_URL (your always-on MovieBox FastAPI server), TMDB_READ_TOKEN, OWNER_EMAIL, and FIRESTORE_DATABASE_ID as Cloud Run environment variables.",
                        "Paste the resulting https://*.run.app URL into the Cloud Playback API & Ingestion Worker URL field above—Watch Now resolves streams automatically without running anything locally."
                    ),
                    commandLabel = "Cloud Run Deploy",
                    command = "cd backend/ingestion-worker\ngcloud run deploy cinevault-backend --source . --region us-central1 --set-env-vars OWNER_EMAIL=jaiswaladitya880@gmail.com,FIRESTORE_DATABASE_ID=ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c,MOVIEBOX_BASE_URL=https://your-moviebox-server.example.com",
                    onCopy = copyCommand
                )
            }
        }

        // Google Account & Cloud Sync Card
        item(key = "account_card") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            ) {
                if (isAuthenticated) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AccountCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = userName.ifBlank { "Signed-In Account" },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = userEmail.ifBlank { "Firebase Cloud Sync Active" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onSignOutClick,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("sign_out_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Logout,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_sign_out))
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AccountCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.guest_mode_badge),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Sign in with Google to sync your watchlist, favourites, ratings, and watch history across devices.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onSignInClick,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("server_sign_in_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Login,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.auth_google_button))
                            }
                            OutlinedButton(
                                onClick = onOpenAuthScreen,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("server_welcome_screen_button")
                            ) {
                                Text("Sign-In Screen")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EndpointRow(
    label: String,
    value: String,
    onChange: (String) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp)
        )
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
            modifier = Modifier.weight(1f)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsPanel(diagnostics: ServerDiagnostics) {
    val ok = diagnostics.reachable == true
    val bgColor = when {
        diagnostics.isChecking -> MaterialTheme.colorScheme.surfaceContainerHigh
        ok -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f)
        else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("server_diagnostics_panel")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (diagnostics.isChecking) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Text(
                    text = diagnostics.summary,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (diagnostics.latencyMs != null && !diagnostics.isChecking) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.6f)
                    ) {
                        Text(
                            text = "${diagnostics.latencyMs} ms",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            if (diagnostics.hint.isNotBlank()) {
                Text(
                    text = diagnostics.hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (diagnostics.detectedRoutes.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    diagnostics.detectedRoutes.forEach { route ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f)
                        ) {
                            Text(
                                text = route,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HostingGuideCard(
    icon: ImageVector,
    title: String,
    badge: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    steps: List<String>,
    commandLabel: String,
    command: String,
    onCopy: (String, String) -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = "Expand guide",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    steps.forEachIndexed { idx, step ->
                        Text(
                            text = "${idx + 1}. $step",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f)
                        )
                    }

                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.background,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = command,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { onCopy(commandLabel, command) },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentCopy,
                                    contentDescription = "Copy $commandLabel command",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackendHealthDashboard(report: BackendHealthReport) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .testTag("backend_health_dashboard")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (report.reachable) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                    contentDescription = null,
                    tint = if (report.reachable) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Cloud Playback & Provider Health",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (report.checkedAt.isNotBlank()) {
                    Text(
                        text = report.checkedAt.take(19).replace("T", " "),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetBrainsMonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (report.summary.isNotBlank()) {
                Text(
                    text = report.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (report.firebaseReady) {
                        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    }
                ) {
                    Text(
                        text = "Firebase: ${if (report.firebaseReady) "Connected" else "Offline"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (report.firebaseReady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                report.metadataProviders.forEach { (name, active) ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (active) {
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ) {
                        Text(
                            text = "$name: ${if (active) "Active" else "Off"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (report.playbackProviders.isNotEmpty()) {
                Text(
                    text = "Playback Providers",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    report.playbackProviders.forEach { provider ->
                        ProviderHealthRow(provider = provider)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderHealthRow(provider: ProviderHealthItem) {
    val statusLabel = when {
        !provider.enabled -> if (provider.configured) "Disabled" else "Unconfigured"
        provider.healthy == true -> "Healthy"
        provider.healthy == false -> "Unhealthy"
        else -> "Pending"
    }
    val statusColor = when {
        provider.healthy == true -> MaterialTheme.colorScheme.tertiary
        provider.enabled && provider.healthy == false -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.background.copy(alpha = 0.65f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = provider.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = buildString {
                        append(statusLabel)
                        if (provider.latencyMs != null && provider.healthy == true) {
                            append(" (${provider.latencyMs}ms)")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor
                )
            }
            if (provider.supportedMediaTypes.isNotEmpty()) {
                Text(
                    text = "Supports: ${provider.supportedMediaTypes.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (provider.message.isNotBlank()) {
                Text(
                    text = provider.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

