package com.mychecklist.invitation

import com.jayway.jsonpath.JsonPath
import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.support.SUPER_ADMIN_EMAIL
import com.mychecklist.support.TestChecklists
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import com.mychecklist.support.superAdmin
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `GET /api/checklists/{id}/invitations` shows after an invite is revoked, and how it treats
 * super admins. Rules from #45 (agreed 2026-12-29):
 *  - an editor keeps seeing an invite they sent or repeated for 30 days after someone else
 *    revokes it: `status` REVOKED, with `revokedByName` and `revokedByRole` (their role then)
 *  - both are null when it was a super admin, or when the invited person left or was removed
 *  - an invite the editor revoked themselves disappears
 *  - a newer invite to the same person that the editor can see replaces the revoked one
 *  - the owner and super admins see only pending invites
 *  - an invite sent or changed by a super admin has no `invitedBy` or `invitedByName`, except for
 *    super admins, so nobody learns who the admins are
 * Who can send and revoke is in [SendAndRevokeInvitationsTest].
 */
@SpringBootTest(properties = ["app.super-admin-emails=$SUPER_ADMIN_EMAIL"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, TestChecklists::class)
class RevokedInvitationsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val checklists: TestChecklists,
    private val jdbc: JdbcTemplate,
) {

    // --- helpers ------------------------------------------------------------

    private fun newEmail(name: String = "guest") = "$name-${UUID.randomUUID()}@example.com"

    private fun invite(listId: UUID, who: RequestPostProcessor, email: String, role: String = "VIEWER") {
        mvc.post("/api/checklists/$listId/invitations") {
            with(who)
            contentType = MediaType.APPLICATION_JSON
            content = """{"email": "$email", "role": "$role"}"""
        }.andExpect { status { isNoContent() } }
    }

    private fun pendingId(listId: UUID, email: String): UUID =
        jdbc.queryForObject(
            "SELECT id FROM checklist_invitations WHERE checklist_id = ? AND invitee_email = ? AND status = 'PENDING'",
            UUID::class.java, listId, email,
        )!!

    /** Revokes the pending invite to [email], and returns its id. */
    private fun revoke(listId: UUID, who: RequestPostProcessor, email: String): UUID {
        val invitation = pendingId(listId, email)
        mvc.delete("/api/checklists/$listId/invitations/$invitation") { with(who) }
            .andExpect { status { isNoContent() } }
        return invitation
    }

    /** The invitations [who] sees, as the API returns them. */
    private fun listed(listId: UUID, who: RequestPostProcessor): List<Map<String, Any?>> =
        JsonPath.read(
            mvc.get("/api/checklists/$listId/invitations") { with(who) }
                .andExpect { status { isOk() } }.andReturn().response.contentAsString,
            "$",
        )

    private fun member(listId: UUID, name: String, role: MemberRole, email: String = newEmail(name)): RequestPostProcessor =
        signedIn(name, email = email).also { checklists.addMember(listId, it, role) }

    private fun assertRevoked(invitation: Map<String, Any?>, email: String, byName: String?, byRole: String?) {
        assertEquals(email, invitation["email"])
        assertEquals("REVOKED", invitation["status"])
        assertField(byName, invitation, "revokedByName")
        assertField(byRole, invitation, "revokedByRole")
    }

    /** Checks the key is there too, so a field that doesn't exist can't pass as null. */
    private fun assertField(expected: Any?, invitation: Map<String, Any?>, field: String) {
        assertTrue(field in invitation, "$field is missing")
        assertEquals(expected, invitation[field], field)
    }

    // --- who revoked it -----------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["sent", "repeated", "sent, then changed by the owner"])
    fun `an editor sees that the owner revoked an invite they sent or repeated`(how: String) {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        when (how) {
            "sent" -> invite(id, editor, email)
            "repeated" -> { invite(id, owner, email); invite(id, editor, email) }
            else -> { invite(id, editor, email); invite(id, owner, email, "EDITOR") }
        }

        val invitation = revoke(id, owner, email)

        val seen = listed(id, editor).single()
        assertEquals(invitation.toString(), seen["id"])
        assertRevoked(seen, email, byName = "Olive", byRole = "OWNER")
    }

    @Test
    fun `a pending invite has status PENDING, and nobody who revoked it`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        invite(id, editor, newEmail())

        for (who in listOf(owner, editor, superAdmin)) {
            val seen = listed(id, who).single()
            assertEquals("PENDING", seen["status"])
            assertField(null, seen, "revokedByName")
            assertField(null, seen, "revokedByRole")
        }
    }

    @Test
    fun `an invite the editor revoked themselves disappears from their list`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)

        revoke(id, editor, email)

        assertEquals(emptyList(), listed(id, editor))
    }

    @Test
    fun `an editor who repeated another editor's invite sees that they revoked it`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sender = member(id, "Eddie", MemberRole.EDITOR)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, sender, email)
        invite(id, editor, email)

        revoke(id, sender, email)

        assertRevoked(listed(id, editor).single(), email, byName = "Eddie", byRole = "EDITOR")
        assertEquals(emptyList(), listed(id, sender))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `when the invited person leaves or is removed, nobody is named`(leaves: Boolean) {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val samsEmail = newEmail("sam")
        val sam = member(id, "Sam", MemberRole.VIEWER, email = samsEmail)
        invite(id, editor, samsEmail)

        if (leaves) {
            mvc.post("/api/checklists/$id/leave") { with(sam) }
        } else {
            mvc.delete("/api/checklists/$id/members/${checklists.userId(sam)}") { with(owner) }
        }.andExpect { status { isNoContent() } }

        assertRevoked(listed(id, editor).single(), samsEmail, byName = null, byRole = null)
    }

    @Test
    fun `an invite that had already expired doesn't come back as revoked when the person leaves`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val samsEmail = newEmail("sam")
        val sam = member(id, "Sam", MemberRole.VIEWER, email = samsEmail)
        invite(id, editor, samsEmail)
        jdbc.update(
            "UPDATE checklist_invitations SET created_at = now() - interval '60 days', " +
                "expires_at = now() - interval '30 days' WHERE id = ?",
            pendingId(id, samsEmail),
        )

        mvc.post("/api/checklists/$id/leave") { with(sam) }.andExpect { status { isNoContent() } }

        assertEquals(emptyList(), listed(id, editor))
    }

    @Test
    fun `when a super admin revokes it, nobody is named`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)

        revoke(id, superAdmin, email)

        assertRevoked(listed(id, editor).single(), email, byName = null, byRole = null)
    }

    @Test
    fun `it shows the role they had when they revoked it, even after a transfer`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val sam = member(id, "Sam", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)
        revoke(id, owner, email)

        mvc.post("/api/checklists/$id/transfer-ownership") {
            with(owner)
            contentType = MediaType.APPLICATION_JSON
            content = """{"userId": "${checklists.userId(sam)}"}"""
        }.andExpect { status { isOk() } }

        assertRevoked(listed(id, editor).single(), email, byName = "Olive", byRole = "OWNER")
    }

    // --- who sees it, and for how long --------------------------------------

    @Test
    fun `the owner, super admins and editors who didn't send it don't see revoked invites`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val otherEditor = member(id, "other", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)

        revoke(id, owner, email)

        assertEquals(1, listed(id, editor).size)
        for (who in listOf(owner, superAdmin, otherEditor)) assertEquals(emptyList(), listed(id, who))
    }

    @Test
    fun `it's shown for 30 days after it was revoked, even past the invite's own expiry date`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)
        val invitation = revoke(id, owner, email)
        fun revokedDaysAgo(days: Int) = jdbc.update(
            "UPDATE checklist_invitations SET responded_at = now() - ? * interval '1 day', " +
                "expires_at = now() - interval '1 day' WHERE id = ?",
            days, invitation,
        )

        revokedDaysAgo(29)
        assertEquals(listOf(email), listed(id, editor).map { it["email"] })
        revokedDaysAgo(31)
        assertEquals(emptyList(), listed(id, editor))
    }

    @Test
    fun `an editor can't revoke an invite that's already revoked, though they see it (404)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)
        val invitation = revoke(id, owner, email)
        assertEquals(1, listed(id, editor).size)

        mvc.delete("/api/checklists/$id/invitations/$invitation") { with(editor) }.andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Invitation not found") }
        }
    }

    // --- inviting the same person again -------------------------------------

    @Test
    fun `a new invite to the same person replaces the revoked one, which never comes back`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)
        val first = revoke(id, owner, email)
        assertEquals(listOf(first.toString()), listed(id, editor).map { it["id"] })

        invite(id, editor, email)
        val second = pendingId(id, email)
        assertEquals(listOf(second.toString() to "PENDING"), listed(id, editor).map { it["id"] to it["status"] })

        revoke(id, owner, email)
        assertEquals(listOf(second.toString() to "REVOKED"), listed(id, editor).map { it["id"] to it["status"] })

        invite(id, editor, email)
        revoke(id, editor, email)
        assertEquals(emptyList(), listed(id, editor))
    }

    @Test
    fun `a new invite the editor can't see doesn't replace the revoked one`() {
        val owner = signedIn("Olive")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        invite(id, editor, email)
        val first = revoke(id, owner, email)

        invite(id, owner, email)

        val seen = listed(id, editor).single()
        assertEquals(first.toString(), seen["id"])
        assertRevoked(seen, email, byName = "Olive", byRole = "OWNER")
    }

    // --- super admins aren't named ------------------------------------------

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an invite sent or changed by a super admin doesn't say who sent it, except to super admins`(sent: Boolean) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "editor", MemberRole.EDITOR)
        val email = newEmail()
        if (!sent) invite(id, owner, email, "VIEWER")
        invite(id, superAdmin, email, "EDITOR")
        invite(id, editor, email) // so the editor sees it too

        for (who in listOf(owner, editor)) {
            val seen = listed(id, who).single()
            assertEquals("EDITOR", seen["role"])
            assertField(null, seen, "invitedBy")
            assertField(null, seen, "invitedByName")
        }
        val seenByAdmin = listed(id, superAdmin).single()
        assertEquals(checklists.userId(superAdmin).toString(), seenByAdmin["invitedBy"])
        assertEquals("boss", seenByAdmin["invitedByName"])
    }

    /** Changes someone's role as if the super admin setting changed; their next request sets it again. */
    private fun setPlatformRole(who: RequestPostProcessor, role: String) {
        val updated = jdbc.update("UPDATE users SET platform_role = ? WHERE id = ?", role, checklists.userId(who))
        check(updated == 1) { "expected one user to change, got $updated" }
    }

    @Test
    fun `an invite sent by a super admin still doesn't name them once they stop being one`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        invite(id, superAdmin, newEmail())

        setPlatformRole(superAdmin, "USER")

        val seen = listed(id, owner).single()
        assertField(null, seen, "invitedBy")
        assertField(null, seen, "invitedByName")
    }

    @Test
    fun `an invite sent by an editor still names them if they become a super admin later`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = member(id, "Eddie", MemberRole.EDITOR)
        invite(id, editor, newEmail())

        setPlatformRole(editor, "SUPER_ADMIN")

        assertEquals("Eddie", listed(id, owner).single()["invitedByName"])
    }
}
