package com.protek.booking.web

import com.protek.booking.db.ConnectionUnavailableException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.faulttolerance.exceptions.BulkheadException
import org.jboss.resteasy.reactive.server.ServerExceptionMapper

class OverloadMapper {
    @ServerExceptionMapper(BulkheadException::class, ConnectionUnavailableException::class)
    fun unavailable(): Response = Response.status(Response.Status.SERVICE_UNAVAILABLE)
        .header("Cache-Control", "no-store").build()
}
