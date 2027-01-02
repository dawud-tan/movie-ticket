package com.protek.booking.web.customer

import com.protek.booking.domain.ResourcePoolSession
import com.protek.booking.domain.SeatMapEntry
import com.protek.booking.i18n.Language
import com.protek.booking.web.SeatMapSupport
import io.quarkus.qute.RawString
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat
import java.util.UUID

/** Every request reads live seats under RLS first. Only identical public grid markup is reusable. */
internal class SeatGrid(private val showing: ResourcePoolSession, seats: List<SeatMapEntry>, language: Language) {
    val rows = SeatMapSupport.groupByRow(seats)
    val version: String

    init {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(16)
        fun id(value: UUID?) {
            val uuid = requireNotNull(value)
            digest.update(buffer.clear().putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array())
        }
        fun field(text: String?) {
            if (text != null) digest.update(text.toByteArray())
            digest.update(0.toByte()) // PostgreSQL text cannot contain NUL.
        }
        id(showing.tenantId)
        id(showing.resourcePoolId)
        id(showing.resourcePoolSessionId)
        field(language.tag())
        for (row in rows) {
            val entries = row.seats.orEmpty()
            digest.update(buffer.clear().putInt(entries.size).array(), 0, 4)
            field(row.rowLabel)
            for (seat in entries) {
                id(seat.resourceUnitId)
                field(seat.label)
                field(seat.seatStatus)
                digest.update(if (seat.accessible) 1.toByte() else 0.toByte())
            }
        }
        version = HexFormat.of().formatHex(digest.digest())
    }

    fun render(ticked: Set<UUID> = emptySet()): RawString {
        // A proposal belongs to one visitor. Qute still escapes all labels on a miss.
        if (ticked.isEmpty()) grids[version]?.let { return it }
        val html = SeatMapResource.Templates.seatGrid(showing, rows, ticked, version).render()
        val result = RawString(html)
        if (ticked.isEmpty() && html.length <= 128 * 1024) grids[version] = result
        return result
    }

    private companion object {
        // Bound both the entry count and the size. Never hold the map lock during rendering.
        val grids = Collections.synchronizedMap(object : LinkedHashMap<String, RawString>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RawString>) = size > 32
        })
    }
}
