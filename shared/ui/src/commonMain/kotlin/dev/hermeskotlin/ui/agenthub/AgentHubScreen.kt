package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Folder
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Monitor
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.PlugZap
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Server
import com.composables.icons.lucide.Settings2
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.agenthub.AgentHubConnectionTestResult
import dev.hermeskotlin.core.agenthub.AgentHubProviderFilter
import dev.hermeskotlin.core.agenthub.AgentHubRunner
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Chip
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Status
import dev.hermeskotlin.designsystem.components.StatusDot
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.label as labelStyle
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.SubpageHeader
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel

/**
 * AgentHub workstations & remote sessions screen.
 * Displays connected workstations, provider filters, session cards with approval highlights,
 * live session conversation details, and an inline gateway connection setup sheet.
 */
@Composable
fun AgentHubScreen(
    onBack: () -> Unit,
    viewModel: AgentHubViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LifecycleStartEffect(viewModel) {
        viewModel.startPolling()
        onStopOrDispose { viewModel.stopPolling() }
    }

    LaunchedEffect(state.statusBanner) {
        if (state.statusBanner != null) {
            delay(4_000L)
            viewModel.dismissStatusBanner()
        }
    }

    PlatformBackHandler(enabled = true) {
        when {
            state.showConfigSheet -> viewModel.closeConfigSheet()
            state.selectedSession != null -> viewModel.closeSession()
            else -> onBack()
        }
    }

    val errorText = state.errorMessage?.text()
    val bannerText = state.statusBanner?.text()
    val openSession = state.selectedSession
    if (openSession != null) {
        val runnerName = state.snapshot.runnerFor(openSession.runnerId)?.displayName ?: openSession.runnerId
        AgentHubSessionDetail(
            session = openSession,
            runnerName = runnerName,
            transcript = state.transcript,
            promptField = viewModel.promptField,
            isLoading = state.isLoadingTranscript,
            isSendingPrompt = state.isSendingPrompt,
            isInterrupting = state.isInterrupting,
            busyInterventionIds = state.busyInterventionIds,
            errorMessage = errorText,
            statusBanner = bannerText,
            onBack = viewModel::closeSession,
            onRefresh = viewModel::refreshSelectedSession,
            onSendPrompt = viewModel::sendPrompt,
            onRespondApproval = viewModel::respondApproval,
            onAnswerQuestion = viewModel::answerQuestion,
            onInterrupt = viewModel::interruptActiveTurn,
            onDismissError = viewModel::dismissError,
            onDismissBanner = viewModel::dismissStatusBanner,
        )
        return
    }

    WorkstationsOverview(
        state = state,
        errorText = errorText,
        bannerText = bannerText,
        onBack = onBack,
        onRefresh = viewModel::refreshNow,
        onOpenConfig = viewModel::openConfigSheet,
        onSelectProvider = viewModel::selectProvider,
        onToggleRunner = viewModel::toggleRunnerFilter,
        onOpenSession = viewModel::openSession,
        onDismissError = viewModel::dismissError,
        onDismissBanner = viewModel::dismissStatusBanner,
    )

    AgentHubConfigSheet(
        visible = state.showConfigSheet,
        isAlreadyConfigured = state.isConfigured,
        gatewayUrlField = viewModel.gatewayUrlField,
        bearerTokenField = viewModel.bearerTokenField,
        cfClientIdField = viewModel.cfClientIdField,
        cfClientSecretField = viewModel.cfClientSecretField,
        urlError = state.configUrlError?.text(),
        isTesting = state.isTestingConnection,
        isSaving = state.isSavingConfig,
        testResult = state.connectionTestResult,
        testErrorMessage = state.connectionTestError?.text(),
        onDismiss = viewModel::closeConfigSheet,
        onTest = viewModel::testConfigConnection,
        onSave = viewModel::saveConfigAndConnect,
        onDisconnect = viewModel::clearConfig,
    )
}

