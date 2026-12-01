package codes.laurence.warden.http4k

import codes.laurence.warden.enforce.NotAuthorizedException
import codes.laurence.warden.http4k.WardenFilter.Companion.NOT_ENFORCED_MESSAGE
import org.http4k.websocket.WsFilter
import org.http4k.websocket.WsHandler
import org.http4k.websocket.WsResponse
import org.http4k.websocket.WsStatus

/**
 * An http4k [WsFilter] that ensures every websocket handler behind it is protected by Warden, or
 * explicitly exempt from authorization. It is the websocket counterpart of [WardenFilter], and
 * needs `http4k-realtime-core`, which an application serving websockets already has.
 *
 * A [WsHandler] is a function from the upgrade request to a [WsResponse]. The filter requires an
 * [EnforcementPointHttp4k] to be invoked inside that function, before it returns the response whose
 * consumer will use the socket. If none was, and the request was not ignored inline or by
 * [routeStack], the socket is closed with [WsStatus.POLICY_VALIDATION] before the handler's
 * consumer sees it. A [NotAuthorizedException] thrown by the function closes the socket with
 * [notAuthorizedStatus] the same way.
 *
 * Example:
 *
 *       val ws = WardenWsFilter().then(websockets(
 *           "/articles/{id}/comments" bind { request ->
 *               warded { service.readArticle(request.currentUser(), request.path("id")!!) }
 *               WsResponse { ws -> ws.send(WsMessage("Welcome")) }
 *           },
 *       ))
 *
 * http4k accepts the upgrade before it asks the handler, so a refusal cannot be an HTTP status: the
 * client sees a socket that opens and closes at once, having carried nothing.
 */
class WardenWsFilter(
    routePriorityStack: List<WardenRoute> = emptyList(),
    private val notAuthorizedStatus: (NotAuthorizedException) -> WsStatus = {
      WsStatus.POLICY_VALIDATION
    },
) : WsFilter {
  val routeStack: List<WardenRoute> = routePriorityStack.toList()

  override fun invoke(next: WsHandler): WsHandler = { request ->
    val call = WardenCall()
    try {
      val response = withWardenCall(call) { next(request) }
      val configIgnored =
          evaluateRoute(routeStack, request.uri.path, request.method) == WardenRouteBehaviour.IGNORE
      if (call.enforced || call.ignored || configIgnored) {
        response
      } else {
        closing(WsStatus.POLICY_VALIDATION.description(NOT_ENFORCED_MESSAGE))
      }
    } catch (e: NotAuthorizedException) {
      closing(notAuthorizedStatus(e))
    }
  }

  private fun closing(status: WsStatus) = WsResponse { ws -> ws.close(status) }
}

/**
 * Lets every websocket request passing through connect without authorization being enforced, like
 * [Unwarded] for HTTP. Compose it behind the [WardenWsFilter], around a handler or a group of
 * routes. [unwarded] called in a websocket handler function does the same for that request.
 */
object UnwardedWs : WsFilter {
  override fun invoke(next: WsHandler): WsHandler = { request ->
    unwarded()
    next(request)
  }
}
