package codes.laurence.warden.docs

import codes.laurence.warden.docs.grpc.AboutReply
import codes.laurence.warden.docs.grpc.AboutRequest
import codes.laurence.warden.docs.grpc.ArticleReply
import codes.laurence.warden.docs.grpc.ArticleRequest
import codes.laurence.warden.docs.grpc.BlogGrpcKt
import codes.laurence.warden.docs.grpc.DeleteArticleReply
import codes.laurence.warden.docs.grpc.ListArticlesRequest
import codes.laurence.warden.docs.grpc.aboutReply
import codes.laurence.warden.docs.grpc.articleReply
import codes.laurence.warden.docs.grpc.deleteArticleReply
import codes.laurence.warden.grpc.EnforcementPointGrpc
import codes.laurence.warden.grpc.WardenRoute
import codes.laurence.warden.grpc.WardenRouteBehaviour
import codes.laurence.warden.grpc.WardenServerInterceptor
import codes.laurence.warden.grpc.unwarded
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.services.HealthStatusManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

val USER_HEADER: Metadata.Key<String> = Metadata.Key.of("x-user", Metadata.ASCII_STRING_MARSHALLER)

private val CURRENT_USER: Context.Key<User> = Context.key("current-user")

/** Authentication is not Warden's concern. This sample trusts a metadata entry. */
class TrustedUserInterceptor(private val users: Map<String, User>) : ServerInterceptor {
  override fun <ReqT, RespT> interceptCall(
      call: ServerCall<ReqT, RespT>,
      headers: Metadata,
      next: ServerCallHandler<ReqT, RespT>,
  ): ServerCall.Listener<ReqT> {
    val user = users[headers.get(USER_HEADER)]
    val context =
        if (user == null) Context.current() else Context.current().withValue(CURRENT_USER, user)
    return Contexts.interceptCall(context, call, headers, next)
  }
}

fun currentUser(): User = CURRENT_USER.get() ?: throw StatusException(Status.UNAUTHENTICATED)

private fun Article.toReply(): ArticleReply {
  val article = this
  return articleReply {
    id = article.id
    title = article.title
  }
}

/** The gRPC layer. It translates messages and leaves authorization to the service behind it. */
class BlogGrpcService(private val service: ArticleService) : BlogGrpcKt.BlogCoroutineImplBase() {

  // Open through an inline call.
  override suspend fun about(request: AboutRequest): AboutReply {
    unwarded()
    return aboutReply { text = "A blog guarded by Warden" }
  }

  // A stream is judged at its first message, so the service is asked before anything is emitted.
  override fun listArticles(request: ListArticlesRequest): Flow<ArticleReply> = flow {
    service.listArticles(currentUser()).forEach { emit(it.toReply()) }
  }

  override suspend fun readArticle(request: ArticleRequest): ArticleReply =
      service.readArticle(currentUser(), request.id).toReply()

  override suspend fun deleteArticle(request: ArticleRequest): DeleteArticleReply {
    service.deleteArticle(currentUser(), request.id)
    return deleteArticleReply {}
  }

  // Nothing here calls the enforcement point, so Warden refuses the call instead of sending the
  // draft.
  override fun listDrafts(request: ListArticlesRequest): Flow<ArticleReply> =
      flowOf(
          articleReply {
            id = "d1"
            title = "Unpublished draft"
          })
}

fun blogGrpcServer(
    builder: ServerBuilder<*>,
    users: Map<String, User>,
    articles: ArticleStore,
): Server {
  val enforcementPoint = EnforcementPointGrpc(articlePolicies)
  val service = ArticleService(articles, enforcementPoint)

  val warden =
      WardenServerInterceptor(
          listOf(
              // The first matching entry wins. The standard health service is open.
              WardenRoute("""grpc\.health\.v1\.Health/.*""", WardenRouteBehaviour.IGNORE),
              // Everything else is enforced, which is also the default when nothing matches.
              WardenRoute(".*", WardenRouteBehaviour.ENFORCE),
          ))

  return builder
      .intercept(TrustedUserInterceptor(users))
      // The interceptor added last runs first, so Warden sees every call and every response.
      .intercept(warden)
      .addService(HealthStatusManager().healthService)
      .addService(BlogGrpcService(service))
      .build()
}
