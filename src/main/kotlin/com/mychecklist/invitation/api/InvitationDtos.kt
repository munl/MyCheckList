package com.mychecklist.invitation.api

import com.mychecklist.checklist.domain.MemberRole
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class SendInvitationRequest(
    @field:NotBlank
    @field:Email
    @field:Size(max = 320)
    val email: String?,

    /** Only exactly "EDITOR" or "VIEWER"; anything else (missing, null, lowercase, OWNER) is a 400. */
    @field:NotNull
    val role: MemberRole?,
)

/** A pending invitation, as the people who manage the list see it. */
data class InvitationResponse(
    val id: UUID,
    val email: String,
    val role: MemberRole,
    /** Who sent it. Only they, the owner and super admins can revoke it. */
    val invitedBy: UUID?,
    /** Null when Google didn't send a name. */
    val invitedByName: String?,
    val createdAt: Instant?,
    val expiresAt: Instant,
)
