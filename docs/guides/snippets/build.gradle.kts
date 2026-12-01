import com.google.protobuf.gradle.id

plugins {
  id("buildsrc.convention.kotlin-jvm")
  // Generates the sample gRPC service from src/main/proto.
  alias(libs.plugins.protobuf)
}

description = "Code quoted by the guides, compiled and tested with the build; not published"

// The http4k sample needs the JDK that http4k 6 is compiled for.
kotlin { jvmToolchain(21) }

dependencies {
  implementation(project(":warden-core"))
  implementation(project(":warden-atts"))
  implementation(project(":warden-ktor3"))
  implementation(project(":warden-http4k6"))
  implementation(project(":warden-grpc1"))
  // http4k's websocket types, for the sample's websocket routes.
  implementation(libs.http4kRealtimeCore)
  implementation(project(":warden-springboot4-webflux"))
  // The sample Ktor application maps NotAuthorizedException to a status and serves a websocket.
  implementation(libs.ktorServerStatusPages)
  implementation(libs.ktorServerWebsockets)
  // The sample Spring Boot application is a WebFlux application with suspending handlers.
  implementation(libs.springBootStarterWebflux)
  // The sample gRPC server is a grpc-kotlin service with the standard health service beside it.
  implementation(libs.grpcProtobuf)
  implementation(libs.grpcStub)
  implementation(libs.grpcKotlinStub)
  implementation(libs.grpcServices)
  implementation(libs.protobufKotlin)
  implementation(kotlin("reflect"))

  testImplementation(libs.bundles.ktorTesting)
  testImplementation(libs.grpcInprocess)
  testImplementation(libs.springBootTest)
  testImplementation(libs.springTest)
  // Spring's JUnit extension needs Jupiter 6; kotlin-test alone would bring 5.
  testImplementation(libs.junitJupiter)
}

protobuf {
  protoc { artifact = libs.protoc.get().toString() }
  plugins {
    id("grpc") { artifact = libs.protocGenGrpcJava.get().toString() }
    id("grpckt") { artifact = "${libs.protocGenGrpcKotlin.get()}:jdk8@jar" }
  }
  generateProtoTasks {
    all().configureEach {
      plugins {
        id("grpc")
        id("grpckt")
      }
      builtins { id("kotlin") }
    }
  }
}
