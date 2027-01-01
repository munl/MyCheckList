package com.mychecklist.support

import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.util.UUID

/** Put `app.super-admin-emails=$SUPER_ADMIN_EMAIL` in a test's `@SpringBootTest` properties to use [superAdmin]. */
const val SUPER_ADMIN_EMAIL = "boss@example.com"

/**
 * A signed-in test user, identified by a fake Firebase token. `jwt()` stands in for a
 * verified token and goes through the real Spring Security filter chain. The default
 * email is random, so each call is a fresh user. [picture] becomes their `photoUrl`. With [verified] false, Firebase hasn't verified their email.
 */
fun signedIn(
    name: String,
    email: String = "$name-${UUID.randomUUID()}@example.com",
    uid: String = "uid-$email",
    picture: String? = null,
    verified: Boolean = true,
): RequestPostProcessor =
    jwt().jwt {
        it.subject(uid)
            .claim("email", email)
            .claim("email_verified", verified)
            .claim("name", name)
        if (picture != null) it.claim("picture", picture)
    }

/** The super admin (same uid as SchemaAndUserSyncTest, in case they share a database). */
val superAdmin: RequestPostProcessor = signedIn("boss", email = SUPER_ADMIN_EMAIL, uid = "uid-boss")
