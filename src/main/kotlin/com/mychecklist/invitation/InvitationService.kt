package com.mychecklist.invitation

import com.mychecklist.checklist.ChecklistAccess
import com.mychecklist.checklist.ChecklistAccessService
import com.mychecklist.checklist.ChecklistService
import com.mychecklist.checklist.ListLock
import com.mychecklist.checklist.api.ChecklistResponse
import com.mychecklist.checklist.data.ChecklistMemberRepository
import com.mychecklist.checklist.data.ChecklistRepository
import com.mychecklist.checklist.domain.ChecklistMemberId
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.common.error.BadRequestException
import com.mychecklist.common.error.ConflictException
import com.mychecklist.common.error.ForbiddenException
import com.mychecklist.common.error.NotFoundException
import com.mychecklist.invitation.api.InboxInvitationResponse
import com.mychecklist.invitation.api.InvitationResponse
import com.mychecklist.invitation.data.ChecklistInvitationRepository
import com.mychecklist.invitation.data.LockedInvitation
import com.mychecklist.invitation.domain.ChecklistInvitation
import com.mychecklist.invitation.domain.InvitationStatus
import com.mychecklist.member.MemberService
import com.mychecklist.user.data.UserRepository
import com.mychecklist.user.domain.SUPER_ADMINS_NOT_ON_LISTS
import com.mychecklist.user.domain.User
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class InvitationService(
    private val invitations: ChecklistInvitationRepository,
    private val members: ChecklistMemberRepository,
    private val users: UserRepository,
    private val access: ChecklistAccessService,
    private val checklists: ChecklistRepository,
    private val checklistService: ChecklistService,
    private val memberService: MemberService,
) {

    /**
     * Invites an email to a list (#39). Returns nothing, and what it does must never tell the
     * caller something they can't already see:
     *  - a super admin's email is saved like any other (their inbox just won't show it)
     *  - an active member's email is a 409 for the owner and super admins, who see members'
     *    emails anyway, but is saved like any other for an editor, who doesn't
     * If there's already a pending invite, no second one is saved: see [sendAgain].
     * Never log the email.
     */
    @Transactional
    fun send(user: User, checklistId: UUID, email: String, role: MemberRole) {
        if (role == MemberRole.OWNER) throw BadRequestException("Ownership can only be moved by a transfer")
        val granted = access.requireAccess(checklistId, user, MemberRole.EDITOR)
        val seesAll = granted.seesAllInvitations
        if (role == MemberRole.EDITOR && !seesAll) throw ForbiddenException("Only the owner can invite editors")

        val invitee = email.lowercase()
        if (seesAll && isActiveMember(checklistId, invitee)) throw ConflictException("They're already a member")

        // Normally one pass. Another is needed only if someone sends or revokes the same invite
        // at this moment, so this never treats an invite that's just gone as still pending.
        repeat(MAX_ATTEMPTS) {
            val pending = invitations.lockPending(checklistId, invitee)
            if (pending != null) {
                sendAgain(granted, user, pending, role)
                return
            }
            // Two invites at once can go one or two over the limit: accepted (2026-12-29).
            if (invitations.countPending(checklistId) >= MAX_PENDING_INVITATIONS) {
                throw ConflictException("This list has too many pending invitations")
            }
            invitations.markExpired(checklistId, invitee)
            val id = UUID.randomUUID()
            if (invitations.insertIfNonePending(id, checklistId, invitee, role.name, user.id!!, granted.role?.name) == 1) {
                access.auditIfAdmin(granted, user, "INVITE_MEMBER", "invitationId=$id, role=$role")
                return
            }
        }
        throw ConflictException("This invitation is being changed by someone else. Try again.")
    }

    /**
     * Someone invited an email whose invite is still [pending] (and locked). The owner and super
     * admins can change its role this way: they become its sender, so an editor who sent it can
     * still see it but not revoke it. An editor's repeat never changes the invite.
     */
    private fun sendAgain(granted: ChecklistAccess, user: User, pending: LockedInvitation, role: MemberRole) {
        val userId = user.id!!
        if (granted.seesAllInvitations && pending.role != role.name) {
            pending.invitedBy?.takeIf { it != userId }?.let { invitations.recordRepeat(pending.id, it) }
            invitations.changeRole(pending.id, role.name, userId, granted.role?.name)
            access.auditIfAdmin(
                granted, user, "CHANGE_INVITATION_ROLE", "invitationId=${pending.id}, from=${pending.role}, to=$role",
            )
        } else if (pending.invitedBy != userId) {
            invitations.recordRepeat(pending.id, userId)
        }
    }

    /**
     * Newest first. The owner and super admins see every pending invitation. Editors see the ones
     * they sent or repeated, and for 30 days also those someone else revoked, with who did it.
     * A super admin is never named, except to super admins: nobody should learn who they are.
     */
    @Transactional(readOnly = true)
    fun list(user: User, checklistId: UUID): List<InvitationResponse> {
        val granted = access.requireAccess(checklistId, user, MemberRole.EDITOR, allowArchived = true, lock = ListLock.NONE)
        val shown = if (granted.seesAllInvitations) invitations.findPending(checklistId)
        else invitations.findShownToEditor(checklistId, user.id!!)
        val people = users.findAllById(shown.flatMap { listOfNotNull(it.invitedBy, it.revokedBy) }.distinct())
            .associateBy { it.id!! }
        return shown.map {
            // By their role when they sent it: today's could reveal who became, or was, a super admin.
            val sender = people[it.invitedBy].takeIf { _ -> it.invitedByRole != null || user.isSuperAdmin }
            InvitationResponse(
                id = it.id!!,
                email = it.inviteeEmail,
                role = it.role,
                status = it.status,
                invitedBy = sender?.id,
                invitedByName = sender?.displayName,
                // No role means a super admin or the clean-up revoked it: name nobody.
                revokedByName = it.revokedByRole?.let { _ -> people[it.revokedBy]?.displayName },
                revokedByRole = it.revokedByRole,
                createdAt = it.createdAt,
                expiresAt = it.expiresAt,
            )
        }
    }

    /**
     * Revokes a pending invitation. One that isn't pending or that the caller can't see is a 404; one an editor
     * only repeated is a 403, so they can't cancel someone else's invite.
     */
    @Transactional
    fun revoke(user: User, checklistId: UUID, invitationId: UUID) {
        val granted = access.requireAccess(checklistId, user, MemberRole.EDITOR)
        if (pendingVisibleTo(granted, user).none { it.id == invitationId }) throw NotFoundException(INVITATION_NOT_FOUND)
        // Lock it before checking who sent it: the owner may be taking it over at this moment
        // (see [sendAgain]). Null if it was answered, revoked or expired since we read it.
        val invitation = invitations.lockPendingById(invitationId) ?: throw NotFoundException(INVITATION_NOT_FOUND)
        if (!granted.seesAllInvitations && invitation.invitedBy != user.id) {
            throw ForbiddenException("Only the owner or the person who sent this invitation can revoke it")
        }
        invitations.revoke(invitationId, user.id!!, granted.role?.name)
        access.auditIfAdmin(granted, user, "REVOKE_INVITATION", "invitationId=$invitationId, role=${invitation.role}")
    }

    // --- the invited person's side -------------------------------------------
    // These don't use requireAccess: the caller usually isn't on the list. What lets them in is
    // that the invite is to their email, which Firebase has verified (UserService.syncFromToken).

    /** Pending invitations to the caller, newest first. Always empty for a super admin. */
    @Transactional(readOnly = true)
    fun inbox(user: User): List<InboxInvitationResponse> {
        if (user.isSuperAdmin) return emptyList()
        val shown = invitations.findInbox(user.email, user.id!!)
        val lists = checklists.findAllById(shown.map { it.checklistId }.distinct()).associateBy { it.id!! }
        // No role means a super admin sent it: name nobody, as in [list].
        val senders = users.findAllById(shown.filter { it.invitedByRole != null }.mapNotNull { it.invitedBy }.distinct())
            .associateBy { it.id!! }
        return shown.mapNotNull {
            InboxInvitationResponse(
                id = it.id!!,
                checklistTitle = lists[it.checklistId]?.title ?: return@mapNotNull null, // deleted just now
                invitedByName = if (it.invitedByRole == null) null else senders[it.invitedBy]?.displayName,
                role = it.role,
                createdAt = it.createdAt,
                expiresAt = it.expiresAt,
            )
        }
    }

    /**
     * Joins the list with the invited role (or brings a removed member back) and returns it. 404
     * unless the invite is to the caller and pending; 409 on an archived list; 403 for a super
     * admin. Accepting again returns the list again, while they're still a member.
     *
     * Locks in the "Lock order" of PROGRESS.md: the list, their member row (if any), the invite.
     */
    @Transactional
    fun accept(user: User, invitationId: UUID): ChecklistResponse {
        if (user.isSuperAdmin) throw ForbiddenException(SUPER_ADMINS_NOT_ON_LISTS)
        val userId = user.id!!
        val notFound = NotFoundException(INVITATION_NOT_FOUND)
        val checklistId = invitations.findChecklistId(invitationId, user.email) ?: throw notFound
        checklists.lockToKeep(checklistId) ?: throw notFound
        members.lockMembers(checklistId, listOf(userId))
        val invitation = invitations.lockPendingById(invitationId)
        // Read after the locks, so an accept that was running at the same moment counts.
        val onTheList = members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, userId)) != null

        if (invitation == null) {
            val acceptedBefore = invitations.findStatus(invitationId) == InvitationStatus.ACCEPTED.name
            if (!acceptedBefore || !onTheList) throw notFound
        } else {
            // Pending, but they're already on the list: it isn't in their inbox either.
            if (onTheList) throw notFound
            memberService.addOrRestore(checklistId, userId, MemberRole.valueOf(invitation.role))
            check(invitations.markAccepted(invitationId, userId) == 1) { "the locked invitation didn't change" }
        }
        return checklistService.get(user, checklistId)
    }

    /**
     * Turns the invite down, on an archived list too. 404 unless it's to the caller and pending;
     * 403 for a super admin. Declining again changes nothing.
     */
    @Transactional
    fun decline(user: User, invitationId: UUID) {
        if (user.isSuperAdmin) throw ForbiddenException(SUPER_ADMINS_NOT_ON_LISTS)
        invitations.findChecklistId(invitationId, user.email) ?: throw NotFoundException(INVITATION_NOT_FOUND)
        if (invitations.decline(invitationId, user.id!!) == 0 &&
            invitations.findStatus(invitationId) != InvitationStatus.DECLINED.name
        ) {
            throw NotFoundException(INVITATION_NOT_FOUND)
        }
    }

    /** At most about [MAX_PENDING_INVITATIONS] rows. */
    private fun pendingVisibleTo(granted: ChecklistAccess, user: User): List<ChecklistInvitation> {
        val checklistId = granted.checklist.id!!
        return if (granted.seesAllInvitations) invitations.findPending(checklistId)
        else invitations.findPendingSentOrRepeatedBy(checklistId, user.id!!)
    }

    private val ChecklistAccess.seesAllInvitations: Boolean
        get() = role == MemberRole.OWNER || viaSuperAdmin

    private fun isActiveMember(checklistId: UUID, email: String): Boolean {
        val userId = users.findByEmail(email)?.id ?: return false
        return members.findByIdAndRemovedAtIsNull(ChecklistMemberId(checklistId, userId)) != null
    }

    companion object {
        const val MAX_PENDING_INVITATIONS = 50
        private const val MAX_ATTEMPTS = 3
        private const val INVITATION_NOT_FOUND = "Invitation not found"
    }
}
