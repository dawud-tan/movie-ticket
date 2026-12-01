package com.protek.booking.security

import jakarta.enterprise.context.ContextNotActiveException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class IdentityActorContextTest {

    @Test
    fun backgroundAuditAttributionSurvivesAnExpiredRequestContext() {
        val context = IdentityActorContext().apply {
            currentActor = object : CurrentActor() {
                override fun isStaff(): Boolean = throw ContextNotActiveException()
            }
        }

        assertEquals("system", context.currentActorType())
    }
}
