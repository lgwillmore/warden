package codes.laurence.warden.spring.webflux

import codes.laurence.warden.spring.Unwarded
import codes.laurence.warden.spring.WardenCall
import codes.laurence.warden.spring.WardenCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.mono
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.web.reactive.socket.WebSocketHandler
import org.springframework.web.reactive.socket.WebSocketSession
import org.springframework.web.reactive.socket.server.WebSocketService
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * A [WebSocketHandler] that authorizes the handshake. A websocket handler runs once the connection
 * is upgraded, when a denial can no longer be an HTTP status, so the request is authorized in
 * [beforeHandshake] instead, as Ktor's `beforeEach` does.
 *
 * Behind a [WardenWebFilter] and a [WardenWebSocketService], a handshake is refused with a 403
 * unless [beforeHandshake] reached an `EnforcementPointSpring`, or the request was left open by
 * `@Unwarded` on the handler class, [unwarded] or the filter's route stack. A
 * `NotAuthorizedException` thrown here is answered like one thrown by a controller.
 */
interface WardedWebSocketHandler : WebSocketHandler {
  /** Runs before the upgrade, with the upgrade request. Enforce authorization here. */
  suspend fun beforeHandshake(exchange: ServerWebExchange)
}

/** Gives [handler] a [WardedWebSocketHandler.beforeHandshake], for handlers written as lambdas. */
fun wardedWebSocketHandler(
    beforeHandshake: suspend (ServerWebExchange) -> Unit,
    handler: WebSocketHandler,
): WardedWebSocketHandler =
    object : WardedWebSocketHandler {
      override suspend fun beforeHandshake(exchange: ServerWebExchange) = beforeHandshake(exchange)

      override fun getSubProtocols(): List<String> = handler.subProtocols

      override fun handle(session: WebSocketSession): Mono<Void> = handler.handle(session)
    }

/**
 * A [WebSocketService] that lets [delegate] upgrade a request only once it was authorized or
 * explicitly left open, and otherwise completes the response without upgrading, which the
 * [WardenWebFilter] turns into its 403. A request that did not pass through a [WardenWebFilter] is
 * handed to [delegate] untouched.
 *
 * The Spring Boot auto-configuration wraps the service of every `WebSocketHandlerAdapter` bean in
 * one. Without it the filter still refuses a handshake nobody authorized, but nothing runs
 * [WardedWebSocketHandler.beforeHandshake], so only handshakes left open get through.
 */
class WardenWebSocketService(val delegate: WebSocketService) : WebSocketService {

  override fun handleRequest(exchange: ServerWebExchange, handler: WebSocketHandler): Mono<Void> {
    val call =
        exchange.getAttribute<WardenCall>(WardenWebFilter.CALL_ATTRIBUTE)
            ?: return delegate.handleRequest(exchange, handler)
    if (AnnotatedElementUtils.hasAnnotation(handler.javaClass, Unwarded::class.java)) {
      call.ignored = true
    }
    val authorized: Mono<Void> =
        if (handler is WardedWebSocketHandler) {
          mono(Dispatchers.Unconfined + WardenCoroutineContext(call)) {
                handler.beforeHandshake(exchange)
              }
              .then()
        } else {
          Mono.empty()
        }
    return authorized.then(
        Mono.defer {
          if (call.enforced || call.ignored) {
            delegate.handleRequest(exchange, handler)
          } else {
            exchange.response.setComplete()
          }
        })
  }
}

/**
 * Wraps the [WebSocketService] of every [WebSocketHandlerAdapter] bean in a
 * [WardenWebSocketService], whether the adapter is the one WebFlux configures or the application's
 * own. The adapter is replaced by a plain [WebSocketHandlerAdapter] with the same order.
 */
class WardenWebSocketHandlerAdapterPostProcessor : BeanPostProcessor {
  override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
      if (bean is WebSocketHandlerAdapter && bean.webSocketService !is WardenWebSocketService) {
        WebSocketHandlerAdapter(WardenWebSocketService(bean.webSocketService)).apply {
          order = bean.order
        }
      } else {
        bean
      }
}
