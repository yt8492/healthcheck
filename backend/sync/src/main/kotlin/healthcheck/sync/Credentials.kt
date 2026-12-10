package healthcheck.sync

import com.google.api.client.http.HttpResponseException
import com.google.auth.oauth2.UserCredentials
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient
import com.sun.net.httpserver.HttpServer
import healthcheck.SyncErrorCode
import healthcheck.iso
import healthcheck.nowMillis
import healthcheck.storage.SyncFailure
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val SCOPE = "https://www.googleapis.com/auth/googlehealth."

@Serializable
private class ClientConfig(@SerialName("client_id") val id: String, @SerialName("client_secret") val secret: String)

@Serializable
private class WebConfig(val web: ClientConfig)

@Serializable
private class Tokens(
    @SerialName("client_id") val id: String,
    @SerialName("client_secret") val secret: String,
    @SerialName("refresh_token") val refresh: String,
    val scope: String? = null,
    val connectedAt: String? = null,
)

@Serializable
private class Grant(
    @SerialName("refresh_token") val refresh: String,
    @SerialName("access_token") val access: String,
    val scope: String,
)

private fun tokenFile() = Path.of(System.getenv("GOOGLE_HEALTH_TOKEN_FILE") ?: ".local/google-health-tokens.json")

internal fun loadTokenProvider(): () -> String {
    val secret = System.getenv("GOOGLE_HEALTH_CREDENTIAL_SECRET")
    val tokens = try {
        val json = if (secret.isNullOrBlank()) Files.readString(tokenFile()) else {
            SecretManagerServiceClient.create().use { it.accessSecretVersion(secret).payload.data.toStringUtf8() }
        }
        upstreamJson.decodeFromString<Tokens>(json).also {
            require(it.id.isNotBlank() && it.secret.isNotBlank() && it.refresh.isNotBlank())
        }
    } catch (_: Exception) {
        throw SyncFailure(SyncErrorCode.REAUTH_REQUIRED)
    }
    val credentials = UserCredentials.newBuilder().setClientId(tokens.id).setClientSecret(tokens.secret)
        .setRefreshToken(tokens.refresh).build()
    return {
        try {
            credentials.refreshIfExpired()
            credentials.accessToken?.tokenValue ?: throw SyncFailure(SyncErrorCode.REAUTH_REQUIRED)
        } catch (e: java.io.IOException) {
            val status = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<HttpResponseException>().firstOrNull()?.statusCode
            throw SyncFailure(if (status == 400 || status == 401) SyncErrorCode.REAUTH_REQUIRED else SyncErrorCode.UPSTREAM_UNAVAILABLE)
        }
    }
}

internal fun savePrivateFile(target: Path, json: String) {
    val directory = target.toAbsolutePath().parent
    Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    val temp = Files.createTempFile(directory, ".oauth-", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    try {
        Files.writeString(temp, json + "\n")
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal fun validState(received: String?, expected: String): Boolean =
    received != null && MessageDigest.isEqual(received.toByteArray(), expected.toByteArray())

internal suspend fun connect(http: HttpClient, path: String?, sleep: Boolean, activity: Boolean) {
    val redirect = URI.create(System.getenv("GOOGLE_OAUTH_REDIRECT_URI") ?: "http://127.0.0.1:8787/oauth/callback")
    require(redirect.scheme == "http" && redirect.host == "127.0.0.1" && redirect.port in 1..65535 &&
        redirect.userInfo == null && redirect.query == null && redirect.fragment == null && redirect.path.startsWith("/"))
    val file = Path.of(path ?: System.getenv("GOOGLE_OAUTH_CLIENT_FILE") ?: ".local/oauth-client.json")
    val config = upstreamJson.decodeFromString<WebConfig>(Files.readString(file)).web
    require(config.id.isNotBlank() && config.secret.isNotBlank())
    val scopes = buildList {
        add(SCOPE + "health_metrics_and_measurements.readonly")
        if (sleep) add(SCOPE + "sleep.readonly")
        if (activity) add(SCOPE + "activity_and_fitness.readonly")
    }
    val random = SecureRandom()
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val state = encoder.encodeToString(ByteArray(32).also(random::nextBytes))
    val verifier = encoder.encodeToString(ByteArray(64).also(random::nextBytes))
    val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    val url = URLBuilder("https://accounts.google.com/o/oauth2/v2/auth").apply {
        parameters.append("client_id", config.id)
        parameters.append("redirect_uri", redirect.toString())
        parameters.append("response_type", "code")
        parameters.append("scope", scopes.joinToString(" "))
        parameters.append("access_type", "offline")
        parameters.append("prompt", "consent")
        parameters.append("state", state)
        parameters.append("code_challenge", challenge)
        parameters.append("code_challenge_method", "S256")
    }.buildString()

    val code = CompletableDeferred<String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", redirect.port), 0)
    server.createContext("/") { exchange ->
        exchange.use {
            val params = parseQueryString(it.requestURI.rawQuery.orEmpty())
            val valid = it.requestMethod == "GET" && it.requestURI.path == redirect.path &&
                validState(params.getAll("state")?.singleOrNull(), state)
            val auth = params.getAll("code")?.singleOrNull()?.takeIf(String::isNotBlank)
            val denied = params.contains("error")
            val success = valid && !denied && auth != null
            val body = (if (success) "応答を受け取りました。ターミナルで結果を確認してください。" else "連携を確認できませんでした。").toByteArray()
            it.responseHeaders.set("Cache-Control", "no-store")
            it.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            it.sendResponseHeaders(if (success) 200 else 400, body.size.toLong())
            it.responseBody.use { output -> output.write(body) }
            if (valid && denied) code.completeExceptionally(SyncFailure(SyncErrorCode.ACCESS_DENIED))
            if (success) code.complete(checkNotNull(auth))
        }
    }
    val authCode = try {
        server.start()
        val data = listOfNotNull("心拍", if (sleep) "睡眠の開始・終了、時間、段階、覚醒" else null,
            if (activity) "歩数、距離、総消費カロリー、アクティブゾーン時間" else null)
        println("${data.joinToString("、")}を90日保存し、APIと画面でインターネットに公開します。")
        println("閲覧者は公開記録を定期的に確認し、心拍数が設定値を下回ったときに自分の端末で通知を受け取れます。")
        println("紹介文、利用規約とプライバシーポリシーを確認し、この利用を含む保存・公開に同意する場合だけ本人のアカウントで許可してください。")
        println(url)
        withTimeout(600_000) { code.await() }
    } finally {
        server.stop(0)
    }
    val response = http.submitForm("https://oauth2.googleapis.com/token", parameters {
        append("client_id", config.id)
        append("client_secret", config.secret)
        append("code", authCode)
        append("code_verifier", verifier)
        append("redirect_uri", redirect.toString())
        append("grant_type", "authorization_code")
    })
    check(response.status.isSuccess())
    val grant = upstreamJson.decodeFromString<Grant>(response.bodyAsText())
    require(grant.refresh.isNotBlank() && grant.access.isNotBlank() && grant.scope.split(" ").containsAll(scopes))
    GoogleHealth(http, { grant.access }).verifyIdentity()
    savePrivateFile(tokenFile(), upstreamJson.encodeToString(Tokens(config.id, config.secret, grant.refresh, grant.scope, iso(nowMillis()))))
    println("本人連携を確認し、同期用の認証情報を権限0600で保存しました。")
}
