package com.mychecklist.user

import com.mychecklist.support.SUPER_ADMIN_EMAIL
import com.mychecklist.support.TestcontainersConfig
import com.mychecklist.support.signedIn
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Nobody can use the app until their email is verified (#40, agreed 2026-12-31): every `/api`
 * request gets 403 "Verify your email before logging in", and no user row is saved or changed.
 * Otherwise someone could sign up with another person's address, take their invites, and block
 * them from signing in (emails are unique).
 */
@Disabled("Waiting on #41")
@SpringBootTest(properties = ["app.super-admin-emails=$SUPER_ADMIN_EMAIL"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class VerifiedEmailTest @Autowired constructor(
    private val mvc: MockMvc,
    private val jdbc: JdbcTemplate,
) {
    private val message = "Verify your email before logging in"

    private fun newEmail() = "someone-${UUID.randomUUID()}@example.com"

    private fun rows(email: String) = jdbc.queryForList("SELECT * FROM users WHERE email = ?", email)

    @ParameterizedTest
    @CsvSource(
        "GET, /api/me",
        "GET, /api/me/invitations",
        "POST, /api/me/invitations/11111111-1111-1111-1111-111111111111/accept",
        "POST, /api/me/invitations/11111111-1111-1111-1111-111111111111/decline",
        "GET, /api/checklists",
        "POST, /api/checklists",
        "GET, /api/admin/users",
    )
    fun `an unverified email gets 403 everywhere, and no user is saved`(method: String, path: String) {
        val email = newEmail()

        mvc.request(HttpMethod.valueOf(method), path) {
            with(signedIn("someone", email = email, verified = false))
            if (path == "/api/checklists" && method == "POST") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"title": "Mine"}"""
            }
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value(message) }
        }

        assertEquals(emptyList(), rows(email))
    }

    @Test
    fun `a token that doesn't say whether the email is verified counts as unverified`() {
        val email = newEmail()

        mvc.get("/api/me") { with(jwt().jwt { it.subject("uid-$email").claim("email", email) }) }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value(message) }
        }

        assertEquals(emptyList(), rows(email))
    }

    @Test
    fun `an unverified sign-in changes nothing about an existing user`() {
        val email = newEmail()
        mvc.get("/api/me") { with(signedIn("Before", email = email)) }.andExpect { status { isOk() } }
        val before = rows(email)

        mvc.get("/api/me") { with(signedIn("After", email = email, verified = false)) }
            .andExpect { status { isForbidden() } }

        assertEquals(before, rows(email))
    }

    @Test
    fun `once they verify, they can use the app`() {
        val email = newEmail()
        mvc.get("/api/me") { with(signedIn("someone", email = email, verified = false)) }
            .andExpect { status { isForbidden() } }

        mvc.get("/api/me") { with(signedIn("someone", email = email)) }.andExpect {
            status { isOk() }
            jsonPath("$.email") { value(email) }
        }
    }

    @Test
    fun `someone who doesn't verify can't block the real owner of the address`() {
        val email = newEmail()
        mvc.get("/api/me") { with(signedIn("impostor", email = email, uid = "uid-impostor-$email", verified = false)) }
            .andExpect { status { isForbidden() } }

        mvc.get("/api/me") { with(signedIn("real", email = email)) }.andExpect { status { isOk() } }
    }

    @Test
    fun `an unverified super admin email gets 403 too`() {
        mvc.get("/api/admin/users") { with(signedIn("boss", email = SUPER_ADMIN_EMAIL, uid = "uid-boss", verified = false)) }
            .andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value(message) }
            }
    }
}
