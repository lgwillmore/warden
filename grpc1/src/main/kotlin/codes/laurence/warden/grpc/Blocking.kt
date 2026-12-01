package codes.laurence.warden.grpc

import codes.laurence.warden.AccessRequest
import codes.laurence.warden.AccessRequestBatch
import codes.laurence.warden.AccessResponse
import codes.laurence.warden.FilterAccessRequest
import codes.laurence.warden.decision.DecisionPoint
import codes.laurence.warden.enforce.EnforcementPoint
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.runBlocking

/**
 * Runs a suspending [block] from a gRPC handler that does not suspend and returns its result,
 * carrying the current call into the coroutine so that an [EnforcementPointGrpc] reached on any
 * dispatcher can mark it as enforced. A bare `runBlocking` works too, but only while the coroutine
 * stays on the thread gRPC runs the handler on. grpc-kotlin services suspend already and need
 * neither.
 */
fun <T> warded(block: suspend () -> T): T {
  val call = WARDEN_CALL_KEY.get()
  val context = if (call == null) EmptyCoroutineContext else WardenCoroutineContext(call)
  return runBlocking(context) { block() }
}

/** [EnforcementPoint.enforceAuthorization] for code that does not suspend. */
fun EnforcementPoint.enforceAuthorizationBlocking(request: AccessRequest) = warded {
  enforceAuthorization(request)
}

/** [EnforcementPoint.filterAuthorization] for code that does not suspend. */
fun <RESOURCE> EnforcementPoint.filterAuthorizationBlocking(
    request: FilterAccessRequest<RESOURCE>
): List<RESOURCE> = warded { filterAuthorization(request) }

/** [DecisionPoint.checkAuthorized] for code that does not suspend. */
fun DecisionPoint.checkAuthorizedBlocking(request: AccessRequest): AccessResponse = warded {
  checkAuthorized(request)
}

/** [DecisionPoint.checkAuthorizedBatch] for code that does not suspend. */
fun DecisionPoint.checkAuthorizedBatchBlocking(request: AccessRequestBatch): List<AccessResponse> =
    warded {
      checkAuthorizedBatch(request)
    }
