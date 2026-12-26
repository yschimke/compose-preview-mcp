package ee.schimke.composeai.mcp

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.TestSession
import de.infix.testBalloon.framework.core.coroutineContext
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers

/**
 * Every test runs concurrently with every other, in real time. Suites that change something the
 * whole JVM shares ask for `compartment = { TestCompartment.Sequential }`.
 *
 * The tests block on sockets and pipes, so they run on IO threads: on `Dispatchers.Default` they
 * would hold the threads the servers under test answer on.
 */
class McpTestSession :
  TestSession(
    testConfig =
      DefaultConfiguration.coroutineContext(
          Dispatchers.IO.limitedParallelism(maxOf(4, Runtime.getRuntime().availableProcessors())),
        )
        .testScope(isEnabled = false),
    defaultCompartment = { TestCompartment.Concurrent },
  )

/** For a test that runs a shell script. */
val posixOnly: TestConfig =
  if (System.getProperty("os.name").orEmpty().startsWith("Windows")) TestConfig.disable()
  else TestConfig

/** A temporary directory for one test's fixture, deleted by [close]. */
class TempFolder : AutoCloseable {
  val root: File = Files.createTempDirectory("mcp-test").toFile()

  fun newFolder(): File = Files.createTempDirectory(root.toPath(), "folder").toFile()

  fun newFolder(vararg path: String): File =
    path.fold(root, ::File).also { check(it.mkdirs()) { "$it already exists" } }

  fun newFile(name: String): File =
    File(root, name).also { check(it.createNewFile()) { "$it already exists" } }

  override fun close() {
    root.deleteRecursively()
  }
}
