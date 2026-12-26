package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.client.WorkspaceId
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Real-mode end-to-end test of the MCP server against the live `:samples:cmp` desktop daemon.
 *
 * Mirrors the Python smoke under
 * [`mcp/scripts/real_e2e_smoke.py`](../../../../scripts/real_e2e_smoke.py) but as a JUnit-shaped
 * test so it integrates with `:mcp:check` once opted-in.
 *
 * **Skipped by default.** Pass `-Pmcp.real=true` to opt in. Cost: spawns a real desktop daemon
 * subprocess and runs `./gradlew :samples:cmp:compileKotlin` twice (~30s warm). Mutates
 * `samples/cmp/src/main/kotlin/com/example/samplecmp/Previews.kt` and reverts via `git checkout` —
 * only safe on a clean tree.
 *
 * **Preconditions checked on entry** (an under-prepared workstation gets a "do this first"
 * message):
 *
 * - `:samples:cmp:composePreviewDaemonStart` has been run with the daemon enabled, producing
 *   `samples/cmp/build/compose-previews/daemon-launch.json` with `"enabled": true`.
 * - `:samples:cmp:composePreviewDiscover` has been run, producing `previews.json` next to it.
 * - `:mcp:jar` and `:daemon:core:jar` have been built.
 * - The JVM running this test has both jars + their kotlinx runtime deps on `java.class.path`; the
 *   test reuses that same classpath when spawning the MCP server subprocess.
 *
 * **Asserts**:
 * 1. `before == revert` (byte-equal — `git checkout` restored the original render).
 * 2. `before != after` (the edit produced a visibly different render).
 */