@Composable
private fun WorkstationsOverview(
    state: AgentHubUiState,
    errorText: String?,
    bannerText: String?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenConfig: () -> Unit,
    onSelectProvider: (AgentHubProviderFilter) -> Unit,
    onToggleRunner: (String) -> Unit,
    onOpenSession: (AgentHubSession) -> Unit,
    onDismissError: () -> Unit,
    onDismissBanner: () -> Unit,
) {
    val headerSubtitle = when {
        !state.isConfigured -> stringResource(Res.string.agenthub_subtitle_unconfigured)
        state.snapshot.runners.isEmpty() && state.snapshot.sessions.isEmpty() -> state.config.baseUrl
        else -> stringResource(
            Res.string.agenthub_subtitle_summary,
            state.onlineRunnerCount,
            state.snapshot.runners.size,
            state.snapshot.sessions.size,
        )
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .halo()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            SubpageHeader(
                title = stringResource(Res.string.agenthub_title),
                subtitle = headerSubtitle,
                onBack = onBack,
                actions = {
                    if (state.isConfigured) {
                        if (state.isRefreshing) {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                Spinner(Modifier.size(18.dp))
                            }
                        } else {
                            IconButton(
                                icon = Lucide.RefreshCw,
                                contentDescription = stringResource(Res.string.agenthub_refresh_workstations),
                                onClick = onRefresh,
                                tint = Theme[colors][textSecondary],
                            )
                        }
                    }
                    IconButton(
                        icon = Lucide.Settings2,
                        contentDescription = stringResource(Res.string.agenthub_connection_settings),
                        onClick = onOpenConfig,
                        tint = Theme[colors][textSecondary],
                    )
                },
            )

            if (errorText != null) {
                DetailNoticeStrip(
                    text = errorText,
                    isError = true,
                    onDismiss = onDismissError,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            } else if (bannerText != null) {
                DetailNoticeStrip(
                    text = bannerText,
                    isError = false,
                    onDismiss = onDismissBanner,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }

            if (!state.isConfigured) {
                EmptyState(
                    icon = Lucide.MonitorSmartphone,
                    title = stringResource(Res.string.agenthub_connect_title),
                    body = stringResource(Res.string.agenthub_connect_body),
                    action = {
                        Button(
                            text = stringResource(Res.string.agenthub_connect_gateway),
                            onClick = onOpenConfig,
                            variant = ButtonVariant.Primary,
                            size = ButtonSize.Large,
                            leadingIcon = Lucide.PlugZap,
                        )
                    },
                )
                return@Column
            }

            if (state.snapshot.runners.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionLabel(
                        text = stringResource(Res.string.agenthub_connected_machines),
                        modifier = Modifier.padding(horizontal = 18.dp),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.snapshot.runners, key = { it.runnerId }) { runner ->
                            WorkstationRunnerChip(
                                runner = runner,
                                selected = state.selectedRunnerId == runner.runnerId,
                                onClick = { onToggleRunner(runner.runnerId) },
                            )
                        }
                    }
                }
            }

            val allFilterLabel = stringResource(Res.string.agenthub_filter_all)
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(AgentHubProviderFilter.entries, key = { it.name }) { filter ->
                    Chip(
                        text = if (filter == AgentHubProviderFilter.All) allFilterLabel else filter.label,
                        selected = state.selectedProvider == filter,
                        onClick = { onSelectProvider(filter) },
                        count = state.providerCounts[filter],
                        countColor = if (filter == AgentHubProviderFilter.All && state.pendingApprovalCount > 0) {
                            Theme[colors][warning]
                        } else {
                            Theme[colors][textTertiary]
                        },
                    )
                }
            }

            val sessions = state.filteredSessions
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (sessions.isEmpty()) {
                    EmptyState(
                        icon = Lucide.Server,
                        title = stringResource(
                            if (state.isRefreshing) Res.string.agenthub_loading_sessions
                            else Res.string.agenthub_no_matching_sessions,
                        ),
                        body = stringResource(
                            if (state.selectedProvider != AgentHubProviderFilter.All || state.selectedRunnerId != null) {
                                Res.string.agenthub_no_matching_filtered_body
                            } else {
                                Res.string.agenthub_no_sessions_body
                            },
                        ),
                        action = {
                            Button(
                                text = stringResource(Res.string.agenthub_refresh),
                                onClick = onRefresh,
                                variant = ButtonVariant.Secondary,
                                size = ButtonSize.Medium,
                                loading = state.isRefreshing,
                                leadingIcon = Lucide.RefreshCw,
                            )
                        },
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(sessions, key = { it.key }) { session ->
                            val runner = state.snapshot.runnerFor(session.runnerId)
                            RemoteSessionCard(
                                session = session,
                                runner = runner,
                                onClick = { onOpenSession(session) },
                                modifier = Modifier.padding(horizontal = 14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkstationRunnerChip(
    runner: AgentHubRunner,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val borderColor = when {
        selected -> Theme[colors][accentText]
        else -> Theme[colors][stroke]
    }
    val containerColor = if (selected) Theme[colors][accentSoft] else Theme[colors][surface]
    val interaction = remember { MutableInteractionSource() }

    Row(
        Modifier
            .clip(shape)
            .background(containerColor, shape)
            .border(1.dp, borderColor, shape)
            .handCursor()
            .clickable(interaction, indication = null, onClick = onClick)
            .indication(interaction, rememberHoverIndication(Theme[colors][textColor], shape))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            Lucide.Monitor,
            contentDescription = null,
            tint = Theme[colors][if (selected) accentText else textSecondary],
            modifier = Modifier.size(15.dp),
        )
        StatusDot(
            status = if (runner.online) Status.Ok else Status.Neutral,
            text = runner.displayName,
        )
    }
}

@Composable
private fun RemoteSessionCard(
    session: AgentHubSession,
    runner: AgentHubRunner?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val borderColor = if (session.hasPendingApproval) Theme[colors][warning] else Theme[colors][stroke]
    val interaction = remember { MutableInteractionSource() }
    val status = when {
        session.hasPendingApproval -> Status.Warning
        session.isError -> Status.Error
        session.isRunning -> Status.Ok
        else -> Status.Neutral
    }
    val statusLabel = localizedAgentHubStatus(session.status, session.hasPendingApproval)

    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface], shape)
            .border(1.dp, borderColor, shape)
            .handCursor()
            .clickable(interaction, indication = null, onClick = onClick)
            .indication(interaction, rememberHoverIndication(Theme[colors][textColor], shape))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (session.provider.isNotBlank()) {
                Text(
                    session.provider.replaceFirstChar { it.uppercase() },
                    style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][accentText],
                    modifier = Modifier
                        .background(Theme[colors][accentSoft], CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            StatusDot(status = status, text = statusLabel, modifier = Modifier.weight(1f))
            Text(
                runner?.displayName ?: session.runnerId,
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            session.displayTitle,
            style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
            color = Theme[colors][textColor],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (session.workspaceDisplay.isNotBlank() || session.model.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (session.workspaceDisplay.isNotBlank()) {
                    Row(
                        Modifier
                            .weight(1f, fill = false)
                            .background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusMedium]))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UnstyledIcon(
                            Lucide.Folder,
                            contentDescription = null,
                            tint = Theme[colors][textTertiary],
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            session.workspaceDisplay,
                            style = Theme[typography][code],
                            color = Theme[colors][textSecondary],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (session.model.isNotBlank()) {
                    Text(
                        session.model,
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (session.hasPendingApproval) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Theme[colors][warningSoft], RoundedCornerShape(Theme[radii][radiusMedium]))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(
                    Lucide.ShieldAlert,
                    contentDescription = null,
                    tint = Theme[colors][warning],
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    localizedPendingApprovalLabel(session.pendingApproval?.title),
                    style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.Medium),
                    color = Theme[colors][warning],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AgentHubConfigSheet(
    visible: Boolean,
    isAlreadyConfigured: Boolean,
    gatewayUrlField: TextFieldState,
    bearerTokenField: TextFieldState,
    cfClientIdField: TextFieldState,
    cfClientSecretField: TextFieldState,
    urlError: String?,
    isTesting: Boolean,
    isSaving: Boolean,
    testResult: AgentHubConnectionTestResult?,
    testErrorMessage: String?,
    onDismiss: () -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var showCloudflareFields by rememberSaveable(visible) {
        mutableStateOf(cfClientIdField.text.isNotEmpty() || cfClientSecretField.text.isNotEmpty())
    }

    BottomSheet(visible = visible, onDismiss = onDismiss) {
        SheetHeader(
            title = stringResource(Res.string.agenthub_config_title),
            subtitle = stringResource(Res.string.agenthub_config_subtitle),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextField(
                state = gatewayUrlField,
                label = stringResource(Res.string.agenthub_gateway_url_label),
                placeholder = stringResource(Res.string.agenthub_gateway_url_placeholder),
                supportingText = stringResource(Res.string.agenthub_gateway_url_support),
                error = urlError,
                leadingIcon = Lucide.Globe,
                clearable = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                    autoCorrectEnabled = false,
                ),
            )
            TextField(
                state = bearerTokenField,
                label = stringResource(Res.string.agenthub_bearer_token_label),
                placeholder = stringResource(Res.string.agenthub_bearer_token_placeholder),
                password = true,
                leadingIcon = Lucide.KeyRound,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            )

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Theme[radii][radiusMedium]))
                    .handCursor()
                    .clickable { showCloudflareFields = !showCloudflareFields }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(
                    if (showCloudflareFields) Lucide.ChevronDown else Lucide.ChevronRight,
                    contentDescription = null,
                    tint = Theme[colors][textTertiary],
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    stringResource(Res.string.agenthub_cf_access_header),
                    style = Theme[typography][labelStyle],
                    color = Theme[colors][textSecondary],
                )
            }

            if (showCloudflareFields) {
                TextField(
                    state = cfClientIdField,
                    label = stringResource(Res.string.agenthub_cf_client_id_label),
                    placeholder = stringResource(Res.string.agenthub_cf_client_id_placeholder),
                    leadingIcon = Lucide.ShieldCheck,
                    clearable = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )
                TextField(
                    state = cfClientSecretField,
                    label = stringResource(Res.string.agenthub_cf_client_secret_label),
                    placeholder = stringResource(Res.string.agenthub_cf_client_secret_placeholder),
                    password = true,
                    leadingIcon = Lucide.Lock,
                )
            }

            if (testResult != null) {
                val testText = if (testResult.ok) {
                    stringResource(
                        Res.string.agenthub_test_ok_summary,
                        testResult.onlineRunnerCount,
                        testResult.runnerCount,
                        testResult.sessionCount,
                        testResult.latencyMillis,
                    )
                } else {
                    testErrorMessage
                        ?: testResult.message.ifBlank { stringResource(Res.string.agenthub_err_connection_test_failed) }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .border(1.dp, Theme[colors][strokeStrong], RoundedCornerShape(Theme[radii][radiusMedium]))
                        .background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusMedium]))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    StatusDot(
                        status = if (testResult.ok) Status.Ok else Status.Error,
                        text = testText,
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    text = stringResource(Res.string.agenthub_test_connection),
                    onClick = onTest,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Medium,
                    loading = isTesting,
                    enabled = !isSaving,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    text = stringResource(Res.string.agenthub_save_connect),
                    onClick = onSave,
                    variant = ButtonVariant.Primary,
                    size = ButtonSize.Medium,
                    loading = isSaving,
                    enabled = !isTesting,
                    modifier = Modifier.weight(1.4f),
                )
            }

            if (isAlreadyConfigured) {
                Button(
                    text = stringResource(Res.string.agenthub_disconnect_gateway),
                    onClick = onDisconnect,
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.Small,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}
