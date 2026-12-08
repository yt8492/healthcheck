package healthcheck

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import healthcheck.resources.Res
import healthcheck.resources.noto_sans_jp
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import org.jetbrains.compose.resources.Font

// The dashboard and workers share one process-wide connection pool.
private val client by lazy {
    HttpClient(OkHttp) {
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }
}

fun androidHealthRepository(origin: String): HealthRepository = HttpHealthRepository(client, origin)

@Composable
fun AndroidHealthTheme(content: @Composable () -> Unit) {
    HealthTheme(FontFamily(Font(Res.font.noto_sans_jp)), content)
}
