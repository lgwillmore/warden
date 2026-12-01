package codes.laurence.warden.grpc

import codes.laurence.warden.enforce.NotAuthorizedException
import io.grpc.Contexts
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status

/**
 * A gRPC [ServerInterceptor] that ensures every call through it is protected by Warden, or
 * explicitly exempt from authorization.
 *
 * If a handler is about to respond successfully and no [EnforcementPointGrpc] was invoked for the
 * call, and the call was not ignored inline or by [routeStack], the call is closed with
 * `PERMISSION_DENIED` instead. A call that closes with any other status than `OK` passes through.
 *
 * A response message reaches the client before the status does, so the call is judged when the
 * handler sends its first message, or when it closes if it sends none: a handler must enforce
 * before it sends anything. Response headers sent earlier are held back until then.
 *
 * The interceptor also closes a call whose handler throws [NotAuthorizedException] with
 * [notAuthorizedStatus], `PERMISSION_DENIED` unless you say otherwise, where gRPC alone would
 * answer `UNKNOWN`.
 *
 * Example:
 *
 *       val enforcementPoint = EnforcementPointGrpc(policies)
 *       val server = ServerBuilder.forPort(8080)
 *           .intercept(WardenServerInterceptor(
 *               listOf(WardenRoute("""grpc\.health\.v1\.Health/.*""", WardenRouteBehaviour.IGNORE))))
 *           .addService(ArticlesService(enforcementPoint))
 *           .addService(ServerInterceptors.intercept(AboutService(), Unwarded))
 *           .build()
 *
 * The interceptor publishes the call in the gRPC `Context`. An [EnforcementPointGrpc] reached where
 * that context is current marks the call as enforced: on the thread gRPC runs a handler on,
 * anywhere in a grpc-kotlin suspending handler, or inside a [warded] block. One reached anywhere
 * else cannot, and the call is refused.
 */
class WardenServerInterceptor(
    routePriorityStack: List<WardenRoute> = emptyList(),
    private val notAuthorizedStatus: (NotAuthorizedException) -> Status = {
      Status.PERMISSION_DENIED
    },
) : ServerInterceptor {
  val routeStack: List<WardenRoute> = routePriorityStack.toList()

  companion object {
    internal const val NOT_ENFORCED_MESSAGE = "Not Authorized: EnforcementPoint not enforced"
  }

  override fun <ReqT, RespT> interceptCall(
      call: ServerCall<ReqT, RespT>,
      headers: Metadata,
      next: ServerCallHandler<ReqT, RespT>,
  ): ServerCall.Listener<ReqT> {
    val wardenCall = WardenCall()
    wardenCall.ignored =
        evaluateRoute(routeStack, call.methodDescriptor.fullMethodName) ==
            WardenRouteBehaviour.IGNORE
    val wardedCall = WardedServerCall(call, wardenCall, notAuthorizedStatus)
    val context = io.grpc.Context.current().withValue(WARDEN_CALL_KEY, wardenCall)
    val listener =
        try {
          Contexts.interceptCall(context, wardedCall, headers, next)
        } catch (e: NotAuthorizedException) {
          wardedCall.closeNotAuthorized(e)
          object : ServerCall.Listener<ReqT>() {}
        }
    return WardedListener(listener, wardedCall)
  }
}

/**
 * Lets every call passing through respond without authorization being enforced, like a Ktor
 * `unwarded` block. Attach it to a service with `ServerInterceptors.intercept(service, Unwarded)`
 * on a server that has a [WardenServerInterceptor].
 */
object Unwarded : ServerInterceptor {
  override fun <ReqT, RespT> interceptCall(
      call: ServerCall<ReqT, RespT>,
      headers: Metadata,
      next: ServerCallHandler<ReqT, RespT>,
  ): ServerCall.Listener<ReqT> {
    unwarded()
    return next.startCall(call, headers)
  }
}

/** Lets the current call respond without authorization being enforced. Call it in a handler. */
fun unwarded() {
  WARDEN_CALL_KEY.get()?.ignored = true
}

/**
 * The handler's view of the call. It decides, at the first thing that would tell the client the
 * call succeeded, whether the handler may say so. A handler may use a call from several threads as
 * long as it does so one at a time, and a refusal can come from the listener's thread, hence the
 * locking.
 */
private class WardedServerCall<ReqT, RespT>(
    delegate: ServerCall<ReqT, RespT>,
    private val wardenCall: WardenCall,
    private val notAuthorizedStatus: (NotAuthorizedException) -> Status,
) : SimpleForwardingServerCall<ReqT, RespT>(delegate) {
  private var judged = false
  private var closedByWarden = false
  private var heldHeaders: Metadata? = null

  /** True once Warden refused a call whose handler believes it is still going. */
  @Volatile
  var refused = false
    private set

  private fun allowed() = wardenCall.enforced || wardenCall.ignored

  @Synchronized
  override fun sendHeaders(headers: Metadata) {
    when {
      closedByWarden -> {}
      judged || allowed() -> super.sendHeaders(headers)
      else -> heldHeaders = headers
    }
  }

  @Synchronized
  override fun sendMessage(message: RespT) {
    if (closedByWarden) return
    if (!judged) {
      if (!allowed()) {
        refuse()
        return
      }
      passJudgement()
    }
    super.sendMessage(message)
  }

  @Synchronized
  override fun close(status: Status, trailers: Metadata) {
    if (closedByWarden) return
    val notAuthorized =
        generateSequence(status.cause) { it.cause }
            .filterIsInstance<NotAuthorizedException>()
            .firstOrNull()
    when {
      notAuthorized != null -> closeNotAuthorized(notAuthorized)
      status.isOk && !judged && !allowed() -> refuse()
      else -> {
        passJudgement()
        super.close(status, trailers)
      }
    }
  }

  @Synchronized
  fun closeNotAuthorized(cause: NotAuthorizedException) {
    if (closedByWarden) return
    closedByWarden = true
    super.close(notAuthorizedStatus(cause), Metadata())
  }

  override fun isCancelled(): Boolean = refused || super.isCancelled()

  private fun passJudgement() {
    judged = true
    heldHeaders?.let { super.sendHeaders(it) }
    heldHeaders = null
  }

  private fun refuse() {
    closedByWarden = true
    refused = true
    super.close(
        Status.PERMISSION_DENIED.withDescription(WardenServerInterceptor.NOT_ENFORCED_MESSAGE),
        Metadata())
  }
}

/**
 * Closes the call when a handler throws [NotAuthorizedException] out of a callback, which is how a
 * handler that does not suspend reports a denial. It also tells the handler of a refused call that
 * the call was cancelled, so one still producing a stream stops.
 */
private class WardedListener<ReqT>(
    delegate: ServerCall.Listener<ReqT>,
    private val call: WardedServerCall<ReqT, *>,
) : SimpleForwardingServerCallListener<ReqT>(delegate) {

  override fun onMessage(message: ReqT) = closingWhenNotAuthorized { super.onMessage(message) }

  override fun onHalfClose() = closingWhenNotAuthorized { super.onHalfClose() }

  override fun onReady() = closingWhenNotAuthorized { super.onReady() }

  override fun onCancel() = closingWhenNotAuthorized { super.onCancel() }

  override fun onComplete() = closingWhenNotAuthorized {
    if (call.refused) super.onCancel() else super.onComplete()
  }

  private inline fun closingWhenNotAuthorized(callback: () -> Unit) {
    try {
      callback()
    } catch (e: NotAuthorizedException) {
      call.closeNotAuthorized(e)
    }
  }
}
