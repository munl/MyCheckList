package com.mychecklist.invitation

import com.jayway.jsonpath.JsonPath
import com.mychecklist.admin.data.AdminAuditLogRepository
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.support.SUPER_ADMIN_EMAIL
import com.mychecklist.support.TestChecklists
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import com.mychecklist.support.superAdmin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Sending, listing and revoking a list's invitations (EDITOR+). Rules from #38 (agreed 2026-12-29):
 *  - `POST /api/checklists/{id}/invitations` with `{"email", "role"}` -> 204, no body, so the
 *    answer is the same whoever is invited. Only the owner (or a super admin) can invite editors
 *  - inviting a super admin's email looks like any other invite: saved and shown as pending
 *  - inviting an active member: 409 for the owner and super admins, who can see members' emails
 *    anyway; for an editor it looks like any other invite, so they can't find out whose email it is
 *  - a repeat of a pending invite adds no second one (204). An editor who repeats someone
 *    else's then sees that invite in their list, so theirs doesn't look like it failed
 *  - the owner (or a super admin) repeating it with another role changes that invite: new role,
 *    another 30 days, and they become its sender, so an editor can't revoke it any more. An
 *    editor's repeat never changes the role (agreed in the PR #44 review)
 *  - a repeat while that invite is being revoked is saved as a new invite, not lost
 *  - an expired invite is replaced by a new one
 *  - at most 50 pending invites per list (409)
 *  - `GET .../invitations`: the owner and super admins see all pending invites, editors the ones they
 *    sent or repeated
 *  - `DELETE .../invitations/{invitationId}` -> 204; what the caller can't see is 404. An editor who
 *    only repeated an invite can see it but not revoke it (403)
 *  - leaving or being removed revokes that person's pending invites to that list
 *  - archived lists: listing only (409 for the rest)
 *  - a super admin's changes are audited, without the email
 * Order when several apply: body (400), caller (404, 403), archived (409), already a member (409),
 * repeat (204), then the limit (409).
 *
 * What the invited person sees (the inbox) is #40.
 */
