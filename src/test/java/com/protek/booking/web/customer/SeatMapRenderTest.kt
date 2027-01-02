package com.protek.booking.web.customer

import com.protek.booking.domain.ResourcePool
import com.protek.booking.domain.ResourcePoolSession
import com.protek.booking.domain.Tenant
import com.protek.booking.repository.ResourcePoolRepository
import com.protek.booking.service.CatalogService
import com.protek.booking.service.CurrentTenant
import com.protek.booking.support.TestFixture
import io.agroal.api.AgroalDataSource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.util.*

/**
 * What one seat-map render costs.
 *
 * The seat map is the only page this application polls, so its render is the one piece of
 * work whose cost is multiplied by every open tab: 0.33 requests a second each, forever, with
 * nobody pressing anything. It used to read itself four times over — the hall, the showing, the
 * map, the price — each through its own `CatalogService` method and therefore each in its
 * own transaction, paying an RLS `set_config` and a `COMMIT` for one query.
 *
 * **Why a connection count and not a stopwatch.** This change is worth doing "for clarity,
 * not speed": with the database on a Unix socket beside the app,
 * three saved transactions are microseconds, and a latency assertion would be a flake generator
 * measuring the machine rather than the code. The number of connections a render takes is the
 * thing that actually changed, it is exact, and it is what a later refactor would silently undo
 * — a reader who "tidies" the combined read back into four service calls gets four here.
 *
 * The counters come from Agroal, enabled by [PoolMetricsTestProfile]. Each
 * `Db.inTransaction` does exactly one `dataSource.getConnection()`, so an acquire
 * is a transaction.
 */
@QuarkusTest
@TestProfile(PoolMetricsTestProfile::class)
class SeatMapRenderTest {

    companion object {
        private val SEAT_PRICE = BigDecimal("50000")
    }

    @Inject
    lateinit var fixture: TestFixture

    @Inject
    lateinit var currentTenant: CurrentTenant

    @Inject
    lateinit var catalogService: CatalogService

    @Inject
    lateinit var dataSource: AgroalDataSource

    private data class Showing(val hall: ResourcePool, val session: ResourcePoolSession) {
        fun seatMapUrl(): String =
            "/halls/" + hall.resourcePoolId + "/showings/" + session.resourcePoolSessionId
    }

    /** A hall of three seats with a flat price, in the tenant whose catalogue this deployment
     * publishes — which is the tenant an anonymous request resolves to. */
    private fun showing(row: String): Showing {
        val tenant: Tenant = currentTenant.get()
        val hall: ResourcePool = fixture.pool(tenant)
        for (i in 1..3) {
            fixture.unit(tenant, hall, row + i, row, i)
        }
        fixture.rateRule(tenant, hall, SEAT_PRICE)
        return Showing(hall, fixture.session(tenant, hall, "on_sale"))
    }

    private fun acquired(): Long = dataSource.metrics.acquireCount()

    @Test
    fun aFullMapAndAGridPollShareOneLimitBeforeBorrowingConnections() {
        val showing = showing("B")
        val url = showing.seatMapUrl()
        var pollStatus = 0
        // Issue the poll while the page holds the test profile's only permit.
        QuarkusMock.installMockForType(object : ResourcePoolRepository() {
            override fun findById(c: Connection, tenantId: UUID?, resourcePoolId: UUID?): Optional<ResourcePool> {
                pollStatus = given().get("$url/grid").statusCode
                return Optional.of(showing.hall)
            }
        }, ResourcePoolRepository::class.java)

        val before = acquired()
        catalogService.getSeatMapPage(showing.hall.resourcePoolId, showing.session.resourcePoolSessionId)
        assertEquals(503, pollStatus)
        assertEquals(1L, acquired() - before)
        given().get("$url/grid").then().statusCode(200)
    }

    @Test
    fun aPoolTimeoutReturnsServiceUnavailableAndTheNextReadRecovers() {
        val url = "/api/app" + showing("T").seatMapUrl()
        dataSource.connection.use {
            dataSource.connection.use {
                given().get(url).then().statusCode(503).header("Cache-Control", "no-store")
            }
        }
        given().get(url).then().statusCode(200)
    }

    @Test
    fun onePollOfTheSeatMapTakesOneConnection_whereItUsedToTakeFour() {
        val showing = showing("M")

        // Warm-up, and a check on the instrument itself. The first request resolves the
        // configured tenant, which DefaultTenant then caches for the life of the application —
        // counting that lookup would make this assert 2 and read as the lever having failed.
        // The counter moving at all is also the only evidence that PoolMetricsTestProfile is in
        // effect: with metrics off Agroal reports a flat zero, and every assertion below would
        // pass against a render that took forty connections.
        val beforeWarmup = acquired()
        given().`when`().get(showing.seatMapUrl() + "/grid").then().statusCode(200)
        assertTrue(
            acquired() > beforeWarmup,
            "Agroal is not counting acquisitions — is PoolMetricsTestProfile applied? "
                    + "Without it this whole class asserts nothing."
        )

        val before = acquired()
        given().`when`().get(showing.seatMapUrl() + "/grid").then().statusCode(200)

        // 1L: the Java widened 1 to a long; a bare 1 would compare an Integer with a Long.
        assertEquals(
            1L, acquired() - before,
            "The poll should read the showing and live seats in one transaction"
        )
    }

