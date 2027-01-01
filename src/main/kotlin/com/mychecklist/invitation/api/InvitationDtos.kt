package com.mychecklist.invitation.api

import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.invitation.domain.InvitationStatus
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

/** An invitation, as the people who manage the list see it. */
data class InvitationResponse(
    val id: UUID,
    val email: String,
    val role: MemberRole,
    /** PENDING, or for editors also REVOKED. */
    val status: InvitationStatus,
    /** Who sent it. Only they, the owner and super admins can revoke it. Null if it was a super admin. */
    val invitedBy: UUID?,
    /** Also null when Google didn't send a name. */
    val invitedByName: String?,
    /** Null if a super admin revoked it, or the invited person left or was removed. */
    val revokedByName: String?,
    /** Their role when they revoked it. Null in the same cases as [revokedByName]. */
    val revokedByRole: MemberRole?,
    val createdAt: Instant?,
    val expiresAt: Instant,
)

/** An invitation, as the person who was invited sees it in their inbox. */
data class InboxInvitationResponse(
    val id: UUID,
    val checklistTitle: String,
    /** Null if a super admin sent it, or Google didn't send a name. */
    val invitedByName: String?,
    /** The role they'll get. */
    val role: MemberRole,
    val createdAt: Instant?,
    val expiresAt: Instant,
)
