package dogwatch.core.server

import dogwatch.core.notifications.NotificationService
import dogwatch.core.sms.Keyset
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** App icon as PNG bytes by package name, or null if unknown. Implementations should cache. */
fun interface AppIcons {
    fun png(pkg: String): ByteArray?
}

private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")

/**
 * `GET /api/notifications?limit=&before=&pkg=`   history, newest first
 * `GET /api/notifications/apps`                  apps that posted notifications, for filtering
 * `GET /api/apps/{pkg}/icon.png`                 an app's icon
 */
fun Route.notificationRoutes(service: NotificationService?, icons: AppIcons?) {
    get("/notifications") {
        val s = service ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("no_notifications"))
        val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
        val pkg = call.request.queryParameters["pkg"]?.takeIf { it.isNotBlank() }
        val before = try {
            call.request.queryParameters["before"]?.let { Keyset.decode(it) }
        } catch (e: IllegalArgumentException) {
            return@get call.respond(HttpStatusCode.BadRequest, ApiError("bad_cursor"))
        }
        call.respond(s.list(limit, before, pkg))
    }

    get("/notifications/apps") {
        val s = service ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("no_notifications"))
        call.respond(s.apps())
    }

    get("/apps/{pkg}/icon.png") {
        val pkg = call.parameters["pkg"].orEmpty()
        if (!PACKAGE_NAME.matches(pkg)) return@get call.respond(HttpStatusCode.BadRequest, ApiError("bad_package"))
        val png = icons?.png(pkg) ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found"))
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondBytes(png, ContentType.Image.PNG)
    }
}