    @Test
    fun automaticRefreshReturnsOnlyTheLocalizedGrid() {
        val showing = showing("G")
        val url = "/id" + showing.seatMapUrl() + "/grid"
        given().`when`().get(url).then().statusCode(200)
            .body(containsString("id=\"seat-grid\""))
            .body(containsString("hx-get=\"$url\""))
            .body(containsString("G1"))
            .body(not(containsString("seat-map-container")))
            .body(not(containsString("50.000")))
    }

    @Test
    fun aSharedGridNeverLeaksOrOverridesAVisitorsProposedSeats() {
        val showing = showing("Q")
        val url = showing.seatMapUrl()
        val seat = catalogService.getSeatMapPage(showing.hall.resourcePoolId, showing.session.resourcePoolSessionId)
            .seats.first().resourceUnitId
        val ticked = containsString("value=\"$seat\" checked")
        given().get(url).then().statusCode(200).body(not(ticked))
        given().queryParam("seats", seat).get(url).then().statusCode(200).body(ticked)
        given().get(url).then().statusCode(200).body(not(ticked))
    }

    @Test
    fun unchangedGridSkipsTheSwapButRelayoutAndLanguageChangesStillRefresh() {
        val showing = showing("P")
        val url = showing.seatMapUrl()
        val html = given().get("/id$url").then().statusCode(200).extract().asString()
        val version = Regex("""X-Grid-Version":"([0-9a-f]{64})"""").find(html)!!.groupValues[1]
        fun poll(path: String) = given().header("X-Grid-Version", version).get("$path/grid").then()
        poll("/id$url").statusCode(204).header("Cache-Control", "no-store")
        poll(url).statusCode(200)
        fixture.unit(currentTenant.get(), showing.hall, "P4", "P", 4)
        poll("/id$url").statusCode(200).body(containsString("P4"), not(containsString(version)))
    }

    @Test
    fun theCounterSeatPickerReadsTheSameFourThingsInOneTransactionToo() {
        (val hall1 = hall, val session) = showing("C")
        catalogService.getSeatMapPageForShowing(session.resourcePoolSessionId)

        val before = acquired()
        (val hall, val seats, val price) = catalogService.getSeatMapPageForShowing(session.resourcePoolSessionId)

        assertEquals(1L, acquired() - before, "The counter's seat picker renders from one transaction")
        // Asserted here rather than taken on trust: the counter path finds its hall THROUGH the
        // showing, so a wrong turn gives a picker for another hall's seats and staff sell a seat
        // in the wrong room.
        assertEquals(hall1.resourcePoolId, hall.resourcePoolId)
        assertEquals(3, seats.size)
        assertEquals(0, SEAT_PRICE.compareTo((price ?: return).amount ?: return))
    }

    @Test
    fun collapsingTheFourReadsLeftTheFragmentSayingWhatItAlwaysSaid() {
        val showing = showing("K")

        given().`when`().get(showing.seatMapUrl() + "/fragment")
            .then().statusCode(200)
            // Every seat, from the read that used to be its own getSeatMap() call...
            .body(containsString("K1")).body(containsString("K2")).body(containsString("K3"))
            // ...the price, which used to be its own getPriceDisplay() call...
            .body(containsString("Rp 50.000 per seat"))
            // ...and the hall and showing, which the poll URL is built out of, so losing
            // either would leave a fragment that renders once and then stops refreshing.
            .body(containsString(showing.seatMapUrl() + "/fragment"))
    }

    @Test
    fun aHallThatIsNotThereIsStillANotFound_notAnEmptySeatMap() {
        val showing = showing("N")

        given().`when`().get(
            "/halls/" + UUID.randomUUID() + "/showings/"
                    + showing.session.resourcePoolSessionId + "/fragment"
        )
            .then().statusCode(404)
    }

    @Test
    fun aShowingThatIsNotThereIsStillANotFound() {
        val showing = showing("P")

        given().`when`().get(
            "/halls/" + showing.hall.resourcePoolId + "/showings/"
                    + UUID.randomUUID() + "/fragment"
        )
            .then().statusCode(404)
    }

    @Test
    fun aGridCannotPairOneHallsSeatsWithAnotherHallsShowing() {
        val hall = showing("A").hall
        val showing = showing("B")
        given().`when`().get("/halls/${hall.resourcePoolId}/showings/${showing.session.resourcePoolSessionId}/grid")
            .then().statusCode(404)
    }
}
