# Roadmap

Status: backlog assembled on 2026-11-14 while reviving public maintenance; `0.5.0` is released and the publishing
pipeline in [`PUBLISHING_SETUP.md`](../PUBLISHING_SETUP.md) is in place. Current implementation rules live in
[`AGENTS.md`](../AGENTS.md).

## Library

1. **Member policies are not thread-safe.** `MemberExpressionPolicy` binds the current member into a mutable field on
   `MemberAttributeReference` while evaluating, so a `forAnyMember`/`forAllMembers` policy shared between concurrent
   requests (the normal case in a server) can read another request's member. Bind the member through a per-call
   reference instead; no public API needs to change.
2. **Dead Ktor API.** `wardedCall`/`unwardedCall` are `PipelineContext` extensions and do not compile inside Ktor 3
   route handlers, whose receiver is `RoutingContext`. Either provide `RoutingContext` overloads or remove them at the
   next major version.
3. **Denial properties are dropped.** When a deny policy fires, `DecisionPointLocal` returns an empty `Denied`, and
   `Not` discards the inner response's properties when flipping. Decide whether properties should flow through.
4. **Policy source sees the unenriched request.** `DecisionPointLocal` enriches the request but passes the original
   to `PolicySource.policies`. Documented as-is in the guides; decide whether sources should see enriched attributes.
5. **Informative decisions.** `Access.Granted`/`Denied` carry a `properties` map, but no built-in policy populates it,
   so a caller cannot tell which policy granted or denied. Decide the shape (policy names, matched expression) and
   populate it from `AllOf`/`AnyOf`/`ExpressionPolicy`.
6. **Policy naming and serialization.** Policies are plain objects with no identity. Naming them, and a stable
   serialized form, is the prerequisite for storing policies as data and for a remote `DecisionPoint`.
7. **Policy source matching.** `PolicySource.policies(request)` receives the request so a source can return a
   relevant subset, but `PolicySourceInMemory` ignores it. Provide an indexed in-memory source, or document the
   pattern for one.
8. **Ktor plugin tidy-up.** `KtorEnforcementPointException` is unused, `exit()` is a no-op, and `WARDEN_IGNORED` is
   public while `WARDEN_ENFORCED` is internal. Decide what is API and remove the rest at the next major version.
9. **Spring MVC adapter.** `warden-springboot4-webmvc` on the `warden-springboot4` base, mirroring the WebFlux
   filter with a servlet filter. `wardenCall()` already reads the request attribute Spring binds to the servlet
   thread, so the filter stores the `WardenCall` there. It must run on async dispatches too and judge the response on
   the final one, and decide at the first byte written rather than buffer. Suspending controllers lose the request
   once the coroutine leaves the servlet thread, as in http4k, so a `warded {}` bridge is needed there. The websocket pieces of the WebFlux adapter (`WardedWebSocketHandler`,
   a wrapping handshake handler) need an MVC counterpart. A
   `warden-ktor2` is only worth adding if someone asks for it.
10. **Server-sent events in http4k.** `SseHandler`s pass through neither `WardenFilter` nor `WardenWsFilter`. Add an
    `SseFilter` on the pattern of `WardenWsFilter`.
11. **WebFlux websockets on Tomcat and Jetty.** Handshake enforcement is tested against Reactor Netty only. The
    other upgrade strategies complete the response the same way, but need tests of their own.
12. **gRPC client-streaming and bidirectional calls are untested.** `WardenServerInterceptor` judges them by the same
    rule as the other call shapes, at the first message the server sends or at an `OK` close, but only unary and
    server-streaming calls have tests, for grpc-java and grpc-kotlin handlers alike.
13. **gRPC inbound messages are not guarded.** The interceptor only withholds what the server sends, so a
    client-streaming or bidirectional handler that never enforces still receives and can act on every client message,
    and is refused only when it replies or closes with `OK`. That is the guarantee the HTTP adapters give, but an
    inbound stream can stay open far longer than a request. Decide whether to withhold client messages after the
    first until the call is enforced or left open; the first has to be delivered, since a handler may need it to
    decide.
14. **No gRPC hook before the handler.** Websocket handlers have `beforeEach` in Ktor and `beforeHandshake` in
    WebFlux; a gRPC handler enforces at the top of its own body. Decide whether a per-service or per-method hook that
    runs before the handler starts is worth adding, for long-lived streams and for checks several methods share.
15. **Other gRPC stacks.** `warden-grpc1` covers servers that take grpc-java interceptors. Armeria's own gRPC
    service or Connect are only worth an adapter if someone asks, as is a client-side interceptor.

## Documentation

16. **Versioned documentation.** Keep the guides and API reference of earlier releases available once the API settles.
