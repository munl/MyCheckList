package com.mychecklist.checklist

import com.mychecklist.admin.AdminAuditService
import com.mychecklist.checklist.data.ChecklistMemberRepository
import com.mychecklist.checklist.data.ChecklistRepository
import com.mychecklist.checklist.domain.Checklist
import com.mychecklist.checklist.domain.ChecklistMemberId
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.common.error.ConflictException
import com.mychecklist.common.error.ForbiddenException
import com.mychecklist.common.error.NotFoundException
import com.mychecklist.user.domain.User
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The result of a successful permission check.
 *
 * @property role the caller's own role in the checklist, or null if they aren't a member
 *               (only possible for a super admin).
 * @property viaSuperAdmin true when access was granted only because the caller is a super admin.
 */
data class ChecklistAccess(
    val checklist: Checklist,
    val role: MemberRole?,
    val viaSuperAdmin: Boolean,
)

/** How [ChecklistAccessService.requireAccess] locks the list row until the transaction ends. */
enum class ListLock {
    /** Only reads: no lock. */
    NONE,

    /** Changes something in the list (members, invitations, items...): an archive or delete waits. */
    KEEP,

    /** Changes or deletes the `checklists` row itself: every other write to the list waits. */
    CHANGE,
}

/**
 * THE place that decides who can do what to a checklist. Every endpoint that touches a
 * checklist, its members, invitations or items must go through [requireAccess] first.
 *
 * Rules:
 *  - Not a member, removed, or no such checklist  -> 404, so IDs can't be probed.
 *  - Member, but role too low                     -> 403.
 *  - Checklist archived and the action is a write -> 409 (archived lists are read-only).
 *  - Super admin                                  -> always allowed; writes get audited via [auditIfAdmin].
 *
 * Writes lock the list row before anything is checked, so an archive or delete at the same moment
 * either finishes first (and the write gets its 409 or 404) or waits for the write (#36).
 */
@Service
class ChecklistAccessService(
    private val checklists: ChecklistRepository,
    private val members: ChecklistMemberRepository,
    private val audit: AdminAuditService,
) {

    /**
     * @param minimum the lowest role allowed to perform the action.
     * @param allowArchived whether the action is allowed on an archived list. Defaults to true
     *        only for read-only (VIEWER-level) actions.
     * @param lock how to lock the list. Defaults to a write's lock for anything above VIEWER, so
     *        only pass it for a read that needs a higher role ([ListLock.NONE]), a write that
     *        viewers can do ([ListLock.KEEP]), or a change to the list row ([ListLock.CHANGE]).
     *
     * Must run in the caller's transaction: without one, the lock would be gone on return.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireAccess(
        checklistId: UUID,
        user: User,
        minimum: MemberRole,
        allowArchived: Boolean = minimum == MemberRole.VIEWER,
        lock: ListLock = if (minimum == MemberRole.VIEWER) ListLock.NONE else ListLock.KEEP,
    ): ChecklistAccess {
        val notFound = NotFoundException("Checklist not found")
        // First, so everything read below is as it is once we hold the lock.
        when (lock) {
            ListLock.NONE -> {}
            ListLock.KEEP -> checklists.lockToKeep(checklistId) ?: throw notFound
            ListLock.CHANGE -> checklists.lockToChange(checklistId) ?: throw notFound
        }
        val checklist = checklists.findByIdOrNull(checklistId) ?: throw notFound
        val role = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, user.id!!))?.role

        val access = when {
            role != null && role.atLeast(minimum) -> ChecklistAccess(checklist, role, viaSuperAdmin = false)
            user.isSuperAdmin -> ChecklistAccess(checklist, role, viaSuperAdmin = true)
            role == null -> throw notFound
            else -> throw ForbiddenException("This needs the ${minimum.name.lowercase()} role or higher")
        }

        if (checklist.archivedAt != null && !allowArchived) {
            throw ConflictException("This checklist is archived. Unarchive it to make changes.")
        }
        return access
    }

    /** Call after a successful write. Logs it only when it was done through super admin powers. */
    fun auditIfAdmin(access: ChecklistAccess, user: User, action: String, details: String? = null) {
        if (access.viaSuperAdmin) {
            audit.record(user, action, "checklists", access.checklist.id, details)
        }
    }
}
