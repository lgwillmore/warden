package codes.laurence.warden.grpc

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import codes.laurence.warden.Access
import codes.laurence.warden.AccessRequest
import codes.laurence.warden.AccessRequestBatch
import codes.laurence.warden.AccessResponse
import codes.laurence.warden.decision.DecisionPoint
import codes.laurence.warden.grpc.WardenServerInterceptor.Companion.NOT_ENFORCED_MESSAGE
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.MethodDescriptor.MethodType
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.kotlin.ServerCalls as CoroutineServerCalls
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.ServerCalls
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private val decisionPoint =
    object : DecisionPoint {
      override suspend fun checkAuthorized(request: AccessRequest): AccessResponse =
          when (request.subject["access"]) {
            "granted" -> AccessResponse(Access.Granted(), request)
            "denied" -> AccessResponse(Access.Denied(mapOf("message" to "Auth Denied")), request)
            else -> AccessResponse(Access.Denied(), request)
          }

      override suspend fun checkAuthorizedBatch(request: AccessRequestBatch): List<AccessResponse> =
          request.resources.map { attrs ->
            checkAuthorized(
                AccessRequest(
                    subject = request.subject,
                    action = request.action,
                    environment = request.environment,
                    resource = attrs))
          }
    }

private val enforcementPoint = EnforcementPointGrpc(decisionPoint)

private fun granted() = AccessRequest(subject = mapOf("access" to "granted"))

private fun denied() = AccessRequest(subject = mapOf("access" to "denied"))

/** The tests exchange strings, so the module needs no protobuf. */
private object StringMarshaller : MethodDescriptor.Marshaller<String> {
  override fun stream(value: String): InputStream = value.byteInputStream()

  override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
}

private fun method(
    name: String,
    type: MethodType = MethodType.UNARY,
    service: String = "test.Blocking",
): MethodDescriptor<String, String> =
    MethodDescriptor.newBuilder(StringMarshaller, StringMarshaller)
        .setType(type)
        .setFullMethodName("$service/$name")
        .build()

private val SECRET_HEADER: Metadata.Key<String> =
    Metadata.Key.of("secret", Metadata.ASCII_STRING_MARSHALLER)

// Handlers written against grpc-java's StreamObserver API, which run on a gRPC thread.
private val notEnforced = method("NotEnforced")
private val ignoredInHandler = method("IgnoredInHandler")
private val ignoredInConfig = method("IgnoredInConfig")
private val grantedMethod = method("Granted")
private val grantedBlocking = method("GrantedBlocking")
private val deniedMethod = method("Denied")
private val notSuccess = method("NotSuccess")
private val offThread = method("OffThread")
private val offThreadWarded = method("OffThreadWarded")
private val streamGranted = method("StreamGranted", MethodType.SERVER_STREAMING)
private val streamNotEnforced = method("StreamNotEnforced", MethodType.SERVER_STREAMING)
private val streamEmptyNotEnforced = method("StreamEmptyNotEnforced", MethodType.SERVER_STREAMING)
private val headersNotEnforced = method("HeadersNotEnforced")
private val headersThenEnforced = method("HeadersThenEnforced")

private val ignoredByInterceptor = method("NotEnforced", service = "test.Unwarded")

// Handlers written against grpc-kotlin's coroutine API.
private const val COROUTINES = "test.Coroutines"
private val coNotEnforced = method("NotEnforced", service = COROUTINES)
private val coIgnoredInHandler = method("IgnoredInHandler", service = COROUTINES)
private val coGrantedOffThread = method("GrantedOffThread", service = COROUTINES)
private val coDenied = method("Denied", service = COROUTINES)
private val coStreamGranted =
    method("StreamGranted", MethodType.SERVER_STREAMING, service = COROUTINES)
private val coStreamNotEnforced =
    method("StreamNotEnforced", MethodType.SERVER_STREAMING, service = COROUTINES)

private class Outcome(val status: Status, val messages: List<String>, val headers: Metadata?)

class WardenServerInterceptorTest {

  private val streamCancelled = CountDownLatch(1)
  private val coStreamCancelled = CountDownLatch(1)

