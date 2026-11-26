package dev.hermeskotlin.ui.agenthub

import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubConfig
import dev.hermeskotlin.core.agenthub.AgentHubConnectionTestResult
import dev.hermeskotlin.core.agenthub.AgentHubException
import dev.hermeskotlin.core.agenthub.AgentHubProviderFilter
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.core.agenthub.AgentHubSnapshot
import dev.hermeskotlin.core.agenthub.AgentHubTranscriptState
import dev.hermeskotlin.core.agenthub.validateAgentHubEndpoint
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource

/** Authentication mode toggle inside the AgentHub gateway configuration sheet. */
enum class AgentHubAuthMode {
    Account,
    BearerToken,
}

/** Immutable UI state for the AgentHub workstations overview and live session detail view. */
data class AgentHubUiState(
    val config: AgentHubConfig = AgentHubConfig(),
    val isConfigLoaded: Boolean = false,
    val isSessionExpired: Boolean = false,
    val authExpiredReason: AgentHubAuthExpiredReason? = null,
    val snapshot: AgentHubSnapshot = AgentHubSnapshot(),
    val selectedProvider: AgentHubProviderFilter = AgentHubProviderFilter.All,
    val selectedRunnerId: String? = null,
    val selectedSessionKey: String? = null,
    val selectedSessionDetail: AgentHubSession? = null,
    val transcript: AgentHubTranscriptState = AgentHubTranscriptState(),
    val isRefreshing: Boolean = false,
    val isLoadingTranscript: Boolean = false,
    val isSendingPrompt: Boolean = false,
    val isInterrupting: Boolean = false,
    val busyInterventionIds: Set<String> = emptySet(),
    val showConfigSheet: Boolean = false,
    val authMode: AgentHubAuthMode = AgentHubAuthMode.Account,
    val isSigningIn: Boolean = false,
    val isSigningOut: Boolean = false,
    val isTestingConnection: Boolean = false,
    val isSavingConfig: Boolean = false,
    val isDisconnecting: Boolean = false,
    val configUrlError: Words? = null,
    val loginError: Words? = null,
    val connectionTestResult: AgentHubConnectionTestResult? = null,
    val connectionTestError: Words? = null,
    val errorMessage: Words? = null,
    val statusBanner: Words? = null,
) {
    val isConfigured: Boolean get() = config.isConfigured

    val isSignedInWithCookie: Boolean get() = config.hasSessionCookie && !isSessionExpired

    val isConfigBusy: Boolean
        get() = isSigningIn || isSigningOut || isTestingConnection || isSavingConfig || isDisconnecting

    val onlineRunnerCount: Int get() = snapshot.runners.count { it.online }

    val selectedSession: AgentHubSession?
        get() {
            val key = selectedSessionKey ?: return null
            return selectedSessionDetail?.takeIf { it.key == key }
                ?: snapshot.sessions.firstOrNull { it.key == key }
        }

    val pendingApprovalCount: Int
        get() = snapshot.sessions.count { it.hasPendingApproval }

    val filteredSessions: List<AgentHubSession>
        get() = snapshot.sessions
            .asSequence()
            .filter { session ->
                selectedRunnerId == null || session.runnerId == selectedRunnerId
            }
            .filter { session ->
                selectedProvider.matches(session.provider)
            }
            .sortedWith(
                compareByDescending<AgentHubSession> { it.hasPendingApproval }
                    .thenByDescending { it.isRunning }
                    .thenByDescending { it.updatedAt.orEmpty() },
            )
            .toList()

    val providerCounts: Map<AgentHubProviderFilter, Int>
        get() {
            val scoped = if (selectedRunnerId == null) {
                snapshot.sessions
            } else {
                snapshot.sessions.filter { it.runnerId == selectedRunnerId }
            }
            return AgentHubProviderFilter.entries.associateWith { filter ->
                scoped.count { filter.matches(it.provider) }
            }
        }
}

/** Validates an AgentHub gateway URL draft and returns a localized error [Words] or `null` if valid. */
internal fun validateAgentHubGatewayUrl(baseUrl: String): Words? {
    if (baseUrl.isBlank()) return words(Res.string.agenthub_err_url_required)
    return try {
        validateAgentHubEndpoint(baseUrl)
        null
    } catch (e: AgentHubException) {
        e.message?.takeIf { it.isNotBlank() }?.let { Words.Raw(it) }
            ?: words(Res.string.agenthub_err_invalid_url)
    }
}

/** True when [err] represents a gateway URL or insecure-transport error shown on the URL field. */
internal fun isGatewayUrlError(err: Throwable): Boolean =
    err is AgentHubException.InvalidUrl || err is AgentHubException.InsecureTransport

/** Maps an AgentHub password-login failure into user-facing localized [Words]. */
internal fun mapAgentHubLoginError(err: Throwable): Words = when (err) {
    is AgentHubException.RateLimited -> words(Res.string.agenthub_err_login_rate_limited)
    is AgentHubException.CloudflareAccessBlocked -> words(Res.string.agenthub_err_cf_access_blocked)
    is AgentHubException.Authentication -> if (err.statusCode == 401) {
        words(Res.string.agenthub_err_invalid_credentials)
    } else {
        err.message?.takeIf { it.isNotBlank() }?.let { Words.Raw(it) }
            ?: words(Res.string.agenthub_err_sign_in_failed)
    }
    else -> err.message?.takeIf { it.isNotBlank() }?.let { Words.Raw(it) }
        ?: words(Res.string.agenthub_err_sign_in_failed)
}

/** Wraps a non-blank throwable message as [Words.Raw] or falls back to [fallback]. */
internal fun Throwable.toAgentHubWords(fallback: StringResource): Words =
    message?.takeIf { it.isNotBlank() }?.let { Words.Raw(it) } ?: words(fallback)
