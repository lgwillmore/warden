package codes.laurence.warden.grpc

enum class WardenRouteBehaviour {
  IGNORE,
  ENFORCE
}

/**
 * One entry of a [WardenServerInterceptor] route priority stack. [route] is a regular expression
 * that must match the whole of a method's full name, which is the service's name with its package,
 * a slash and the method: `blog.Articles/ReadArticle`. `blog\.Articles/.*` matches every method of
 * that service.
 */
data class WardenRoute(
    val route: String,
    val behaviour: WardenRouteBehaviour,
) {
  internal val reg = route.toRegex()
}

internal fun evaluateRoute(stack: List<WardenRoute>, fullMethodName: String): WardenRouteBehaviour {
  for (wardenRoute in stack) {
    if (wardenRoute.reg.matches(fullMethodName)) {
      return wardenRoute.behaviour
    }
  }
  return WardenRouteBehaviour.ENFORCE
}