  private val serverName = InProcessServerBuilder.generateName()
  private val server: Server =
      InProcessServerBuilder.forName(serverName)
          .intercept(
              WardenServerInterceptor(
                  listOf(WardenRoute("test.Blocking/IgnoredInConfig", WardenRouteBehaviour.IGNORE)),
                  notAuthorizedStatus = { cause ->
                    Status.PERMISSION_DENIED.withDescription(
                        cause.deniedProperties.getOrDefault("message", "No Denied message")
                            as String)
                  }))
          .addService(blockingService())
          .addService(ServerInterceptors.intercept(unwardedService(), Unwarded))
          .addService(coroutineService())
          .build()
          .start()
  private val channel: ManagedChannel = InProcessChannelBuilder.forName(serverName).build()

  @AfterTest
  fun shutdown() {
    channel.shutdownNow()
    server.shutdownNow()
  }

  private fun blockingService(): ServerServiceDefinition =
      ServerServiceDefinition.builder("test.Blocking")
          .addMethod(
              notEnforced,
              ServerCalls.asyncUnaryCall { _, observer ->
                observer.onNext("You should not be able to get me. Not Enforced")
                observer.onCompleted()
              })
          .addMethod(
              ignoredInHandler,
              ServerCalls.asyncUnaryCall { _, observer ->
                unwarded()
                observer.onNext("You should see me, enforcement ignored")
                observer.onCompleted()
              })
          .addMethod(
              ignoredInConfig,
              ServerCalls.asyncUnaryCall { _, observer ->
                observer.onNext("You should see me, enforcement ignored")
                observer.onCompleted()
              })
          .addMethod(
              grantedMethod,
              ServerCalls.asyncUnaryCall { _, observer ->
                runBlocking { enforcementPoint.enforceAuthorization(granted()) }
                observer.onNext("You should see me")
                observer.onCompleted()
              })
          .addMethod(
              grantedBlocking,
              ServerCalls.asyncUnaryCall { _, observer ->
                enforcementPoint.enforceAuthorizationBlocking(granted())
                observer.onNext("You should see me")
                observer.onCompleted()
              })
          .addMethod(
              deniedMethod,
              ServerCalls.asyncUnaryCall { _, observer ->
                runBlocking { enforcementPoint.enforceAuthorization(denied()) }
                observer.onNext("You should not be able to get me")
                observer.onCompleted()
              })
          .addMethod(
              notSuccess,
              ServerCalls.asyncUnaryCall { _, observer ->
                observer.onError(
                    Status.ALREADY_EXISTS.withDescription(
                            "You should see me because something else went wrong")
                        .asRuntimeException())
              })
          .addMethod(
              offThread,
              ServerCalls.asyncUnaryCall { _, observer ->
                // A bare runBlocking loses the call once the coroutine leaves the thread.
                runBlocking {
                  withContext(Dispatchers.IO) { enforcementPoint.enforceAuthorization(granted()) }
                }
                observer.onNext("You should not see me, Warden could not see the call")
                observer.onCompleted()
              })
          .addMethod(
              offThreadWarded,
              ServerCalls.asyncUnaryCall { _, observer ->
                warded {
                  withContext(Dispatchers.IO) { enforcementPoint.enforceAuthorization(granted()) }
                }
                observer.onNext("You should see me")
                observer.onCompleted()
              })
          .addMethod(
              streamGranted,
              ServerCalls.asyncServerStreamingCall { _, observer ->
                enforcementPoint.enforceAuthorizationBlocking(granted())
                observer.onNext("one")
                observer.onNext("two")
                observer.onCompleted()
              })
          .addMethod(
              streamNotEnforced,
              ServerCalls.asyncServerStreamingCall { _, observer ->
                // A stream that never completes, as a subscription would.
                (observer as ServerCallStreamObserver<String>).setOnCancelHandler {
                  streamCancelled.countDown()
                }
                observer.onNext("You should not be able to get me. Not Enforced")
                observer.onNext("Nor me")
              })
          .addMethod(
              streamEmptyNotEnforced,
              ServerCalls.asyncServerStreamingCall { _, observer -> observer.onCompleted() })
          .addMethod(headersNotEnforced, headersFirst(enforce = false))
          .addMethod(headersThenEnforced, headersFirst(enforce = true))
          .build()

