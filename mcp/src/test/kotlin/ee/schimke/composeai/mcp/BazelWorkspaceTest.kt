package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.DaemonLaunchDescriptor
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json

/**
 * A Bazel-family workspace is a build MCP accepts, prepared and rebuilt by the compose-preview CLI
 * (`compose-preview bazel prepare`). The CLI is replaced by a fake runner that writes what the
 * normal surface writes, so these cover the routing, not a Bazel build.
 */
val BazelWorkspaceTest by testSuite {
  testFixture {
    object {
      val tmp = TempFolder()
      val launcher by lazy { tmp.newFile("compose-preview") }

      /** #95: Bazel's errors come before the CLI's summary line in the merged output. */
      val bazelFailure =
        """
        INFO: Analyzed target //app/ui:lib (0 packages loaded, 0 targets configured).
        ERROR: /ws/app/ui/BUILD.bazel:3:11: Compiling Kotlin to JVM //app/ui:lib failed: (Exit 1)
        app/ui/Greeting.kt:7:5: error: unresolved reference 'Txt'.
        INFO: Elapsed time: 1.2s
        FAILED: Build did NOT complete successfully
        compose-preview bazel: Build command exited 1: bazel build //app/ui:lib
        """
          .trimIndent()

      fun workspace(): File =
        tmp.newFolder("ws").canonicalFile.apply {
          File(this, "MODULE.bazel").writeText("module(name = \"w\")\n")
          File(this, "app/ui").mkdirs()
        }

      fun buckProject(): File =
        tmp.newFolder("buck").canonicalFile.apply {
          File(this, ".git").mkdirs()
          File(this, ".buckconfig").writeText("[cells]\n  root = .\n")
          File(this, "app/src").mkdirs()
          // A cell inside the project carries its own .buckconfig; it is not a root.
          File(this, "prelude").mkdirs()
          File(this, "prelude/.buckconfig").writeText("")
        }
    }
  }
    .closeWith {
      tmp.close()
    }
    .asContextForEach {
      test("a Bazel workspace is a build, found from inside it and from its parent") {
        val ws = workspace()
        assertThat(ProjectDiscovery.isBazelWorkspace(ws)).isTrue()
        assertThat(ProjectDiscovery.buildsFor(File(ws, "app/ui"))).containsExactly(ws)
        assertThat(ProjectDiscovery.buildsFor(ws.parentFile)).contains(ws)
      }

      test("a staged bazel prepare --out directory is a Bazel-family build") {
        val staged = tmp.newFolder("staged")
        File(staged, "build/compose-previews").mkdirs()
        assertThat(ProjectDiscovery.isBazelWorkspace(staged)).isFalse()
        File(staged, ProjectDiscovery.STAGED_PREPARE_ORIGIN).apply {
          parentFile.mkdirs()
          writeText("""{"workspace":"/ws","args":["prepare"]}""")
        }
        assertThat(ProjectDiscovery.isBazelWorkspace(staged)).isTrue()
        assertThat(ProjectDiscovery.isBuild(staged)).isTrue()
        // Refreshed by handing the CLI the staged directory, which replays the recorded prepare.
        assertThat(ProjectBootstrap.bazelPrepare(staged))
          .containsAtLeast("bazel", "prepare", "--project", staged.absolutePath)
          .inOrder()
      }

      test("a Gradle build with a WORKSPACE file stays a Gradle build") {
        val ws = workspace()
        File(ws, "settings.gradle.kts").writeText("")
        assertThat(ProjectDiscovery.isBazelWorkspace(ws)).isFalse()
      }

      test("bazel output links are never searched") {
        val ws = workspace()
        // What `bazel-out` would hold if it were walked: a copy of the workspace's own descriptor.
        File(ws, "bazel-out/k8/build/compose-previews").apply {
          mkdirs()
          File(this, "daemon-launch.json").writeText(DESCRIPTOR)
        }
        File(ws, "bazel-ws/nested").mkdirs()
        File(ws, "bazel-ws/nested/settings.gradle.kts").writeText("")
        assertThat(ProjectDiscovery.buildsFor(ws)).containsExactly(ws)
        assertThat(DescriptorProvider.indexDescriptorsByModulePath(ws)).isEmpty()
      }

      test("symlinked output roots with a custom prefix are never searched") {
        val ws = workspace()
        // `--symlink_prefix=out-` names the convenience links `out-bin`, `out-ws`, …: not
        // `bazel-*`.
        val execroot =
          tmp.newFolder("execroot").canonicalFile.apply {
            File(this, "k8/build/compose-previews").apply {
              mkdirs()
              File(this, "daemon-launch.json").writeText(DESCRIPTOR)
            }
            File(this, "nested").mkdirs()
            File(this, "nested/settings.gradle.kts").writeText("")
          }
        Files.createSymbolicLink(File(ws, "out-ws").toPath(), execroot.toPath())
        assertThat(DescriptorProvider.indexDescriptorsByModulePath(ws)).isEmpty()
        // The workspace root itself is walked even when it is reached through a symlink.
        val linkedRoot =
          File(tmp.root, "linked-ws").apply { Files.createSymbolicLink(toPath(), ws.toPath()) }
        File(ws, ".compose-preview/outputs/abc/build/compose-previews").apply {
          mkdirs()
          File(this, "daemon-launch.json").writeText(DESCRIPTOR)
        }
        assertThat(DescriptorProvider.indexDescriptorsByModulePath(linkedRoot)).hasSize(1)
      }

      test("a blazerc alone does not make a Bazel workspace") {
        val dir = tmp.newFolder("blazerc-only").canonicalFile
        File(dir, ".blazerc").writeText("build --symlink_prefix=out-\n")
        assertThat(ProjectDiscovery.isBazelWorkspace(dir)).isFalse()
        assertThat(ProjectDiscovery.isBuild(dir)).isFalse()
      }

      test("bootstrap runs compose-preview bazel prepare, not Gradle") {
        val ws = workspace()
        val cli = FakeCli()
        val outcome = ProjectBootstrap(runner = cli, cli = { launcher }).ensurePrepared(ws)

        assertThat(outcome).isInstanceOf(ProjectBootstrap.Outcome.Ready::class.java)
        val (wrapper, arguments) = cli.calls.single()
        assertThat(wrapper).isEqualTo(launcher)
        assertThat(arguments)
          .containsAtLeast("bazel", "prepare", "--project", ws.absolutePath)
          .inOrder()
      }

      test("bootstrap names the missing CLI and the failing build") {
        val ws = workspace()
        val missing = ProjectBootstrap(runner = FakeCli(), cli = { null }).ensurePrepared(ws)
        assertThat((missing as ProjectBootstrap.Outcome.NotPrepared).reason)
          .contains("no compose-preview launcher")

        val failed =
          ProjectBootstrap(runner = FakeCli(exitCode = 1), cli = { launcher }).ensurePrepared(ws)
        assertThat((failed as ProjectBootstrap.Outcome.NotPrepared).reason)
          .contains("ERROR: build failed")
      }

      test("a failed bazel prepare keeps the error lines, not only the last one") {
        val ws = workspace()
        val cli = FakeCli(exitCode = 1, failureOutput = bazelFailure)
        val gradle = SourceCompiler { _, _, _ ->
          error("Gradle must not compile a Bazel workspace")
        }
        val outcome =
          BuildSystemSourceCompiler(gradle = gradle, runner = cli, cli = { launcher })
            .compile(ws, "//app/ui:lib", listOf(File(ws, "app/ui/Greeting.kt")))

        val reason = (outcome as SourceCompileOutcome.Failed).reason
        assertThat(reason).contains("ERROR: /ws/app/ui/BUILD.bazel:3:11")
        assertThat(reason).contains("error: unresolved reference 'Txt'")
        assertThat(reason).contains("FAILED: Build did NOT complete successfully")
        assertThat(reason).contains("Build command exited 1")
        assertThat(reason).doesNotContain("Elapsed time")

        val bootstrap =
          ProjectBootstrap(
              runner = FakeCli(exitCode = 1, failureOutput = bazelFailure),
              cli = { launcher },
            )
            .ensurePrepared(ws)
        assertThat((bootstrap as ProjectBootstrap.Outcome.NotPrepared).reason)
          .contains("error: unresolved reference 'Txt'")
      }

      test("a failure summary without diagnostics keeps the last ten lines") {
        val output = (1..15).joinToString("\n") { "line $it" }
        val summary = CommandFailure.summarize(output)
        assertThat(summary.lines()).hasSize(10)
        assertThat(summary.lines().first()).isEqualTo("line 6")
        assertThat(summary.lines().last()).isEqualTo("line 15")
        assertThat(CommandFailure.summarize("\n  \n")).isEqualTo("no output")
      }

      test("the source compiler rebuilds the daemon's label through the CLI") {
        val ws = workspace()
        val cli = FakeCli()
        val gradle = SourceCompiler { _, _, _ ->
          error("Gradle must not compile a Bazel workspace")
        }
        val compiler = BuildSystemSourceCompiler(gradle = gradle, runner = cli, cli = { launcher })

        val outcome = compiler.compile(ws, "//app/ui:lib", listOf(File(ws, "app/ui/Greeting.kt")))

        assertThat(outcome).isInstanceOf(SourceCompileOutcome.Ok::class.java)
        val arguments = cli.calls.single().second
        assertThat(arguments[arguments.indexOf("--target") + 1]).isEqualTo("//app/ui:lib")
      }

      test("the source compiler leaves Gradle builds to Gradle") {
        val gradleBuild =
          tmp.newFolder("gradle").apply { File(this, "settings.gradle.kts").writeText("") }
        var compiled = false
        val gradle = SourceCompiler { _, _, _ ->
          compiled = true
          SourceCompileOutcome.Ok(0)
        }
        val compiler =
          BuildSystemSourceCompiler(gradle = gradle, runner = FakeCli(), cli = { launcher })
        compiler.compile(gradleBuild, ":app", emptyList())
        assertThat(compiled).isTrue()
      }

      test("a Buck2 project is a build at its outermost buckconfig, not at a cell") {
        val project = buckProject()
        assertThat(ProjectDiscovery.isBuckProject(project)).isTrue()
        assertThat(ProjectDiscovery.isBuckProject(File(project, "prelude"))).isFalse()
        assertThat(ProjectDiscovery.isBazelWorkspace(project)).isTrue()
        assertThat(ProjectDiscovery.buildsFor(File(project, "app/src"))).containsExactly(project)
        File(project, "buck-out/v2/nested").mkdirs()
        File(project, "buck-out/v2/nested/settings.gradle.kts").writeText("")
        assertThat(ProjectDiscovery.buildsBelow(project)).isEmpty()
      }

      test("a Buck2 project is prepared and rebuilt with --build-system buck") {
        val project = buckProject()
        val cli = FakeCli()
        assertThat(ProjectBootstrap(runner = cli, cli = { launcher }).ensurePrepared(project))
          .isInstanceOf(ProjectBootstrap.Outcome.Ready::class.java)
        assertThat(cli.calls.single().second).containsAtLeast("--build-system", "buck").inOrder()

        val gradle = SourceCompiler { _, _, _ -> error("Gradle must not compile a Buck2 project") }
        BuildSystemSourceCompiler(gradle = gradle, runner = cli, cli = { launcher })
          .compile(project, "root//app:app", emptyList())
        val rebuild = cli.calls.last().second
        assertThat(rebuild[rebuild.indexOf("--target") + 1]).isEqualTo("root//app:app")
        assertThat(rebuild).containsAtLeast("--build-system", "buck").inOrder()
      }

      test("cell-qualified Buck2 labels are labels, Gradle paths are not") {
        assertThat(PreviewUri.isBazelLabel("root//app:app")).isTrue()
        assertThat(PreviewUri.isBazelLabel("//app:app")).isTrue()
        assertThat(PreviewUri.isBazelLabel("@vendor//app:lib")).isTrue()
        assertThat(PreviewUri.isBazelLabel(":app:ui")).isFalse()
        assertThat(PreviewUri.isBazelLabel("app/ui//x")).isFalse()
        assertThat(PreviewUri.decodeModule(PreviewUri.encodeModule("root//app:app")))
          .isEqualTo("root//app:app")
      }
    }
}

