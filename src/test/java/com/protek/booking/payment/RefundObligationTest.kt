package com.protek.booking.payment

import com.protek.booking.db.Db
import com.protek.booking.domain.Payment
import com.protek.booking.domain.Reservation
import com.protek.booking.domain.ReservationGroup
import com.protek.booking.domain.Tenant
import com.protek.booking.repository.PaymentRepository
import com.protek.booking.repository.ReservationRepository
import com.protek.booking.service.BookingService
import com.protek.booking.service.CurrentTenant
import com.protek.booking.support.TestFixture
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.SecurityAttribute
import io.quarkus.test.security.TestSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.*

/**
 * The refund obligation: cancelling a booking that was actually paid for must record what is owed back.
 *
 * Before the refund obligation this was a silent hole rather than a visible one. `cancelReservation`
 * updated `reservation` and notified watchers and never looked at `payment`, so a
 * settled booking could be cancelled leaving a `paid` payment attached to a
 * `cancelled` reservation and nothing, anywhere, recording that the customer was owed
 * money. Every test passed, because no test asked.
 *
 * The property under test is deliberately "a debt is recorded", not "a refund happened" —
 * there is still no refund call to Midtrans, and `status = 'refunded'`
 * would claim money moved that has not.
 */
@QuarkusTest
class RefundObligationTest {

    companion object {
        private val SEAT_PRICE = BigDecimal("50000")
    }

    @Inject
    lateinit var db: Db

    @Inject
    lateinit var fixture: TestFixture

    @Inject
    lateinit var currentTenant: CurrentTenant

    @Inject
    lateinit var bookingService: BookingService

    @Inject
    lateinit var paymentService: PaymentService

    @Inject
    lateinit var paymentRepo: PaymentRepository

    @Inject
    lateinit var reservationRepo: ReservationRepository

    @Inject
    lateinit var catalogService: com.protek.booking.service.CatalogService

    @BeforeEach
    fun installStub() {
        // Same reasoning as PaymentFlowTest: the configured key is the "__unset__" sentinel in
        // tests, so a concrete one is installed to keep the charge path genuinely active.
        QuarkusMock.installMockForType(
            StubMidtransGateway("test-server-key"),
            MidtransGateway::class.java
        )
        QuarkusMock.installMockForType(
            TestSignatureVerifier("test-server-key"),
            MidtransSignatureVerifier::class.java
        )
    }

    private data class Booked(val tenant: Tenant, val group: ReservationGroup, val reservations: List<Reservation>)

