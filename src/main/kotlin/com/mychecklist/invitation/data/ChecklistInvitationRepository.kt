package com.mychecklist.invitation.data

import com.mychecklist.invitation.domain.ChecklistInvitation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

/**
 * An invite past its `expires_at` can still be marked PENDING, so "pending" below always means
 * PENDING and not expired, by the database's clock (which also sets both dates).
 */
interface ChecklistInvitationRepository : JpaRepository<ChecklistInvitation, UUID> {
    /**
     * The invite inbox: pending invites to [email], newest first, except for lists [userId] is
     * already on (an editor can send those without knowing).
     */
    @Query(
        value = "SELECT i.* FROM checklist_invitations i " +
            "WHERE i.invitee_email = :email AND i.status = 'PENDING' AND i.expires_at > now() " +
            "AND NOT EXISTS (SELECT 1 FROM checklist_members m " +
            "  WHERE m.checklist_id = i.checklist_id AND m.user_id = :userId AND m.removed_at IS NULL) " +
            "ORDER BY i.created_at DESC, i.id",
        nativeQuery = true,
    )
    fun findInbox(@Param("email") email: String, @Param("userId") userId: UUID): List<ChecklistInvitation>

    /** The list an invite to [email] is for, whatever the invite's status. Null if it isn't theirs. */
    @Query(
        value = "SELECT checklist_id FROM checklist_invitations WHERE id = :id AND invitee_email = :email",
        nativeQuery = true,
    )
    fun findChecklistId(@Param("id") id: UUID, @Param("email") email: String): UUID?

    /** An invite's status right now, read straight from the database. */
    @Query(value = "SELECT status FROM checklist_invitations WHERE id = :id", nativeQuery = true)
    fun findStatus(@Param("id") id: UUID): String?

    /** Every pending invite to a list, newest first. */
    @Query(
        value = "SELECT * FROM checklist_invitations " +
            "WHERE checklist_id = :checklistId AND status = 'PENDING' AND expires_at > now() " +
            "ORDER BY created_at DESC, id",
        nativeQuery = true,
    )
    fun findPending(@Param("checklistId") checklistId: UUID): List<ChecklistInvitation>

    /** The pending invites to a list that [userId] sent or repeated, newest first. */
    @Query(
        value = "SELECT i.* FROM checklist_invitations i " +
            "WHERE i.checklist_id = :checklistId AND i.status = 'PENDING' AND i.expires_at > now() " +
            "AND (i.invited_by = :userId OR EXISTS (" +
            "  SELECT 1 FROM checklist_invitation_repeats r WHERE r.invitation_id = i.id AND r.user_id = :userId)) " +
            "ORDER BY i.created_at DESC, i.id",
        nativeQuery = true,
    )
    fun findPendingSentOrRepeatedBy(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
    ): List<ChecklistInvitation>

    /**
     * What an editor's list shows, newest first: the pending invites they sent or repeated, and
     * the ones someone else revoked in the last 30 days. Only their newest invite to each person
     * counts, so an old revoked one never shows next to, or after, a newer one.
     */
    @Query(
        value = "SELECT * FROM (" +
            "  SELECT DISTINCT ON (i.invitee_email) i.* FROM checklist_invitations i " +
            "  WHERE i.checklist_id = :checklistId AND (i.invited_by = :userId OR EXISTS (" +
            "    SELECT 1 FROM checklist_invitation_repeats r WHERE r.invitation_id = i.id AND r.user_id = :userId)) " +
            "  ORDER BY i.invitee_email, i.created_at DESC, i.id" +
            ") newest " +
            "WHERE (status = 'PENDING' AND expires_at > now()) " +
            "OR (status = 'REVOKED' AND responded_at > now() - interval '30 days' AND revoked_by IS DISTINCT FROM :userId) " +
            "ORDER BY created_at DESC, id",
        nativeQuery = true,
    )
    fun findShownToEditor(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
    ): List<ChecklistInvitation>

    @Query(
        value = "SELECT count(*) FROM checklist_invitations " +
            "WHERE checklist_id = :checklistId AND status = 'PENDING' AND expires_at > now()",
        nativeQuery = true,
    )
    fun countPending(@Param("checklistId") checklistId: UUID): Long

    /**
     * Locks the pending invite to [email] (`FOR UPDATE`) and returns it as it is now, or null if
     * there's none. If another request is revoking or changing it, this waits and sees the result.
     */
    @Query(
        value = "SELECT id AS id, role AS role, invited_by AS invitedBy FROM checklist_invitations " +
            "WHERE checklist_id = :checklistId AND invitee_email = :email AND status = 'PENDING' AND expires_at > now() " +
            "FOR UPDATE",
        nativeQuery = true,
    )
    fun lockPending(@Param("checklistId") checklistId: UUID, @Param("email") email: String): LockedInvitation?

