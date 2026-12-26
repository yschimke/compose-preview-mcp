package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The sidebar library app (#1241) and the `openai/settings` capability and tools (#1242), end to
 * end over the MCP session.
 */
val PreviewLibraryMcpTest by testSuite {
  testFixture {
    object {
      val tmp = TempFolder()

      val supervisor =
        DaemonSupervisor(
          descriptorProvider = FakeDescriptorProvider(),
          clientFactory = FakeDaemonClientFactory(),
        )

      val closers = mutableListOf<() -> Unit>()
      lateinit var initializeResult: JsonObject

      fun connect(
        profile: McpToolProfile = McpToolProfile.NATIVE,
        settingsFile: File = File(tmp.root, "settings.json"),
        projectSupervisor: DaemonSupervisor = supervisor,
        workingDirectory: File? = null,
        activeRoots: ActiveDesignRoots = ActiveDesignRoots(),
      ): McpTestClient {
        val server =
          DaemonMcpServer(
            projectSupervisor,
            workingDirectory = workingDirectory,
            activeDesignRoots = activeRoots,
            profile = profile,
            previewSettingsStore = PreviewSettingsStore(settingsFile) {},
          )
        val (clientToServer, serverFromClient) = pipedPair()
        val (serverToClient, clientFromServer) = pipedPair()
        val session = server.newSession(input = serverFromClient, output = serverToClient)
        session.start()
        val client = McpTestClient(input = clientFromServer, output = clientToServer)
        closers += { session.close() }
        closers += { client.close() }
        closers += { server.shutdown() }
        initializeResult = client.initialize(clientName = "codex-library-test")
        return client
      }

      fun tools(client: McpTestClient): Map<String, JsonObject> {
        client.awaitToolsContaining(PreviewLibrary.TOOL)
        return client.request("tools/list")["tools"]!!.jsonArray.associate {
          it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject
        }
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
      closers.reversed().forEach { runCatching { it() } }
      runCatching { supervisor.shutdown() }

      tmp.close()
    }
    .asContextForEach {
      test("initialize advertises openai-settings under extensions and experimental") {
        connect()
        val capabilities = initializeResult["capabilities"]!!.jsonObject
        val expected =
          Json.parseToJsonElement("""{"readTool":"settings_read","updateTool":"settings_update"}""")
        assertThat(capabilities["extensions"]!!.jsonObject["openai/settings"]).isEqualTo(expected)
        assertThat(capabilities["experimental"]!!.jsonObject["openai/settings"]).isEqualTo(expected)
      }

      test("the storybook profile advertises no settings and lists no library") {
        val client = connect(McpToolProfile.STORYBOOK)
        val capabilities = initializeResult["capabilities"]!!.jsonObject
        assertThat(capabilities["extensions"]).isNull()
        client.awaitToolsContaining("preview-stories")
        val names =
          client.request("tools/list")["tools"]!!.jsonArray.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
          }
        assertThat(names).containsNoneOf(PreviewLibrary.TOOL, PreviewSettingsMcp.READ_TOOL)
      }

      test("library is a global entrypoint with a title, icon and a fullscreen resource") {
        val client = connect()
        val tools = tools(client)
        val library = tools.getValue(PreviewLibrary.TOOL)
        val meta = library["_meta"]!!.jsonObject
        assertThat(meta["openai/ui"]!!.jsonObject["entrypoints"])
          .isEqualTo(Json.parseToJsonElement("""[{"type":"global"}]"""))
        assertThat(meta["ui"]!!.jsonObject["resourceUri"]!!.jsonPrimitive.content)
          .isEqualTo(PreviewLibrary.RESOURCE_URI)
        assertThat(library["title"]!!.jsonPrimitive.content).isEqualTo("Compose Previews")
        assertThat(
            library["icons"]!!.jsonArray.single().jsonObject["mimeType"]!!.jsonPrimitive.content,
          )
          .isEqualTo("image/svg+xml")
        assertThat(library["inputSchema"]!!.jsonObject["required"]).isNull()

        // Settings tools: read-only hint and outputSchema reach the wire.
        val read = tools.getValue(PreviewSettingsMcp.READ_TOOL)
        assertThat(read["annotations"]!!.jsonObject["readOnlyHint"]).isEqualTo(JsonPrimitive(true))
        assertThat(
            read["outputSchema"]!!.jsonObject["required"]!!.jsonArray.map {
              it.jsonPrimitive.content
            },
          )
          .containsExactly("schema", "values")
        assertThat(
            tools
              .getValue(PreviewSettingsMcp.REGISTER_PROJECT_TOOL)["_meta"]!!
              .jsonObject["ui"]!!
              .jsonObject["resourceUri"]!!
              .jsonPrimitive
              .content,
          )
          .isEqualTo(PreviewLibrary.RESOURCE_URI)

        val listed =
          client
            .request("resources/list")["resources"]!!
            .jsonArray
            .map { it.jsonObject }
            .single { it["uri"]!!.jsonPrimitive.content == PreviewLibrary.RESOURCE_URI }
        assertThat(listed["_meta"]!!.jsonObject["openai/ui"]!!.jsonObject["preferredDisplayMode"])
          .isEqualTo(JsonPrimitive("fullscreen"))
        val read2 =
          client.request(
            "resources/read",
            buildJsonObject { put("uri", PreviewLibrary.RESOURCE_URI) },
          )
        val content = read2["contents"]!!.jsonArray.single().jsonObject
        assertThat(content["mimeType"]!!.jsonPrimitive.content)
          .isEqualTo(DaemonMcpServer.MCP_APP_MIME_TYPE)
        assertThat(content["text"]!!.jsonPrimitive.content).contains("openai/deepLink")
        assertThat(content["_meta"]!!.jsonObject["openai/ui"]!!.jsonObject["availableDisplayModes"])
          .isEqualTo(Json.parseToJsonElement("""["inline","fullscreen"]"""))
      }

      test("library result carries the project tree, accepting empty arguments") {
        val project = File(tmp.root, "proj").apply { mkdirs() }
        supervisor.registerProject(project, "sample")
        val client = connect()
        tools(client)
        val result = client.callTool(PreviewLibrary.TOOL, JsonObject(emptyMap()))
        val structured = result.raw["structuredContent"]!!.jsonObject
        assertThat(structured["schema"]!!.jsonPrimitive.content).isEqualTo(PreviewLibrary.SCHEMA)
        assertThat(structured["mode"]!!.jsonPrimitive.content).isEqualTo("library")
        assertThat(structured["tools"]!!.jsonObject["render"]!!.jsonPrimitive.content)
          .isEqualTo("render_preview")
        val projects = structured["projects"]!!.jsonArray
        assertThat(projects.map { it.jsonObject["name"]!!.jsonPrimitive.content })
          .containsExactly("sample")
        assertThat(result.firstTextContent()).contains("1 project(s)")
      }

      test(
        "global library restores a registration made by another process without starting daemons",
      ) {
        val file = File(tmp.root, "workspaces.json")
        val factory = FakeDaemonClientFactory()
        val sidebarSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = factory,
            workspaceStore = WorkspaceStore(file),
          )
        closers += { sidebarSupervisor.shutdown() }
        val client = connect(projectSupervisor = sidebarSupervisor)
        tools(client)
        // The sidebar was already open when a chat in unrelated roots registered the build.
        assertThat(client.callTool(PreviewLibrary.TOOL, JsonObject(emptyMap())).firstTextContent())
          .contains("No projects")
        val project = File(tmp.root, "other-chat-project").apply { mkdirs() }
        WorkspaceStore(file).remember("chat-project", project, "From another chat")
        val result = client.callTool(PreviewLibrary.TOOL, JsonObject(emptyMap()))
        val restored =
          result.raw["structuredContent"]!!.jsonObject["projects"]!!.jsonArray.single().jsonObject
        assertThat(restored["id"]!!.jsonPrimitive.content).isEqualTo("chat-project")
        assertThat(restored["warming"]).isEqualTo(JsonPrimitive(false))
        assertThat(sidebarSupervisor.listProjects().single().daemons).isEmpty()
      }

      test("library lists a restored project but not the designs inside it") {
        val file = File(tmp.root, "workspaces.json")
        val sidebarSupervisor =
          DaemonSupervisor(
            descriptorProvider = FakeDescriptorProvider(),
            clientFactory = FakeDaemonClientFactory(),
            workspaceStore = WorkspaceStore(file),
          )
        closers += { sidebarSupervisor.shutdown() }
        // Another chat's build, known only through the machine-wide store.
        val other = File(tmp.root, "other-chat-project").apply { mkdirs() }
        File(other, "secret.uid").writeText("another chat's design")
        WorkspaceStore(file).remember("chat-project", other, "From another chat")
        val ownRoot = tmp.newFolder("own-root")
        val own = File(ownRoot, "mine.uid").apply { writeText("this session's design") }
        val client = connect(projectSupervisor = sidebarSupervisor, workingDirectory = ownRoot)
        tools(client)
        repeat(2) {
          val data =
            client
              .callTool(PreviewLibrary.TOOL, JsonObject(emptyMap()))
              .raw["structuredContent"]!!
              .jsonObject
          assertThat(data["projects"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
            .isEqualTo("chat-project")
          assertThat(
              data["designs"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content },
            )
            .containsExactly(own.canonicalPath)
        }
      }

      test("library finds uid designs from another active non Gradle session") {
        val directory = tmp.newFolder("active-roots")
        val chat = ActiveDesignRoots(directory, scope = "test-host")
        val sidebar = ActiveDesignRoots(directory, scope = "test-host")
        closers += { chat.close() }
        closers += { sidebar.close() }
        val root = tmp.newFolder("non-gradle")
        val design =
          File(root, "screen.uid").apply { writeText("discovery does not read the document") }
        // Even before a render/tool call, the process working directory is an active root.
        connect(workingDirectory = root, activeRoots = chat)
        val client = connect(activeRoots = sidebar)
        tools(client)
        val result = client.callTool(PreviewLibrary.TOOL, JsonObject(emptyMap()))
        val data = result.raw["structuredContent"]!!.jsonObject
        assertThat(data["projects"]!!.jsonArray).isEmpty()
        assertThat(data["designs"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
          .isEqualTo(design.canonicalPath)
        chat.close()
        val refreshed = client.callTool(PreviewLibrary.TOOL, JsonObject(emptyMap()))
        assertThat(refreshed.raw["structuredContent"]!!.jsonObject["designs"]!!.jsonArray).isEmpty()
      }

      test("settings round-trip over MCP and doctor answers") {
        val file = File(tmp.root, "settings.json")
        val client = connect(settingsFile = file)
        tools(client)
        val update =
          client.callTool(
            PreviewSettingsMcp.UPDATE_TOOL,
            buildJsonObject { putJsonObject("set") { put(PreviewSettings.DARK_THEME, true) } },
          )
        assertThat(update.raw["isError"]).isNotEqualTo(JsonPrimitive(true))
        assertThat(file.readText()).contains("\"darkTheme\": true")
        val read = client.callTool(PreviewSettingsMcp.READ_TOOL, JsonObject(emptyMap()))
        assertThat(
            read.raw["structuredContent"]!!
              .jsonObject["values"]!!
              .jsonObject[PreviewSettings.DARK_THEME],
          )
          .isEqualTo(JsonPrimitive(true))

        val doctor = client.callTool(PreviewSettingsMcp.DOCTOR_TOOL, JsonObject(emptyMap()))
        assertThat(doctor.firstTextContent()).contains("settings: ${file.path}")
        assertThat(doctor.firstTextContent()).contains("none registered")
      }
    }
}
