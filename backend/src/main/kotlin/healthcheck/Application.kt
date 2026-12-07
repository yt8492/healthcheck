package healthcheck

import healthcheck.api.*
import healthcheck.storage.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import java.io.File

fun main(args: Array<String>) {
    if (args.isNotEmpty()) {
        if (!healthcheck.sync.runCli(args.toList())) kotlin.system.exitProcess(1)
        return
    }
    val host = System.getenv("HOST") ?: "0.0.0.0"
    val port = System.getenv("PORT")?.toInt() ?: 3001
    openDatabase().use { db ->
        embeddedServer(CIO, host = host, port = port) {
            dashboard(FirestoreStore(db), staticRoot = File("dist/web"))
        }.start(wait = true)
    }
}

internal fun Application.dashboard(source: ReadStore, clock: () -> Long = ::nowMillis, staticRoot: File? = null) {
    install(ContentNegotiation) { json(kotlinx.serialization.json.Json.Default) }
    install(Compression) { gzip() }
    install(StatusPages) {
        exception<InvalidQuery> { call, cause ->
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ApiError("invalid-query", cause.message!!)))
        }
        exception<Exception> { call, cause ->
            if (cause is CancellationException) throw cause
            if (cause is ClosedByteChannelException || call.response.isCommitted) return@exception
            // SDKの例外メッセージには認証情報や記録が含まれ得る。
            call.application.log.warn("API read failed ({})", cause.javaClass.simpleName)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.ServiceUnavailable,
                ErrorResponse(ApiError("storage-unavailable", "保存データを読み取れません。時間を置いて再試行してください。")))
        }
    }
    intercept(ApplicationCallPipeline.Setup) {
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
    }
    routing {
        healthRoutes(CachedStore(source, clock), clock)
        swaggerUI(path = "/api/docs", swaggerFile = "openapi.json")
        get("/api/openapi.json") {
            val spec = checkNotNull(environment.classLoader.getResourceAsStream("openapi.json"))
            call.respondBytes(spec.use { it.readBytes() }, ContentType.Application.Json)
        }
        if (staticRoot?.isDirectory == true) staticFiles("/", staticRoot)
    }
}
