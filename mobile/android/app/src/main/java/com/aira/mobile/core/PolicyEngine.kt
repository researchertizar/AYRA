package com.aira.mobile.core

import java.util.UUID

sealed interface PolicyDecision {
    data class Allowed(val executionToken: AuthorizedExecution) : PolicyDecision
    data class RequireConfirmation(val pending: PendingApproval) : PolicyDecision
    data class RequireUnlockOrBiometric(val reason: String) : PolicyDecision
    data class Denied(val reason: String) : PolicyDecision
}

/**
 * Single-Owner Risk-Tier Policy Engine (Spec §6.2).
 *
 * Enforces:
 * - Speaker biometric gates for voice-initiated requests when owner voice protection is active.
 * - Lockscreen privacy & R2/R3 restrictions (never reads private memory or sends messages while locked).
 * - One-use, 30-second argument-bound confirmation tokens (`PendingApproval` -> `AuthorizedExecution`)
 *   for R3 actions, disruptive R2 actions (e.g. Airplane mode), and new persistent automation rules.
 * - R4 complete exclusion.
 */
class PolicyEngine {
    @Volatile
    private var activePendingApproval: PendingApproval? = null

    fun currentPendingApproval(nowMs: Long = System.currentTimeMillis()): PendingApproval? {
        val p = activePendingApproval ?: return null
        if (nowMs > p.expiresAtMs) {
            activePendingApproval = null
            return null
        }
        return p
    }

    fun cancelPendingApproval() {
        activePendingApproval = null
    }

    fun authorizeToolCall(
        call: ValidatedToolCall,
        session: OwnerSessionState,
        isPreApprovedBackgroundRule: Boolean = false
    ): PolicyDecision {
        val desc = call.descriptor

        // 1) R4 is permanently excluded
        if (desc.risk == RiskTier.R4) {
            return PolicyDecision.Denied("Security/credential operation '${desc.id}' is prohibited.")
        }

        // 2) Scoped pre-approved background automation rule (alarm/reminder/prayer/temp-restore)
        if (isPreApprovedBackgroundRule) {
            if (!desc.automationEligible || desc.risk >= RiskTier.R3) {
                return PolicyDecision.Denied("Tool '${desc.id}' is not eligible for unattended automation.")
            }
            return PolicyDecision.Allowed(issueToken(call, session.nowMs))
        }

        // 3) Owner Speaker Biometric Gate on Voice Turns
        if (session.isVoiceInitiated && session.requireOwnerVoiceForHandsFree) {
            when (session.speakerStatus) {
                SpeakerAuthStatus.REJECTED ->
                    return PolicyDecision.Denied("Voice does not match enrolled owner.")
                SpeakerAuthStatus.UNCERTAIN -> {
                    if (desc.risk >= RiskTier.R1) {
                        return PolicyDecision.RequireUnlockOrBiometric(
                            "I couldn't clearly verify your voice in this noise — unlock or confirm on screen."
                        )
                    }
                }
                SpeakerAuthStatus.NOT_ENROLLED -> {
                    if (desc.risk >= RiskTier.R2 && !session.isDeviceUnlocked) {
                        return PolicyDecision.RequireUnlockOrBiometric("Unlock your phone first, or enroll Owner Voice in Control.")
                    }
                }
                SpeakerAuthStatus.VERIFIED_OWNER -> Unit
            }
        } else if (session.isVoiceInitiated && session.speakerStatus == SpeakerAuthStatus.REJECTED) {
            return PolicyDecision.Denied("Voice does not match enrolled owner.")
        }

        // 4) Lockscreen Policy (Spec §6.2): allow R0/R1 safe commands, block private memory & R2/R3
        if (!session.isDeviceUnlocked) {
            if (desc.id == "memory.list") {
                return PolicyDecision.RequireUnlockOrBiometric("Unlock your phone before I read private memory notes aloud.")
            }
            if (desc.risk >= RiskTier.R2) {
                return PolicyDecision.RequireUnlockOrBiometric("Unlock your phone to perform '${desc.description}'.")
            }
        }

        // 5) Explicit Confirmation Gate for R3 or disruptive R2 operations
        if (desc.risk == RiskTier.R3 || desc.requiresConfirmationWhenUnlocked) {
            val summary = describeCallForConfirmation(call)
            val pending = PendingApproval(
                summary = summary,
                risk = desc.risk,
                expiresAtMs = session.nowMs + APPROVAL_TTL_MS,
                validatedCall = call
            )
            activePendingApproval = pending
            return PolicyDecision.RequireConfirmation(pending)
        }

        return PolicyDecision.Allowed(issueToken(call, session.nowMs))
    }

    fun requestAutomationApproval(
        draft: AutomationRuleDraft,
        previewSummary: String,
        session: OwnerSessionState
    ): PolicyDecision {
        if (session.isVoiceInitiated && session.speakerStatus == SpeakerAuthStatus.REJECTED) {
            return PolicyDecision.Denied("Voice does not match enrolled owner.")
        }
        if (!session.isDeviceUnlocked) {
            return PolicyDecision.RequireUnlockOrBiometric("Unlock your phone to approve a new recurring automation.")
        }
        val pending = PendingApproval(
            summary = previewSummary,
            risk = RiskTier.R2,
            expiresAtMs = session.nowMs + APPROVAL_TTL_MS,
            automationDraft = draft
        )
        activePendingApproval = pending
        return PolicyDecision.RequireConfirmation(pending)
    }

    /**
     * Consumes the active one-time 30-second pending approval when the owner confirms.
     */
    fun confirmPending(
        session: OwnerSessionState
    ): Pair<PendingApproval, AuthorizedExecution?>? {
        val pending = currentPendingApproval(session.nowMs) ?: return null
        activePendingApproval = null
        if (session.isVoiceInitiated && session.speakerStatus == SpeakerAuthStatus.REJECTED) {
            return null
        }
        if (!session.isDeviceUnlocked) {
            return null
        }
        val token = pending.validatedCall?.let { issueToken(it, session.nowMs) }
        return pending to token
    }

    private fun issueToken(call: ValidatedToolCall, nowMs: Long): AuthorizedExecution =
        AuthorizedExecution(
            invocationId = UUID.randomUUID().toString(),
            toolId = call.descriptor.id,
            canonicalArgsHash = call.canonicalHash,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + TOKEN_TTL_MS
        )

    private fun describeCallForConfirmation(call: ValidatedToolCall): String = when (call.descriptor.id) {
        "whatsapp.prepare" -> "Prepare WhatsApp to ${call.args["target"]}: \"${call.args["message"]}\""
        "sms.prepare" -> "Prepare SMS to ${call.args["target"]}: \"${call.args["message"]}\""
        "memory.forget" -> "Delete saved memory notes (${call.args["query"] ?: "all"})"
        "connectivity.airplane.set" -> "Open Airplane Mode settings (may disconnect network)"
        else -> "${call.descriptor.description} (${call.args})"
    }

    companion object {
        const val APPROVAL_TTL_MS = 30_000L
        const val TOKEN_TTL_MS = 20_000L
    }
}
