package com.protek.booking.web.customer

import com.protek.booking.agent.AssistantChat
import com.protek.booking.agent.BookingAssistant
import com.protek.booking.agent.AssistantChat.Reply.Answer
import com.protek.booking.domain.Film
import com.protek.booking.domain.ResourcePool
import com.protek.booking.domain.ResourcePoolSession
import com.protek.booking.domain.ResourceUnit
import com.protek.booking.domain.Tenant
import com.protek.booking.security.CurrentActor
import com.protek.booking.service.AgeClassification
import com.protek.booking.service.BookingService
import com.protek.booking.service.CurrentTenant
import com.protek.booking.support.ActingAs
import com.protek.booking.support.ScriptedChatModel
import com.protek.booking.support.TestFixture
import dev.langchain4j.data.message.*
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.SecurityAttribute
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.util.*

@QuarkusTest
@TestProfile(ChatAssistantTest.Configured::class)
class ChatAssistantTest {

    class Configured : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf(
                "quarkus.langchain4j.openai.api-key" to "test-key-never-sent",
                "booking.assistant.daily-messages" to "2"
            )
    }

    @Inject
    lateinit var fixture: TestFixture

    @Inject
    lateinit var currentTenant: CurrentTenant

    @Inject
    lateinit var bookingService: BookingService

    @Inject lateinit var chat: AssistantChat
    @Inject lateinit var assistant: BookingAssistant

    private val title = "Chat Film " + System.nanoTime()
    private val cinema = "Chat Cinema " + System.nanoTime()
    private val zone = ZoneId.of("Asia/Jakarta")
    private val day = LocalDate.now(zone).plusDays(1)
    private lateinit var film: Film
    private lateinit var second: ResourceUnit
    private lateinit var hall: ResourcePool
    private lateinit var session: ResourcePoolSession
    private lateinit var free: ResourceUnit
    private lateinit var taken: ResourceUnit

    @BeforeEach
    fun showingAndFakeModel() {
        val tenant: Tenant = currentTenant.get()
        val site = fixture.site(tenant, cinema, "Rekaan")
        hall = fixture.poolAtSite(tenant, site, "Studio 1")
        film = fixture.film(tenant, title, "SU")
        free = fixture.unit(tenant, hall, "Q1", "Q", 1)
        second = fixture.unit(tenant, hall, "Q2", "Q", 2)
        taken = fixture.unit(tenant, hall, "Q3", "Q", 3)
        fixture.rateRule(tenant, hall, BigDecimal("50000"))
        session = fixture.sessionOfFilmAt(tenant, hall, film, day.atTime(19, 30).atZone(zone).toInstant(), "on_sale")
        // Taken through the real hold, as a customer would: the shared tenant's seeded policy applies.
        QuarkusMock.installMockForType(ActingAs.customer(fixture.customer(tenant).customerId), CurrentActor::class.java)
        assertTrue(
            bookingService.hold(
                hall.resourcePoolId,
                session.resourcePoolSessionId,
                listOf(taken.resourceUnitId ?: return),
                "Test Customer",
                "+62-800-" + UUID.randomUUID().toString().substring(0, 8),
                AgeClassification.Attestation.NOT_TICKED
            ).success, "setup hold failed"
        )

        ScriptedChatModel.SCRIPT.clear()
        QuarkusMock.installMockForType(ActingAs.customer(null, UUID.randomUUID()), CurrentActor::class.java)
    }

    @Test
    @TestSecurity(
        user = "customer@demo-cinema.example", roles = ["customer"],
        attributes = [SecurityAttribute(key = "email", value = "customer@demo-cinema.example")]
    )
    fun oneExtractionResolvesTheRealSeatMapWithoutSendingInventoryOrIds() {
        ScriptedChatModel.SCRIPT.add { request ->
            assertTrue(request.toolSpecifications().isNullOrEmpty())
            assertEquals(2, request.messages().size)
            assertFalse(request.messages().toString().contains(hall.resourcePoolId.toString()))
            AiMessage.from(search())
        }
        given().get("/chat").then().statusCode(200)
            .body(containsString("Groq, Inc. (United States)"))
            .body(containsString("name=\"thread\""))
        given().formParam("message", "Two seats for $title at $cinema tomorrow 19:30 <script>")
            .formParam("thread", UUID.randomUUID().toString())
            .post("/chat").then().statusCode(200)
            .body(containsString("/halls/${hall.resourcePoolId}/showings/${session.resourcePoolSessionId}" +
                "?seats=${free.resourceUnitId},${second.resourceUnitId}"))
            .body(containsString("Q1, Q2 ticked"))
            .body(containsString("$day 19:30 Asia/Jakarta"))
            .body(containsString("Nothing has been held"))
            .body(containsString("&lt;script&gt;"))
    }

    private fun search(op: String = "suggest", tail: String = """"n":2""") =
        """{"op":"$op","site":"$cinema","film":"$title","day":"tomorrow","time":"19:30",$tail}"""

    private fun ask(text: String, json: String): Answer {
        ScriptedChatModel.SCRIPT.add { AiMessage.from(json) }
        return chat.ask(UUID.randomUUID(), null, "$title $cinema besok 19:30 $text", "id") as Answer
    }

    @Test
    fun directStopClearsTheSearchAndAnswersInTheCustomersLanguageWithoutAProviderCall() {
        val thread = UUID.randomUUID().toString()
        ScriptedChatModel.SCRIPT.add { AiMessage.from(search()) }
        val first = assistant.chat(thread, "id", "Dua kursi $title $cinema besok 19:30") as Answer
        assertEquals(listOf("Q1", "Q2"), first.proposal?.labels)

        val stop = assistant.chat(thread, "en", "Jangan pesan dua tiket dulu") as Answer
        assertNull(stop.proposal)
        assertTrue(stop.text.contains("Pesanan Anda sebelumnya tetap"))
        val english = assistant.chat(UUID.randomUUID().toString(), "id", "Don't book these seats") as Answer
        assertNull(english.proposal)
        assertTrue(english.text.contains("Your existing orders are unchanged"))

        ScriptedChatModel.SCRIPT.add { r ->
            assertFalse((r.messages().last() as UserMessage).singleText().contains(title))
            AiMessage.from("""{"op":"help"}""")
        }
        assistant.chat(thread, "en", "hello")
        assertTrue(ScriptedChatModel.SCRIPT.isEmpty())
    }

    @Test
    fun noSuggestionForHeldDuplicateMissingOrUnrequestedSeats() {
        for (label in listOf("Q3", "Q9")) {
            assertNull(ask("kursi $label", search(tail = """"seats":["$label"]""")).proposal)
        }
        assertNull(ask("kursi Q1 Q1", search(tail = """"seats":["Q1","Q1"]""")).proposal)
        for (text in listOf("jangan pesan dua kursi", "dua kursi masih kosong?", "bayar dua tiket", "ya")) {
            assertNull(ask(text, search()).proposal)
        }
        assertNull(ask("dua kursi", search().replace("tomorrow", "today")).proposal)
        assertNull(ask("dua kursi", search().replace("19:30", "21:45")).proposal)
        assertNull(ask("dua kursi", search(tail = """"n":1""")).proposal)
        assertNull(ask("kursi Q3", search(tail = """"seats":["Q1"]""")).proposal)
        assertNull(ask("kursi Q1-Q3", search(tail = """"seats":["Q1","Q2"]""")).proposal)
        val available = ask("kursi kosong?", search("availability"))
        assertNull(available.proposal)
        assertTrue(available.text.contains("Q1, Q2") && !available.text.contains("Q3"))
        assertTrue(available.text.contains("50.000"), available.text)
        fixture.unit(currentTenant.get(), hall, "Q1", "R", 1)
        assertNull(ask("kursi Q1", search(tail = """"seats":["Q1"]""")).proposal)
    }

    @Test
    fun noBridgingHeldSeatsOrNumberingGaps() {
        fixture.unit(currentTenant.get(), hall, "Q4", "Q", 4)
        fixture.unit(currentTenant.get(), hall, "Q6", "Q", 6)
        assertNull(ask("tiga kursi", search(tail = """"n":3""")).proposal)
        assertNull(ask("dua kursi baris R", search(tail = """ "n":2,"row":"R" """)).proposal)
    }

    @Test
    fun onlyCompactSearchFieldsSurviveTheFirstTurnAndAnAmbiguousShowingNeedsClarification() {
        fixture.sessionOfFilmAt(currentTenant.get(), hall, film, day.atTime(21, 45).atZone(zone).toInstant(), "on_sale")
        val user = UUID.randomUUID()
        val thread = UUID.randomUUID().toString()
        ScriptedChatModel.SCRIPT.add {
            AiMessage.from("""{"op":"shows","film":"$title","site":"$cinema","day":"tomorrow"}""")
        }
        val list = chat.ask(user, thread, "Jadwal $title di $cinema besok 4417", "id") as Answer
        assertTrue(list.text.contains("19:30") && list.text.contains("21:45"))
        ScriptedChatModel.SCRIPT.add { r ->
            val message = (r.messages().last() as UserMessage).singleText()
            assertTrue(message.contains(title) && !message.contains("4417") && !message.contains("21:45"))
            AiMessage.from(search())
        }
        val result = chat.ask(user, thread, "Dua kursi jam 19:30", "id") as Answer
        assertEquals(listOf("Q1", "Q2"), result.proposal?.labels)
        ScriptedChatModel.SCRIPT.add { AiMessage.from(search().replace("19:30", "night")) }
        val both = chat.ask(UUID.randomUUID(), null, "Dua kursi $title $cinema besok malam", "id") as Answer
        assertNull(both.proposal)
        assertTrue(both.text.contains("19:30") && both.text.contains("21:45"))
    }

    @Test
    fun malformedResponsesAndForgedLinksNeverReachTheCustomer() {
        for (json in listOf("not JSON", """{"op":"suggest","url":"https://evil.example"}""", "{")) {
            ScriptedChatModel.SCRIPT.add { AiMessage.from(json) }
            assertEquals(AssistantChat.Reply.Unavailable, chat.ask(UUID.randomUUID(), null, "halo", "id"))
        }
        assertNull(ask("dua kursi", search().replace(title, "Invented Film")).proposal)
        assertEquals(AssistantChat.Reply.Unavailable, chat.ask(UUID.randomUUID(), null, "a".repeat(501), "id"))
    }

    @Test
    @TestSecurity(
        user = "capped@demo-cinema.example", roles = ["customer"],
        attributes = [SecurityAttribute(key = "email", value = "capped@demo-cinema.example")]
    )
    fun theDailyCapStopsTheThirdMessageWithoutCallingTheModel() {
        repeat(2) {
            ScriptedChatModel.SCRIPT.add { _ -> AiMessage.from("""{"op":"help"}""") }
            given().formParam("message", "halo").`when`().post("/chat").then().statusCode(200)
                .body(containsString("Please specify"))
        }
        given().formParam("message", "halo").`when`().post("/chat").then().statusCode(200)
            .body(containsString("today&#39;s 2 messages"))
            .body(not(containsString("Please specify")))
        assertTrue(ScriptedChatModel.SCRIPT.isEmpty(), "the capped message never reached the model")
    }

    @Test
    fun anAnonymousVisitorCannotChat() {
        val status = given().redirects().follow(false).formParam("message", "halo")
            .`when`().post("/chat").then().extract().statusCode()
        assertTrue(status == 401 || status == 302 || status == 403, "anonymous POST /chat answered $status")
    }

}
