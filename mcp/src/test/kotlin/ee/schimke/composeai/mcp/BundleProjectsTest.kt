package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.File

/**
 * A packed preview bundle as a project: its own workspace, filled by `compose-preview bundle
 * prepare` (a fake runner here, writing what that command writes), with nothing to recompile.
 */
val BundleProjectsTest by testSuite {
  testFixture {
    object {
      val tmp = TempFolder()
      val launcher by lazy { tmp.newFile("compose-preview") }
      val cache by lazy { tmp.newFolder("cache") }

      fun bundle(): File = tmp.newFile("catalog.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    }
  }
    .closeWith {
      tmp.close()
    }
    .asContextForEach {
      test("a file or URL is a bundle source and a directory is not") {
        assertThat(BundleProjects.isBundleSource(bundle().absolutePath)).isTrue()
        assertThat(BundleProjects.isBundleSource("https://example.com/catalog.png")).isTrue()
        assertThat(BundleProjects.isBundleSource(tmp.newFolder("build").absolutePath)).isFalse()
        assertThat(BundleProjects.isBundleSource("catalog.png")).isFalse()
      }

      test("one bundle location has one workspace, which discovery treats as a build") {
        val source = bundle()
        val workspace = BundleProjects.workspaceFor(source.absolutePath, cache)
        assertThat(BundleProjects.workspaceFor(source.absolutePath, cache)).isEqualTo(workspace)
        assertThat(BundleProjects.workspaceFor("https://example.com/catalog.png", cache))
          .isNotEqualTo(workspace)
        assertThat(workspace.name).startsWith("catalog-")
        assertThat(BundleProjects.sourceOf(workspace)).isEqualTo(source.canonicalPath)
        assertThat(ProjectDiscovery.buildsFor(workspace)).containsExactly(workspace)
      }

      test(
        "a bundle repacked in place gets a fresh workspace, so its old extraction is not reused",
      ) {
        val source = bundle()
        val before = BundleProjects.workspaceFor(source.absolutePath, cache)
        source.writeBytes(byteArrayOf(1, 2, 3, 4))
        source.setLastModified(source.lastModified() + 2_000)

        val after = BundleProjects.workspaceFor(source.absolutePath, cache)

        assertThat(after).isNotEqualTo(before)
        assertThat(BundleProjects.sourceOf(after)).isEqualTo(source.canonicalPath)
        assertThat(BundleProjects.workspaceFor(source.absolutePath, cache)).isEqualTo(after)
      }

      test("bootstrap unpacks the bundle through the CLI") {
        val source = bundle()
        val workspace = BundleProjects.workspaceFor(source.absolutePath, cache)
        val cli = BundleProjectsFakeCli()
        val bootstrap = ProjectBootstrap(runner = cli, cli = { launcher })

        assertThat(bootstrap.ensurePrepared(workspace))
          .isInstanceOf(ProjectBootstrap.Outcome.Ready::class.java)
        assertThat(cli.calls.single())
          .containsExactly("bundle", "prepare", source.canonicalPath, "-o", workspace.absolutePath)
          .inOrder()
        assertThat(DescriptorProvider.indexDescriptorsByModulePath(workspace).keys)
          .containsExactly(":catalog")
        // Packed previews are fixed: nothing to rediscover, nothing to recompile.
        assertThat(bootstrap.rediscover(workspace)).isNull()
        val compiled =
          BuildSystemSourceCompiler(
              gradle = { _, _, _ -> error("a bundle has no Gradle build") },
              runner = cli,
              cli = { launcher },
            )
            .compile(workspace, ":catalog", emptyList())
        assertThat(compiled).isInstanceOf(SourceCompileOutcome.Unavailable::class.java)
        assertThat(cli.calls).hasSize(1)
      }

      test("a bundle the CLI cannot unpack says why") {
        val workspace = BundleProjects.workspaceFor(bundle().absolutePath, cache)
        val outcome =
          ProjectBootstrap(runner = BundleProjectsFakeCli(exitCode = 1), cli = { launcher })
            .ensurePrepared(workspace)
        assertThat((outcome as ProjectBootstrap.Outcome.NotPrepared).reason)
          .contains("bundle prepare: not a bundle")
      }
    }
}

/** Records calls; on success writes the descriptor where `bundle prepare -o` does. */
private class BundleProjectsFakeCli(val exitCode: Int = 0) : GradleTaskRunner {
  val calls = mutableListOf<List<String>>()

  override fun run(
    projectRoot: File,
    wrapper: File,
    arguments: List<String>,
    onLine: (String) -> Unit,
  ): GradleTaskRunner.Result {
    calls += arguments
    if (exitCode != 0) return GradleTaskRunner.Result(exitCode, "bundle prepare: not a bundle\n")
    val out = File(arguments[arguments.indexOf("-o") + 1], "build/compose-previews")
    out.mkdirs()
    File(out, "daemon-launch.json")
      .writeText(
        """{"schemaVersion":2,"modulePath":":catalog","variant":"desktop","enabled":true,""" +
          """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
          """"workingDirectory":"${out.path}","manifestPath":"previews.json"}""",
      )
    return GradleTaskRunner.Result(0, "")
  }
}