    /** Like [lockPending], for one invite. */
    @Query(
        value = "SELECT id AS id, role AS role, invited_by AS invitedBy FROM checklist_invitations " +
            "WHERE id = :id AND status = 'PENDING' AND expires_at > now() FOR UPDATE",
        nativeQuery = true,
    )
    fun lockPendingById(@Param("id") id: UUID): LockedInvitation?

    /** Marks an invite that's past its date EXPIRED, so the one-pending index lets a new one in. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations SET status = 'EXPIRED' " +
            "WHERE checklist_id = :checklistId AND invitee_email = :email AND status = 'PENDING' AND expires_at <= now()",
        nativeQuery = true,
    )
    fun markExpired(@Param("checklistId") checklistId: UUID, @Param("email") email: String): Int

    /**
     * Saves a new invite, or returns 0 if there's already a pending one. Don't save the entity
     * instead: two at once would break the index, and Postgres's error (which gets logged)
     * contains the email. The dates come from the column defaults. [invitedByRole] is null for a
     * super admin.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "INSERT INTO checklist_invitations (id, checklist_id, invitee_email, role, invited_by, invited_by_role) " +
            "VALUES (:id, :checklistId, :email, :role, :invitedBy, :invitedByRole) " +
            "ON CONFLICT (checklist_id, invitee_email) WHERE status = 'PENDING' DO NOTHING",
        nativeQuery = true,
    )
    fun insertIfNonePending(
        @Param("id") id: UUID,
        @Param("checklistId") checklistId: UUID,
        @Param("email") email: String,
        @Param("role") role: String,
        @Param("invitedBy") invitedBy: UUID,
        @Param("invitedByRole") invitedByRole: String?,
    ): Int

    /** Shows a pending invite to [userId] too, because they repeated it or used to be its sender. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "INSERT INTO checklist_invitation_repeats (invitation_id, user_id) VALUES (:id, :userId) " +
            "ON CONFLICT DO NOTHING",
        nativeQuery = true,
    )
    fun recordRepeat(@Param("id") id: UUID, @Param("userId") userId: UUID): Int

    /** Gives an invite locked with [lockPending] a new role and sender, and another 30 days. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations " +
            "SET role = :role, invited_by = :invitedBy, invited_by_role = :invitedByRole, " +
            "expires_at = now() + interval '30 days' WHERE id = :id",
        nativeQuery = true,
    )
    fun changeRole(
        @Param("id") id: UUID,
        @Param("role") role: String,
        @Param("invitedBy") invitedBy: UUID,
        @Param("invitedByRole") invitedByRole: String?,
    ): Int

    /** Revokes an invite locked with [lockPendingById]. [role] is null for a super admin. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations SET status = 'REVOKED', responded_at = now(), " +
            "revoked_by = :revokedBy, revoked_by_role = :role " +
            "WHERE id = :id AND status = 'PENDING' AND expires_at > now()",
        nativeQuery = true,
    )
    fun revoke(@Param("id") id: UUID, @Param("revokedBy") revokedBy: UUID, @Param("role") role: String?): Int

    /** Marks an invite locked with [lockPendingById] accepted by [userId]. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations SET status = 'ACCEPTED', responded_at = now(), invitee_user_id = :userId " +
            "WHERE id = :id AND status = 'PENDING' AND expires_at > now()",
        nativeQuery = true,
    )
    fun markAccepted(@Param("id") id: UUID, @Param("userId") userId: UUID): Int

    /** Declines an invite, or returns 0 if it isn't pending, or [userId] is already on the list. */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations i SET status = 'DECLINED', responded_at = now() " +
            "WHERE i.id = :id AND i.status = 'PENDING' AND i.expires_at > now() " +
            "AND NOT EXISTS (SELECT 1 FROM checklist_members m " +
            "  WHERE m.checklist_id = i.checklist_id AND m.user_id = :userId AND m.removed_at IS NULL)",
        nativeQuery = true,
    )
    fun decline(@Param("id") id: UUID, @Param("userId") userId: UUID): Int

    /**
     * Revokes any pending invite to [userId]'s email for one list, when they leave or are removed.
     * Leaves `revoked_by` empty: nobody chose to revoke it. Expired ones stay as they are, or
     * editors would see them come back as revoked.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_invitations SET status = 'REVOKED', responded_at = now() " +
            "WHERE checklist_id = :checklistId AND status = 'PENDING' AND expires_at > now() " +
            "AND invitee_email = (SELECT email FROM users WHERE id = :userId)",
        nativeQuery = true,
    )
    fun revokePendingFor(@Param("checklistId") checklistId: UUID, @Param("userId") userId: UUID): Int
}

/** One pending invite as [ChecklistInvitationRepository.lockPending] or `lockPendingById` read it. */
interface LockedInvitation {
    val id: UUID
    val role: String
    val invitedBy: UUID?
}
