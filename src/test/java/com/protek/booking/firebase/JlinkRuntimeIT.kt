package com.protek.booking.firebase

import com.protek.booking.support.NativeItSupport
import io.quarkus.test.common.WithTestResource
import io.quarkus.test.junit.QuarkusIntegrationTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.UUID

@QuarkusIntegrationTest
@TestProfile(JlinkRuntimeIT.Profile::class)
@WithTestResource(JlinkRuntimeTestResource::class)
@EnabledIfSystemProperty(named = "booking.test.jlink-image", matches = ".+")
class JlinkRuntimeIT {

    class Profile : QuarkusTestProfile {
        // Quarkus 4.0.1 still links an image during initial test augmentation.
        override fun getConfigOverrides() = mapOf(
            "quarkus.jlink.output-directory" to "target/jlink-test-bootstrap",
            "quarkus.devservices.enabled" to "false",
        )
    }

    @Test
    fun firstPushFromTheLinkedImageReachesTheCredentialServer() {
        val staff = NativeItSupport.signIn("staff@demo-cinema.example")
        val poolId = "00000000-0000-0000-0000-000000000002"
        given().contentType(ContentType.JSON)
            .body(mapOf("poolId" to poolId, "token" to "jlink-integration-test"))
            .post("/push/subscribe").then().statusCode(200)

        given().cookies(staff).contentType(ContentType.JSON)
            .body(mapOf("poolId" to poolId, "message" to "Linked image integration test"))
            .post("/push/test-send").then()
            .statusCode(200)
            .body("$", hasSize<Any>(1))
            .body("[0].error", containsString(JlinkRuntimeTestResource.OAUTH_REJECTION))
    }

    @Test
    fun holdingSeatsCreatesAnOrderWithTheManagedExecutorAvailable() {
        val customer = NativeItSupport.signIn("customer@demo-cinema.example")
        val pool = "00000000-0000-0000-0000-000000000002"
        val showing = "00000000-0000-0000-0000-000000000003"
        val seatMap = "/halls/$pool/showings/$showing"
        val fragment = given().get("$seatMap/fragment").then().statusCode(200).extract().asString()
        val seats = Regex("""name="seatIds" value="([0-9a-f-]{36})"""")
            .findAll(fragment).take(2).map { it.groupValues[1] }.toList()
        check(seats.size == 2) { "The seeded showing must have two available adjacent seats" }

        given().cookies(customer).contentType(ContentType.URLENC)
            .formParam("seatIds", seats)
            .formParam("customerName", "Linked Runtime Test")
            .formParam("customerPhone", "081234567890")
            .formParam("ageAttested", "true")
            .post("$seatMap/hold").then().statusCode(200)
            .header("HX-Redirect", startsWith("/orders/"))
    }

    @Test
    fun aRateLimitReturnsImmediatelyWithoutASecondModelRequest() {
        val customer = NativeItSupport.signIn("customer@demo-cinema.example")
        given().cookies(customer).contentType(ContentType.URLENC)
            .formParam("thread", UUID.randomUUID().toString())
            .formParam("message", "rate-limit-test")
            .post("/chat").then().statusCode(200)
            .body(containsString("The assistant is not available"))
    }

    @Test
    fun chatReturnsAnAnswerFromTheConfiguredHttpProvider() {
        val customer = NativeItSupport.signIn("customer@demo-cinema.example")
        given().cookies(customer).contentType(ContentType.URLENC)
            .formParam("thread", UUID.randomUUID().toString())
            .formParam("message", "Say hello")
            .post("/chat").then().statusCode(200)
            .body(containsString(JlinkRuntimeTestResource.CHAT_ANSWER))
    }
}
