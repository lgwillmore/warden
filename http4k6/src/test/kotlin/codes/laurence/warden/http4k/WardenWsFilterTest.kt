package codes.laurence.warden.http4k

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import codes.laurence.warden.Access
import codes.laurence.warden.AccessRequest
import codes.laurence.warden.AccessRequestBatch
import codes.laurence.warden.AccessResponse
import codes.laurence.warden.decision.DecisionPoint
import codes.laurence.warden.http4k.WardenFilter.Companion.NOT_ENFORCED_MESSAGE
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.http4k.core.Method.GET
import org.http4k.core.Request
import org.http4k.routing.websocket.bind
import org.http4k.routing.websockets
import org.http4k.testing.ClosedWebsocket
import org.http4k.testing.testWsClient
import org.http4k.websocket.WsHandler
import org.http4k.websocket.WsMessage
import org.http4k.websocket.WsResponse
import org.http4k.websocket.WsStatus
import org.http4k.websocket.then

private val wsDecisionPoint =
    object : DecisionPoint {
      override suspend fun checkAuthorized(request: AccessRequest): AccessResponse =
          when (request.subject["access"]) {
            "granted" -> AccessResponse(Access.Granted(), request)
            else -> AccessResponse(Access.Denied(mapOf("message" to "Auth Denied")), request)
          }

      override suspend fun checkAuthorizedBatch(request: AccessRequestBatch): List<AccessResponse> =
          request.resources.map { checkAuthorized(AccessRequest(subject = request.subject)) }
    }

private val wsEnforcementPoint = EnforcementPointHttp4k(wsDecisionPoint)

private fun granted() = AccessRequest(subject = mapOf("access" to "granted"))

private fun denied() = AccessRequest(subject = mapOf("access" to "denied"))

class WardenWsFilterTest {

  /** Set when a handler's consumer is given the socket, which a refusal must prevent. */
  private val connected = AtomicBoolean(false)

  private fun greeting() = WsResponse { ws ->
    connected.set(true)
    ws.send(WsMessage("You should see me"))
  }

  private val app: WsHandler =
      WardenWsFilter(
              listOf(WardenRoute("/notEnforced/IgnoredInConfig", WardenRouteBehaviour.IGNORE)),
              notAuthorizedStatus = { cause ->
                WsStatus.POLICY_VALIDATION.description(
                    cause.deniedProperties.getOrDefault("message", "No Denied message") as String)
              })
          .then(
              websockets(
                  "/notEnforced" bind { _: Request -> greeting() },
                  "/notEnforced/IgnoredInConfig" bind { _: Request -> greeting() },
                  "/notEnforced/IgnoredInHandler" bind
                      { _: Request ->
                        unwarded()
                        greeting()
                      },
                  "/notEnforced/IgnoredInline" bind
                      UnwardedWs.then(websockets("/" bind { _: Request -> greeting() })),
                  "/enforced/Granted" bind
                      { _: Request ->
                        wsEnforcementPoint.enforceAuthorizationBlocking(granted())
                        greeting()
                      },
                  "/enforced/GrantedOffThread" bind
                      { _: Request ->
                        warded {
                          withContext(Dispatchers.IO) {
                            wsEnforcementPoint.enforceAuthorization(granted())
                          }
                        }
                        greeting()
                      },
                  "/enforced/Denied" bind
                      { _: Request ->
                        wsEnforcementPoint.enforceAuthorizationBlocking(denied())
                        greeting()
                      },
                  "/enforced/TooLate" bind
                      { _: Request ->
                        WsResponse { ws ->
                          connected.set(true)
                          wsEnforcementPoint.enforceAuthorizationBlocking(granted())
                          ws.send(WsMessage("You should not see me, enforced after connecting"))
                        }
                      },
              ))

  private fun received(path: String): List<String> =
      app.testWsClient(Request(GET, path)).received().map { it.bodyString() }.toList()

  private fun refusal(path: String): WsStatus =
      assertFailsWith<ClosedWebsocket> { received(path) }.status

  @Test
  fun `enforcement point not called - closed before the handler connects`() {
    val status = refusal("/notEnforced")
    assertThat(status).isEqualTo(WsStatus.POLICY_VALIDATION)
    assertThat(status.description).isEqualTo(NOT_ENFORCED_MESSAGE)
    assertThat(connected.get()).isFalse()
  }

  @Test
  fun `enforcement point not called - ignored in config`() {
    assertThat(received("/notEnforced/IgnoredInConfig")).containsExactly("You should see me")
    // Check that ignoring once does not effect other requests
    assertThat(refusal("/notEnforced")).isEqualTo(WsStatus.POLICY_VALIDATION)
  }

  @Test
  fun `enforcement point not called - ignored in handler`() {
    assertThat(received("/notEnforced/IgnoredInHandler")).containsExactly("You should see me")
  }

  @Test
  fun `enforcement point not called - ignored inline`() {
    assertThat(received("/notEnforced/IgnoredInline")).containsExactly("You should see me")
  }

  @Test
  fun `enforcement point called - granted`() {
    assertThat(received("/enforced/Granted")).containsExactly("You should see me")
  }

  @Test
  fun `enforcement point called off the request thread inside warded - granted`() {
    assertThat(received("/enforced/GrantedOffThread")).containsExactly("You should see me")
  }

  @Test
  fun `enforcement point called - denied - closed before the handler connects`() {
    val status = refusal("/enforced/Denied")
    assertThat(status).isEqualTo(WsStatus.POLICY_VALIDATION)
    assertThat(status.description).isEqualTo("Auth Denied")
    assertThat(connected.get()).isFalse()
  }

  @Test
  fun `enforcement point called only once connected - too late - closed`() {
    val status = refusal("/enforced/TooLate")
    assertThat(status.description).isEqualTo(NOT_ENFORCED_MESSAGE)
    assertThat(connected.get()).isFalse()
  }

  @Test
  fun `the request thread is clean after a request`() {
    received("/enforced/Granted")
    assertThat(currentWardenCall.get()).isNull()
  }
}
