package codes.laurence.warden.docs

import codes.laurence.warden.AccessRequest
import codes.laurence.warden.http4k.EnforcementPointHttp4k
import codes.laurence.warden.http4k.UnwardedWs
import codes.laurence.warden.http4k.WardenWsFilter
import codes.laurence.warden.http4k.enforceAuthorizationBlocking
import org.http4k.core.Request
import org.http4k.routing.websocket.bind
import org.http4k.routing.websockets
import org.http4k.websocket.WsHandler
import org.http4k.websocket.WsMessage
import org.http4k.websocket.WsResponse
import org.http4k.websocket.then

/** The websocket side of the blog, which a `PolyHandler` serves beside [blogApp]. */
fun blogWs(users: Map<String, User>, articles: ArticleStore): WsHandler {
  val enforcementPoint = EnforcementPointHttp4k(articlePolicies)

  return WardenWsFilter()
      .then(
          websockets(
              // Authorized in the handler function, before it returns the response that will use
              // the socket.
              "/feed" bind
                  { request: Request ->
                    val user = request.currentUser(users)
                    enforcementPoint.enforceAuthorizationBlocking(
                        AccessRequest(
                            subject = user.atts(),
                            action = ArticleAction.READ.atts(),
                            resource = ArticleType.atts(),
                        ))
                    WsResponse { ws -> articles.all().forEach { ws.send(WsMessage(it.title)) } }
                  },

              // Open through an inline filter.
              "/ping" bind
                  UnwardedWs.then(
                      websockets(
                          "/" bind
                              { _: Request ->
                                WsResponse { ws -> ws.send(WsMessage("pong")) }
                              })),

              // Nothing here calls the enforcement point, so Warden closes the socket before the
              // draft is sent.
              "/drafts" bind
                  { _: Request ->
                    WsResponse { ws -> ws.send(WsMessage("Unpublished draft")) }
                  },
          ))
}
