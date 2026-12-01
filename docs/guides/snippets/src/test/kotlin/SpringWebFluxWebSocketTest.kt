package codes.laurence.warden.docs

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient

// A handshake needs a real server, so this test starts one on a random port.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(SpringWebFluxAppTest.Fixtures::class)
class SpringWebFluxWebSocketTest(@param:Value("\${local.server.port}") private val port: Int) {

  private fun received(path: String): List<String> {
    val messages = CopyOnWriteArrayList<String>()
    val headers = HttpHeaders().apply { add("X-User", "bob") }
    ReactorNettyWebSocketClient()
        .execute(URI("ws://localhost:$port$path"), headers) { session ->
          session.receive().take(1).doOnNext { messages.add(it.payloadAsText) }.then()
        }
        .block(Duration.ofSeconds(10))
    return messages
  }

  @Test
  fun `a websocket authorized before the handshake is served`() {
    assertThat(received("/feed")).containsExactly("Warden")
  }

  @Test
  fun `a websocket nobody authorized is refused before the upgrade`() {
    val refused = assertFailsWith<WebSocketClientHandshakeException> { received("/drafts-feed") }

    assertThat(refused.response().status().code()).isEqualTo(403)
  }
}