    private fun book(rowLabel: String, seatCount: Int): Booked {
        val tenant = currentTenant.get()
        val pool = fixture.pool(tenant)
        val unitIds = ArrayList<UUID?>()
        for (i in 1..seatCount) {
            unitIds.add(fixture.unit(tenant, pool, rowLabel + i, rowLabel, i).resourceUnitId)
        }
        val showing = fixture.session(tenant, pool, "on_sale")
        fixture.rateRule(tenant, pool, SEAT_PRICE)
        (val success, val group, val reservations, val failureReason) = bookingService.holdForCounterSale(
            pool.resourcePoolId, showing.resourcePoolSessionId, unitIds
        )
        assertTrue(success, "setup hold failed: " + failureReason)
        return Booked(tenant, group!!, reservations)
    }

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun staffCancellingAShowing_cancelsItsSeats_owesEveryPaidOne_andTellsTheBuyer() {
        // This used to set the status and nothing else.
        val stub = StubMidtransGateway("test-server-key")
        QuarkusMock.installMockForType(stub, MidtransGateway::class.java)
        val tenant = currentTenant.get()
        val pool = fixture.pool(tenant)
        val seats = (1..3).map { fixture.unit(tenant, pool, "SC$it", "SC", it).resourceUnitId!! }
        val showing = fixture.session(tenant, pool, "on_sale")
        fixture.rateRule(tenant, pool, SEAT_PRICE)
        val paidOrder = (bookingService.holdForCounterSale(
            pool.resourcePoolId, showing.resourcePoolSessionId,
            seats.subList(0, 2)
        ).group ?: return).reservationGroupId ?: return
        val cash = paymentService.settleCash(paidOrder).payment ?: return
        val unpaidOrder = (bookingService.holdForCounterSale(
            pool.resourcePoolId, showing.resourcePoolSessionId,
            seats.subList(2, 3)
        ).group ?: return).reservationGroupId ?: return
        val qr = paymentService.createQrisCharge(unpaidOrder, true).orElseThrow()

        catalogService.updateShowingStatus(showing.resourcePoolSessionId, "cancelled")

        val statuses = db.inTenantTransaction(tenant.tenantId) { c ->
            (reservationRepo.findByGroup(c, tenant.tenantId, paidOrder) +
                    reservationRepo.findByGroup(c, tenant.tenantId, unpaidOrder)).map { it.status }
        }
        assertEquals(listOf("cancelled", "cancelled", "cancelled"), statuses)
        (val status, val refundDueAmount1 = refundDueAmount, val refundReason1 = refundReason) = reload(tenant, cash)
        assertEquals(0, BigDecimal("100000").compareTo(refundDueAmount1), "both paid seats owed back")
        assertEquals(BookingService.SHOWING_CANCELLED, refundReason1)
        assertEquals(Payment.STATUS_PAID, status)
        assertFalse(reload(tenant, qr).hasOutstandingRefund(), "an unpaid charge owes nothing")
        // The open QR is withdrawn and cancelled at the gateway after commit.
        assertEquals(Payment.STATUS_FAILED, reload(tenant, qr).status, "the open QR is withdrawn")
        assertEquals(listOf(qr.qrisPartnerReferenceNo), stub.cancelled, "and cancelled at Midtrans")
        assertEquals(listOf(qr.qrisReferenceNo), stub.cancelledReferences, "with Midtrans's reference")
        assertEquals(
            listOf("its showing was cancelled"), stub.cancelledReasons,
            "naming the cancelled showing, not the cash payment this reason used to claim"
        )

        assertFalse(
            bookingService.holdForCounterSale(
                pool.resourcePoolId, showing.resourcePoolSessionId,
                seats.subList(0, 1)
            ).success, "a cancelled showing takes no hold"
        )

        // The buyer pays it anyway, before Midtrans processed the cancel: no seat to confirm, so it
        // is all owed, and named as seats gone rather than as an expiry.
        (val orderId, val transactionId, val transactionStatus, val fraudStatus, val statusCode, val grossAmount, val signatureKey) = stub.settle(qr.qrisPartnerReferenceNo)
        assertTrue(
            paymentService.applyNotification(
                MidtransNotification(
                    orderId, transactionId,
                    transactionStatus, fraudStatus, statusCode, grossAmount, signatureKey,
                    "qris", "{}"
                )
            )
        )
        (val refundDueAmount, val refundReason) = reload(tenant, qr)
        assertEquals(0, SEAT_PRICE.compareTo(refundDueAmount))
        assertEquals(PaymentService.REFUND_SEATS_GONE, refundReason)

        io.restassured.RestAssured.given().`when`().get("/orders/$paidOrder/fragment")
            .then().statusCode(200)
            .body(org.hamcrest.Matchers.containsString("Showing cancelled"))
            .body(org.hamcrest.Matchers.containsString("is owed back to you"))
            .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("hx-trigger")))
        io.restassured.RestAssured.given().`when`().get("/orders/$unpaidOrder/fragment")
            .then().statusCode(200)
            .body(org.hamcrest.Matchers.containsString("Showing cancelled"))
            .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Pay now with QRIS")))
    }

    private fun reload(tenant: Tenant, payment: Payment): Payment =
        db.inTenantTransaction(tenant.tenantId) { c ->
            paymentRepo.findById(c, tenant.tenantId, payment.paymentId)
        }.orElseThrow()

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun cancellingAPaidSeat_recordsWhatIsOwedBack_withoutClaimingItWasRefunded() {
        (val tenant, val group, val reservations) = book("R", 1)
        val payment = paymentService.settleCash(group.reservationGroupId ?: return).payment ?: return
        assertEquals(Payment.STATUS_PAID, payment.status)
        assertFalse(payment.hasOutstandingRefund(), "nothing owed before the cancellation")

        assertTrue(
            bookingService.cancelReservation(
                reservations[0].reservationId, "tenant_staff", "customer changed plans"
            )
        )

        val after = reload(tenant, payment)
        assertTrue(after.hasOutstandingRefund(), "a paid, cancelled booking must owe money back")
        assertEquals(0, SEAT_PRICE.compareTo(after.refundDueAmount))
        assertNotNull(after.refundDueAt, "the debt must be stamped, or it is invisible again")
        assertEquals("customer changed plans", after.refundReason)

        // The money has NOT moved. Claiming otherwise is the failure mode the refund obligation exists to avoid.
        assertEquals(
            Payment.STATUS_PAID, after.status,
            "status must stay 'paid' — nothing in this codebase refunds anything yet"
        )
        assertTrue(
            after.isTerminal(),
            "an outstanding refund must not make a settled charge re-settleable"
        )
    }

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun cancellingOneSeatOfAPaidGroup_owesThatSeat_notTheWholeBooking() {
        (val tenant, val group, val reservations) = book("S", 3)
        val payment = paymentService.settleCash(group.reservationGroupId ?: return).payment ?: return
        assertEquals(0, SEAT_PRICE.multiply(BigDecimal("3")).compareTo(payment.amount))

        bookingService.cancelReservation(
            reservations[0].reservationId, "tenant_staff", "seat 1 released"
        )

        assertEquals(
            0, SEAT_PRICE.compareTo(reload(tenant, payment).refundDueAmount),
            "one cancelled seat owes one seat's price, not the group total"
        )

        // Accumulates: seats are cancelled one at a time, so the debt has to add up rather than
        // overwrite. Getting this wrong would under-refund a customer who cancels twice.
        bookingService.cancelReservation(
            reservations[1].reservationId, "tenant_staff", "seat 2 released"
        )

        (val refundDueAmount, val refundReason) = reload(tenant, payment)
        assertEquals(0, SEAT_PRICE.multiply(BigDecimal("2")).compareTo(refundDueAmount))
        assertEquals(
            "seat 1 released", refundReason,
            "the reason records why the debt first arose, not the most recent cancellation"
        )
    }

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun cancellingAnUnsettledCharge_owesNothing() {
        (val tenant, val group, val reservations) = book("T", 1)
        val payment = paymentService.createQrisCharge(
            group.reservationGroupId ?: return, false
        ).orElseThrow()
        assertEquals(Payment.STATUS_PENDING, payment.status)

        bookingService.cancelReservation(
            reservations[0].reservationId, "tenant_staff", "abandoned"
        )

        val after = reload(tenant, payment)
        assertFalse(
            after.hasOutstandingRefund(),
            "a charge that was never settled took no money, so it owes none back"
        )
        assertEquals(0, BigDecimal.ZERO.compareTo(after.refundDueAmount))
        assertNull(after.refundDueAt)
    }

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun outstandingRefunds_areFindable_soAHumanCanActOnThem() {
        (val tenant, val group, val reservations) = book("U", 1)
        val payment = paymentService.settleCash(group.reservationGroupId ?: return).payment ?: return
        bookingService.cancelReservation(
            reservations[0].reservationId, "tenant_staff", "no-show"
        )

        // Recording the debt is only half the fix; a debt nobody can list is still invisible.
        val due = db.inTenantTransaction(tenant.tenantId) { c ->
            paymentRepo.findRefundsDue(c, tenant.tenantId, 100)
        }
        assertTrue(
            due.stream().anyMatch { p -> p.paymentId == payment.paymentId },
            "a cancelled, paid booking must show up in the outstanding-refunds query"
        )
    }

    @Test
    @TestSecurity(
        user = "staff@demo-cinema.example", roles = ["tenant_staff"],
        attributes = [SecurityAttribute(key = "email", value = "staff@demo-cinema.example")]
    )
    fun theCancellationItselfStillHappens() {
        (val tenant, val group, val reservations) = book("V", 1)
        paymentService.settleCash(group.reservationGroupId ?: return)

        bookingService.cancelReservation(
            reservations[0].reservationId, "tenant_staff", "released"
        )

        // The refund bookkeeping must not have swallowed the cancellation — the seat going back
        // on sale is the part customers see, and the seat-freed push sends it to watchers.
        assertEquals("cancelled", db.inTenantTransaction(tenant.tenantId) { c ->
            reservationRepo.findById(
                c, tenant.tenantId,
                reservations[0].reservationId
            )
        }.orElseThrow().status)
    }
}