  /** Sends response headers when the call starts, before anything could have been enforced. */
  private fun headersFirst(enforce: Boolean) =
      ServerCallHandler<String, String> { call, _ ->
        call.sendHeaders(Metadata().apply { put(SECRET_HEADER, "You may not always see me") })
        call.request(2)
        object : ServerCall.Listener<String>() {
          override fun onHalfClose() {
            if (enforce) enforcementPoint.enforceAuthorizationBlocking(granted())
            call.sendMessage("message")
            call.close(Status.OK, Metadata())
          }
        }
      }

  private fun unwardedService(): ServerServiceDefinition =
      ServerServiceDefinition.builder("test.Unwarded")
          .addMethod(
              ignoredByInterceptor,
              ServerCalls.asyncUnaryCall { _, observer ->
                observer.onNext("You should see me, enforcement ignored")
                observer.onCompleted()
              })
          .build()

  private fun coroutineService(): ServerServiceDefinition =
      ServerServiceDefinition.builder(COROUTINES)
          .addMethod(
              CoroutineServerCalls.unaryServerMethodDefinition(
                  EmptyCoroutineContext, coNotEnforced) {
                    "You should not be able to get me. Not Enforced"
                  })
          .addMethod(
              CoroutineServerCalls.unaryServerMethodDefinition(
                  EmptyCoroutineContext, coIgnoredInHandler) {
                    unwarded()
                    "You should see me, enforcement ignored"
                  })
          .addMethod(
              CoroutineServerCalls.unaryServerMethodDefinition(
                  EmptyCoroutineContext, coGrantedOffThread) {
                    // grpc-kotlin carries the gRPC context, and so the call, across dispatchers.
                    withContext(Dispatchers.IO) { enforcementPoint.enforceAuthorization(granted()) }
                    "You should see me"
                  })
          .addMethod(
              CoroutineServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, coDenied) {
                enforcementPoint.enforceAuthorization(denied())
                "You should not be able to get me"
              })
          .addMethod(
              CoroutineServerCalls.serverStreamingServerMethodDefinition(
                  EmptyCoroutineContext, coStreamGranted) {
                    flow {
                      enforcementPoint.enforceAuthorization(granted())
                      emit("one")
                      emit("two")
                    }
                  })
          .addMethod(
              CoroutineServerCalls.serverStreamingServerMethodDefinition(
                  EmptyCoroutineContext, coStreamNotEnforced) {
                    flow {
                      try {
                        emit("You should not be able to get me. Not Enforced")
                        awaitCancellation()
                      } finally {
                        coStreamCancelled.countDown()
                      }
                    }
                  })
          .build()

  private fun call(method: MethodDescriptor<String, String>): Outcome {
    val closed = CountDownLatch(1)
    val messages = mutableListOf<String>()
    var headers: Metadata? = null
    var status: Status? = null
    val call = channel.newCall(method, CallOptions.DEFAULT)
    call.start(
        object : ClientCall.Listener<String>() {
          override fun onHeaders(received: Metadata) {
            headers = received
          }

          override fun onMessage(message: String) {
            messages.add(message)
          }

          override fun onClose(closeStatus: Status, trailers: Metadata) {
            status = closeStatus
            closed.countDown()
          }
        },
        Metadata())
    call.request(Int.MAX_VALUE)
    call.sendMessage("request")
    call.halfClose()
    assertThat(closed.await(10, TimeUnit.SECONDS)).isTrue()
    return Outcome(status!!, messages, headers)
  }

  private fun assertNotEnforced(outcome: Outcome) {
    assertThat(outcome.status.code).isEqualTo(Status.Code.PERMISSION_DENIED)
    assertThat(outcome.status.description).isEqualTo(NOT_ENFORCED_MESSAGE)
    assertThat(outcome.messages).isEmpty()
  }

  @Test
  fun `unary - enforcement point not called - permission denied and no message`() {
    assertNotEnforced(call(notEnforced))
  }

  @Test
  fun `unary - enforcement point not called - ignored in handler`() {
    val outcome = call(ignoredInHandler)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me, enforcement ignored")
    // Check that ignoring once does not effect other calls
    assertNotEnforced(call(notEnforced))
  }

  @Test
  fun `unary - enforcement point not called - ignored by the Unwarded interceptor`() {
    val outcome = call(ignoredByInterceptor)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me, enforcement ignored")
  }

  @Test
  fun `unary - enforcement point not called - ignored in config`() {
    val outcome = call(ignoredInConfig)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me, enforcement ignored")
    // Check that ignoring once does not effect other calls
    assertNotEnforced(call(notEnforced))
  }

  @Test
  fun `unary - enforcement point not called - not successful status`() {
    val outcome = call(notSuccess)
    assertThat(outcome.status.code).isEqualTo(Status.Code.ALREADY_EXISTS)
    assertThat(outcome.status.description)
        .isEqualTo("You should see me because something else went wrong")
  }

  @Test
  fun `unary - enforcement point called - granted`() {
    val outcome = call(grantedMethod)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me")
  }

  @Test
  fun `unary - enforcement point called blocking - granted`() {
    val outcome = call(grantedBlocking)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me")
  }

  @Test
  fun `unary - enforcement point called - denied`() {
    val outcome = call(deniedMethod)
    assertThat(outcome.status.code).isEqualTo(Status.Code.PERMISSION_DENIED)
    assertThat(outcome.status.description).isEqualTo("Auth Denied")
    assertThat(outcome.messages).isEmpty()
  }

  @Test
  fun `unary - enforcement point called off the gRPC thread - not seen - permission denied`() {
    assertNotEnforced(call(offThread))
  }

  @Test
  fun `unary - enforcement point called off the gRPC thread inside warded - granted`() {
    val outcome = call(offThreadWarded)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me")
  }

  @Test
  fun `server streaming - enforcement point called before the first message - granted`() {
    val outcome = call(streamGranted)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("one", "two")
  }

  @Test
  fun `server streaming - enforcement point not called - refused and the handler is cancelled`() {
    assertNotEnforced(call(streamNotEnforced))
    assertThat(streamCancelled.await(10, TimeUnit.SECONDS)).isTrue()
  }

  @Test
  fun `server streaming - no messages and enforcement point not called - permission denied`() {
    assertNotEnforced(call(streamEmptyNotEnforced))
  }

  @Test
  fun `headers sent before enforcement - enforcement point not called - headers withheld`() {
    val outcome = call(headersNotEnforced)
    assertNotEnforced(outcome)
    assertThat(outcome.headers).isNull()
  }

  @Test
  fun `headers sent before enforcement - enforcement point called later - headers delivered`() {
    val outcome = call(headersThenEnforced)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("message")
    assertThat(outcome.headers?.get(SECRET_HEADER)).isEqualTo("You may not always see me")
  }

  @Test
  fun `coroutine unary - enforcement point not called - permission denied and no message`() {
    assertNotEnforced(call(coNotEnforced))
  }

  @Test
  fun `coroutine unary - enforcement point not called - ignored in handler`() {
    val outcome = call(coIgnoredInHandler)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me, enforcement ignored")
  }

  @Test
  fun `coroutine unary - enforcement point called on another dispatcher - granted`() {
    val outcome = call(coGrantedOffThread)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("You should see me")
  }

  @Test
  fun `coroutine unary - enforcement point called - denied`() {
    val outcome = call(coDenied)
    assertThat(outcome.status.code).isEqualTo(Status.Code.PERMISSION_DENIED)
    assertThat(outcome.status.description).isEqualTo("Auth Denied")
    assertThat(outcome.messages).isEmpty()
  }

  @Test
  fun `coroutine server streaming - enforcement point called in the flow - granted`() {
    val outcome = call(coStreamGranted)
    assertThat(outcome.status.code).isEqualTo(Status.Code.OK)
    assertThat(outcome.messages).containsExactly("one", "two")
  }

  @Test
  fun `coroutine server streaming - enforcement point not called - refused and the flow is cancelled`() {
    assertNotEnforced(call(coStreamNotEnforced))
    assertThat(coStreamCancelled.await(10, TimeUnit.SECONDS)).isTrue()
  }
}