/** Records calls; on success writes the descriptor where `bazel prepare` does. */
private class FakeCli(
  val exitCode: Int = 0,
  val failureOutput: String = "ERROR: build failed\n",
) : GradleTaskRunner {
  val calls = mutableListOf<Pair<File, List<String>>>()

  override fun run(
    projectRoot: File,
    wrapper: File,
    arguments: List<String>,
    onLine: (String) -> Unit,
  ): GradleTaskRunner.Result {
    calls += wrapper to arguments
    if (exitCode != 0) return GradleTaskRunner.Result(exitCode, failureOutput)
    File(projectRoot, ".compose-preview/outputs/abc/build/compose-previews").apply {
      mkdirs()
      File(this, "daemon-launch.json").writeText(DESCRIPTOR)
    }
    return GradleTaskRunner.Result(0, "")
  }
}

private val DESCRIPTOR = Json {
  encodeDefaults = true
}
  .encodeToString(
    DaemonLaunchDescriptor.serializer(),
    DaemonLaunchDescriptor(
      schemaVersion = 2,
      modulePath = "//app/ui:lib",
      variant = "",
      enabled = true,
      mainClass = "ee.schimke.composeai.daemon.DaemonMain",
      classpath = emptyList(),
      jvmArgs = emptyList(),
      systemProperties = emptyMap(),
      workingDirectory = ".",
      manifestPath = "previews.json",
    ),
  )
