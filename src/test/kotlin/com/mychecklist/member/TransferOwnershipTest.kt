package com.mychecklist.member

import com.jayway.jsonpath.JsonPath
import com.mychecklist.admin.data.AdminAuditLogRepository
import com.mychecklist.checklist.ChecklistService
import com.mychecklist.support.SUPER_ADMIN_EMAIL
import com.mychecklist.support.TestChecklists
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import com.mychecklist.support.superAdmin
import com.mychecklist.checklist.domain.MemberRole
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `POST /api/checklists/{id}/transfer-ownership` with `{"userId": "..."}` (OWNER only, or a super
 * admin). Rules from #12 (decided 2026-10-23, the rest agreed 2026-12-26):
 *  - happens at once, no accept step: the target (an active editor or viewer) becomes OWNER and
 *    the old owner becomes EDITOR. Exactly one owner afterwards. Stars, streaks and join dates
 *    don't change
 *  - 200 with the members list, as `GET /members` would return it to the caller now: the new
 *    owner first, and no emails for an old owner (now an editor); a super admin gets them
 *  - a missing, null or unreadable `userId` -> 400, checked before permissions
 *  - editor or viewer -> 403; outsider, removed caller or no such list -> 404 "Checklist not found"
 *  - archived list -> 409
 *  - target never joined, was removed, doesn't exist or is a super admin -> 404 "Member not found";
 *    target is the owner themselves -> 400
 *  - the owned-lists limit moves with the list: the old owner owns one fewer, the new owner one
 *    more. A target who already owns [ChecklistService.MAX_OWNED_CHECKLISTS] lists -> 409
 *    "They already own the maximum number of lists", and nothing changes. (Two transfers to the
 *    same person at the same moment can take them one or two over: accepted, 2026-12-26)
 *  - a super admin can transfer on any list, audited as TRANSFER_OWNERSHIP with details
 *    `from=<old owner>, to=<new owner>`; the owner transferring isn't audited
 *  - at the same moment as another change (each tested with real row locks):
 *    two transfers -> the second gets 403 (its caller is no longer the owner), or 409 "Ownership
 *    was just transferred. Try again." if it was a super admin's (not audited);
 *    the target's role changes during a transfer -> they still become the only owner (#24);
 *    the target leaves or is removed during a transfer -> the transfer gets 404;
 *    a transfer to someone who is leaving or being removed -> the leave or remove gets 409
 *    (the case PR #31's overlap tests couldn't reach)
 * Order when several apply: body (400), caller (404, 403), archived (409), then target (404, 400),
 * then the limit (409).
 */
@SpringBootTest(properties = ["app.super-admin-emails=$SUPER_ADMIN_EMAIL"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, TestChecklists::class)
class TransferOwnershipTest @Autowired constructor(
    private val mvc: MockMvc,
    private val checklists: TestChecklists,
    private val jdbc: JdbcTemplate,
    private val auditLog: AdminAuditLogRepository,
    private val dataSource: DataSource,
) {

    // --- helpers ------------------------------------------------------------

    private fun transfer(listId: UUID, who: RequestPostProcessor, body: String) =
        mvc.post("/api/checklists/$listId/transfer-ownership") {
            with(who)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun transfer(listId: UUID, who: RequestPostProcessor, targetId: UUID) =
        transfer(listId, who, """{"userId": "$targetId"}""")

    private fun transfer(listId: UUID, who: RequestPostProcessor, target: RequestPostProcessor) =
        transfer(listId, who, checklists.userId(target))

    /** The member's role as stored, read straight from the database (null if there's no row). */
    private fun storedRole(listId: UUID, who: RequestPostProcessor): String? =
        jdbc.queryForList(
            "SELECT role FROM checklist_members WHERE checklist_id = ? AND user_id = ?",
            String::class.java, listId, checklists.userId(who),
        ).singleOrNull()

    private fun isRemoved(listId: UUID, who: RequestPostProcessor): Boolean =
        jdbc.queryForObject(
            "SELECT removed_at IS NOT NULL FROM checklist_members WHERE checklist_id = ? AND user_id = ?",
            Boolean::class.java, listId, checklists.userId(who),
        )!!

    /** The user ids of the list's active owners: must always be exactly one. */
    private fun owners(listId: UUID): List<UUID> =
        jdbc.queryForList(
            "SELECT user_id FROM checklist_members WHERE checklist_id = ? AND role = 'OWNER' AND removed_at IS NULL",
            UUID::class.java, listId,
        )

    private fun markRemoved(listId: UUID, who: RequestPostProcessor) {
        val updated = jdbc.update(
            "UPDATE checklist_members SET removed_at = now() WHERE checklist_id = ? AND user_id = ?",
            listId, checklists.userId(who),
        )
        check(updated == 1) { "expected one member row to mark removed, got $updated" }
    }

    private fun archive(listId: UUID, owner: RequestPostProcessor) {
        mvc.post("/api/checklists/$listId/archive") { with(owner) }.andExpect { status { isOk() } }
    }

    private fun auditRowsFor(listId: UUID) = auditLog.findAll().filter { it.targetId == listId }

    /** Gives [who] [count] more owned lists, straight into the database (the API would be slow). */
    private fun giveOwnedLists(who: RequestPostProcessor, count: Int) {
        val userId = checklists.userId(who)
        jdbc.update(
            "WITH new AS (" +
                "INSERT INTO checklists (title, created_by) SELECT 'Owned ' || g, ? FROM generate_series(1, ?) g RETURNING id" +
                ") INSERT INTO checklist_members (checklist_id, user_id, role) SELECT id, ?, 'OWNER' FROM new",
            userId, count, userId,
        )
    }

    private fun createList(who: RequestPostProcessor) =
        mvc.post("/api/checklists") {
            with(who)
            contentType = MediaType.APPLICATION_JSON
            content = """{"title": "One more"}"""
        }

    // --- happy path ---------------------------------------------------------

    @Test
    fun `the owner can transfer to an editor, who becomes the owner while the old owner becomes an editor`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)

        transfer(id, owner, sam).andExpect { status { isOk() } }

        assertEquals("OWNER", storedRole(id, sam))
        assertEquals("EDITOR", storedRole(id, owner))
        assertEquals(listOf(checklists.userId(sam)), owners(id))
    }

    @Test
    fun `the owner can transfer to a viewer, who becomes the owner straight away`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val viewer = signedIn("viewer")
        checklists.addMember(id, viewer, MemberRole.VIEWER)

        transfer(id, owner, viewer).andExpect { status { isOk() } }

        assertEquals("OWNER", storedRole(id, viewer))
        assertEquals("EDITOR", storedRole(id, owner))
        assertEquals(listOf(checklists.userId(viewer)), owners(id))
    }

    @Test
    fun `the response is the members list, new owner first, without emails for the old owner`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        val viewer = signedIn("viewer")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        checklists.addMember(id, viewer, MemberRole.VIEWER)

        val body = transfer(id, owner, sam).andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(3) }
            jsonPath("$[0].userId") { value(checklists.userId(sam).toString()) }
            jsonPath("$[0].role") { value("OWNER") }
            jsonPath("$[*].email") { doesNotExist() }
        }.andReturn().response.contentAsString

        val oldOwnerRoles: List<String> =
            JsonPath.read(body, "$[?(@.userId == '${checklists.userId(owner)}')].role")
        assertEquals(listOf("EDITOR"), oldOwnerRoles)
        val after = mvc.get("/api/checklists/$id/members") { with(owner) }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString
        assertEquals(after, body, "the response must be what GET /members now returns to the caller")
    }

    @Test
    fun `stars, streaks and join dates don't change for either of them`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        jdbc.update(
            "UPDATE checklist_members SET star_balance = 12, current_streak = 3, longest_streak = 7, " +
                "joined_at = '2026-10-01T00:00:00Z' WHERE checklist_id = ? AND user_id = ?",
            id, checklists.userId(owner),
        )
        jdbc.update(
            "UPDATE checklist_members SET star_balance = 5, current_streak = 2, longest_streak = 4, " +
                "joined_at = '2026-10-02T00:00:00Z' WHERE checklist_id = ? AND user_id = ?",
            id, checklists.userId(sam),
        )

        transfer(id, owner, sam).andExpect { status { isOk() } }

        val rows = jdbc.queryForList(
            "SELECT user_id, star_balance, current_streak, longest_streak, " +
                "joined_at " +
                "FROM checklist_members WHERE checklist_id = ?",
            id,
        ).associateBy { it["user_id"] }
        val ownerRow = rows.getValue(checklists.userId(owner))
        assertEquals(listOf(12, 3, 7), listOf(ownerRow["star_balance"], ownerRow["current_streak"], ownerRow["longest_streak"]))
        assertEquals(java.sql.Timestamp.from(java.time.Instant.parse("2026-10-01T00:00:00Z")), ownerRow["joined_at"])
        val samRow = rows.getValue(checklists.userId(sam))
        assertEquals(listOf(5, 2, 4), listOf(samRow["star_balance"], samRow["current_streak"], samRow["longest_streak"]))
        assertEquals(java.sql.Timestamp.from(java.time.Instant.parse("2026-10-02T00:00:00Z")), samRow["joined_at"])
    }

    @Test
    fun `afterwards the new owner has the owner's powers and the old owner doesn't`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        val viewer = signedIn("viewer")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        checklists.addMember(id, viewer, MemberRole.VIEWER)

        transfer(id, owner, sam).andExpect { status { isOk() } }

        mvc.get("/api/checklists/$id") { with(sam) }.andExpect { jsonPath("$.myRole") { value("OWNER") } }
        mvc.get("/api/checklists/$id") { with(owner) }.andExpect { jsonPath("$.myRole") { value("EDITOR") } }
        mvc.patch("/api/checklists/$id/members/${checklists.userId(viewer)}") {
            with(owner)
            contentType = MediaType.APPLICATION_JSON
            content = """{"role": "EDITOR"}"""
        }.andExpect { status { isForbidden() } }
        transfer(id, owner, viewer).andExpect { status { isForbidden() } }
        // ...and the new owner can hand it straight back.
        transfer(id, sam, owner).andExpect { status { isOk() } }
        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `after transferring, the old owner can leave, and the new owner can't`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)

        transfer(id, owner, sam).andExpect { status { isOk() } }

        mvc.post("/api/checklists/$id/leave") { with(owner) }.andExpect { status { isNoContent() } }
        mvc.post("/api/checklists/$id/leave") { with(sam) }.andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("The owner can't leave. Transfer ownership first.") }
        }
        assertTrue(isRemoved(id, owner))
        assertEquals(listOf(checklists.userId(sam)), owners(id))
    }

    @Test
    fun `the owner transferring isn't audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)

        transfer(id, owner, sam).andExpect { status { isOk() } }

        assertTrue(auditRowsFor(id).isEmpty())
    }

    // --- bad body -----------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["{}", """{"userId": null}""", """{"userId": "not-a-uuid"}""", """{"userId": ""}""", """{"userId": 1}"""])
    fun `a missing, null or unreadable userId gets 400, and nothing changes`(body: String) {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, owner, body).andExpect { status { isBadRequest() } }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `a bad body is checked before permissions, so a viewer sending one gets 400`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val viewer = signedIn("viewer")
        checklists.addMember(id, viewer, MemberRole.VIEWER)

        transfer(id, viewer, "{}").andExpect { status { isBadRequest() } }
    }

    // --- who can call it ----------------------------------------------------

    @Test
    fun `an editor gets 403`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = signedIn("editor")
        checklists.addMember(id, editor, MemberRole.EDITOR)

        transfer(id, editor, editor).andExpect { status { isForbidden() } }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `a viewer gets 403`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = signedIn("editor")
        val viewer = signedIn("viewer")
        checklists.addMember(id, editor, MemberRole.EDITOR)
        checklists.addMember(id, viewer, MemberRole.VIEWER)

        transfer(id, viewer, editor).andExpect { status { isForbidden() } }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `an outsider gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = signedIn("editor")
        checklists.addMember(id, editor, MemberRole.EDITOR)

        transfer(id, signedIn("outsider"), editor).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Checklist not found") }
        }
        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `a removed member calling it gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val removed = signedIn("removed")
        val editor = signedIn("editor")
        checklists.addMember(id, removed, MemberRole.EDITOR)
        checklists.addMember(id, editor, MemberRole.EDITOR)
        markRemoved(id, removed)

        transfer(id, removed, editor).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Checklist not found") }
        }
    }

    @Test
    fun `a list that doesn't exist gets 404`() {
        transfer(UUID.randomUUID(), signedIn("someone"), UUID.randomUUID()).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Checklist not found") }
        }
    }

    // --- who it can be given to ---------------------------------------------

    @Test
    fun `a target who never joined the list gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, owner, signedIn("stranger")).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Member not found") }
        }
        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `a target who doesn't exist at all gets 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, owner, UUID.randomUUID()).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Member not found") }
        }
    }

    @Test
    fun `a removed target gets 404, stays removed and doesn't become the owner`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val removed = signedIn("removed")
        checklists.addMember(id, removed, MemberRole.EDITOR)
        markRemoved(id, removed)

        transfer(id, owner, removed).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Member not found") }
        }
        assertEquals("EDITOR", storedRole(id, removed))
        assertTrue(isRemoved(id, removed))
        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `a super admin can't be given a list, since they're never a member (404)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, owner, superAdmin).andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Member not found") }
        }
        assertEquals(listOf(checklists.userId(owner)), owners(id))
    }

    @Test
    fun `transferring to yourself gets 400`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, owner, owner).andExpect { status { isBadRequest() } }

        assertEquals("OWNER", storedRole(id, owner))
    }

    @Test
    fun `a super admin transferring to the current owner gets 400, and it isn't audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)

        transfer(id, superAdmin, owner).andExpect { status { isBadRequest() } }

        assertEquals("OWNER", storedRole(id, owner))
        assertTrue(auditRowsFor(id).isEmpty())
    }

    // --- archived lists -----------------------------------------------------

    @Test
    fun `ownership can't be transferred on an archived list (409)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        archive(id, owner)

        transfer(id, owner, sam).andExpect { status { isConflict() } }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
        assertEquals("EDITOR", storedRole(id, sam))
    }

    @Test
    fun `a super admin can't transfer on an archived list either (409)`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        archive(id, owner)

        transfer(id, superAdmin, sam).andExpect { status { isConflict() } }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
        assertTrue(auditRowsFor(id).isEmpty())
    }

    @Test
    fun `an editor on an archived list gets 403, not 409`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val editor = signedIn("editor")
        checklists.addMember(id, editor, MemberRole.EDITOR)
        archive(id, owner)

        transfer(id, editor, editor).andExpect { status { isForbidden() } }
    }

    @Test
    fun `on an archived list, a target who isn't a member gets 409, not 404`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        archive(id, owner)

        transfer(id, owner, signedIn("stranger")).andExpect { status { isConflict() } }
    }

    // --- the owned-lists limit ----------------------------------------------

    @Test
    fun `a target who already owns the maximum number of lists gets 409, and nothing changes`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        giveOwnedLists(sam, ChecklistService.MAX_OWNED_CHECKLISTS)

        transfer(id, owner, sam).andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("They already own the maximum number of lists") }
        }
        assertEquals(listOf(checklists.userId(owner)), owners(id))
        assertEquals("EDITOR", storedRole(id, sam))
    }

    @Test
    fun `a target one below the limit can take the list, and is then at the limit`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        giveOwnedLists(sam, ChecklistService.MAX_OWNED_CHECKLISTS - 1)

        transfer(id, owner, sam).andExpect { status { isOk() } }

        createList(sam).andExpect { status { isConflict() } }
    }

    @Test
    fun `the old owner owns one list fewer afterwards, so at the limit they can create one again`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        giveOwnedLists(owner, ChecklistService.MAX_OWNED_CHECKLISTS - 1)
        createList(owner).andExpect { status { isConflict() } }

        transfer(id, owner, sam).andExpect { status { isOk() } }

        createList(owner).andExpect { status { isCreated() } }
    }

    // --- super admin --------------------------------------------------------

    @Test
    fun `a super admin can transfer on any list, gets emails back, and it's audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.VIEWER)
        val ownerId = checklists.userId(owner)
        val samId = checklists.userId(sam)

        transfer(id, superAdmin, sam).andExpect {
            status { isOk() }
            jsonPath("$[0].userId") { value(samId.toString()) }
            jsonPath("$[0].role") { value("OWNER") }
            jsonPath("$[0].email") { exists() }
        }
        assertEquals(listOf(samId), owners(id))
        assertEquals("EDITOR", storedRole(id, owner))

        val entry = auditRowsFor(id).single()
        assertEquals("TRANSFER_OWNERSHIP", entry.action)
        assertEquals("checklists", entry.targetTable)
        assertEquals(checklists.userId(superAdmin), entry.actorUserId)
        assertEquals("from=$ownerId, to=$samId", entry.details)
    }

    // --- changes made at the same moment ------------------------------------

    /**
     * Runs [request] while another request is part-way through: [otherWrite] runs on its own
     * connection and holds its row locks until [request] is waiting on them (or has finished
     * without waiting), then commits. [request] carries on with the rows as they are now.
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

    private fun Connection.setRole(listId: UUID, userId: UUID, role: String) =
        prepareStatement("UPDATE checklist_members SET role = ? WHERE checklist_id = ? AND user_id = ?").use {
            it.setString(1, role); it.setObject(2, listId); it.setObject(3, userId); it.executeUpdate()
        }

    /** Another request's transfer: the old owner is demoted first, so there's never a second owner. */
    private fun Connection.transferInProgress(listId: UUID, from: UUID, to: UUID) {
        setRole(listId, from, "EDITOR")
        setRole(listId, to, "OWNER")
    }

    private fun Connection.leaveInProgress(listId: UUID, userId: UUID) =
        prepareStatement("UPDATE checklist_members SET removed_at = now() WHERE checklist_id = ? AND user_id = ?").use {
            it.setObject(1, listId); it.setObject(2, userId); it.executeUpdate()
        }

    @Test
    fun `with two transfers at once, the second gets 403 and only the first takes effect`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        val alex = signedIn("Alex")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        checklists.addMember(id, alex, MemberRole.EDITOR)
        val ownerId = checklists.userId(owner)
        val samId = checklists.userId(sam)
        val alexId = checklists.userId(alex)

        whileAnotherRequestRuns({ it.transferInProgress(id, ownerId, samId) }) {
            transfer(id, owner, alexId)
        }.andExpect { status { isForbidden() } }

        assertEquals(listOf(samId), owners(id))
        assertEquals("EDITOR", storedRole(id, owner))
        assertEquals("EDITOR", storedRole(id, alex))
    }

    @Test
    fun `a super admin's transfer at the same moment as the owner's gets 409, and isn't audited`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        val alex = signedIn("Alex")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        checklists.addMember(id, alex, MemberRole.EDITOR)
        val ownerId = checklists.userId(owner)
        val samId = checklists.userId(sam)
        val alexId = checklists.userId(alex)

        // The owner hands the list to Sam while a super admin hands it to Alex.
        whileAnotherRequestRuns({ it.transferInProgress(id, ownerId, samId) }) {
            transfer(id, superAdmin, alexId)
        }.andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("Ownership was just transferred. Try again.") }
        }

        assertEquals(listOf(samId), owners(id))
        assertEquals("EDITOR", storedRole(id, owner))
        assertEquals("EDITOR", storedRole(id, alex))
        assertTrue(auditRowsFor(id).isEmpty())
    }

    /**
     * #24: a role change and a transfer to the same person at the same moment must never leave
     * the list with no owner. This is the order where the role change saves first; the other
     * order (the transfer saves first, the role change gets 409) is in ChangeMemberRoleTest.
     */
    @Test
    fun `if the target's role changes during the transfer, they still become the only owner`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val ana = signedIn("Ana")
        checklists.addMember(id, ana, MemberRole.EDITOR)
        val anaId = checklists.userId(ana)

        // The owner changes Ana to VIEWER on one phone while transferring to her on another.
        whileAnotherRequestRuns({ it.setRole(id, anaId, "VIEWER") }) {
            transfer(id, owner, anaId)
        }.andExpect { status { isOk() } }

        assertEquals(listOf(anaId), owners(id))
        assertEquals("EDITOR", storedRole(id, owner))
    }

    @Test
    fun `if the target leaves during the transfer, the transfer gets 404 and the owner stays owner`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        val samId = checklists.userId(sam)

        whileAnotherRequestRuns({ it.leaveInProgress(id, samId) }) {
            transfer(id, owner, samId)
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Member not found") }
        }

        assertEquals(listOf(checklists.userId(owner)), owners(id))
        assertEquals("EDITOR", storedRole(id, sam))
        assertTrue(isRemoved(id, sam))
    }

    @Test
    fun `if someone leaves while the list is being transferred to them, the leave gets 409`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        val ownerId = checklists.userId(owner)
        val samId = checklists.userId(sam)

        whileAnotherRequestRuns({ it.transferInProgress(id, ownerId, samId) }) {
            mvc.post("/api/checklists/$id/leave") { with(sam) }
        }.andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("The owner can't leave. Transfer ownership first.") }
        }

        assertEquals(listOf(samId), owners(id))
        kotlin.test.assertFalse(isRemoved(id, sam))
    }

    @Test
    fun `if someone is removed while the list is being transferred to them, the removal gets 409`() {
        val owner = signedIn("owner")
        val id = checklists.createList(owner)
        val sam = signedIn("Sam")
        checklists.addMember(id, sam, MemberRole.EDITOR)
        val ownerId = checklists.userId(owner)
        val samId = checklists.userId(sam)

        // A super admin removes Sam while the owner's transfer to Sam is part-way through.
        whileAnotherRequestRuns({ it.transferInProgress(id, ownerId, samId) }) {
            mvc.delete("/api/checklists/$id/members/$samId") { with(superAdmin) }
        }.andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("The owner can't be removed. Transfer ownership instead.") }
        }

        assertEquals(listOf(samId), owners(id))
        kotlin.test.assertFalse(isRemoved(id, sam))
        assertTrue(auditRowsFor(id).isEmpty())
    }
}
