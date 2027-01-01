package com.mychecklist.member

import com.mychecklist.checklist.ChecklistAccessService
import com.mychecklist.checklist.ChecklistService
import com.mychecklist.checklist.ListLock
import com.mychecklist.checklist.data.ChecklistMemberRepository
import com.mychecklist.checklist.data.ChecklistRepository
import com.mychecklist.checklist.domain.ChecklistMember
import com.mychecklist.checklist.domain.ChecklistMemberId
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.common.error.BadRequestException
import com.mychecklist.common.error.ConflictException
import com.mychecklist.common.error.ForbiddenException
import com.mychecklist.common.error.NotFoundException
import com.mychecklist.invitation.data.ChecklistInvitationRepository
import com.mychecklist.item.data.ItemAssigneeRepository
import com.mychecklist.member.api.MemberResponse
import com.mychecklist.occurrence.data.OccurrenceItemAssigneeRepository
import com.mychecklist.reward.data.RewardRedemptionRepository
import com.mychecklist.user.data.UserRepository
import com.mychecklist.user.domain.SUPER_ADMINS_NOT_ON_LISTS
import com.mychecklist.user.domain.User
import jakarta.persistence.EntityManager
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val OWNER_CANT_BE_REMOVED = "The owner can't be removed. Transfer ownership instead."
private const val OWNER_CANT_LEAVE = "The owner can't leave. Transfer ownership first."
private const val ALREADY_OWNER = "They already own this list"

