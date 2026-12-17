package com.itangcent.easyapi.core.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URI
import java.util.Collections

/**
 * Tests for the [AiProvider.AIMLAPI] entry.
 *
 * Checks the preset itself (exact host, OpenAI-compatible, key required) and
 * that a chat built by [AIServiceFactory] for this provider sends the key only
 * to the configured base URL, never to another host it is redirected to.
 *
 * Plain JUnit 4; local [HttpServer]s stand in for the remote API.
 */
class AimlApiProviderTest {

    private data class Seen(val path: String, val authorization: String?)

    private val servers = mutableListOf<HttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
    }

    @Test
    fun presetPointsAtExactAimlApiHost() {
        val provider = AiProvider.AIMLAPI
        val uri = URI(provider.defaultBaseUrl!!)
        assertEquals("https", uri.scheme)
        assertEquals("api.aimlapi.com", uri.host)
        assertEquals("/v1", uri.path)
        assertEquals("AI/ML API", provider.displayName)
        assertEquals("openai/gpt-5.4-mini", provider.defaultModel)
        assertTrue(provider.requiresApiKey)
        assertTrue(provider.openAiCompatible)
    }

    @Test
    fun presetIsResolvedByPersistedName() {
        // AiSettings persists the enum name, so the name is part of the contract.
        assertEquals(AiProvider.AIMLAPI, AiProvider.valueOf("AIMLAPI"))
    }

    @Test
    fun chatSendsBearerKeyToConfiguredBaseUrl() = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<Seen>())
        val api = startServer { exchange ->
            seen += Seen(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"))
            respondJson(exchange, CHAT_COMPLETION)
        }

        val response = AIServiceFactory.create(config(api.baseUrl())).chat(
            AiChatRequest(messages = listOf(AiMessage.User("ping")), tools = emptyList(), maxTokens = 8)
        )

        assertEquals("pong", (response.message as AiMessage.Assistant).content)
        assertEquals(listOf(Seen("/v1/chat/completions", "Bearer test-key")), seen.toList())
    }

    @Test
    fun keyIsNotForwardedToRedirectTarget() = runBlocking {
        val foreign = Collections.synchronizedList(mutableListOf<Seen>())
        val other = startServer { exchange ->
            foreign += Seen(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"))
            respondJson(exchange, CHAT_COMPLETION)
        }
        // "localhost" vs "127.0.0.1" on another port: a different origin.
        val otherUrl = "http://localhost:${other.address.port}/v1/chat/completions"
        val origin = Collections.synchronizedList(mutableListOf<Seen>())
        val api = startServer { exchange ->
            origin += Seen(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"))
            exchange.responseHeaders.add("Location", otherUrl)
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }

        runCatching {
            AIServiceFactory.create(config(api.baseUrl())).chat(
                AiChatRequest(messages = listOf(AiMessage.User("ping")), tools = emptyList(), maxTokens = 8)
            )
        }

        // The client may retry the failed call; every attempt goes to the configured host.
        assertTrue("configured host was not called", origin.isNotEmpty())
        origin.forEach { assertEquals(Seen("/v1/chat/completions", "Bearer test-key"), it) }
        foreign.forEach { assertNull("key leaked to redirect target", it.authorization) }
    }

    private fun config(baseUrl: String) = AiRuntimeConfig(
        provider = AiProvider.AIMLAPI,
        baseUrl = baseUrl,
        apiKey = "test-key",
        model = AiProvider.AIMLAPI.defaultModel!!,
        requestTimeoutSec = 10,
        maxRequests = 8
    )

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                exchange.requestBody.readAllBytes()
                handler(exchange)
            } catch (e: Exception) {
                fail("handler failed: $e")
            }
        }
        server.start()
        servers += server
        return server
    }

    private fun HttpServer.baseUrl() = "http://127.0.0.1:${address.port}/v1"

    private fun respondJson(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        private val CHAT_COMPLETION = """
            {"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"openai/gpt-5.4-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
        """.trimIndent()
    }
}
