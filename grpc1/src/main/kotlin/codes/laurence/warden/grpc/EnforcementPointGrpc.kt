package codes.laurence.warden.grpc

import codes.laurence.warden.AccessRequest
import codes.laurence.warden.FilterAccessRequest
import codes.laurence.warden.decision.DecisionPoint
import codes.laurence.warden.enforce.EnforcementPoint
import codes.laurence.warden.enforce.EnforcementPointDefault
import codes.laurence.warden.policy.Policy
import org.slf4j.LoggerFactory

/**
 * An [EnforcementPoint] that works with the [WardenServerInterceptor].
 *
 * This means that every call through the interceptor must reach an [enforceAuthorization] or
 * [filterAuthorization] call before it responds, or be explicitly ignored.
 */
class EnforcementPointGrpc(internalEnforcementPoint: EnforcementPoint) : EnforcementPoint {

  companion object {
    private val logger = LoggerFactory.getLogger(EnforcementPointGrpc::class.qualifiedName)
  }

  constructor(
      allow: List<Policy>,
      deny: List<Policy> = emptyList()
  ) : this(EnforcementPointDefault(allow, deny))

  constructor(decisionPoint: DecisionPoint) : this(EnforcementPointDefault(decisionPoint))

  private val enforcementPoint: EnforcementPoint = internalEnforcementPoint

  override suspend fun enforceAuthorization(request: AccessRequest) {
    interactWithInterceptor()
    enforcementPoint.enforceAuthorization(request)
  }

  override suspend fun <RESOURCE> filterAuthorization(
      request: FilterAccessRequest<RESOURCE>
  ): List<RESOURCE> {
    interactWithInterceptor()
    return enforcementPoint.filterAuthorization(request)
  }

  private suspend fun interactWithInterceptor() {
    val call = wardenCall()
    if (call == null) {
      logger.debug(
          "Being enforced outside of a WardenServerInterceptor call, or off its thread without a `warded` block. Cannot mark the call as enforced")
    } else {
      call.enforced = true
    }
  }
}
