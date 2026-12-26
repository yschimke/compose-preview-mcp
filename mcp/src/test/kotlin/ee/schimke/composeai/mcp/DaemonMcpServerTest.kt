package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.client.WorkspaceId
import ee.schimke.composeai.daemon.protocol.DaemonLaunchDescriptor
import ee.schimke.composeai.data.layoutinspector.ComposeSemanticsProduct
import ee.schimke.composeai.mcp.protocol.ReadResourceResult
import ee.schimke.composeai.mcp.protocol.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListPromptsResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.test.assertFailsWith
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * End-to-end test of the MCP server: drives an [McpSession] over in-memory pipes with a synthetic
 * MCP client and a [FakeDaemon]. Covers:
 * 1. `initialize` and the `tools/list` surface.
 * 2. `register_project` returns a workspace id.
 * 3. Daemon `discoveryUpdated` → `notifications/resources/list_changed`.
 * 4. `resources/list` returns the catalog.
 * 5. `resources/subscribe` + `renderFinished` → `notifications/resources/updated`.
 * 6. `watch` propagates `setVisible`/`setFocus` to the matching daemon.
 * 7. `resources/read` round-trips `renderNow` → `renderFinished` and returns a base64 PNG.
 */
val DaemonMcpServerTest by testSuite {
  testFixture {
    object {
      val tmp = TempFolder()
      var supervisor: DaemonSupervisor
      var factory: FakeDaemonClientFactory
      var server: DaemonMcpServer
      var client: McpTestClient
      var session: McpSession
      val json = Json { ignoreUnknownKeys = true }

      init {
        factory = FakeDaemonClientFactory()
        supervisor =
          DaemonSupervisor(descriptorProvider = FakeDescriptorProvider(), clientFactory = factory)
        // No cwd fallback: auto-registration would register this repository in unrelated tests.
        server = DaemonMcpServer(supervisor, workingDirectory = null)

        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        session = server.newSession(input = serverFromClient, output = serverToClient)
        session.start()
        client = McpTestClient(input = clientFromServer, output = clientToServer)
      }

      /** Two sample builds under a git root that is not a build, as in wear-os-samples. */
      fun samplesRepo(): File {
        val repo = tmp.newFolder("samples-repo")
        for (sample in listOf("ComposeStarter", "ComposeAdvanced")) {
          File(repo, "$sample/app/src").mkdirs()
          File(repo, "$sample/settings.gradle.kts").writeText("")
        }
        return repo
      }

      fun rootsHandler(vararg dirs: File) =
        mapOf(
          "roots/list" to
            { _: JsonObject ->
              buildJsonObject {
                putJsonArray("roots") {
                  dirs.forEach {
                    add(buildJsonObject { put("uri", it.toPath().toUri().toString()) })
                  }
                }
              }
            },
        )

      /** A runner that records which build each bootstrap ran in, and never prepares one. */
      fun recordingRunner(roots: MutableList<File>) = GradleTaskRunner { root, _, _, _ ->
        roots += root.canonicalFile
        GradleTaskRunner.Result(1, "* What went wrong:\nnot in this test")
      }

      fun declarePreview(build: File, function: String) {
        File(build, "app/src/main/kotlin/Previews.kt")
          .apply { parentFile.mkdirs() }
          .writeText("@Preview @Composable\nfun $function() {}\n")
        File(build, "gradlew").writeText("#!/bin/sh\n")
      }

      /**
       * WearOAuth: `:oauth-pkce`, `:oauth-device-grant` and any [more] modules, each with a launch
       * descriptor and a `previews.json` listing its one preview (`PkcePreview`,
       * `DeviceGrantPreview`).
       */
      fun wearOAuthBuild(vararg more: Pair<String, String>): File {
        val project = tmp.newFolder("WearOAuth")
        File(project, "settings.gradle")
          .writeText("include(\":oauth-pkce\", \":oauth-device-grant\")")
        for ((module, preview) in
          listOf(":oauth-pkce" to "PkcePreview", ":oauth-device-grant" to "DeviceGrantPreview") +
            more) {
          val dir = File(project, "${module.drop(1)}/build/compose-previews").apply { mkdirs() }
          File(dir, "daemon-launch.json")
            .writeText(
              """{"schemaVersion":2,"modulePath":"$module","variant":"debug","enabled":true,""" +
                """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
                """"workingDirectory":"${dir.parentFile.parent}","manifestPath":"previews.json"}""",
            )
          File(dir, "previews.json")
            .writeText(
              """{"previews":[{"id":"com.example.${preview}_Devices - Small Round",""" +
                """"className":"com.example","functionName":"$preview"}]}""",
            )
        }
        return project
      }

      /** Writes the `:app` daemon launch descriptor [ProjectBootstrap] looks for under [root]. */
      fun writeAppDescriptor(root: File) {
        val dir = File(root, "app/build/compose-previews").apply { mkdirs() }
        File(dir, "daemon-launch.json")
          .writeText(
            """{"schemaVersion":2,"modulePath":":app","variant":"desktop","enabled":true,""" +
              """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
              """"workingDirectory":"${dir.parentFile.parent}","manifestPath":"manifest.json"}""",
          )
      }

      fun awaitCondition(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
          if (System.nanoTime() > deadline) error("timed out waiting for $what")
          Thread.sleep(20)
        }
      }

      fun capability(
        kind: String,
        transport: ee.schimke.composeai.daemon.protocol.DataProductTransport =
          ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
      ) =
        ee.schimke.composeai.daemon.protocol.DataProductCapability(
          kind = kind,
          schemaVersion = 1,
          transport = transport,
          attachable = false,
          fetchable = true,
          requiresRerender = false,
        )

      fun finding(level: String, type: String, node: String) = buildJsonObject {
        put("level", level)
        put("type", type)
        put("message", "$type on $node")
        put("viewDescription", node)
        put("boundsInScreen", "0,0,20,10")
      }

      /**
       * Serves `a11y/atf`, `a11y/overlay` (from [overlay]) and `layout/inspector` for every
       * preview. With [inactive] none is advertised until `extensions/enable` turns on `a11y` and
       * `layout/inspector` (PROTOCOL.md § 3a).
       */
      fun serveDetails(overlay: File, inactive: Boolean = false) {
        factory.daemonConfigurer = { d ->
          val a11y =
            listOf(
              capability("a11y/atf"),
              capability(
                "a11y/overlay",
                ee.schimke.composeai.daemon.protocol.DataProductTransport.PATH,
              ),
            )
          val layout = listOf(capability("layout/inspector"))
          if (inactive) {
            d.enableableExtensions = mapOf("a11y" to a11y, "layout/inspector" to layout)
          } else {
            d.advertisedDataProducts = a11y + layout
          }
          d.dataFetchHandler = { _, kind, _, _ ->
            when (kind) {
              "a11y/atf" ->
                FakeDaemon.DataFetchOutcome.Ok(
                  kind = kind,
                  schemaVersion = 1,
                  payload =
                    buildJsonObject {
                      putJsonArray("findings") {
                        add(finding("ERROR", "TouchTargetSizeCheck", "Button"))
                        add(finding("WARNING", "TextContrastCheck", "Title"))
                        add(finding("ERROR", "TouchTargetSizeCheck", "Icon"))
                      }
                    },
                )
              "a11y/overlay" -> FakeDaemon.DataFetchOutcome.Ok(kind, 1, path = overlay.absolutePath)
              "layout/inspector" ->
                FakeDaemon.DataFetchOutcome.Ok(
                  kind = kind,
                  schemaVersion = 1,
                  payload =
                    buildJsonObject {
                      putJsonObject("root") {
                        put("component", "Column")
                        putJsonObject("bounds") {
                          put("left", 0)
                          put("top", 0)
                          put("right", 2)
                          put("bottom", 2)
                        }
                        putJsonArray("children") {
                          add(
                            buildJsonObject {
                              put("displayName", "Text")
                              putJsonObject("bounds") {
                                put("left", 0)
                                put("top", 0)
                                put("right", 2)
                                put("bottom", 1)
                              }
                            },
                          )
                          add(buildJsonObject { put("component", "Spacer") })
                        }
                      }
                    },
                )
              else -> FakeDaemon.DataFetchOutcome.Unknown
            }
          }
        }
      }

      fun cardEnvelope(result: JsonObject): JsonObject {
        val html = File(result["cardPath"]!!.jsonPrimitive.content).readText()
        val block =
          html
            .substringAfterLast("<script type=\"application/json\" id=\"compose-preview-result\">")
            .substringBefore("</script>")
        return json.parseToJsonElement(block).jsonObject
      }

      /** One registered preview whose render is a solid 2x2 PNG; returns its URI. */
      fun solidPreview(name: String): String {
        val workspaceId = registerWorkspace(tmp.newFolder(name), name)
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.$name"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("$name.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }
        return PreviewUri(workspaceId, ":module", previewId).toUri()
      }

      fun McpToolResult.contentTypes(): List<String> =
        raw["content"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content }

      /** A spawned fake daemon for `com.example.Red` that renders [png] for every request. */
      fun redPreviewDaemon(png: File): Pair<FakeDaemon, String> {
        client.initialize()
        val projectDir = tmp.newFolder("queue-workspace")
        tmp.newFolder("queue-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "queue")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        daemon.autoRenderPngPath = { id -> if (id == previewId) png.absolutePath else null }
        return daemon to PreviewUri(workspaceId, ":module", previewId).toUri()
      }

      fun fontScaleMatrix(uri: String, vararg scales: Double) =
        client.callTool(
          "render_matrix",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("axes") { putJsonArray("fontScale") { scales.forEach { add(it) } } }
          },
          timeoutMs = 20_000,
        )

      /** A registered module holding a multipreview function's variants, each a solid PNG. */
      fun multipreviewModule(vararg variants: String): Pair<WorkspaceId, List<String>> {
        val workspaceId = registerWorkspace(tmp.newFolder("multi"), "multi")
        val daemon = warmDaemonFor(workspaceId, ":app")
        val ids = variants.map { "com.example.MainActivityKt.ListScreenPreview_$it" }
        ids.forEach {
          daemon.emitDiscovery(it, functionName = "ListScreenPreview")
          client.expectNotification("notifications/resources/list_changed", 2_000)
        }
        val png = tmp.newFile("multi.png")
        val img = BufferedImage(40, 40, BufferedImage.TYPE_INT_ARGB)
        img.createGraphics().apply {
          color = java.awt.Color.BLUE
          fillRect(0, 0, 40, 40)
          dispose()
        }
        ImageIO.write(img, "png", png)
        daemon.autoRenderPngPath = { png.absolutePath }
        return workspaceId to ids
      }

      /** A daemon advertising `a11y/atf` that renders `com.example.Red` and records each fetch. */
      fun atfDaemon(
        fetches: MutableList<JsonObject?>,
        payloadFor: (JsonObject?) -> String = { "fetched" },
      ): Pair<FakeDaemon, WorkspaceId> {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val pngFile = tmp.newFile("atf-render.png")
        Files.write(pngFile.toPath(), byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))
        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/atf",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          daemon.dataFetchHandler = { _, kind, params, _ ->
            fetches += params
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 1,
              payload = buildJsonObject { put("findings", payloadFor(params)) },
            )
          }
          daemon.autoRenderPngPath = { id ->
            if (id == "com.example.Red") pngFile.absolutePath else null
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        return daemon to workspaceId
      }

      // Helpers.

      fun restartSession(
        target: DaemonMcpServer,
        requestHandlers: Map<String, (JsonObject) -> JsonObject> = emptyMap(),
      ) {
        client.close()
        session.close()
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        session = target.newSession(input = serverFromClient, output = serverToClient)
        session.start()
        client =
          McpTestClient(
            input = clientFromServer,
            output = clientToServer,
            requestHandlers = requestHandlers,
          )
      }

      fun writeGuidelines(dir: java.io.File) {
        val file = dir.resolve("build/compose-previews/ui-builder.guidelines.json")
        file.parentFile.mkdirs()
        file.writeText(
          """
          {"schema":"compose-ui-builder/catalog-guidelines/v1","catalog":"wear-m3","platform":"wear",
           "version":1,"rules":[{"id":"touch","kind":"structure","severity":"warning","guidance":"g",
           "check":"Is every target 48dp?","source":"https://developer.android.com/x"}]}
          """
            .trimIndent(),
        )
      }

      fun serveHierarchy(inactive: Boolean) {
        factory.daemonConfigurer = { d ->
          val a11y = listOf(capability("a11y/atf"), capability("a11y/hierarchy"))
          if (inactive) d.enableableExtensions = mapOf("a11y" to a11y)
          else d.advertisedDataProducts = a11y
          d.dataFetchHandler = { _, kind, _, _ ->
            if (kind == "a11y/hierarchy")
              FakeDaemon.DataFetchOutcome.Ok(
                kind = kind,
                schemaVersion = 1,
                payload =
                  buildJsonObject {
                    putJsonArray("nodes") {
                      add(
                        buildJsonObject {
                          put("ref", "stop-node")
                          put("role", "Button")
                          put("label", "Stop")
                          put("boundsInScreen", "0,0,2,2")
                        },
                      )
                    }
                  },
              )
            else FakeDaemon.DataFetchOutcome.Unknown
          }
        }
      }

      fun widgetRows(base: String) =
        ee.schimke.composeai.daemon.protocol.PreviewRowsResult(
          previewId = base,
          rows =
            listOf(
              ee.schimke.composeai.daemon.protocol.PreviewRowDto(0, "PARAM_0", "${base}_PARAM_0"),
              ee.schimke.composeai.daemon.protocol.PreviewRowDto(
                1,
                "Dark mode",
                "${base}_Dark mode",
              ),
            ),
        )

      fun listResources() =
        json.decodeFromJsonElement(
          io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
          client.request("resources/list"),
        )

      fun findPreviews(workspaceId: WorkspaceId, path: String) =
        json
          .parseToJsonElement(
            client
              .callTool(
                "find_previews_for_file",
                buildJsonObject {
                  put("workspaceId", workspaceId.value)
                  put("path", path)
                },
              )
              .firstTextContent(),
          )
          .jsonObject["previews"]!!
          .jsonArray
          .map { it.jsonObject }

      fun registerWorkspace(projectDir: java.io.File, rootName: String): WorkspaceId {
        val resp =
          client.callTool(
            "register_project",
            buildJsonObject {
              put("path", projectDir.absolutePath)
              put("rootProjectName", rootName)
            },
          )
        val text = resp.firstTextContent()
        val payload = json.parseToJsonElement(text).jsonObject
        val ws = payload["workspaceId"]!!.jsonPrimitive.content
        // Drain the list_changed notification from registration.
        client.expectNotification("notifications/resources/list_changed", 2_000)
        return WorkspaceId(ws)
      }

      fun warmDaemonFor(workspaceId: WorkspaceId, modulePath: String): FakeDaemon {
        // Trigger lazy spawn by accessing the daemon. Render request to /dev/null preview id is
        // fine —
        // the fake responds and the spawn is recorded in factory.daemons.
        supervisor.daemonFor(workspaceId, modulePath)
        return factory.daemons.getValue(workspaceId to modulePath)
      }

      fun writeSolidPng(file: java.io.File, argb: Int) {
        val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until image.height) {
          for (x in 0 until image.width) {
            image.setRGB(x, y, argb)
          }
        }
        ImageIO.write(image, "png", file)
      }

      fun pipedPair(): Pair<OutputStream, InputStream> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = java.net.Socket(server.inetAddress, server.localPort)
        val accepted = server.accept()
        server.close()
        return client.getOutputStream() to accepted.getInputStream()
      }
    }
  }
    .closeWith {
      runCatching { client.close() }
      runCatching { session.close() }
      runCatching { supervisor.shutdown() }

      tmp.close()
    }
    .asContextForEach {
      test("elicitation propagates cancellation and distinguishes timeout from unsupported") {
        assertFailsWith<CancellationException> {
          awaitElicitation(60_000) { throw CancellationException("cancelled") }
        }
        assertThat(awaitElicitation(60_000) { error("unsupported") })
          .isEqualTo(FormElicitation.Unsupported)
        assertThat(
            awaitElicitation(60_000) {
              throw McpException(RPCError.ErrorCode.REQUEST_TIMEOUT, "Request timed out")
            },
          )
          .isEqualTo(FormElicitation.TimedOut)
        assertThat(
            awaitElicitation(timeoutMs = 10) {
              delay(5_000)
              ElicitResult(action = ElicitResult.Action.Accept)
            },
          )
          .isEqualTo(FormElicitation.TimedOut)
        val declined = ElicitResult(action = ElicitResult.Action.Decline)
        assertThat(awaitElicitation(60_000) { declined })
          .isEqualTo(FormElicitation.Answered(declined))
        assertThat(McpSession.DEFAULT_ELICITATION_TIMEOUT_MS).isAtLeast(120_000L)
      }

      test("form elicitation capability follows the spec's form-or-bare rule") {
        val empty = JsonObject(emptyMap())
        assertThat(supportsFormElicitation(null)).isFalse()
        assertThat(supportsFormElicitation(ClientCapabilities.Elicitation())).isTrue()
        assertThat(supportsFormElicitation(ClientCapabilities.Elicitation(form = empty))).isTrue()
        assertThat(
            supportsFormElicitation(ClientCapabilities.Elicitation(form = empty, url = empty)),
          )
          .isTrue()
        assertThat(supportsFormElicitation(ClientCapabilities.Elicitation(url = empty))).isFalse()
      }

      for ((case, path) in
        listOf(
          "an oversized path" to "x".repeat(2_000),
          "a backtick" to "/a`b.kt",
          "a quote" to "/a\"b.kt",
          "a line break" to "/a\nb.kt",
        )) {
        test("preview-file prompt rejects $case as invalid params") {
          client.initialize()
          val error =
            client.requestError(
              "prompts/get",
              buildJsonObject {
                put("name", "preview-file")
                putJsonObject("arguments") { put("path", path) }
              },
            )
          assertThat(error["code"]!!.jsonPrimitive.content.toInt())
            .isEqualTo(RPCError.ErrorCode.INVALID_PARAMS)
        }
      }

      test("initialize and tools list returns expected tool surface") {
        val initResult = client.initialize()
        val caps = initResult["capabilities"]?.jsonObject
        assertThat(
            caps?.get("resources")?.jsonObject?.get("subscribe")?.jsonPrimitive?.contentOrNull,
          )
          .isEqualTo("true")

        // serverInfo.version must be the build's real version (McpVersion.kt / MCP_VERSION).
        val serverInfo = initResult["serverInfo"]?.jsonObject
        assertThat(serverInfo?.get("name")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("compose-preview-mcp")
        val reportedVersion = serverInfo?.get("version")?.jsonPrimitive?.contentOrNull
        assertThat(reportedVersion).isEqualTo(MCP_VERSION)
        assertThat(reportedVersion).isNotEqualTo("v0")

        val tools = client.awaitToolsContaining("record_preview")
        val names = tools.tools.map { it.name }.toSet()
        assertThat(names)
          .containsExactly(
            "status",
            "register_project",
            "unregister_project",
            "list_projects",
            "list_devices",
            "render_preview",
            "find_previews_for_file",
            "render_matrix",
            "watch",
            "unwatch",
            "list_watches",
            "source_watch",
            "notify_file_changed",
            "set_visible",
            "set_focus",
            "history_list",
            "history_diff",
            "list_data_products",
            "list_extension_commands",
            "enable_extensions",
            "run_extension_command",
            "get_preview_data",
            "diff_semantics",
            "subscribe_preview_data",
            "unsubscribe_preview_data",
            "render_preview_overlay",
            "get_preview_extras",
            "record_preview",
            "previews_tray",
            "preview_mentions",
            // OpenAI MCP Extensions: the sidebar library and structured settings.
            PreviewLibrary.TOOL,
            PreviewSettingsMcp.READ_TOOL,
            PreviewSettingsMcp.UPDATE_TOOL,
            PreviewSettingsMcp.DOCTOR_TOOL,
            PreviewSettingsMcp.REGISTER_PROJECT_TOOL,
            "rc_open",
            // APKs in Robolectric's simulator, over `compose-preview android-simulator --control
            // stdio`.
            SimulatorMcp.OPEN,
            SimulatorMcp.LAUNCH,
            SimulatorMcp.COMMAND,
            SimulatorMcp.SCREENSHOT,
            SimulatorMcp.WATCHFACE_SNAPSHOT,
            SimulatorMcp.LOGS,
            SimulatorMcp.RESTART,
            SimulatorMcp.UPDATE,
            SimulatorMcp.RELOAD,
            SimulatorMcp.ADB,
            SimulatorMcp.STOP,
            // Design guidelines over previews, on the `design-guidelines` engine.
            PreviewGuidelinesMcp.PROMPT_TOOL,
            PreviewGuidelinesMcp.CHECK_TOOL,
          )
      }

      test("MCP App viewer is listed readable and linked to render tools") {
        client.initialize()
        val tools = client.awaitToolsContaining("render_preview")
        val render = tools.tools.single { it.name == "render_preview" }
        assertThat(render.meta?.get("ui")?.jsonObject?.get("resourceUri")?.jsonPrimitive?.content)
          .isEqualTo(DaemonMcpServer.MCP_APP_VIEWER_URI)
        assertThat(tools.tools.single { it.name == "render_matrix" }.meta).isNotNull()
        assertThat(tools.tools.single { it.name == "diff_semantics" }.meta).isNotNull()
        // Both render tools declare the object their structuredContent is.
        for (name in listOf("render_preview", "render_matrix")) {
          com.google.common.truth.Truth.assertWithMessage(name)
            .that(tools.tools.single { it.name == name }.outputSchema?.type)
            .isEqualTo("object")
        }
        // The viewer calls these itself, so hosts must see them as visible to the app.
        for (name in listOf("render_preview", "render_preview_overlay", "get_preview_data")) {
          val visibility =
            tools.tools
              .single { it.name == name }
              .meta!!["ui"]!!
              .jsonObject["visibility"]!!
              .jsonArray
          com.google.common.truth.Truth.assertWithMessage(name)
            .that(visibility.map { it.jsonPrimitive.content })
            .containsExactly("model", "app")
        }

        val listed = client.request("resources/list")
        val viewer =
          listed["resources"]!!
            .jsonArray
            .single { entry ->
              entry.jsonObject["uri"]!!.jsonPrimitive.content == DaemonMcpServer.MCP_APP_VIEWER_URI
            }
            .jsonObject
        assertThat(viewer["mimeType"]!!.jsonPrimitive.content)
          .isEqualTo("text/html;profile=mcp-app")
        assertThat(
            viewer["_meta"]!!
              .jsonObject["ui"]!!
              .jsonObject["prefersBorder"]!!
              .jsonPrimitive
              .content,
          )
          .isEqualTo("true")

        val read =
          client.request(
            "resources/read",
            buildJsonObject { put("uri", DaemonMcpServer.MCP_APP_VIEWER_URI) },
          )
        val content = read["contents"]!!.jsonArray.single().jsonObject
        assertThat(content["mimeType"]!!.jsonPrimitive.content)
          .isEqualTo("text/html;profile=mcp-app")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("Compose Preview")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("await request('ui/initialize'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("if (event.source !== window.parent) return;")
        assertThat(content["text"]!!.jsonPrimitive.content).doesNotContain("innerHTML")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("selected = undefined;")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("use.hidden = true;")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("message.method === 'ui/notifications/tool-input'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("toolArguments = safeSelectionArguments(incomingArguments);")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("function safeSelectionArguments(value)")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("/(token|authorization|password|secret|api[-_]?key|cookie|session)/i")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("arguments: toolArguments")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("structuredContent: { composePreviewSelection: selected }")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("await request('ui/update-model-context'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("const REQUEST_TIMEOUT_MS = 5000;")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("const RESOURCE_READ_TIMEOUT_MS = 65000;")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("window.clearTimeout(request.timer);")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("Viewer unavailable; use the complete text fallback.")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .doesNotContain("notify('ui/update-model-context'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains(
            "if (image && !cells.some(cell => typeof cell?.png === 'string' && cell.png.length > 0))",
          )
        assertThat(content["text"]!!.jsonPrimitive.content).contains("RESOURCE_READ_TIMEOUT_MS,")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("typeof content.blob === 'string'")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("Refresh resource")
        assertThat(content["text"]!!.jsonPrimitive.content).contains("Show accessibility overlay")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("{ name: overlayToolName, arguments: argumentsValue }")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("await request('tools/list', {})")
        assertThat(
            content["text"]!!
              .jsonPrimitive
              .content
              .indexOf("notify('ui/notifications/initialized'"),
          )
          .isLessThan(
            content["text"]!!.jsonPrimitive.content.indexOf("void discoverViewerActions();"),
          )
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("message.method === 'notifications/tools/list_changed'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("/(^|__|\\/)render_preview_overlay$/")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("Accessibility overlay unavailable; original preview shown.")
        assertThat(content["text"]!!.jsonPrimitive.content.encodeToByteArray().size)
          .isAtMost(500_000)
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("const STATIC_RESULT_PARAM = 'compose-preview-result';")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("const MAX_STATIC_RESULT_BYTES = 500000;")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("!Array.isArray(envelope.result.content)")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("envelope.result.content.every(block => block && typeof block === 'object'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("value.cells.every(cell => cell && typeof cell === 'object'")
        assertThat(content["text"]!!.jsonPrimitive.content)
          .contains("filter(child => child !== undefined)")
      }

      test("local MCP publishes preview and Wear migration prompts with complete text workflows") {
        client.initialize()

        val prompts =
          json.decodeFromJsonElement(ListPromptsResult.serializer(), client.request("prompts/list"))
        assertThat(prompts.prompts.map { it.name })
          .containsExactly("preview-file", "migrate-wear-m3")

        val previewFile =
          client.request(
            "prompts/get",
            buildJsonObject {
              put("name", "preview-file")
              putJsonObject("arguments") { put("path", "/workspace/src/Main.kt") }
            },
          )
        val previewText =
          previewFile["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonObject
        assertThat(previewText["text"]!!.jsonPrimitive.content).contains("find_previews_for_file")

        val migration =
          client.request("prompts/get", buildJsonObject { put("name", "migrate-wear-m3") })
        val migrationText =
          migration["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonObject
        assertThat(migrationText["text"]!!.jsonPrimitive.content)
          .contains("official Wear Compose M3 skill")
        assertThat(migrationText["text"]!!.jsonPrimitive.content).contains("a11y/atf")
      }

      test("storybook profile exposes only the storybook tools") {
        val sbSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = FakeDaemonClientFactory(),
          )
        val sbServer =
          DaemonMcpServer(
            sbSupervisor,
            serverInfo = Implementation(name = "compose-preview-storybook", version = "v0"),
            profile = McpToolProfile.STORYBOOK,
            uiBuilderMcp =
              UiBuilderMcpAdapter(
                UiBuilderDesignApiClient(
                  actorId = "agent:0123456789ab",
                  transport =
                    UiBuilderHttpTransport { error("Storybook dispatched a hidden tool") },
                ),
              ),
          )
        val (c2s, sfc) = pipedPair()
        val (s2c, cfs) = pipedPair()
        val sbSession = sbServer.newSession(input = sfc, output = s2c)
        sbSession.start()
        val sbClient = McpTestClient(input = cfs, output = c2s)
        try {
          sbClient.initialize()
          val tools = sbClient.awaitToolsContaining("preview-stories")
          // Only the Storybook surface (+ status); native tools are hidden so the two surfaces
          // never
          // overlap.
          assertThat(tools.tools.map { it.name }.toSet())
            .containsExactly(
              "status",
              "list-all-documentation",
              "get-documentation-for-story",
              "preview-stories",
              "run-story-tests",
            )
          assertThat(tools.tools.map { it.name }).doesNotContain("render_preview")
          assertThat(tools.tools.map { it.name }).doesNotContain("create_design")
          val prompts =
            json.decodeFromJsonElement(
              ListPromptsResult.serializer(),
              sbClient.request("prompts/list"),
            )
          assertThat(prompts.prompts).isEmpty()
          val hidden = sbClient.callTool("list_components")
          assertThat(hidden.raw["isError"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
          assertThat(hidden.firstTextContent()).isEqualTo("unknown tool: list_components")
        } finally {
          runCatching { sbClient.close() }
          runCatching { sbSession.close() }
          runCatching { sbSupervisor.shutdown() }
        }
      }

      test("native profile advertises and dispatches configured UI builder tools") {
        val nativeSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = FakeDaemonClientFactory(),
          )
        val nativeServer =
          DaemonMcpServer(
            nativeSupervisor,
            uiBuilderMcp =
              UiBuilderMcpAdapter(
                UiBuilderDesignApiClient(
                  actorId = "agent:0123456789ab",
                  transport =
                    UiBuilderHttpTransport { body ->
                      val requestId =
                        json
                          .parseToJsonElement(body)
                          .jsonObject
                          .getValue("requestId")
                          .jsonPrimitive
                          .content
                      UiBuilderHttpResponse(
                        status = 200,
                        body =
                          """{"schemaVersion":1,"requestId":"$requestId","response":{"type":"catalogs","catalogs":[]}}""",
                      )
                    },
                  requestId = { "native-call-1" },
                ),
              ),
          )
        val (c2s, sfc) = pipedPair()
        val (s2c, cfs) = pipedPair()
        val nativeSession = nativeServer.newSession(input = sfc, output = s2c)
        nativeSession.start()
        val nativeClient = McpTestClient(input = cfs, output = c2s)
        try {
          nativeClient.initialize()
          val tools = nativeClient.awaitToolsContaining("create_design")
          assertThat(tools.tools.map { it.name })
            .containsAtLeast("create_design", "list_components", "export_svg")

          val result = nativeClient.callTool("list_components")
          assertThat(result.raw["isError"]?.jsonPrimitive?.contentOrNull).isEqualTo("false")
          assertThat(result.firstTextContent()).contains("native-call-1")
          assertThat(result.firstTextContent()).contains("catalogs")
        } finally {
          runCatching { nativeClient.close() }
          runCatching { nativeSession.close() }
          runCatching { nativeSupervisor.shutdown() }
        }
      }

      test("status is available from bootstrap tool surface") {
        client.initialize()

        val bootstrapTools =
          json.decodeFromJsonElement(ListToolsResult.serializer(), client.request("tools/list"))
        assertThat(bootstrapTools.tools.map { it.name }).contains("status")

        val status = client.callTool("status").firstTextContent()
        val payload = json.parseToJsonElement(status).jsonObject
        assertThat(payload["schema"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("compose-preview-mcp-status/v1")
        assertThat(payload["ready"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(payload["toolCatalog"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull)
          .isAnyOf("loading", "ready")
      }

      test("status reports the server version and each running daemon's version") {
        client.initialize()
        val projectDir = tmp.newFolder("versioned")
        tmp.newFolder("versioned", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        warmDaemonFor(workspaceId, ":module")

        val payload =
          json.parseToJsonElement(client.callTool("status").firstTextContent()).jsonObject
        assertThat(payload["schema"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("compose-preview-mcp-status/v1")
        assertThat(payload["serverVersion"]?.jsonPrimitive?.contentOrNull).isEqualTo(MCP_VERSION)
        val daemon =
          payload["projects"]!!
            .jsonArray
            .single()
            .jsonObject["daemons"]!!
            .jsonArray
            .single()
            .jsonObject
        assertThat(daemon["module"]?.jsonPrimitive?.contentOrNull).isEqualTo(":module")
        assertThat(daemon["daemonVersion"]?.jsonPrimitive?.contentOrNull).isEqualTo("fake")
        assertThat(daemon["protocolVersion"]?.jsonPrimitive?.contentOrNull).isEqualTo("2")
      }

      test("bootstrap tools list_changed fires when full catalog completes inside grace period") {
        // A client served bootstrapToolDefs must still get notifications/tools/list_changed even if
        // the
        // full catalog loads well under TOOL_CATALOG_NOTIFY_DELAY_MS, or listChanged-only clients
        // never
        // see tools like `record_preview`.
        runCatching { client.close() }
        runCatching { session.close() }
        runCatching { supervisor.shutdown() }

        val gate = java.util.concurrent.CountDownLatch(1)
        val loaderEntered = java.util.concurrent.CountDownLatch(1)
        factory = FakeDaemonClientFactory()
        supervisor =
          DaemonSupervisor(descriptorProvider = FakeDescriptorProvider(), clientFactory = factory)
        server =
          DaemonMcpServer(
            supervisor = supervisor,
            fullToolDefsLoader = {
              loaderEntered.countDown()
              gate.await()
              listOf(
                ee.schimke.composeai.mcp.protocol.ToolDef(
                  name = "record_preview",
                  description = "stub for the test",
                  inputSchema =
                    Json.parseToJsonElement("""{"type":"object","properties":{}}""").jsonObject,
                ),
              )
            },
          )

        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        session =
          server.newSession(input = serverFromClient, output = serverToClient).also { it.start() }
        client = McpTestClient(input = clientFromServer, output = clientToServer)

        client.initialize()

        // Wait until the loader is actually blocked, otherwise we might race past the bootstrap
        // window.
        assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue()

        val bootstrap =
          json.decodeFromJsonElement(ListToolsResult.serializer(), client.request("tools/list"))
        assertThat(bootstrap.tools.map { it.name }).doesNotContain("record_preview")

        // Release the loader; the full catalog now resolves quickly — long before the 3s grace
        // window.
        gate.countDown()

        // The fix's contract: this notification arrives even though the load was not "delayed".
        client.expectNotification("notifications/tools/list_changed", 5_000)

        val full =
          json.decodeFromJsonElement(ListToolsResult.serializer(), client.request("tools/list"))
        assertThat(full.tools.map { it.name }).contains("record_preview")
      }

      test("register_project returns workspaceId and notifies list_changed") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val callResult =
          client.callTool(
            "register_project",
            buildJsonObject {
              put("path", projectDir.absolutePath)
              put("rootProjectName", "test-project")
            },
          )
        val text = callResult.firstTextContent()
        val payload = json.parseToJsonElement(text).jsonObject
        assertThat(payload["workspaceId"]?.jsonPrimitive?.contentOrNull).startsWith("test-project-")
        val n = client.expectNotification("notifications/resources/list_changed", 2_000)
        assertThat(n.method).isEqualTo("notifications/resources/list_changed")
      }

      test("register_project rejects a staged bazel --out directory and names the workspace") {
        client.initialize()
        val workspace = tmp.newFolder("bazel-workspace").canonicalFile
        File(workspace, "MODULE.bazel").writeText("")
        val out = File(workspace, "staged").apply { mkdirs() }
        File(out, "build/compose-previews/previews.json")
          .apply { parentFile.mkdirs() }
          .writeText("""{"previews":[]}""")
        val result =
          client.callTool("register_project", buildJsonObject { put("path", out.absolutePath) })
        assertThat(result.raw["isError"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        val text = result.firstTextContent()
        assertThat(text).contains("staged `compose-preview bazel --out` directory")
        assertThat(text).contains("register the Bazel workspace root instead: ${workspace.path}")
      }

      test("list_devices returns the daemon catalog projected to id widthDp heightDp density") {
        // No daemon needs to be spawned — list_devices reads directly from the shared
        // :daemon:core DeviceDimensions catalog.
        client.initialize()
        val result = client.callTool("list_devices")
        val payload = json.parseToJsonElement(result.firstTextContent()).jsonObject
        val devices =
          payload["devices"]?.jsonArray
            ?: error("list_devices payload must include 'devices' array")
        // Spot-check a phone, a Wear and a TV entry (shape plus a few dimensions) rather than
        // enumerating, which would couple this test to catalog membership.
        val byId = devices.associateBy { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
        val pixel5 =
          byId["id:pixel_5"]?.jsonObject ?: error("expected id:pixel_5 in list_devices output")
        assertThat(pixel5["widthDp"]?.jsonPrimitive?.contentOrNull?.toInt()).isEqualTo(393)
        assertThat(pixel5["heightDp"]?.jsonPrimitive?.contentOrNull?.toInt()).isEqualTo(851)
        assertThat(pixel5["density"]?.jsonPrimitive?.contentOrNull?.toDouble()).isEqualTo(2.75)
        assertThat(byId).containsKey("id:wearos_small_round")
        assertThat(byId).containsKey("id:tv_1080p")
        // Sorted alphabetically — same contract as InitializeResult.capabilities.knownDevices.
        val ids = devices.map { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull!! }
        assertThat(ids).isInOrder()
      }

      test("subscribe receives resources updated push when daemon emits renderFinished") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        val previewId = "com.example.Red"
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val expectedUri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.notifyOnly("resources/subscribe", buildJsonObject { put("uri", expectedUri) })
        // The subscribe is a request; use callRequest to await the response.
        val subResp =
          client.request("resources/subscribe", buildJsonObject { put("uri", expectedUri) })
        assertThat(subResp).isInstanceOf(JsonObject::class.java)

        val renderedPng = tmp.newFile("subscribed-render.png").apply { writeBytes(byteArrayOf(1)) }
        daemon.emitRenderFinished(previewId, renderedPng.absolutePath)
        val update = client.expectNotification("notifications/resources/updated", 2_000)
        val updatedUri = update.params?.get("uri")?.jsonPrimitive?.contentOrNull
        assertThat(updatedUri).isEqualTo(expectedUri)
      }

      test("override subscription rerenders and receives its exact uri after file change") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        val previewId = "com.example.Red"
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val rawOverrides = buildJsonObject {
          put("widthPx", 600)
          put("uiMode", "dark")
        }
        val overrideUri =
          PreviewUri(
              workspaceId = workspaceId,
              modulePath = ":module",
              previewFqn = previewId,
              overridesJson = rawOverrides.toString(),
            )
            .toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", overrideUri) })

        val response =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", "src/main/kotlin/com/example/Preview.kt")
              put("kind", "source")
              put("changeType", "modified")
            },
          )
        assertThat(response.firstTextContent()).contains("re-rendered 1 watched preview(s)")

        val rendered = daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(rendered).isEqualTo(listOf(previewId))
        assertThat(daemon.renderOverrides).hasSize(1)
        assertThat(daemon.renderOverrides.single()!!.widthPx).isEqualTo(600)
        assertThat(daemon.renderOverrides.single()!!.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)

        // A second edit with the same override set must queue another render rather than
        // deduplicating
        // onto the in-flight generation. The first render may already have captured the old source.
        val secondResponse =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", "src/main/kotlin/com/example/Preview.kt")
              put("kind", "source")
              put("changeType", "modified")
            },
          )
        assertThat(secondResponse.firstTextContent()).contains("re-rendered 1 watched preview(s)")
        assertThat(daemon.renderRequests.poll(200, TimeUnit.MILLISECONDS)).isNull()
        assertThat(daemon.renderOverrides).hasSize(1)

        val refreshPng1 =
          tmp.newFile("override-refresh-1.png").apply { writeBytes(byteArrayOf(1.toByte())) }
        daemon.emitRenderFinished(previewId, refreshPng1.absolutePath)
        val firstUpdate = client.expectNotification("notifications/resources/updated", 2_000)
        assertThat(firstUpdate.params?.get("uri")?.jsonPrimitive?.contentOrNull)
          .isEqualTo(overrideUri)
        val secondRender = daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(secondRender).isEqualTo(listOf(previewId))
        assertThat(daemon.renderOverrides).hasSize(2)
        assertThat(daemon.renderOverrides[1]!!.widthPx).isEqualTo(600)

        val refreshPng2 =
          tmp.newFile("override-refresh-2.png").apply { writeBytes(byteArrayOf(2.toByte())) }
        daemon.emitRenderFinished(previewId, refreshPng2.absolutePath)
        val secondUpdate = client.expectNotification("notifications/resources/updated", 2_000)
        assertThat(secondUpdate.params?.get("uri")?.jsonPrimitive?.contentOrNull)
          .isEqualTo(overrideUri)
      }

      test("watch propagates setVisible and setFocus to matching daemon") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        daemon.emitDiscovery("com.example.Blue")
        // Drain the two list_changed notifications produced.
        repeat(2) { client.expectNotification("notifications/resources/list_changed", 2_000) }

        // Watch only the Red preview.
        val watchResp =
          client.callTool(
            "watch",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":module")
              put("fqnGlob", "com.example.Red")
            },
          )
        assertThat(watchResp.firstTextContent()).contains("watching")
        val watchPayload = json.parseToJsonElement(watchResp.firstTextContent()).jsonObject
        assertThat(watchPayload["ready"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        val moduleState = watchPayload["modules"]!!.jsonArray.single().jsonObject
        assertThat(moduleState["discoveryReady"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(moduleState["previewCount"]?.jsonPrimitive?.contentOrNull?.toInt()).isEqualTo(2)

        val visible = daemon.visibleSets.poll(2_000, TimeUnit.MILLISECONDS)
        val focus = daemon.focusSets.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(visible).isEqualTo(listOf("com.example.Red"))
        assertThat(focus).isEqualTo(listOf("com.example.Red"))
      }

      test("watch awaitDiscovery waits for daemon startup and reports readiness") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val register =
          client.callTool(
            "register_project",
            buildJsonObject {
              put("path", projectDir.absolutePath)
              put("rootProjectName", "demo")
              putJsonArray("modules") { add(JsonPrimitive(":module")) }
            },
          )
        val workspaceId =
          WorkspaceId(
            json
              .parseToJsonElement(register.firstTextContent())
              .jsonObject["workspaceId"]!!
              .jsonPrimitive
              .content,
          )
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val watchResp =
          client.callTool(
            "watch",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("awaitDiscovery", true)
            },
          )
        val payload = json.parseToJsonElement(watchResp.firstTextContent()).jsonObject
        assertThat(payload["awaitDiscovery"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(payload["ready"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        // register_project's warm-up may have spawned the module first; either way it is one
        // daemon.
        val alreadyUp = payload["alreadyUp"]?.jsonPrimitive?.contentOrNull?.toInt() ?: 0
        val spawning = payload["spawning"]?.jsonPrimitive?.contentOrNull?.toInt() ?: 0
        assertThat(alreadyUp + spawning).isEqualTo(1)
        val moduleState = payload["modules"]!!.jsonArray.single().jsonObject
        assertThat(moduleState["module"]?.jsonPrimitive?.contentOrNull).isEqualTo(":module")
        assertThat(moduleState["spawned"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(moduleState["discoveryReady"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(moduleState["previewCount"]?.jsonPrimitive?.contentOrNull?.toInt()).isEqualTo(0)
        assertThat(factory.spawnHistory).hasSize(1)
      }

      test("classpathDirty respawn re-issues setVisible to the replacement daemon") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        // First daemon: spawn via watch, register interest, observe initial setVisible.
        val firstDaemon = warmDaemonFor(workspaceId, ":module")
        firstDaemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        client.callTool(
          "watch",
          buildJsonObject {
            put("workspaceId", workspaceId.value)
            put("module", ":module")
            put("fqnGlob", "com.example.Red")
          },
        )
        val firstVisible = firstDaemon.visibleSets.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(firstVisible).isEqualTo(listOf("com.example.Red"))

        // Trigger the classpathDirty respawn flow on the first daemon.
        firstDaemon.emitClasspathDirty()

        // Wait for the supervisor's async respawn to construct a second FakeDaemon. The supervisor
        // hands ownership of the new daemon to factory.spawnHistory[1].
        val deadline = System.currentTimeMillis() + 5_000
        while (factory.spawnHistory.size < 2 && System.currentTimeMillis() < deadline) {
          Thread.sleep(50)
        }
        assertThat(factory.spawnHistory.size).isAtLeast(2)
        val secondDaemon = factory.spawnHistory[1]

        // The replacement daemon emits its discovery; the fake descriptor's blank manifestPath
        // skips
        // `synthesiseInitialDiscovery`, so drive it manually.
        secondDaemon.emitDiscovery("com.example.Red")

        // The existing watch re-fires setVisible on the replacement: `onClasspathDirty` forgot the
        // propagator's memo, so the same set counts as new.
        val secondVisible = secondDaemon.visibleSets.poll(2_000, TimeUnit.MILLISECONDS)
        val secondFocus = secondDaemon.focusSets.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(secondVisible).isEqualTo(listOf("com.example.Red"))
        assertThat(secondFocus).isEqualTo(listOf("com.example.Red"))
      }

      test("history_list returns entries decorated with compose-preview-history URIs") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")

        val entry1 = buildJsonObject {
          put("id", "entry-1")
          put("previewId", "com.example.RedSquare")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:00:00Z")
          put("pngHash", "deadbeef")
          put("pngSize", 4218L)
          put("pngPath", "/tmp/r1.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 12L)
        }
        val entry2 = buildJsonObject {
          put("id", "entry-2")
          put("previewId", "com.example.RedSquare")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:01:00Z")
          put("pngHash", "cafef00d")
          put("pngSize", 4218L)
          put("pngPath", "/tmp/r2.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 13L)
        }
        daemon.setHistory(listOf(entry1, entry2))

        val resp =
          client.callTool(
            "history_list",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":module")
            },
          )
        val text = resp.firstTextContent()
        val parsed = json.parseToJsonElement(text).jsonObject
        assertThat(parsed["totalCount"]?.jsonPrimitive?.content?.toInt()).isEqualTo(2)
        val entries = parsed["entries"]!!.jsonArray
        assertThat(entries).hasSize(2)
        val firstUri = entries[0].jsonObject["resourceUri"]?.jsonPrimitive?.contentOrNull
        assertThat(firstUri)
          .isEqualTo(
            "compose-preview-history://${workspaceId.value}/_module/com.example.RedSquare/entry-1",
          )
      }

      test("history_diff forwards from to ids and decodes pngHashChanged") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")

        val entryA = buildJsonObject {
          put("id", "a")
          put("previewId", "com.example.X")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:00:00Z")
          put("pngHash", "AAAA")
          put("pngSize", 100L)
          put("pngPath", "/tmp/a.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 1L)
        }
        val entryB = buildJsonObject {
          put("id", "b")
          put("previewId", "com.example.X")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:01:00Z")
          put("pngHash", "BBBB")
          put("pngSize", 100L)
          put("pngPath", "/tmp/b.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 1L)
        }
        daemon.setHistory(listOf(entryA, entryB))

        val resp =
          client.callTool(
            "history_diff",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":module")
              put("from", "a")
              put("to", "b")
            },
          )
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["pngHashChanged"]?.jsonPrimitive?.content?.toBoolean()).isTrue()
        assertThat(parsed["fromMetadata"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("a")
        assertThat(parsed["toMetadata"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("b")
      }

      test("resources read on a compose-preview-history URI returns inline PNG bytes") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")

        val entry = buildJsonObject {
          put("id", "h-1")
          put("previewId", "com.example.X")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:00:00Z")
          put("pngHash", "AAAA")
          put("pngSize", 11L)
          put("pngPath", "/tmp/h-1.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 1L)
        }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)
        daemon.setHistory(listOf(entry))
        daemon.setHistoryInlineBytes("h-1", pngBytes)

        val historyUri = HistoryUri(workspaceId, ":module", "com.example.X", "h-1").toUri()
        val resp = client.request("resources/read", buildJsonObject { put("uri", historyUri) })
        val parsed = json.decodeFromJsonElement(ReadResourceResult.serializer(), resp)
        val blob = (parsed.contents.single() as ResourceContents.Blob).blob
        assertThat(java.util.Base64.getDecoder().decode(blob)).isEqualTo(pngBytes)
      }

      test(
        "historyAdded fires list_changed only for sessions interested in the matching live URI",
      ) {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")

        val entry = buildJsonObject {
          put("id", "added-1")
          put("previewId", "com.example.X")
          put("module", ":module")
          put("timestamp", "2026-04-30T10:00:00Z")
          put("pngHash", "AAAA")
          put("pngSize", 11L)
          put("pngPath", "/tmp/added.png")
          put("producer", "fake")
          put("trigger", "manual")
          putJsonObject("source") {
            put("kind", "fs")
            put("id", "fs:/tmp/h")
          }
          put("renderTookMs", 1L)
        }

        // Without any subscription/watch the targeted fan-out is silent — historyAdded fires for an
        // unrelated session and the test client sees nothing.
        daemon.emitHistoryAdded(entry)
        Thread.sleep(200) // small buffer in case a notification was about to arrive
        // Now subscribe the live preview's URI; the next historyAdded should fire list_changed.
        val liveUri = PreviewUri(workspaceId, ":module", "com.example.X").toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", liveUri) })
        daemon.emitHistoryAdded(entry)
        val n = client.expectNotification("notifications/resources/list_changed", 2_000)
        assertThat(n.method).isEqualTo("notifications/resources/list_changed")
      }

      test("resources read emits progress notifications when the client opts in") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Slow"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("slow.png")
        Files.write(pngFile.toPath(), pngBytes)

        // Stage the auto-emit but DELAY it for ~700ms so the 500ms progress-beat cadence has time
        // to fire at least once before the renderFinished arrives.
        daemon.autoRenderPngPath = { id ->
          if (id == previewId) {
            Thread.sleep(700)
            pngFile.absolutePath
          } else null
        }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val params = buildJsonObject {
          put("uri", uri)
          // Per MCP spec, `_meta.progressToken` is the client's opt-in handle.
          putJsonObject("_meta") { put("progressToken", JsonPrimitive("read-1")) }
        }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val readFuture =
          pool.submit<JsonObject> { client.request("resources/read", params, timeoutMs = 10_000) }

        val progress = client.expectNotification("notifications/progress", 5_000)
        val progressParams = progress.params
        assertThat(progressParams?.get("progressToken")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("read-1")
        // progress is a numeric millisecond elapsed counter
        val progressVal = progressParams?.get("progress")?.jsonPrimitive?.content?.toDouble() ?: 0.0
        assertThat(progressVal).isAtLeast(0.0)

        val readResp = readFuture.get(15, TimeUnit.SECONDS)
        pool.shutdown()
        val parsed = json.decodeFromJsonElement(ReadResourceResult.serializer(), readResp)
        val blob = (parsed.contents.single() as ResourceContents.Blob).blob
        assertThat(java.util.Base64.getDecoder().decode(blob)).isEqualTo(pngBytes)
      }

      test("concurrent resources read calls for the same URI both receive bytes") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)
        val pngFile = tmp.newFile("fake-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        // Two concurrent reads of the same URI must both complete on the same `renderFinished`.
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val futA =
          pool.submit<JsonObject> {
            client.request(
              "resources/read",
              buildJsonObject { put("uri", uri) },
              timeoutMs = 10_000,
            )
          }
        val futB =
          pool.submit<JsonObject> {
            client.request(
              "resources/read",
              buildJsonObject { put("uri", uri) },
              timeoutMs = 10_000,
            )
          }
        val readA = futA.get(15, TimeUnit.SECONDS)
        val readB = futB.get(15, TimeUnit.SECONDS)
        pool.shutdown()

        val parsedA = json.decodeFromJsonElement(ReadResourceResult.serializer(), readA)
        val parsedB = json.decodeFromJsonElement(ReadResourceResult.serializer(), readB)
        val blobA = (parsedA.contents.single() as ResourceContents.Blob).blob
        val blobB = (parsedB.contents.single() as ResourceContents.Blob).blob
        assertThat(java.util.Base64.getDecoder().decode(blobA)).isEqualTo(pngBytes)
        assertThat(java.util.Base64.getDecoder().decode(blobB)).isEqualTo(pngBytes)
      }

      test("set_visible and set_focus tools forward ids verbatim to the matching daemon") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")

        val visResp =
          client.callTool(
            "set_visible",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":module")
              putJsonArray("ids") {
                add(JsonPrimitive("com.example.A"))
                add(JsonPrimitive("com.example.B"))
              }
            },
          )
        assertThat(visResp.firstTextContent()).contains("forwarded 2 id(s)")
        val visible = daemon.visibleSets.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(visible).isEqualTo(listOf("com.example.A", "com.example.B"))

        val focusResp =
          client.callTool(
            "set_focus",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("module", ":module")
              putJsonArray("ids") { add(JsonPrimitive("com.example.A")) }
            },
          )
        assertThat(focusResp.firstTextContent()).contains("forwarded 1 id(s)")
        val focus = daemon.focusSets.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(focus).isEqualTo(listOf("com.example.A"))
      }

      test("render_preview with overrides forwards them to the daemon's renderNow") {
        // Overrides must reach the daemon on `render_preview`, and concurrent calls with different
        // overrides must not share one future (each caller gets its own bytes).
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)
        val pngFile = tmp.newFile("override-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val rendered =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "png")
              put(
                "overrides",
                buildJsonObject {
                  put("widthPx", 600)
                  put("heightPx", 800)
                  put("uiMode", "dark")
                  put("device", "id:pixel_5")
                  put("captureAdvanceMs", 250)
                  put("inspectionMode", false)
                  putJsonObject("material3Theme") {
                    putJsonObject("colorScheme") {
                      put("primary", "#FF336699")
                      put("onPrimary", "#FFFFFFFF")
                    }
                    putJsonObject("typography") {
                      putJsonObject("bodyLarge") {
                        put("fontSizeSp", 18)
                        put("lineHeightSp", 24)
                        put("fontWeight", 700)
                      }
                    }
                    putJsonObject("shapes") { put("medium", 16) }
                  }
                },
              )
            },
            timeoutMs = 10_000,
          )

        // The daemon recorded one renderNow carrying the sent overrides.
        assertThat(daemon.renderOverrides).hasSize(1)
        val firstOverrides = daemon.renderOverrides[0]
        assertThat(firstOverrides).isNotNull()
        assertThat(firstOverrides!!.widthPx).isEqualTo(600)
        assertThat(firstOverrides.heightPx).isEqualTo(800)
        assertThat(firstOverrides.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)
        assertThat(firstOverrides.device).isEqualTo("id:pixel_5")
        assertThat(firstOverrides.captureAdvanceMs).isEqualTo(250L)
        assertThat(firstOverrides.inspectionMode).isFalse()
        val material3Theme = firstOverrides.material3Theme!!
        assertThat(material3Theme.colorScheme["primary"]).isEqualTo("#FF336699")
        assertThat(material3Theme.typography["bodyLarge"]!!.fontWeight).isEqualTo(700)
        assertThat(material3Theme.shapes["medium"]).isEqualTo(16.0f)

        val resourceUri =
          rendered.raw["content"]!!
            .jsonArray
            .single { it.jsonObject["type"]!!.jsonPrimitive.content == "resource_link" }
            .jsonObject["uri"]!!
            .jsonPrimitive
            .content
        assertThat(resourceUri).contains("overrides=")
        client.request(
          "resources/read",
          buildJsonObject { put("uri", resourceUri) },
          timeoutMs = 10_000,
        )
        assertThat(daemon.renderOverrides).hasSize(2)
        val resourceOverrides = daemon.renderOverrides[1]
        assertThat(resourceOverrides).isNotNull()
        assertThat(resourceOverrides!!.widthPx).isEqualTo(600)
        assertThat(resourceOverrides.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)
        assertThat(resourceOverrides.material3Theme!!.colorScheme["primary"]).isEqualTo("#FF336699")

        // A second call without overrides triggers a fresh renderNow rather than deduping onto the
        // first.
        client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        assertThat(daemon.renderOverrides).hasSize(3)
        assertThat(daemon.renderOverrides[2]).isNull()

        // Passing the returned resource_link back to render_preview replays its overrides instead
        // of
        // silently rendering the default state.
        val replayed =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", resourceUri)
              put("observe", "png")
            },
            timeoutMs = 10_000,
          )
        assertThat(replayed.isError()).isFalse()
        assertThat(daemon.renderOverrides).hasSize(4)
        assertThat(daemon.renderOverrides[3]!!.widthPx).isEqualTo(600)
        assertThat(daemon.renderOverrides[3]!!.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)
        val replayedLink =
          replayed.raw["content"]!!
            .jsonArray
            .single { it.jsonObject["type"]!!.jsonPrimitive.content == "resource_link" }
            .jsonObject["uri"]!!
            .jsonPrimitive
            .content
        assertThat(PreviewUri.parseOrNull(replayedLink)!!.overridesJson)
          .isEqualTo(PreviewUri.parseOrNull(resourceUri)!!.overridesJson)

        // A conflicting explicit argument, or a tool that cannot apply overrides, is refused rather
        // than answering with pixels from a different state.
        val conflicting =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", resourceUri)
              putJsonObject("overrides") { put("widthPx", 320) }
            },
            timeoutMs = 10_000,
          )
        assertThat(conflicting.isError()).isTrue()
        assertThat(conflicting.firstTextContent()).contains("differ from the 'overrides' argument")
        val unsupported =
          client.callTool(
            "get_preview_extras",
            buildJsonObject {
              put("uri", resourceUri)
              put("kind", "compose/semantics")
            },
            timeoutMs = 10_000,
          )
        assertThat(unsupported.isError()).isTrue()
        assertThat(unsupported.firstTextContent()).contains("does not apply")
        assertThat(daemon.renderOverrides).hasSize(4)
      }

      test("render_preview observe hash returns sha and dimensions without a base64 image") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // A 24-byte PNG with a valid IHDR (width=40, height=30) so dimensions parse from the
        // header.
        val pngBytes =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a, // signature
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52, // IHDR length + "IHDR"
            0x00,
            0x00,
            0x00,
            0x28, // width = 40
            0x00,
            0x00,
            0x00,
            0x1e, // height = 30
          )
        val pngFile = tmp.newFile("observe-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["observe"]?.jsonPrimitive?.contentOrNull).isEqualTo("hash")
        assertThat(parsed["widthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("40")
        assertThat(parsed["heightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("30")
        assertThat(parsed["sizeBytes"]?.jsonPrimitive?.contentOrNull).isEqualTo("24")
        assertThat(parsed["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        // The observation has text plus its replayable resource link, but no inline base64 image.
        assertThat(resp.textContents()).hasSize(1)
        // The same observation, typed, for a client that reads the declared outputSchema.
        assertThat(resp.raw["structuredContent"]).isEqualTo(parsed)
        assertThat(
            resp.raw["_meta"]
              ?.jsonObject
              ?.get(DaemonMcpServer.VIEWER_PNG_META)
              ?.jsonPrimitive
              ?.contentOrNull,
          )
          .isEqualTo(Base64.getEncoder().encodeToString(pngBytes))
      }

      test(
        "render_preview file result for claude-code attaches viewer png in _meta without inline image",
      ) {
        client.initialize(clientName = "claude-code")
        val workspaceId = registerWorkspace(tmp.newFolder("workspace-claude"), "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.CardPreview"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Card.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngFile = tmp.newFile("claude-file-render.png")
        val img = java.awt.image.BufferedImage(32, 24, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        javax.imageio.ImageIO.write(img, "png", pngFile)
        val pngBytes = Files.readAllBytes(pngFile.toPath())
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val fileResp =
          client.callTool(
            "render_preview",
            buildJsonObject { put("uri", uri) },
            timeoutMs = 10_000,
          )
        assertThat(fileResp.isError()).isFalse()
        assertThat(fileResp.contentTypes()).doesNotContain("image")
        val metaPng =
          fileResp.raw["_meta"]
            ?.jsonObject
            ?.get(DaemonMcpServer.VIEWER_PNG_META)
            ?.jsonPrimitive
            ?.contentOrNull
        assertThat(metaPng).isNotNull()
        assertThat(Base64.getDecoder().decode(metaPng)).isEqualTo(pngBytes)

        // Explicit observe="png" already sends ContentBlock.Image, so `_meta` must not duplicate
        // it.
        val inlineResp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "png")
            },
            timeoutMs = 10_000,
          )
        assertThat(inlineResp.isError()).isFalse()
        assertThat(inlineResp.contentTypes()).contains("image")
        assertThat(inlineResp.raw["_meta"]?.jsonObject?.get(DaemonMcpServer.VIEWER_PNG_META))
          .isNull()
      }

      test("render_preview inline false returns png path and tracks file changes per session") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() {}")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val sharedPng = tmp.newFile("file-render-shared.png")
        val header =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52,
            0x00,
            0x00,
            0x00,
            0x28,
            0x00,
            0x00,
            0x00,
            0x1e,
          )
        val firstBytes = header + byteArrayOf(1)
        val secondBytes = header + byteArrayOf(2)
        Files.write(sharedPng.toPath(), firstBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) sharedPng.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        fun renderFile() =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "render_preview",
                  buildJsonObject {
                    put("uri", uri)
                    put("inline", false)
                  },
                  timeoutMs = 10_000,
                )
                .firstTextContent(),
            )
            .jsonObject

        val first = renderFile()
        val firstStablePng = File(first["pngPath"]!!.jsonPrimitive.content)
        assertThat(firstStablePng.canonicalPath).isNotEqualTo(sharedPng.canonicalPath)
        assertThat(firstStablePng.name).isEqualTo("${first["sha256"]!!.jsonPrimitive.content}.png")
        assertThat(firstStablePng.readBytes()).isEqualTo(firstBytes)
        assertThat(first["widthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("40")
        assertThat(first["heightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("30")
        assertThat(first["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        assertThat(first["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(first["durationMs"]?.jsonPrimitive?.contentOrNull?.toLong()).isAtLeast(0L)

        val unchanged = renderFile()
        assertThat(unchanged["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("false")

        sourceFile.writeText("@Preview fun Red() { /* edited */ }")
        Files.write(sharedPng.toPath(), secondBytes)
        client.callTool(
          "notify_file_changed",
          buildJsonObject {
            put("workspaceId", workspaceId.value)
            put("path", sourceFile.absolutePath)
          },
        )
        assertThat(daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)).isNotNull()

        val changed = renderFile()
        assertThat(changed["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(changed["sha256"]?.jsonPrimitive?.contentOrNull)
          .isNotEqualTo(first["sha256"]?.jsonPrimitive?.contentOrNull)
        assertThat(File(changed["pngPath"]!!.jsonPrimitive.content).readBytes())
          .isEqualTo(secondBytes)
        // The daemon reused and overwrote its output, but the earlier result remains replayable.
        assertThat(firstStablePng.readBytes()).isEqualTo(firstBytes)
        val cacheDir = firstStablePng.parentFile
        DaemonMcpMain.shutdown(server, supervisor)
        assertThat(cacheDir.exists()).isFalse()
      }

      test("notify_file_changed without a workspaceId uses the project that holds the path") {
        client.initialize()
        val outer = tmp.newFolder("notify-outer")
        val inner = File(outer, "nested").apply { mkdirs() }
        registerWorkspace(outer, "outer")
        val workspaceId = registerWorkspace(inner, "inner")
        val daemon = warmDaemonFor(workspaceId, ":app")
        // The deepest project holding the path wins when builds nest.
        val source = File(inner, "app/src/main/kotlin/Screen.kt").apply { parentFile.mkdirs() }
        source.writeText("fun Screen() {}")
        val result =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("path", source.absolutePath)
              put("kind", "resource")
            },
          )
        assertThat(result.isError()).isFalse()
        assertThat(daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)).isNotNull()

        val outside = tmp.newFile("Elsewhere.kt")
        val refused =
          client.callTool(
            "notify_file_changed",
            buildJsonObject { put("path", outside.absolutePath) },
          )
        assertThat(refused.isError()).isTrue()
        assertThat(refused.firstTextContent()).contains("not inside exactly one registered project")
      }

      test("an edit in a staged directory's origin workspace stays with the staged project") {
        client.initialize()
        val workspace =
          tmp.newFolder("bazel-workspace").apply { File(this, "MODULE.bazel").writeText("") }
        val staged = tmp.newFolder("staged")
        File(staged, ProjectDiscovery.STAGED_PREPARE_ORIGIN).apply {
          parentFile.mkdirs()
          writeText("""{"workspace":"${workspace.absolutePath}","args":["--out","$staged"]}""")
        }
        val workspaceId = registerWorkspace(staged, "staged")
        val daemon = warmDaemonFor(workspaceId, ":app")
        val source = File(workspace, "ui/Screen.kt").apply { parentFile.mkdirs() }
        source.writeText("fun Screen() {}")
        fun notify(withWorkspace: Boolean) =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("path", source.absolutePath)
              put("kind", "resource")
              if (withWorkspace) put("workspaceId", workspaceId.value)
            },
          )
        for (withWorkspace in listOf(false, true)) {
          val result = notify(withWorkspace)
          assertThat(result.isError()).isFalse()
          // Neither unresolved nor handed to the origin workspace as another build.
          assertThat(result.firstTextContent()).doesNotContain("is not in registered project")
          assertThat(daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)).isNotNull()
        }
        assertThat(supervisor.listProjects().map { it.workspaceId }).containsExactly(workspaceId)

        // A worktree under the origin is a checkout of its own, not the staged project's sources.
        val worktree =
          File(workspace, ".claude/worktrees/fix").apply {
            mkdirs()
            File(this, "MODULE.bazel").writeText("")
          }
        val worktreeSource = File(worktree, "ui/Screen.kt").apply { parentFile.mkdirs() }
        worktreeSource.writeText("fun Screen() {}")
        val rerouted =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("path", worktreeSource.absolutePath)
              put("workspaceId", workspaceId.value)
            },
          )
        assertThat(rerouted.firstTextContent()).contains("rendering from ${worktree.canonicalPath}")
      }

      test("initialize sends short local instructions naming render_preview preview") {
        val instructions = client.initialize()["instructions"]?.jsonPrimitive?.contentOrNull
        assertThat(instructions).contains("render_preview preview=<FunctionName>")
        assertThat(instructions).contains("find_previews_for_file")
        assertThat(instructions).contains("observe=hash")
        assertThat(instructions).contains("hosted catalog")
        assertThat(instructions!!.lines().size).isAtMost(10)
        // An unknown client gets no client-specific tail.
        assertThat(instructions).isEqualTo(DaemonMcpServer.LOCAL_INSTRUCTIONS)
      }

      test("initialize instructions end with a tail for the connecting client") {
        val claude =
          client.initialize(clientName = "claude-code")["instructions"]!!.jsonPrimitive.content
        assertThat(claude).startsWith(DaemonMcpServer.LOCAL_INSTRUCTIONS)
        assertThat(claude.lines().last()).contains("file-read tool")
        assertThat(claude.lines().size).isAtMost(10)

        restartSession(server)
        val antigravity =
          client
            .initialize(clientName = "antigravity-client")["instructions"]!!
            .jsonPrimitive
            .content
        assertThat(antigravity.lines().last()).contains("<agent-embed>")
      }

      test("render_preview defaults to the file result for a known agent client") {
        client.initialize(clientName = "codex-mcp-client")
        val uri = solidPreview("AgentDefault")

        val file =
          client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        val fileResult = json.parseToJsonElement(file.firstTextContent()).jsonObject
        assertThat(File(fileResult["pngPath"]!!.jsonPrimitive.content).exists()).isTrue()

        // An explicit inline=true, or an explicit observation, keeps the inline result.
        val inline =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("inline", true)
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        assertThat(inline.firstTextContent()).doesNotContain("pngPath")
      }

      test("render_preview auto-registers the client's Gradle root on first use") {
        val projectDir = tmp.newFolder("rooted")
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"rooted\"")
        restartSession(
          server,
          requestHandlers =
            mapOf(
              "roots/list" to
                { _ ->
                  buildJsonObject {
                    putJsonArray("roots") {
                      add(buildJsonObject { put("uri", projectDir.toPath().toUri().toString()) })
                    }
                  }
                },
            ),
        )
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        // Nothing matches (no daemons in the fake), but the workspace is now registered.
        val result =
          client.callTool("render_preview", buildJsonObject { put("preview", "Missing") })
        assertThat(result.isError()).isTrue()
        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(projectDir.canonicalPath)
      }

      test("render_matrix auto-registers the client's Gradle root and honours project") {
        val projectDir = tmp.newFolder("matrix-rooted")
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"matrix-rooted\"")
        restartSession(server, requestHandlers = rootsHandler(projectDir))
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        // render_matrix preview= must register the project on first use.
        val result = client.callTool("render_matrix", buildJsonObject { put("preview", "Missing") })
        assertThat(result.isError()).isTrue()
        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(projectDir.canonicalPath)

        // project= scopes the lookup to that build, which reports it is not prepared yet.
        val repo = samplesRepo()
        val scoped =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("preview", "StarterPreview")
              put("project", File(repo, "ComposeStarter").absolutePath)
            },
          )
        assertThat(scoped.firstTextContent())
          .startsWith("render_matrix: project not prepared: no Gradle wrapper")
      }

      test("render_preview auto-registers the working directory only when it is a Gradle build") {
        val notGradle = tmp.newFolder("plain")
        val cwdServer = DaemonMcpServer(supervisor, workingDirectory = notGradle)
        restartSession(cwdServer)
        client.initialize()
        client.callTool("render_preview", buildJsonObject { put("preview", "Anything") })
        assertThat(supervisor.listProjects()).isEmpty()

        notGradle.resolve("build.gradle").writeText("")
        client.callTool("render_preview", buildJsonObject { put("preview", "Anything") })
        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(notGradle.canonicalPath)
        cwdServer.shutdown()
      }

      test("render recovers when a failure made the supervisor forget the workspace") {
        client.initialize()
        val projectDir = tmp.newFolder("ComposeStarter")
        val workspaceId = registerWorkspace(projectDir, "ComposeStarter")
        val png = tmp.newFile("desync.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        factory.daemonConfigurer = { it.autoRenderPngPath = { png.absolutePath } }
        val uri = PreviewUri(workspaceId, ":app", "com.example.StarterKt.StarterPreview").toUri()
        fun render() =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("inline", false)
            },
            timeoutMs = 10_000,
          )
        assertThat(render().isError()).isFalse()

        // 3.79.0: a render failure tore the daemon down and every later call said "workspace not
        // registered". Losing the live project must not lose the registration.
        supervisor.shutdown()
        assertThat(supervisor.listProjects()).isEmpty()
        val recovered = render()
        assertThat(recovered.firstTextContent()).doesNotContain("not registered")
        assertThat(recovered.isError()).isFalse()

        // register_project on the same path keeps the id, and the next render works.
        supervisor.shutdown()
        assertThat(registerWorkspace(projectDir, "ComposeStarter")).isEqualTo(workspaceId)
        assertThat(render().isError()).isFalse()
      }

      test(
        "of several builds under the root a preview lookup registers only the one declaring it",
      ) {
        // wear-os-samples has no root settings.gradle, one build per sample: registering (and then
        // preparing) every build in reach is the costliest default (compose-ag-plugin#64).
        val repo = samplesRepo()
        declarePreview(File(repo, "ComposeAdvanced"), "AdvancedPreview")
        restartSession(server, requestHandlers = rootsHandler(repo))
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        client.callTool("render_preview", buildJsonObject { put("preview", "Missing") })
        assertThat(supervisor.listProjects()).isEmpty()

        client.callTool("render_preview", buildJsonObject { put("preview", "AdvancedPreview") })
        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(File(repo, "ComposeAdvanced").canonicalPath)
      }

      test("a packed bundle named as project is unpacked by the CLI and rendered from") {
        val bundle = tmp.newFile("catalog.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val launcher = tmp.newFile("compose-preview")
        val calls = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        // What `compose-preview bundle prepare <bundle> -o <workspace>` writes.
        val cli = GradleTaskRunner { _, _, arguments, _ ->
          calls += arguments
          val dir =
            File(arguments[arguments.indexOf("-o") + 1], "build/compose-previews").apply {
              mkdirs()
            }
          File(dir, "daemon-launch.json")
            .writeText(
              """{"schemaVersion":2,"modulePath":":catalog","variant":"desktop","enabled":true,""" +
                """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
                """"workingDirectory":"${dir.path}","manifestPath":"previews.json"}""",
            )
          File(dir, "previews.json")
            .writeText(
              """{"previews":[{"id":"com.example.CatalogPreview","className":"com.example",""" +
                """"functionName":"CatalogPreview"}]}""",
            )
          GradleTaskRunner.Result(0, "")
        }
        val bundleServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            homeDirectory = tmp.newFolder("home"),
            environment = emptyMap(),
            projectBootstrap = ProjectBootstrap(runner = cli, cli = { launcher }),
          )
        restartSession(bundleServer)
        client.initialize()

        client.callTool(
          "render_preview",
          buildJsonObject {
            put("preview", "CatalogPreview")
            put("project", bundle.absolutePath)
          },
        )

        assertThat(calls.single().take(3))
          .containsExactly("bundle", "prepare", bundle.canonicalPath)
        assertThat(factory.daemons.keys.map { it.second }).containsExactly(":catalog")
        bundleServer.shutdown()
      }

      test("a preview lookup in a multi-module build starts only the module that lists it") {
        // WearOAuth: one build, three modules. Rendering a preview in one started a daemon (and its
        // sandbox pool) for every module (compose-ag-plugin#64).
        val project = wearOAuthBuild()
        val desktop = DaemonMcpServer(supervisor, workingDirectory = null)
        restartSession(desktop)
        client.initialize()

        client.callTool(
          "render_preview",
          buildJsonObject {
            put("preview", "PkcePreview")
            put("project", project.absolutePath)
          },
        )

        assertThat(factory.daemons.keys.map { it.second }).containsExactly(":oauth-pkce")
        desktop.shutdown()
      }

      test("a misspelt preview name in a multi-module build starts no daemon") {
        // #246: no previews.json listed the name, so every module's daemon started before the
        // source
        // scan found nothing.
        val project = wearOAuthBuild()
        val desktop = DaemonMcpServer(supervisor, workingDirectory = null)
        restartSession(desktop)
        client.initialize()

        val missing =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "PkcePreviw")
              put("project", project.absolutePath)
            },
          )

        assertThat(factory.spawnHistory).isEmpty()
        assertThat(missing.firstTextContent()).contains("no preview matches 'PkcePreviw'")
        assertThat(missing.firstTextContent()).contains("2 previews in 2 modules")
        assertThat(
            missing.raw["structuredContent"]!!.jsonObject["suggestions"]!!.jsonArray.map {
              it.jsonPrimitive.content
            },
          )
          .contains("PkcePreview")
        desktop.shutdown()
      }

      test("a preview no previews json lists yet starts only the module declaring it") {
        // #246: a preview written since the last discovery started every module's daemon before the
        // rediscovery found it in one.
        val project = wearOAuthBuild()
        File(project, "gradlew").writeText("#!/bin/sh\n")
        File(project, "oauth-pkce/src/main/kotlin/Pkce.kt")
          .apply { parentFile.mkdirs() }
          .writeText("@Preview\n@Composable\nfun PkceWidePreview() {}\n")
        val manifest = File(project, "oauth-pkce/build/compose-previews/previews.json")
        assertThat(manifest.setLastModified(System.currentTimeMillis() - 60_000)).isTrue()
        val png = tmp.newFile("wide.png").also { writeSolidPng(it, 0xff00ffff.toInt()) }
        factory.daemonConfigurer = {
          it.advertisedManifestPath = manifest.absolutePath
          it.autoRenderPngPath = { png.absolutePath }
        }
        val discoveries = java.util.concurrent.atomic.AtomicInteger()
        val runner = GradleTaskRunner { _, _, arguments, _ ->
          if (
            ProjectBootstrap.DISCOVER_TASK !in arguments || "composePreviewDaemonStart" in arguments
          ) {
            return@GradleTaskRunner GradleTaskRunner.Result(1, "not under test")
          }
          discoveries.incrementAndGet()
          manifest.writeText(
            """{"previews":[{"id":"com.example.PkcePreview","className":"com.example",""" +
              """"functionName":"PkcePreview"},{"id":"com.example.PkceWidePreview",""" +
              """"className":"com.example","functionName":"PkceWidePreview"}]}""",
          )
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val desktop =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap =
              ProjectBootstrap(
                initScripts =
                  InitScripts(environment = emptyMap(), userHome = tmp.newFolder("home")),
                runner = runner,
              ),
          )
        restartSession(desktop)
        client.initialize()

        val resolved =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "PkceWidePreview")
              put("project", project.absolutePath)
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )

        assertThat(resolved.firstTextContent()).doesNotContain("no preview matches")
        assertThat(discoveries.get()).isEqualTo(1)
        assertThat(factory.daemons.keys.map { it.second }).containsExactly(":oauth-pkce")
        desktop.shutdown()
      }

      test("a preview in a module without a launch descriptor starts no other module") {
        // #246: a module whose daemon-launch.json is missing was never checked, so each of its
        // previews
        // started every other module's daemon.
        val project = wearOAuthBuild(":oauth-shared" to "SharedPreview")
        File(project, "oauth-device-grant/build/compose-previews/daemon-launch.json").delete()
        File(project, "oauth-device-grant/src/main/kotlin/DeviceGrant.kt")
          .apply { parentFile.mkdirs() }
          .writeText("@Preview\n@Composable\nfun DeviceGrantPreview() {}\n")
        val desktop = DaemonMcpServer(supervisor, workingDirectory = null)
        restartSession(desktop)
        client.initialize()

        client.callTool(
          "render_preview",
          buildJsonObject {
            put("preview", "DeviceGrantPreview")
            put("project", project.absolutePath)
          },
        )

        assertThat(factory.spawnHistory).isEmpty()
        desktop.shutdown()
      }

      test("a preview lookup over several builds bootstraps only the one declaring it") {
        val repo = samplesRepo()
        declarePreview(File(repo, "ComposeStarter"), "GreetingScreenPreview")
        File(repo, "ComposeAdvanced/gradlew").writeText("#!/bin/sh\n")
        val ran = java.util.concurrent.CopyOnWriteArrayList<File>()
        val bootServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = recordingRunner(ran)),
          )
        restartSession(bootServer, requestHandlers = rootsHandler(repo))
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        // compose-ag-plugin#64: every build was bootstrapped in turn, the first one (not the one
        // holding the preview) first.
        val result =
          client.callTool(
            "render_preview",
            buildJsonObject { put("preview", "GreetingScreenPreview") },
          )
        assertThat(ran).containsExactly(File(repo, "ComposeStarter").canonicalFile)
        assertThat(result.firstTextContent()).contains("project not prepared")
        bootServer.shutdown()
      }

      test("a preview lookup declared in several or no unprepared builds runs no Gradle") {
        val repo = samplesRepo()
        declarePreview(File(repo, "ComposeStarter"), "DefaultPreview")
        declarePreview(File(repo, "ComposeAdvanced"), "DefaultPreview")
        val ran = java.util.concurrent.CopyOnWriteArrayList<File>()
        val bootServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = recordingRunner(ran)),
          )
        restartSession(bootServer, requestHandlers = rootsHandler(repo))
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        val both =
          client
            .callTool("render_preview", buildJsonObject { put("preview", "DefaultPreview") })
            .firstTextContent()
        assertThat(both).contains("2 builds declare fun DefaultPreview(")
        assertThat(both).contains("Pass project=<absolute path>")
        assertThat(both).contains(File(repo, "ComposeStarter").canonicalPath)

        val neither =
          client
            .callTool("render_preview", buildJsonObject { put("preview", "NoSuchPreview") })
            .firstTextContent()
        assertThat(neither).contains("Candidate builds")
        assertThat(supervisor.listProjects()).isEmpty()
        assertThat(ran).isEmpty()
        bootServer.shutdown()
      }

      test("with no roots a remembered build declaring the preview is registered") {
        // compose-ag-plugin#63: Antigravity starts the server in its plugin directory and sends no
        // roots; the error named the one build that held the preview instead of using it.
        val plain = tmp.newFolder("plugin-dir")
        val repo = samplesRepo()
        declarePreview(File(repo, "ComposeStarter"), "GreetingScreenPreview")
        supervisor.workspaceStore.remember(
          "ComposeStarter-0",
          File(repo, "ComposeStarter"),
          "ComposeStarter",
        )
        supervisor.workspaceStore.remember(
          "ComposeAdvanced-0",
          File(repo, "ComposeAdvanced"),
          "ComposeAdvanced",
        )
        val ran = java.util.concurrent.CopyOnWriteArrayList<File>()
        val cwdServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = plain,
            projectBootstrap = ProjectBootstrap(runner = recordingRunner(ran)),
          )
        restartSession(cwdServer)
        client.initialize()

        val text =
          client
            .callTool("render_preview", buildJsonObject { put("preview", "GreetingScreenPreview") })
            .firstTextContent()
        assertThat(text).doesNotContain("no project registered")
        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(File(repo, "ComposeStarter").canonicalPath)
        assertThat(ran).containsExactly(File(repo, "ComposeStarter").canonicalFile)
        cwdServer.shutdown()
      }

      test("a sibling of a restored build is still discovered on a preview lookup") {
        val repo = samplesRepo()
        // Only ComposeStarter was saved before the restart.
        supervisor.workspaceStore.remember(
          "ComposeStarter-0",
          File(repo, "ComposeStarter"),
          "ComposeStarter",
        )
        declarePreview(File(repo, "ComposeAdvanced"), "AdvancedPreview")
        restartSession(server, requestHandlers = rootsHandler(repo))
        client.initialize(capabilities = buildJsonObject { putJsonObject("roots") {} })

        client.callTool("render_preview", buildJsonObject { put("preview", "AdvancedPreview") })

        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(
            File(repo, "ComposeStarter").canonicalPath,
            File(repo, "ComposeAdvanced").canonicalPath,
          )
        assertThat(
            supervisor.listProjects().single { it.path.name == "ComposeStarter" }.workspaceId.value,
          )
          .isEqualTo("ComposeStarter-0")
      }

      test("the project argument registers the build around any folder in one call") {
        val repo = samplesRepo()
        // Claude Desktop's chat: no roots, and the server was started from `/`.
        val desktop = DaemonMcpServer(supervisor, workingDirectory = File("/"))
        restartSession(desktop)
        client.initialize()

        val result =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "StarterPreview")
              put("project", File(repo, "ComposeStarter/app/src").absolutePath)
            },
          )

        assertThat(supervisor.listProjects().map { it.path.canonicalPath })
          .containsExactly(File(repo, "ComposeStarter").canonicalPath)
        // No gradlew in the fixture: reported as unprepared, never as a missing preview.
        assertThat(result.firstTextContent())
          .startsWith("render_preview: project not prepared: no Gradle wrapper")
        assertThat(result.firstTextContent()).doesNotContain("no preview matches")

        val relative =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "StarterPreview")
              put("project", "ComposeStarter")
            },
          )
        assertThat(relative.firstTextContent()).contains("must be an absolute path")
        val schema =
          client.awaitToolsContaining("render_matrix").tools.filter {
            it.name in setOf("render_preview", "render_matrix", "find_previews_for_file")
          }
        assertThat(schema).hasSize(3)
        schema.forEach {
          assertThat(it.inputSchema.toString()).contains("Only needed when the host")
        }
        desktop.shutdown()
      }

      test("nothing registered says what was tried and how to name a project") {
        val plain = tmp.newFolder("not-a-build")
        val used = samplesRepo().resolve("ComposeAdvanced")
        supervisor.workspaceStore.remember("ComposeAdvanced-0", used, "ComposeAdvanced")
        val cwdServer = DaemonMcpServer(supervisor, workingDirectory = plain)
        restartSession(cwdServer)
        client.initialize()

        val text =
          client
            .callTool("render_preview", buildJsonObject { put("preview", "Anything") })
            .firstTextContent()

        assertThat(text).contains("Tried ${plain.path} (the working directory): not Gradle builds")
        assertThat(text).contains("Pass project=<absolute path>")
        assertThat(text).contains("Candidate builds: ${used.absolutePath}")
        assertThat(text.indexOf("Tried")).isLessThan(text.indexOf("Pass project="))
        assertThat(text.indexOf("Pass project=")).isLessThan(text.indexOf("Candidate builds"))
        cwdServer.shutdown()
      }

      test("status with nothing registered says what was tried and names candidate builds") {
        val plain = tmp.newFolder("status-not-a-build")
        val used = samplesRepo().resolve("ComposeStarter")
        supervisor.workspaceStore.remember("ComposeStarter-0", used, "ComposeStarter")
        val cwdServer = DaemonMcpServer(supervisor, workingDirectory = plain)
        restartSession(cwdServer)
        client.initialize()

        val payload =
          json.parseToJsonElement(client.callTool("status").firstTextContent()).jsonObject
        assertThat(payload["projects"]?.jsonArray).isEmpty()
        val hint = payload["projectHint"]!!.jsonObject
        assertThat(hint["message"]?.jsonPrimitive?.contentOrNull)
          .contains("Tried ${plain.path} (the working directory): not Gradle builds")
        assertThat(hint["message"]?.jsonPrimitive?.contentOrNull)
          .contains("Candidate builds: ${used.absolutePath}")
        assertThat(hint["triedSource"]?.jsonPrimitive?.contentOrNull).isEqualTo("workingDirectory")
        assertThat(hint["candidateBuilds"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactly(used.absolutePath)
        // status only reports: nothing was registered or restored.
        assertThat(supervisor.listProjects()).isEmpty()
        cwdServer.shutdown()
      }

      test("status names a build at the working directory as what the first render registers") {
        val build = tmp.newFolder("status-build")
        build.resolve("settings.gradle.kts").writeText("")
        val cwdServer = DaemonMcpServer(supervisor, workingDirectory = build)
        restartSession(cwdServer)
        client.initialize()

        val payload =
          json.parseToJsonElement(client.callTool("status").firstTextContent()).jsonObject
        val hint = payload["projectHint"]!!.jsonObject
        assertThat(hint["message"]?.jsonPrimitive?.contentOrNull)
          .contains("render_preview registers it on first use")
        assertThat(hint["candidateBuilds"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactly(build.canonicalPath)

        // Once a project is registered the hint is gone.
        client.callTool("render_preview", buildJsonObject { put("preview", "Anything") })
        val after = json.parseToJsonElement(client.callTool("status").firstTextContent()).jsonObject
        assertThat(after["projectHint"]).isNull()
        cwdServer.shutdown()
      }

      test("an unprepared build is bootstrapped through the init script on first use") {
        val project = tmp.newFolder("no-descriptor")
        File(project, "settings.gradle.kts").writeText("include(\":app\")")
        File(project, "gradlew").writeText("#!/bin/sh\n")
        val initScript = tmp.newFile("apply-compose-ai-preview.init.gradle.kts")
        val calls = mutableListOf<List<String>>()
        var writeDescriptor = false
        val runner = GradleTaskRunner { root, _, arguments, onLine ->
          calls += arguments
          onLine("> Task :app:composePreviewDiscover")
          if (!writeDescriptor)
            return@GradleTaskRunner GradleTaskRunner.Result(1, "* What went wrong:\nboom")
          val dir = File(root, "app/build/compose-previews").apply { mkdirs() }
          File(dir, "daemon-launch.json")
            .writeText(
              """{"schemaVersion":2,"modulePath":":app","variant":"desktop","enabled":true,""" +
                """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
                """"workingDirectory":"${dir.parentFile.parent}","manifestPath":"manifest.json"}""",
            )
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val bootstrap =
          ProjectBootstrap(
            initScripts =
              InitScripts(
                environment = mapOf("COMPOSE_PREVIEW_INIT_SCRIPT" to initScript.absolutePath),
                userHome = tmp.root,
              ),
            runner = runner,
          )
        val bootServer =
          DaemonMcpServer(supervisor, workingDirectory = null, projectBootstrap = bootstrap)
        restartSession(bootServer)
        client.initialize()

        fun render() =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "AppPreview")
              put("project", project.absolutePath)
            },
          )

        val failed = render().firstTextContent()
        assertThat(failed)
          .startsWith("render_preview: project not prepared: ./gradlew composePreviewDiscover")
        assertThat(failed).contains("boom")
        assertThat(failed).doesNotContain("no preview matches")

        writeDescriptor = true
        val prepared = render().firstTextContent()
        assertThat(prepared).doesNotContain("project not prepared")
        assertThat(calls).hasSize(2)
        assertThat(calls.last())
          .containsAtLeast(
            "--init-script",
            initScript.absolutePath,
            "composePreviewDiscover",
            "composePreviewDaemonStart",
          )
        val id = supervisor.listProjects().single().workspaceId
        assertThat(factory.daemons.keys).contains(id to ":app")

        // Prepared now: no further Gradle run.
        render()
        assertThat(calls).hasSize(2)
        bootServer.shutdown()
      }

      test(
        "a cold render past the call budget returns pending and the retry attaches to the bootstrap",
      ) {
        val project = tmp.newFolder("slow-bootstrap")
        File(project, "settings.gradle.kts").writeText("include(\":app\")")
        File(project, "gradlew").writeText("#!/bin/sh\n")
        val release = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val runner = GradleTaskRunner { root, _, _, _ ->
          runs.incrementAndGet()
          release.await(30, TimeUnit.SECONDS)
          val dir = File(root, "app/build/compose-previews").apply { mkdirs() }
          File(dir, "daemon-launch.json")
            .writeText(
              """{"schemaVersion":2,"modulePath":":app","variant":"desktop","enabled":true,""" +
                """"mainClass":"x","classpath":[],"jvmArgs":[],"systemProperties":{},""" +
                """"workingDirectory":"${dir.parentFile.parent}","manifestPath":"manifest.json"}""",
            )
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val budgetServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = runner),
            callBudgetMs = 500,
          )
        restartSession(budgetServer)
        client.initialize()
        val args = buildJsonObject {
          put("preview", "AppPreview")
          put("project", project.absolutePath)
        }

        val first = client.callTool("render_preview", args)
        assertThat(first.isError()).isFalse()
        val pending = json.parseToJsonElement(first.firstTextContent()).jsonObject
        assertThat(pending["pending"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(pending["phase"]?.jsonPrimitive?.contentOrNull).isEqualTo("starting")
        assertThat(pending["retryAfterMs"]?.jsonPrimitive?.contentOrNull).isNotNull()
        assertThat(pending["message"]?.jsonPrimitive?.contentOrNull)
          .contains("render_preview again")

        // Still bootstrapping: the retry waits on the same run rather than starting another.
        val second = client.callTool("render_preview", args)
        assertThat(second.firstTextContent()).contains("\"pending\":true")
        assertThat(runs.get()).isEqualTo(1)

        release.countDown()
        val done = client.callTool("render_preview", args, timeoutMs = 10_000)
        assertThat(done.firstTextContent()).doesNotContain("\"pending\"")
        assertThat(runs.get()).isEqualTo(1)
        assertThat(factory.daemons.keys)
          .contains(supervisor.listProjects().single().workspaceId to ":app")
        budgetServer.shutdown()
      }

      test(
        "a finished budgeted call nobody collected is swept and a closed session drops its calls",
      ) {
        val project = tmp.newFolder("uncollected")
        File(project, "settings.gradle.kts").writeText("include(\":app\")")
        File(project, "gradlew").writeText("#!/bin/sh\n")
        val release = java.util.concurrent.CountDownLatch(1)
        val runner = GradleTaskRunner { _, _, _, _ ->
          release.await(30, TimeUnit.SECONDS)
          GradleTaskRunner.Result(1, "* What went wrong:\nboom")
        }
        val budgetServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = runner),
            callBudgetMs = 300,
            uncollectedCallResultTtlMs = 1,
          )
        restartSession(budgetServer)
        client.initialize()
        fun render(preview: String) =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", preview)
              put("project", project.absolutePath)
            },
          )

        // The pending call finishes but its retry never comes.
        assertThat(render("Abandoned").firstTextContent()).contains("\"pending\":true")
        assertThat(budgetServer.inFlightCallCount()).isEqualTo(1)
        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        // Any later budgeted call sweeps it once it has finished and outlived its TTL.
        while (budgetServer.inFlightCallCount() > 0 && System.nanoTime() < deadline) {
          render("Other")
        }
        assertThat(budgetServer.inFlightCallCount()).isEqualTo(0)

        // A call still pending when its session closes is dropped with the session.
        val stuck = java.util.concurrent.CountDownLatch(1)
        val stuckServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap =
              ProjectBootstrap(
                runner =
                  GradleTaskRunner { _, _, _, _ ->
                    stuck.await(30, TimeUnit.SECONDS)
                    GradleTaskRunner.Result(1, "boom")
                  },
              ),
            callBudgetMs = 300,
          )
        restartSession(stuckServer)
        client.initialize()
        assertThat(render("Abandoned").firstTextContent()).contains("\"pending\":true")
        assertThat(stuckServer.inFlightCallCount()).isEqualTo(1)
        restartSession(stuckServer)
        assertThat(stuckServer.inFlightCallCount()).isEqualTo(0)
        stuck.countDown()
        budgetServer.shutdown()
        stuckServer.shutdown()
      }

      test("register_project returns at once and warms the project in the background") {
        val project = tmp.newFolder("warm-on-register")
        File(project, "settings.gradle.kts").writeText("include(\":app\")")
        File(project, "gradlew").writeText("#!/bin/sh\n")
        val release = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val runner = GradleTaskRunner { root, _, _, _ ->
          runs.incrementAndGet()
          release.await(30, TimeUnit.SECONDS)
          writeAppDescriptor(root)
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val warmServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = runner),
          )
        restartSession(warmServer)
        client.initialize()

        val started = System.nanoTime()
        val result =
          client.callTool("register_project", buildJsonObject { put("path", project.absolutePath) })
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        // The Gradle bootstrap is still blocked on the latch: registration did not wait for it.
        assertThat(release.count).isEqualTo(1)
        assertThat(elapsedMs).isLessThan(5_000)
        val payload = json.parseToJsonElement(result.firstTextContent()).jsonObject
        assertThat(payload["warming"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        val id = WorkspaceId(payload["workspaceId"]!!.jsonPrimitive.content)
        awaitCondition("the warm-up's Gradle bootstrap") { runs.get() == 1 }

        release.countDown()
        awaitCondition("the warm-up's daemon spawn") { factory.daemons.containsKey(id to ":app") }
        assertThat(runs.get()).isEqualTo(1)
        assertThat(factory.spawnHistory).hasSize(1)
        warmServer.shutdown()
      }

      test("only the project named in register_project is warmed, never auto-registered siblings") {
        val repo = samplesRepo()
        listOf("ComposeStarter", "ComposeAdvanced").forEach {
          File(repo, "$it/gradlew").writeText("#!/bin/sh\n")
        }
        val preparedRoots = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runner = GradleTaskRunner { root, _, _, _ ->
          preparedRoots += root.canonicalPath
          writeAppDescriptor(root)
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val warmServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap = ProjectBootstrap(runner = runner),
          )
        restartSession(warmServer)
        client.initialize()

        // A project argument naming the folder above both builds registers them as siblings.
        client.callTool(
          "find_previews_for_file",
          buildJsonObject {
            put("path", File(repo, "ComposeStarter/app/src/Missing.kt").absolutePath)
            put("project", repo.absolutePath)
          },
        )
        assertThat(supervisor.listProjects()).hasSize(2)
        Thread.sleep(300)
        assertThat(preparedRoots).isEmpty()
        assertThat(factory.spawnHistory).isEmpty()

        val starter = File(repo, "ComposeStarter")
        client.callTool("register_project", buildJsonObject { put("path", starter.absolutePath) })
        awaitCondition("the warm-up's daemon spawn") { factory.spawnHistory.size == 1 }
        Thread.sleep(300)
        assertThat(preparedRoots).containsExactly(starter.canonicalPath)
        assertThat(factory.daemons.keys.map { it.first })
          .containsExactly(
            supervisor.listProjects().single { it.path == starter.canonicalFile }.workspaceId,
          )
        warmServer.shutdown()
      }

      test("a render right after register_project attaches to the warm-up's daemon") {
        client.initialize()
        val project = tmp.newFolder("WarmStarter")
        writeAppDescriptor(project)
        val png = tmp.newFile("warm.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        // A slow spawn, so the render arrives while the warm-up is still inside it.
        factory.daemonConfigurer = { daemon ->
          Thread.sleep(500)
          daemon.autoRenderPngPath = { png.absolutePath }
        }
        val workspaceId = registerWorkspace(project, "WarmStarter")
        val uri = PreviewUri(workspaceId, ":app", "com.example.StarterKt.StarterPreview").toUri()

        val result =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("inline", false)
            },
            timeoutMs = 10_000,
          )

        assertThat(result.isError()).isFalse()
        assertThat(factory.spawnHistory).hasSize(1)
        assertThat(factory.daemons.keys).containsExactly(workspaceId to ":app")
      }

      test(
        "a slow render past the call budget returns pending and the retry collects the same render",
      ) {
        supervisor.shutdown()
        factory = FakeDaemonClientFactory()
        supervisor =
          DaemonSupervisor(descriptorProvider = FakeDescriptorProvider(), clientFactory = factory)
        val budgetServer = DaemonMcpServer(supervisor, workingDirectory = null, callBudgetMs = 500)
        restartSession(budgetServer)
        client.initialize()
        val projectDir = tmp.newFolder("slow-render")
        tmp.newFolder("slow-render", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Slow"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val args = buildJsonObject {
          put("uri", PreviewUri(workspaceId, ":module", previewId).toUri())
          put("observe", "hash")
        }

        // No autoRenderPngPath: the daemon accepts renderNow and never finishes on its own.
        val first = client.callTool("render_preview", args)
        assertThat(first.isError()).isFalse()
        val pending = json.parseToJsonElement(first.firstTextContent()).jsonObject
        assertThat(pending["pending"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(pending["phase"]?.jsonPrimitive?.contentOrNull).isEqualTo("rendering")
        assertThat(daemon.renderRequests.poll(2, TimeUnit.SECONDS)).containsExactly(previewId)

        val second = client.callTool("render_preview", args)
        assertThat(second.firstTextContent()).contains("\"pending\":true")
        assertThat(daemon.renderRequests.poll(200, TimeUnit.MILLISECONDS)).isNull()

        val png = tmp.newFile("slow-render.png")
        writeSolidPng(png, 0xFFFF0000.toInt())
        daemon.emitRenderFinished(previewId, png.absolutePath)
        val done = client.callTool("render_preview", args, timeoutMs = 10_000)
        assertThat(done.isError()).isFalse()
        val parsed = json.parseToJsonElement(done.firstTextContent()).jsonObject
        assertThat(parsed["observe"]?.jsonPrimitive?.contentOrNull).isEqualTo("hash")
        assertThat(daemon.renderRequests.poll(200, TimeUnit.MILLISECONDS)).isNull()
        budgetServer.shutdown()
      }

      test("render_preview resolves a preview name and lists the other variant matches") {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("named"), "named")
        val daemon = warmDaemonFor(workspaceId, ":app")
        val small = "com.example.MainActivityKt.ListScreenPreview_Devices - Small Round"
        val large = "com.example.MainActivityKt.ListScreenPreview_Devices - Large Round"
        listOf(small, large).forEach {
          daemon.emitDiscovery(it, functionName = "ListScreenPreview")
          client.expectNotification("notifications/resources/list_changed", 2_000)
        }
        daemon.emitDiscovery("com.example.MainActivityKt.DetailPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("named.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        fun render(name: String) =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", name)
              put("inline", false)
            },
            timeoutMs = 10_000,
          )

        val first =
          json.parseToJsonElement(render("ListScreenPreview").firstTextContent()).jsonObject
        assertThat(first["uri"]!!.jsonPrimitive.content)
          .isEqualTo(PreviewUri(workspaceId, ":app", large).toUri())
        assertThat(first["otherMatches"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactly(PreviewUri(workspaceId, ":app", small).toUri())
        assertThat(first["cardPath"]).isNull()

        val bySuffix =
          json
            .parseToJsonElement(render("MainActivityKt.DetailPreview").firstTextContent())
            .jsonObject
        assertThat(bySuffix["uri"]!!.jsonPrimitive.content)
          .isEqualTo(
            PreviewUri(workspaceId, ":app", "com.example.MainActivityKt.DetailPreview").toUri(),
          )
        assertThat(bySuffix["otherMatches"]).isNull()

        val missing = render("ListScreenPrevew")
        assertThat(missing.isError()).isTrue()
        assertThat(missing.firstTextContent())
          .isEqualTo(
            "render_preview: no preview matches 'ListScreenPrevew'. Closest: ListScreenPreview, " +
              "DetailPreview (3 previews in 1 module). Call find_previews_for_file with the source file " +
              "to list its previews.",
          )
        assertThat(
            missing.raw["structuredContent"]!!.jsonObject["suggestions"]!!.jsonArray.map {
              it.jsonPrimitive.content
            },
          )
          .containsExactly("ListScreenPreview", "DetailPreview")
          .inOrder()
      }

      test(
        "render_preview writes an Antigravity card by default and into the conversation directory",
      ) {
        val home = tmp.newFolder("home")
        val brain = File(home, ".gemini/antigravity/brain/conv-1").apply { mkdirs() }
        val cardServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            environment = mapOf("ANTIGRAVITY_CONVERSATION_ID" to "conv-1"),
            homeDirectory = home,
          )
        restartSession(cardServer)
        client.initialize(clientName = "antigravity-client")
        val workspaceId = registerWorkspace(tmp.newFolder("card"), "card")
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.CardPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("card.png")
        writeSolidPng(png, 0xff0000ff.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        // No inline argument: Antigravity gets the file result, and with it the card.
        val result =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "render_preview",
                  buildJsonObject { put("preview", "CardPreview") },
                  timeoutMs = 10_000,
                )
                .firstTextContent(),
            )
            .jsonObject
        val cardFile = File(result["cardPath"]!!.jsonPrimitive.content)
        assertThat(cardFile.parentFile.canonicalPath).isEqualTo(brain.canonicalPath)
        assertThat(result["embed"]!!.jsonPrimitive.content)
          .isEqualTo("<agent-embed src=\"${cardFile.toPath().toUri()}\"></agent-embed>")
        val html = cardFile.readText()
        val marker = "<script type=\"application/json\" id=\"compose-preview-result\">"
        assertThat(html)
          .startsWith(
            object {}.javaClass.classLoader.getResource("compose-preview-viewer.html")!!.readText(),
          )
        val block = html.substringAfterLast(marker).substringBefore("</script>")
        assertThat(block).doesNotContain("<")
        val envelope = json.parseToJsonElement(block).jsonObject
        assertThat(envelope["version"]!!.jsonPrimitive.content).isEqualTo("1")
        assertThat(envelope["arguments"]!!.jsonObject["uri"]!!.jsonPrimitive.content)
          .isEqualTo(result["uri"]!!.jsonPrimitive.content)
        val content = envelope["result"]!!.jsonObject["content"]!!.jsonArray
        assertThat(
            Base64.getDecoder().decode(content[0].jsonObject["data"]!!.jsonPrimitive.content),
          )
          .isEqualTo(png.readBytes())
        val summary = json.parseToJsonElement(content[1].jsonObject["text"]!!.jsonPrimitive.content)
        assertThat(summary.jsonObject.keys).containsExactly("uri", "widthPx", "heightPx", "sha256")

        // An explicit inline request keeps the inline observation and writes no card.
        val inline =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "CardPreview")
              put("inline", true)
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        assertThat(inline.firstTextContent()).doesNotContain("cardPath")
        cardServer.shutdown()
      }

      test("render_preview card is refused over the size cap and falls back next to the png") {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("big"), "big")
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.BigPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val small = tmp.newFile("small.png")
        writeSolidPng(small, 0xffff0000.toInt())
        val big = tmp.newFile("big.png")
        val noise = BufferedImage(400, 400, BufferedImage.TYPE_INT_ARGB)
        val random = java.util.Random(1)
        for (y in 0 until 400) for (x in 0 until 400) noise.setRGB(x, y, random.nextInt())
        ImageIO.write(noise, "png", big)
        var path = small.absolutePath
        daemon.autoRenderPngPath = { path }

        fun render() =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "render_preview",
                  buildJsonObject {
                    put("preview", "BigPreview")
                    put("card", true)
                  },
                  timeoutMs = 10_000,
                )
                .firstTextContent(),
            )
            .jsonObject

        val fits = render()
        assertThat(File(fits["cardPath"]!!.jsonPrimitive.content).parentFile.canonicalPath)
          .isEqualTo(File(fits["pngPath"]!!.jsonPrimitive.content).parentFile.canonicalPath)

        path = big.absolutePath
        val tooBig = render()
        assertThat(tooBig["cardPath"]).isNull()
        assertThat(tooBig["cardSkipped"]!!.jsonPrimitive.content).contains("500,000")
      }

      test("render_preview details embed a11y and layout in the card and one summary line each") {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("details"), "details")
        val overlay = tmp.newFile("overlay.png")
        writeSolidPng(overlay, 0xff00ff00.toInt())
        serveDetails(overlay)
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.DetailPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("detail.png")
        writeSolidPng(png, 0xff0000ff.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        val call =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "DetailPreview")
              put("card", true)
              putJsonArray("details") {
                add("a11y")
                add("layout")
              }
            },
            timeoutMs = 10_000,
          )
        val texts = call.textContents()
        // The model sees one line per detail, not the findings or the boxes.
        assertThat(texts[1].lines())
          .containsExactly(
            "a11y: 2 errors, 1 warning (TouchTargetSize ×2, TextContrast ×1)",
            "layout: 3 nodes (layout/inspector)",
          )
          .inOrder()
        assertThat(texts.joinToString()).doesNotContain("Icon")

        val result = json.parseToJsonElement(texts[0]).jsonObject
        assertThat(result["cardDetailsDropped"]).isNull()
        val content = cardEnvelope(result)["result"]!!.jsonObject["content"]!!.jsonArray
        assertThat(content).hasSize(4)
        // The render stays the first image and the summary the first text.
        assertThat(
            Base64.getDecoder().decode(content[0].jsonObject["data"]!!.jsonPrimitive.content),
          )
          .isEqualTo(png.readBytes())
        val overlayBlock = content[2].jsonObject
        assertThat(
            overlayBlock["_meta"]!!.jsonObject["composePreview/detail"]!!.jsonPrimitive.content,
          )
          .isEqualTo("a11y/overlay")
        assertThat(Base64.getDecoder().decode(overlayBlock["data"]!!.jsonPrimitive.content))
          .isEqualTo(overlay.readBytes())
        val detailsBlock = content[3].jsonObject
        assertThat(
            detailsBlock["_meta"]!!.jsonObject["composePreview/detail"]!!.jsonPrimitive.content,
          )
          .isEqualTo("details")
        val details =
          json.parseToJsonElement(detailsBlock["text"]!!.jsonPrimitive.content).jsonObject
        val findings = details["a11y"]!!.jsonObject["findings"]!!.jsonArray
        assertThat(findings.map { it.jsonObject["level"]!!.jsonPrimitive.content })
          .containsExactly("ERROR", "ERROR", "WARNING")
          .inOrder()
        assertThat(findings[0].jsonObject["rule"]!!.jsonPrimitive.content)
          .isEqualTo("TouchTargetSize")
        assertThat(findings[0].jsonObject["bounds"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactly("0", "0", "20", "10")
          .inOrder()
        val layout = details["layout"]!!.jsonObject
        assertThat(layout["nodes"]!!.jsonPrimitive.content).isEqualTo("3")
        // The Spacer has no bounds, so only two boxes are drawn.
        assertThat(
            layout["boxes"]!!.jsonArray.map { it.jsonObject["label"]!!.jsonPrimitive.content },
          )
          .containsExactly("Column", "Text")
          .inOrder()

        // Without details the call costs nothing extra: no fetch, no summary line, no detail
        // blocks.
        val plain =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "DetailPreview")
              put("card", true)
            },
            timeoutMs = 10_000,
          )
        assertThat(plain.textContents()).hasSize(1)
        val plainContent =
          cardEnvelope(json.parseToJsonElement(plain.firstTextContent()).jsonObject)["result"]!!
            .jsonObject["content"]!!
            .jsonArray
        assertThat(plainContent).hasSize(2)
      }

      test("render_preview details enable the extensions a daemon started without") {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("details-enable"), "enable")
        val overlay = tmp.newFile("enable-overlay.png")
        writeSolidPng(overlay, 0xff00ff00.toInt())
        serveDetails(overlay, inactive = true)
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.EnablePreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("enable.png")
        writeSolidPng(png, 0xff0000ff.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        val call =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "EnablePreview")
              put("inline", true)
              put("observe", "hash")
              putJsonArray("details") {
                add("a11y")
                add("layout")
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(call.textContents().last().lines())
          .containsExactly(
            "a11y: 2 errors, 1 warning (TouchTargetSize ×2, TextContrast ×1)",
            "layout: 3 nodes (layout/inspector)",
          )
          .inOrder()
        assertThat(daemon.enabledExtensionRequests.poll())
          .containsExactly("a11y", "layout/inspector", "compose/semantics")
          .inOrder()

        // Once enabled, the cached capabilities hold the kinds, so a second call enables nothing.
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("preview", "EnablePreview")
            put("inline", true)
            put("observe", "hash")
            putJsonArray("details") { add("a11y") }
          },
          timeoutMs = 10_000,
        )
        assertThat(daemon.enabledExtensionRequests).isEmpty()
      }

      test(
        "render_preview details name unavailable products and are dropped first over the card cap",
      ) {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("details-cap"), "cap")
        // A noisy overlay far over the cap on its own; the render itself is tiny.
        val overlay = tmp.newFile("big-overlay.png")
        val noise = BufferedImage(400, 400, BufferedImage.TYPE_INT_ARGB)
        val random = java.util.Random(7)
        for (y in 0 until 400) for (x in 0 until 400) noise.setRGB(x, y, random.nextInt())
        ImageIO.write(noise, "png", overlay)
        serveDetails(overlay)
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.CapPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("cap.png")
        writeSolidPng(png, 0xff0000ff.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        val call =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "CapPreview")
              put("card", true)
              putJsonArray("details") { add("a11y") }
            },
            timeoutMs = 10_000,
          )
        val result = json.parseToJsonElement(call.firstTextContent()).jsonObject
        assertThat(result["cardDetailsDropped"]!!.jsonPrimitive.content).contains("500,000")
        val content = cardEnvelope(result)["result"]!!.jsonObject["content"]!!.jsonArray
        assertThat(content).hasSize(2)
        assertThat(call.textContents()[1]).startsWith("a11y: 2 errors")

        // A module whose daemon produces none of the kinds says so, one line per detail.
        factory.daemonConfigurer = {}
        val bare = warmDaemonFor(workspaceId, ":bare")
        bare.emitDiscovery("com.example.BarePreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        bare.autoRenderPngPath = { png.absolutePath }
        val missing =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "BarePreview")
              put("inline", true)
              put("observe", "hash")
              putJsonArray("details") {
                add("layout")
                add("a11y")
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(missing.textContents().last().lines())
          .containsExactly(
            "a11y: unavailable (this daemon does not produce a11y/atf)",
            "layout: unavailable (this daemon produces neither layout/inspector nor compose/semantics)",
          )
          .inOrder()

        val invalid =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "BarePreview")
              putJsonArray("details") { add("pixels") }
            },
          )
        assertThat(invalid.firstTextContent()).contains("'details' entries must be")
      }

      test("render_preview inline false tracks changes independently per override set") {
        client.initialize()
        val projectDir = tmp.newFolder("override-workspace")
        tmp.newFolder("override-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "override-demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.OverridePreview"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val header =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52,
            0x00,
            0x00,
            0x00,
            0x28,
            0x00,
            0x00,
            0x00,
            0x1e,
          )
        val frenchBytes = header + byteArrayOf(1)
        val defaultBytes = header + byteArrayOf(2)
        val sharedPng = tmp.newFile("override-shared.png")
        daemon.autoRenderPngPath = { id ->
          if (id != previewId) {
            null
          } else {
            val locale = daemon.renderOverrides.lastOrNull()?.localeTag
            Files.write(sharedPng.toPath(), if (locale == "fr") frenchBytes else defaultBytes)
            sharedPng.absolutePath
          }
        }
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        fun render(locale: String?): JsonObject =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "render_preview",
                  buildJsonObject {
                    put("uri", uri)
                    put("inline", false)
                    if (locale != null) putJsonObject("overrides") { put("localeTag", locale) }
                  },
                  timeoutMs = 10_000,
                )
                .firstTextContent(),
            )
            .jsonObject

        assertThat(render("fr")["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(render(null)["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(render("fr")["changed"]?.jsonPrimitive?.contentOrNull).isEqualTo("false")
      }

      test(
        "find_previews_for_file resolves workspace relative sources and returns no match as empty",
      ) {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        // Deliberately collide with a real process-working-directory path. Relative discovery paths
        // belong to the daemon's module, never to the MCP process working directory.
        val sourcePath = "build.gradle.kts"
        assertThat(File(sourcePath).isFile).isTrue()
        val previewFile = moduleDir.resolve(sourcePath)
        previewFile.writeText("@Preview fun Red() {}\n@Preview fun Blue() {}")
        val unrelatedFile = moduleDir.resolve("src/main/kotlin/com/example/Other.kt")
        unrelatedFile.parentFile.mkdirs()
        unrelatedFile.writeText("fun Other() = Unit")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(
          "com.example.Red",
          sourceFile = sourcePath,
          bodyLine = 10,
        )
        daemon.emitDiscovery(
          "com.example.Blue",
          sourceFile = sourcePath,
          bodyLine = 24,
        )
        client.expectNotification("notifications/resources/list_changed", 2_000)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val listed =
          json.decodeFromJsonElement(
            io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
            client.request("resources/list"),
          )
        assertThat(
            listed.resources
              .first { it.uri.contains("com.example.Red") }
              .meta
              ?.get("sourceFile")
              ?.jsonPrimitive
              ?.contentOrNull,
          )
          .isEqualTo(previewFile.canonicalPath)
        assertThat(
            listed.resources
              .first { it.uri.contains("com.example.Blue") }
              .meta
              ?.get("sourceLine")
              ?.jsonPrimitive
              ?.contentOrNull,
          )
          .isEqualTo("24")

        val found =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "find_previews_for_file",
                  buildJsonObject {
                    put("workspaceId", workspaceId.value)
                    put("path", "module/$sourcePath")
                  },
                )
                .firstTextContent(),
            )
            .jsonObject["previews"]!!
            .jsonArray
            .map { it.jsonObject }
        assertThat(found.map { it["fqn"]?.jsonPrimitive?.contentOrNull })
          .containsExactly("com.example.Blue", "com.example.Red")
        assertThat(
            found
              .map { it["uri"]?.jsonPrimitive?.contentOrNull }
              .all { it!!.startsWith("compose-preview://${workspaceId.value}/") },
          )
          .isTrue()
        assertThat(found.map { it["bodyLine"]?.jsonPrimitive?.contentOrNull })
          .containsExactly("24", "10")

        val foundFromAbsolutePath =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "find_previews_for_file",
                  buildJsonObject { put("path", previewFile.absolutePath) },
                )
                .firstTextContent(),
            )
            .jsonObject["previews"]!!
            .jsonArray
        assertThat(foundFromAbsolutePath).hasSize(2)

        // Discovery resolves and caches the canonical source once. Resource listing does no
        // per-call
        // filesystem work, so the descriptor remains stable if the source disappears between lists.
        assertThat(previewFile.delete()).isTrue()
        val listedAfterDelete =
          json.decodeFromJsonElement(
            io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
            client.request("resources/list"),
          )
        assertThat(
            listedAfterDelete.resources
              .first { it.uri.contains("com.example.Red") }
              .meta
              ?.get("sourceFile")
              ?.jsonPrimitive
              ?.contentOrNull,
          )
          .isEqualTo(previewFile.canonicalPath)

        val missing =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "find_previews_for_file",
                  buildJsonObject {
                    put("workspaceId", workspaceId.value)
                    put("path", unrelatedFile.absolutePath)
                  },
                )
                .firstTextContent(),
            )
            .jsonObject["previews"]!!
            .jsonArray
        assertThat(missing).isEmpty()
      }

      test("find_previews_for_file resolves sources from a remapped module project directory") {
        val projectDir = tmp.newFolder("remapped-workspace")
        val moduleDir = tmp.newFolder("remapped-workspace", "shared", "features", "tasks")
        val sourcePath = "src/main/kotlin/com/example/TasksPreview.kt"
        val previewFile = moduleDir.resolve(sourcePath)
        previewFile.parentFile.mkdirs()
        previewFile.writeText("@Preview fun Tasks() {}")

        val remappedFactory = FakeDaemonClientFactory()
        val remappedSupervisor =
          DaemonSupervisor(
            descriptorProvider =
              DescriptorProvider { _, modulePath ->
                DaemonLaunchDescriptor(
                  schemaVersion = 1,
                  modulePath = modulePath,
                  variant = "debug",
                  enabled = true,
                  mainClass = "fake.Main",
                  classpath = emptyList(),
                  jvmArgs = emptyList(),
                  systemProperties = emptyMap(),
                  workingDirectory = moduleDir.absolutePath,
                  manifestPath = "",
                )
              },
            clientFactory = remappedFactory,
          )
        val remappedServer = DaemonMcpServer(remappedSupervisor)
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val remappedSession =
          remappedServer.newSession(input = serverFromClient, output = serverToClient).also {
            it.start()
          }
        val remappedClient = McpTestClient(input = clientFromServer, output = clientToServer)

        try {
          remappedClient.initialize()
          val registered =
            json
              .parseToJsonElement(
                remappedClient
                  .callTool(
                    "register_project",
                    buildJsonObject {
                      put("path", projectDir.absolutePath)
                      put("rootProjectName", "remapped-demo")
                    },
                  )
                  .firstTextContent(),
              )
              .jsonObject
          val workspaceId = WorkspaceId(registered["workspaceId"]!!.jsonPrimitive.content)
          remappedClient.expectNotification("notifications/resources/list_changed", 2_000)
          remappedSupervisor.daemonFor(workspaceId, ":featureTasks")
          val daemon = remappedFactory.daemons.getValue(workspaceId to ":featureTasks")
          daemon.emitDiscovery(
            "com.example.TasksPreview.Tasks",
            sourceFile = sourcePath,
            bodyLine = 7,
          )
          remappedClient.expectNotification("notifications/resources/list_changed", 2_000)

          val listed =
            json.decodeFromJsonElement(
              io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
              remappedClient.request("resources/list"),
            )
          assertThat(
              listed.resources
                .single { it.uri.startsWith("compose-preview://") }
                .meta
                ?.get("sourceFile")
                ?.jsonPrimitive
                ?.contentOrNull,
            )
            .isEqualTo(previewFile.canonicalPath)

          val found =
            json
              .parseToJsonElement(
                remappedClient
                  .callTool(
                    "find_previews_for_file",
                    buildJsonObject { put("path", previewFile.absolutePath) },
                  )
                  .firstTextContent(),
              )
              .jsonObject["previews"]!!
              .jsonArray
          assertThat(found).hasSize(1)
          assertThat(found.single().jsonObject["bodyLine"]?.jsonPrimitive?.contentOrNull)
            .isEqualTo("7")
        } finally {
          runCatching { remappedClient.close() }
          runCatching { remappedSession.close() }
          runCatching { remappedSupervisor.shutdown() }
        }
      }

      test("render_preview observe semantics embeds the compose semantics tree") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        factory.daemonConfigurer = { d ->
          d.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "compose/semantics",
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          d.dataFetchHandler = { _, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload =
                buildJsonObject {
                  putJsonObject("root") {
                    put("nodeId", "1")
                    put("boundsInRoot", "0,0,40,30")
                    put("testTag", "hero")
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val pngBytes =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52,
            0x00,
            0x00,
            0x00,
            0x28,
            0x00,
            0x00,
            0x00,
            0x1e,
          )
        val pngFile = tmp.newFile("observe-semantics.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "semantics")
            },
            timeoutMs = 10_000,
          )
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["observe"]?.jsonPrimitive?.contentOrNull).isEqualTo("semantics")
        val root = parsed["semantics"]!!.jsonObject["root"]!!.jsonObject
        assertThat(root["testTag"]?.jsonPrimitive?.contentOrNull).isEqualTo("hero")
        // ref assigned by SemanticsRefs on the producer side round-trips through.
        assertThat(parsed["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
      }

      test("render_preview defaults to an image for a client that declares MCP Apps") {
        client.initialize(
          capabilities =
            buildJsonObject {
              putJsonObject("extensions") {
                putJsonObject("io.modelcontextprotocol/ui") {
                  putJsonArray("mimeTypes") { add(JsonPrimitive("text/html;profile=mcp-app")) }
                }
              }
            },
        )
        val uri = solidPreview("AppsClient")
        val result =
          client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        assertThat(result.isError()).isFalse()
        assertThat(result.contentTypes()).contains("image")
      }

      test("render_preview semantics falls back to the image when semantics are unavailable") {
        client.initialize()
        val uri = solidPreview("NoSemantics")
        val result =
          client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        val parsed = json.parseToJsonElement(result.firstTextContent()).jsonObject
        assertThat(parsed["semanticsUnavailable"]).isNotNull()
        assertThat(parsed["note"]!!.jsonPrimitive.content).startsWith("semantics unavailable (")
        assertThat(parsed["fix"]!!.jsonPrimitive.content)
          .isEqualTo(DaemonMcpServer.SEMANTICS_UNAVAILABLE_FIX)
        assertThat(result.contentTypes())
          .containsExactly("text", "image", "resource_link")
          .inOrder()
      }

      test("render_preview enables compose semantics when the daemon has not activated it") {
        // A daemon starting with compose/semantics inactive answers DataProductUnknown; the default
        // observation opts it in rather than falling back to pixels.
        val semanticsCapability =
          ee.schimke.composeai.daemon.protocol.DataProductCapability(
            kind = "compose/semantics",
            schemaVersion = 2,
            transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
            attachable = true,
            fetchable = true,
            requiresRerender = false,
          )
        factory.daemonConfigurer = { d ->
          d.enableableExtensions = mapOf("compose/semantics" to listOf(semanticsCapability))
          d.dataFetchHandler = { _, kind, _, _ ->
            if (d.advertisedDataProducts.none { it.kind == kind })
              FakeDaemon.DataFetchOutcome.Unknown
            else
              FakeDaemon.DataFetchOutcome.Ok(
                kind = kind,
                schemaVersion = 2,
                payload =
                  buildJsonObject {
                    putJsonObject("root") {
                      put("nodeId", "1")
                      put("boundsInRoot", "0,0,40,30")
                      put("testTag", "hero")
                    }
                  },
              )
          }
        }
        client.initialize()
        val uri = solidPreview("InactiveSemantics")
        val result =
          client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        val parsed = json.parseToJsonElement(result.firstTextContent()).jsonObject
        assertThat(parsed["semanticsUnavailable"]).isNull()
        assertThat(parsed["semantics"]).isNotNull()
        assertThat(result.contentTypes()).doesNotContain("image")
      }

      test("render_preview defaults to the semantics observation with no base64 image") {
        // A bare render_preview returns the structured semantics snapshot + sha + dimensions, not a
        // base64 PNG; pixels are opt-in via observe="png".
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        factory.daemonConfigurer = { d ->
          d.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "compose/semantics",
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          d.dataFetchHandler = { _, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload =
                buildJsonObject {
                  putJsonObject("root") {
                    put("nodeId", "1")
                    put("boundsInRoot", "0,0,40,30")
                    put("testTag", "hero")
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val pngBytes =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52,
            0x00,
            0x00,
            0x00,
            0x28,
            0x00,
            0x00,
            0x00,
            0x1e,
          )
        val pngFile = tmp.newFile("observe-default.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool("render_preview", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["observe"]?.jsonPrimitive?.contentOrNull).isEqualTo("semantics")
        val root = parsed["semantics"]!!.jsonObject["root"]!!.jsonObject
        assertThat(root["testTag"]?.jsonPrimitive?.contentOrNull).isEqualTo("hero")
        assertThat(parsed["widthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("40")
        assertThat(parsed["heightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("30")
        assertThat(parsed["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        val link =
          resp.raw["content"]!!
            .jsonArray
            .single { it.jsonObject["type"]!!.jsonPrimitive.content == "resource_link" }
            .jsonObject
        assertThat(link["uri"]!!.jsonPrimitive.content).isEqualTo(uri)
        // One text block plus the replayable link — no base64 PNG content rode along.
        assertThat(resp.textContents()).hasSize(1)
      }

      test("render_preview crop by testTag returns just the element rectangle") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        factory.daemonConfigurer = { d ->
          d.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "compose/semantics",
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          d.dataFetchHandler = { _, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload =
                buildJsonObject {
                  putJsonObject("root") {
                    put("nodeId", "1")
                    put("boundsInRoot", "0,0,40,30")
                    putJsonArray("children") {
                      add(
                        buildJsonObject {
                          put("nodeId", "2")
                          put("boundsInRoot", "10,5,30,25")
                          put("testTag", "hero")
                        },
                      )
                    }
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // A real 40×30 PNG (the fake header bytes other tests use can't be decoded by ImageIO,
        // which
        // the crop path needs). Paint the hero rectangle blue so we can confirm we cropped the
        // element.
        val pngFile = tmp.newFile("crop-render.png")
        run {
          val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB)
          val g = img.createGraphics()
          g.color = java.awt.Color.RED
          g.fillRect(0, 0, 40, 30)
          g.color = java.awt.Color.BLUE
          g.fillRect(10, 5, 20, 20)
          g.dispose()
          ImageIO.write(img, "png", pngFile)
        }
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "png")
              putJsonObject("crop") { put("testTag", "hero") }
            },
            timeoutMs = 10_000,
          )

        // observe="png": one image block (the crop) + one metadata text block.
        val (data, mime) = resp.firstImageContent()
        assertThat(mime).isEqualTo("image/png")
        val croppedBytes = Base64.getDecoder().decode(data)
        val croppedImg = ImageIO.read(croppedBytes.inputStream())
        assertThat(croppedImg.width).isEqualTo(20)
        assertThat(croppedImg.height).isEqualTo(20)
        // The whole crop is the blue hero rectangle.
        assertThat(croppedImg.getRGB(0, 0)).isEqualTo(java.awt.Color.BLUE.rgb)
        assertThat(croppedImg.getRGB(19, 19)).isEqualTo(java.awt.Color.BLUE.rgb)

        val meta = json.parseToJsonElement(resp.textContents().first()).jsonObject
        val crop = meta["crop"]!!.jsonObject
        assertThat(crop["left"]?.jsonPrimitive?.contentOrNull).isEqualTo("10")
        assertThat(crop["top"]?.jsonPrimitive?.contentOrNull).isEqualTo("5")
        assertThat(crop["right"]?.jsonPrimitive?.contentOrNull).isEqualTo("30")
        assertThat(crop["bottom"]?.jsonPrimitive?.contentOrNull).isEqualTo("25")
        assertThat(meta["sourceWidthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("40")
        assertThat(meta["sourceHeightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("30")
        assertThat(meta["widthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("20")
        assertThat(meta["heightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("20")
        // ref assigned by SemanticsRefs (testTag-anchored) round-trips into the response.
        assertThat(meta["ref"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
      }

      test(
        "render_preview crop by explicit bounds with observe hash returns region dimensions only",
      ) {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngFile = tmp.newFile("crop-bounds.png")
        run {
          val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB)
          val g = img.createGraphics()
          g.color = java.awt.Color.GREEN
          g.fillRect(0, 0, 40, 30)
          g.dispose()
          ImageIO.write(img, "png", pngFile)
        }
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              put("observe", "hash")
              putJsonObject("crop") {
                put("left", 4)
                put("top", 6)
                put("right", 24)
                put("bottom", 16)
              }
            },
            timeoutMs = 10_000,
          )

        // observe=hash: no image block, just the metadata text block.
        assertThat(resp.textContents()).hasSize(1)
        val meta = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(meta["widthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("20")
        assertThat(meta["heightPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("10")
        assertThat(meta["sourceWidthPx"]?.jsonPrimitive?.contentOrNull).isEqualTo("40")
        assertThat(meta["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        // Explicit-bounds crop resolves no node, so no ref.
        assertThat(meta["ref"]).isNull()
      }

      test("render_preview crop reports an ambiguous target instead of guessing") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        factory.daemonConfigurer = { d ->
          d.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "compose/semantics",
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          d.dataFetchHandler = { _, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload =
                buildJsonObject {
                  putJsonObject("root") {
                    put("nodeId", "1")
                    put("boundsInRoot", "0,0,40,30")
                    putJsonArray("children") {
                      add(
                        buildJsonObject {
                          put("nodeId", "2")
                          put("boundsInRoot", "0,0,20,30")
                          put("role", "Button")
                        },
                      )
                      add(
                        buildJsonObject {
                          put("nodeId", "3")
                          put("boundsInRoot", "20,0,40,30")
                          put("role", "Button")
                        },
                      )
                    }
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngFile = tmp.newFile("crop-ambiguous.png")
        run {
          val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB)
          ImageIO.write(img, "png", pngFile)
        }
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("crop") { put("role", "Button") }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.firstTextContent()).contains("matched 2 nodes")
      }

      test("render_matrix renders one cell per axis combination with per-cell hashes") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val pngBytes =
          byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4e,
            0x47,
            0x0d,
            0x0a,
            0x1a,
            0x0a,
            0x00,
            0x00,
            0x00,
            0x0d,
            0x49,
            0x48,
            0x44,
            0x52,
            0x00,
            0x00,
            0x00,
            0x28,
            0x00,
            0x00,
            0x00,
            0x1e,
          )
        val pngFile = tmp.newFile("matrix-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", uri)
              put("choose", JsonPrimitive(true))
              putJsonObject("axes") {
                putJsonArray("uiMode") {
                  add(JsonPrimitive("light"))
                  add(JsonPrimitive("dark"))
                }
              }
            },
            timeoutMs = 10_000,
          )
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["schema"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("compose-preview-matrix/v1")
        assertThat(parsed["cellCount"]?.jsonPrimitive?.content?.toInt()).isEqualTo(2)
        assertThat(resp.raw["structuredContent"]).isEqualTo(parsed)
        val cells = parsed["cells"]!!.jsonArray
        assertThat(cells).hasSize(2)
        assertThat(
            cells[0].jsonObject["overrides"]!!.jsonObject["uiMode"]?.jsonPrimitive?.contentOrNull,
          )
          .isEqualTo("light")
        assertThat(
            cells[1].jsonObject["overrides"]!!.jsonObject["uiMode"]?.jsonPrimitive?.contentOrNull,
          )
          .isEqualTo("dark")
        assertThat(cells[0].jsonObject["sha256"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        assertThat(cells[0].jsonObject["widthPx"]?.jsonPrimitive?.content?.toInt()).isEqualTo(40)
        // First cell is the baseline, so it is never "changed".
        assertThat(cells[0].jsonObject["changed"]?.jsonPrimitive?.content?.toBoolean()).isFalse()
        val selection = parsed["selection"]!!.jsonObject
        assertThat(selection["mode"]!!.jsonPrimitive.content).isEqualTo("text")
        assertThat(selection["choices"]!!.jsonArray).hasSize(2)
      }

      test("render_matrix retries a coalesced renderNow rejection instead of timing out") {
        // The daemon rejects an override render while still recording the previous one ("coalesced:
        // …")
        // and never sends renderFinished; ignoring the rejection blocked the queue for 60 s per
        // render.
        val png = tmp.newFile("coalesced.png").also { writeSolidPng(it, 0xffff0000.toInt()) }
        val (daemon, uri) = redPreviewDaemon(png)
        val rejected = java.util.concurrent.atomic.AtomicInteger()
        daemon.rejectRenderNow = { _, overrides ->
          if (overrides?.fontScale == 2f && rejected.getAndIncrement() < 2)
            "coalesced: override-bearing render already in flight for this previewId"
          else null
        }

        val started = System.nanoTime()
        val resp = fontScaleMatrix(uri, 1.0, 2.0)
        assertWithMessage(resp.firstTextContent()).that(resp.isError()).isFalse()
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10)
        assertThat(rejected.get()).isAtLeast(2)
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["cellCount"]?.jsonPrimitive?.content?.toInt()).isEqualTo(2)

        // The queue is not left behind a head that can never pop.
        val single =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("overrides") { put("fontScale", 2.0) }
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        assertWithMessage(single.firstTextContent()).that(single.isError()).isFalse()
      }

      test("a render the daemon rejects outright fails fast and frees the queue") {
        val png = tmp.newFile("rejected.png").also { writeSolidPng(it, 0xff00ff00.toInt()) }
        val (daemon, uri) = redPreviewDaemon(png)
        daemon.rejectRenderNow = { _, overrides ->
          if (overrides?.fontScale == 3f) "unsupported: no such font scale" else null
        }

        val started = System.nanoTime()
        val failed = fontScaleMatrix(uri, 3.0)
        assertThat(failed.isError()).isTrue()
        assertThat(failed.firstTextContent()).contains("unsupported: no such font scale")
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10)

        val next = fontScaleMatrix(uri, 1.0)
        assertWithMessage(next.firstTextContent()).that(next.isError()).isFalse()
      }

      test("matrix cells say whether they changed since the session's last render") {
        // yschimke/compose-ag-plugin#64: `changed` compares with the first cell of the call, which
        // an
        // agent read as "unchanged since my edit"; `changedSinceLastRender` answers that question.
        val png = tmp.newFile("since-last.png").also { writeSolidPng(it, 0xff0000ff.toInt()) }
        val (_, uri) = redPreviewDaemon(png)
        fun cells() =
          json
            .parseToJsonElement(fontScaleMatrix(uri, 1.0, 2.0).firstTextContent())
            .jsonObject["cells"]!!
            .jsonArray
            .map { it.jsonObject["changedSinceLastRender"]!!.jsonPrimitive.content.toBoolean() }

        assertThat(cells()).containsExactly(true, true)
        assertThat(cells()).containsExactly(false, false)
        writeSolidPng(png, 0xffffff00.toInt())
        assertThat(cells()).containsExactly(true, true)
      }

      test("a fontScale 1 matrix cell is the same render as render_preview without one") {
        // #98: `{fontScale: 1.0}` and no fontScale keyed different last renders, so the 1.0 cell of
        // a
        // matrix after a plain render_preview always said changedSinceLastRender.
        val png = tmp.newFile("since-default.png").also { writeSolidPng(it, 0xff0000ff.toInt()) }
        val (_, uri) = redPreviewDaemon(png)
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            put("inline", false)
          },
          timeoutMs = 10_000,
        )
        val cells =
          json
            .parseToJsonElement(fontScaleMatrix(uri, 1.0, 1.5).firstTextContent())
            .jsonObject["cells"]!!
            .jsonArray
            .map { it.jsonObject["changedSinceLastRender"]!!.jsonPrimitive.content.toBoolean() }
        assertThat(cells).containsExactly(false, true).inOrder()
      }

      test("a preview in a new source file is rediscovered by name, and a typo runs no Gradle") {
        // yschimke/compose-ag-plugin#64: previews in a newly added file never reached the catalog,
        // even after notify_file_changed and force; `compose-preview show` found them.
        val projectDir = tmp.newFolder("rediscover")
        File(projectDir, "module").mkdirs()
        File(projectDir, "gradlew").writeText("#!/bin/sh\n")
        val manifest = tmp.newFile("rediscover.previews.json")
        manifest.writeText(
          """{"previews":[{"id":"com.example.Initial","className":"com.example",""" +
            """"functionName":"Initial","displayName":"Initial"}]}""",
        )
        assertThat(manifest.setLastModified(System.currentTimeMillis() - 60_000)).isTrue()
        factory.daemonConfigurer = { it.advertisedManifestPath = manifest.absolutePath }
        val calls = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val runner = GradleTaskRunner { _, _, arguments, _ ->
          // Registration's warm-up runs the full bootstrap; only the discover-only rerun counts
          // here.
          if ("composePreviewDaemonStart" in arguments) {
            return@GradleTaskRunner GradleTaskRunner.Result(1, "not under test")
          }
          calls += arguments
          manifest.writeText(
            """{"previews":[{"id":"com.example.Initial","className":"com.example",""" +
              """"functionName":"Initial","displayName":"Initial"},""" +
              """{"id":"com.example.FreshPreview","className":"com.example",""" +
              """"functionName":"FreshPreview","displayName":"FreshPreview"}]}""",
          )
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val rediscoverServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap =
              ProjectBootstrap(
                initScripts =
                  InitScripts(environment = emptyMap(), userHome = tmp.newFolder("home")),
                runner = runner,
              ),
          )
        restartSession(rediscoverServer)
        client.initialize()
        val workspaceId = registerWorkspace(projectDir, "rediscover")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val png = tmp.newFile("fresh.png").also { writeSolidPng(it, 0xff00ffff.toInt()) }
        daemon.autoRenderPngPath = { png.absolutePath }
        File(projectDir, "module/src/main/kotlin/Fresh.kt").apply {
          parentFile.mkdirs()
          writeText("@Preview\n@Composable\nfun FreshPreview() {}\n")
        }

        val resolved =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "FreshPreview")
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        assertThat(resolved.firstTextContent()).doesNotContain("no preview matches")
        assertThat(calls).hasSize(1)
        assertThat(calls.single()).contains(ProjectBootstrap.DISCOVER_TASK)

        val typo =
          client.callTool("render_preview", buildJsonObject { put("preview", "NoSuchPreview") })
        assertThat(typo.firstTextContent()).contains("no preview matches")
        assertThat(calls).hasSize(1)
        rediscoverServer.shutdown()
      }

      test("previews the daemon dropped come back from an unchanged manifest on a lookup by name") {
        // After a failed compile the daemon's discovery dropped every preview in the file, the
        // fixed
        // recompile didn't re-add them, and the unchanged previews.json was skipped by the manifest
        // reload.
        val projectDir = tmp.newFolder("dropped")
        File(projectDir, "module/src/main/kotlin").mkdirs()
        File(projectDir, "gradlew").writeText("#!/bin/sh\n")
        File(projectDir, "module/src/main/kotlin/Greeting.kt")
          .writeText("@Preview\n@Composable\nfun GreetingPreview() {}\n")
        val manifest = tmp.newFile("dropped.previews.json")
        manifest.writeText(
          """{"previews":[{"id":"com.example.GreetingPreview","className":"com.example",""" +
            """"functionName":"GreetingPreview","displayName":"GreetingPreview"},""" +
            """{"id":"activity__MainActivity","className":"com.example",""" +
            """"functionName":"MainActivity","displayName":"MainActivity"}]}""",
        )
        factory.daemonConfigurer = { it.advertisedManifestPath = manifest.absolutePath }
        val rediscoveries = java.util.concurrent.atomic.AtomicInteger()
        val runner = GradleTaskRunner { _, _, arguments, _ ->
          if ("composePreviewDaemonStart" in arguments) {
            return@GradleTaskRunner GradleTaskRunner.Result(1, "not under test")
          }
          // Up to date: the task leaves previews.json exactly as it was.
          rediscoveries.incrementAndGet()
          GradleTaskRunner.Result(0, "BUILD SUCCESSFUL")
        }
        val droppedServer =
          DaemonMcpServer(
            supervisor,
            workingDirectory = null,
            projectBootstrap =
              ProjectBootstrap(
                initScripts =
                  InitScripts(environment = emptyMap(), userHome = tmp.newFolder("home")),
                runner = runner,
              ),
          )
        restartSession(droppedServer)
        client.initialize()
        val workspaceId = registerWorkspace(projectDir, "dropped")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val png = tmp.newFile("dropped.png").also { writeSolidPng(it, 0xff00ffff.toInt()) }
        daemon.autoRenderPngPath = { png.absolutePath }
        fun render() =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "GreetingPreview")
              put("observe", "hash")
            },
            timeoutMs = 10_000,
          )
        assertThat(render().firstTextContent()).doesNotContain("no preview matches")

        assertThat(client.request("resources/list").toString()).contains("GreetingPreview")
        daemon.emitRemoved("com.example.GreetingPreview")
        // Registration and the first render also enqueue list_changed notifications. Consuming one
        // does not prove the asynchronous discovery removal has reached the catalog yet.
        awaitCondition("the removed preview to leave the catalog") {
          !client.request("resources/list").toString().contains("GreetingPreview")
        }

        assertThat(render().firstTextContent()).doesNotContain("no preview matches")
        assertThat(rediscoveries.get()).isEqualTo(1)
        droppedServer.shutdown()
      }

      for (case in
        listOf(
          VariantAsk(
            "the person picks one",
            "accept",
            expectedMode = "elicitation",
            rendersSmall = true,
          ),
          VariantAsk(
            "the person declines",
            "decline",
            expectedMode = "declined",
            renders = false,
            answerAfterMs = DaemonMcpServer.UNSEEN_ANSWER_MS + 200,
          ),
          // A decline before anyone could read the form was the host's (Claude Code's desktop
          // session): render the first match and list the choices, as for a client without forms.
          VariantAsk("declined before anyone could read it", "decline", expectedMode = "text"),
          // A headless client (Claude Code's print mode) cancels every form unseen: render the
          // first.
          VariantAsk("cancelled unseen", "cancel", expectedMode = "cancelled"),
          // No elicitation capability at all, and a URL-only client: never asked, text fallback.
          VariantAsk(
            "a client without forms",
            null,
            form = false,
            expectedMode = "text",
            expectedRequests = 0,
          ),
          VariantAsk(
            "a client with URL forms only",
            null,
            form = false,
            url = true,
            expectedMode = "text",
            expectedRequests = 0,
          ),
        )) {
        test("render_preview with several matching variants: ${case.name}") {
          val elicitations = AtomicLong()
          client.close()
          session.close()
          val (clientToServer, serverFromClient) = pipedPair()
          val (serverToClient, clientFromServer) = pipedPair()
          session = server.newSession(input = serverFromClient, output = serverToClient)
          session.start()
          client =
            McpTestClient(
              input = clientFromServer,
              output = clientToServer,
              elicitationHandler = { request ->
                elicitations.incrementAndGet()
                if (case.answerAfterMs > 0) Thread.sleep(case.answerAfterMs)
                buildJsonObject {
                  put("action", case.action ?: "accept")
                  if (case.action == "accept") {
                    val options =
                      request["params"]!!
                        .jsonObject["requestedSchema"]!!
                        .jsonObject["properties"]!!
                        .jsonObject["variant"]!!
                        .jsonObject["enum"]!!
                        .jsonArray
                        .map { it.jsonPrimitive.content }
                    putJsonObject("content") {
                      put("variant", options.single { it.endsWith("Small") })
                    }
                  }
                }
              },
            )
          client.initialize(
            capabilities =
              if (!case.form && !case.url) JsonObject(emptyMap())
              else
                buildJsonObject {
                  putJsonObject("elicitation") {
                    if (case.form) putJsonObject("form") {}
                    if (case.url) putJsonObject("url") {}
                  }
                },
          )
          val workspaceId = registerWorkspace(tmp.newFolder("variants"), "variants")
          val daemon = warmDaemonFor(workspaceId, ":app")
          val small = "com.example.VKt.Screen_Devices - Small"
          val large = "com.example.VKt.Screen_Devices - Large"
          listOf(small, large).forEach {
            daemon.emitDiscovery(it, functionName = "Screen")
            client.expectNotification("notifications/resources/list_changed", 2_000)
          }
          val png = tmp.newFile("variants.png")
          writeSolidPng(png, 0xff00ff00.toInt())
          daemon.autoRenderPngPath = { png.absolutePath }

          val result =
            client.callTool(
              "render_preview",
              buildJsonObject {
                put("preview", "Screen")
                put("inline", false)
              },
              timeoutMs = 10_000,
            )
          assertThat(elicitations.get()).isEqualTo(case.expectedRequests)
          val texts = result.textContents()
          val choice =
            json.parseToJsonElement(texts.last()).jsonObject["variantChoice"]!!.jsonObject
          assertThat(choice["mode"]!!.jsonPrimitive.content).isEqualTo(case.expectedMode)
          assertThat(choice["choices"]!!.jsonArray.map { it.jsonPrimitive.content })
            .containsExactly(
              PreviewUri(workspaceId, ":app", large).toUri(),
              PreviewUri(workspaceId, ":app", small).toUri(),
            )
          if (case.renders) {
            val rendered = if (case.rendersSmall) small else large
            assertThat(
                json.parseToJsonElement(texts.first()).jsonObject["uri"]!!.jsonPrimitive.content,
              )
              .isEqualTo(PreviewUri(workspaceId, ":app", rendered).toUri())
          } else {
            assertThat(texts).hasSize(1)
          }
        }
      }

      for (case in
        listOf(
          MatrixAsk("the person picks one", "accept", "__FIRST__", expectedMode = "elicitation"),
          MatrixAsk("the person declines", "decline", expectedMode = "declined"),
          MatrixAsk("the person cancels", "cancel", expectedMode = "cancelled"),
          MatrixAsk(
            "an answer that was not offered",
            "accept",
            "not one of the rendered choices",
            expectedMode = "text",
          ),
          MatrixAsk(
            "a client with URL forms only",
            "accept",
            "__FIRST__",
            formCapability = false,
            expectedMode = "text",
            expectedRequests = 0,
          ),
          // A bare `elicitation: {}` predates the form/url split and means form support.
          MatrixAsk(
            "a client that names no form kind",
            "accept",
            "__FIRST__",
            formCapability = false,
            urlCapability = false,
            expectedMode = "elicitation",
          ),
        )) {
        test("render_matrix choosing a variant: ${case.name}") {
          client.close()
          session.close()
          val elicitations = AtomicLong()
          val (clientToServer, serverFromClient) = pipedPair()
          val (serverToClient, clientFromServer) = pipedPair()
          session = server.newSession(input = serverFromClient, output = serverToClient)
          session.start()
          client =
            McpTestClient(
              input = clientFromServer,
              output = clientToServer,
              elicitationHandler = { request ->
                elicitations.incrementAndGet()
                buildJsonObject {
                  put("action", case.action)
                  case.variant?.let { variant ->
                    val selected =
                      if (variant == "__FIRST__") {
                        request["params"]!!
                          .jsonObject["requestedSchema"]!!
                          .jsonObject["properties"]!!
                          .jsonObject["variant"]!!
                          .jsonObject["enum"]!!
                          .jsonArray
                          .first()
                          .jsonPrimitive
                          .content
                      } else variant
                    putJsonObject("content") { put("variant", selected) }
                  }
                }
              },
            )
          client.initialize(
            capabilities =
              buildJsonObject {
                putJsonObject("elicitation") {
                  if (case.formCapability) putJsonObject("form") {}
                  if (case.urlCapability) putJsonObject("url") {}
                }
              },
          )
          val projectDir = tmp.newFolder("form-workspace")
          tmp.newFolder("form-workspace", "module")
          val workspaceId = registerWorkspace(projectDir, "form-demo")
          val daemon = warmDaemonFor(workspaceId, ":module")
          val previewId = "com.example.Form"
          daemon.emitDiscovery(previewId)
          client.expectNotification("notifications/resources/list_changed", 2_000)
          val pngFile = tmp.newFile("form-matrix.png")
          ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", pngFile)
          daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

          val result =
            client.callTool(
              "render_matrix",
              buildJsonObject {
                put("uri", PreviewUri(workspaceId, ":module", previewId).toUri())
                put("choose", true)
                putJsonObject("axes") { putJsonArray("uiMode") { add(JsonPrimitive("light")) } }
              },
            )
          val selection =
            json.parseToJsonElement(result.firstTextContent()).jsonObject["selection"]!!.jsonObject
          assertThat(elicitations.get()).isEqualTo(case.expectedRequests)
          assertThat(selection["mode"]!!.jsonPrimitive.content).isEqualTo(case.expectedMode)
        }
      }

      test("render_matrix with contactSheet returns a stitched grid image") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // A real, decodable PNG so the contact sheet can stitch actual pixels.
        val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB)
        img.createGraphics().apply {
          color = java.awt.Color.RED
          fillRect(0, 0, 40, 30)
          dispose()
        }
        val pngFile = tmp.newFile("matrix-contact.png")
        val baos = java.io.ByteArrayOutputStream()
        ImageIO.write(img, "png", baos)
        Files.write(pngFile.toPath(), baos.toByteArray())
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", uri)
              put("contactSheet", JsonPrimitive(true))
              putJsonObject("axes") {
                putJsonArray("uiMode") {
                  add(JsonPrimitive("light"))
                  add(JsonPrimitive("dark"))
                }
              }
            },
            timeoutMs = 10_000,
          )

        // The image block leads, so read the summary from the text block regardless of position.
        val parsed = json.parseToJsonElement(resp.textContents().first()).jsonObject
        assertThat(parsed["contactSheet"]?.jsonPrimitive?.content?.toBoolean()).isTrue()
        // One stitched contact-sheet image block accompanies the summary.
        val (data, mime) = resp.firstImageContent()
        assertThat(mime).isEqualTo("image/png")
        val sheet = ImageIO.read(Base64.getDecoder().decode(data).inputStream())
        assertThat(sheet).isNotNull()
        assertThat(sheet.width).isGreaterThan(40)
      }

      test("render_matrix rejects a cross-product over the cell cap") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        warmDaemonFor(workspaceId, ":module")
        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        // 5 locales × 5 fontScales = 25 > cap of 24.
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("axes") {
                putJsonArray("locale") {
                  listOf("en", "fr", "de", "es", "ja").forEach { add(JsonPrimitive(it)) }
                }
                putJsonArray("fontScale") {
                  listOf(1.0, 1.3, 1.6, 2.0, 0.85).forEach { add(JsonPrimitive(it)) }
                }
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.firstTextContent()).contains("exceeds the cap")
      }

      test(
        "render_matrix with only preview renders every multipreview variant on one contact sheet",
      ) {
        client.initialize()
        multipreviewModule("Devices - Large Round", "Devices - Small Round", "Fonts - Small")
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject { put("preview", "ListScreenPreview") },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isFalse()
        val parsed = json.parseToJsonElement(resp.textContents().first()).jsonObject
        assertThat(parsed["mode"]!!.jsonPrimitive.content).isEqualTo("variants")
        assertThat(
            parsed["cells"]!!.jsonArray.map { it.jsonObject["label"]!!.jsonPrimitive.content },
          )
          .containsExactly(
            "ListScreenPreview_Devices - Large Round",
            "ListScreenPreview_Devices - Small Round",
            "ListScreenPreview_Fonts - Small",
          )
        val images =
          resp.raw["content"]!!.jsonArray.filter {
            it.jsonObject["type"]!!.jsonPrimitive.content == "image"
          }
        assertThat(images).hasSize(1)
      }

      test(
        "render_preview with several matches returns one contact sheet and cell pixels for the viewer",
      ) {
        client.initialize()
        val (workspaceId, ids) =
          multipreviewModule("Devices - Large Round", "Devices - Small Round")
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "ListScreenPreview")
              put("observe", "png")
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isFalse()
        assertThat(resp.contentTypes().count { it == "image" }).isEqualTo(1)
        val texts = resp.textContents().map { json.parseToJsonElement(it).jsonObject }
        val grid = texts.first { it["cells"] != null }
        assertThat(grid["cells"]!!.jsonArray.map { it.jsonObject["uri"]!!.jsonPrimitive.content })
          .containsExactlyElementsIn(ids.map { PreviewUri(workspaceId, ":app", it).toUri() })
        assertThat(
            texts
              .first { it["variantChoice"] != null }["variantChoice"]!!
              .jsonObject["mode"]!!
              .jsonPrimitive
              .content,
          )
          .isEqualTo("text")
        assertThat(resp.raw["_meta"]!!.jsonObject["composePreview/cellPngs"]!!.jsonArray).hasSize(2)
      }

      test("render_preview with several matches and overrides renders one match with them") {
        client.initialize()
        val (workspaceId, ids) =
          multipreviewModule("Devices - Large Round", "Devices - Small Round")
        val daemon = factory.daemons.getValue(workspaceId to ":app")
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "ListScreenPreview")
              put("observe", "png")
              putJsonObject("overrides") { put("uiMode", "dark") }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isFalse()
        // The grid renders variants without overrides; a single match renders with them.
        val texts = resp.textContents().map { json.parseToJsonElement(it).jsonObject }
        assertThat(texts.none { it["cells"] != null }).isTrue()
        assertThat(
            texts
              .first { it["variantChoice"] != null }["variantChoice"]!!
              .jsonObject["choices"]!!
              .jsonArray
              .map { it.jsonPrimitive.content },
          )
          .containsExactlyElementsIn(ids.map { PreviewUri(workspaceId, ":app", it).toUri() })
        assertThat(daemon.renderOverrides).hasSize(1)
        assertThat(daemon.renderOverrides.single()!!.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)
      }

      test("render_preview downscales the inline image and keeps the file full size") {
        client.initialize()
        val workspaceId = registerWorkspace(tmp.newFolder("phone"), "phone")
        val daemon = warmDaemonFor(workspaceId, ":app")
        val previewId = "com.example.PhonePreview"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("phone.png")
        ImageIO.write(BufferedImage(900, 1600, BufferedImage.TYPE_INT_ARGB), "png", png)
        daemon.autoRenderPngPath = { png.absolutePath }
        val uri = PreviewUri(workspaceId, ":app", previewId).toUri()
        fun render(vararg extra: Pair<String, Any>) =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              extra.forEach { (key, value) ->
                if (value is Boolean) put(key, value) else put(key, value.toString())
              }
            },
            timeoutMs = 10_000,
          )
        fun McpToolResult.imageSize(): Pair<Int, Int> {
          val image =
            ImageIO.read(Base64.getDecoder().decode(firstImageContent().first).inputStream())
          return image.width to image.height
        }

        val scaled = render("observe" to "png")
        assertThat(scaled.imageSize()).isEqualTo(432 to 768)
        val sizes = json.parseToJsonElement(scaled.textContents().single()).jsonObject
        assertThat(sizes["widthPx"]!!.jsonPrimitive.content).isEqualTo("900")
        assertThat(sizes["heightPx"]!!.jsonPrimitive.content).isEqualTo("1600")
        assertThat(sizes["inlineWidthPx"]!!.jsonPrimitive.content).isEqualTo("432")
        assertThat(sizes["inlineHeightPx"]!!.jsonPrimitive.content).isEqualTo("768")

        assertThat(render("observe" to "png", "imageScale" to "full").imageSize())
          .isEqualTo(900 to 1600)

        val file = json.parseToJsonElement(render("inline" to false).firstTextContent()).jsonObject
        val onDisk = ImageIO.read(File(file["pngPath"]!!.jsonPrimitive.content))
        assertThat(onDisk.width to onDisk.height).isEqualTo(900 to 1600)
      }

      test(
        "render_matrix resolves a multipreview function's bare id and applies axes to one variant",
      ) {
        // The bare function id must not reach the daemon ("PreviewManifestRouter: no manifest
        // entry").
        client.initialize()
        val (workspaceId, ids) = multipreviewModule("Devices - Large Round", "Fonts - Small")
        val bare = PreviewUri(workspaceId, ":app", "com.example.MainActivityKt.ListScreenPreview")
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", bare.toUri())
              putJsonObject("axes") {
                putJsonArray("fontScale") {
                  add(JsonPrimitive(1.0))
                  add(JsonPrimitive(2.0))
                }
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isFalse()
        val parsed = json.parseToJsonElement(resp.textContents().first()).jsonObject
        assertThat(parsed["uri"]!!.jsonPrimitive.content)
          .isEqualTo(PreviewUri(workspaceId, ":app", ids.first()).toUri())
        assertThat(parsed["variant"]!!.jsonPrimitive.content)
          .isEqualTo("ListScreenPreview_Devices - Large Round")
        assertThat(parsed["cellCount"]!!.jsonPrimitive.content).isEqualTo("2")
        assertThat(resp.firstTextContent()).doesNotContain("PreviewManifestRouter")
      }

      test("render_matrix names the variants for an id the catalog does not hold") {
        client.initialize()
        val (workspaceId, _) = multipreviewModule("Devices - Large Round")
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put(
                "uri",
                PreviewUri(workspaceId, ":app", "com.example.MainActivityKt.ListScreenPrevew")
                  .toUri(),
              )
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent())
          .startsWith(
            "render_matrix: no preview matches 'com.example.MainActivityKt.ListScreenPrevew'.",
          )
        assertThat(resp.firstTextContent()).contains("Closest: ListScreenPreview")
      }

      test("render_matrix validates the device id in every cell not just the first") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides = listOf("device")
          d.advertisedKnownDevices =
            listOf(
              ee.schimke.composeai.daemon.protocol.KnownDevice(
                id = "id:pixel_5",
                widthDp = 393,
                heightDp = 851,
                density = 2.75f,
              ),
            )
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("axes") {
                // First device is valid; the second is a typo — it must still be rejected.
                putJsonArray("device") {
                  add(JsonPrimitive("id:pixel_5"))
                  add(JsonPrimitive("id:typo_phone"))
                }
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.firstTextContent()).contains("id:typo_phone")
        // The error names the valid ids, so an agent never has to go looking for them.
        assertThat(resp.firstTextContent()).contains("valid ids: id:pixel_5")
      }

      test("render_preview rejects overrides the daemon does not support") {
        // The daemon advertises supportedOverrides = ["widthPx", "uiMode"]; a localeTag override is
        // rejected with a diagnostic rather than silently dropped.
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides = listOf("widthPx", "uiMode")
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("overrides") {
                put("widthPx", 600) // supported
                put("localeTag", "fr-FR") // NOT supported on this fake's advertisement
              }
            },
          )
        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("does not apply 'localeTag'")
        // Validation runs before dispatch: no renderNow.
        assertThat(daemon.renderRequests).isEmpty()
      }

      test("render_preview rejects an override-extension field the daemon does not support") {
        // Override-extension fields (permissions / focus / keyboard / …) are validated too: a
        // desktop-shaped daemon advertising only primitives must reject `permissions`.
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides = listOf("widthPx", "uiMode")
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("overrides") {
                putJsonObject("permissions") {
                  putJsonObject("grants") { put("android.permission.CAMERA", "granted") }
                }
              }
            },
          )
        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent()).contains("does not apply 'permissions'")
        assertThat(daemon.renderRequests).isEmpty()
      }

      test("render_preview decodes and forwards override-extension fields to the daemon") {
        // A backend advertising the extension overrides accepts them and the daemon receives the
        // typed
        // fields.
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides =
            listOf("focus", "keyboard", "permissions", "touchOverlay", "talkBack")
          d.autoRenderPngPath = { _ ->
            java.io.File.createTempFile("preview", ".png").also { it.deleteOnExit() }.absolutePath
          }
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("overrides") {
              putJsonObject("focus") {
                put("tabIndex", 2)
                put("overlay", true)
              }
              putJsonObject("keyboard") { put("visible", true) }
              put("touchOverlay", true)
              put("talkBack", true)
              putJsonObject("permissions") {
                putJsonObject("grants") { put("android.permission.CAMERA", "granted") }
              }
            }
          },
          timeoutMs = 10_000,
        )
        assertThat(daemon.renderOverrides).hasSize(1)
        val observed = daemon.renderOverrides[0]
        assertThat(observed).isNotNull()
        assertThat(observed!!.focus?.tabIndex).isEqualTo(2)
        assertThat(observed.focus?.overlay).isTrue()
        assertThat(observed.keyboard?.visible).isTrue()
        assertThat(observed.touchOverlay).isTrue()
        assertThat(observed.talkBack).isTrue()
        assertThat(observed.permissions?.grants)
          .containsEntry(
            "android.permission.CAMERA",
            ee.schimke.composeai.daemon.protocol.PermissionGrantStateOverride.GRANTED,
          )
      }

      test("render_preview falls open when daemon advertises empty supportedOverrides") {
        // An older daemon with empty supportedOverrides: validation falls open and renderNow goes
        // through.
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides = emptyList()
          d.autoRenderPngPath = { _ ->
            java.io.File.createTempFile("preview", ".png").also { it.deleteOnExit() }.absolutePath
          }
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("overrides") { put("localeTag", "fr-FR") }
          },
          timeoutMs = 10_000,
        )
        // The daemon DID receive the renderNow with the overrides — validation fell open.
        assertThat(daemon.renderOverrides).hasSize(1)
        assertThat(daemon.renderOverrides[0]?.localeTag).isEqualTo("fr-FR")
      }

      test("render_preview rejects unknown device id and accepts spec grammar") {
        // A known-devices catalog: `id:typo_phone` is rejected, while `spec:` geometry passes
        // through
        // (not enumerable; parsed by the daemon).
        factory.daemonConfigurer = { d ->
          d.advertisedSupportedOverrides = listOf("device", "widthPx", "heightPx", "density")
          d.advertisedKnownDevices =
            listOf(
              ee.schimke.composeai.daemon.protocol.KnownDevice(
                id = "id:pixel_5",
                widthDp = 393,
                heightDp = 851,
                density = 2.75f,
              ),
            )
          d.autoRenderPngPath = { _ ->
            java.io.File.createTempFile("preview", ".png").also { it.deleteOnExit() }.absolutePath
          }
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        // Unknown id rejected with a helpful pointer to list_devices + spec: escape hatch.
        val rejectResp =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("overrides") { put("device", "id:typo_phone") }
            },
          )
        assertThat(rejectResp.isError()).isTrue()
        val rejectMsg = rejectResp.firstTextContent()
        assertThat(rejectMsg).contains("device='id:typo_phone' is not in the daemon's catalog")
        assertThat(rejectMsg).contains("list_devices")
        assertThat(daemon.renderRequests).isEmpty()

        // spec: grammar accepted — passes validation, reaches the daemon as-is.
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("overrides") { put("device", "spec:width=400dp,height=800dp,dpi=320") }
          },
          timeoutMs = 10_000,
        )
        assertThat(daemon.renderOverrides).hasSize(1)
        assertThat(daemon.renderOverrides[0]?.device)
          .isEqualTo("spec:width=400dp,height=800dp,dpi=320")
      }

      test("record_preview maps script kinds to the extensions that advertise them") {
        assertThat(DaemonMcpServer.recordingScriptExtensionIds(listOf("recording.probe")))
          .containsExactly("recording/script")
        assertThat(
            DaemonMcpServer.recordingScriptExtensionIds(
              listOf("input.click", "a11y.action.click", "uia.click", "navigation.back"),
            ),
          )
          .containsExactly("recording/script", "a11y", "uiautomator", "navigation")
          .inOrder()
      }

      test("record_preview enables the script extensions a fresh daemon starts without") {
        // compose-ai-tools#5945: daemons start with every extension inactive, so on a fresh (or
        // idle-respawned) daemon `record_preview` rejected `recording.probe` as "not advertised".
        // It now enables `recording/script` (plus `a11y` for an `a11y.` event) before validating,
        // and
        // skips the round-trip once the kinds are advertised.
        val framesDir = tmp.newFolder("fresh-recording-frames")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        val a11yDescriptor =
          ee.schimke.composeai.daemon.protocol.DataExtensionDescriptor(
            id = ee.schimke.composeai.daemon.protocol.DataExtensionId("a11y"),
            displayName = "Accessibility script actions",
            recordingScriptEvents =
              listOf(
                ee.schimke.composeai.daemon.protocol.RecordingScriptEventDescriptor(
                  id = "a11y.action.click",
                  displayName = "a11y.action.click",
                  summary = "a11y click",
                  supported = true,
                ),
              ),
          )
        factory.daemonConfigurer = { d ->
          d.recordingEncodeDir = tmp.newFolder("fresh-recordings-out")
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 1,
              durationMs = 100L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 2,
              frameHeightPx = 2,
            )
          // Nothing advertised at initialize, as a real daemon.
          d.advertisedDataExtensions = emptyList()
          d.enableableDataExtensions =
            mapOf(
              "recording/script" to
                ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions
                  .descriptors,
              "a11y" to listOf(a11yDescriptor),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("fresh-recording")
        tmp.newFolder("fresh-recording", "module")
        val workspaceId = registerWorkspace(projectDir, "fresh-recording")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.MyButton"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        fun record(vararg kinds: String) =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                kinds.forEachIndexed { index, kind ->
                  add(
                    buildJsonObject {
                      put("tMs", index * 100)
                      put("kind", kind)
                    },
                  )
                }
              }
            },
            timeoutMs = 10_000,
          )

        val first = record("recording.probe", "a11y.action.click")
        assertThat(first.firstTextContent()).doesNotContain("not advertised")
        assertThat(first.isError()).isFalse()
        assertThat(daemon.enabledExtensionRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .containsExactly("recording/script", "a11y")
          .inOrder()
        val script = daemon.recordingScripts.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(script!!.events.map { it.kind })
          .containsExactly("recording.probe", "a11y.action.click")
          .inOrder()

        // Already advertised now: no second `extensions/enable`, and nothing is disabled.
        val second = record("recording.probe")
        assertThat(second.isError()).isFalse()
        assertThat(daemon.enabledExtensionRequests).isEmpty()
      }

      test("record_preview drives start-script-stop-encode and returns base64 APNG inline") {
        // End-to-end `record_preview`: drives the four daemon RPCs and asserts
        // 1. each handler saw exactly one call with the expected arguments (start, script, stop,
        //    encode);
        // 2. the result has an `image/apng` block decoding to the canned bytes;
        // 3. a sibling text block carries recordingId, frameCount, durationMs, framesDir and
        // sizeBytes.
        //    The fake writes pre-loaded bytes on encode, which is enough to verify the wire flow.
        val recordingsDir = tmp.newFolder("recordings-out")
        val framesDir = tmp.newFolder("recording-frames")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        writeSolidPng(framesDir.resolve("frame-00001.png"), 0xFFFFFFFF.toInt())
        writeSolidPng(framesDir.resolve("frame-00002.png"), 0xFFFFFFFF.toInt())
        val cannedApngBytes =
          // PNG signature + an arbitrary tail. The MCP server reads these verbatim; we don't
          // decode.
          byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0x01, 0x02, 0x03, 0x04, 0x05)
        factory.daemonConfigurer = { d ->
          d.recordingEncodedBytes = cannedApngBytes
          d.recordingEncodeDir = recordingsDir
          d.advertisedDataExtensions =
            ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions.descriptors +
              ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 16,
              durationMs = 500L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 240,
              frameHeightPx = 80,
              scriptEvents =
                listOf(
                  ee.schimke.composeai.daemon.protocol.RecordingScriptEvidence(
                    tMs = 250L,
                    kind = "recording.probe",
                    status =
                      ee.schimke.composeai.daemon.protocol.RecordingScriptEventStatus.APPLIED,
                    label = "before-rotate",
                    checkpointId = "checkpoint-1",
                    message = "probe marker reached",
                  ),
                ),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.MyButton"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("fps", 30)
              put("scale", 4.0)
              put("observe", "media")
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "input.click")
                    put("pixelX", 120)
                    put("pixelY", 40)
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 500)
                    put("kind", "input.click")
                    put("pixelX", 120)
                    put("pixelY", 40)
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 250)
                    put("kind", "recording.probe")
                    put("label", "before-rotate")
                    put("checkpointId", "checkpoint-1")
                    putJsonArray("tags") { add(JsonPrimitive("state-restoration")) }
                  },
                )
              }
              putJsonObject("overrides") {
                put("widthPx", 240)
                put("heightPx", 80)
              }
            },
            timeoutMs = 10_000,
          )

        assertThat(resp.isError()).isFalse()

        // 1. Wire-level: each handler saw exactly one call with the expected arguments.
        val startCall = daemon.recordingStarts.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(startCall).isNotNull()
        assertThat(startCall!!.previewId).isEqualTo(previewId)
        assertThat(startCall.fps).isEqualTo(30)
        assertThat(startCall.scale).isEqualTo(4.0f)
        assertThat(startCall.overrides?.widthPx).isEqualTo(240)
        assertThat(startCall.overrides?.heightPx).isEqualTo(80)

        val scriptCall = daemon.recordingScripts.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(scriptCall).isNotNull()
        assertThat(scriptCall!!.events).hasSize(3)
        assertThat(scriptCall.events[0].tMs).isEqualTo(0L)
        assertThat(scriptCall.events[0].kind).isEqualTo("input.click")
        assertThat(scriptCall.events[0].pixelX).isEqualTo(120)
        assertThat(scriptCall.events[0].pixelY).isEqualTo(40)
        assertThat(scriptCall.events[1].tMs).isEqualTo(500L)
        assertThat(scriptCall.events[2].kind).isEqualTo("recording.probe")
        assertThat(scriptCall.events[2].label).isEqualTo("before-rotate")
        assertThat(scriptCall.events[2].checkpointId).isEqualTo("checkpoint-1")
        assertThat(scriptCall.events[2].tags).containsExactly("state-restoration")

        val stopCall = daemon.recordingStops.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(stopCall).isNotNull()
        val encodeCall = daemon.recordingEncodes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(encodeCall).isNotNull()
        assertThat(encodeCall!!.format)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.RecordingFormat.APNG)
        // start, script, stop, encode all reference the same recordingId.
        assertThat(stopCall).isEqualTo(encodeCall.recordingId)

        // 2. Image content block: mime + decoded bytes match the canned bytes.
        val (base64Data, mime) = resp.firstImageContent()
        assertThat(mime).isEqualTo("image/apng")
        val decoded = Base64.getDecoder().decode(base64Data)
        assertThat(decoded).isEqualTo(cannedApngBytes)

        // 3. Sibling text block carries the metadata payload.
        val textBlocks = resp.textContents()
        assertThat(textBlocks).isNotEmpty()
        val metadata = json.parseToJsonElement(textBlocks.last()).jsonObject
        assertThat(metadata["recordingId"]?.jsonPrimitive?.contentOrNull).isEqualTo(stopCall)
        assertThat(metadata["mimeType"]?.jsonPrimitive?.contentOrNull).isEqualTo("image/apng")
        assertThat(metadata["frameCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(16)
        assertThat(metadata["durationMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull())
          .isEqualTo(500L)
        assertThat(metadata["frameWidthPx"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(240)
        assertThat(metadata["frameHeightPx"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(80)
        assertThat(metadata["framesDir"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo(framesDir.absolutePath)
        assertThat(metadata["changedFrameCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(1)
        assertThat(metadata["firstFramePath"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo(framesDir.resolve("frame-00000.png").absolutePath)
        assertThat(metadata["lastFramePath"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo(framesDir.resolve("frame-00002.png").absolutePath)
        assertThat(metadata["firstChangedFramePath"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo(framesDir.resolve("frame-00001.png").absolutePath)
        assertThat(metadata["lastChangedFrameIndex"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(1)
        val frames = metadata["frames"]!!.jsonArray
        assertThat(frames).hasSize(3)
        assertThat(frames[0].jsonObject["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(0)
        assertThat(frames[0].jsonObject["sha256"]?.jsonPrimitive?.contentOrNull).hasLength(64)
        assertThat(frames[0].jsonObject["changedFromPrevious"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("false")
        assertThat(frames[1].jsonObject["changedFromPrevious"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("true")
        assertThat(
            frames[1]
              .jsonObject["changedPixelsFromPrevious"]
              ?.jsonPrimitive
              ?.contentOrNull
              ?.toIntOrNull(),
          )
          .isEqualTo(4)
        assertThat(frames[2].jsonObject["changedFromPrevious"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("false")
        val scriptEvents = metadata["scriptEvents"]!!.jsonArray
        assertThat(scriptEvents).hasSize(1)
        assertThat(scriptEvents[0].jsonObject["kind"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("recording.probe")
        assertThat(scriptEvents[0].jsonObject["status"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("applied")
        assertThat(scriptEvents[0].jsonObject["checkpointId"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("checkpoint-1")
        assertThat(
            frames[2]
              .jsonObject["changedPixelsFromPrevious"]
              ?.jsonPrimitive
              ?.contentOrNull
              ?.toIntOrNull(),
          )
          .isEqualTo(0)
        assertThat(metadata["sizeBytes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull())
          .isEqualTo(cannedApngBytes.size.toLong())
      }

      test("record_preview defaults to the frames observation with no inline media") {
        // A bare record_preview returns the per-frame observation (frames[], changedFrameCount,
        // on-disk
        // paths) and no inline media; bytes are opt-in via observe="media".
        val framesDir = tmp.newFolder("frames-default")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        writeSolidPng(framesDir.resolve("frame-00001.png"), 0xFFFFFFFF.toInt())
        val recordingsDir = tmp.newFolder("frames-default-out")
        factory.daemonConfigurer = { d ->
          d.recordingEncodedBytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0x01, 0x02)
          d.recordingEncodeDir = recordingsDir
          d.advertisedDataExtensions =
            listOf(ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor)
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 2,
              durationMs = 100L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 120,
              frameHeightPx = 40,
              scriptEvents = emptyList(),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("frames-default-workspace")
        tmp.newFolder("frames-default-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "input.click")
                    put("pixelX", 10)
                    put("pixelY", 10)
                  },
                )
              }
            },
            timeoutMs = 10_000,
          )

        assertThat(resp.isError()).isFalse()
        // Single text block — no image / embedded-resource media rode along by default.
        val blocks = resp.raw["content"]!!.jsonArray
        assertThat(blocks).hasSize(1)
        assertThat(blocks.single().jsonObject["type"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("text")

        val metadata = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(metadata["observe"]?.jsonPrimitive?.contentOrNull).isEqualTo("frames")
        assertThat(metadata["mediaInline"]?.jsonPrimitive?.contentOrNull).isEqualTo("false")
        // The encoded artifact is still produced and addressable on disk.
        assertThat(metadata["videoPath"]?.jsonPrimitive?.contentOrNull).isNotEmpty()
        assertThat(metadata["mimeType"]?.jsonPrimitive?.contentOrNull).isEqualTo("image/apng")
        // The structured per-frame observation is present (the whole point of the default).
        assertThat(metadata["changedFrameCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull())
          .isEqualTo(1)
        val frames = metadata["frames"]!!.jsonArray
        assertThat(frames).hasSize(2)
        assertThat(frames[1].jsonObject["changedFromPrevious"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("true")
      }

      test(
        "record_preview emitTest uses the preview's real composable name for a variant preview",
      ) {
        // A variant `@Preview(name = "Light")` on `fun Forecast()` is catalogued as
        // `…Forecast_Light`,
        // but only `Forecast()` exists; the generated `setContent { … }` must call it (via the
        // catalog's `functionName`).
        val framesDir = tmp.newFolder("variant-frames")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        writeSolidPng(framesDir.resolve("frame-00001.png"), 0xFFFFFFFF.toInt())
        val recordingsDir = tmp.newFolder("variant-recordings-out")
        val cannedApngBytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0x01, 0x02)
        factory.daemonConfigurer = { d ->
          d.recordingEncodedBytes = cannedApngBytes
          d.recordingEncodeDir = recordingsDir
          d.advertisedDataExtensions =
            ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions.descriptors +
              ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 2,
              durationMs = 100L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 120,
              frameHeightPx = 40,
              scriptEvents = emptyList(),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("variant-workspace")
        tmp.newFolder("variant-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        // Synthetic variant id (`…Forecast_Light`) whose base @Composable is `Forecast`.
        val previewId = "com.example.ForecastKt.Forecast_Light"
        daemon.emitDiscovery(previewId, functionName = "Forecast")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("emitTest", true)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "input.click")
                    put("pixelX", 60)
                    put("pixelY", 20)
                  },
                )
              }
            },
            timeoutMs = 10_000,
          )

        assertThat(resp.isError()).isFalse()
        val generated = resp.textContents().last()
        assertThat(generated).contains("composeTestRule.setContent { Forecast() }")
        // The id's last segment must not leak into the generated call.
        assertThat(generated).doesNotContain("Forecast_Light()")
      }

      test("record_preview emitTest turns probe semantics into inferred assertions") {
        // A recording.probe's host-captured semantics snapshot becomes an
        // `onNodeWith…().assertExists()` assertion rather than a TODO stub.
        val framesDir = tmp.newFolder("probe-frames")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        writeSolidPng(framesDir.resolve("frame-00001.png"), 0xFFFFFFFF.toInt())
        val recordingsDir = tmp.newFolder("probe-recordings-out")
        factory.daemonConfigurer = { d ->
          d.recordingEncodedBytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0x01, 0x02)
          d.recordingEncodeDir = recordingsDir
          d.advertisedDataExtensions =
            ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions.descriptors +
              ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 2,
              durationMs = 100L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 120,
              frameHeightPx = 40,
              scriptEvents =
                listOf(
                  ee.schimke.composeai.daemon.protocol.RecordingScriptEvidence(
                    tMs = 0L,
                    kind = "input.click",
                    status =
                      ee.schimke.composeai.daemon.protocol.RecordingScriptEventStatus.APPLIED,
                  ),
                  ee.schimke.composeai.daemon.protocol.RecordingScriptEvidence(
                    tMs = 100L,
                    kind = "recording.probe",
                    status =
                      ee.schimke.composeai.daemon.protocol.RecordingScriptEventStatus.APPLIED,
                    label = "after-add",
                    probeSemantics =
                      listOf(
                        ee.schimke.composeai.daemon.protocol.RecordingProbeNode(
                          testTag = "cart",
                          clickable = true,
                        ),
                      ),
                  ),
                ),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("probe-workspace")
        tmp.newFolder("probe-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.CartKt.CartPreview"
        daemon.emitDiscovery(previewId, functionName = "CartPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("emitTest", true)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "input.click")
                    put("pixelX", 60)
                    put("pixelY", 20)
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 100)
                    put("kind", "recording.probe")
                    put("label", "after-add")
                  },
                )
              }
            },
            timeoutMs = 10_000,
          )

        assertThat(resp.isError()).isFalse()
        val generated = resp.textContents().last()
        // The probe became a real assertion on the captured test-tagged node — not a TODO stub.
        assertThat(generated).contains("composeTestRule.onNodeWithTag(\"cart\").assertExists()")
        assertThat(generated).doesNotContain("// TODO assert state")
      }

      test("MCP exposes data slash navigation snapshot and dispatches navigation deepLink + back") {
        // The navigation surface end to end: `get_preview_data` exposes `data/navigation` (launch
        // Intent, `OnBackPressedCallback` state), and `record_preview` forwards
        // `navigation.deepLink`
        // (with `deepLinkUri`) and `navigation.back` to `recording/script`. The fake advertises the
        // descriptor and capability so MCP-side validation accepts them; daemon dispatch is pinned
        // by
        // `AndroidRecordingSessionTest`.
        val recordingsDir = tmp.newFolder("nav-recordings-out")
        val framesDir = tmp.newFolder("nav-recording-frames")
        writeSolidPng(framesDir.resolve("frame-00000.png"), 0xFF000000.toInt())
        val cannedApngBytes =
          byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0x01, 0x02, 0x03, 0x04, 0x05)

        // Built inline rather than depending on `:daemon:android`: the descriptor is plain metadata
        // constructible from `:data-render-core` types.
        val navDescriptor =
          ee.schimke.composeai.daemon.protocol.DataExtensionDescriptor(
            id = ee.schimke.composeai.daemon.protocol.DataExtensionId("navigation"),
            displayName = "Navigation script controls",
            recordingScriptEvents =
              listOf(
                  "navigation.deepLink",
                  "navigation.back",
                  "navigation.predictiveBackStarted",
                  "navigation.predictiveBackProgressed",
                  "navigation.predictiveBackCommitted",
                  "navigation.predictiveBackCancelled",
                )
                .map { id ->
                  ee.schimke.composeai.daemon.protocol.RecordingScriptEventDescriptor(
                    id = id,
                    displayName = id,
                    summary = "navigation script event $id",
                    supported = true,
                  )
                },
          )

        factory.daemonConfigurer = { d ->
          d.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "data/navigation",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          d.advertisedDataExtensions =
            ee.schimke.composeai.data.render.extensions.RecordingScriptDataExtensions.descriptors +
              ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor +
              navDescriptor
          d.dataFetchHandler = { _, kind, _, _ ->
            // Mirrors what `NavigationDataProducer` writes after a deep-link dispatch, with
            // `hasEnabledCallbacks=true` for a screen registering a `BackHandler`.
            if (kind != "data/navigation") FakeDaemon.DataFetchOutcome.Unknown
            else
              FakeDaemon.DataFetchOutcome.Ok(
                kind = kind,
                schemaVersion = 1,
                payload =
                  buildJsonObject {
                    putJsonObject("intent") {
                      put("action", "android.intent.action.VIEW")
                      put("dataUri", "app://route/profile/42")
                      put("packageName", "com.example.sampleandroid")
                      putJsonArray("categories") {
                        add(JsonPrimitive("android.intent.category.DEFAULT"))
                      }
                      putJsonObject("extras") {
                        put("user_id", 42)
                        put("show_fab", true)
                        put("source", "deeplink")
                      }
                    }
                    putJsonObject("onBackPressed") { put("hasEnabledCallbacks", true) }
                  },
              )
          }
          d.recordingEncodedBytes = cannedApngBytes
          d.recordingEncodeDir = recordingsDir
          d.recordingStopResult =
            ee.schimke.composeai.daemon.protocol.RecordingStopResult(
              frameCount = 1,
              durationMs = 0L,
              framesDir = framesDir.absolutePath,
              frameWidthPx = 8,
              frameHeightPx = 8,
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("nav-workspace")
        tmp.newFolder("nav-workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo-nav")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.sampleandroid.NavHostPreviewKt.NavHostHomePreview"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        // 1. `get_preview_data` round-trips the navigation snapshot.
        val fetchResp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "data/navigation")
              put("inline", true)
            },
            timeoutMs = 10_000,
          )
        assertWithMessage("get_preview_data should succeed for an advertised navigation kind")
          .that(fetchResp.isError())
          .isFalse()
        val fetched = json.parseToJsonElement(fetchResp.firstTextContent()).jsonObject
        val payload = fetched["payload"]!!.jsonObject
        val intentJson = payload["intent"]!!.jsonObject
        assertThat(intentJson["action"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("android.intent.action.VIEW")
        assertThat(intentJson["dataUri"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("app://route/profile/42")
        val extras = intentJson["extras"]!!.jsonObject
        assertThat(extras["user_id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()).isEqualTo(42)
        assertThat(extras["show_fab"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(extras["source"]?.jsonPrimitive?.contentOrNull).isEqualTo("deeplink")
        assertThat(
            payload["onBackPressed"]!!
              .jsonObject["hasEnabledCallbacks"]
              ?.jsonPrimitive
              ?.contentOrNull,
          )
          .isEqualTo("true")

        // 2. `record_preview` forwards a navigation.deepLink + predictive-back gesture sequence.
        val recordResp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("fps", 30)
              put("scale", 1.0)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "navigation.deepLink")
                    put("deepLinkUri", "app://route/profile/42")
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 50)
                    put("kind", "navigation.predictiveBackStarted")
                    put("backProgress", 0.0)
                    put("backEdge", "left")
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 100)
                    put("kind", "navigation.predictiveBackProgressed")
                    put("backProgress", 0.5)
                    put("backEdge", "left")
                  },
                )
                add(
                  buildJsonObject {
                    put("tMs", 150)
                    put("kind", "navigation.back")
                  },
                )
              }
            },
            timeoutMs = 10_000,
          )
        assertWithMessage(
            "record_preview should accept navigation.* events advertised by the daemon",
          )
          .that(recordResp.isError())
          .isFalse()

        // The daemon's `recording/script` handler captures the events it received — assert the
        // extension fields rode through the MCP encoder unchanged.
        val scriptCall = daemon.recordingScripts.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(scriptCall).isNotNull()
        assertThat(scriptCall!!.events).hasSize(4)

        val deepLink = scriptCall.events[0]
        assertThat(deepLink.kind).isEqualTo("navigation.deepLink")
        assertThat(deepLink.deepLinkUri).isEqualTo("app://route/profile/42")

        val started = scriptCall.events[1]
        assertThat(started.kind).isEqualTo("navigation.predictiveBackStarted")
        assertThat(started.backProgress).isEqualTo(0.0f)
        assertThat(started.backEdge).isEqualTo("left")

        val progressed = scriptCall.events[2]
        assertThat(progressed.kind).isEqualTo("navigation.predictiveBackProgressed")
        assertThat(progressed.backProgress).isEqualTo(0.5f)
        assertThat(progressed.backEdge).isEqualTo("left")

        val back = scriptCall.events[3]
        assertThat(back.kind).isEqualTo("navigation.back")
        assertThat(back.deepLinkUri).isNull()
        assertThat(back.backProgress).isNull()
      }

      test("record_preview rejects unknown event kind without spawning a session") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "scroll") // not a wire-name id any extension advertises
                    put("pixelX", 10)
                    put("pixelY", 10)
                  },
                )
              }
            },
          )
        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("kind 'scroll' is not advertised by this daemon")
        assertThat(msg).contains("list_data_products")
        // No daemon-side recording session should have been allocated when validation fails.
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("record_preview rejects unadvertised extension event without starting recording") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "unknown.event")
                  },
                )
              }
            },
          )

        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent()).contains("not advertised by this daemon")
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test(
        "record_preview rejection hints at the namespaced id when the unprefixed name was sent",
      ) {
        // Bare names like `click` get a hint to the namespaced id (`input.click`).
        factory.daemonConfigurer = { d ->
          d.advertisedDataExtensions =
            listOf(ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor)
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "click")
                    put("pixelX", 10)
                    put("pixelY", 10)
                  },
                )
              }
            },
          )

        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("kind 'click' is not advertised by this daemon")
        assertThat(msg).contains("Did you mean 'input.click'?")
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("record_preview rejects extension events advertised but not yet implemented") {
        // An event advertised with `supported = false` (a roadmap item) is rejected up front. Built
        // inline because `RecordingScriptDataExtensions.roadmapDescriptors` is currently empty, but
        // the
        // rejection branch still needs coverage.
        factory.daemonConfigurer = { d ->
          d.advertisedDataExtensions =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataExtensionDescriptor(
                id = ee.schimke.composeai.daemon.protocol.DataExtensionId("state-roadmap"),
                displayName = "State (roadmap)",
                recordingScriptEvents =
                  listOf(
                    ee.schimke.composeai.daemon.protocol.RecordingScriptEventDescriptor(
                      id = "state.save",
                      displayName = "State save (planned)",
                      summary = "Planned state-save script event.",
                      supported = false,
                    ),
                  ),
              ),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "state.save")
                    put("checkpointId", "before")
                  },
                )
              }
            },
          )

        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("'state.save'")
        assertThat(msg).contains("not yet implemented")
        assertThat(msg).contains("supported=false")
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("record_preview rejects format the daemon does not advertise") {
        // A daemon advertising only APNG: an mp4 request is rejected up front, naming the supported
        // formats.
        factory.daemonConfigurer = { d -> d.advertisedRecordingFormats = listOf("apng") }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("format", "mp4")
              putJsonArray("events") {}
            },
          )
        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("format 'mp4' not advertised")
        assertThat(msg).contains("[apng]")
        assertThat(msg).contains("ffmpeg")
        // No recording session was allocated — validation runs before any wire dispatch.
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("record_preview accepts mp4 when the daemon advertises it") {
        // A daemon advertising mp4: the format reaches it as `RecordingFormat.MP4`.
        val recordingsDir = tmp.newFolder("mp4-recordings-out")
        factory.daemonConfigurer = { d ->
          d.advertisedRecordingFormats = listOf("apng", "mp4", "webm")
          d.advertisedDataExtensions =
            listOf(ee.schimke.composeai.daemon.InputTouchRecordingScriptEvents.descriptor)
          d.recordingEncodeDir = recordingsDir
          // Tiny canned payload — content doesn't matter for the wire-shape assertion.
          d.recordingEncodedBytes =
            byteArrayOf(
              0x00,
              0x00,
              0x00,
              0x18,
              'f'.code.toByte(),
              't'.code.toByte(),
              'y'.code.toByte(),
              'p'.code.toByte(),
            )
        }
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("format", "mp4")
              put("observe", "media")
              putJsonArray("events") {
                add(
                  buildJsonObject {
                    put("tMs", 0)
                    put("kind", "input.click")
                    put("pixelX", 10)
                    put("pixelY", 10)
                  },
                )
              }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.isError()).isFalse()
        val encodeCall = daemon.recordingEncodes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(encodeCall).isNotNull()
        assertThat(encodeCall!!.format)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.RecordingFormat.MP4)

        // Per MCP 2025-06-18, `video/mp4` goes in an `EmbeddedResource` block, not
        // `ContentBlock.Image`.
        val (blob, mime, blobUri) = resp.firstEmbeddedResourceBlob()
        assertThat(mime).isEqualTo("video/mp4")
        assertThat(blobUri).startsWith("compose-preview-recording://")
        val decoded = Base64.getDecoder().decode(blob)
        assertThat(decoded.size).isEqualTo(8) // matches the canned 8-byte payload above
      }

      test("record_preview rejects malformed fps without spawning a session") {
        // A typo'd `fps` ("fast") is an error, not silently defaulted; same for `scale`.
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("fps", "fast") // string, not parseable as integer
              putJsonArray("events") {}
            },
          )
        assertThat(resp.isError()).isTrue()
        val msg = resp.firstTextContent()
        assertThat(msg).contains("invalid fps")
        assertThat(msg).contains("fast")
        // No daemon-side recording session was allocated when validation failed.
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("record_preview rejects malformed scale without spawning a session") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "record_preview",
            buildJsonObject {
              put("uri", uri)
              put("scale", "2x") // string suffix, not parseable as float
              putJsonArray("events") {}
            },
          )
        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent()).contains("invalid scale")
        assertThat(daemon.recordingStarts).isEmpty()
      }

      test("concurrent different-overrides render_preview calls are serialized per previewId") {
        // Two concurrent override-bearing render_preview calls for one URI are serialized per
        // preview:
        // B's renderNow waits for A's renderFinished, so each caller gets its own overrides' bytes
        // (previously B could receive A's).
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytesA =
          byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 1, 1)
        val pngBytesB =
          byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 2, 2, 2)
        val sharedPng = tmp.newFile("shared.png").also { Files.write(it.toPath(), pngBytesA) }
        // Deliberately NO autoRenderPngPath — we drive renderFinished manually so the test
        // controls timing.
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        val callerExecutor =
          java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
            Thread(r, "test-render-caller").apply { isDaemon = true }
          }
        try {
          // Caller A — overrides {widthPx=100}.
          val callA =
            callerExecutor.submit<McpToolResult> {
              client.callTool(
                "render_preview",
                buildJsonObject {
                  put("uri", uri)
                  put("inline", false)
                  putJsonObject("overrides") { put("widthPx", 100) }
                },
                timeoutMs = 10_000,
              )
            }

          // Wait for the daemon to record A's renderNow before launching B — guarantees A is in
          // the queue first.
          val firstPreviews = daemon.renderRequests.poll(5, TimeUnit.SECONDS)
          assertThat(firstPreviews).isEqualTo(listOf(previewId))
          assertThat(daemon.renderOverrides).hasSize(1)
          assertThat(daemon.renderOverrides[0]?.widthPx).isEqualTo(100)

          // Caller B — overrides {widthPx=200}. Should queue behind A; no new renderNow yet.
          val callB =
            callerExecutor.submit<McpToolResult> {
              client.callTool(
                "render_preview",
                buildJsonObject {
                  put("uri", uri)
                  put("inline", false)
                  putJsonObject("overrides") { put("widthPx", 200) }
                },
                timeoutMs = 10_000,
              )
            }

          // Brief settle for B's awaitNextRender to register its future. Without serialization, a
          // second renderNow would fire here. With serialization, the queue holds B until A drains.
          Thread.sleep(300)
          assertThat(daemon.renderRequests.poll(0, TimeUnit.MILLISECONDS)).isNull()
          assertThat(daemon.renderOverrides).hasSize(1)

          // Drain A — the head pop should promote B and dispatch B's renderNow.
          daemon.emitRenderFinished(previewId, sharedPng.absolutePath)

          // B's renderNow now arrives, with B's overrides (not A's).
          val secondPreviews = daemon.renderRequests.poll(5, TimeUnit.SECONDS)
          assertThat(secondPreviews).isEqualTo(listOf(previewId))
          assertThat(daemon.renderOverrides).hasSize(2)
          assertThat(daemon.renderOverrides[1]?.widthPx).isEqualTo(200)

          // Reuse and overwrite the SAME daemon path before B finishes. A must already have
          // snapshotted
          // its bytes on the notification thread, before promoting this render.
          Files.write(sharedPng.toPath(), pngBytesB)
          daemon.emitRenderFinished(previewId, sharedPng.absolutePath)

          // Both callers unblock; the load-bearing assertion is the renderNow order and count
          // above.
          val resultA =
            json.parseToJsonElement(callA.get(5, TimeUnit.SECONDS).firstTextContent()).jsonObject
          val resultB =
            json.parseToJsonElement(callB.get(5, TimeUnit.SECONDS).firstTextContent()).jsonObject
          assertThat(File(resultA["pngPath"]!!.jsonPrimitive.content).readBytes())
            .isEqualTo(pngBytesA)
          assertThat(File(resultB["pngPath"]!!.jsonPrimitive.content).readBytes())
            .isEqualTo(pngBytesB)
          assertThat(resultA["sha256"]!!.jsonPrimitive.content)
            .isNotEqualTo(resultB["sha256"]!!.jsonPrimitive.content)
        } finally {
          callerExecutor.shutdownNow()
        }
      }

      test("resources read round-trips through renderNow and returns base64 PNG") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // Pre-stage a fake PNG file the renderFinished notification will reference.
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)
        val pngFile = tmp.newFile("fake-render.png")
        Files.write(pngFile.toPath(), pngBytes)

        // Auto-emit renderFinished for this preview, pointing at the staged PNG.
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val response =
          client.request("resources/read", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
        val parsed = json.decodeFromJsonElement(ReadResourceResult.serializer(), response)
        val blob = parsed.contents.single() as ResourceContents.Blob
        val decoded = Base64.getDecoder().decode(blob.blob)
        assertThat(decoded).isEqualTo(pngBytes)
        assertThat(blob.mimeType).isEqualTo("image/png")
      }

      test("resources read forwards fileChanged when preview source mtime moved since discovery") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() {}")
        val initialMtime = System.currentTimeMillis() - 10_000
        assertThat(sourceFile.setLastModified(initialMtime)).isTrue()
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        sourceFile.writeText("@Preview fun Red() { /* changed */ }")
        assertThat(sourceFile.setLastModified(initialMtime + 5_000)).isTrue()

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("fresh-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.request("resources/read", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)

        val fileChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(fileChanged).isNotNull()
        assertThat(fileChanged!!["path"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo(sourceFile.canonicalPath)
        assertThat(fileChanged["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("source")
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf(previewId))
      }

      // Edit-loop staleness: the daemon's UserClassLoaderHolder.swap only fires on
      // fileChanged({kind:
      // "source"}), so ensureSourceFreshBeforeRender must forward one after each edit.
      test("resources read forwards fileChanged on every iteration of an edit render loop") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() { /* v0 */ }")
        val baseMtime = System.currentTimeMillis() - 60_000
        assertThat(sourceFile.setLastModified(baseMtime)).isTrue()

        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("loop-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        val iterations = 5
        repeat(iterations) { i ->
          sourceFile.writeText("@Preview fun Red() { /* v${i + 1} */ }")
          // Bump mtime forward each iteration. This is the happy path — File.lastModified()
          // is monotonic so the daemon-side classloader swap fires.
          assertThat(sourceFile.setLastModified(baseMtime + 1_000L * (i + 1))).isTrue()

          client.request("resources/read", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)

          val fileChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
          assertWithMessage(
              "iteration #${i + 1}: expected fileChanged forwarded for advancing-mtime edit",
            )
            .that(fileChanged)
            .isNotNull()
          assertThat(fileChanged!!["path"]?.jsonPrimitive?.contentOrNull)
            .isEqualTo(sourceFile.canonicalPath)
          assertThat(fileChanged["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("source")
          assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
            .isEqualTo(listOf(previewId))
        }
      }

      test("resources read forwards fileChanged when content changes but mtime is preserved") {
        // A tight edit loop with mtime pinned: the slow path's content hash must still fire
        // `fileChanged`.
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() { /* v0 */ }")
        val frozenMtime = System.currentTimeMillis() - 60_000
        assertThat(sourceFile.setLastModified(frozenMtime)).isTrue()

        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("frozen-mtime-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

        val iterations = 5
        val notifiedIterations = mutableListOf<Int>()
        repeat(iterations) { i ->
          sourceFile.writeText("@Preview fun Red() { /* v${i + 1} */ }")
          // Pin mtime to the original value AFTER the write. Simulates a mtime-preserving
          // editor or two writes within the same millisecond.
          assertThat(sourceFile.setLastModified(frozenMtime)).isTrue()

          client.request("resources/read", buildJsonObject { put("uri", uri) }, timeoutMs = 10_000)
          // Drain the renderNow so the next iteration's poll doesn't see a stale entry.
          daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS)

          val fileChanged = daemon.fileChanges.poll(500, TimeUnit.MILLISECONDS)
          if (fileChanged != null) notifiedIterations.add(i + 1)
        }

        assertWithMessage(
            "expected fileChanged to be forwarded for every edit (got ${notifiedIterations.size}/$iterations); " +
              "ensureSourceFreshBeforeRender currently relies on mtime advancing, so content-only edits leak through stale",
          )
          .that(notifiedIterations)
          .hasSize(iterations)
      }

      test(
        "notify_file_changed forwards fileChanged regardless of mtime so agents can bypass staleness",
      ) {
        // The explicit `notify_file_changed` workaround must keep forwarding.
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() { /* v0 */ }")
        val frozenMtime = System.currentTimeMillis() - 60_000
        assertThat(sourceFile.setLastModified(frozenMtime)).isTrue()

        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val iterations = 5
        repeat(iterations) { i ->
          sourceFile.writeText("@Preview fun Red() { /* v${i + 1} */ }")
          assertThat(sourceFile.setLastModified(frozenMtime)).isTrue()

          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", sourceFile.absolutePath)
              put("kind", "source")
              put("changeType", "modified")
            },
          )

          val fileChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
          assertWithMessage("iteration #${i + 1}: notify_file_changed must always forward")
            .that(fileChanged)
            .isNotNull()
          assertThat(fileChanged!!["path"]?.jsonPrimitive?.contentOrNull)
            .isEqualTo(sourceFile.absolutePath)
          assertThat(fileChanged["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("source")
        }
      }

      // Freshness metrics, polling, and the sampling probe. Tests use `= 0` cadence and trigger
      // workers
      // directly.
      test("freshness metrics buckets every probe outcome and surfaces them via status") {
        // Build a fresh server with the schedulers disabled so only on-demand probes count.
        val freshFactory = FakeDaemonClientFactory()
        val freshSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = freshFactory,
          )
        val freshServer =
          DaemonMcpServer(
            supervisor = freshSupervisor,
            sourcePollIntervalMs = 0,
            samplingIntervalMs = 0,
          )
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val freshSession = freshServer.newSession(input = serverFromClient, output = serverToClient)
        freshSession.start()
        val freshClient = McpTestClient(input = clientFromServer, output = clientToServer)
        try {
          freshClient.initialize()
          val projectDir = tmp.newFolder("metrics-workspace")
          val moduleDir = tmp.newFolder("metrics-workspace", "module")
          val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
          sourceFile.parentFile.mkdirs()
          sourceFile.writeText("@Preview fun Red() { /* v0 */ }")
          val baseMtime = System.currentTimeMillis() - 60_000
          assertThat(sourceFile.setLastModified(baseMtime)).isTrue()

          val ws =
            json
              .parseToJsonElement(
                freshClient
                  .callTool(
                    "register_project",
                    buildJsonObject {
                      put("path", projectDir.absolutePath)
                      put("rootProjectName", "metrics-demo")
                    },
                  )
                  .firstTextContent(),
              )
              .jsonObject["workspaceId"]!!
              .jsonPrimitive
              .content
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)
          val workspaceId = WorkspaceId(ws)
          freshSupervisor.daemonFor(workspaceId, ":module")
          val daemon = freshFactory.daemons.getValue(workspaceId to ":module")
          val previewId = "com.example.Red"
          daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)

          val pngFile = tmp.newFile("metrics-render.png")
          Files.write(pngFile.toPath(), byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))
          daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

          val uri = PreviewUri(workspaceId, ":module", previewId).toUri()

          // First read — discovery seeded the hash + mtime, so the probe sees no change.
          freshClient.request(
            "resources/read",
            buildJsonObject { put("uri", uri) },
            timeoutMs = 10_000,
          )

          // Mtime-advancing edit.
          sourceFile.writeText("@Preview fun Red() { /* v1 */ }")
          assertThat(sourceFile.setLastModified(baseMtime + 5_000)).isTrue()
          freshClient.request(
            "resources/read",
            buildJsonObject { put("uri", uri) },
            timeoutMs = 10_000,
          )

          // Frozen-mtime edit (slow path).
          sourceFile.writeText("@Preview fun Red() { /* v2 */ }")
          assertThat(sourceFile.setLastModified(baseMtime + 5_000)).isTrue()
          freshClient.request(
            "resources/read",
            buildJsonObject { put("uri", uri) },
            timeoutMs = 10_000,
          )

          // No-op read — mtime same, content same.
          freshClient.request(
            "resources/read",
            buildJsonObject { put("uri", uri) },
            timeoutMs = 10_000,
          )

          val status =
            json
              .parseToJsonElement(freshClient.callTool("status").firstTextContent())
              .jsonObject["freshness"]!!
              .jsonObject
          val probes = status["probes"]!!.jsonObject
          assertThat(probes["total"]?.jsonPrimitive?.content?.toLong()).isEqualTo(4L)
          assertThat(probes["changedByMtime"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
          assertThat(probes["changedByHash"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
          assertThat(probes["unchangedByHash"]?.jsonPrimitive?.content?.toLong()).isEqualTo(2L)
          assertThat(probes["firstSighting"]?.jsonPrimitive?.content?.toLong()).isEqualTo(0L)
        } finally {
          runCatching { freshClient.close() }
          runCatching { freshSession.close() }
          runCatching { freshServer.shutdown() }
          runCatching { freshSupervisor.shutdown() }
        }
      }

      test(
        "background poller forwards fileChanged when a frozen-mtime edit lands between renders",
      ) {
        val freshFactory = FakeDaemonClientFactory()
        val freshSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = freshFactory,
          )
        val freshServer =
          DaemonMcpServer(
            supervisor = freshSupervisor,
            sourcePollIntervalMs = 0,
            samplingIntervalMs = 0,
          )
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val freshSession = freshServer.newSession(input = serverFromClient, output = serverToClient)
        freshSession.start()
        val freshClient = McpTestClient(input = clientFromServer, output = clientToServer)
        try {
          freshClient.initialize()
          val projectDir = tmp.newFolder("poll-workspace")
          val moduleDir = tmp.newFolder("poll-workspace", "module")
          val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
          sourceFile.parentFile.mkdirs()
          sourceFile.writeText("@Preview fun Red() { /* v0 */ }")
          val baseMtime = System.currentTimeMillis() - 60_000
          assertThat(sourceFile.setLastModified(baseMtime)).isTrue()

          val ws =
            json
              .parseToJsonElement(
                freshClient
                  .callTool(
                    "register_project",
                    buildJsonObject {
                      put("path", projectDir.absolutePath)
                      put("rootProjectName", "poll-demo")
                    },
                  )
                  .firstTextContent(),
              )
              .jsonObject["workspaceId"]!!
              .jsonPrimitive
              .content
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)
          val workspaceId = WorkspaceId(ws)
          freshSupervisor.daemonFor(workspaceId, ":module")
          val daemon = freshFactory.daemons.getValue(workspaceId to ":module")
          val previewId = "com.example.Red"
          daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)

          // Edit content but freeze mtime — exactly the case the on-demand path would miss without
          // the hash fallback. The poller should nevertheless observe it.
          sourceFile.writeText("@Preview fun Red() { /* v1 */ }")
          assertThat(sourceFile.setLastModified(baseMtime)).isTrue()

          // Drain anything left over from setup.
          while (daemon.fileChanges.poll(0, TimeUnit.MILLISECONDS) != null) {}

          freshServer.runSourceFreshnessPoll()

          val fileChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
          assertWithMessage("polling cycle should detect the frozen-mtime content edit")
            .that(fileChanged)
            .isNotNull()
          assertThat(fileChanged!!["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("source")

          val status =
            json
              .parseToJsonElement(freshClient.callTool("status").firstTextContent())
              .jsonObject["freshness"]!!
              .jsonObject
          val polling = status["polling"]!!.jsonObject
          assertThat(polling["cycles"]?.jsonPrimitive?.content?.toLong()).isAtLeast(1L)
          assertThat(polling["previewsScanned"]?.jsonPrimitive?.content?.toLong()).isAtLeast(1L)
          assertThat(polling["changesDetected"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
        } finally {
          runCatching { freshClient.close() }
          runCatching { freshSession.close() }
          runCatching { freshServer.shutdown() }
          runCatching { freshSupervisor.shutdown() }
        }
      }

      test("random-sampling probe classifies unchanged vs changed renders") {
        val freshFactory = FakeDaemonClientFactory()
        val freshSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = freshFactory,
          )
        val freshServer =
          DaemonMcpServer(
            supervisor = freshSupervisor,
            sourcePollIntervalMs = 0,
            samplingIntervalMs = 0,
          )
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val freshSession = freshServer.newSession(input = serverFromClient, output = serverToClient)
        freshSession.start()
        val freshClient = McpTestClient(input = clientFromServer, output = clientToServer)
        try {
          freshClient.initialize()
          val projectDir = tmp.newFolder("sampling-workspace")
          tmp.newFolder("sampling-workspace", "module")
          val ws =
            json
              .parseToJsonElement(
                freshClient
                  .callTool(
                    "register_project",
                    buildJsonObject {
                      put("path", projectDir.absolutePath)
                      put("rootProjectName", "sampling-demo")
                    },
                  )
                  .firstTextContent(),
              )
              .jsonObject["workspaceId"]!!
              .jsonPrimitive
              .content
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)
          val workspaceId = WorkspaceId(ws)
          freshSupervisor.daemonFor(workspaceId, ":module")
          val daemon = freshFactory.daemons.getValue(workspaceId to ":module")
          val previewId = "com.example.Red"
          daemon.emitDiscovery(previewId)
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)

          val pngFile = tmp.newFile("sampling-render.png")
          Files.write(pngFile.toPath(), byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))
          daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

          // Probe 1 — daemon reports `unchanged: true` (deterministic preview).
          daemon.autoRenderUnchanged = { _ -> true }
          freshServer.runRandomSamplingProbe()
          assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
            .isEqualTo(listOf(previewId))

          // Probe 2 — daemon reports `unchanged: false` (preview drifted with no source change).
          daemon.autoRenderUnchanged = { _ -> false }
          freshServer.runRandomSamplingProbe()
          assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
            .isEqualTo(listOf(previewId))

          // Give the renderFinished notifications time to round-trip on the daemon's reader thread.
          val deadline = System.currentTimeMillis() + 2_000
          while (System.currentTimeMillis() < deadline) {
            val statusPayload =
              json
                .parseToJsonElement(freshClient.callTool("status").firstTextContent())
                .jsonObject["freshness"]!!
                .jsonObject["sampling"]!!
                .jsonObject
            val det = statusPayload["deterministic"]?.jsonPrimitive?.content?.toLong() ?: 0L
            val nondet = statusPayload["nondeterministic"]?.jsonPrimitive?.content?.toLong() ?: 0L
            if (det >= 1L && nondet >= 1L) break
            Thread.sleep(50)
          }

          val sampling =
            json
              .parseToJsonElement(freshClient.callTool("status").firstTextContent())
              .jsonObject["freshness"]!!
              .jsonObject["sampling"]!!
              .jsonObject
          assertThat(sampling["probes"]?.jsonPrimitive?.content?.toLong()).isEqualTo(2L)
          assertThat(sampling["deterministic"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
          assertThat(sampling["nondeterministic"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
          val recent =
            sampling["recentNondeterministicUris"]!!.jsonArray.mapNotNull {
              it.jsonObject["uri"]?.jsonPrimitive?.contentOrNull
            }
          assertThat(recent).contains(PreviewUri(workspaceId, ":module", previewId).toUri())
        } finally {
          runCatching { freshClient.close() }
          runCatching { freshSession.close() }
          runCatching { freshServer.shutdown() }
          runCatching { freshSupervisor.shutdown() }
        }
      }

      test(
        "manifest poller imports new previews when composePreviewDiscover rewrites previews-json",
      ) {
        // A `composePreviewDiscover` re-run rewrites `previews.json` with new ids; the server must
        // pick
        // them up without a daemon restart.
        val freshFactory = FakeDaemonClientFactory()
        val freshSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = freshFactory,
          )
        val freshServer =
          DaemonMcpServer(
            supervisor = freshSupervisor,
            sourcePollIntervalMs = 0,
            samplingIntervalMs = 0,
          )
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val freshSession = freshServer.newSession(input = serverFromClient, output = serverToClient)
        freshSession.start()
        val freshClient = McpTestClient(input = clientFromServer, output = clientToServer)
        try {
          freshClient.initialize()
          val projectDir = tmp.newFolder("manifest-workspace")
          tmp.newFolder("manifest-workspace", "module")
          val manifestFile = tmp.newFile("manifest-workspace.previews.json")
          // Boot manifest — one entry. The supervisor's `synthesiseInitialDiscovery` reads it on
          // initialize, so the catalog already contains `Initial`.
          manifestFile.writeText(
            """{"previews":[{"id":"com.example.Initial","className":"com.example","functionName":"Initial","displayName":"Initial"}]}""",
          )
          val initialMtime = System.currentTimeMillis() - 60_000
          assertThat(manifestFile.setLastModified(initialMtime)).isTrue()

          freshFactory.daemonConfigurer = { fake ->
            fake.advertisedManifestPath = manifestFile.absolutePath
          }

          val ws =
            json
              .parseToJsonElement(
                freshClient
                  .callTool(
                    "register_project",
                    buildJsonObject {
                      put("path", projectDir.absolutePath)
                      put("rootProjectName", "manifest-demo")
                    },
                  )
                  .firstTextContent(),
              )
              .jsonObject["workspaceId"]!!
              .jsonPrimitive
              .content
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)
          val workspaceId = WorkspaceId(ws)
          freshSupervisor.daemonFor(workspaceId, ":module")

          // The synthesiseInitialDiscovery fan-out triggers a list_changed; drain it.
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)

          // Sanity: the boot id is in the catalog via `resources/list`.
          val listBefore =
            json
              .decodeFromJsonElement(
                io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
                freshClient.request("resources/list"),
              )
              .resources
              .map { it.uri }
          assertThat(listBefore.any { it.contains("com.example.Initial") }).isTrue()

          // Gradle's `composePreviewDiscover` re-runs and rewrites the manifest with a new id. The
          // new
          // entry carries keys newer compose-preview releases write (`widget`, `overloads`,
          // `deprecated`); the reload reads them as JSON objects, so unknown keys must not drop it.
          manifestFile.writeText(
            """
            {"previews":[
              {"id":"com.example.Initial","className":"com.example","functionName":"Initial","displayName":"Initial"},
              {"id":"com.example.WeatherForecast_Light","className":"com.example","functionName":"WeatherForecast","displayName":"WeatherForecast_Light","deprecated":false,"overloads":[],"widget":{"kind":"glance"}}
            ]}
            """
              .trimIndent(),
          )
          assertThat(manifestFile.setLastModified(initialMtime + 5_000)).isTrue()

          // Drive the poll explicitly (the scheduler is disabled).
          freshServer.runSourceFreshnessPoll()

          // The new id should now be visible to MCP clients without a restart.
          freshClient.expectNotification("notifications/resources/list_changed", 2_000)
          val listAfter =
            json
              .decodeFromJsonElement(
                io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult.serializer(),
                freshClient.request("resources/list"),
              )
              .resources
              .map { it.uri }
          assertThat(listAfter.any { it.contains("com.example.WeatherForecast_Light") }).isTrue()
          assertThat(listAfter.any { it.contains("com.example.Initial") }).isTrue()

          // And the manifest counters should reflect the reread + the diff.
          val manifest =
            json
              .parseToJsonElement(freshClient.callTool("status").firstTextContent())
              .jsonObject["freshness"]!!
              .jsonObject["manifest"]!!
              .jsonObject
          assertThat(manifest["rereads"]?.jsonPrimitive?.content?.toLong()).isAtLeast(1L)
          assertThat(manifest["previewsAdded"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
          assertThat(manifest["previewsRemoved"]?.jsonPrimitive?.content?.toLong()).isEqualTo(0L)

          // Idempotency: a second poll with no manifest change does not re-fire.
          freshServer.runSourceFreshnessPoll()
          val manifestAfter =
            json
              .parseToJsonElement(freshClient.callTool("status").firstTextContent())
              .jsonObject["freshness"]!!
              .jsonObject["manifest"]!!
              .jsonObject
          assertThat(manifestAfter["rereads"]?.jsonPrimitive?.content?.toLong()).isEqualTo(1L)
        } finally {
          runCatching { freshClient.close() }
          runCatching { freshSession.close() }
          runCatching { freshServer.shutdown() }
          runCatching { freshSupervisor.shutdown() }
        }
      }

      // Data product tools.
      test("list_data_products surfaces kinds advertised by each daemon's initialize") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/atf",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
        }
        warmDaemonFor(workspaceId, ":module")

        val resp = client.callTool("list_data_products", buildJsonObject {})
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        val daemons = payload["daemons"]!!.jsonArray
        assertThat(daemons).hasSize(1)
        val entry = daemons.single().jsonObject
        assertThat(entry["workspaceId"]?.jsonPrimitive?.contentOrNull).isEqualTo(workspaceId.value)
        assertThat(entry["module"]?.jsonPrimitive?.contentOrNull).isEqualTo(":module")
        val kinds = entry["kinds"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }
        assertThat(kinds).containsExactly("a11y/hierarchy", "a11y/atf")
      }

      test("get_preview_data forwards data slash fetch and returns the payload") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          daemon.dataFetchHandler = { previewId, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 1,
              payload =
                buildJsonObject {
                  putJsonArray("nodes") {
                    add(
                      buildJsonObject {
                        put("label", "Hello $previewId")
                        put("role", "Button")
                      },
                    )
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
          )
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(payload["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("a11y/hierarchy")
        assertThat(payload["schemaVersion"]?.jsonPrimitive?.contentOrNull).isEqualTo("1")
        val nodes = payload["payload"]!!.jsonObject["nodes"]!!.jsonArray
        assertThat(nodes.single().jsonObject["label"]!!.jsonPrimitive.content)
          .isEqualTo("Hello $previewId")
      }

      test("diff_semantics reports a text change on the same ref between two previews") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        // A two-node tree: root + a testTag'd child whose text differs between the base and head
        // previews. The differ should match by the stable ref and report a single `text` field
        // change.
        fun semanticsPayload(childText: String) = buildJsonObject {
          putJsonObject("root") {
            put("nodeId", "1")
            put("boundsInRoot", "0,0,64,64")
            putJsonArray("children") {
              add(
                buildJsonObject {
                  put("nodeId", "2")
                  put("boundsInRoot", "0,0,20,20")
                  put("testTag", "label")
                  put("text", childText)
                },
              )
            }
          }
        }
        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "compose/semantics",
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          daemon.dataFetchHandler = { previewId, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload = semanticsPayload(if (previewId.endsWith("Head")) "Goodbye" else "Hello"),
            )
          }
        }
        warmDaemonFor(workspaceId, ":module")

        val baseUri = PreviewUri(workspaceId, ":module", "com.example.Base").toUri()
        val headUri = PreviewUri(workspaceId, ":module", "com.example.Head").toUri()
        val resp =
          client.callTool(
            "diff_semantics",
            buildJsonObject {
              put("baseUri", baseUri)
              put("headUri", headUri)
            },
          )
        val parsed = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(parsed["schema"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("compose-semantics-diff/v1")
        assertThat(parsed["baseUri"]?.jsonPrimitive?.contentOrNull).isEqualTo(baseUri)
        assertThat(parsed["headUri"]?.jsonPrimitive?.contentOrNull).isEqualTo(headUri)
        assertThat(parsed["summary"]?.jsonPrimitive?.contentOrNull).contains("changed")
        val changed = parsed["delta"]!!.jsonObject["changed"]!!.jsonArray
        val change = changed.single().jsonObject
        assertThat(change["ref"]?.jsonPrimitive?.contentOrNull).isEqualTo("r/tag:label")
        val fieldChange = change["changes"]!!.jsonArray.single().jsonObject
        assertThat(fieldChange["field"]?.jsonPrimitive?.contentOrNull).isEqualTo("text")
        assertThat(fieldChange["from"]?.jsonPrimitive?.contentOrNull).isEqualTo("Hello")
        assertThat(fieldChange["to"]?.jsonPrimitive?.contentOrNull).isEqualTo("Goodbye")
      }

      test("diff_semantics renders each replay URI override before fetching its semantics") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val previewId = "com.example.Responsive"
        val pngFile = tmp.newFile("semantic-overrides.png")
        Files.write(pngFile.toPath(), byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = ComposeSemanticsProduct.KIND,
                schemaVersion = 2,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          daemon.advertisedSupportedOverrides = listOf("widthPx")
          daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }
          daemon.dataFetchHandler = { _, kind, _, _ ->
            val renderedWidth = daemon.renderOverrides.lastOrNull()?.widthPx
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 2,
              payload =
                buildJsonObject {
                  putJsonObject("root") {
                    put("nodeId", "1")
                    put("boundsInRoot", "0,0,64,64")
                    putJsonArray("children") {
                      add(
                        buildJsonObject {
                          put("nodeId", "2")
                          put("boundsInRoot", "0,0,20,20")
                          put("testTag", "width")
                          put("text", renderedWidth.toString())
                        },
                      )
                    }
                  }
                },
            )
          }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")

        fun replayUri(width: Int) =
          PreviewUri(
              workspaceId,
              ":module",
              previewId,
              overridesJson = buildJsonObject { put("widthPx", width) }.toString(),
            )
            .toUri()

        val response =
          client.callTool(
            "diff_semantics",
            buildJsonObject {
              put("baseUri", replayUri(320))
              put("headUri", replayUri(640))
            },
            timeoutMs = 10_000,
          )

        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf(previewId))
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf(previewId))
        assertThat(daemon.renderOverrides.map { it?.widthPx }).containsExactly(320, 640).inOrder()
        val parsed = json.parseToJsonElement(response.firstTextContent()).jsonObject
        val changed = parsed["delta"]!!.jsonObject["changed"]!!.jsonArray.single().jsonObject
        val fieldChange = changed["changes"]!!.jsonArray.single().jsonObject
        assertThat(fieldChange["field"]?.jsonPrimitive?.contentOrNull).isEqualTo("text")
        assertThat(fieldChange["from"]?.jsonPrimitive?.contentOrNull).isEqualTo("320")
        assertThat(fieldChange["to"]?.jsonPrimitive?.contentOrNull).isEqualTo("640")
      }

      test("get_preview_data surfaces DataProductUnknown when kind is not advertised") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        // Default daemon advertises nothing — every fetch returns DataProductUnknown.
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
          )
        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent()).contains("DataProductUnknown")
      }

      test("subscribe_preview_data and unsubscribe_preview_data forward to the daemon") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        val subResp =
          client.callTool(
            "subscribe_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
          )
        assertThat(subResp.firstTextContent()).contains("subscribe_preview_data: ok")
        val sub = daemon.dataSubscribes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(sub).isEqualTo("com.example.Red" to "a11y/hierarchy")

        val unsubResp =
          client.callTool(
            "unsubscribe_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
          )
        assertThat(unsubResp.firstTextContent()).contains("unsubscribe_preview_data: ok")
        val unsub = daemon.dataUnsubscribes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(unsub).isEqualTo("com.example.Red" to "a11y/hierarchy")
      }

      test("get_preview_data auto-renders on DataProductNotAvailable and retries") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        val previewId = "com.example.Red"
        val pngFile = tmp.newFile("auto-render.png")
        Files.write(pngFile.toPath(), byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))
        val fetchAttempts = java.util.concurrent.atomic.AtomicInteger(0)

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          // First fetch is NotAvailable, then Ok; the auto-render in between completes
          // `awaitNextRender`.
          daemon.dataFetchHandler = { _, kind, _, _ ->
            if (fetchAttempts.incrementAndGet() == 1) FakeDaemon.DataFetchOutcome.NotAvailable
            else
              FakeDaemon.DataFetchOutcome.Ok(
                kind = kind,
                schemaVersion = 1,
                payload = buildJsonObject { put("nodes", JsonPrimitive("auto-rendered")) },
              )
          }
          // Wire renderNow → renderFinished so awaitNextRender unblocks promptly.
          daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
            timeoutMs = 10_000,
          )
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(payload["payload"]?.jsonObject?.get("nodes")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("auto-rendered")
        assertThat(fetchAttempts.get()).isEqualTo(2)
        // Exactly one auto-render renderNow.
        val renderRequest = daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(renderRequest).isEqualTo(listOf(previewId))
      }

      test("get_preview_data with overrides renders at them and fetches with overrides and force") {
        // #96: ATF findings for a fontScale 1.5 cell must come from a fontScale 1.5 render.
        val fetches = java.util.concurrent.CopyOnWriteArrayList<JsonObject?>()
        val (daemon, workspaceId) = atfDaemon(fetches)
        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()

        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/atf")
              putJsonObject("overrides") { put("fontScale", 1.5) }
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.raw["isError"]?.jsonPrimitive?.contentOrNull).isNotEqualTo("true")
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf("com.example.Red"))
        assertThat(daemon.renderOverrides.last()?.fontScale).isEqualTo(1.5f)
        val params = fetches.single()!!
        assertThat(params["overrides"]!!.jsonObject["fontScale"]!!.jsonPrimitive.content.toFloat())
          .isEqualTo(1.5f)
        assertThat(params["force"]!!.jsonPrimitive.content).isEqualTo("true")

        // The latest render is already at these overrides: no second render.
        client.callTool(
          "get_preview_data",
          buildJsonObject {
            put("uri", uri)
            put("kind", "a11y/atf")
            putJsonObject("overrides") { put("fontScale", 1.5) }
          },
          timeoutMs = 10_000,
        )
        assertThat(daemon.renderRequests.poll(300, TimeUnit.MILLISECONDS)).isNull()
        assertThat(fetches).hasSize(2)

        // Without overrides after that, the defaults render again rather than reading the 1.5
        // render.
        client.callTool(
          "get_preview_data",
          buildJsonObject {
            put("uri", uri)
            put("kind", "a11y/atf")
          },
          timeoutMs = 10_000,
        )
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf("com.example.Red"))
        assertThat(daemon.renderOverrides.last()).isNull()
        assertThat(fetches.last()).isNull()
      }

      test(
        "concurrent get_preview_data calls at different overrides each get their own render's data",
      ) {
        // #100 review: for a kind read off the latest render, another configuration's render
        // landing
        // between this call's render and its fetch handed it the other configuration's findings.
        val fetches = java.util.concurrent.CopyOnWriteArrayList<JsonObject?>()
        lateinit var daemonRef: FakeDaemon
        val (daemon, workspaceId) =
          atfDaemon(fetches) { "fontScale=${daemonRef.renderOverrides.lastOrNull()?.fontScale}" }
        daemonRef = daemon
        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        // Two sessions (an MCP session runs its own tool calls one at a time).
        val (c2s, sfc) = pipedPair()
        val (s2c, cfs) = pipedPair()
        val otherSession = server.newSession(input = sfc, output = s2c).also { it.start() }
        val otherClient = McpTestClient(input = cfs, output = c2s)
        otherClient.initialize()
        fun findings(via: McpTestClient, scale: Double): String =
          json
            .parseToJsonElement(
              via
                .callTool(
                  "get_preview_data",
                  buildJsonObject {
                    put("uri", uri)
                    put("kind", "a11y/atf")
                    putJsonObject("overrides") { put("fontScale", scale) }
                  },
                  timeoutMs = 20_000,
                )
                .firstTextContent(),
            )
            .jsonObject["payload"]!!
            .jsonObject["findings"]!!
            .jsonPrimitive
            .content

        // Hold the first (1.5) render open until the 2.0 call has had time to queue behind it, then
        // finish it: without the per-preview lock the 2.0 render is dispatched, and lands, before
        // the
        // 1.5 call fetches.
        val autoRender = daemon.autoRenderPngPath
        daemon.autoRenderPngPath = null
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
          val scaled = pool.submit<String> { findings(client, 1.5) }
          assertThat(daemon.renderRequests.poll(5_000, TimeUnit.MILLISECONDS))
            .isEqualTo(listOf("com.example.Red"))
          val larger = pool.submit<String> { findings(otherClient, 2.0) }
          Thread.sleep(500)
          daemon.autoRenderPngPath = autoRender
          daemon.emitRenderFinished("com.example.Red", autoRender!!("com.example.Red")!!)
          assertThat(scaled.get(20, TimeUnit.SECONDS)).isEqualTo("fontScale=1.5")
          assertThat(larger.get(20, TimeUnit.SECONDS)).isEqualTo("fontScale=2.0")
        } finally {
          pool.shutdownNow()
          runCatching { otherClient.close() }
          runCatching { otherSession.close() }
        }
      }

      test("get_preview_data folds an overrides-bearing resource_link uri") {
        val fetches = java.util.concurrent.CopyOnWriteArrayList<JsonObject?>()
        val (daemon, workspaceId) = atfDaemon(fetches)
        val uri =
          PreviewUri(
              workspaceId,
              ":module",
              "com.example.Red",
              overridesJson = buildJsonObject { put("uiMode", "dark") }.toString(),
            )
            .toUri()

        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/atf")
            },
            timeoutMs = 10_000,
          )
        assertThat(resp.raw["isError"]?.jsonPrimitive?.contentOrNull).isNotEqualTo("true")
        assertThat(daemon.renderOverrides.last()?.uiMode)
          .isEqualTo(ee.schimke.composeai.daemon.protocol.UiMode.DARK)
        assertThat(fetches.single()!!["overrides"]!!.jsonObject["uiMode"]!!.jsonPrimitive.content)
          .isEqualTo("dark")
      }

      test("get_preview_data never serves another configuration's cached attachment") {
        val fetches = java.util.concurrent.CopyOnWriteArrayList<JsonObject?>()
        val (daemon, workspaceId) = atfDaemon(fetches)
        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", uri) })
        val renderedPng = tmp.newFile("default-render.png").apply { writeBytes(byteArrayOf(1)) }
        daemon.emitRenderFinishedWithDataProducts(
          "com.example.Red",
          renderedPng.absolutePath,
          listOf(
            buildJsonObject {
              put("kind", "a11y/atf")
              put("schemaVersion", 1)
              putJsonObject("payload") { put("findings", "default-config") }
            },
          ),
        )
        client.expectNotification("notifications/resources/updated", 2_000)

        fun findings(overrides: JsonObject?): JsonObject =
          json
            .parseToJsonElement(
              client
                .callTool(
                  "get_preview_data",
                  buildJsonObject {
                    put("uri", uri)
                    put("kind", "a11y/atf")
                    overrides?.let { put("overrides", it) }
                  },
                  timeoutMs = 10_000,
                )
                .firstTextContent(),
            )
            .jsonObject

        val scaled = findings(buildJsonObject { put("fontScale", 1.5) })
        assertThat(scaled["cached"]).isNull()
        assertThat(scaled["payload"]!!.jsonObject["findings"]!!.jsonPrimitive.content)
          .isEqualTo("fetched")
        assertThat(fetches).hasSize(1)
        // That fetch rendered at fontScale 1.5, so the default attachment is gone; render the
        // default
        // configuration again with its attachment.
        daemon.emitRenderFinishedWithDataProducts(
          "com.example.Red",
          renderedPng.absolutePath,
          listOf(
            buildJsonObject {
              put("kind", "a11y/atf")
              put("schemaVersion", 1)
              putJsonObject("payload") { put("findings", "default-config") }
            },
          ),
        )
        client.expectNotification("notifications/resources/updated", 2_000)
        // fontScale 1.0 is the preview's own: the same configuration as no overrides at all.
        val unscaled = findings(buildJsonObject { put("fontScale", 1.0) })
        assertThat(unscaled["cached"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(unscaled["payload"]!!.jsonObject["findings"]!!.jsonPrimitive.content)
          .isEqualTo("default-config")
        assertThat(fetches).hasSize(1)
      }

      test("get_preview_data does not auto-render on DataProductUnknown") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/hierarchy")
            },
          )
        assertThat(resp.isError()).isTrue()
        assertThat(resp.firstTextContent()).contains("DataProductUnknown")
        // No render was queued — auto-render is reserved for NotAvailable.
        assertThat(daemon.renderRequests.poll(500, TimeUnit.MILLISECONDS)).isNull()
      }

      test("subscribe_preview_data refcounts across two sessions and only forwards on first ref") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        val args = buildJsonObject {
          put("uri", uri)
          put("kind", "a11y/hierarchy")
        }

        // Session A subscribes — first ref, forwards data/subscribe to daemon.
        client.callTool("subscribe_preview_data", args)
        val subA = daemon.dataSubscribes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(subA).isEqualTo("com.example.Red" to "a11y/hierarchy")

        // Session B opens, also subscribes — refcount goes to 2, no new wire call.
        val (cToS2, sFromC2) = pipedPair()
        val (sToC2, cFromS2) = pipedPair()
        val session2 = server.newSession(input = sFromC2, output = sToC2).also { it.start() }
        val client2 = McpTestClient(input = cFromS2, output = cToS2)
        try {
          client2.initialize()
          client2.callTool("subscribe_preview_data", args)
          // The fake's queue must stay quiet — no second daemon-side subscribe.
          val subB = daemon.dataSubscribes.poll(500, TimeUnit.MILLISECONDS)
          assertThat(subB).isNull()

          // Session A unsubscribes — refcount drops to 1, still no wire unsubscribe.
          client.callTool("unsubscribe_preview_data", args)
          val unsubA = daemon.dataUnsubscribes.poll(500, TimeUnit.MILLISECONDS)
          assertThat(unsubA).isNull()

          // Session B unsubscribes — last ref, daemon gets the data/unsubscribe.
          client2.callTool("unsubscribe_preview_data", args)
          val unsubB = daemon.dataUnsubscribes.poll(2_000, TimeUnit.MILLISECONDS)
          assertThat(unsubB).isEqualTo("com.example.Red" to "a11y/hierarchy")
        } finally {
          runCatching { client2.close() }
          runCatching { session2.close() }
        }
      }

      test("session disconnect releases data subscriptions and forwards data slash unsubscribe") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/hierarchy",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
        }
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery("com.example.Red")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // Open a second session, subscribe, then disconnect it without unsubscribing. The
        // supervisor's
        // onClose path must drop the daemon-side subscription so the daemon doesn't leak it.
        val (cToS2, sFromC2) = pipedPair()
        val (sToC2, cFromS2) = pipedPair()
        val session2 = server.newSession(input = sFromC2, output = sToC2).also { it.start() }
        val client2 = McpTestClient(input = cFromS2, output = cToS2)
        client2.initialize()

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        client2.callTool(
          "subscribe_preview_data",
          buildJsonObject {
            put("uri", uri)
            put("kind", "a11y/hierarchy")
          },
        )
        val sub = daemon.dataSubscribes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(sub).isEqualTo("com.example.Red" to "a11y/hierarchy")

        // Closing the client simulates the agent going away: EOF fires onClose, which forwards
        // data/unsubscribe asynchronously; poll for it.
        client2.close()

        val unsub = daemon.dataUnsubscribes.poll(2_000, TimeUnit.MILLISECONDS)
        assertThat(unsub).isEqualTo("com.example.Red" to "a11y/hierarchy")
        runCatching { session2.close() }
      }

      test("get_preview_data hits cache from renderFinished attachments without round-tripping") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/atf",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          // dataFetch fails loudly, so a broken cache short-circuit fails the payload assertion.
          daemon.dataFetchHandler = { _, _, _, _ ->
            FakeDaemon.DataFetchOutcome.FetchFailed("cache-miss-must-not-happen")
          }
        }
        val previewId = "com.example.Red"
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // Subscribe so the resources/updated notification is our sync point: the supervisor
        // finished
        // processing the renderFinished (including caching attachments) before we move on.
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", uri) })

        // Daemon ships an attached payload on a renderFinished — simulating the post-subscribe
        // attach-on-render path. The supervisor caches it.
        val renderedPng =
          tmp.newFile("attached-data-render.png").apply { writeBytes(byteArrayOf(1)) }
        daemon.emitRenderFinishedWithDataProducts(
          previewId,
          renderedPng.absolutePath,
          listOf(
            buildJsonObject {
              put("kind", "a11y/atf")
              put("schemaVersion", 1)
              putJsonObject("payload") {
                putJsonArray("findings") { add(JsonPrimitive("missing-content-description")) }
              }
            },
          ),
        )
        client.expectNotification("notifications/resources/updated", 2_000)

        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/atf")
            },
          )
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        assertThat(payload["cached"]?.jsonPrimitive?.contentOrNull).isEqualTo("true")
        assertThat(payload["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("a11y/atf")
        val findings = payload["payload"]?.jsonObject?.get("findings")?.jsonArray
        assertThat(findings?.single()?.jsonPrimitive?.content)
          .isEqualTo("missing-content-description")
      }

      test("cache evicts stale kinds when next renderFinished omits them") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "a11y/atf",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          // After the cache evicts, dataFetch is the fallback path — return a distinguishable Ok so
          // we can assert that the second call went through the wire (not the cache).
          daemon.dataFetchHandler = { _, kind, _, _ ->
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 1,
              payload = buildJsonObject { put("source", "wire") },
            )
          }
        }
        val previewId = "com.example.Red"
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        // Subscribe so each renderFinished produces `resources/updated`, our sync point that the
        // cache
        // was updated.
        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", uri) })

        // First render: a11y/atf is attached. Cache is warm.
        val firstPng = tmp.newFile("cache-first-render.png").apply { writeBytes(byteArrayOf(1)) }
        daemon.emitRenderFinishedWithDataProducts(
          previewId,
          firstPng.absolutePath,
          listOf(
            buildJsonObject {
              put("kind", "a11y/atf")
              put("schemaVersion", 1)
              putJsonObject("payload") { put("source", "cache") }
            },
          ),
        )
        client.expectNotification("notifications/resources/updated", 2_000)

        // Second render: NO data products attached (e.g. session unsubscribed in between). Cache
        // for
        // a11y/atf must be evicted so a follow-up get_preview_data falls through to the wire.
        val secondPng = tmp.newFile("cache-second-render.png").apply { writeBytes(byteArrayOf(2)) }
        daemon.emitRenderFinishedWithDataProducts(
          previewId,
          secondPng.absolutePath,
          attachments = emptyList(),
        )
        client.expectNotification("notifications/resources/updated", 2_000)

        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "a11y/atf")
            },
          )
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        // No `cached: true` field on a wire-served payload.
        assertThat(payload["cached"]?.jsonPrimitive?.contentOrNull).isNull()
        assertThat(payload["payload"]?.jsonObject?.get("source")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("wire")
      }

      test("cache miss when caller passes per-kind params skips the cache") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")

        factory.daemonConfigurer = { daemon ->
          daemon.advertisedDataProducts =
            listOf(
              ee.schimke.composeai.daemon.protocol.DataProductCapability(
                kind = "layout/inspector",
                schemaVersion = 1,
                transport = ee.schimke.composeai.daemon.protocol.DataProductTransport.INLINE,
                attachable = true,
                fetchable = true,
                requiresRerender = false,
              ),
            )
          daemon.dataFetchHandler = { _, kind, perKindParams, _ ->
            // The wire call must receive the params verbatim — that's how kinds with sub-views
            // (e.g.
            // layout/inspector filtered by nodeId) work.
            val nodeId = perKindParams?.get("nodeId")?.jsonPrimitive?.contentOrNull ?: "?"
            FakeDaemon.DataFetchOutcome.Ok(
              kind = kind,
              schemaVersion = 1,
              payload = buildJsonObject { put("nodeId", nodeId) },
            )
          }
        }
        val previewId = "com.example.Red"
        val daemon = warmDaemonFor(workspaceId, ":module")
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", uri) })

        // Warm the cache with the no-params variant.
        val renderedPng =
          tmp.newFile("per-kind-cache-render.png").apply { writeBytes(byteArrayOf(1)) }
        daemon.emitRenderFinishedWithDataProducts(
          previewId,
          renderedPng.absolutePath,
          listOf(
            buildJsonObject {
              put("kind", "layout/inspector")
              put("schemaVersion", 1)
              putJsonObject("payload") { put("nodeId", "root") }
            },
          ),
        )
        client.expectNotification("notifications/resources/updated", 2_000)

        val resp =
          client.callTool(
            "get_preview_data",
            buildJsonObject {
              put("uri", uri)
              put("kind", "layout/inspector")
              putJsonObject("params") { put("nodeId", "node-42") }
            },
          )
        val payload = json.parseToJsonElement(resp.firstTextContent()).jsonObject
        // params present → skip cache → wire call → response carries the param-filtered nodeId, not
        // the cached "root".
        assertThat(payload["cached"]?.jsonPrimitive?.contentOrNull).isNull()
        assertThat(payload["payload"]?.jsonObject?.get("nodeId")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("node-42")
      }

      test("globalAttachDataProducts forwards through initialize to the daemon") {
        // Build a separate supervisor + server with the global attach list set, so we can assert
        // the
        // exact parameters reach the daemon's initialize handler.
        val factoryLocal = FakeDaemonClientFactory()
        val capturedParams = java.util.concurrent.LinkedBlockingQueue<JsonObject>(/* capacity */ 4)
        factoryLocal.daemonConfigurer = { daemon ->
          daemon.onInitializeReceived = { params -> capturedParams.offer(params) }
        }
        val supervisorLocal =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = factoryLocal,
            globalAttachDataProducts = listOf("a11y/atf", "layout/inspector"),
          )
        try {
          val projectDir = tmp.newFolder("workspace-attach")
          tmp.newFolder("workspace-attach", "module")
          val project = supervisorLocal.registerProject(projectDir, "demo-attach")
          // Trigger spawn — this sends initialize with attachDataProducts under options.
          supervisorLocal.daemonFor(project.workspaceId, ":module")

          val params = capturedParams.poll(3_000, TimeUnit.MILLISECONDS)
          assertThat(params).isNotNull()
          val attached = params!!["options"]?.jsonObject?.get("attachDataProducts")?.jsonArray
          assertThat(attached?.map { it.jsonPrimitive.content })
            .containsExactly("a11y/atf", "layout/inspector")
            .inOrder()
        } finally {
          runCatching { supervisorLocal.shutdown() }
        }
      }

      test("empty globalAttachDataProducts omits the options field entirely") {
        val factoryLocal = FakeDaemonClientFactory()
        val capturedParams = java.util.concurrent.LinkedBlockingQueue<JsonObject>(/* capacity */ 4)
        factoryLocal.daemonConfigurer = { daemon ->
          daemon.onInitializeReceived = { params -> capturedParams.offer(params) }
        }
        val supervisorLocal =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = factoryLocal,
            // Empty by default: no options object with an empty attachDataProducts array is sent.
          )
        try {
          val projectDir = tmp.newFolder("workspace-no-attach")
          tmp.newFolder("workspace-no-attach", "module")
          val project = supervisorLocal.registerProject(projectDir, "demo-no-attach")
          supervisorLocal.daemonFor(project.workspaceId, ":module")
          val params = capturedParams.poll(3_000, TimeUnit.MILLISECONDS)
          assertThat(params).isNotNull()
          assertThat(params!!.containsKey("options")).isFalse()
        } finally {
          runCatching { supervisorLocal.shutdown() }
        }
      }

      // `render_preview.force`: the sanctioned escape hatch for stale renders (see #924).
      test("render_preview with force forwards fileChanged source and classpath before renderNow") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourceFile = moduleDir.resolve("src/main/kotlin/com/example/Preview.kt")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("@Preview fun Red() {}")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId, sourceFile = "src/main/kotlin/com/example/Preview.kt")
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("force-render.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("force") { put("reason", "edit to Preview.kt didn't reflect") }
          },
          timeoutMs = 10_000,
        )

        val fileChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
        assertWithMessage("force must forward fileChanged before renderNow")
          .that(fileChanged)
          .isNotNull()
        assertThat(fileChanged!!["kind"]?.jsonPrimitive?.contentOrNull).isEqualTo("classpath")
        assertThat(fileChanged["changeType"]?.jsonPrimitive?.contentOrNull).isEqualTo("modified")
        // Path defaults to the catalogued source file when present.
        assertThat(fileChanged["path"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("src/main/kotlin/com/example/Preview.kt")
        // `classpath` alone never swaps the daemon's user classloader; `source` does.
        val sourceChanged = daemon.fileChanges.poll(2_000, TimeUnit.MILLISECONDS)
        assertWithMessage("force must also forward fileChanged(source) so the classloader rotates")
          .that(sourceChanged?.get("kind")?.jsonPrimitive?.contentOrNull)
          .isEqualTo("source")
        assertThat(sourceChanged!!["path"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("src/main/kotlin/com/example/Preview.kt")

        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .isEqualTo(listOf(previewId))
      }

      test("render_preview rejects force without a non-empty reason") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        warmDaemonFor(workspaceId, ":module")

        val uri = PreviewUri(workspaceId, ":module", "com.example.Red").toUri()
        val missingReason =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("force") {}
            },
          )
        assertThat(missingReason.firstTextContent())
          .contains("'force' requires a non-empty 'reason'")

        val blankReason =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", uri)
              putJsonObject("force") { put("reason", "   ") }
            },
          )
        assertThat(blankReason.firstTextContent()).contains("'force' requires a non-empty 'reason'")
      }

      test("force usage bumps forces metric and surfaces the reason via status") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val previewId = "com.example.Red"
        daemon.emitDiscovery(previewId)
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val pngFile = tmp.newFile("force-metric.png")
        Files.write(pngFile.toPath(), pngBytes)
        daemon.autoRenderPngPath = { id -> if (id == previewId) pngFile.absolutePath else null }

        val uri = PreviewUri(workspaceId, ":module", previewId).toUri()
        client.callTool(
          "render_preview",
          buildJsonObject {
            put("uri", uri)
            putJsonObject("force") { put("reason", "agent reached for rm -rf — caught by linter") }
          },
          timeoutMs = 10_000,
        )

        val statusResp = client.callTool("status", buildJsonObject {})
        val payload = json.parseToJsonElement(statusResp.firstTextContent()).jsonObject
        val forces = payload["freshness"]?.jsonObject?.get("forces")?.jsonObject!!
        assertThat(forces["used"]?.jsonPrimitive?.content).isEqualTo("1")
        val recent = forces["recent"]!!.jsonArray
        assertThat(recent).hasSize(1)
        val first = recent[0].jsonObject
        assertThat(first["uri"]?.jsonPrimitive?.contentOrNull).isEqualTo(uri)
        assertThat(first["reason"]?.jsonPrimitive?.contentOrNull)
          .isEqualTo("agent reached for rm -rf — caught by linter")
      }

      test("preview guideline tools enable a11y before fetching the hierarchy") {
        client.initialize()
        val projectDir = tmp.newFolder("guidelines-a11y")
        // The descriptor's working directory is the project root here, so the module's build dir
        // resolves there rather than at the `:app` layout path — the remapped-projectDir case.
        writeGuidelines(projectDir)
        val workspaceId = registerWorkspace(projectDir, "guidelines")
        serveHierarchy(inactive = true)
        val daemon = warmDaemonFor(workspaceId, ":app")
        daemon.emitDiscovery("com.example.StopPreview")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("guidelines-stop.png")
        writeSolidPng(png, 0xff0000ff.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        val call =
          client.callTool(
            PreviewGuidelinesMcp.PROMPT_TOOL,
            buildJsonObject { putJsonArray("previews") { add("StopPreview") } },
            timeoutMs = 10_000,
          )
        val texts = call.textContents()
        assertThat(daemon.enabledExtensionRequests.poll()).contains("a11y")
        assertThat(texts.first()).contains("stop-node")
        assertThat(texts.none { it.startsWith("Note:") }).isTrue()
      }

      test("preview guideline source comes from the workspace the uri names") {
        client.initialize()
        serveHierarchy(inactive = false)
        val png = tmp.newFile("guidelines-same.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        val ids =
          listOf("one", "two").map { name ->
            val dir = tmp.newFolder("guidelines-$name")
            writeGuidelines(dir)
            val source = dir.resolve("src/main/kotlin/com/example/Same.kt")
            source.parentFile.mkdirs()
            source.writeText("@Preview\n@Composable\nfun Same() { Text(\"from-$name\") }\n")
            val workspaceId = registerWorkspace(dir, "guidelines-$name")
            val daemon = warmDaemonFor(workspaceId, ":app")
            daemon.autoRenderPngPath = { png.absolutePath }
            daemon.emitDiscovery(
              "com.example.Same",
              sourceFile = "src/main/kotlin/com/example/Same.kt",
              bodyLine = 3,
            )
            client.expectNotification("notifications/resources/list_changed", 2_000)
            workspaceId
          }

        val call =
          client.callTool(
            PreviewGuidelinesMcp.PROMPT_TOOL,
            buildJsonObject {
              putJsonArray("previews") {
                add("compose-preview://${ids[1].value}/:app/com.example.Same")
              }
            },
            timeoutMs = 10_000,
          )
        val request = call.textContents().first()
        assertThat(request).contains("from-two")
        assertThat(request).doesNotContain("from-one")
      }

      test("a PreviewParameter preview is listed and rendered once per daemon row") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourcePath = "src/main/kotlin/com/example/Widget.kt"
        moduleDir.resolve(sourcePath).apply { parentFile.mkdirs() }.writeText("@Preview fun W() {}")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val base = "com.example.WidgetKt.WidgetPreview"
        daemon.onPreviewRows = { id ->
          if (id == base) widgetRows(base) else error("unexpected $id")
        }
        daemon.emitDiscovery(
          base,
          sourceFile = sourcePath,
          previewParameterProvider = "com.example.P",
        )
        daemon.emitDiscovery("com.example.Plain", sourceFile = sourcePath)
        repeat(2) { client.expectNotification("notifications/resources/list_changed", 2_000) }

        val baseUri = PreviewUri(workspaceId, ":module", base).toUri()
        val rowUris =
          listOf("${base}_PARAM_0", "${base}_Dark mode").map {
            PreviewUri(workspaceId, ":module", it).toUri()
          }
        // The label-derived row id holds a space: its URI is percent-encoded like any other.
        assertThat(rowUris[1]).endsWith("WidgetPreview_Dark%20mode")

        val listed = listResources().resources.filter { it.uri.startsWith("compose-preview://") }
        assertThat(listed.map { it.uri })
          .containsExactly(
            PreviewUri(workspaceId, ":module", "com.example.Plain").toUri(),
            rowUris[0],
            rowUris[1],
          )
        val darkRow = listed.single { it.uri == rowUris[1] }
        assertThat(darkRow.description).isEqualTo("$base [Dark mode]")
        val darkMeta = darkRow.meta!!["parameterRow"]!!.jsonObject
        assertThat(darkMeta["index"]!!.jsonPrimitive.content).isEqualTo("1")
        assertThat(darkMeta["label"]!!.jsonPrimitive.content).isEqualTo("Dark mode")
        assertThat(darkMeta["baseUri"]!!.jsonPrimitive.content).isEqualTo(baseUri)
        assertThat(darkRow.meta!!["sourceFile"]).isNotNull()

        val found = findPreviews(workspaceId, "module/$sourcePath")
        assertThat(found.map { it["fqn"]!!.jsonPrimitive.content })
          .containsExactly("com.example.Plain", "${base}_PARAM_0", "${base}_Dark mode")
        assertThat(
            found
              .single { it["fqn"]!!.jsonPrimitive.content == "${base}_Dark mode" }["uri"]!!
              .jsonPrimitive
              .content,
          )
          .isEqualTo(rowUris[1])

        // Asked once: the second and third listings read the cache.
        assertThat(daemon.previewRowsRequests.toList()).containsExactly(base)

        val png = tmp.newFile("row.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }
        // By uri, in its percent-encoded spelling: the daemon gets the row id verbatim.
        val byUri =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("uri", rowUris[1])
              put("observe", "hash")
            },
          )
        assertThat(byUri.isError()).isFalse()
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .containsExactly("${base}_Dark mode")
        // By name, the row's function-name suffix.
        val byName =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "WidgetPreview_PARAM_0")
              put("observe", "hash")
            },
          )
        assertThat(byName.isError()).isFalse()
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .containsExactly("${base}_PARAM_0")
        // render_matrix takes a row uri as one of the catalogued previews.
        val matrix =
          client.callTool(
            "render_matrix",
            buildJsonObject {
              put("uri", rowUris[1])
              putJsonObject("axes") { putJsonArray("uiMode") { add(JsonPrimitive("light")) } }
            },
          )
        assertThat(matrix.isError()).isFalse()
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .containsExactly("${base}_Dark mode")

        // Rediscovering the preview forgets its rows; the next listing asks again.
        daemon.emitDiscovery(
          base,
          sourceFile = sourcePath,
          previewParameterProvider = "com.example.P",
        )
        client.expectNotification("notifications/resources/list_changed", 2_000)
        listResources()
        assertThat(daemon.previewRowsRequests.toList()).containsExactly(base, base)
      }

      test("a source edit re-renders watched and subscribed PreviewParameter rows") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val base = "com.example.WidgetKt.WidgetPreview"
        daemon.onPreviewRows = { widgetRows(base) }
        daemon.emitDiscovery(base, previewParameterProvider = "com.example.P")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        // Listing caches the rows; the edit below clears that cache before the refresh is planned.
        listResources()

        // A subscription to one row, and a watch matching only the other.
        val darkUri = PreviewUri(workspaceId, ":module", "${base}_Dark mode").toUri()
        client.request("resources/subscribe", buildJsonObject { put("uri", darkUri) })
        client.callTool(
          "watch",
          buildJsonObject {
            put("workspaceId", workspaceId.value)
            put("module", ":module")
            put("fqnGlob", "**_PARAM_0")
          },
        )

        val response =
          client.callTool(
            "notify_file_changed",
            buildJsonObject {
              put("workspaceId", workspaceId.value)
              put("path", "src/main/kotlin/com/example/Widget.kt")
              put("kind", "source")
              put("changeType", "modified")
            },
          )
        assertThat(response.firstTextContent()).contains("re-rendered 2 watched preview(s)")
        val rendered =
          listOfNotNull(
              daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS),
              daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS),
            )
            .flatten()
        assertThat(rendered).containsExactly("${base}_Dark mode", "${base}_PARAM_0")
      }

      test("a slow preview rows answer does not hold up a listing, and its rows follow") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourcePath = "src/main/kotlin/com/example/Widget.kt"
        moduleDir.resolve(sourcePath).apply { parentFile.mkdirs() }.writeText("@Preview fun W() {}")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val slow = "com.example.WidgetKt.SlowPreview"
        val fast = "com.example.WidgetKt.FastPreview"
        val release = java.util.concurrent.CountDownLatch(1)
        daemon.onPreviewRows = { id ->
          if (id == slow) release.await(30, TimeUnit.SECONDS)
          widgetRows(id)
        }
        daemon.emitDiscovery(
          slow,
          sourceFile = sourcePath,
          previewParameterProvider = "com.example.P",
        )
        daemon.emitDiscovery(
          fast,
          sourceFile = sourcePath,
          previewParameterProvider = "com.example.P",
        )
        repeat(2) { client.expectNotification("notifications/resources/list_changed", 2_000) }

        fun rowUris(base: String) =
          listOf("${base}_PARAM_0", "${base}_Dark mode").map {
            PreviewUri(workspaceId, ":module", it).toUri()
          }
        val slowBase = PreviewUri(workspaceId, ":module", slow).toUri()

        // The slow preview is listed by its base id once the listing's deadline passes; the fast
        // one
        // already has its rows.
        val started = System.nanoTime()
        val first =
          listResources().resources.map { it.uri }.filter { it.startsWith("compose-preview") }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertThat(elapsedMs).isLessThan(5_000)
        assertThat(first).containsExactlyElementsIn(listOf(slowBase) + rowUris(fast))
        // find_previews_for_file is bounded the same way, and reuses the request in flight.
        assertThat(
            findPreviews(workspaceId, "module/$sourcePath").map {
              it["uri"]!!.jsonPrimitive.content
            },
          )
          .containsExactlyElementsIn(listOf(slowBase) + rowUris(fast))

        // The rows land: one list_changed however many listings gave up on them, then they are
        // listed.
        release.countDown()
        client.expectNotification("notifications/resources/list_changed", 5_000)
        val second =
          listResources().resources.map { it.uri }.filter { it.startsWith("compose-preview") }
        assertThat(second).containsExactlyElementsIn(rowUris(slow) + rowUris(fast))
        assertThat(daemon.previewRowsRequests.toList()).containsExactly(slow, fast)
      }

      test("a discovery during a listing's wait for rows does not fail the listing") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val slow = "com.example.WidgetKt.SlowPreview"
        val release = java.util.concurrent.CountDownLatch(1)
        daemon.onPreviewRows = { id ->
          release.await(30, TimeUnit.SECONDS)
          widgetRows(id)
        }
        daemon.emitDiscovery(slow, previewParameterProvider = "com.example.P")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        // Long-lived, so the fake's pipe never sees its last writer exit mid-test.
        val emitter = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        try {
          // Lands while the listing below waits out its deadline for the slow rows.
          emitter.schedule(
            { daemon.emitDiscovery("com.example.Late") },
            500,
            TimeUnit.MILLISECONDS,
          )
          val listed =
            listResources().resources.map { it.uri }.filter { it.startsWith("compose-preview") }
          assertThat(listed).contains(PreviewUri(workspaceId, ":module", slow).toUri())
          client.expectNotification("notifications/resources/list_changed", 2_000)
          assertThat(
              listResources().resources.map { it.uri }.filter { it.startsWith("compose-preview") },
            )
            .contains(PreviewUri(workspaceId, ":module", "com.example.Late").toUri())
        } finally {
          release.countDown()
          emitter.shutdown()
        }
      }

      test("rendering a row by name is not queued behind a busy row pool") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val target = "com.example.WidgetKt.WidgetPreview"
        val release = java.util.concurrent.CountDownLatch(1)
        daemon.onPreviewRows = { id ->
          if (id != target) release.await(30, TimeUnit.SECONDS)
          widgetRows(id)
        }
        try {
          // More blocked requests than the pool has threads: a listing fills it and queues the
          // rest.
          val blocked = (1..6).map { "com.example.BusyKt.Busy$it" }
          blocked.forEach { daemon.emitDiscovery(it, previewParameterProvider = "com.example.P") }
          repeat(blocked.size) {
            client.expectNotification("notifications/resources/list_changed", 2_000)
          }
          listResources()
          daemon.emitDiscovery(target, previewParameterProvider = "com.example.P")
          client.expectNotification("notifications/resources/list_changed", 2_000)
          val png = tmp.newFile("row.png")
          writeSolidPng(png, 0xff00ff00.toInt())
          daemon.autoRenderPngPath = { png.absolutePath }

          val started = System.nanoTime()
          val byName =
            client.callTool(
              "render_preview",
              buildJsonObject {
                put("preview", "WidgetPreview_PARAM_0")
                put("observe", "hash")
              },
              timeoutMs = 15_000,
            )
          assertThat(byName.isError()).isFalse()
          assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(5_000)
          assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
            .containsExactly("${target}_PARAM_0")
        } finally {
          release.countDown()
        }
      }

      test("rendering a row by name waits for a slow preview rows answer") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        tmp.newFolder("workspace", "module")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val base = "com.example.WidgetKt.WidgetPreview"
        daemon.onPreviewRows = {
          Thread.sleep(3_000)
          widgetRows(base)
        }
        daemon.emitDiscovery(base, previewParameterProvider = "com.example.P")
        client.expectNotification("notifications/resources/list_changed", 2_000)
        val png = tmp.newFile("row.png")
        writeSolidPng(png, 0xff00ff00.toInt())
        daemon.autoRenderPngPath = { png.absolutePath }

        val byName =
          client.callTool(
            "render_preview",
            buildJsonObject {
              put("preview", "WidgetPreview_PARAM_0")
              put("observe", "hash")
            },
            timeoutMs = 15_000,
          )
        assertThat(byName.isError()).isFalse()
        assertThat(daemon.renderRequests.poll(2_000, TimeUnit.MILLISECONDS))
          .containsExactly("${base}_PARAM_0")
      }

      test("a daemon without preview rows lists the PreviewParameter preview by its base id") {
        client.initialize()
        val projectDir = tmp.newFolder("workspace")
        val moduleDir = tmp.newFolder("workspace", "module")
        val sourcePath = "src/main/kotlin/com/example/Widget.kt"
        moduleDir.resolve(sourcePath).apply { parentFile.mkdirs() }.writeText("@Preview fun W() {}")
        val workspaceId = registerWorkspace(projectDir, "demo")
        val daemon = warmDaemonFor(workspaceId, ":module")
        val base = "com.example.WidgetKt.WidgetPreview"
        // No onPreviewRows: `preview/rows` is method-not-found, as on a daemon before 3.26.0.
        daemon.emitDiscovery(
          base,
          sourceFile = sourcePath,
          previewParameterProvider = "com.example.P",
        )
        client.expectNotification("notifications/resources/list_changed", 2_000)

        val baseUri = PreviewUri(workspaceId, ":module", base).toUri()
        val listed = listResources().resources.filter { it.uri.startsWith("compose-preview://") }
        assertThat(listed.map { it.uri }).containsExactly(baseUri)
        assertThat(listed.single().meta?.get("parameterRow")).isNull()
        val found = findPreviews(workspaceId, "module/$sourcePath")
        assertThat(found.map { it["uri"]!!.jsonPrimitive.content }).containsExactly(baseUri)
        assertThat(found.single()["parameterRow"]).isNull()
        // The unsupported answer is cached like rows: one request across both listings.
        assertThat(daemon.previewRowsRequests.toList()).containsExactly(base)
      }

      test("core tools declare MCP annotations, outputSchemas, and structuredContent") {
        client.initialize()
        client.awaitToolsContaining("simulator_stop")
        val toolsByName =
          client.request("tools/list").jsonObject["tools"]!!.jsonArray.associateBy {
            it.jsonObject["name"]!!.jsonPrimitive.content
          }

        fun annotation(toolName: String, key: String): String {
          val tool =
            requireNotNull(toolsByName[toolName]) {
              "Missing tool $toolName in ${toolsByName.keys}"
            }
          val annotations =
            requireNotNull(tool.jsonObject["annotations"]?.jsonObject) {
              "Missing annotations on $toolName: $tool"
            }
          return requireNotNull(annotations[key]?.jsonPrimitive?.content) {
            "Missing annotations.$key on $toolName: $annotations"
          }
        }

        assertThat(annotation("status", "readOnlyHint")).isEqualTo("true")
        assertThat(annotation("find_previews_for_file", "readOnlyHint")).isEqualTo("true")
        assertThat(annotation("register_project", "idempotentHint")).isEqualTo("true")
        assertThat(annotation("unregister_project", "destructiveHint")).isEqualTo("true")
        assertThat(annotation("simulator_stop", "destructiveHint")).isEqualTo("true")

        val expectedProperties =
          mapOf(
            "status" to setOf("schema", "ready", "projects"),
            "list_projects" to setOf("projects"),
            "list_devices" to setOf("devices"),
            "find_previews_for_file" to setOf("previews"),
            "list_watches" to setOf("watches"),
            "history_list" to setOf("totalCount", "entries"),
            "history_diff" to setOf("pngHashChanged", "fromMetadata", "toMetadata"),
            "list_data_products" to setOf("daemons"),
            "list_extension_commands" to setOf("schema", "extensions", "commandCount"),
            "get_preview_data" to setOf("kind", "schemaVersion"),
            "diff_semantics" to setOf("schema", "baseUri", "headUri", "summary", "delta"),
          )
        for ((name, keys) in expectedProperties) {
          val tool = requireNotNull(toolsByName[name]) { "Missing tool $name" }
          val props =
            requireNotNull(
              tool.jsonObject["outputSchema"]?.jsonObject?.get("properties")?.jsonObject,
            ) {
              "Missing outputSchema.properties on $name: $tool"
            }
          assertThat(props.keys).containsAtLeastElementsIn(keys)
        }

        val statusStructured = client.callTool("status").raw["structuredContent"]!!.jsonObject
        assertThat(statusStructured["ready"]!!.jsonPrimitive.content).isEqualTo("true")
        val devicesStructured =
          client.callTool("list_devices").raw["structuredContent"]!!.jsonObject
        assertThat(devicesStructured["devices"]!!.jsonArray).isNotEmpty()
        val projectsStructured =
          client.callTool("list_projects").raw["structuredContent"]!!.jsonObject
        assertThat(projectsStructured["projects"]!!.jsonArray).isEmpty()
      }
    }
}

