package com.protek.booking.firebase

import com.protek.booking.support.FakeGoogleOidc
import com.protek.booking.support.ScratchPostgres
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Starts the packaged JVM with disposable data and local substitutes for external services. */
class JlinkRuntimeTestResource : QuarkusTestResourceLifecycleManager {
    companion object {
        const val OAUTH_REJECTION = "jlink-it-refuses-to-issue-an-access-token"
        const val CHAT_ANSWER = "Please specify the film"
    }

    private val oidc = FakeGoogleOidc()
    private var postgres: ScratchPostgres? = null
    private var oauth: HttpServer? = null
    private var application: Process? = null
    private var scratch: Path? = null

    override fun start(): Map<String, String> {
        try {
            val image = Path.of(System.getProperty("booking.test.jlink-image")).toAbsolutePath()
            val java = image.resolve("bin/java")
            require(Files.isExecutable(java)) { "Build the linked image first: $java" }
            val host = System.getProperty("quarkus.http.test-host")
            require(host == "127.0.0.1") { "The linked-image integration test requires a loopback host" }
            val port = Integer.getInteger("quarkus.http.test-port", 18081)
            ServerSocket(port, 1, InetAddress.getByName(host)).use { }

            val work = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "jlink-test-")
            scratch = work
            val log = Path.of("target/jlink-integration.log").toAbsolutePath()
            val database = ScratchPostgres.start().also { postgres = it }
            val properties = oidc.start().toMutableMap()
            val adc = credentials(work)
            properties += mapOf(
                "quarkus.http.host" to host,
                "quarkus.http.port" to port.toString(),
                "quarkus.log.file.enabled" to "false",
                "quarkus.scheduler.enabled" to "false",
                "quarkus.langchain4j.openai.api-key" to "jlink-it",
                "quarkus.langchain4j.openai.base-url" to "http://127.0.0.1:${oauth!!.address.port}/v1",
                "%prod.quarkus.datasource.jdbc.url" to database.jdbcUrl(),
                "%prod.quarkus.datasource.username" to "postgres",
                "%prod.quarkus.datasource.password" to "test",
                "%prod.quarkus.flyway.username" to "postgres",
                "%prod.quarkus.flyway.password" to "test",
            )
            val command = mutableListOf(java.toString(), "-XX:ActiveProcessorCount=2", "-Xmx512m")
            properties.forEach { (key, value) -> command.add("-D$key=$value") }
            command += listOf("-m", "io.quarkus.jlink.launcher/io.quarkus.jlink.launcher.AppMain")
            val process = ProcessBuilder(command).directory(image.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile())
            process.environment().clear()
            process.environment()["GOOGLE_APPLICATION_CREDENTIALS"] = adc.toString()
            application = process.start()
            awaitHttp(host, port, log)
            return emptyMap()
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    private fun credentials(work: Path): Path {
        val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { oauth = it }
        endpoint.createContext("/token") { exchange ->
            // A real SDK token exchange must reach this stub, which cannot authorize an FCM send.
            reply(exchange, 400, """{"error":"invalid_grant","error_description":"$OAUTH_REJECTION"}""")
        }
        val limited = java.util.concurrent.atomic.AtomicInteger()
        endpoint.createContext("/v1/chat/completions") { exchange ->
            val request = exchange.requestBody.readBytes().decodeToString().replace(" ", "")
            if (!request.contains("\"reasoning_effort\":\"none\"") || !request.contains("\"json_object\"") ||
                !request.contains("\"max_tokens\":80") || request.contains("\"tools\":")) {
                reply(exchange, 400, """{"error":{"message":"Unexpected chat parameters"}}""")
                return@createContext
            }
            // A retry would turn this into a success, hiding the extra model call from the customer.
            if (request.contains("rate-limit-test") && limited.incrementAndGet() == 1) {
                reply(exchange, 429, """{"error":{"message":"rate limited"}}""")
                return@createContext
            }
            reply(exchange, 200, """
                {"id":"jlink-it","object":"chat.completion","created":1,"model":"jlink-it",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"{\"op\":\"help\"}"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """.trimIndent())
        }
        endpoint.start()
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val key = Base64.getEncoder().encodeToString(generator.generateKeyPair().private.encoded)
        return Files.writeString(work.resolve("credentials.json"), """
            {
              "type":"service_account",
              "project_id":"jlink-it",
              "client_email":"jlink@example.invalid",
              "client_id":"100000000000000000001",
              "private_key_id":"jlink-it",
              "private_key":"-----BEGIN PRIVATE KEY-----\n$key\n-----END PRIVATE KEY-----\n",
              "token_uri":"http://127.0.0.1:${endpoint.address.port}/token"
            }
        """.trimIndent())
    }

    private fun reply(exchange: HttpExchange, status: Int, json: String) {
        exchange.requestBody.use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
        val body = json.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun awaitHttp(host: String, port: Int, log: Path) {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
        val request = HttpRequest.newBuilder(URI("http://$host:$port/push/config"))
            .timeout(Duration.ofSeconds(1)).build()
        val deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos()
        while (application?.isAlive == true && System.nanoTime() < deadline) {
            try {
                if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) return
            } catch (_: IOException) {
                // The process hasn't opened its HTTP listener yet.
            }
            Thread.sleep(200)
        }
        error("The linked image did not become ready. See $log")
    }

    override fun stop() {
        try {
            application?.let {
                it.destroy()
                if (!it.waitFor(5, TimeUnit.SECONDS)) {
                    it.destroyForcibly()
                    it.waitFor()
                }
            }
        } finally {
            oauth?.stop(0)
            oidc.stop()
            try {
                postgres?.close()
            } finally {
                scratch?.toFile()?.deleteRecursively()
            }
        }
    }
}
