package com.mychecklist.invitation

import com.jayway.jsonpath.JsonPath
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.member.MemberService
import com.mychecklist.support.OverlappingRequests
import com.mychecklist.support.SUPER_ADMIN_EMAIL
import com.mychecklist.support.TestChecklists
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import com.mychecklist.support.superAdmin
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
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
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * The invited person's side: `GET /api/me/invitations` and `POST .../{invitationId}/accept` or
 * `/decline`. Rules from #40 (agreed 2026-12-29 and 2026-12-31):
 *  - the inbox shows pending, unexpired invites to the caller's email, newest first: list title,
 *    inviter's name (never a super admin's), role, sent date and expiry date
 *  - invites to lists they're already an active member of aren't shown, and can't be answered (404)
 *  - accepting -> 200 with the checklist, with the invited role; a removed member gets their stars
 *    and streaks back. Accepting again -> the same 200 while they're still a member
 *  - declining -> 204, and again -> 204 too, so a double tap is harmless
 *  - someone else's, a revoked, an expired or an otherwise answered invite -> 404
 *  - archived list: shown; accepting -> 409, declining works
 *  - a super admin's inbox is always empty, and they can't accept or decline (403)
 *  - at the same moment: two accepts join once (#17); an accept and a revoke: only one takes effect
 * That a verified email is needed is in VerifiedEmailTest.
 */
@Disabled("Waiting on #41")
@SpringBootTest(properties = ["app.super-admin-emails=$SUPER_ADMIN_EMAIL"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, TestChecklists::class, OverlappingRequests::class)
@ExtendWith(OutputCaptureExtension::class)
class InvitationInboxTest @Autowired constructor(
    private val mvc: MockMvc,
    private val checklists: TestChecklists,
    private val overlapping: OverlappingRequests,
    private val memberService: MemberService,
    private val jdbc: JdbcTemplate,
    private val dataSource: DataSource,
) {

    // --- helpers ------------------------------------------------------------

    private fun newEmail(name: String = "guest") = "$name-${UUID.randomUUID()}@example.com"

    private fun invite(listId: UUID, who: RequestPostProcessor, email: String, role: String = "VIEWER"): UUID {
        mvc.post("/api/checklists/$listId/invitations") {
            with(who)
            contentType = MediaType.APPLICATION_JSON
            content = """{"email": "$email", "role": "$role"}"""
        }.andExpect { status { isNoContent() } }
        return jdbc.queryForObject(
            "SELECT id FROM checklist_invitations WHERE checklist_id = ? AND invitee_email = lower(?) AND status = 'PENDING'",
            UUID::class.java, listId, email,
        )!!
    }

    private fun inbox(who: RequestPostProcessor) = mvc.get("/api/me/invitations") { with(who) }

    private fun inboxIds(who: RequestPostProcessor): List<UUID> =
        JsonPath.read<List<String>>(
            inbox(who).andExpect { status { isOk() } }.andReturn().response.contentAsString, "$[*].id",
        ).map(UUID::fromString)

    private fun accept(who: RequestPostProcessor, invitationId: UUID) =
        mvc.post("/api/me/invitations/$invitationId/accept") { with(who) }

    private fun decline(who: RequestPostProcessor, invitationId: UUID) =
        mvc.post("/api/me/invitations/$invitationId/decline") { with(who) }

    private fun revoke(listId: UUID, who: RequestPostProcessor, invitationId: UUID) =
        mvc.delete("/api/checklists/$listId/invitations/$invitationId") { with(who) }

    private fun archive(listId: UUID, owner: RequestPostProcessor) {
        mvc.post("/api/checklists/$listId/archive") { with(owner) }.andExpect { status { isOk() } }
    }

    private fun expire(invitationId: UUID) {
        jdbc.update(
            "UPDATE checklist_invitations SET created_at = created_at - interval '31 days', " +
                "expires_at = expires_at - interval '31 days' WHERE id = ?",
            invitationId,
        )
    }

    private fun stored(invitationId: UUID): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM checklist_invitations WHERE id = ?", invitationId)

    private fun statusOf(invitationId: UUID) = stored(invitationId)["status"]

    private fun memberRow(listId: UUID, who: RequestPostProcessor): Map<String, Any?>? =
        jdbc.queryForList(
            "SELECT * FROM checklist_members WHERE checklist_id = ? AND user_id = ?", listId, checklists.userId(who),
        ).singleOrNull()

    private fun ResultActionsDsl.expectNotFound() = andExpect {
        status { isNotFound() }
        jsonPath("$.detail") { value("Invitation not found") }
    }

    // --- the inbox ----------------------------------------------------------

    @Test
    fun `the inbox shows the title, inviter, role and dates, and nothing else`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner, title = "Chores")
        val email = newEmail()
        val invitation = invite(id, owner, email, "EDITOR")

        val body = inbox(signedIn("guest", email = email)).andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].id") { value(invitation.toString()) }
            jsonPath("$[0].checklistTitle") { value("Chores") }
            jsonPath("$[0].invitedByName") { value("Olive") }
            jsonPath("$[0].role") { value("EDITOR") }
            jsonPath("$[0].createdAt") { exists() }
            jsonPath("$[0].expiresAt") { exists() }
        }.andReturn().response.contentAsString

        assertEquals(
            setOf("id", "checklistTitle", "invitedByName", "role", "createdAt", "expiresAt"),
            JsonPath.read<Map<String, Any?>>(body, "$[0]").keys,
        )
    }

    @Test
    fun `the inbox has invites from every list, newest first`() {
        val email = newEmail()
        val ids = (1..3).map { n ->
            val owner = signedIn("owner$n")
            invite(checklists.createList(owner), owner, email)
        }

        assertEquals(ids.reversed(), inboxIds(signedIn("guest", email = email)))
    }

    @Test
    fun `capitals in the email don't matter`() {
        val owner = signedIn("owner")
        val email = newEmail()
        val invitation = invite(checklists.createList(owner), owner, email.uppercase())

        assertEquals(listOf(invitation), inboxIds(signedIn("guest", email = email.replaceFirstChar(Char::uppercase), uid = "uid-$email")))
    }

    @Test
    fun `only pending, unexpired invites to the caller are shown`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val revoked = invite(id, owner, email)
        revoke(id, owner, revoked).andExpect { status { isNoContent() } }
        val otherList = checklists.createList(owner)
        expire(invite(otherList, owner, email))
        invite(id, owner, newEmail("someone-else"))

        assertEquals(emptyList(), inboxIds(guest))
    }

    @Test
    fun `an invite to a list they're already on isn't shown, and can't be answered`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = signedIn("editor").also { checklists.addMember(id, it, MemberRole.EDITOR) }
        val email = newEmail()
        val member = signedIn("member", email = email).also { checklists.addMember(id, it, MemberRole.EDITOR) }
        val invitation = invite(id, editor, email) // the owner would get a 409

        assertEquals(emptyList(), inboxIds(member))
        accept(member, invitation).expectNotFound()
        decline(member, invitation).expectNotFound()

        // Still pending, so the editor can't tell they were already a member.
        assertEquals("PENDING", statusOf(invitation))
        assertEquals("EDITOR", memberRow(id, member)!!["role"])
    }

    @Test
    fun `a super admin who sent an invite is never named`() {
        val id = checklists.createList(signedIn("owner"))
        val email = newEmail()
        invite(id, superAdmin, email)

        val guest = signedIn("guest", email = email)
        inbox(guest).andExpect {
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].invitedByName") { value(null) }
        }
    }

    @Test
    fun `a super admin's inbox is empty, and they can't accept or decline`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val invitation = invite(id, owner, SUPER_ADMIN_EMAIL)

        assertEquals(emptyList(), inboxIds(superAdmin))
        for (answer in listOf(accept(superAdmin, invitation), decline(superAdmin, invitation))) {
            answer.andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Super admins can't own or join lists") }
            }
        }
        assertEquals("PENDING", statusOf(invitation))
        assertEquals(null, memberRow(id, superAdmin))
    }

    // --- accepting ----------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["EDITOR", "VIEWER"])
    fun `accepting adds them with the invited role and returns the checklist`(role: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner, title = "Chores")
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email, role)

        accept(guest, invitation).andExpect {
            status { isOk() }
            jsonPath("$.id") { value(id.toString()) }
            jsonPath("$.title") { value("Chores") }
            jsonPath("$.myRole") { value(role) }
            jsonPath("$.memberCount") { value(2) }
        }

        assertEquals(role, memberRow(id, guest)!!["role"])
        val row = stored(invitation)
        assertEquals("ACCEPTED", row["status"])
        assertNotNull(row["responded_at"])
        assertEquals(checklists.userId(guest), row["invitee_user_id"])
        assertEquals(emptyList(), inboxIds(guest))
        mvc.get("/api/checklists/$id") { with(guest) }.andExpect { status { isOk() } }
    }

    @Test
    fun `a removed member who accepts gets their stars and streaks back`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val sam = signedIn("Sam", email = email)
        checklists.addMember(id, sam, MemberRole.EDITOR)
        val samId = checklists.userId(sam)
        jdbc.update(
            "UPDATE checklist_members SET star_balance = 120, current_streak = 5, longest_streak = 9 " +
                "WHERE checklist_id = ? AND user_id = ?",
            id, samId,
        )
        mvc.delete("/api/checklists/$id/members/$samId") { with(owner) }.andExpect { status { isNoContent() } }

        accept(sam, invite(id, owner, email, "VIEWER")).andExpect {
            status { isOk() }
            jsonPath("$.myRole") { value("VIEWER") }
        }

        val row = memberRow(id, sam)!!
        assertEquals(null, row["removed_at"])
        assertEquals(listOf(120, 5, 9), listOf(row["star_balance"], row["current_streak"], row["longest_streak"]))
    }

    @Test
    fun `accepting again gives the same answer, and doesn't undo a role change`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email, "VIEWER")
        val first = accept(guest, invitation).andExpect { status { isOk() } }.andReturn().response.contentAsString

        val second = accept(guest, invitation).andExpect { status { isOk() } }.andReturn().response.contentAsString
        assertEquals(first, second)

        jdbc.update("UPDATE checklist_members SET role = 'EDITOR' WHERE checklist_id = ? AND user_id = ?", id, checklists.userId(guest))
        accept(guest, invitation).andExpect {
            status { isOk() }
            jsonPath("$.myRole") { value("EDITOR") }
        }
    }

    @Test
    fun `an old accepted invite doesn't let a removed member back in`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email)
        accept(guest, invitation).andExpect { status { isOk() } }
        mvc.delete("/api/checklists/$id/members/${checklists.userId(guest)}") { with(owner) }
            .andExpect { status { isNoContent() } }

        accept(guest, invitation).expectNotFound()

        assertNotNull(memberRow(id, guest)!!["removed_at"])
    }

    // --- declining ----------------------------------------------------------

    @Test
    fun `declining adds nobody, and declining again is fine`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email)

        decline(guest, invitation).andExpect {
            status { isNoContent() }
            content { string("") }
        }
        val answered = stored(invitation)
        decline(guest, invitation).andExpect { status { isNoContent() } }

        assertEquals("DECLINED", answered["status"])
        assertNotNull(answered["responded_at"])
        assertEquals(answered, stored(invitation))
        assertEquals(null, memberRow(id, guest))
        assertEquals(emptyList(), inboxIds(guest))
        accept(guest, invitation).expectNotFound() // they can't change their mind without a new invite
    }

    @Test
    fun `someone who declined can be invited again, and accept`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        decline(guest, invite(id, owner, email)).andExpect { status { isNoContent() } }

        accept(guest, invite(id, owner, email)).andExpect { status { isOk() } }
    }

    @Test
    fun `an accepted invite can't be declined`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email)
        accept(guest, invitation).andExpect { status { isOk() } }

        decline(guest, invitation).expectNotFound()

        assertEquals("ACCEPTED", statusOf(invitation))
    }

    // --- invites they can't answer ------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["someone else's", "revoked", "expired", "unknown"])
    fun `an invite that isn't theirs or isn't valid any more is a 404`(kind: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val real = invite(id, owner, if (kind == "someone else's") newEmail("other") else email)
        when (kind) {
            "revoked" -> revoke(id, owner, real).andExpect { status { isNoContent() } }
            "expired" -> expire(real)
        }
        val before = stored(real)
        val target = if (kind == "unknown") UUID.randomUUID() else real

        accept(guest, target).expectNotFound()
        decline(guest, target).expectNotFound()

        assertEquals(before, stored(real))
        assertEquals(null, memberRow(id, guest))
    }

    @Test
    fun `on an archived list the invite is shown, accepting is a 409 and declining works`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val invitation = invite(id, owner, email)
        archive(id, owner)

        assertEquals(listOf(invitation), inboxIds(guest))
        accept(guest, invitation).andExpect { status { isConflict() } }
        assertEquals("PENDING", statusOf(invitation))
        assertEquals(null, memberRow(id, guest))

        decline(guest, invitation).andExpect { status { isNoContent() } }
        assertEquals("DECLINED", statusOf(invitation))
    }

    // --- at the same moment -------------------------------------------------

    private fun Connection.run(sql: String, vararg args: Any) =
        prepareStatement(sql).use { args.forEachIndexed { i, arg -> it.setObject(i + 1, arg) }; it.execute() }

    /** A double tap. The test holds the invite, so both requests are really running at once. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `two accepts at once both get the checklist, and they join once`(wasMember: Boolean) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        val guestId = checklists.userId(guest)
        if (wasMember) {
            checklists.addMember(id, guest, MemberRole.EDITOR)
            mvc.delete("/api/checklists/$id/members/$guestId") { with(owner) }.andExpect { status { isNoContent() } }
        }
        val invitation = invite(id, owner, email)
        val executor = Executors.newFixedThreadPool(2)
        try {
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                try {
                    holder.run("SELECT 1 FROM checklist_invitations WHERE id = ? FOR UPDATE", invitation)
                    val accepts = (1..2).map { executor.submit<ResultActionsDsl> { accept(guest, invitation) } }
                    overlapping.waitUntilWaitingOrDone(accepts[1], waiting = 2)
                    accepts.forEach { assertFalse(it.isDone, "an accept didn't wait for the invite") }
                    holder.commit()
                    accepts.forEach { it.get(10, TimeUnit.SECONDS).andExpect { status { isOk() } } }
                } finally {
                    holder.rollback()
                }
            }
        } finally {
            executor.shutdownNow()
        }

        val row = memberRow(id, guest)!!
        assertEquals("VIEWER", row["role"])
        assertEquals(null, row["removed_at"])
        assertEquals("ACCEPTED", statusOf(invitation))
    }

    /** #17, for `addOrRestore` itself: the other join saves first. */
    @Test
    fun `joining while another join of the same person is saving works, and keeps the first role`() {
        val id = checklists.createList(signedIn("owner"))
        val guest = signedIn("guest")
        val guestId = checklists.userId(guest)

        val member = overlapping.whileAnotherRequestRuns({
            it.run("INSERT INTO checklist_members (checklist_id, user_id, role) VALUES (?, ?, 'EDITOR')", id, guestId)
        }) { memberService.addOrRestore(id, guestId, MemberRole.VIEWER) }

        assertEquals(MemberRole.EDITOR, member.role)
        assertEquals("EDITOR", memberRow(id, guest)!!["role"])
    }

    @Test
    fun `an accept while the invite is being revoked gets 404, and they don't join`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        checklists.userId(guest)
        val invitation = invite(id, owner, email)

        overlapping.whileAnotherRequestRuns({
            it.run("UPDATE checklist_invitations SET status = 'REVOKED', responded_at = now() WHERE id = ?", invitation)
        }) { accept(guest, invitation) }.expectNotFound()

        assertEquals("REVOKED", statusOf(invitation))
        assertEquals(null, memberRow(id, guest))
    }

    @Test
    fun `a revoke while the invite is being accepted gets 404, and it stays accepted`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val invitation = invite(id, owner, email)

        overlapping.whileAnotherRequestRuns({
            it.run("UPDATE checklist_invitations SET status = 'ACCEPTED', responded_at = now() WHERE id = ?", invitation)
        }) { revoke(id, owner, invitation) }.expectNotFound()

        assertEquals("ACCEPTED", statusOf(invitation))
    }

    @Test
    fun `an accept while the owner is changing the role joins with the new role`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        checklists.userId(guest)
        val invitation = invite(id, owner, email, "EDITOR")

        overlapping.whileAnotherRequestRuns({
            it.run("UPDATE checklist_invitations SET role = 'VIEWER' WHERE id = ?", invitation)
        }) { accept(guest, invitation) }.andExpect {
            status { isOk() }
            jsonPath("$.myRole") { value("VIEWER") }
        }

        assertEquals("VIEWER", memberRow(id, guest)!!["role"])
    }

    @Test
    fun `an accept while the list is being archived gets 409, and the invite stays pending`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        checklists.userId(guest)
        val invitation = invite(id, owner, email)

        overlapping.whileAnotherRequestRuns({ it.run("UPDATE checklists SET archived_at = now() WHERE id = ?", id) }) {
            accept(guest, invitation)
        }.andExpect { status { isConflict() } }

        assertEquals("PENDING", statusOf(invitation))
        assertEquals(null, memberRow(id, guest))
    }

    @ParameterizedTest
    @ValueSource(strings = ["accept", "decline"])
    fun `answering while the list is being deleted gets 404`(answer: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val email = newEmail()
        val guest = signedIn("guest", email = email)
        checklists.userId(guest)
        val invitation = invite(id, owner, email)

        overlapping.whileAnotherRequestRuns({ it.run("DELETE FROM checklists WHERE id = ?", id) }) {
            if (answer == "accept") accept(guest, invitation) else decline(guest, invitation)
        }.expectNotFound()
    }

    @Test
    fun `the invited email is never logged`(output: CapturedOutput) {
        val owner = signedIn("owner")
        val email = newEmail("private")
        val guest = signedIn("guest", email = email)
        val first = invite(checklists.createList(owner), owner, email)
        val second = invite(checklists.createList(owner), owner, email)

        inboxIds(guest)
        accept(guest, first)
        accept(guest, first)
        decline(guest, second)

        assertEquals(listOf<Any?>("ACCEPTED", "DECLINED"), listOf(statusOf(first), statusOf(second)))
        assertFalse(output.all.contains(email), "the invited email must never be logged")
    }
}