@Service
class MemberService(
    private val checklists: ChecklistRepository,
    private val members: ChecklistMemberRepository,
    private val users: UserRepository,
    private val access: ChecklistAccessService,
    private val entityManager: EntityManager,
    private val itemAssignees: ItemAssigneeRepository,
    private val dayItemAssignees: OccurrenceItemAssigneeRepository,
    private val redemptions: RewardRedemptionRepository,
    // The repository, not InvitationService: accepting an invite will use this service.
    private val invitations: ChecklistInvitationRepository,
) {

    /**
     * The list's active members: the owner first, then by join date, ties by user id.
     * Emails go only to the owner and super admins; everyone else gets them left out.
     */
    @Transactional(readOnly = true)
    fun list(user: User, checklistId: UUID): List<MemberResponse> {
        val granted = access.requireAccess(checklistId, user, MemberRole.VIEWER)
        val showEmails = granted.role == MemberRole.OWNER || user.isSuperAdmin
        val active = members.findByIdChecklistIdAndRemovedAtIsNull(checklistId)
        val profiles = users.findAllById(active.map { it.id.userId }).associateBy { it.id!! }

        return active
            // Postgres compares uuids byte by byte, which is the same as their text; UUID.compareTo isn't.
            .sortedWith(
                compareBy<ChecklistMember>({ it.role != MemberRole.OWNER }, { it.joinedAt }, { it.id.userId.toString() }),
            )
            .map { member -> member.toResponse(profiles.getValue(member.id.userId), showEmail = showEmails) }
    }

    /**
     * Owners (and super admins) switch a member between EDITOR and VIEWER. Asking for OWNER is
     * a 400, checked before permissions like the rest of the body: ownership only moves by transfer.
     * The target must be an active member (404) and not the owner (409). Setting the role they
     * already have changes nothing and isn't audited.
     */
    @Transactional
    fun changeRole(user: User, checklistId: UUID, targetUserId: UUID, role: MemberRole): MemberResponse {
        if (role == MemberRole.OWNER) {
            throw BadRequestException("Ownership can only be moved by a transfer")
        }
        val granted = access.requireAccess(checklistId, user, MemberRole.OWNER)
        val target = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, targetUserId))
            ?: throw NotFoundException("Member not found")
        if (target.role == MemberRole.OWNER) {
            throw ConflictException("The owner's role can't be changed. Transfer ownership instead.")
        }

        val oldRole = target.role
        if (oldRole != role) {
            // A targeted update, not `target.role = role`: saving the entity would write back the
            // whole row as it was read, undoing a leave or star change made in the meantime.
            if (members.updateRole(checklistId, targetUserId, role.name) == 0) {
                // They left, were removed (or the list deleted), or became the owner after we read
                // them. Read the row fresh: `refresh` would throw if it's gone, and a lookup would
                // return the stale copy this transaction already holds.
                entityManager.detach(target)
                val now = members.findByIdOrNull(target.id)
                if (now == null || now.removedAt != null) throw NotFoundException("Member not found")
                throw ConflictException("The owner's role can't be changed. Transfer ownership instead.")
            }
            // Reload just this row (new role, and anyone else's latest changes).
            entityManager.refresh(target)
            access.auditIfAdmin(granted, user, "CHANGE_MEMBER_ROLE", "userId=$targetUserId, from=$oldRole, to=$role")
        }
        // Only the owner and super admins get here, and both see emails.
        return target.toResponse(users.findByIdOrNull(targetUserId)!!, showEmail = true)
    }

    /**
     * Owners (and super admins) remove an editor or viewer. Only `removed_at` is set: the row
     * keeps its stars and streaks, so a rejoin brings them back. Not on archived lists (409).
     * The target must be an active member (404) and not the owner (409). A super admin's
     * removal is audited as REMOVE_MEMBER. Their data is cleaned up as in [cleanUpAfterRemoval].
     */
    @Transactional
    fun remove(user: User, checklistId: UUID, targetUserId: UUID) {
        val granted = access.requireAccess(checklistId, user, MemberRole.OWNER)
        val target = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, targetUserId))
            ?: throw NotFoundException("Member not found")
        val role = target.role
        markRemoved(target, ownerMessage = OWNER_CANT_BE_REMOVED)
        cleanUpAfterRemoval(checklistId, targetUserId, causedBy = user, refundReason = "Member removed")
        access.auditIfAdmin(granted, user, "REMOVE_MEMBER", "userId=$targetUserId, role=$role")
    }

    /**
     * An editor or viewer leaves a list, archived or not. Like [remove], only `removed_at` is set.
     * The owner must transfer ownership first (409). A super admin is never a member, so gets 404.
     * Never audited. Their data is cleaned up as in [cleanUpAfterRemoval].
     */
    @Transactional
    fun leave(user: User, checklistId: UUID) {
        access.requireAccess(checklistId, user, MemberRole.VIEWER, allowArchived = true, lock = ListLock.KEEP)
        val me = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, user.id!!))
            ?: throw NotFoundException("Member not found")
        markRemoved(me, ownerMessage = OWNER_CANT_LEAVE)
        cleanUpAfterRemoval(checklistId, user.id!!, causedBy = user, refundReason = "Left the list")
    }

    /**
     * Owners (and super admins) hand the list to an active editor or viewer (#13). At once, no
     * accept step: the target becomes OWNER and the old owner EDITOR; nothing else on either row
     * changes. Not on archived lists (409). Target not an active member -> 404; the target is
     * already the owner -> 400; the target already owns [ChecklistService.MAX_OWNED_CHECKLISTS]
     * lists -> 409. A super admin's transfer is audited as TRANSFER_OWNERSHIP.
     *
     * Both member rows are locked (sorted by user id) and checked again before anything changes,
     * so a second transfer at the same moment finds its caller is no longer the owner (403), and
     * a target who left in the meantime gives 404. Returns the members list as the caller now sees it.
     */
    @Transactional
    fun transferOwnership(user: User, checklistId: UUID, targetUserId: UUID): List<MemberResponse> {
        val granted = access.requireAccess(checklistId, user, MemberRole.OWNER)
        val target = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, targetUserId))
            ?: throw NotFoundException("Member not found")
        if (target.role == MemberRole.OWNER) throw BadRequestException(ALREADY_OWNER)
        val ownerId = if (granted.viaSuperAdmin) {
            members.findFirstByIdChecklistIdAndRoleAndRemovedAtIsNull(checklistId, MemberRole.OWNER)?.id?.userId
                ?: throw NotFoundException("Checklist not found")
        } else {
            user.id!!
        }

        // Lock both rows, then check them again as they are now: another request may have
        // changed either one between the reads above and the lock.
        val locked = members.lockMembers(checklistId, listOf(ownerId, targetUserId)).associateBy { it.userId }
        val owner = locked[ownerId]
        if (owner == null || owner.removed) {
            // The list was deleted, or (for the owner themselves) they're no longer on it.
            throw NotFoundException("Checklist not found")
        }
        if (owner.role != MemberRole.OWNER.name) {
            // Ownership moved after we checked. The owner's own second transfer is now an
            // editor's request; a super admin's was aimed at someone who no longer owns the list.
            if (granted.viaSuperAdmin) throw ConflictException("Ownership was just transferred. Try again.")
            throw ForbiddenException("This needs the owner role or higher")
        }
        val now = locked[targetUserId]
        if (now == null || now.removed) throw NotFoundException("Member not found")
        if (now.role == MemberRole.OWNER.name) throw BadRequestException(ALREADY_OWNER)

        // Two transfers to the same person on different lists at once can take them one or two
        // over the limit: accepted (2026-12-26).
        if (members.countByIdUserIdAndRoleAndRemovedAtIsNull(targetUserId, MemberRole.OWNER) >= ChecklistService.MAX_OWNED_CHECKLISTS) {
            throw ConflictException("They already own the maximum number of lists")
        }

        // Demote first, so the one-owner index never sees two owners. Both rows are locked and
        // checked, so each update must change exactly one row.
        check(members.demoteOwner(checklistId, ownerId) == 1) { "the locked owner row didn't change" }
        check(members.promoteToOwner(checklistId, targetUserId) == 1) { "the locked target row didn't change" }
        access.auditIfAdmin(granted, user, "TRANSFER_OWNERSHIP", "from=$ownerId, to=$targetUserId")

        // The members this transaction read earlier still hold the old roles; drop them so the
        // list below (and its "may I see emails" check) reads the rows as they are now.
        entityManager.flush()
        entityManager.clear()
        return list(user, checklistId)
    }

    /**
     * What happens to someone's data on a list once they're removed or leave (#10/#11), in the
     * same transaction, so a failed removal cleans up nothing:
     *  - they're unassigned from the template items, and from unfinished items on every OPEN day
     *    (finished items and closed days keep them: that's history)
     *  - their PENDING reward requests are cancelled and refunded, decided by [causedBy]
     *  - pending invites to them for this list are revoked: an editor may have sent one without
     *    knowing they were a member, and it would let them back in (#39)
     * Stars they already earned (today included), approved and rejected requests and their
     * member results are kept. Runs after [markRemoved], whose UPDATE holds their member row,
     * so a second removal of the same person waits and then gets 404 instead of running this twice.
     */
    private fun cleanUpAfterRemoval(checklistId: UUID, userId: UUID, causedBy: User, refundReason: String) {
        itemAssignees.deleteForMember(checklistId, userId)
        dayItemAssignees.deleteUnfinishedOnOpenDays(checklistId, userId)
        redemptions.cancelPendingAndRefund(checklistId, userId, causedBy.id!!, refundReason)
        invitations.revokePendingFor(checklistId, userId)
    }

    /** Sets `removed_at` on [member] with a targeted update; 409 with [ownerMessage] for the owner. */
    private fun markRemoved(member: ChecklistMember, ownerMessage: String) {
        if (member.role == MemberRole.OWNER) throw ConflictException(ownerMessage)
        if (members.markRemoved(member.id.checklistId, member.id.userId) == 0) {
            // They left, were removed (or the list deleted), or became the owner after we read
            // them. Read the row fresh, as in changeRole.
            entityManager.detach(member)
            val now = members.findByIdOrNull(member.id)
            if (now == null || now.removedAt != null) throw NotFoundException("Member not found")
            throw ConflictException(ownerMessage)
        }
        // The entity this transaction holds is now out of date; drop it.
        entityManager.detach(member)
    }

    private fun ChecklistMember.toResponse(profile: User, showEmail: Boolean) = MemberResponse(
        userId = id.userId,
        displayName = profile.displayName,
        photoUrl = profile.photoUrl,
        email = profile.email.takeIf { showEmail },
        role = role,
        joinedAt = joinedAt,
        starBalance = starBalance,
        currentStreak = currentStreak,
        longestStreak = longestStreak,
    )

    /**
     * Adds someone to a list. If they were a member before (soft removed), their old row is
     * restored so their stars and streaks come back, with a new join date. Use this instead of
     * saving a new [ChecklistMember], which would overwrite that row.
     *
     * A restored row gets [role], so it never keeps an old OWNER role. Someone who is already
     * an active member is left as they are: their role only changes through the members API.
     *
     * Owners can't be added this way; they only come from creating a list or a transfer.
     * Super admins can't be added at all (403): they oversee lists without being members.
     * Nobody can join an archived list (409), and a list that doesn't exist gives 404.
     * The caller isn't a member yet, so [com.mychecklist.checklist.ChecklistAccessService.requireAccess] can't check this.
     */
    @Transactional
    fun addOrRestore(checklistId: UUID, userId: UUID, role: MemberRole): ChecklistMember {
        require(role != MemberRole.OWNER) { "Owners come from creating a list or a transfer, not from joining" }
        if (users.findByIdOrNull(userId)?.isSuperAdmin == true) throw ForbiddenException(SUPER_ADMINS_NOT_ON_LISTS)
        // Locked like requireAccess does for a write, so an archive or delete can't slip in (#36).
        val archived = checklists.lockToKeep(checklistId) ?: throw NotFoundException("Checklist not found")
        if (archived) {
            throw ConflictException("This checklist is archived. Unarchive it to make changes.")
        }
        val id = ChecklistMemberId(checklistId, userId)
        // Each step does nothing if it isn't needed, so this is safe when called twice at once (#17).
        if (members.insertIfAbsent(checklistId, userId, role.name) == 0) {
            members.restoreRemoved(checklistId, userId, role.name)
        }
        val member = members.findByIdOrNull(id)!!
        // The caller may have read this row before; reload just it, leaving their other entities alone.
        entityManager.refresh(member)
        return member
    }
}