@SpringBootTest(properties = ["app.super-admin-emails=$SUPER_ADMIN_EMAIL"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, TestChecklists::class)
@ExtendWith(OutputCaptureExtension::class)
class SendAndRevokeInvitationsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val checklists: TestChecklists,
    private val jdbc: JdbcTemplate,
    private val auditLog: AdminAuditLogRepository,
    private val dataSource: DataSource,
) {

    // --- helpers ------------------------------------------------------------

    private fun newEmail(name: String = "guest") = "$name-${UUID.randomUUID()}@example.com"

    private fun inviteBody(listId: UUID, who: RequestPostProcessor, body: String) =
        mvc.post("/api/checklists/$listId/invitations") {
            with(who)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun invite(listId: UUID, who: RequestPostProcessor, email: String, role: String = "VIEWER") =
        inviteBody(listId, who, """{"email": "$email", "role": "$role"}""")

    /** Sends an invite that must work, and returns its id. */
    private fun invited(listId: UUID, who: RequestPostProcessor, email: String, role: String = "VIEWER"): UUID {
        invite(listId, who, email, role).andExpect { status { isNoContent() } }
        return rows(listId, email).single { it["status"] == "PENDING" }["id"] as UUID
    }

    private fun invitations(listId: UUID, who: RequestPostProcessor) =
        mvc.get("/api/checklists/$listId/invitations") { with(who) }

    private fun listedEmails(listId: UUID, who: RequestPostProcessor): List<String> =
        JsonPath.read(
            invitations(listId, who).andExpect { status { isOk() } }.andReturn().response.contentAsString,
            "$[*].email",
        )

    private fun revoke(listId: UUID, who: RequestPostProcessor, invitationId: UUID) =
        mvc.delete("/api/checklists/$listId/invitations/$invitationId") { with(who) }

    /** Every stored invite to [email] on the list, oldest first, whatever its status. */
    private fun rows(listId: UUID, email: String): List<Map<String, Any?>> =
        jdbc.queryForList(
            "SELECT * FROM checklist_invitations WHERE checklist_id = ? AND invitee_email = ? ORDER BY created_at",
            listId, email,
        )

    private fun invitationCount(listId: UUID): Int =
        jdbc.queryForObject("SELECT count(*) FROM checklist_invitations WHERE checklist_id = ?", Int::class.java, listId)!!

    private fun statusOf(invitationId: UUID): String =
        jdbc.queryForObject("SELECT status FROM checklist_invitations WHERE id = ?", String::class.java, invitationId)!!

    /** Moves the invite back 31 days: past its expiry date, but still marked PENDING. */
    private fun expire(invitationId: UUID) {
        val updated = jdbc.update(
            "UPDATE checklist_invitations SET created_at = created_at - interval '31 days', " +
                "expires_at = expires_at - interval '31 days' WHERE id = ?",
            invitationId,
        )
        check(updated == 1) { "expected one invitation to expire, got $updated" }
    }

    /** Fills the list with [count] pending invites, straight into the database. */
    private fun addPendingInvites(listId: UUID, count: Int) {
        jdbc.update(
            "INSERT INTO checklist_invitations (checklist_id, invitee_email, role) " +
                "SELECT ?, 'bulk-' || g || '@example.com', 'VIEWER' FROM generate_series(1, ?) g",
            listId, count,
        )
    }

    private fun member(listId: UUID, name: String, role: MemberRole, email: String = newEmail(name)): RequestPostProcessor =
        signedIn(name, email = email).also { checklists.addMember(listId, it, role) }

    private fun removeMember(listId: UUID, owner: RequestPostProcessor, target: RequestPostProcessor) {
        mvc.delete("/api/checklists/$listId/members/${checklists.userId(target)}") { with(owner) }
            .andExpect { status { isNoContent() } }
    }

    private fun archive(listId: UUID, owner: RequestPostProcessor) {
        mvc.post("/api/checklists/$listId/archive") { with(owner) }.andExpect { status { isOk() } }
    }

    private fun auditRowsFor(listId: UUID) = auditLog.findAll().filter { it.targetId == listId }

    private fun ResultActionsDsl.expectNotFound(detail: String) = andExpect {
        status { isNotFound() }
        jsonPath("$.detail") { value(detail) }
    }

    private fun ResultActionsDsl.expectConflict(detail: String) = andExpect {
        status { isConflict() }
        jsonPath("$.detail") { value(detail) }
    }

    // --- sending ------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["EDITOR", "VIEWER"])
    fun `the owner can invite editors and viewers, for 30 days`(role: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()

        invite(id, owner, email, role).andExpect {
            status { isNoContent() }
            content { string("") }
        }

        val row = rows(id, email).single()
        assertEquals("PENDING", row["status"])
        assertEquals(role, row["role"])
        assertEquals(checklists.userId(owner), row["invited_by"])
        val lastsAbout30Days = jdbc.queryForObject(
            "SELECT expires_at - now() BETWEEN interval '29 days 23 hours' AND interval '30 days 1 hour' " +
                "FROM checklist_invitations WHERE id = ?",
            Boolean::class.java, row["id"],
        )!!
        assertTrue(lastsAbout30Days)
    }

    @Test
    fun `an editor can invite viewers, but not editors (403)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)

        invite(id, editor, newEmail(), "VIEWER").andExpect { status { isNoContent() } }
        invite(id, editor, newEmail(), "EDITOR").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Only the owner can invite editors") }
        }

        assertEquals(1, invitationCount(id))
    }

    @Test
    fun `a viewer can't invite, list or revoke (403)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val viewer = member(id, "viewer", MemberRole.VIEWER)
        val invitation = invited(id, owner, newEmail())

        invite(id, viewer, newEmail()).andExpect { status { isForbidden() } }
        invitations(id, viewer).andExpect { status { isForbidden() } }
        revoke(id, viewer, invitation).andExpect { status { isForbidden() } }

        assertEquals(1, invitationCount(id))
        assertEquals("PENDING", statusOf(invitation))
    }

    @Test
    fun `an outsider, a removed member and an unknown list all get 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val removed = member(id, "removed", MemberRole.EDITOR)
        removeMember(id, owner, removed)
        val invitation = invited(id, owner, newEmail())

        for ((listId, who) in listOf(id to signedIn("outsider"), id to removed, UUID.randomUUID() to owner)) {
            invite(listId, who, newEmail()).expectNotFound("Checklist not found")
            invitations(listId, who).expectNotFound("Checklist not found")
            revoke(listId, who, invitation).expectNotFound("Checklist not found")
        }

        assertEquals(1, invitationCount(id))
        assertEquals("PENDING", statusOf(invitation))
    }

    @Test
    fun `the email is stored in lowercase, so a different case is a repeat`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail("sam")

        invite(id, owner, email.uppercase()).andExpect { status { isNoContent() } }
        invite(id, owner, email).andExpect { status { isNoContent() } }

        assertEquals(1, rows(id, email).size)
        assertEquals(1, invitationCount(id))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            """{"role": "VIEWER"}""",
            """{"email": null, "role": "VIEWER"}""",
            """{"email": "", "role": "VIEWER"}""",
            """{"email": "not-an-email", "role": "VIEWER"}""",
            """{"email": "sam@example.com"}""",
            """{"email": "sam@example.com", "role": null}""",
            """{"email": "sam@example.com", "role": "OWNER"}""",
            """{"email": "sam@example.com", "role": "viewer"}""",
            """{"email": "sam@example.com", "role": 1}""",
        ],
    )
    fun `a bad email or role gets 400, before permissions, and nothing is saved`(body: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val viewer = member(id, "viewer", MemberRole.VIEWER)

        inviteBody(id, owner, body).andExpect { status { isBadRequest() } }
        inviteBody(id, viewer, body).andExpect { status { isBadRequest() } }

        assertEquals(0, invitationCount(id))
    }

    // --- what the inviter may find out --------------------------------------

    @Test
    fun `inviting a super admin looks the same as inviting an email with no account`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        checklists.userId(superAdmin) // make sure they've signed in
        val nobody = newEmail()

        for (email in listOf(nobody, SUPER_ADMIN_EMAIL)) {
            invite(id, owner, email).andExpect {
                status { isNoContent() }
                content { string("") }
            }
        }

        assertEquals(setOf(nobody, SUPER_ADMIN_EMAIL), listedEmails(id, owner).toSet())
    }

    @Test
    fun `an editor inviting someone already on the list can't tell`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val samsEmail = newEmail("sam")
        val sam = member(id, "Sam", MemberRole.EDITOR, email = samsEmail)
        val nobody = newEmail()

        for (email in listOf(nobody, samsEmail)) {
            invite(id, editor, email).andExpect {
                status { isNoContent() }
                content { string("") }
            }
        }

        assertEquals(setOf(nobody, samsEmail), listedEmails(id, editor).toSet())
        // Sam is still a member, with the same role.
        mvc.get("/api/checklists/$id") { with(sam) }.andExpect { jsonPath("$.myRole") { value("EDITOR") } }
    }

    @Test
    fun `the owner and super admins are told when someone is already a member (409)`() {
        val ownerEmail = newEmail("owner")
        val owner = signedIn("owner", email = ownerEmail)
        val id = checklists.createList(owner)
        val samsEmail = newEmail("sam")
        member(id, "Sam", MemberRole.VIEWER, email = samsEmail)

        invite(id, owner, samsEmail).expectConflict("They're already a member")
        invite(id, owner, samsEmail.uppercase()).expectConflict("They're already a member")
        invite(id, owner, ownerEmail).expectConflict("They're already a member")
        invite(id, superAdmin, samsEmail).expectConflict("They're already a member")

        assertEquals(0, invitationCount(id))
        assertTrue(auditRowsFor(id).isEmpty())
    }

    @Test
    fun `a removed member can be invited again`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val samsEmail = newEmail("sam")
        val sam = member(id, "Sam", MemberRole.VIEWER, email = samsEmail)
        removeMember(id, owner, sam)

        invited(id, owner, samsEmail)

        assertEquals(listOf(samsEmail), listedEmails(id, owner))
    }

    // --- repeats, expiry and the limit --------------------------------------

    @Test
    fun `a repeat with the same role, or from an editor, doesn't change the invite`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invited(id, owner, email, "EDITOR")
        val before = rows(id, email)

        invite(id, owner, email, "EDITOR").andExpect { status { isNoContent() } }
        invite(id, editor, email, "VIEWER").andExpect { status { isNoContent() } }

        assertEquals(before, rows(id, email))
    }

    @ParameterizedTest
    @CsvSource("VIEWER, EDITOR", "EDITOR, VIEWER")
    fun `the owner inviting again with another role changes the same invite, for another 30 days`(from: String, to: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val invitation = invited(id, owner, email, from)
        jdbc.update("UPDATE checklist_invitations SET expires_at = now() + interval '1 day' WHERE id = ?", invitation)

        invite(id, owner, email, to).andExpect {
            status { isNoContent() }
            content { string("") }
        }

        val row = rows(id, email).single()
        assertEquals(invitation, row["id"])
        assertEquals("PENDING", row["status"])
        assertEquals(to, row["role"])
        val restarted = jdbc.queryForObject(
            "SELECT expires_at > now() + interval '29 days' FROM checklist_invitations WHERE id = ?",
            Boolean::class.java, invitation,
        )!!
        assertTrue(restarted, "the 30 days start again")
        assertTrue(auditRowsFor(id).isEmpty())
    }

    @Test
    fun `when the owner upgrades an editor's invite, the editor still sees it but can't revoke or downgrade it`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, editor, email, "VIEWER")

        invite(id, owner, email, "EDITOR").andExpect { status { isNoContent() } }
        invite(id, editor, email, "VIEWER").andExpect { status { isNoContent() } }

        invitations(id, editor).andExpect {
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].id") { value(invitation.toString()) }
            jsonPath("$[0].role") { value("EDITOR") }
            jsonPath("$[0].invitedByName") { value("Olive") }
        }
        revoke(id, editor, invitation).andExpect { status { isForbidden() } }
        assertEquals("PENDING", statusOf(invitation))
        revoke(id, owner, invitation).andExpect { status { isNoContent() } }
    }

    @Test
    fun `a super admin changing an invite's role is audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val invitation = invited(id, owner, email, "VIEWER")

        invite(id, superAdmin, email, "EDITOR").andExpect { status { isNoContent() } }

        val entry = auditRowsFor(id).single()
        assertEquals("CHANGE_INVITATION_ROLE", entry.action)
        assertEquals("invitationId=$invitation, from=VIEWER, to=EDITOR", entry.details)
    }

    @Test
    fun `an expired invite isn't listed and doesn't block a new one`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val old = invited(id, owner, email, "VIEWER")
        expire(old)
        assertEquals(emptyList(), listedEmails(id, owner))

        val new = invited(id, owner, email, "EDITOR")

        assertEquals("EXPIRED", statusOf(old))
        assertEquals("EDITOR", rows(id, email).single { it["id"] == new }["role"])
        assertEquals(listOf(email), listedEmails(id, owner))
    }

    @Test
    fun `a list can have 50 pending invites, and the next one gets 409`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        addPendingInvites(id, 49)
        val fiftieth = newEmail()
        invited(id, owner, fiftieth)

        invite(id, owner, newEmail()).expectConflict("This list has too many pending invitations")
        // A repeat adds nothing, so it's still fine.
        invite(id, owner, fiftieth).andExpect { status { isNoContent() } }

        assertEquals(50, invitationCount(id))
    }

    @Test
    fun `expired and revoked invites don't count towards the limit`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        addPendingInvites(id, 48)
        expire(invited(id, owner, newEmail()))
        revoke(id, owner, invited(id, owner, newEmail())).andExpect { status { isNoContent() } }

        invite(id, owner, newEmail()).andExpect { status { isNoContent() } }
        invite(id, owner, newEmail()).andExpect { status { isNoContent() } }
        invite(id, owner, newEmail()).andExpect { status { isConflict() } }
    }

    // --- listing ------------------------------------------------------------

    @Test
    fun `the owner sees every pending invite, newest first, with who sent it`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "Eddie", MemberRole.EDITOR)
        val first = newEmail("first")
        val second = newEmail("second")
        val firstId = invited(id, owner, first, "EDITOR")
        val secondId = invited(id, editor, second, "VIEWER")

        invitations(id, owner).andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(2) }
            jsonPath("$[0].id") { value(secondId.toString()) }
            jsonPath("$[0].email") { value(second) }
            jsonPath("$[0].role") { value("VIEWER") }
            jsonPath("$[0].invitedBy") { value(checklists.userId(editor).toString()) }
            jsonPath("$[0].invitedByName") { value("Eddie") }
            jsonPath("$[0].createdAt") { isNotEmpty() }
            jsonPath("$[0].expiresAt") { isNotEmpty() }
            jsonPath("$[1].id") { value(firstId.toString()) }
            jsonPath("$[1].email") { value(first) }
            jsonPath("$[1].role") { value("EDITOR") }
            jsonPath("$[1].invitedByName") { value("Olive") }
        }
        assertEquals(listOf(second, first), listedEmails(id, superAdmin))
        assertTrue(auditRowsFor(id).isEmpty(), "reading isn't audited")
    }

    @Test
    fun `an editor sees only the invites they sent`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val otherEditor = member(id, "other", MemberRole.EDITOR)
        val mine = newEmail("mine")
        invited(id, owner, newEmail())
        invited(id, otherEditor, newEmail())
        invited(id, editor, mine)

        assertEquals(listOf(mine), listedEmails(id, editor))
    }

    @Test
    fun `an editor who repeats someone else's invite sees that same invite, not a second one`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val otherEditor = member(id, "other", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, owner, email, "EDITOR")
        assertEquals(emptyList(), listedEmails(id, editor))

        // Twice, as a double tap would.
        repeat(2) { invite(id, editor, email, "VIEWER").andExpect { status { isNoContent() } } }

        // The invite as it really is: the owner's, with the role the owner chose.
        invitations(id, editor).andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].id") { value(invitation.toString()) }
            jsonPath("$[0].email") { value(email) }
            jsonPath("$[0].role") { value("EDITOR") }
            jsonPath("$[0].invitedBy") { value(checklists.userId(owner).toString()) }
            jsonPath("$[0].invitedByName") { value("Olive") }
        }
        assertEquals(listOf(email), listedEmails(id, owner))
        assertEquals(emptyList(), listedEmails(id, otherEditor))
        assertEquals(1, invitationCount(id))
    }

    @Test
    fun `invites to another list aren't shown`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val other = checklists.createList(owner, title = "Other")
        invited(other, owner, newEmail())

        assertEquals(emptyList(), listedEmails(id, owner))
    }

    // --- revoking -----------------------------------------------------------

    @Test
    fun `the owner can revoke any invite, and then invite that person again`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, editor, email)

        revoke(id, owner, invitation).andExpect { status { isNoContent() } }

        val row = rows(id, email).single()
        assertEquals("REVOKED", row["status"])
        assertTrue(row["responded_at"] != null, "responded_at records when it was revoked")
        assertEquals(emptyList(), listedEmails(id, owner))
        invited(id, owner, email)
        assertEquals(listOf(email), listedEmails(id, owner))
    }

    @Test
    fun `an editor can revoke their own invite, but someone else's gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val mine = invited(id, editor, newEmail())
        val owners = invited(id, owner, newEmail())

        revoke(id, editor, mine).andExpect { status { isNoContent() } }
        revoke(id, editor, owners).expectNotFound("Invitation not found")

        assertEquals("REVOKED", statusOf(mine))
        assertEquals("PENDING", statusOf(owners))
    }

    @Test
    fun `an editor who only repeated an invite can't revoke it (403), and it goes when the sender revokes it`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sender = member(id, "sender", MemberRole.EDITOR)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, sender, email)
        invite(id, editor, email).andExpect { status { isNoContent() } }

        revoke(id, editor, invitation).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Only the owner or the person who sent this invitation can revoke it") }
        }
        assertEquals("PENDING", statusOf(invitation))

        revoke(id, sender, invitation).andExpect { status { isNoContent() } }
        assertEquals(emptyList(), listedEmails(id, editor))
    }

    @Test
    fun `an invite that's revoked, expired, on another list or unknown gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val other = checklists.createList(owner, title = "Other")
        val revoked = invited(id, owner, newEmail())
        revoke(id, owner, revoked).andExpect { status { isNoContent() } }
        val expired = invited(id, owner, newEmail())
        expire(expired)
        val onOtherList = invited(other, owner, newEmail())

        for (invitation in listOf(revoked, expired, onOtherList, UUID.randomUUID())) {
            revoke(id, owner, invitation).expectNotFound("Invitation not found")
        }

        assertEquals("PENDING", statusOf(onOtherList))
    }

    // --- leaving or being removed -------------------------------------------

    /**
     * An editor can invite someone who is already on the list without knowing it. That invite is
     * hidden from the member, so if it outlived their membership it would let them back in.
     */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `leaving or being removed revokes their pending invite to that list only`(leaves: Boolean) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val other = checklists.createList(owner, title = "Other")
        val editor = member(id, "editor", MemberRole.EDITOR)
        val samsEmail = newEmail("sam")
        val sam = member(id, "Sam", MemberRole.VIEWER, email = samsEmail)
        val toSam = invited(id, editor, samsEmail)
        val toSomeoneElse = invited(id, editor, newEmail())
        val toSamOnOtherList = invited(other, owner, samsEmail)

        if (leaves) {
            mvc.post("/api/checklists/$id/leave") { with(sam) }.andExpect { status { isNoContent() } }
        } else {
            removeMember(id, owner, sam)
        }

        assertEquals("REVOKED", statusOf(toSam))
        assertTrue(rows(id, samsEmail).single()["responded_at"] != null)
        assertEquals("PENDING", statusOf(toSomeoneElse))
        assertEquals("PENDING", statusOf(toSamOnOtherList))
    }

    @Test
    fun `invites sent by someone who was removed stay valid, and the owner can revoke them`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, editor, email)

        removeMember(id, owner, editor)

        assertEquals(listOf(email), listedEmails(id, owner))
        revoke(id, owner, invitation).andExpect { status { isNoContent() } }
    }

    // --- archived lists -----------------------------------------------------

    @Test
    fun `on an archived list invites can be listed, but not sent or revoked (409)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val invitation = invited(id, owner, email)
        archive(id, owner)

        for (who in listOf(owner, superAdmin)) {
            invite(id, who, newEmail()).andExpect { status { isConflict() } }
            revoke(id, who, invitation).andExpect { status { isConflict() } }
            assertEquals(listOf(email), listedEmails(id, who))
        }

        assertEquals(1, invitationCount(id))
        assertEquals("PENDING", statusOf(invitation))
    }

    // --- audit --------------------------------------------------------------

    @Test
    fun `a super admin can invite and revoke on any list, audited without the email`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()

        val invitation = invited(id, superAdmin, email, "EDITOR")
        invite(id, superAdmin, email, "EDITOR").andExpect { status { isNoContent() } } // a repeat: not audited
        revoke(id, superAdmin, invitation).andExpect { status { isNoContent() } }

        val entries = auditRowsFor(id).associateBy { it.action }
        assertEquals(2, auditRowsFor(id).size)
        assertEquals(setOf("INVITE_MEMBER", "REVOKE_INVITATION"), entries.keys)
        for (entry in entries.values) {
            assertEquals("checklists", entry.targetTable)
            assertEquals(checklists.userId(superAdmin), entry.actorUserId)
            assertEquals("invitationId=$invitation, role=EDITOR", entry.details)
        }
    }

    @Test
    fun `the owner inviting and revoking isn't audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        revoke(id, owner, invited(id, owner, newEmail())).andExpect { status { isNoContent() } }

        assertTrue(auditRowsFor(id).isEmpty())
    }

    // --- at the same moment -------------------------------------------------

    /**
     * Runs [request] while another request is part-way through: [otherWrite] runs on its own
     * connection and holds its locks until [request] is waiting on them (or has finished
     * without waiting), then commits.
     */
    private fun whileAnotherRequestRuns(
        otherWrite: (Connection) -> Unit,
        request: () -> ResultActionsDsl,
    ): ResultActionsDsl {
        val executor = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { other ->
                other.autoCommit = false
                otherWrite(other)
                val pending = executor.submit<ResultActionsDsl> { request() }
                waitUntilWaitingOrDone(pending)
                other.commit()
                return pending.get(10, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun waitUntilWaitingOrDone(pending: Future<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (pending.isDone) return
            val waiting = jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND pid <> pg_backend_pid()",
                Long::class.java,
            )
            if (waiting!! > 0) return
            Thread.sleep(20)
        }
        error("the request neither finished nor waited on the other request's locks")
    }

    @Test
    fun `the same invite sent twice at once is saved once, both get 204, and the email isn't logged`(output: CapturedOutput) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()

        whileAnotherRequestRuns({ other ->
            other.prepareStatement(
                "INSERT INTO checklist_invitations (checklist_id, invitee_email, role) VALUES (?, ?, 'VIEWER')",
            ).use {
                it.setObject(1, id); it.setString(2, email); it.executeUpdate()
            }
        }) {
            invite(id, owner, email)
        }.andExpect { status { isNoContent() } }

        assertEquals(1, rows(id, email).size)
        assertFalse(output.all.contains(email), "the invited email must never be logged")
    }

    @ParameterizedTest
    @CsvSource("true, VIEWER", "true, EDITOR", "false, VIEWER")
    fun `an invite sent while the same one is being revoked is saved as a new one, not lost`(byOwner: Boolean, role: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sender = if (byOwner) owner else member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val old = invited(id, owner, email, "VIEWER")

        whileAnotherRequestRuns({ other ->
            other.prepareStatement("UPDATE checklist_invitations SET status = 'REVOKED', responded_at = now() WHERE id = ?").use {
                it.setObject(1, old); it.executeUpdate()
            }
        }) {
            invite(id, sender, email, role)
        }.andExpect { status { isNoContent() } }

        assertEquals("REVOKED", statusOf(old))
        val new = rows(id, email).single { it["status"] == "PENDING" }
        assertEquals(role, new["role"])
        assertEquals(checklists.userId(sender), new["invited_by"])
        assertEquals(listOf(email), listedEmails(id, sender))
    }

    @Test
    fun `an editor's revoke while the owner is changing that invite gets 403, and the invite stays`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        val invitation = invited(id, editor, email, "VIEWER")
        val ownerId = checklists.userId(owner)
        val editorId = checklists.userId(editor)

        // The same writes as the owner inviting them again as an editor.
        whileAnotherRequestRuns({ other ->
            other.prepareStatement("INSERT INTO checklist_invitation_repeats (invitation_id, user_id) VALUES (?, ?)").use {
                it.setObject(1, invitation); it.setObject(2, editorId); it.executeUpdate()
            }
            other.prepareStatement("UPDATE checklist_invitations SET role = 'EDITOR', invited_by = ? WHERE id = ?").use {
                it.setObject(1, ownerId); it.setObject(2, invitation); it.executeUpdate()
            }
        }) {
            revoke(id, editor, invitation)
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Only the owner or the person who sent this invitation can revoke it") }
        }

        val row = rows(id, email).single()
        assertEquals("PENDING", row["status"])
        assertEquals("EDITOR", row["role"])
    }
}
