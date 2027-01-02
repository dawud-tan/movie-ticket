// Read-path experiment only. Matches the canonical constructor and accessors used by JDBC and Qute.
// Do not ship this in place of the Kotlin data class, whose copy/default APIs differ.
package com.protek.booking.domain;

import java.time.Instant;
import java.util.UUID;

public value record SeatMapEntry(UUID resourceUnitId, String label, String groupKey, Integer sequenceNo,
                                 String seatStatus, UUID reservationId, Instant holdExpiresAt, boolean accessible) {}
