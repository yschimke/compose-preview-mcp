package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.mcp.protocol.CallToolResult
import ee.schimke.composeai.mcp.protocol.ContentBlock
import ee.schimke.composeai.mcp.protocol.ResourceContents
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * [SimulatorMcp] against a stand-in for `compose-preview launch --control stdio`
 * (`android-simulator`): a shell script that speaks the protocol (a `ready` event, then one reply
 * per command line, with an event before a `tap` and an error for `explode`), so the tools are
 * tested without a JVM or an APK.
 */
val SimulatorMcpTest by testSuite {
  testFixture {
    object {
      val tmp = TempFolder()
      val started = mutableListOf<List<String>>()

      val fake =
        """
        echo "starting" >&2
        echo '{"event":"ready","package":"com.example","width":540,"height":960}'
        while IFS= read -r line; do
          id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
          cmd=$(printf '%s' "${'$'}line" | sed -n 's/.*"cmd":"\([^"]*\)".*/\1/p')
          case "${'$'}cmd" in
            tap)
              echo '{"event":"activity","state":"resumed","activity":"com.example.Next"}'
              echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"x\":1,\"y\":2}}" ;;
            screenshot)
              echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"width\":540,\"height\":960,\"png\":\"iVBORw0KGgo=\"}}" ;;
            restart|update|reload)
              echo '{"event":"restarted","reason":"restart"}'
              echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"totalMs\":5,\"sent\":${'$'}line}}" ;;
            explode)
              echo "app threw" >&2
              echo "{\"id\":${'$'}id,\"ok\":false,\"error\":\"java.lang.IllegalStateException: boom\"}" ;;
            *)
              echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"cmd\":\"${'$'}cmd\"}}" ;;
          esac
        done
        """
          .trimIndent()

      val mcp =
        SimulatorMcp(
          start = { args, _ ->
            started += args
            ProcessBuilder("bash", "-c", fake).start()
          },
          readyTimeoutMs = 10_000,
          commandTimeoutMs = 10_000,
          bridgeFile = null,
        )

      /** `launch --adb`'s stand-in: the device event, a system boot, then the APK installed. */
      val adbFake =
        """
        echo '{"event":"device","serial":"emulator-5556","adbPort":5557,"consolePort":5556,"grpcPort":8556,"avd":"Compose_Preview_Phone","formFactor":"phone"}'
        echo '{"event":"ready","package":"ee.schimke.composeai.simulator.system"}'
        echo '{"event":"ready","package":"com.example"}'
        echo '{"event":"installed","package":"com.example"}'
        while IFS= read -r line; do :; done
        """
          .trimIndent()

      suspend fun call(name: String, args: JsonObject): CallToolResult = mcp.handle(name, args)!!

      fun apk(): File = tmp.newFile("app.apk").apply { writeText("not really an apk") }

      /**
       * A simulator whose reload reports `mode`: `classes`, or `unchanged` for a `compile:false`
       * reload when [fastFindsNothing] (the preview build compiled a module the app does not run).
       */
      fun reloadingMcp(
        precompile: (List<String>) -> String?,
        fastFindsNothing: Boolean = false,
      ) =
        SimulatorMcp(
          start = { _, _ ->
            val fakeReload =
              """
              echo '{"event":"ready","package":"com.example","width":540,"height":960}'
              while IFS= read -r line; do
                id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                mode=classes
                case "${'$'}line" in *'"compile":false'*) [ "${'$'}FAST_UNCHANGED" = 1 ] && mode=unchanged ;; esac
                echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"mode\":\"${'$'}mode\",\"sent\":${'$'}line}}"
              done
              """
                .trimIndent()
            ProcessBuilder("bash", "-c", fakeReload)
              .apply { environment()["FAST_UNCHANGED"] = if (fastFindsNothing) "1" else "0" }
              .start()
          },
          readyTimeoutMs = 10_000,
          commandTimeoutMs = 10_000,
          precompile = precompile,
        )

      suspend fun reloadWithFiles(mcp: SimulatorMcp, files: List<String>): CallToolResult = run {
        val project = tmp.newFolder()
        mcp.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("project", project.path) })
        mcp.handle(
          SimulatorMcp.RELOAD,
          buildJsonObject {
            put("files", kotlinx.serialization.json.JsonArray(files.map { JsonPrimitive(it) }))
          },
        )!!
      }

      fun CallToolResult.sentCompile(): String? =
        structuredContent!!["sent"]!!.jsonObject["compile"]?.jsonPrimitive?.content

      fun adbMcp(
        script: String = adbFake,
        started: MutableList<List<String>> = mutableListOf(),
        adbCalls: MutableList<List<String>> = mutableListOf(),
        answer: (List<String>) -> SimulatorMcp.AdbRun = {
          SimulatorMcp.AdbRun(0, "ok\n".toByteArray(), "")
        },
      ) =
        SimulatorMcp(
          start = { it, _ ->
            started += it
            ProcessBuilder("bash", "-c", script).start()
          },
          readyTimeoutMs = 10_000,
          commandTimeoutMs = 10_000,
          adb = { args, _ ->
            adbCalls += args
            answer(args)
          },
        )
    }
  }
    .closeWith {
      mcp.shutdown()
      tmp.close()
    }
    .asContextForEach {
      test("launch starts the cli on the apk with the control channel and returns ready info") {
        val apk = apk()
        val result =
          call(
            SimulatorMcp.LAUNCH,
            buildJsonObject {
              put("apk", apk.path)
              put("headless", true)
              put("qualifiers", "+night")
              put("sdk", 34)
            },
          )

        assertThat(result.isError).isNull()
        assertThat(started.single())
          .containsExactly(
            "launch",
            apk.absolutePath,
            "--control",
            "stdio",
            "--headless",
            "--qualifiers",
            "+night",
            "--sdk",
            "34",
          )
          .inOrder()
        val structured = result.structuredContent!!
        assertThat(structured["simulator"]!!.jsonPrimitive.content).isEqualTo("sim-1")
        assertThat(structured["info"]!!.jsonObject["package"]!!.jsonPrimitive.content)
          .isEqualTo("com.example")
      }

      test("tools are listed as simulator and their android_simulator aliases are still answered") {
        val listed = mcp.toolDefs()
        assertThat(listed.map { it.name }).containsExactlyElementsIn(SimulatorMcp.TOOL_NAMES)
        for (tool in listed) {
          assertThat(tool.name).startsWith("simulator_")
          assertThat(tool.title).startsWith("Android simulator: ")
        }
        assertThat(SimulatorMcp.LEGACY_NAMES)
          .containsEntry("android_simulator_open", SimulatorMcp.OPEN)
        assertThat(SimulatorMcp.LEGACY_NAMES)
          .containsEntry("android_simulator_launch", SimulatorMcp.LAUNCH)

        // A host that still calls the previous android_simulator_* name reaches the same tool.
        val result = call("android_simulator_launch", buildJsonObject { put("apk", apk().path) })
        assertThat(result.isError).isNull()
        assertThat(started.single().first()).isEqualTo("launch")
        assertThat(call("android_simulator_stop", buildJsonObject {}).isError).isNull()
      }

      test("a window is the default, with the agent overlay unless asked otherwise") {
        val apk = apk()
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk.path) })
        assertThat(started.single()).containsNoneOf("--headless", "--hide-agent")
        mcp.shutdown()
        call(
          SimulatorMcp.LAUNCH,
          buildJsonObject {
            put("apk", apk.path)
            put("showAgent", false)
          },
        )
        assertThat(started.last()).contains("--hide-agent")
      }

      test("an agent data layer and a fingerprint pass through to the launch") {
        val apk = apk()
        call(
          SimulatorMcp.LAUNCH,
          buildJsonObject {
            put("apk", apk.path)
            put("dataLayer", "agent")
            put("fingerprint", "google/sim/sim:16/X/1:user/release-keys")
          },
        )
        assertThat(started.single())
          .containsAtLeast(
            "--data-layer",
            "agent",
            "--fingerprint",
            "google/sim/sim:16/X/1:user/release-keys",
          )
          .inOrder()
      }

      test("a Play services state passes through to the launch") {
        call(
          SimulatorMcp.LAUNCH,
          buildJsonObject {
            put("apk", apk().path)
            put("playServices", "none")
          },
        )
        assertThat(started.single()).containsAtLeast("--play-services", "none").inOrder()
      }

      test("a home screen and its widgets pass through to the launch") {
        call(
          SimulatorMcp.LAUNCH,
          buildJsonObject {
            put("apk", apk().path)
            put("launcher", true)
            put(
              "widgets",
              buildJsonArray {
                add("WeatherAppWidgetReceiver")
                add("TaskListWidgetReceiver")
              },
            )
          },
        )
        assertThat(started.single())
          .containsAtLeast(
            "--launcher",
            "--widget",
            "WeatherAppWidgetReceiver",
            "--widget",
            "TaskListWidgetReceiver",
          )
          .inOrder()
      }

      test("Wear tiles pass through to the launch") {
        call(
          SimulatorMcp.LAUNCH,
          buildJsonObject {
            put("apk", apk().path)
            put("tiles", buildJsonArray { add("GoalsTileService") })
          },
        )
        assertThat(started.single()).containsAtLeast("--tile", "GoalsTileService").inOrder()
      }

      test("the command schema has the Wear system UI's commands and arguments") {
        val command = mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }
        val properties = command.inputSchema.jsonObject["properties"]!!.jsonObject
        val cmds =
          properties["cmd"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(cmds)
          .containsAtLeast(
            "launcher",
            "notifications",
            "notification",
            "ongoing",
            "tiles",
            "health",
            "quickSettings",
            "rotary",
          )
        assertThat(properties.keys)
          .containsAtLeast("component", "label", "heartRate", "heartRateAccuracy", "delta", "count")
      }

      test("the command schema has the home screen's commands and widget actions") {
        val command = mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }
        val properties = command.inputSchema.jsonObject["properties"]!!.jsonObject
        val cmds =
          properties["cmd"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(cmds)
          .containsAtLeast("home", "drawer", "shortcuts", "shortcut", "widgets", "widget", "picker")
        val actions =
          properties["action"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(actions)
          .containsAtLeast(
            "add",
            "remove",
            "resize",
            "update",
            "reconfigure",
            "pin",
            "open",
            "close",
          )
        assertThat(actions).containsAtLeast("connect", "reply")
        assertThat(properties.keys)
          .containsAtLeast("provider", "widgetId", "spanX", "spanY", "shortcutId")
      }

      test("the command schema accepts the screen and Play services states") {
        val command = mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }
        val properties = command.inputSchema.jsonObject["properties"]!!.jsonObject
        val cmds =
          properties["cmd"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(cmds).containsAtLeast("screen", "playServices")
        val states =
          properties["state"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(states)
          .containsExactly(
            "on",
            "ambient",
            "off",
            "installed",
            "none",
            "outdated",
            "disabled",
            "invalid",
          )
      }

      test("commands return results and the events the app produced") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })

        val tap =
          call(
            SimulatorMcp.COMMAND,
            buildJsonObject {
              put("cmd", "tap")
              put("text", "Open")
            },
          )

        assertThat(tap.isError).isNull()
        val structured = tap.structuredContent!!
        assertThat(structured["result"]!!.jsonObject["x"]!!.jsonPrimitive.content).isEqualTo("1")
        val events = structured["events"]!!.jsonArray
        assertThat(events.single().jsonObject["activity"]!!.jsonPrimitive.content)
          .isEqualTo("com.example.Next")
        // Drained: the next call reports only new events.
        val info = call(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "info") })
        assertThat(info.structuredContent!!["events"]!!.jsonArray).isEmpty()
      }

      test("a failed command is an error result carrying the simulator's message") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val result = call(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "explode") })
        assertThat(result.isError).isTrue()
        assertThat((result.content.first() as ContentBlock.Text).text).contains("boom")
      }

      test("screenshot returns the png as an image block") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val result = call(SimulatorMcp.SCREENSHOT, JsonObject(emptyMap()))
        val image = result.content.filterIsInstance<ContentBlock.Image>().single()
        assertThat(image.mimeType).isEqualTo("image/png")
        assertThat(image.data).isEqualTo("iVBORw0KGgo=")
        assertThat(result.structuredContent!!.containsKey("png")).isFalse()
      }

      test("two simulators must be named, and stop ends one") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", tmp.newFile("b.apk").path) })

        val ambiguous = call(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "info") })
        assertThat(ambiguous.isError).isTrue()
        assertThat((ambiguous.content.first() as ContentBlock.Text).text).contains("sim-1, sim-2")

        call(SimulatorMcp.STOP, buildJsonObject { put("simulator", "sim-1") })
        val only = call(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "info") })
        assertThat(only.isError).isNull()
      }

      test("a simulator that exits before ready reports its stderr") {
        val failing =
          SimulatorMcp(
            start = { _, _ ->
              ProcessBuilder("bash", "-c", "echo 'needs Java 21+' >&2; exit 1").start()
            },
            readyTimeoutMs = 10_000,
          )
        val result =
          failing.handle(
            SimulatorMcp.LAUNCH,
            buildJsonObject { put("apk", tmp.newFile("c.apk").path) },
          )!!
        assertThat(result.isError).isTrue()
        assertThat((result.content.first() as ContentBlock.Text).text).contains("needs Java 21+")
        // Its exit code, not "still running": stdout closes before the process is reaped.
        assertThat((result.content.first() as ContentBlock.Text).text).contains("exit 1")
        assertThat((result.content.first() as ContentBlock.Text).text)
          .doesNotContain("still running")
      }

      test("the CLI runs in the project, or the build holding the APK") {
        val project = tmp.newFolder("app")
        File(project, "settings.gradle.kts").writeText("")
        val apk = File(project, "app/build/outputs/apk/debug/app-debug.apk")
        apk.parentFile.mkdirs()
        apk.writeText("")
        val directories = mutableListOf<File?>()
        val recording =
          SimulatorMcp(
            start = { _, directory ->
              directories += directory
              ProcessBuilder("bash", "-c", fake).start()
            },
            readyTimeoutMs = 10_000,
          )
        recording.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("project", project.path) })
        recording.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk.path) })
        recording.handle(
          SimulatorMcp.LAUNCH,
          buildJsonObject { put("apk", tmp.newFile("loose.apk").path) },
        )
        recording.shutdown()
        assertThat(directories.map { it?.canonicalFile })
          .containsExactly(project.canonicalFile, project.canonicalFile, null)
          .inOrder()
      }

      test("a launch cancelled before ready closes its simulator") {
        val child = AtomicReference<Process>()
        val slow =
          SimulatorMcp(
            start = { _, _ ->
              ProcessBuilder("bash", "-c", "echo converting >&2; sleep 60").start().also(child::set)
            },
            readyTimeoutMs = 60_000,
          )
        runBlocking {
          val call = async {
            slow.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
          }
          while (child.get() == null) delay(20)
          delay(200)
          call.cancelAndJoin()
        }
        assertThat(child.get().isAlive).isFalse()
        // Nothing was registered, so no simulator answers.
        val result = slow.handle(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "info") })!!
        assertThat((result.content.first() as ContentBlock.Text).text).contains("No simulator")
      }

      test("a missing apk is refused before anything starts") {
        val result = call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", "/no/such.apk") })
        assertThat(result.isError).isTrue()
        assertThat(started).isEmpty()
      }

      test("a paired launch waits for both devices and keeps their log lines apart") {
        val pairedFake =
          """
          echo '[phone] I/App: phone up' >&2
          echo '{"device":"phone","event":"ready","package":"com.example"}'
          echo '[watch] I/App: watch up' >&2
          echo '{"device":"watch","event":"ready","package":"com.example.wear"}'
          while IFS= read -r line; do
            id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"device\":\"watch\",\"event\":\"activity\",\"state\":\"resumed\"}"
            echo "{\"device\":\"watch\",\"id\":${'$'}id,\"ok\":true,\"result\":{}}"
          done
          """
            .trimIndent()
        val args = mutableListOf<String>()
        val paired =
          SimulatorMcp(
            start = { it, _ ->
              args += it
              ProcessBuilder("bash", "-c", pairedFake).start()
            },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
            initialScreenshotTimeoutMs = 0L,
          )
        try {
          val watch = tmp.newFile("wear.apk")
          val launch =
            paired.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("apk", apk().path)
                put("pair", watch.path)
              },
            )!!
          assertThat(launch.isError).isNull()
          assertThat(args).containsAtLeast("--pair", watch.absolutePath).inOrder()
          val info = launch.structuredContent!!["info"]!!.jsonObject
          assertThat(info["watch"]!!.jsonObject["package"]!!.jsonPrimitive.content)
            .isEqualTo("com.example.wear")
          assertThat(info["phone"]!!.jsonObject["package"]!!.jsonPrimitive.content)
            .isEqualTo("com.example")

          val command =
            paired.handle(
              SimulatorMcp.COMMAND,
              buildJsonObject {
                put("cmd", "info")
                put("device", "watch")
              },
            )!!
          val event = command.structuredContent!!["events"]!!.jsonArray.single().jsonObject
          assertThat(event["device"]!!.jsonPrimitive.content).isEqualTo("watch")

          val logs = paired.handle(SimulatorMcp.LOGS, buildJsonObject { put("device", "watch") })!!
          assertThat(logs.structuredContent!!["lines"]!!.jsonArray.map { it.jsonPrimitive.content })
            .containsExactly("[watch] I/App: watch up")
        } finally {
          paired.shutdown()
        }
      }

      test(
        "a paired launch with qualified phone package names completes from launch event and filters phone logs",
      ) {
        val pairedFake =
          """
          echo '{"event":"launch","apps":["phone/com.example.debug","watch"]}'
          echo '[phone/com.example.debug] I/App: phone up' >&2
          echo '[phone2] I/App: other phone' >&2
          echo '{"device":"phone/com.example.debug","event":"ready","package":"com.example.debug"}'
          echo '[watch] I/App: watch up' >&2
          echo '{"device":"watch","event":"ready","package":"com.example.debug"}'
          while IFS= read -r line; do
            id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"device\":\"phone/com.example.debug\",\"id\":${'$'}id,\"ok\":true,\"result\":{}}"
          done
          """
            .trimIndent()
        val paired =
          SimulatorMcp(
            start = { _, _ -> ProcessBuilder("bash", "-c", pairedFake).start() },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
            initialScreenshotTimeoutMs = 0L,
          )
        try {
          val watch = tmp.newFile("wear-qualified.apk")
          val launch =
            paired.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("apk", apk().path)
                put("pair", watch.path)
              },
            )!!
          assertThat(launch.isError).isNull()
          val info = launch.structuredContent!!["info"]!!.jsonObject
          assertThat(info.keys).containsExactly("phone/com.example.debug", "watch")
          val meta = launch.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
          assertThat(meta["devices"]!!.jsonArray.map { it.jsonPrimitive.content })
            .containsExactly("phone/com.example.debug", "watch")
            .inOrder()

          // stderr is read asynchronously from stdout; wait until all three startup lines are
          // buffered
          // before asserting device-filtered results (including exclusion of [phone2] and [watch]).
          val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
          while (System.nanoTime() < deadline) {
            val all = paired.handle(SimulatorMcp.LOGS, buildJsonObject {})!!
            if (all.structuredContent!!["lines"]!!.jsonArray.size >= 3) break
            Thread.sleep(10)
          }

          val phoneLogs =
            paired.handle(SimulatorMcp.LOGS, buildJsonObject { put("device", "phone") })!!
          assertThat(
              phoneLogs.structuredContent!!["lines"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            .containsExactly("[phone/com.example.debug] I/App: phone up")

          val exactPhoneLogs =
            paired.handle(
              SimulatorMcp.LOGS,
              buildJsonObject { put("device", "phone/com.example.debug") },
            )!!
          assertThat(
              exactPhoneLogs.structuredContent!!["lines"]!!.jsonArray.map {
                it.jsonPrimitive.content
              },
            )
            .containsExactly("[phone/com.example.debug] I/App: phone up")
        } finally {
          paired.shutdown()
        }
      }

      test("restart and update are the cli's own commands, with their timings and events") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })

        val restart = call(SimulatorMcp.RESTART, buildJsonObject { put("keepData", false) })
        assertThat(restart.isError).isNull()
        val restarted = restart.structuredContent!!
        assertThat(restarted["totalMs"]!!.jsonPrimitive.content).isEqualTo("5")
        val sent = restarted["sent"]!!.jsonObject
        assertThat(sent["cmd"]!!.jsonPrimitive.content).isEqualTo("restart")
        assertThat(sent["keepData"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(
            restarted["events"]!!.jsonArray.single().jsonObject["event"]!!.jsonPrimitive.content,
          )
          .isEqualTo("restarted")

        val rebuilt = tmp.newFile("rebuilt.apk")
        val update = call(SimulatorMcp.UPDATE, buildJsonObject { put("apk", rebuilt.path) })
        assertThat(update.isError).isNull()
        val updateSent = update.structuredContent!!["sent"]!!.jsonObject
        assertThat(updateSent["cmd"]!!.jsonPrimitive.content).isEqualTo("update")
        assertThat(updateSent["apk"]!!.jsonPrimitive.content).isEqualTo(rebuilt.absolutePath)
      }

      test("update needs an apk that exists") {
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val missing = call(SimulatorMcp.UPDATE, buildJsonObject { put("apk", "/no/such.apk") })
        assertThat(missing.isError).isTrue()
        assertThat(call(SimulatorMcp.UPDATE, JsonObject(emptyMap())).isError).isTrue()
      }

      test("a launch from a project needs no apk, and reload is the cli's reload") {
        val project = tmp.newFolder("project")
        val launch =
          call(
            SimulatorMcp.LAUNCH,
            buildJsonObject {
              put("project", project.path)
              put("module", "phone")
              put("live", true)
              put(
                "gradleArgs",
                kotlinx.serialization.json.JsonArray(
                  listOf(kotlinx.serialization.json.JsonPrimitive("--max-workers=2")),
                ),
              )
            },
          )
        assertThat(launch.isError).isNull()
        assertThat(started.single())
          .containsExactly(
            "launch",
            "--project",
            project.absolutePath,
            "--module",
            "phone",
            "--live",
            "--gradle-arg",
            "--max-workers=2",
            "--control",
            "stdio",
          )
          .inOrder()

        val reload = call(SimulatorMcp.RELOAD, buildJsonObject { put("full", true) })
        assertThat(reload.isError).isNull()
        val sent = reload.structuredContent!!["sent"]!!.jsonObject
        assertThat(sent["cmd"]!!.jsonPrimitive.content).isEqualTo("reload")
        assertThat(sent["full"]!!.jsonPrimitive.content).isEqualTo("true")
      }

      test("a reload with files compiled by the preview build skips the cli's compile") {
        val asked = mutableListOf<List<String>>()
        val mcp =
          reloadingMcp(
            precompile = {
              asked += it
              null
            },
          )
        try {
          val reload = reloadWithFiles(mcp, listOf("/p/app/src/main/kotlin/Main.kt"))
          assertThat(reload.isError).isNull()
          assertThat(asked).containsExactly(listOf("/p/app/src/main/kotlin/Main.kt"))
          assertThat(reload.sentCompile()).isEqualTo("false")
          assertThat(reload.structuredContent!!["precompiled"]!!.jsonPrimitive.content)
            .isEqualTo("true")
          assertThat(reload.structuredContent!!["precompileSkipped"]).isNull()
        } finally {
          mcp.shutdown()
        }
      }

      test("a file the preview build could not compile reloads through gradle") {
        val mcp = reloadingMcp(precompile = { "strings.xml is not Kotlin or Java" })
        try {
          val reload = reloadWithFiles(mcp, listOf("/p/app/src/main/res/values/strings.xml"))
          assertThat(reload.isError).isNull()
          assertThat(reload.sentCompile()).isNull()
          assertThat(reload.structuredContent!!["precompiled"]!!.jsonPrimitive.content)
            .isEqualTo("false")
          assertThat(reload.structuredContent!!["precompileSkipped"]!!.jsonPrimitive.content)
            .isEqualTo("strings.xml is not Kotlin or Java")
        } finally {
          mcp.shutdown()
        }
      }

      test("a fast reload that finds nothing changed is retried through gradle") {
        val mcp = reloadingMcp(precompile = { null }, fastFindsNothing = true)
        try {
          val reload = reloadWithFiles(mcp, listOf("/p/lib/src/main/kotlin/Shared.kt"))
          assertThat(reload.isError).isNull()
          assertThat(reload.sentCompile()).isNull()
          assertThat(reload.structuredContent!!["mode"]!!.jsonPrimitive.content)
            .isEqualTo("classes")
          assertThat(reload.structuredContent!!["precompiled"]!!.jsonPrimitive.content)
            .isEqualTo("false")
          assertThat(reload.structuredContent!!["precompileSkipped"]!!.jsonPrimitive.content)
            .contains("changed nothing the app runs")
        } finally {
          mcp.shutdown()
        }
      }

      test("a preview build that throws reloads through gradle and says why") {
        val mcp = reloadingMcp(precompile = { throw IllegalStateException("daemon gone") })
        try {
          val reload = reloadWithFiles(mcp, listOf("/p/app/src/main/kotlin/Main.kt"))
          assertThat(reload.isError).isNull()
          assertThat(reload.sentCompile()).isNull()
          assertThat(reload.structuredContent!!["precompileSkipped"]!!.jsonPrimitive.content)
            .contains("daemon gone")
        } finally {
          mcp.shutdown()
        }
      }

      test("hotswap false is passed to the cli") {
        val mcp = reloadingMcp(precompile = { null })
        try {
          val reload = run {
            mcp.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject { put("project", tmp.newFolder().path) },
            )
            mcp.handle(SimulatorMcp.RELOAD, buildJsonObject { put("hotswap", false) })!!
          }
          assertThat(
              reload.structuredContent!!["sent"]!!.jsonObject["hotswap"]!!.jsonPrimitive.content,
            )
            .isEqualTo("false")
        } finally {
          mcp.shutdown()
        }
      }

      test("a reload without files never asks the preview build") {
        val mcp = reloadingMcp(precompile = { error("not asked") })
        try {
          val reload = run {
            mcp.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject { put("project", tmp.newFolder().path) },
            )
            mcp.handle(SimulatorMcp.RELOAD, JsonObject(emptyMap()))!!
          }
          assertThat(reload.isError).isNull()
          assertThat(reload.sentCompile()).isNull()
          assertThat(reload.structuredContent!!["precompiled"]).isNull()
        } finally {
          mcp.shutdown()
        }
      }

      test("a launch needs an apk or a project") {
        val result = call(SimulatorMcp.LAUNCH, JsonObject(emptyMap()))
        assertThat(result.isError).isTrue()
        assertThat(started).isEmpty()
      }

      test("an adb launch needs no apk and returns the device") {
        val started = mutableListOf<List<String>>()
        val device = adbMcp(started = started)
        try {
          val result =
            device.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("adb", true)
                put("formFactor", "wear")
              },
            )!!
          assertThat(result.isError).isNull()
          assertThat(started.single())
            .containsExactly("launch", "--adb", "--form-factor", "wear", "--control", "stdio")
            .inOrder()
          val serial = result.structuredContent!!["device"]!!.jsonObject["serial"]!!.jsonPrimitive
          assertThat(serial.content).isEqualTo("emulator-5556")
        } finally {
          device.shutdown()
        }
      }

      test("an adb launch with an apk answers once it is installed") {
        val device = adbMcp()
        try {
          val result =
            device.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("adb", true)
                put("apk", apk().path)
              },
            )!!
          assertThat(result.isError).isNull()
          assertThat(result.structuredContent!!["installed"]!!.jsonPrimitive.content)
            .isEqualTo("com.example")
        } finally {
          device.shutdown()
        }
      }

      test("an apk the device cannot install fails the launch") {
        val failing =
          adbMcp(
            script =
              """
              echo '{"event":"device","serial":"emulator-5554","adbPort":5555,"consolePort":5554}'
              echo '{"event":"ready","package":"ee.schimke.composeai.simulator.system"}'
              echo '{"event":"installFailed","apk":"x.apk","error":"invalid package name"}'
              while IFS= read -r line; do :; done
              """
                .trimIndent(),
          )
        try {
          val result =
            failing.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("adb", true)
                put("apk", apk().path)
              },
            )!!
          assertThat(result.isError).isTrue()
          assertThat((result.content.first() as ContentBlock.Text).text)
            .contains("invalid package name")
        } finally {
          failing.shutdown()
        }
      }

      test("android_simulator_adb runs adb against the device's serial") {
        val calls = mutableListOf<List<String>>()
        val device = adbMcp(adbCalls = calls)
        try {
          device.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("adb", true) })!!
          val result =
            device.handle(
              SimulatorMcp.ADB,
              buildJsonObject { put("command", "shell 'pm list packages' -3") },
            )!!
          assertThat(result.isError).isNull()
          assertThat(calls)
            .containsExactly(
              listOf("-s", "emulator-5556", "wait-for-device"),
              listOf("-s", "emulator-5556", "shell", "pm list packages", "-3"),
            )
            .inOrder()
          assertThat(result.structuredContent!!["stdout"]!!.jsonPrimitive.content).isEqualTo("ok\n")
        } finally {
          device.shutdown()
        }
      }

      test("android_simulator_adb writes stdout bytes to output and reports a failing exit") {
        val png =
          byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        val device =
          adbMcp(
            answer = { args ->
              when {
                "screencap" in args -> SimulatorMcp.AdbRun(0, png, "")
                "false" in args -> SimulatorMcp.AdbRun(1, ByteArray(0), "boom")
                else -> SimulatorMcp.AdbRun(0, ByteArray(0), "")
              }
            },
          )
        try {
          device.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("adb", true) })!!
          val out = File(tmp.root, "screen.png")
          val shot =
            device.handle(
              SimulatorMcp.ADB,
              buildJsonObject {
                put("args", JsonArray(listOf("exec-out", "screencap", "-p").map(::JsonPrimitive)))
                put("output", out.path)
              },
            )!!
          assertThat(shot.isError).isNull()
          assertThat(out.readBytes()).isEqualTo(png)
          val failed =
            device.handle(SimulatorMcp.ADB, buildJsonObject { put("command", "shell false") })!!
          assertThat(failed.isError).isTrue()
          assertThat(failed.structuredContent!!["exitCode"]!!.jsonPrimitive.content).isEqualTo("1")
          assertThat(failed.structuredContent!!["stderr"]!!.jsonPrimitive.content).isEqualTo("boom")
        } finally {
          device.shutdown()
        }
      }

      test("android_simulator_adb refuses other devices and simulators without adb") {
        val calls = mutableListOf<List<String>>()
        val device = adbMcp(adbCalls = calls)
        try {
          device.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("adb", true) })!!
          for (line in listOf("-s other shell ls", "connect localhost:5555", "kill-server")) {
            val refused =
              device.handle(SimulatorMcp.ADB, buildJsonObject { put("command", line) })!!
            assertThat(refused.isError).isTrue()
          }
          // An option of the device command itself is fine.
          val ok =
            device.handle(
              SimulatorMcp.ADB,
              buildJsonObject { put("command", "shell ls -d /sdcard") },
            )!!
          assertThat(ok.isError).isNull()
          assertThat(calls.filter { "wait-for-device" !in it })
            .containsExactly(listOf("-s", "emulator-5556", "shell", "ls", "-d", "/sdcard"))
        } finally {
          device.shutdown()
        }
        // A simulator launched without adb has no device.
        call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val noDevice = call(SimulatorMcp.ADB, buildJsonObject { put("command", "devices") })
        assertThat((noDevice.content.first() as ContentBlock.Text).text).contains("adb: true")
      }

      test("android_simulator_adb gives a command its own timeout, not the launch's") {
        val timeouts = mutableListOf<Long>()
        val device =
          SimulatorMcp(
            start = { _, _ -> ProcessBuilder("bash", "-c", adbFake).start() },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            adb = { _, timeout ->
              timeouts += timeout
              SimulatorMcp.AdbRun(0, ByteArray(0), "")
            },
          )
        try {
          device.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("adb", true) })!!
          device.handle(SimulatorMcp.ADB, buildJsonObject { put("command", "install a.apk") })!!
          device.handle(
            SimulatorMcp.ADB,
            buildJsonObject {
              put("command", "install a.apk")
              put("timeoutMs", 900_000)
            },
          )!!
          // After each wait-for-device: the default, then the asked-for limit, neither cut to 10s.
          assertThat(timeouts.filterIndexed { i, _ -> i % 2 == 1 })
            .containsExactly(600_000L, 900_000L)
        } finally {
          device.shutdown()
        }
      }

      test("watch face launch flags and multi-app install pass through to the launch") {
        val wfApk = tmp.newFile("wf.apk").apply { writeText("wff") }
        val compApk = tmp.newFile("comp.apk").apply { writeText("comp") }
        val pushApk = tmp.newFile("push.apk").apply { writeText("push") }
        val multiArgs = mutableListOf<List<String>>()
        val multiMcp =
          SimulatorMcp(
            start = { args, _ ->
              multiArgs += args
              ProcessBuilder(
                  "bash",
                  "-c",
                  """
                  echo '{"event":"ready","device":"watch","package":"ee.schimke.composeai.simulator.system"}'
                  echo '{"event":"ready","device":"watch/com.example.comp","package":"com.example.comp"}'
                  echo '{"event":"ready","device":"watch/com.example.push","package":"com.example.push"}'
                  while IFS= read -r line; do :; done
                  """
                    .trimIndent(),
                )
                .start()
            },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
          )
        try {
          val result =
            multiMcp.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("watchface", wfApk.path)
                put("dwfRuntime", "auto")
                put("themeFromWatchface", true)
                put(
                  "install",
                  buildJsonArray {
                    add(compApk.path)
                    add(pushApk.path)
                  },
                )
              },
            )!!
          assertThat(result.isError).isNull()
          assertThat(multiArgs.single())
            .containsAtLeast(
              "--install",
              compApk.absolutePath,
              "--install",
              pushApk.absolutePath,
              "--watchface",
              wfApk.absolutePath,
              "--dwf-runtime",
              "auto",
              "--theme-from-watchface",
            )
            .inOrder()
          val info = result.structuredContent!!["info"]!!.jsonObject
          assertThat(info.keys)
            .containsExactly("watch", "watch/com.example.comp", "watch/com.example.push")
        } finally {
          multiMcp.shutdown()
        }
      }

      test("the command schema has the watch face scenario commands and arguments") {
        val command = mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }
        val properties = command.inputSchema.jsonObject["properties"]!!.jsonObject
        val cmds =
          properties["cmd"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(cmds)
          .containsAtLeast(
            "watchface",
            "clock",
            "health",
            "weather",
            "accel",
            "battery",
            "timezone",
          )
        assertThat(properties.keys)
          .containsAtLeast(
            "watchface",
            "slot",
            "config",
            "flavor",
            "token",
            "slotId",
            "themeFromWatchface",
            "time",
            "timeMillis",
            "timeZone",
            "is24Hour",
            "frozen",
            "rate",
            "stepGoal",
            "condition",
            "temperature",
            "hours",
            "days",
          )
      }

      test("android_simulator_watchface_snapshot returns status and display png together") {
        val wfMcp =
          SimulatorMcp(
            start = { _, _ ->
              ProcessBuilder(
                  "bash",
                  "-c",
                  """
                  echo '{"event":"ready","package":"com.example.wf","width":454,"height":454}'
                  while IFS= read -r line; do
                    id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                    cmd=$(printf '%s' "${'$'}line" | sed -n 's/.*"cmd":"\([^"]*\)".*/\1/p')
                    case "${'$'}cmd" in
                      watchface)
                        echo '{"event":"watchfaceColors","primary":"#FF34D399"}'
                        echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"active\":{\"id\":\"com.example.wf\"},\"colors\":{\"primary\":\"#FF34D399\"}}}" ;;
                      screenshot)
                        echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"width\":454,\"height\":454,\"png\":\"iVBORw0KGgo=\"}}" ;;
                    esac
                  done
                  """
                    .trimIndent(),
                )
                .start()
            },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
          )
        try {
          wfMcp.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })!!
          val snap = wfMcp.handle(SimulatorMcp.WATCHFACE_SNAPSHOT, JsonObject(emptyMap()))!!
          assertThat(snap.isError).isNull()
          val image = snap.content.filterIsInstance<ContentBlock.Image>().single()
          assertThat(image.data).isEqualTo("iVBORw0KGgo=")
          val structured = snap.structuredContent!!
          assertThat(
              structured["watchface"]!!
                .jsonObject["colors"]!!
                .jsonObject["primary"]!!
                .jsonPrimitive
                .content,
            )
            .isEqualTo("#FF34D399")
          assertThat(structured["screenshot"]!!.jsonObject["width"]!!.jsonPrimitive.content)
            .isEqualTo("454")
          assertThat(structured["events"]!!.jsonArray).hasSize(1)
        } finally {
          wfMcp.shutdown()
        }
      }

      test("commands split as a shell splits words") {
        assertThat(SimulatorMcp.splitCommand("""shell am start -n "com.x/.A b" 'it''s' a\ b"""))
          .containsExactly("shell", "am", "start", "-n", "com.x/.A b", "its", "a b")
          .inOrder()
      }

      test("simulator resource is an MCP App with display modes and interactive bridge") {
        val descriptor = mcp.resourceDescriptors().single()
        assertThat(descriptor.uri).isEqualTo(SimulatorMcp.VIEWER_URI)
        assertThat(descriptor.mimeType).isEqualTo(SimulatorMcp.MCP_APP_MIME_TYPE)
        assertThat(descriptor.meta)
          .isEqualTo(
            Json.parseToJsonElement(
                """
            {
              "ui": {"prefersBorder": true},
              "openai/ui": {"availableDisplayModes": ["inline", "fullscreen"]}
            }
            """,
              )
              .jsonObject,
          )

        assertThat(mcp.readResource("ui://compose-preview/other")).isNull()
        val content = mcp.readResource(SimulatorMcp.VIEWER_URI)!!.contents.single()
        content as ResourceContents.Text
        assertThat(content.mimeType).isEqualTo(SimulatorMcp.MCP_APP_MIME_TYPE)
        assertThat(content.meta).isEqualTo(descriptor.meta)
        assertThat(content.text).contains("request('ui/initialize'")
        assertThat(content.text).contains("simulator_command")
        assertThat(content.text).contains("simulator_screenshot")
        assertThat(content.text).contains("if (event.source !== window.parent) return;")
        assertThat(content.text).contains("if (targetDevice) args.device = targetDevice;")
        assertThat(content.text).contains("content: [")
        assertThat(content.text).contains("captureAllDevices")
        assertThat(content.text).contains("callToolHttp")
        // Passive onToolResult must not spam ui/update-model-context (prevents context chip
        // buildup).
        val onToolResultBody =
          content.text.substringAfter("function onToolResult(").substringBefore("// Tool calls")
        assertThat(onToolResultBody).doesNotContain("updateModelContext()")
      }

      test(
        "open and launch link simulator MCP App resource while follow-up tools stay app-callable",
      ) {
        val byName = mcp.toolDefs().associateBy { it.name }
        val expectedOpenMeta =
          Json.parseToJsonElement(
              """
          {
            "ui": {
              "resourceUri": "ui://compose-preview/simulator",
              "visibility": ["model", "app"]
            },
            "ui/resourceUri": "ui://compose-preview/simulator",
            "com.google.antigravity/ui": {
              "entrypoints": [
                {
                  "type": "aux_pane",
                  "title": "Android Simulator"
                }
              ]
            },
            "openai/ui": {
              "entrypoints": [
                {
                  "type": "global"
                }
              ]
            }
          }
          """,
            )
            .jsonObject
        assertThat(byName.getValue(SimulatorMcp.OPEN).meta).isEqualTo(expectedOpenMeta)
        assertThat(byName.getValue(SimulatorMcp.OPEN).icons!!.single().src)
          .startsWith("data:image/svg+xml;base64,")

        val expectedLaunchMeta =
          Json.parseToJsonElement(
              """
          {
            "ui": {
              "resourceUri": "ui://compose-preview/simulator",
              "visibility": ["model", "app"]
            },
            "ui/resourceUri": "ui://compose-preview/simulator"
          }
          """,
            )
            .jsonObject
        assertThat(byName.getValue(SimulatorMcp.LAUNCH).meta).isEqualTo(expectedLaunchMeta)
        assertThat(byName.getValue(SimulatorMcp.LAUNCH).icons!!.single().src)
          .startsWith("data:image/svg+xml;base64,")

        val followUpTools =
          listOf(
            SimulatorMcp.COMMAND,
            SimulatorMcp.SCREENSHOT,
            SimulatorMcp.WATCHFACE_SNAPSHOT,
            SimulatorMcp.LOGS,
            SimulatorMcp.RELOAD,
            SimulatorMcp.RESTART,
            SimulatorMcp.UPDATE,
            SimulatorMcp.STOP,
          )
        val expectedFollowUpMeta =
          Json.parseToJsonElement(
              """
          {
            "ui": {
              "visibility": ["model", "app"]
            }
          }
          """,
            )
            .jsonObject
        for (name in followUpTools) {
          assertThat(byName.getValue(name).meta).isEqualTo(expectedFollowUpMeta)
        }
        assertThat(DaemonMcpServer.localInstructionsTail("antigravity-client"))
          .contains("sidecar://compose-preview/compose-preview/simulator")
      }

      test("open returns idle state when no simulator is running") {
        val result = call(SimulatorMcp.OPEN, JsonObject(emptyMap()))
        assertThat(result.isError).isNull()
        assertThat(result.structuredContent!!["running"]!!.jsonPrimitive.boolean).isFalse()
        val meta = result.meta!!["compose-preview/simulator"]!!.jsonObject
        assertThat(meta["action"]!!.jsonPrimitive.content).isEqualTo("open")
        assertThat(meta["running"]!!.jsonPrimitive.boolean).isFalse()
      }

      test("open returns running simulator summary and screenshots when active") {
        val apk = apk()
        val launched = call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk.path) })
        assertThat(launched.isError).isNull()
        val simId = launched.structuredContent!!["simulator"]!!.jsonPrimitive.content

        val result = call(SimulatorMcp.OPEN, JsonObject(emptyMap()))
        assertThat(result.isError).isNull()
        assertThat(result.structuredContent!!["running"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(result.structuredContent!!["simulator"]!!.jsonPrimitive.content).isEqualTo(simId)
        val meta = result.meta!!["compose-preview/simulator"]!!.jsonObject
        assertThat(meta["action"]!!.jsonPrimitive.content).isEqualTo("open")
        assertThat(meta["running"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(meta["simulator"]!!.jsonPrimitive.content).isEqualTo(simId)
      }

      test(
        "adjustToolDefsForClient preserves simulator_open for antigravity client while stripping launch",
      ) {
        val tools = mcp.toolDefs()
        val adjusted = DaemonMcpServer.adjustToolDefsForClient(tools, "antigravity-client")
        val byName = adjusted.associateBy { it.name }

        // simulator_open keeps its resourceUri and entrypoint metadata intact
        val openMeta = byName.getValue(SimulatorMcp.OPEN).meta!!
        assertThat(openMeta["ui"]!!.jsonObject["resourceUri"]!!.jsonPrimitive.content)
          .isEqualTo("ui://compose-preview/simulator")
        assertThat(openMeta["com.google.antigravity/ui"]!!.jsonObject["entrypoints"]!!.jsonArray)
          .hasSize(1)

        // simulator_launch is stripped of resourceUri to avoid duplicate inline chat card
        val launchMeta = byName.getValue(SimulatorMcp.LAUNCH).meta!!
        assertThat(launchMeta["ui"]!!.jsonObject.containsKey("resourceUri")).isFalse()
      }

      test("simulator html bundles fast live poll, paired follow-up capture, and lastB64 caching") {
        val descriptor = mcp.resourceDescriptors().single { it.uri == SimulatorMcp.VIEWER_URI }
        val content = mcp.readResource(descriptor.uri)!!.contents.single() as ResourceContents.Text
        assertThat(content.text).contains("const LIVE_POLL_MS = 1000;")
        assertThat(content.text).contains("let userPausedLive = false;")
        assertThat(content.text).contains("let screenshotInFlight = false;")
        assertThat(content.text).contains("entry.img.dataset.lastB64 !== b64")
        assertThat(content.text).contains("isPaired()")
        assertThat(content.text).contains("setTimeout(() => {")
        assertThat(content.text).contains("function clearScreens()")
        assertThat(content.text).contains("function resetSessionState(")
        assertThat(content.text).contains(".device-card[hidden] { display: none; }")
        assertThat(content.text).contains(".screen-wrap img[hidden] { display: none; }")
        assertThat(content.text).contains("function resolveApiBase(raw)")
        assertThat(content.text).contains("raw.startsWith('//')")
        assertThat(content.text).contains("raw.startsWith('/\\\\')")
        assertThat(content.text).contains("resolved.origin !== window.location.origin")
        assertThat(content.text).contains("const apiBase = resolveApiBase(rawApiBase);")
      }

      test("loopback simulator bridge serves active sessions and enforces token auth") {
        val bridgeFile = File(tmp.root, "simulator-bridge.json")
        val bridged =
          SimulatorMcp(
            start = { _, _ -> ProcessBuilder("bash", "-c", fake).start() },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = bridgeFile,
          )
        try {
          assertThat(bridgeFile.exists()).isFalse()
          assertThat(bridged.bridgePort).isNull()

          bridged.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
          assertThat(bridgeFile.isFile).isTrue()
          val posixView =
            java.nio.file.Files.getFileAttributeView(
              bridgeFile.toPath(),
              java.nio.file.attribute.PosixFileAttributeView::class.java,
            )
          if (posixView != null) {
            assertThat(
                java.nio.file.attribute.PosixFilePermissions.toString(
                  posixView.readAttributes().permissions(),
                ),
              )
              .isEqualTo("rw-------")
          }
          val discovery = Json.parseToJsonElement(bridgeFile.readText()).jsonObject
          val port = discovery["port"]!!.jsonPrimitive.content.toInt()
          val token = discovery["token"]!!.jsonPrimitive.content
          assertThat(port).isEqualTo(bridged.bridgePort)
          assertThat(token).isEqualTo(bridged.bridgeToken)

          // Unauthorized request is rejected with 401.
          val unauthConn =
            java.net.URI("http://127.0.0.1:$port/api/simulators").toURL().openConnection()
              as java.net.HttpURLConnection
          assertThat(unauthConn.responseCode).isEqualTo(401)
          unauthConn.disconnect()

          // Wrong token is rejected with 401.
          val wrongTokenConn =
            java.net.URI("http://127.0.0.1:$port/api/simulators").toURL().openConnection()
              as java.net.HttpURLConnection
          wrongTokenConn.setRequestProperty("X-Simulator-Token", "wrong-$token")
          assertThat(wrongTokenConn.responseCode).isEqualTo(401)
          wrongTokenConn.disconnect()

          // Authorization: Bearer header is accepted when valid and rejected when invalid.
          val wrongBearerConn =
            java.net.URI("http://127.0.0.1:$port/api/simulators").toURL().openConnection()
              as java.net.HttpURLConnection
          wrongBearerConn.setRequestProperty("Authorization", "Bearer wrong")
          assertThat(wrongBearerConn.responseCode).isEqualTo(401)
          wrongBearerConn.disconnect()

          val bearerConn =
            java.net.URI("http://127.0.0.1:$port/api/simulators").toURL().openConnection()
              as java.net.HttpURLConnection
          bearerConn.setRequestProperty("Authorization", "Bearer $token")
          assertThat(bearerConn.responseCode).isEqualTo(200)
          bearerConn.disconnect()

          // Authorized listing returns the running simulator.
          val listConn =
            java.net.URI("http://127.0.0.1:$port/api/simulators").toURL().openConnection()
              as java.net.HttpURLConnection
          listConn.setRequestProperty("X-Simulator-Token", token)
          assertThat(listConn.responseCode).isEqualTo(200)
          val listJson =
            Json.parseToJsonElement(listConn.inputStream.bufferedReader().readText()).jsonObject
          listConn.disconnect()
          assertThat(listJson["simulators"]!!.jsonArray).hasSize(1)
          assertThat(
              listJson["simulators"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content,
            )
            .isEqualTo("sim-1")

          // Authorized screenshot returns the PNG base64 in _meta.
          val shotConn =
            java.net
              .URI("http://127.0.0.1:$port/api/simulators/sim-1/screenshot")
              .toURL()
              .openConnection() as java.net.HttpURLConnection
          shotConn.setRequestProperty("X-Simulator-Token", token)
          assertThat(shotConn.responseCode).isEqualTo(200)
          val shotJson =
            Json.parseToJsonElement(shotConn.inputStream.bufferedReader().readText()).jsonObject
          shotConn.disconnect()
          assertThat(
              shotJson["_meta"]!!
                .jsonObject[SimulatorMcp.RESULT_META_KEY]!!
                .jsonObject["pngBase64"]!!
                .jsonPrimitive
                .content,
            )
            .isEqualTo("iVBORw0KGgo=")
        } finally {
          bridged.shutdown()
        }
        assertThat(bridgeFile.exists()).isFalse()
      }

      test(
        "paired launch with extra install APKs reports all ready device keys and initial screenshots",
      ) {
        val pairedInstallScript =
          """
          echo '{"event":"ready","device":"phone","package":"com.example.phone","width":540,"height":960}'
          echo '{"event":"ready","device":"watch","package":"com.example.watch","width":454,"height":454}'
          echo '{"event":"ready","device":"watch/com.example.extra","package":"com.example.extra","width":454,"height":454}'
          while IFS= read -r line; do
            id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            dev=$(printf '%s' "${'$'}line" | sed -n 's/.*"device":"\([^"]*\)".*/\1/p')
            echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"png\":\"png-${'$'}dev\"}}"
          done
          """
            .trimIndent()
        val multi =
          SimulatorMcp(
            start = { _, _ -> ProcessBuilder("bash", "-c", pairedInstallScript).start() },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
          )
        try {
          val phoneApk = apk()
          val wearApk = tmp.newFile("wear.apk").apply { writeText("wear") }
          val extraApk = tmp.newFile("extra.apk").apply { writeText("extra") }
          val launched =
            multi.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("apk", phoneApk.path)
                put("pair", wearApk.path)
                put("install", buildJsonArray { add(extraApk.path) })
              },
            )!!
          assertThat(launched.isError).isNull()
          // Model content stays text-only (no inline PNG token cost); screenshots live in UI-only
          // _meta.
          assertThat(launched.content.filterIsInstance<ContentBlock.Image>()).isEmpty()
          val meta = launched.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
          val metaDevices = meta["devices"]!!.jsonArray.map { it.jsonPrimitive.content }
          assertThat(metaDevices)
            .containsExactly("phone", "watch", "watch/com.example.extra")
            .inOrder()
          val screenshots = meta["screenshots"]!!.jsonObject
          assertThat(screenshots["phone"]!!.jsonPrimitive.content).isEqualTo("png-phone")
          assertThat(screenshots["watch"]!!.jsonPrimitive.content).isEqualTo("png-watch")
          assertThat(screenshots["watch/com.example.extra"]!!.jsonPrimitive.content)
            .isEqualTo("png-watch/com.example.extra")

          val summaryDevices =
            multi.activeSimulatorSummaries().single()["devices"]!!.jsonArray.map {
              it.jsonPrimitive.content
            }
          assertThat(summaryDevices)
            .containsExactly("phone", "watch", "watch/com.example.extra")
            .inOrder()
        } finally {
          multi.shutdown()
        }
      }

      test(
        "launch screenshot command and stop carry app metadata without changing structuredContent",
      ) {
        val launched = call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val launchMeta = launched.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
        assertThat(launchMeta["simulator"]!!.jsonPrimitive.content).isEqualTo("sim-1")
        assertThat(launchMeta["action"]!!.jsonPrimitive.content).isEqualTo("launch")
        assertThat(launchMeta["running"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(launchMeta["pngBase64"]!!.jsonPrimitive.content).isEqualTo("iVBORw0KGgo=")
        assertThat(launched.content.filterIsInstance<ContentBlock.Image>()).isEmpty()

        val shot = call(SimulatorMcp.SCREENSHOT, JsonObject(emptyMap()))
        val shotMeta = shot.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
        assertThat(shotMeta["simulator"]!!.jsonPrimitive.content).isEqualTo("sim-1")
        assertThat(shotMeta["action"]!!.jsonPrimitive.content).isEqualTo("screenshot")
        assertThat(shotMeta["pngBase64"]!!.jsonPrimitive.content).isEqualTo("iVBORw0KGgo=")

        val tapped = call(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "tap") })
        val tapMeta = tapped.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
        assertThat(tapMeta["action"]!!.jsonPrimitive.content).isEqualTo("tap")
        assertThat(tapMeta["running"]!!.jsonPrimitive.boolean).isTrue()

        val stopped = call(SimulatorMcp.STOP, JsonObject(emptyMap()))
        val stopMeta = stopped.meta!![SimulatorMcp.RESULT_META_KEY]!!.jsonObject
        assertThat(stopMeta["action"]!!.jsonPrimitive.content).isEqualTo("stop")
        assertThat(stopMeta["running"]!!.jsonPrimitive.boolean).isFalse()
      }

      test("command schema includes synced commands, lng, and screenshot options") {
        val command = mcp.toolDefs().single { it.name == SimulatorMcp.COMMAND }
        val properties = command.inputSchema.jsonObject["properties"]!!.jsonObject
        val cmds =
          properties["cmd"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(cmds)
          .containsAtLeast(
            "biometric",
            "speech",
            "credentials",
            "clipboard",
            "alarms",
            "jobs",
            "downloads",
            "pick",
            "assistant",
            "appfunctions",
            "resize",
            "device",
            "rotate",
            "posture",
            "fontScale",
            "displays",
            "split",
            "foreground",
            "touch",
            "snapshotData",
          )
        assertThat(properties.keys).containsAtLeast("lng", "until", "quietMs", "display")

        val screenshot = mcp.toolDefs().single { it.name == SimulatorMcp.SCREENSHOT }
        val shotProps = screenshot.inputSchema.jsonObject["properties"]!!.jsonObject
        assertThat(shotProps.keys).containsAtLeast("display", "square", "app")
      }

      test("launch forwards displays, evicts exited simulators, and preserves crash logs by id") {
        val crashing =
          SimulatorMcp(
            start = { args, _ ->
              started += args
              ProcessBuilder(
                  "bash",
                  "-c",
                  """
                  echo "fatal crash stacktrace" >&2
                  echo '{"event":"ready","package":"com.example","width":540,"height":960}'
                  exit 1
                  """
                    .trimIndent(),
                )
                .start()
            },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
          )
        try {
          val first =
            crashing.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("apk", apk().path)
                put("displays", buildJsonArray { add("1280x720,name=TV") })
              },
            )!!
          assertThat(first.isError).isNull()
          val simId = first.structuredContent!!["simulator"]!!.jsonPrimitive.content
          assertThat(started.last()).containsAtLeast("--display", "1280x720,name=TV").inOrder()

          // Wait briefly for the exited child's stdout reader to evict it from active
          // auto-selection.
          val deadline = System.currentTimeMillis() + 5_000
          while (true) {
            val second =
              crashing.handle(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "ping") })!!
            val text = (second.content.first() as ContentBlock.Text).text
            if (text.contains("No simulator is running") || System.currentTimeMillis() > deadline) {
              assertThat(text).contains("No simulator is running")
              break
            }
            Thread.sleep(50)
          }

          // Explicit-ID log retrieval still surfaces the crash diagnostics.
          val logs =
            crashing.handle(SimulatorMcp.LOGS, buildJsonObject { put("simulator", simId) })!!
          assertThat(logs.isError).isNull()
          assertThat((logs.content.first() as ContentBlock.Text).text)
            .contains("fatal crash stacktrace")
        } finally {
          crashing.shutdown()
        }
      }

      test("reapIdleSimulators stops unused simulator after idle timeout") {
        val idleMcp =
          SimulatorMcp(
            start = { _, _ -> ProcessBuilder("bash", "-c", fake).start() },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
            idleTimeoutMs = 5_000,
          )
        try {
          val launch =
            idleMcp.handle(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })!!
          assertThat(launch.isError).isNull()
          assertThat(idleMcp.reapIdleSimulators(System.nanoTime())).isEqualTo(0)

          val future = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6)
          assertThat(idleMcp.reapIdleSimulators(future)).isEqualTo(1)

          val after = idleMcp.handle(SimulatorMcp.COMMAND, buildJsonObject { put("cmd", "ping") })!!
          assertThat((after.content.first() as ContentBlock.Text).text)
            .contains("No simulator is running")
        } finally {
          idleMcp.shutdown()
        }
      }

      test("pairModule and firebase options validate and forward to the launch") {
        val projectDir = tmp.newFolder("paired-project")
        File(projectDir, "settings.gradle.kts").writeText("")

        val noProject = call(SimulatorMcp.LAUNCH, buildJsonObject { put("pairModule", ":wearApp") })
        assertThat(noProject.isError).isTrue()

        val bothPair =
          call(
            SimulatorMcp.LAUNCH,
            buildJsonObject {
              put("project", projectDir.path)
              put("pair", apk().path)
              put("pairModule", ":wearApp")
            },
          )
        assertThat(bothPair.isError).isTrue()

        val pairedFake =
          """
          echo '{"event":"launch","apps":["phone","watch"]}'
          echo '{"device":"phone","event":"ready","package":"com.example","width":540,"height":960}'
          echo '{"device":"watch","event":"ready","package":"com.example.wear","width":454,"height":454}'
          while IFS= read -r line; do
            id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"sent\":${'$'}line}}"
          done
          """
            .trimIndent()
        val pairedStarted = mutableListOf<List<String>>()
        val pairedMcp =
          SimulatorMcp(
            start = { args, _ ->
              pairedStarted += args
              ProcessBuilder("bash", "-c", pairedFake).start()
            },
            readyTimeoutMs = 10_000,
            commandTimeoutMs = 10_000,
            bridgeFile = null,
            initialScreenshotTimeoutMs = 0L,
          )
        try {
          val launch =
            pairedMcp.handle(
              SimulatorMcp.LAUNCH,
              buildJsonObject {
                put("project", projectDir.path)
                put("module", ":androidApp")
                put("pairModule", ":wearApp")
                put("firebaseEmulator", "auth")
                put("firebaseProject", "confetti-dev")
              },
            )!!
          assertThat(launch.isError).isNull()
          assertThat(pairedStarted.single())
            .containsAtLeast(
              "--project",
              projectDir.absolutePath,
              "--module",
              ":androidApp",
              "--pair-module",
              ":wearApp",
              "--firebase-emulator",
              "auth",
              "--firebase-project",
              "confetti-dev",
            )
            .inOrder()

          val launchProps =
            pairedMcp
              .toolDefs()
              .single { it.name == SimulatorMcp.LAUNCH }
              .inputSchema
              .jsonObject[
                "properties",
              ]!!
              .jsonObject
          assertThat(launchProps.keys)
            .containsAtLeast("pairModule", "firebaseEmulator", "firebaseProject")
          val reloadProps =
            pairedMcp
              .toolDefs()
              .single { it.name == SimulatorMcp.RELOAD }
              .inputSchema
              .jsonObject[
                "properties",
              ]!!
              .jsonObject
          assertThat(reloadProps.keys).contains("device")
        } finally {
          pairedMcp.shutdown()
        }
      }
    }
}
