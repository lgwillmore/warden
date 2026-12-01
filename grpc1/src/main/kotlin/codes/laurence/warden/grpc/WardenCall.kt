package codes.laurence.warden.grpc

import io.grpc.Context
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** What Warden knows about the call a [WardenServerInterceptor] is currently passing through. */
internal class WardenCall {
  @Volatile var enforced = false
  @Volatile var ignored = false
}

/**
 * Where the interceptor publishes the call. gRPC attaches its [Context] to the thread running a
 * handler, and grpc-kotlin carries it with the coroutine to whichever dispatcher that runs on.
 */
internal val WARDEN_CALL_KEY: Context.Key<WardenCall> = Context.key("warden-call")

/** Carries the [WardenCall] into coroutines started by [warded], which may leave the thread. */
internal class WardenCoroutineContext(val call: WardenCall) :
    AbstractCoroutineContextElement(WardenCoroutineContext) {
  companion object Key : CoroutineContext.Key<WardenCoroutineContext>
}

/** The call of the current coroutine if it carries one, otherwise the one of the gRPC context. */
internal suspend fun wardenCall(): WardenCall? =
    coroutineContext[WardenCoroutineContext]?.call ?: WARDEN_CALL_KEY.get()
