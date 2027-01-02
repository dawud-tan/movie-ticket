package com.protek.booking.web.api

import com.protek.booking.domain.ResourcePool
import com.protek.booking.domain.ResourcePoolSession
import com.protek.booking.domain.ResourceUnit
import com.protek.booking.security.CurrentActor
import com.protek.booking.service.CurrentTenant
import com.protek.booking.support.ActingAs
import com.protek.booking.support.FakeGoogleOidc
import com.protek.booking.support.ScriptedChatModel
import com.protek.booking.support.TestFixture
import com.protek.booking.web.customer.ChatAssistantTest
import dev.langchain4j.data.message.AiMessage
import io.quarkus.test.common.WithTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.SecurityAttribute
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.path.json.JsonPath
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hamcrest.Matchers.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.*

/** The same assistant over a signed bearer, with only the remote extraction scripted. */
@QuarkusTest
@TestProfile(ChatAssistantTest.Configured::class)
@WithTestResource(FakeGoogleOidc::class)
class AppChatTest {

    @Inject
    lateinit var fixture: TestFixture

    @Inject
    lateinit var currentTenant: CurrentTenant

    @ConfigProperty(name = "quarkus.oidc.customer-app.auth-server-url")
    lateinit var issuer: String

    private val cinema = "App Cinema " + System.nanoTime()
    private val title = "App Film " + System.nanoTime()
    private lateinit var hall: ResourcePool
    private lateinit var session: ResourcePoolSession
    private lateinit var free: ResourceUnit

    @BeforeEach
    fun showingAndFakeModel() {
        val tenant = currentTenant.get()
        hall = fixture.poolAtSite(tenant, fixture.site(tenant, cinema, "Rekaan"), "Studio 1")
        free = fixture.unit(tenant, hall, "Q1", "Q", 1)
        fixture.rateRule(tenant, hall, BigDecimal("50000"))
        val zone = java.time.ZoneId.of("Asia/Jakarta")
        val at = java.time.LocalDate.now(zone).plusDays(1).atTime(19, 30).atZone(zone)
        session = fixture.sessionOfFilmAt(tenant, hall, fixture.film(tenant, title, "SU"), at.toInstant(), "on_sale")
        ScriptedChatModel.SCRIPT.clear()
    }

    private fun email(who: String) = "chat-$who-${System.nanoTime()}@example.test"

    /** An ID token from the fake provider's `/token`, as the phone gets one. */
    private fun asApp(email: String): RequestSpecification {
        val form = "code=" + URLEncoder.encode(email, StandardCharsets.UTF_8) +
                "&audience=" + URLEncoder.encode(FakeGoogleOidc.CLIENT_ID, StandardCharsets.UTF_8)
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("$issuer/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
            HttpResponse.BodyHandlers.ofString()
        )
        return given().header("Authorization", "Bearer " + JsonPath.from(response.body()).getString("id_token"))
    }

    private fun body(message: String, thread: String) = """{"message":"$message","thread":"$thread"}"""

    @Test
    fun aProposalComesBackAsTheToolsRecord_poolSessionAndSeats_notAsTextToParse() {
        val buyer = email("buyer")
        val page = asApp(buyer).`when`().get("/api/app/chat").then().statusCode(200)
            .body("notice", containsString("Groq, Inc. (United States)"))
            .body("dailyCap", equalTo(2))
            .extract().jsonPath()
        val thread = page.getString("thread")

        ScriptedChatModel.SCRIPT.add {
            AiMessage.from("""{"op":"suggest","film":"$title","site":"$cinema","day":"tomorrow","time":"19:30","seats":["Q1"]}""")
        }

        val reply = asApp(buyer).contentType("application/json").body(body("Seat Q1 for $title at $cinema tomorrow 19:30", thread))
            .`when`().post("/api/app/chat").then().statusCode(200)
            .body("answer", containsString("Suggested seats: Q1"))
            .body("notice", containsString("Groq, Inc. (United States)"))
            .extract().jsonPath()
        assertEquals(hall.resourcePoolId.toString(), reply.getString("proposal.poolId"))
        assertEquals(session.resourcePoolSessionId.toString(), reply.getString("proposal.sessionId"))
        assertEquals(listOf(free.resourceUnitId.toString()), reply.getList<String>("proposal.seatIds"))
        assertEquals(listOf("Q1"), reply.getList<String>("proposal.seatLabels"))
        assertTrue(ScriptedChatModel.SCRIPT.isEmpty(), "the extraction ran")
    }

    @Test
    fun anotherAccountSendingTheSameThreadIdGetsAFreshConversation_notTheFirstAccountsMemory() {
        val thread = UUID.randomUUID().toString()
        ScriptedChatModel.SCRIPT.add { _ -> AiMessage.from("""{"op":"film","film":"4417"}""") }
        asApp(email("owner")).contentType("application/json").body(body("kode rahasia saya 4417", thread))
            .`when`().post("/api/app/chat").then().statusCode(200)

        ScriptedChatModel.SCRIPT.add { r ->
            val seen = r.messages().joinToString("\n")
            assertFalse(seen.contains("4417"), "the other account's turn reached this conversation: $seen")
            AiMessage.from("""{"op":"help"}""")
        }
        asApp(email("intruder")).contentType("application/json").body(body("apa kode rahasia saya?", thread))
            .`when`().post("/api/app/chat").then().statusCode(200).body("answer", containsString("Please specify"))
        assertTrue(ScriptedChatModel.SCRIPT.isEmpty(), "both turns reached the model")
    }

    @Test
    fun withoutABearerTheAppGetsA401_andTheModelIsNeverCalled() {
        ScriptedChatModel.SCRIPT.add { _ -> AiMessage.from("never") }
        given().contentType("application/json").body(body("halo", UUID.randomUUID().toString()))
            .`when`().post("/api/app/chat").then().statusCode(401)
        given().`when`().get("/api/app/chat").then().statusCode(401)
        assertEquals(1, ScriptedChatModel.SCRIPT.size)
    }

    /** The cap is the app user's, whichever door: the same [CurrentActor] on `/chat` and on the
     * app's endpoint, as one person signed in on both. The resent copy is the second app POST. */
    @Test
    @TestSecurity(
        user = "both-doors@demo-cinema.example", roles = ["customer"],
        attributes = [SecurityAttribute(key = "email", value = "both-doors@demo-cinema.example")]
    )
    fun theDailyCapIsOneCountAcrossTheWebAndTheApp_andAResentCopyCountsAsAMessage() {
        QuarkusMock.installMockForType(ActingAs.customer(null, UUID.randomUUID()), CurrentActor::class.java)
        val thread = UUID.randomUUID().toString()
        repeat(2) {
            ScriptedChatModel.SCRIPT.add { _ -> AiMessage.from("""{"op":"help"}""") }
            given().contentType("application/json").body(body("halo", thread))
                .`when`().post("/api/app/chat").then().statusCode(200).body("answer", containsString("Please specify"))
        }
        given().contentType("application/json").body(body("halo", thread))
            .`when`().post("/api/app/chat").then().statusCode(429)
            .body("error", equalTo("cap_reached"))
            .body("message", containsString("today's 2 messages"))
        given().formParam("message", "halo").`when`().post("/chat").then().statusCode(200)
            .body(containsString("today&#39;s 2 messages"))
            .body(not(containsString("Halo!")))
        assertTrue(ScriptedChatModel.SCRIPT.isEmpty(), "the capped messages never reached the model")
    }
}
