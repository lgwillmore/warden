package codes.laurence.warden.grpc

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlin.test.Test

class RouteConfigTest {

  @Test
  fun `routeStack - method not in stack - enforced`() {
    val stack: List<WardenRoute> = listOf()
    val actual = evaluateRoute(stack, "blog.Articles/Read")
    assertThat(actual).isEqualTo(WardenRouteBehaviour.ENFORCE)
  }

  @Test
  fun `routeStack - method matches`() {
    val stack = listOf(WardenRoute("blog.Articles/Read", WardenRouteBehaviour.IGNORE))
    val actual = evaluateRoute(stack, "blog.Articles/Read")
    assertThat(actual).isEqualTo(WardenRouteBehaviour.IGNORE)
  }

  @Test
  fun `routeStack - regex matches every method of a service`() {
    val stack = listOf(WardenRoute("""blog\.Articles/.*""", WardenRouteBehaviour.IGNORE))
    val actual = evaluateRoute(stack, "blog.Articles/Read")
    assertThat(actual).isEqualTo(WardenRouteBehaviour.IGNORE)
  }

  @Test
  fun `routeStack - non regex prefix does not match`() {
    val stack = listOf(WardenRoute("blog.Articles/Read", WardenRouteBehaviour.IGNORE))
    val actual = evaluateRoute(stack, "blog.Articles/ReadDrafts")
    assertThat(actual).isEqualTo(WardenRouteBehaviour.ENFORCE)
  }

  @Test
  fun `routeStack - higher priority overrides lower match`() {
    val stack =
        listOf(
            WardenRoute("blog.Articles/Delete", WardenRouteBehaviour.ENFORCE),
            WardenRoute("""blog\.Articles/.*""", WardenRouteBehaviour.IGNORE))
    val actual = evaluateRoute(stack, "blog.Articles/Delete")
    assertThat(actual).isEqualTo(WardenRouteBehaviour.ENFORCE)
  }
}