/**
 * Minimal MCP client for [DaemonMcpServerTest], speaking Content-Length-framed JSON-RPC over the
 * session's pipes.
 */
class McpTestClient(
  private val input: InputStream,
  private val output: OutputStream,
  private val elicitationHandler: ((JsonObject) -> JsonObject)? = null,
  /** Answers other server-to-client requests (such as `roots/list`) by method name. */
  private val requestHandlers: Map<String, (JsonObject) -> JsonObject> = emptyMap(),
) {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
  }
  private val nextId = AtomicLong(1)
  private val responses =
    java.util.concurrent.ConcurrentHashMap<Long, LinkedBlockingQueue<JsonObject>>()
  private val notifications = LinkedBlockingQueue<NotificationFrame>()
  @Volatile private var closed = false
  @Volatile private var readerFailure: Throwable? = null

  private val readerThread =
    Thread({ runReader() }, "mcp-test-client-reader").apply { isDaemon = true }

  init {
    readerThread.start()
  }

  fun initialize(
    timeoutMs: Long = 5_000,
    capabilities: JsonObject = JsonObject(emptyMap()),
    clientName: String = "mcp-test-client",
  ): JsonObject {
    val params = buildJsonObject {
      put("protocolVersion", "2025-06-18")
      put("capabilities", capabilities)
      putJsonObject("clientInfo") {
        put("name", clientName)
        put("version", "0.0")
      }
    }
    val resp = request("initialize", params, timeoutMs)
    notifyOnly("notifications/initialized", null)
    return resp
  }

  fun request(method: String, params: JsonElement? = null, timeoutMs: Long = 5_000): JsonObject {
    val resp = rawRequest(method, params, timeoutMs)
    if (resp["error"] != null) {
      error("request($method) error: ${resp["error"]}")
    }
    return resp["result"]?.jsonObject ?: error("request($method): no result in $resp")
  }

  /** Sends a request that is expected to fail and returns its JSON-RPC `error` object. */
  fun requestError(
    method: String,
    params: JsonElement? = null,
    timeoutMs: Long = 5_000,
  ): JsonObject =
    rawRequest(method, params, timeoutMs)["error"]?.jsonObject
      ?: error("requestError($method): expected an error response")

  private fun rawRequest(method: String, params: JsonElement?, timeoutMs: Long): JsonObject {
    val id = nextId.getAndIncrement()
    val slot = responses.computeIfAbsent(id) { LinkedBlockingQueue() }
    val payload = buildJsonObject {
      put("jsonrpc", "2.0")
      put("id", id)
      put("method", method)
      if (params != null) put("params", params)
    }
    sendMessage(payload.toString())
    val resp =
      slot.poll(timeoutMs, TimeUnit.MILLISECONDS)
        ?: error("request($method) timed out after ${timeoutMs}ms; reader failure: $readerFailure")
    responses.remove(id)
    return resp
  }

  fun callTool(
    name: String,
    arguments: JsonObject? = null,
    timeoutMs: Long = 5_000,
  ): McpToolResult {
    val params = buildJsonObject {
      put("name", name)
      if (arguments != null) put("arguments", arguments)
    }
    val result = request("tools/call", params, timeoutMs)
    return McpToolResult(result)
  }

  fun awaitToolsContaining(name: String, timeoutMs: Long = 5_000): ListToolsResult {
    val deadline = System.currentTimeMillis() + timeoutMs
    var last: ListToolsResult? = null
    while (System.currentTimeMillis() < deadline) {
      val result = request("tools/list", timeoutMs = deadline - System.currentTimeMillis())
      val tools = json.decodeFromJsonElement(ListToolsResult.serializer(), result)
      if (tools.tools.any { it.name == name }) return tools
      last = tools
      runCatching { expectNotification("notifications/tools/list_changed", 250) }
    }
    error(
      "tools/list did not contain '$name' after ${timeoutMs}ms; last names=${last?.tools?.map { it.name }}",
    )
  }

  fun notifyOnly(method: String, params: JsonElement?) {
    val payload = buildJsonObject {
      put("jsonrpc", "2.0")
      put("method", method)
      if (params != null) put("params", params)
    }
    sendMessage(payload.toString())
  }

  fun expectNotification(method: String, timeoutMs: Long): NotificationFrame {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      val n =
        notifications.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: continue
      if (n.method == method) return n
      // Drop unrelated notifications.
    }
    error("expectNotification($method) timed out after ${timeoutMs}ms")
  }

  fun close() {
    closed = true
    runCatching { input.close() }
    runCatching { output.close() }
    readerThread.join(2_000)
  }

  private fun runReader() {
    try {
      while (!closed) {
        val line = readMessage(input) ?: break
        val obj = json.parseToJsonElement(line).jsonObject
        val method = obj["method"]?.jsonPrimitive?.contentOrNull
        val requestId = obj["id"]
        val requestHandler = method?.let { requestHandlers[it] }
        if (requestHandler != null && requestId != null) {
          sendMessage(
            buildJsonObject {
              put("jsonrpc", "2.0")
              put("id", requestId)
              put("result", requestHandler(obj))
            }
              .toString(),
          )
        } else if (method == "elicitation/create" && requestId != null) {
          val result = elicitationHandler?.invoke(obj) ?: continue
          sendMessage(
            buildJsonObject {
              put("jsonrpc", "2.0")
              put("id", requestId)
              put("result", result)
            }
              .toString(),
          )
        } else if (requestId?.jsonPrimitive?.intOrNull() != null) {
          val id = requestId.jsonPrimitive.intOrNull()!!
          responses.computeIfAbsent(id.toLong()) { LinkedBlockingQueue() }.put(obj)
        } else {
          if (method != null) {
            notifications.put(NotificationFrame(method, obj["params"] as? JsonObject))
          }
        }
      }
    } catch (failure: IOException) {
      if (!closed) readerFailure = failure
    } catch (failure: Throwable) {
      readerFailure = failure
    }
  }

  private fun JsonPrimitive.intOrNull(): Int? = runCatching { content.toInt() }.getOrNull()

  private fun sendMessage(jsonText: String) {
    synchronized(output) {
      output.write(jsonText.toByteArray(Charsets.UTF_8))
      output.write('\n'.code)
      output.flush()
    }
  }

  private fun readMessage(input: InputStream): String? {
    val bytes = mutableListOf<Byte>()
    while (true) {
      val b = input.read()
      if (b < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().toString(Charsets.UTF_8)
      if (b == '\n'.code) {
        if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
          bytes.removeAt(bytes.lastIndex)
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
      }
      bytes.add(b.toByte())
    }
  }
}

