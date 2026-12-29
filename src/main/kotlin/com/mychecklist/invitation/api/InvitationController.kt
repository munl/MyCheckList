package com.mychecklist.invitation.api

import com.mychecklist.invitation.InvitationService
import com.mychecklist.user.CurrentUser
import com.mychecklist.user.domain.User
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** A list's invitations, for its owner and editors. The rules live in InvitationService. */
@RestController
@RequestMapping("/api/checklists/{id}/invitations")
class InvitationController(private val service: InvitationService) {

    /** Editors and up; only the owner can invite editors. No body, so the answer never says who has an account. */
    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun send(@CurrentUser user: User, @PathVariable id: UUID, @Valid @RequestBody body: SendInvitationRequest) =
        service.send(user, id, body.email!!, body.role!!)

    /** Newest first. The owner sees all pending ones; editors their own, and who revoked them. */
    @GetMapping
    fun list(@CurrentUser user: User, @PathVariable id: UUID): List<InvitationResponse> =
        service.list(user, id)

    /** The owner can revoke any invitation, an editor only the ones they sent. */
    @DeleteMapping("/{invitationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revoke(@CurrentUser user: User, @PathVariable id: UUID, @PathVariable invitationId: UUID) =
        service.revoke(user, id, invitationId)
}
