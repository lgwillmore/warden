package codes.laurence.warden.docs

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.http4k.core.Method.GET
import org.http4k.core.Request
import org.http4k.testing.ClosedWebsocket
import org.http4k.testing.testWsClient
import org.http4k.websocket.WsStatus

class Http4kWsAppTest {

  private val users = mapOf("bob" to User(id = "bob", roles = emptyList()))
  private val articles = listOf(Article(id = "a1", title = "Warden", authorId = "ada"))

  // http4k's test client connects to the handler in memory.
  private val ws = blogWs(users, ArticleStore(articles))

  private fun received(request: Request): List<String> =
      ws.testWsClient(request).received().map { it.bodyString() }.toList()

  @Test
  fun `a websocket authorized before it connects is served`() {
    val titles = received(Request(GET, "/feed").header("X-User", "bob"))

    assertThat(titles).containsExactly("Warden")
  }

  @Test
  fun `a websocket that forgets to enforce authorization is closed by the filter`() {
    val closed =
        assertFailsWith<ClosedWebsocket> {
          received(Request(GET, "/drafts").header("X-User", "bob"))
        }

    assertThat(closed.status).isEqualTo(WsStatus.POLICY_VALIDATION)
    assertThat(closed.status.description).isEqualTo("Not Authorized: EnforcementPoint not enforced")
  }

  @Test
  fun `a websocket left open connects without authorization`() {
    assertThat(received(Request(GET, "/ping"))).containsExactly("pong")
  }
}