val RealMcpEndToEndTest by
  testSuite(
    compartment = { TestCompartment.Sequential },
    testConfig =
      if (System.getProperty("composeai.mcp.real") == "true") TestConfig else TestConfig.disable(),
  ) {
    testFixture {
      object {
        val workdir =
          File(System.getProperty("composeai.mcp.workdir") ?: "/home/user/compose-ai-tools")

        val previewsKt =
          File(workdir, "samples/cmp/src/main/kotlin/com/example/samplecmp/Previews.kt")

        val descriptorJson = File(workdir, "samples/cmp/build/compose-previews/daemon-launch.json")

        val previewsJson = File(workdir, "samples/cmp/build/compose-previews/previews.json")

        init {
          check(workdir.isDirectory) {
            "workdir '${workdir.absolutePath}' does not exist."
          }
          check(descriptorJson.isFile && descriptorJson.readText().contains("\"enabled\": true")) {
            "'$descriptorJson' missing. Run " +
              "`./gradlew :samples:cmp:composePreviewDaemonStart` first; if the descriptor reports " +
              "`enabled: false`, set `composePreview { daemon { enabled = true } }` in the sample's " +
              "build.gradle.kts."
          }
          check(previewsJson.isFile) {
            "'$previewsJson' missing. Run " +
              "`./gradlew :samples:cmp:composePreviewDiscover` first."
          }
        }

        // The :mcp module's classes are on the test JVM's classpath either as a jar
        // (`mcp/build/libs/mcp-*.jar`) or as a classes directory
        // (`mcp/build/classes/kotlin/main`). Either is fine — we forward the same `java.class.path`
        // to the spawned subprocess.
        val mcpOnCp =
          System.getProperty("java.class.path").split(File.pathSeparator).any {
            it.contains("/mcp/build/")
          }

        init {
          check(mcpOnCp) {
            ":mcp output not on test runtime classpath. " +
              "Should be picked up automatically when running via `./gradlew :mcp:test -Pmcp.real=true`."
          }
        }

        // Workspace id is path-derived; recompute the same way `WorkspaceId.derive` does so the
        // subprocess we spawn comes up with the matching id, since `register_project` keys off
        // the canonical path → 8-char-sha256 prefix.
        val workspaceId: WorkspaceId = WorkspaceId.derive("compose-ai-tools", workdir)

        val previewUri: String =
          "compose-preview://${workspaceId.value}/_samples_cmp/" +
            "com.example.samplecmp.PreviewsKt.RedBoxPreview_Red Box"

        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        val process: Process =
          ProcessBuilder(javaBin, "-cp", classpath, "ee.schimke.composeai.mcp.DaemonMcpMain")
            .redirectErrorStream(false)
            .redirectInput(ProcessBuilder.Redirect.PIPE)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start()

        init {
          // Drain stderr in the background so the subprocess never wedges on a full pipe and so any
          // failures surface in the test log.
          Thread(
              {
                process.errorStream.bufferedReader().useLines { lines ->
                  lines.forEach { System.err.println("[mcp] $it") }
                }
              },
              "mcp-real-stderr",
            )
            .apply { isDaemon = true }
            .start()
        }

        val client: McpTestClient =
          McpTestClient(input = process.inputStream, output = process.outputStream)

        /**
         * Called by the test, not on creation, so that a failure here still tears the server down.
         */
        fun start() {
          client.initialize()
          client.callTool(
            "register_project",
            buildJsonObject {
              put("path", workdir.absolutePath)
              put("rootProjectName", "compose-ai-tools")
              putJsonArray("modules") { add(JsonPrimitive(":samples:cmp")) }
            },
          )
          client.callTool(
            "watch",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":samples:cmp")
            },
          )
          // Give the desktop daemon time to initialize + emit its initial discovery.
          Thread.sleep(2_000)
        }

        // -------------------------------------------------------------------------
        // Helpers
        // -------------------------------------------------------------------------

        fun readPreviewBytes(): ByteArray {
          val response =
            client.request(
              "resources/read",
              buildJsonObject { put("uri", previewUri) },
              timeoutMs = 60_000,
            )
          val contents =
            response["contents"]?.let { it as? kotlinx.serialization.json.JsonArray }
              ?: error("resources/read returned no contents")
          val first = contents.first().jsonObject
          val blob =
            first["blob"]?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.content
              ?: error("resources/read first content has no blob: $first")
          return Base64.getDecoder().decode(blob)
        }

        fun runGradle(vararg targets: String) {
          val cmd = listOf("./gradlew", *targets, "-q")
          val proc =
            ProcessBuilder(cmd)
              .directory(workdir)
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.PIPE)
              .start()
          val out = proc.inputStream.bufferedReader().readText()
          val ok = proc.waitFor(180, TimeUnit.SECONDS)
          if (!ok || proc.exitValue() != 0) {
            throw RuntimeException("gradle ${targets.joinToString(" ")} failed: $out")
          }
        }

        fun runGradleAndRead(target: String, revertFirst: Boolean): ByteArray {
          if (revertFirst) {
            ProcessBuilder(
                "git",
                "-C",
                workdir.absolutePath,
                "checkout",
                "--",
                previewsKt.absolutePath,
              )
              .redirectErrorStream(true)
              .start()
              .waitFor(10, TimeUnit.SECONDS)
          }
          runGradle(target)
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", previewsKt.absolutePath)
              put("kind", "source")
            },
          )
          Thread.sleep(1_000)
          return readPreviewBytes()
        }

        fun sha256(bytes: ByteArray): String =
          MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun tearDown() {
          // Always revert the source first; the subprocess teardown can fail later without losing
          // user changes.
          runCatching {
            val proc =
              ProcessBuilder(
                  "git",
                  "-C",
                  workdir.absolutePath,
                  "checkout",
                  "--",
                  previewsKt.absolutePath,
                )
                .redirectErrorStream(true)
                .start()
            proc.waitFor(10, TimeUnit.SECONDS)
          }
          runCatching { client.close() }
          runCatching { process.outputStream.close() }
          runCatching { process.inputStream.close() }
          if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
          }
        }
      }
    }
      .closeWith {
        tearDown()
      }
      .asContextForEach {
        test("edit recompile notify revert round trip round trips") {
          start()
          val before = readPreviewBytes()

          // Mutate the source — change the literal "Red" displayed in the preview to "Edited".
          val original = previewsKt.readText()
          val mutated =
            original.replace(
              """Text("Red", color = Color.White)""",
              """Text("Edited", color = Color.White)""",
            )
          check(mutated != original) { "expected source-edit pattern not present in $previewsKt" }
          previewsKt.writeText(mutated)
          runGradle(":samples:cmp:compileKotlin")

          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", previewsKt.absolutePath)
              put("kind", "source")
            },
          )
          Thread.sleep(1_000)
          val after = readPreviewBytes()

          // Revert and recompile.
          val revert = runGradleAndRead(":samples:cmp:compileKotlin", revertFirst = true)

          // Verdict: the edit produced different bytes; the revert restored the originals.
          assertThat(sha256(after)).isNotEqualTo(sha256(before))
          assertThat(sha256(revert)).isEqualTo(sha256(before))
        }
      }
  }
