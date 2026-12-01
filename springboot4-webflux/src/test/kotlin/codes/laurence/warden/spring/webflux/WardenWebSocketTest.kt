package codes.laurence.warden.spring.webflux

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import codes.laurence.warden.Access
import codes.laurence.warden.AccessRequest
import codes.laurence.warden.AccessRequestBatch
import codes.laurence.warden.AccessResponse
import codes.laurence.warden.decision.DecisionPoint
import codes.laurence.warden.spring.EnforcementPointSpring
import codes.laurence.warden.spring.Unwarded
import codes.laurence.warden.spring.WardenNotAuthorizedAdvice
import codes.laurence.warden.spring.WardenRoute
import codes.laurence.warden.spring.WardenRouteBehaviour
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.web.reactive.config.EnableWebFlux
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping
import org.springframework.web.reactive.socket.WebSocketHandler
import org.springframework.web.reactive.socket.WebSocketSession
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Mono
import reactor.netty.DisposableServer
import reactor.netty.http.server.HttpServer

private val decisionPoint =
    object : DecisionPoint {
      override suspend fun checkAuthorized(request: AccessRequest): AccessResponse =
          when (request.subject["access"]) {
            "granted" -> AccessResponse(Access.Granted(), request)
            else -> AccessResponse(Access.Denied(), request)
          }

      override suspend fun checkAuthorizedBatch(request: AccessRequestBatch): List<AccessResponse> =
          request.resources.map { checkAuthorized(AccessRequest(subject = request.subject)) }
    }

private val enforcementPoint = EnforcementPointSpring(decisionPoint)

private fun granted() = AccessRequest(subject = mapOf("access" to "granted"))

private fun denied() = AccessRequest(subject = mapOf("access" to "denied"))

/** Set when a handler is given a session, which a refusal must prevent. */
private val connected = AtomicBoolean(false)

private val greeting = WebSocketHandler { session ->
  connected.set(true)
  session.send(Mono.just(session.textMessage("You should see me")))
}

@Unwarded
private class UnwardedHandler : WebSocketHandler {
  override fun handle(session: WebSocketSession): Mono<Void> = greeting.handle(session)
}

@Configuration(proxyBeanMethods = false)
@EnableWebFlux
private class WebSocketRoutes {

  @Bean
  fun wardenWebFilter() =
      WardenWebFilter(listOf(WardenRoute("/ws/IgnoredInConfig", WardenRouteBehaviour.IGNORE)))

  /** A status of its own, to tell a denial from the filter's refusal. */
  @Bean
  fun notAuthorizedAdvice() = WardenNotAuthorizedAdvice {
    ResponseEntity.status(HttpStatus.I_AM_A_TEAPOT).build<Any>()
  }

  @Bean
  fun webSocketMapping() =
      SimpleUrlHandlerMapping(
          mapOf(
              "/ws/NotEnforced" to greeting,
              "/ws/IgnoredInConfig" to greeting,
              "/ws/IgnoredByAnnotation" to UnwardedHandler(),
              "/ws/IgnoredBeforeHandshake" to
                  wardedWebSocketHandler({ exchange -> exchange.unwarded() }, greeting),
              "/ws/Granted" to
                  wardedWebSocketHandler(
                      { enforcementPoint.enforceAuthorization(granted()) }, greeting),
              "/ws/GrantedOffThread" to
                  wardedWebSocketHandler(
                      {
                        withContext(Dispatchers.IO) {
                          enforcementPoint.enforceAuthorization(granted())
                        }
                      },
                      greeting),
              "/ws/Denied" to
                  wardedWebSocketHandler(
                      { enforcementPoint.enforceAuthorization(denied()) }, greeting),
          ),
          -1)
}

/** What the auto-configuration adds, and an application without it lacks. */
@Configuration(proxyBeanMethods = false)
private class WardenWebSockets {
  companion object {
    @Bean @JvmStatic fun postProcessor() = WardenWebSocketHandlerAdapterPostProcessor()
  }
}

@Configuration(proxyBeanMethods = false)
@Import(WebSocketRoutes::class, WardenWebSockets::class)
private class WardedApplication

/** Runs against Reactor Netty, since a handshake only happens on a real server. */
class WardenWebSocketTest {

  private val contexts = mutableListOf<AnnotationConfigApplicationContext>()
  private val servers = mutableListOf<DisposableServer>()

  private fun serve(configuration: Class<*>): DisposableServer {
    val context = AnnotationConfigApplicationContext(configuration).also { contexts.add(it) }
    val handler = WebHttpHandlerBuilder.applicationContext(context).build()
    return HttpServer.create().port(0).handle(ReactorHttpHandlerAdapter(handler)).bindNow().also {
      servers.add(it)
    }
  }

  private val server by lazy { serve(WardedApplication::class.java) }

  @AfterTest
  fun shutdown() {
    servers.forEach { it.disposeNow() }
    contexts.forEach { it.close() }
    connected.set(false)
  }

  private class Outcome(val refusedWith: Int?, val messages: List<String>)

  private fun connect(path: String, to: DisposableServer = server): Outcome {
    val messages = CopyOnWriteArrayList<String>()
    return try {
      ReactorNettyWebSocketClient()
          .execute(URI("ws://localhost:${to.port()}$path")) { session ->
            session.receive().take(1).doOnNext { messages.add(it.payloadAsText) }.then()
          }
          .block(Duration.ofSeconds(10))
      Outcome(null, messages)
    } catch (e: WebSocketClientHandshakeException) {
      Outcome(e.response().status().code(), messages)
    }
  }

  private fun assertConnected(outcome: Outcome) {
    assertThat(outcome.refusedWith).isEqualTo(null)
    assertThat(outcome.messages).containsExactly("You should see me")
  }

  @Test
  fun `handshake - enforcement point not called - 403 and the handler never runs`() {
    val outcome = connect("/ws/NotEnforced")
    assertThat(outcome.refusedWith).isEqualTo(403)
    assertThat(connected.get()).isFalse()
  }

  @Test
  fun `handshake - enforcement point not called - ignored in config`() {
    assertConnected(connect("/ws/IgnoredInConfig"))
    // Check that ignoring once does not effect other requests
    assertThat(connect("/ws/NotEnforced").refusedWith).isEqualTo(403)
  }

  @Test
  fun `handshake - enforcement point not called - handler class is Unwarded`() {
    assertConnected(connect("/ws/IgnoredByAnnotation"))
  }

  @Test
  fun `handshake - enforcement point not called - unwarded before the handshake`() {
    assertConnected(connect("/ws/IgnoredBeforeHandshake"))
  }

  @Test
  fun `handshake - enforcement point called before the handshake - granted`() {
    assertConnected(connect("/ws/Granted"))
  }

  @Test
  fun `handshake - enforcement point called on another dispatcher - granted`() {
    assertConnected(connect("/ws/GrantedOffThread"))
  }

  @Test
  fun `handshake - enforcement point called - denied - answered by the advice`() {
    val outcome = connect("/ws/Denied")
    assertThat(outcome.refusedWith).isEqualTo(418)
    assertThat(connected.get()).isFalse()
  }

  @Test
  fun `handshake - no WardenWebSocketService - the filter still refuses what nobody authorized`() {
    val unwrapped = serve(WebSocketRoutes::class.java)

    assertThat(connect("/ws/NotEnforced", unwrapped).refusedWith).isEqualTo(403)
    assertThat(connect("/ws/Granted", unwrapped).refusedWith).isEqualTo(403)
    assertThat(connected.get()).isFalse()
    assertConnected(connect("/ws/IgnoredInConfig", unwrapped))
  }
}
