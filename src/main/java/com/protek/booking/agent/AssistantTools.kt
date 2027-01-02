package com.protek.booking.agent

import com.protek.booking.agent.AssistantChat.Reply.Answer
import com.protek.booking.domain.SeatMapEntry
import com.protek.booking.i18n.Msg
import com.protek.booking.service.CalendarPricing
import com.protek.booking.service.CatalogService
import com.protek.booking.service.PurchaseCap
import com.protek.booking.web.TemplateExtensions
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs

data class Proposal(val hallId: UUID, val sessionId: UUID, val seatIds: List<UUID>, val labels: List<String>)

/** Public catalogue reads only. The seat map still owns review, the hold and age attestation. */
@ApplicationScoped
class AssistantTools {
    @Inject lateinit var catalog: CatalogService
    @Inject lateinit var pricing: CalendarPricing
    @Inject lateinit var cap: PurchaseCap

    fun answer(q: Search, msg: Msg): Answer {
        fun reply(text: String) = Answer(text, null)
        fun choices(lines: List<String>) = reply(if (lines.isEmpty()) msg.chatNoMatch()
            else lines.joinToString("\n", limit = 16, truncated = "…"))
        if (q.op == "cities") return choices(catalog.listCities().mapNotNull { it.city })
        val sites = catalog.listSites().filter { q.city.isBlank() || q.city.equals(it.city, true) }
            .matching(q.site) { it.name }
        if (q.op == "cinemas" || (q.site.isNotBlank() && sites.size != 1) ||
            (q.city.isNotBlank() && sites.isEmpty()) || (q.film.isBlank() && q.city.isNotBlank() && sites.size > 1))
            return choices(sites.map { listOfNotNull(it.name, it.city, it.address).joinToString(" · ") })

        val site = sites.singleOrNull()?.takeIf { q.site.isNotBlank() || q.city.isNotBlank() }
        val films = (if (site == null) catalog.listNowPlaying() else catalog.listFilmsAtSite(site.siteId))
            .matching(q.film) { it.title }
        if (q.film.isBlank() || films.size != 1 || q.op == "movies")
            return choices(films.map { listOfNotNull(it.title, it.classification).joinToString(" · ") })
        val film = films.single()
        if (q.op == "film") return reply(listOfNotNull(film.title, film.classification,
            film.durationMinutes?.let { msg.filmDuration(it) }, film.releaseDate?.let { msg.movieReleased(it) },
            film.synopsis).joinToString(" · "))

        val shows = catalog.listShowingsOfFilm(film.filmId).mapNotNull { s ->
            if (site != null && site.siteId != s.siteId || q.city.isNotBlank() && !q.city.equals(s.siteCity, true))
                return@mapNotNull null
            val zone = pricing.zoneFor(s.siteTimezone, s.hallTimezone, "hall ${s.resourcePoolId}")
            val at = s.startsAt?.atZone(zone) ?: return@mapNotNull null
            if (!q.matches(at)) return@mapNotNull null
            s to listOfNotNull(film.title, s.siteName, s.hallName, at.format(SHOW_TIME), film.classification)
                .joinToString(" · ")
        }
        if (q.op == "shows" || shows.isEmpty()) return choices(shows.map { it.second })
        if (shows.size != 1 || site == null || q.day.isBlank() || q.time.isBlank())
            return choices(listOf(msg.chatClarify()) + shows.map { it.second })

        val s = shows.single().first
        val hall = s.resourcePoolId ?: return reply(msg.chatNoMatch())
        val session = s.resourcePoolSessionId ?: return reply(msg.chatNoMatch())
        val page = catalog.getSeatMapPage(hall, session)
        // The schedule can change between public reads. Never carry a stale selection across it.
        val now = Instant.now()
        if (page.showing.status != "on_sale" || page.showing.filmId != film.filmId ||
            page.hall.siteId != site.siteId || page.showing.startsAt != s.startsAt ||
            page.showing.startsAt?.isAfter(now) != true || page.showing.salesCutoffAt?.isAfter(now) == false)
            return reply(msg.chatNoMatch())
        val summary = listOfNotNull(shows.single().second,
            page.price?.let { msg.seatPricePerSeat(TemplateExtensions.fmtMoney(it.amount)) },
            msg.chatFree(page.seats.count { it.seatStatus == "available" })).joinToString("\n")
        if (q.op == "availability") {
            val free = page.seats.filter { it.seatStatus == "available" }.mapNotNull { it.label }
            return reply(summary + "\n" + free.joinToString(limit = 80, truncated = "…"))
        }
        val count = q.seats.size.takeIf { it > 0 } ?: q.n
        if (cap.enforced() && count > cap.maxSeatsPerHold()) return reply(msg.seatCapPerBooking(cap.maxSeatsPerHold()))
        val chosen = select(page.seats, q, count) ?: return reply(summary + "\n" + msg.chatNoSeats())
        val labels = chosen.map { it.label!! }
        return Answer(summary + "\n" + msg.chatReview(labels.joinToString()),
            Proposal(hall, session, chosen.map { it.resourceUnitId!! }, labels))
    }

    private fun select(seats: List<SeatMapEntry>, q: Search, count: Int): List<SeatMapEntry>? {
        val byLabel = seats.groupBy { it.label?.uppercase() }
        fun free(s: SeatMapEntry) = s.seatStatus == "available" && s.resourceUnitId != null &&
            !s.label.isNullOrBlank() && byLabel[s.label?.uppercase()]?.size == 1
        if (q.seats.isNotEmpty()) {
            val labels = q.seats.map { it.trim().uppercase() }
            if (labels.distinct().size != count) return null
            return labels.map { label -> byLabel[label]?.singleOrNull()?.takeIf(::free) ?: return null }
        }
        // Keep occupied seats and gaps in the row while testing adjacency.
        val rows = seats.groupBy { it.groupKey }.values.toList()
        val target = when (q.row) {
            "front" -> 0
            "back" -> rows.lastIndex
            else -> rows.size / 2
        }
        for (i in rows.indices.sortedBy { abs(it - target) }) {
            val row = rows[i]
            if (q.row !in listOf("", "front", "middle", "back") && !q.row.equals(row.first().groupKey, true)) continue
            val start = (0..row.size - count).filter { first ->
                val seq = row[first].sequenceNo ?: return@filter false
                (0 until count).all { j ->
                    val seat = row[first + j]
                    seat.sequenceNo == seq + j && free(seat) && !seat.accessible
                }
            }.minByOrNull { abs(2 * it + count - row.size) }
            if (start != null) return row.subList(start, start + count)
        }
        return null
    }

    private fun Search.matches(at: ZonedDateTime): Boolean {
        val today = LocalDate.now(at.zone)
        val date = when (day) {
            "today" -> today.toString()
            "tomorrow" -> today.plusDays(1).toString()
            "+2" -> today.plusDays(2).toString()
            else -> day
        }
        if (date.isNotBlank() && date != at.toLocalDate().toString()) return false
        return when (time) {
            "" -> true
            "morning" -> at.hour < 12
            "afternoon" -> at.hour in 12..17
            "evening", "night" -> at.hour >= 18
            else -> time == at.toLocalTime().withSecond(0).withNano(0).toString()
        }
    }

    private fun <T> List<T>.matching(name: String, label: (T) -> String?): List<T> {
        if (name.isBlank()) return this
        val exact = filter { name.equals(label(it), true) }
        if (exact.isNotEmpty()) return exact
        val words = Regex("""(?i)\b${Regex.escape(name)}\b""")
        return filter { words.containsMatchIn(label(it).orEmpty()) }
    }

    companion object {
        private val SHOW_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm VV")
    }
}