data class NotificationFrame(val method: String, val params: JsonObject?)

/** Wrapper around `tools/call` result for ergonomic content access. */
class McpToolResult(val raw: JsonObject) {
  fun firstTextContent(): String {
    val content = raw["content"]?.jsonArray ?: error("tool result has no content array")
    val first = content.first().jsonObject
    return first["text"]?.jsonPrimitive?.content ?: error("first content block is not text")
  }

  /** First image-content block; returns `(base64Data, mimeType)`. */
  fun firstImageContent(): Pair<String, String> {
    val content = raw["content"]?.jsonArray ?: error("tool result has no content array")
    val image =
      content.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "image" }
        ?: error("tool result has no image content block (content=$content)")
    val obj = image.jsonObject
    val data = obj["data"]?.jsonPrimitive?.content ?: error("image block has no 'data'")
    val mime = obj["mimeType"]?.jsonPrimitive?.content ?: error("image block has no 'mimeType'")
    return data to mime
  }

  /** Returns the first text-content block among the tool result's content blocks, if any. */
  fun textContents(): List<String> {
    val content = raw["content"]?.jsonArray ?: return emptyList()
    return content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
  }

  /** First `EmbeddedResource` block as `(blobBase64, mimeType, uri)`, for non-image binaries. */
  fun firstEmbeddedResourceBlob(): Triple<String, String, String> {
    val content = raw["content"]?.jsonArray ?: error("tool result has no content array")
    val block =
      content.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "resource" }
        ?: error("tool result has no resource content block (content=$content)")
    val resource =
      block.jsonObject["resource"]?.jsonObject
        ?: error("embedded-resource block has no 'resource' object")
    val blob = resource["blob"]?.jsonPrimitive?.content ?: error("resource has no 'blob'")
    val mime = resource["mimeType"]?.jsonPrimitive?.content ?: error("resource has no 'mimeType'")
    val uri = resource["uri"]?.jsonPrimitive?.content ?: error("resource has no 'uri'")
    return Triple(blob, mime, uri)
  }

  fun isError(): Boolean = raw["isError"]?.jsonPrimitive?.contentOrNull == "true"
}

private class VariantAsk(
  val name: String,
  val action: String?,
  val form: Boolean = true,
  val url: Boolean = false,
  val expectedMode: String,
  val expectedRequests: Long = 1,
  val rendersSmall: Boolean = false,
  val renders: Boolean = true,
  val answerAfterMs: Long = 0,
)

private class MatrixAsk(
  val name: String,
  val action: String,
  val variant: String? = null,
  val formCapability: Boolean = true,
  val urlCapability: Boolean = true,
  val expectedMode: String,
  val expectedRequests: Long = 1,
)
