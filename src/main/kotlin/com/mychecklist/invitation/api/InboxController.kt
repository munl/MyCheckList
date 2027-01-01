package com.mychecklist.invitation.api

import com.mychecklist.checklist.api.ChecklistResponse
import com.mychecklist.invitation.InvitationService
import com.mychecklist.user.CurrentUser
import com.mychecklist.user.domain.User
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The invitations sent to the signed-in user. The rules live in InvitationService. */
@RestController
@RequestMapping("/api/me/invitations")
class InboxController(private val service: InvitationService) {

    /** Pending invitations to the caller's email, newest first. */
    @GetMapping
    fun inbox(@CurrentUser user: User): List<InboxInvitationResponse> = service.inbox(user)

    /** Joins the list and returns it. Safe to repeat while they're still a member. */
    @PostMapping("/{invitationId}/accept")
    fun accept(@CurrentUser user: User, @PathVariable invitationId: UUID): ChecklistResponse =
        service.accept(user, invitationId)

    /** Safe to repeat. Works on archived lists too. */
    @PostMapping("/{invitationId}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun decline(@CurrentUser user: User, @PathVariable invitationId: UUID) = service.decline(user, invitationId)
}
