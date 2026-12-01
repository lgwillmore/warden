plugins {
  id("buildsrc.convention.kotlin-jvm")
  id("buildsrc.convention.publish")
}

description =
    "Warden gRPC server interceptor for grpc-java 1: every call is enforced by an EnforcementPoint or explicitly left open"

dependencies {
  // Core and gRPC types appear in this module's public API.
  api(project(":warden-core"))
  api(libs.grpcApi)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.slf4jApi)

  testImplementation(libs.bundles.grpcTesting)
}
