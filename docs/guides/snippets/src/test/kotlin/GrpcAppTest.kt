package codes.laurence.warden.docs

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import codes.laurence.warden.docs.grpc.BlogGrpcKt
import codes.laurence.warden.docs.grpc.aboutRequest
import codes.laurence.warden.docs.grpc.articleRequest
import codes.laurence.warden.docs.grpc.listArticlesRequest
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse
import io.grpc.health.v1.HealthGrpc
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class GrpcAppTest {

  private val users =
      mapOf(
          "ada" to User(id = "ada", roles = listOf("Author")),
          "bob" to User(id = "bob", roles = emptyList()),
      )
  private val articles = listOf(Article(id = "a1", title = "Warden", authorId = "ada"))

  // The in-process transport runs the real server, interceptors included, without a socket.
  private val serverName = InProcessServerBuilder.generateName()
  private val server =
      blogGrpcServer(InProcessServerBuilder.forName(serverName), users, ArticleStore(articles))
          .start()
  private val channel = InProcessChannelBuilder.forName(serverName).build()

  private fun blogAs(user: String): BlogGrpcKt.BlogCoroutineStub {
    val headers = Metadata().apply { put(USER_HEADER, user) }
    return BlogGrpcKt.BlogCoroutineStub(channel)
        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  @AfterTest
  fun shutdown() {
    channel.shutdownNow()
    server.shutdownNow()
  }

  @Test
  fun `a method that enforces authorization responds normally`() {
    runBlocking {
      val article = blogAs("bob").readArticle(articleRequest { id = "a1" })

      assertThat(article.title).isEqualTo("Warden")
    }
  }

  @Test
  fun `a stream that enforces authorization before its first message responds normally`() {
    runBlocking {
      val titles = blogAs("bob").listArticles(listArticlesRequest {}).toList().map { it.title }

      assertThat(titles).containsExactly("Warden")
    }
  }

  @Test
  fun `a denied call is closed with PERMISSION_DENIED`() {
    runBlocking {
      val failure =
          assertFailsWith<StatusException> {
            blogAs("bob").deleteArticle(articleRequest { id = "a1" })
          }

      assertThat(failure.status.code).isEqualTo(Status.Code.PERMISSION_DENIED)
    }
  }

  @Test
  fun `a method that forgets to enforce authorization is refused by the interceptor`() {
    runBlocking {
      val failure =
          assertFailsWith<StatusException> {
            blogAs("ada").listDrafts(listArticlesRequest {}).toList()
          }

      assertThat(failure.status.code).isEqualTo(Status.Code.PERMISSION_DENIED)
      assertThat(failure.status.description)
          .isEqualTo("Not Authorized: EnforcementPoint not enforced")
    }
  }

  @Test
  fun `methods left open respond without authorization`() {
    runBlocking {
      val about = BlogGrpcKt.BlogCoroutineStub(channel).about(aboutRequest {})
      val health =
          HealthGrpc.newBlockingStub(channel).check(HealthCheckRequest.getDefaultInstance())

      assertThat(about.text).isEqualTo("A blog guarded by Warden")
      assertThat(health.status).isEqualTo(HealthCheckResponse.ServingStatus.SERVING)
    }
  }
}
