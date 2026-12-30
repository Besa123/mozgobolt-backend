import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import io.gitlab.arturbosch.detekt.Detekt
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import org.jetbrains.exposed.v1.plugin.core.migration.VersionFormat
import org.jlleitschuh.gradle.ktlint.reporter.ReporterType

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(ktorLibs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.exposed)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
    alias(libs.plugins.sentry.gradle)
}

// Keep transitive versions reproducible; review updates before regenerating both files with
// --write-locks --write-verification-metadata sha256.
dependencyLocking {
    lockAllConfigurations()
}

group = "com.mozgobolt"
version = "1.0.0-SNAPSHOT"

application {
    mainClass = "com.mozgobolt.MainKt"
}

// The fat JAR exceeds the 65,535-entry 16-bit ZIP limit across runtime dependencies; enable ZIP64
// (natively supported on JDK 21) and merge META-INF/services so SPI providers don't overwrite each other.
tasks.named<ShadowJar>("shadowJar") {
    isZip64 = true
    mergeServiceFiles()
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Stamp the resolved project version into the runtime resource read by AppVersion (the Prometheus
// `version` common tag). The JAR manifest `Implementation-Version` is not available under the
// `application` plugin's `run` task, so a filtered resource is used instead. The version is captured
// at configuration time so the filter closure is serializable under the configuration cache.
tasks.processResources {
    val buildVersion = project.version.toString()
    inputs.property("version", buildVersion)
    filesMatching("build-info.properties") {
        filter { line -> line.replace("@version@", buildVersion) }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors.set(true)
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
            "-Xemit-jvm-type-annotations",
        )
    }
}

ktlint {
    version.set(libs.versions.ktlint.cli)
    verbose.set(true)
    outputToConsole.set(true)
    outputColorName.set("RED")
    ignoreFailures.set(false)
    enableExperimentalRules.set(true)

    reporters {
        reporter(ReporterType.PLAIN)
        reporter(ReporterType.CHECKSTYLE)
        reporter(ReporterType.SARIF)
    }

    filter {
        exclude("**/generated/**")
        include("**/kotlin/**")
    }
}

detekt {
    buildUponDefaultConfig = true
    allRules = true
    config.setFrom("$projectDir/config/detekt.yml")
    parallel = true
    ignoreFailures = false
    basePath = projectDir.toString()
}

tasks.withType<Detekt>().configureEach {
    jvmTarget = "21"
    reports {
        html.required.set(true)
        xml.required.set(false)
        sarif.required.set(true)
        md.required.set(false)
    }
}

tasks.withType<io.gitlab.arturbosch.detekt.DetektCreateBaselineTask>().configureEach {
    jvmTarget = "21"
}

tasks.withType<Test>().configureEach {
    // Argon2id hashes allocate 64 MiB each; concurrent auth tests plus Kover need >512 MiB default heap.
    maxHeapSize = "2g"
}

tasks.named("check") {
    dependsOn("detektMain", "detektTest")
}

kover {
    reports {
        verify {
            rule {
                minBound(92, CoverageUnit.LINE)
                minBound(62, CoverageUnit.BRANCH)
            }
        }
    }
}

sentry {
    val sentryAuthToken = readLocalSecret("SENTRY_AUTH_TOKEN")
    includeSourceContext.set(!sentryAuthToken.isNullOrBlank())
    // We pin sentry-logback ourselves via the version catalog. Auto-installation would inject the
    // plugin's bundled SDK into every configuration that has Logback on its classpath (including
    // the `ktlint` tool configuration), which fights dependency locking and downgrades the SDK.
    autoInstallation {
        enabled.set(false)
    }
    org.set("molnar-balazs")
    projectName.set("mozgobolt-backend")
    authToken.set(sentryAuthToken)
}

exposed {
    migrations {
        tablesPackages.set(
            listOf(
                "com.mozgobolt.core.data.audit.database",
                "com.mozgobolt.core.data.idempotency.database",
                "com.mozgobolt.core.data.media.database",
                "com.mozgobolt.feature.company.data.database",
                "com.mozgobolt.feature.companyFavorite.data.database",
                "com.mozgobolt.feature.compliance.data.database",
                "com.mozgobolt.feature.deviceInstallation.data.database",
                "com.mozgobolt.feature.moderation.data.database",
                "com.mozgobolt.feature.proximityNotification.data.database",
                "com.mozgobolt.feature.savedLocation.data.database",
                "com.mozgobolt.feature.sync.data.database",
                "com.mozgobolt.feature.user.data.database",
                "com.mozgobolt.feature.vehicle.data.database",
                "com.mozgobolt.feature.vehicleAssignment.data.database",
                "com.mozgobolt.feature.vehiclePing.data.database",
                "com.mozgobolt.feature.vehicleTracking.data.database",
            ),
        )
        testContainersImageName.set("postgres:18-alpine")
        fileDirectory.set(layout.projectDirectory.dir("src/main/resources/db/migration"))
        filePrefix.set("V")
        fileVersionFormat.set(VersionFormat.MAJOR_ONLY)
        fileSeparator.set("__")
        useUpperCaseDescription.set(false)
        fileExtension.set(".sql")
    }
}

tasks.named("generateMigrations") {
    dependsOn(tasks.classes)
}

tasks.register<JavaExec>("seedLiveLoadTestData") {
    group = "verification"
    description = "Seed test-only vendor, vehicle, assignment, and buyer accounts in a disposable *_loadtest database."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mozgobolt.loadtest.SeedLiveLoadDataKt")
    workingDir = projectDir
}

tasks.register<JavaExec>("runSecurityProbes") {
    group = "verification"
    description =
        "Run the OWASP API Security Top 10-shaped probe suite against a local app. Args: [baseUrl] [reportPath]."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mozgobolt.securityprobe.SecurityProbeRunnerKt")
    workingDir = projectDir
}

tasks.register<JavaExec>("runLiveLoadTest") {
    group = "verification"
    description =
        "Run the live-location workload against a local app; optionally split viewers with --node-b-url."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mozgobolt.loadtest.LiveWorkloadKt")
    workingDir = projectDir
}

dependencies {
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.netty)
    implementation(ktorLibs.server.bodyLimit)
    implementation(ktorLibs.server.di)
    implementation(ktorLibs.server.resources)
    implementation(ktorLibs.server.autoHeadResponse)
    implementation(ktorLibs.server.requestValidation)
    implementation(ktorLibs.server.rateLimit)
    implementation(ktorLibs.server.contentNegotiation)
    implementation(ktorLibs.serialization.kotlinx.json)
    implementation(ktorLibs.server.auth)
    implementation(ktorLibs.server.auth.jwt)
    implementation(ktorLibs.server.statusPages)
    implementation(ktorLibs.server.callLogging)
    implementation(ktorLibs.server.callId)
    implementation(ktorLibs.server.cors)
    implementation(ktorLibs.server.defaultHeaders)
    implementation(ktorLibs.server.forwardedHeader)
    implementation(ktorLibs.server.sse)
    implementation(ktorLibs.server.metrics.micrometer)

    implementation(libs.logback.classic)
    implementation(libs.kotlin.logging)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.sentry.logback)
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.java.time)
    implementation(libs.postgresql)
    implementation(libs.hikariCP)
    implementation(libs.dotenv)
    implementation(libs.password4j)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.resend)
    implementation(libs.resilience4j.kotlin)
    implementation(libs.resilience4j.retry)
    implementation(libs.resilience4j.circuitbreaker)
    implementation(libs.resilience4j.bulkhead)
    implementation(libs.resilience4j.timelimiter)
    implementation(libs.thumbnailator)
    implementation(libs.clamav.client)
    implementation(libs.aws.sdk.s3)
    implementation(libs.aws.sdk.url.connection.client)
    implementation(libs.h3)
    implementation(libs.libphonenumber)
    implementation(libs.firebase.admin)
    implementation(libs.pubnub.kotlin)
    implementation(libs.lettuce.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.swagger.ui.dist)

    constraints {
        // Patch transitive Jackson 3.0.1 CVEs from logstash-logback-encoder 9.0 and org.json CVE-2026-59171.
        implementation(libs.jackson3.bom)
        implementation(libs.jackson3.core)
        implementation(libs.jackson3.databind)
        implementation(libs.org.json)
    }

    detektPlugins(libs.kotlin.security.scanner.core)

    testImplementation(kotlin("test"))
    testImplementation(ktorLibs.server.testHost)
    testImplementation(ktorLibs.client.core)
    testImplementation(ktorLibs.client.cio)
    testImplementation(libs.testcontainers.core)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.s3mock.testcontainers)
    testImplementation(libs.konsist)
}

private fun readLocalSecret(key: String): String? = System.getenv(key)
