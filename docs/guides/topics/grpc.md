# gRPC

Warden keeps authorization rules out of the transport layer, but the transport layer has one authorization concern of
its own: no method should be left open by accident. The `warden-grpc1` server interceptor makes every call through it
fail with `PERMISSION_DENIED` unless it was authorized through an `EnforcementPointGrpc` or explicitly left open. It
is built on grpc-java, so it serves grpc-java and grpc-kotlin services alike, and depends on nothing of gRPC but
`grpc-api`. The artifact is named after the grpc-java major version it targets; the package is
`codes.laurence.warden.grpc` regardless.

```kotlin
dependencies {
    implementation("codes.laurence.warden:warden-core:%warden_version%")
    implementation("codes.laurence.warden:warden-grpc1:%warden_version%")
}
```

## How it works

`EnforcementPointGrpc` is an `EnforcementPoint` that also marks the current call as enforced when it is asked for a
decision. It wraps any enforcement point, or builds one from a decision point or from policies, so your services take
it in place of `EnforcementPointDefault`.

`WardenServerInterceptor` stands between every handler and the client. A handler that is about to answer
successfully, for a call that was neither marked as enforced nor left open, has its call closed with
`PERMISSION_DENIED` and the description `Not Authorized: EnforcementPoint not enforced` instead. A call that closes
with any other status than `OK` passes through, since something else already stopped it.

In gRPC a response message reaches the client before the status does, so the status is too late a place to decide.
The interceptor judges a call when the handler sends its first message, or when it closes the call if it sends none.
Nothing a refused handler sent reaches the client: its messages are dropped, response headers it sent early are
withheld, and the handler is told the call was cancelled so a stream stops producing. For a streaming method this
means the handler must enforce before its first message, not somewhere along the stream.

The interceptor publishes the call in the gRPC `Context`, which gRPC attaches to the thread running a handler and
grpc-kotlin carries with the coroutine. The enforcement point finds it there, however deep in your code it is
called, and in a grpc-kotlin service on whichever dispatcher the coroutine has moved to.

## Install

The sample is a grpc-kotlin service generated from this definition:

```protobuf
```
{src="src/main/proto/blog.proto"}

```kotlin
```
{src="src/main/kotlin/GrpcApp.kt" include-symbol="BlogGrpcService,blogGrpcServer"}

Three things happen in `blogGrpcServer`:

- A `WardenServerInterceptor` with a route priority stack. The first `WardenRoute` whose regular expression matches
  the whole of the method's full name decides whether the call is enforced or ignored. The full name is the service
  name with its package, a slash and the method, such as `blog.Blog/ReadArticle`. A call that matches nothing is
  enforced. The `ENFORCE` entry above is therefore redundant, and shows how to carve exceptions out of an ignored
  service.
- The interceptor is added to the server last. gRPC runs server interceptors in the reverse of the order they were
  added, so this puts Warden in front of every other interceptor and every service.
- The standard health service is registered like any other, and is closed like any other until the stack opens it.
  Nothing is exempt by default, the reflection service included: `grpc\.reflection\..*` opens that one.

## Denials

An enforcement point reports a denial by throwing `NotAuthorizedException`, which gRPC on its own would turn into
`UNKNOWN`. The interceptor closes such a call with `PERMISSION_DENIED` and no description, whether the exception left
a suspending handler or a blocking one. Pass `notAuthorizedStatus` to choose the status yourself, including what the
denial's properties reveal:

```kotlin
WardenServerInterceptor(
    routePriorityStack = routes,
    notAuthorizedStatus = { denial -> Status.PERMISSION_DENIED.withDescription("Not Authorized") },
)
```

## Handlers that do not suspend

Warden's enforcement and decision points are `suspend` functions. A grpc-kotlin service suspends already and calls
them directly. A grpc-java service, written against `StreamObserver`, does not: `warded { }` runs a suspending block
from such a handler, as `runBlocking` does, and additionally carries the call into the coroutine so the enforcement
point still finds it after a `withContext` moved the work to another dispatcher. A bare `runBlocking` works only
while the coroutine stays on the thread gRPC called the handler on.

For code that does not suspend at all, `enforceAuthorizationBlocking`, `filterAuthorizationBlocking`,
`checkAuthorizedBlocking` and `checkAuthorizedBatchBlocking` are extension functions on the core interfaces that do
the same bridging for a single call.

If a grpc-java handler hands its work to an executor of its own, wrap the task with `Context.current().wrap(task)`,
as gRPC asks for any context-dependent work. Enforcement on a thread without the context still enforces, but cannot
mark the call, and the call is refused.

## Leaving methods open

Three ways: match the method in the route priority stack with `IGNORE`; call `unwarded()` inside the handler, as
`about` does; or attach the `Unwarded` interceptor to a whole service:

```kotlin
builder.addService(ServerInterceptors.intercept(AboutService(), Unwarded))
```

`unwarded()` and `Unwarded` apply only to calls passing through a `WardenServerInterceptor`, so they never open a
method by accident elsewhere.

## Testing

The in-process transport runs the real server, interceptors included, without a socket:

```kotlin
```
{src="src/test/kotlin/GrpcAppTest.kt" include-symbol="GrpcAppTest"}

## What the interceptor does not do

Authentication. The sample trusts a metadata entry; a real application resolves the caller with its own interceptor
and builds the subject from the principal. Warden only decides what that subject may do.

Per-message authorization. The interceptor checks that a call was authorized before it answered, once. A long-lived
stream whose later messages need their own decisions makes them with the enforcement point as it goes.

Guard what a client sends. The interceptor withholds what the server sends until the call is authorized, not what
it receives. A client-streaming or bidirectional handler should therefore enforce before it starts reading the
request stream, since a handler that reads first acts on messages nobody authorized.

Clients. The interceptor is for servers; a client is authorized by the server it calls.
