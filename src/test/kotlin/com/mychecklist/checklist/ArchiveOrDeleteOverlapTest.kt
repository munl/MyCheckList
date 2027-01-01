package com.mychecklist.checklist

import com.mychecklist.checklist.domain.MemberRole
import com.mychecklist.common.error.ConflictException
import com.mychecklist.common.error.NotFoundException
import com.mychecklist.member.MemberService
import com.mychecklist.support.OverlappingRequests
import com.mychecklist.support.TestChecklists
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Changes made at the same moment as an archive or delete of the list (#36):
 *  - the archive commits first: the change gets 409, as on any archived list, and changes nothing.
 *    Leaving still works, because it's allowed on archived lists
 *  - the delete commits first: the change gets 404 "Checklist not found"
 *  - the change gets there first: the archive or delete waits until it's finished
 *  - ordinary changes to one list don't wait for each other
 * A new write endpoint belongs in [Write], so it's checked here too.
 */
@Disabled("Waiting on the #36 fix")
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, TestChecklists::class, OverlappingRequests::class)
class ArchiveOrDeleteOverlapTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val checklists: TestChecklists,
    @Autowired private val overlapping: OverlappingRequests,
    @Autowired private val memberService: MemberService,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val dataSource: DataSource,
) {

    /** Every write that isn't allowed on an archived list. All are sent by the owner. */
    enum class Write(val method: HttpMethod, val path: String, val body: String? = null) {
        EDIT_LIST(HttpMethod.PATCH, "", """{"title": "Changed"}"""),
        CHANGE_ROLE(HttpMethod.PATCH, "/members/{sam}", """{"role": "VIEWER"}"""),
        REMOVE_MEMBER(HttpMethod.DELETE, "/members/{sam}"),
        TRANSFER(HttpMethod.POST, "/transfer-ownership", """{"userId": "{sam}"}"""),
        INVITE(HttpMethod.POST, "/invitations", """{"email": "new@example.com", "role": "VIEWER"}"""),
        REVOKE_INVITE(HttpMethod.DELETE, "/invitations/{invitation}"),
    }

    /** A list with an owner, an editor (Sam) and one pending invite. */
    private inner class Setup {
        val owner = signedIn("owner")
        val sam = signedIn("Sam")
        val id = checklists.createList(owner)
        val samId: UUID
        val invitation: UUID = UUID.randomUUID()

        init {
            checklists.addMember(id, sam, MemberRole.EDITOR)
            samId = checklists.userId(sam)
            jdbc.update(
                "INSERT INTO checklist_invitations (id, checklist_id, invitee_email, role, invited_by, invited_by_role) " +
                    "VALUES (?, ?, 'pending@example.com', 'VIEWER', ?, 'OWNER')",
                invitation, id, checklists.userId(owner),
            )
        }

        fun send(write: Write): ResultActionsDsl = call(owner, write.method, id, fill(write.path), write.body?.let(::fill))

        private fun fill(text: String) =
            text.replace("{sam}", samId.toString()).replace("{invitation}", invitation.toString())

        /** Everything the writes above could change. */
        fun stored(): List<Any> = listOf(
            jdbc.queryForObject("SELECT title FROM checklists WHERE id = ?", String::class.java, id)!!,
            jdbc.queryForList("SELECT user_id, role, removed_at FROM checklist_members WHERE checklist_id = ? ORDER BY user_id", id),
            jdbc.queryForList("SELECT id, role, status FROM checklist_invitations WHERE checklist_id = ? ORDER BY id", id),
        )
    }

    private fun call(who: RequestPostProcessor, method: HttpMethod, id: UUID, path: String, body: String? = null) =
        mvc.request(method, "/api/checklists/$id$path") {
            with(who)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
        }

    private fun Connection.run(sql: String, id: UUID) = prepareStatement(sql).use { it.setObject(1, id); it.execute() }
    private fun Connection.archive(id: UUID) = run("UPDATE checklists SET archived_at = now() WHERE id = ?", id)
    private fun Connection.unarchive(id: UUID) = run("UPDATE checklists SET archived_at = NULL WHERE id = ?", id)
    private fun Connection.delete(id: UUID) = run("DELETE FROM checklists WHERE id = ?", id)

    private fun isArchived(id: UUID) =
        jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM checklists WHERE id = ?", Boolean::class.java, id)!!

    private fun exists(id: UUID) =
        jdbc.queryForObject("SELECT count(*) FROM checklists WHERE id = ?", Long::class.java, id)!! > 0

    // --- the archive or delete commits first --------------------------------

    @ParameterizedTest
    @EnumSource(Write::class)
    fun `a change while the list is being archived gets 409, and nothing changes`(write: Write) {
        val list = Setup()
        val before = list.stored()

        overlapping.whileAnotherRequestRuns({ it.archive(list.id) }) { list.send(write) }.andExpect {
            status { isConflict() }
            jsonPath("$.detail") { value("This checklist is archived. Unarchive it to make changes.") }
        }

        assertEquals(before, list.stored())
        assertEquals(true, isArchived(list.id))
    }

    @ParameterizedTest
    @EnumSource(Write::class)
    fun `a change while the list is being deleted gets 404`(write: Write) {
        val list = Setup()

        overlapping.whileAnotherRequestRuns({ it.delete(list.id) }) { list.send(write) }.andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Checklist not found") }
        }

        assertFalse(exists(list.id))
    }

    @ParameterizedTest
    @EnumSource(Write::class)
    fun `a change while the list is being unarchived goes through`(write: Write) {
        val list = Setup()
        jdbc.update("UPDATE checklists SET archived_at = now() WHERE id = ?", list.id)

        overlapping.whileAnotherRequestRuns({ it.unarchive(list.id) }) { list.send(write) }
            .andExpect { status { is2xxSuccessful() } }

        assertFalse(isArchived(list.id))
    }

    @Test
    fun `joining while the list is being archived is a 409, and they don't join`() {
        val list = Setup()
        val newcomer = checklists.userId(signedIn("newcomer"))

        assertThrows<ConflictException> {
            joinWhile({ it.archive(list.id) }, list.id, newcomer)
        }

        val rows = jdbc.queryForObject("SELECT count(*) FROM checklist_members WHERE user_id = ?", Long::class.java, newcomer)
        assertEquals(0L, rows)
    }

    @Test
    fun `joining while the list is being deleted is a 404`() {
        val list = Setup()
        val newcomer = checklists.userId(signedIn("newcomer"))

        assertThrows<NotFoundException> {
            joinWhile({ it.delete(list.id) }, list.id, newcomer)
        }
    }

    /** Joining has no endpoint until #41. The exception is rethrown as the service threw it. */
    private fun joinWhile(otherWrite: (Connection) -> Unit, listId: UUID, userId: UUID) {
        overlapping.whileAnotherRequestRuns(otherWrite) {
            runCatching { memberService.addOrRestore(listId, userId, MemberRole.VIEWER) }
        }.getOrThrow()
    }

    @Test
    fun `leaving while the list is being archived still works`() {
        val list = Setup()

        overlapping.whileAnotherRequestRuns({ it.archive(list.id) }) {
            call(list.sam, HttpMethod.POST, list.id, "/leave")
        }.andExpect { status { isNoContent() } }

        assertEquals(true, isArchived(list.id))
    }

    @Test
    fun `leaving while the list is being deleted gets 404`() {
        val list = Setup()

        overlapping.whileAnotherRequestRuns({ it.delete(list.id) }) {
            call(list.sam, HttpMethod.POST, list.id, "/leave")
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.detail") { value("Checklist not found") }
        }
    }

    // --- the change gets there first ----------------------------------------

    /**
     * Two real requests: a removal is held up half-way (the test holds Sam's member row), and the
     * owner's archive or delete then has to wait for it instead of overtaking it.
     */
    @ParameterizedTest
    @ValueSource(strings = ["archive", "delete"])
    fun `an archive or delete waits for a change that has already started`(action: String) {
        val list = Setup()
        val executor = Executors.newFixedThreadPool(2)
        try {
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                try {
                    holder.run("SELECT 1 FROM checklist_members WHERE user_id = ? FOR UPDATE", list.samId)
                    val removal = executor.submit<ResultActionsDsl> { list.send(Write.REMOVE_MEMBER) }
                    overlapping.waitUntilWaitingOrDone(removal)
                    val closing = executor.submit<ResultActionsDsl> {
                        if (action == "archive") call(list.owner, HttpMethod.POST, list.id, "/archive")
                        else call(list.owner, HttpMethod.DELETE, list.id, "?confirm=true")
                    }
                    overlapping.waitUntilWaitingOrDone(closing, waiting = 2)
                    assertFalse(closing.isDone, "the $action overtook the removal")
                    holder.commit()

                    removal.get(10, TimeUnit.SECONDS).andExpect { status { isNoContent() } }
                    closing.get(10, TimeUnit.SECONDS).andExpect { status { is2xxSuccessful() } }
                } finally {
                    holder.rollback()
                }
            }
        } finally {
            executor.shutdownNow()
        }
        if (action == "archive") assertEquals(true, isArchived(list.id)) else assertFalse(exists(list.id))
    }

    // --- changes that don't conflict ----------------------------------------

    @Test
    fun `an invite doesn't wait for another ordinary change to the same list`() {
        val list = Setup()
        val executor = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                try {
                    // The removal keeps the list's lock for as long as the test holds Sam's row.
                    holder.run("SELECT 1 FROM checklist_members WHERE user_id = ? FOR UPDATE", list.samId)
                    val removal = executor.submit<ResultActionsDsl> { list.send(Write.REMOVE_MEMBER) }
                    overlapping.waitUntilWaitingOrDone(removal)

                    val invite = Executors.newSingleThreadExecutor().let { other ->
                        try {
                            other.submit<ResultActionsDsl> { list.send(Write.INVITE) }.get(10, TimeUnit.SECONDS)
                        } finally {
                            other.shutdownNow()
                        }
                    }
                    invite.andExpect { status { isNoContent() } }
                    assertFalse(removal.isDone)
                    holder.commit()
                    removal.get(10, TimeUnit.SECONDS).andExpect { status { isNoContent() } }
                } finally {
                    holder.rollback()
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `an edit keeps what another edit saved at the same moment`() {
        val list = Setup()

        overlapping.whileAnotherRequestRuns({ it.run("UPDATE checklists SET title = 'Theirs' WHERE id = ?", list.id) }) {
            call(list.owner, HttpMethod.PATCH, list.id, "", """{"description": "Mine"}""")
        }.andExpect {
            status { isOk() }
            jsonPath("$.title") { value("Theirs") }
            jsonPath("$.description") { value("Mine") }
        }
    }

    /** Would deadlock (a 500) if edits started with the shared lock the other changes take. */
    @Test
    fun `edits sent together all succeed`() {
        val list = Setup()
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(10) {
                val start = CyclicBarrier(4)
                (1..4).map { n ->
                    executor.submit<ResultActionsDsl> {
                        start.await(10, TimeUnit.SECONDS)
                        call(list.owner, HttpMethod.PATCH, list.id, "", """{"title": "Edit $n"}""")
                    }
                }.forEach { edit -> edit.get(20, TimeUnit.SECONDS).andExpect { status { isOk() } } }
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
