package com.mychecklist.invitation.domain

import com.mychecklist.checklist.domain.MemberRole
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "checklist_invitations")
class ChecklistInvitation(
    @Column(name = "checklist_id", nullable = false)
    var checklistId: UUID,

    @Column(name = "invitee_email", nullable = false, length = 320)
    var inviteeEmail: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var role: MemberRole,

    @Column(name = "invited_by")
    var invitedBy: UUID? = null,

    @Column(name = "invitee_user_id")
    var inviteeUserId: UUID? = null,

    @Column(name = "expires_at", nullable = false)
    var expiresAt: Instant = Instant.now().plusSeconds(30L * 24 * 60 * 60),
) {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var status: InvitationStatus = InvitationStatus.PENDING

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant? = null

    @Column(name = "responded_at")
    var respondedAt: Instant? = null

    /** The role [invitedBy] had on the list when they sent or last changed it. Null for a super admin. */
    @Enumerated(EnumType.STRING)
    @Column(name = "invited_by_role", length = 10)
    var invitedByRole: MemberRole? = null

    /** Null if it wasn't revoked, or was revoked because the invited person left or was removed. */
    @Column(name = "revoked_by")
    var revokedBy: UUID? = null

    /** The role [revokedBy] had on the list at the time. Null for a super admin. */
    @Enumerated(EnumType.STRING)
    @Column(name = "revoked_by_role", length = 10)
    var revokedByRole: MemberRole? = null
}
