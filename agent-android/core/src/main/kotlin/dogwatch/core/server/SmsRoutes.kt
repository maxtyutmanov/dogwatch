package dogwatch.core.server

import dogwatch.core.sms.Keyset
import dogwatch.core.sms.SmsService
import dogwatch.core.sms.SmsUnavailableException
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get

/**
 * `GET /api/sms/threads?limit=&before=`                 conversations, newest first
 * `GET /api/sms/threads/{id}/messages?limit=&before=`   one conversation's messages, newest first
 *
 * `before` is the opaque `next` cursor from the previous page. Read-only by design (DESIGN.md §7).
 */
fun Route.smsRoutes(sms: SmsService?) {
    get("/sms/threads") {
        val service = sms ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("no_sms"))
        smsCall {
            call.respond(service.threads(limit(default = 30), cursor()))
        }
    }

    get("/sms/threads/{id}/messages") {
        val service = sms ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("no_sms"))
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("bad_thread"))
        smsCall {
            val page = service.messages(id, limit(default = 50), cursor())
            if (page.thread == null && page.messages.isEmpty()) call.respond(HttpStatusCode.NotFound, ApiError("not_found"))
            else call.respond(page)
        }
    }
}

private fun RoutingContext.limit(default: Int): Int =
    (call.request.queryParameters["limit"]?.toIntOrNull() ?: default).coerceIn(1, 200)

private fun RoutingContext.cursor(): Keyset? = call.request.queryParameters["before"]?.let { Keyset.decode(it) }

private suspend fun RoutingContext.smsCall(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: SmsUnavailableException) {
        call.respond(HttpStatusCode.ServiceUnavailable, ApiError(e.reason))
    } catch (e: IllegalArgumentException) {
        call.respond(HttpStatusCode.BadRequest, ApiError(e.message ?: "bad_request"))
    }
}
