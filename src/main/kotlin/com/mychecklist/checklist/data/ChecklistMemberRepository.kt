package com.mychecklist.checklist.data

import com.mychecklist.checklist.domain.ChecklistMember
import com.mychecklist.checklist.domain.ChecklistMemberId
import com.mychecklist.checklist.domain.MemberRole
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

/**
 * Removed members keep their row (`removedAt` is set), so every lookup here skips them.
 * Use the inherited `findById` only when you really need removed rows too.
 */
interface ChecklistMemberRepository : JpaRepository<ChecklistMember, ChecklistMemberId> {
    /** One person's membership of one list, unless they've been removed. */
    fun findByIdAndRemovedAtIsNull(id: ChecklistMemberId): ChecklistMember?

    fun findByIdChecklistIdAndRemovedAtIsNull(checklistId: UUID): List<ChecklistMember>

    /** All of one user's memberships (to show their role on each list). */
    fun findByIdUserIdAndRemovedAtIsNull(userId: UUID): List<ChecklistMember>

    /** Whether the user is an active member of any list (removed rows don't count). */
    fun existsByIdUserIdAndRemovedAtIsNull(userId: UUID): Boolean

    fun countByIdUserIdAndRoleAndRemovedAtIsNull(userId: UUID, role: MemberRole): Long

    /**
     * Adds a new member row, or returns 0 if they already have one (active or removed). Waits for
     * another request that's adding the same person, so two at once can't fail (#17).
     * Use `MemberService.addOrRestore`, not this directly.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "INSERT INTO checklist_members (checklist_id, user_id, role) " +
            "VALUES (:checklistId, :userId, :role) ON CONFLICT DO NOTHING",
        nativeQuery = true,
    )
    fun insertIfAbsent(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
        @Param("role") role: String,
    ): Int

    /**
     * Brings a removed member back with [role] and a new join date; stars and streaks stay.
     * `joined_at` isn't updatable through the entity, so this is the only place that changes it.
     * Does nothing if the row isn't removed. Use `MemberService.addOrRestore`, not this directly.
     *
     * Doesn't clear the persistence context: that would detach everything the caller loaded, and
     * their later changes would be lost. Refresh the member entity afterwards instead.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_members SET removed_at = NULL, role = :role, joined_at = now() " +
            "WHERE checklist_id = :checklistId AND user_id = :userId AND removed_at IS NOT NULL",
        nativeQuery = true,
    )
    fun restoreRemoved(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
        @Param("role") role: String,
    ): Int

    /**
     * Sets an active, non-owner member's role, and nothing else. Saving the entity would write
     * the whole row back, undoing a leave or star change another request made in the meantime.
     * Returns 0 if the member was removed or became the owner since they were read.
     * Use `MemberService.changeRole`, not this directly. Refresh the member entity afterwards.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_members SET role = :role " +
            "WHERE checklist_id = :checklistId AND user_id = :userId AND removed_at IS NULL AND role <> 'OWNER'",
        nativeQuery = true,
    )
    fun updateRole(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
        @Param("role") role: String,
    ): Int

    /**
     * Marks an active, non-owner member removed (sets `removed_at`), and nothing else: the row
     * keeps its stars and streaks. A targeted update for the same reason as [updateRole].
     * Returns 0 if they were already removed or became the owner since they were read.
     * Use `MemberService.remove` or `MemberService.leave`, not this directly.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_members SET removed_at = now() " +
            "WHERE checklist_id = :checklistId AND user_id = :userId AND removed_at IS NULL AND role <> 'OWNER'",
        nativeQuery = true,
    )
    fun markRemoved(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
    ): Int

    /** The list's active owner, or null if there's none (the list was deleted). */
    fun findFirstByIdChecklistIdAndRoleAndRemovedAtIsNull(checklistId: UUID, role: MemberRole): ChecklistMember?

    /**
     * Locks the member rows of [userIds] on one list (`FOR UPDATE`, sorted by user id as the
     * "Lock order" decision asks) and returns them as they are now, removed ones included.
     * Read straight from the database, so it never returns an entity this transaction already
     * holds. A user with no row is simply missing from the result.
     */
    @Query(
        value = "SELECT user_id AS userId, role AS role, removed_at IS NOT NULL AS removed " +
            "FROM checklist_members WHERE checklist_id = :checklistId AND user_id IN (:userIds) " +
            "ORDER BY user_id FOR UPDATE",
        nativeQuery = true,
    )
    fun lockMembers(
        @Param("checklistId") checklistId: UUID,
        @Param("userIds") userIds: Collection<UUID>,
    ): List<LockedMember>

    /**
     * The first half of a transfer: the active owner [userId] becomes an EDITOR. Runs before
     * [promoteToOwner], so the one-owner index never sees two owners. Returns 0 if they're no
     * longer the active owner. Use `MemberService.transferOwnership`, not this directly.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_members SET role = 'EDITOR' " +
            "WHERE checklist_id = :checklistId AND user_id = :userId AND removed_at IS NULL AND role = 'OWNER'",
        nativeQuery = true,
    )
    fun demoteOwner(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
    ): Int

    /**
     * The second half of a transfer: the active editor or viewer [userId] becomes the OWNER.
     * Returns 0 if they were removed or are already the owner. Use `MemberService.transferOwnership`.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE checklist_members SET role = 'OWNER' " +
            "WHERE checklist_id = :checklistId AND user_id = :userId AND removed_at IS NULL AND role <> 'OWNER'",
        nativeQuery = true,
    )
    fun promoteToOwner(
        @Param("checklistId") checklistId: UUID,
        @Param("userId") userId: UUID,
    ): Int
}

/** One member row as [ChecklistMemberRepository.lockMembers] read it. */
interface LockedMember {
    val userId: UUID
    val role: String
    val removed: Boolean
}
