package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.agentgrants.AgentGrantProtocol
import ee.schimke.composeai.uibuilder.protocol.ApplyOperationRequestV1
import ee.schimke.composeai.uibuilder.protocol.CatalogReferenceV1
import ee.schimke.composeai.uibuilder.protocol.CatalogsResponseV1
import ee.schimke.composeai.uibuilder.protocol.CreateDesignRequestV1
import ee.schimke.composeai.uibuilder.protocol.DesignCommandV1
import ee.schimke.composeai.uibuilder.protocol.DesignDocumentV1
import ee.schimke.composeai.uibuilder.protocol.DesignEnvironmentV1
import ee.schimke.composeai.uibuilder.protocol.DesignSubmissionV1
import ee.schimke.composeai.uibuilder.protocol.ErrorResponseV1
import ee.schimke.composeai.uibuilder.protocol.ExportDesignRequestV1
import ee.schimke.composeai.uibuilder.protocol.ExportFormatV1
import ee.schimke.composeai.uibuilder.protocol.GetDeltaRequestV1
import ee.schimke.composeai.uibuilder.protocol.HttpRequestEnvelopeV1
import ee.schimke.composeai.uibuilder.protocol.HttpResponseEnvelopeV1
import ee.schimke.composeai.uibuilder.protocol.LayoutDirectionV1
import ee.schimke.composeai.uibuilder.protocol.ListCatalogsRequestV1
import ee.schimke.composeai.uibuilder.protocol.OpenDesignRequestV1
import ee.schimke.composeai.uibuilder.protocol.ServiceErrorCodeV1
import ee.schimke.composeai.uibuilder.protocol.ServiceErrorV1
import ee.schimke.composeai.uibuilder.protocol.ThemeV1
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val UiBuilderMcpAdapterTest by testSuite {
  testFixture {
    object {
      val requests = mutableListOf<HttpRequestEnvelopeV1>()

      val transport = UiBuilderHttpTransport { body ->
        val request = json.decodeFromString(HttpRequestEnvelopeV1.serializer(), body)
        requests += request
        UiBuilderHttpResponse(
          status = 200,
          body =
            json.encodeToString(
              HttpResponseEnvelopeV1(
                requestId = request.requestId,
                response = CatalogsResponseV1(emptyList()),
              ),
            ),
        )
      }

      val sequence = AtomicInteger()

      val client =
        UiBuilderDesignApiClient(
          actorId = ACTOR,
          transport = transport,
          requestId = { "call-${sequence.incrementAndGet()}" },
        )

      val adapter = UiBuilderMcpAdapter(client)
    }
  }
    .asContextForEach {
      for (format in ExportFormatV1.entries) {
        test(
          "generic export pins $format to the requested revision",
          testConfig = remoteComposeOnly,
        ) {
          adapter.handle(
            "export_design",
            buildJsonObject {
              put("designId", "screen")
              put("revision", 42)
              put("format", format.name.lowercase())
            },
          )
          val request = requests.single().request as ExportDesignRequestV1
          assertThat(request.format).isEqualTo(format)
          assertThat(request.revision).isEqualTo(42L)
          assertThat(request.designId).isEqualTo("screen")
        }
      }

      for (name in listOf("export_document", "export_design")) {
        test("$name cannot be called while Remote Compose is off", testConfig = standardBuildOnly) {
          assertThat(adapter.toolDefs().map { it.name }).doesNotContain(name)
          assertThat(adapter.handle(name, buildJsonObject {})).isNull()
          assertThat(requests).isEmpty()
        }
      }

      test("advertises the UI builder tools with object schemas") {
        val tools = adapter.toolDefs()

        assertThat(tools.map { it.name })
          .containsExactlyElementsIn(
            listOfNotNull(
              "create_design",
              "open_design",
              "list_components",
              "apply_design_operations",
              "render_design",
              "export_svg",
              "export_compose",
              "export_design".takeIf { McpBuildFeatures.remoteCompose },
              "get_revision_diff",
            ) +
              if (McpBuildFeatures.remoteCompose && ExportFormatV1.entries.any { it.name == "RC" })
                listOf("export_document")
              else emptyList(),
          )
          .inOrder()
        assertThat(
            tools.map { it.inputSchema.jsonObject["type"]?.jsonPrimitive?.content }.distinct(),
          )
          .containsExactly("object")
        listOf("render_design", "export_svg", "export_compose").forEach { name ->
          assertThat(
              tools
                .single { it.name == name }
                .inputSchema
                .jsonObject
                .getValue("required")
                .jsonArray
                .map { it.jsonPrimitive.content },
            )
            .containsExactly("designId", "revision")
            .inOrder()
        }
      }

      test("maps all eight tools to typed requests and exact authenticated envelopes") {
        val calls =
          listOf(
            "create_design" to
              buildJsonObject {
                put("document", json.encodeToJsonElement(DesignDocumentV1.serializer(), document))
              },
            "open_design" to buildJsonObject { put("designId", "design-1") },
            "list_components" to buildJsonObject {},
            "apply_design_operations" to
              buildJsonObject {
                put(
                  "submission",
                  json.encodeToJsonElement(DesignSubmissionV1.serializer(), command),
                )
              },
            "render_design" to revisionArgs,
            "export_svg" to revisionArgs,
            "export_compose" to revisionArgs,
            "get_revision_diff" to
              buildJsonObject {
                put("designId", "design-1")
                put("afterSequence", 41)
                put("limit", 37)
              },
          )

        calls.forEach { (name, arguments) ->
          val result = requireNotNull(adapter.handle(name, arguments))
          assertThat(result.isError).isNull()
        }

        assertThat(requests.map { it.schemaVersion }.distinct()).containsExactly(1)
        assertThat(requests.map { it.requestId })
          .containsExactly(
            "call-1",
            "call-2",
            "call-3",
            "call-4",
            "call-5",
            "call-6",
            "call-7",
            "call-8",
          )
          .inOrder()
        assertThat(requests.map { it.actorId }.distinct()).containsExactly(ACTOR)
        assertThat(requests[0].request).isEqualTo(CreateDesignRequestV1(document))
        assertThat(requests[1].request).isEqualTo(OpenDesignRequestV1("design-1"))
        assertThat(requests[2].request).isEqualTo(ListCatalogsRequestV1)
        assertThat(requests[3].request).isEqualTo(ApplyOperationRequestV1(command))
        assertThat(requests.drop(4).take(3).map { (it.request as ExportDesignRequestV1).format })
          .containsExactly(ExportFormatV1.PNG, ExportFormatV1.SVG, ExportFormatV1.COMPOSE)
          .inOrder()
        assertThat(requests.drop(4).take(3).map { (it.request as ExportDesignRequestV1).revision })
          .containsExactly(7L, 7L, 7L)
        assertThat(requests[7].request).isEqualTo(GetDeltaRequestV1("design-1", 41, 37))
      }

      test("read write and export tools remain distinct protocol capability lanes") {
        val byName = adapter.toolDefs().associateBy { it.name }

        assertThat(byName.keys.intersect(READ_TOOLS)).containsExactlyElementsIn(READ_TOOLS)
        assertThat(byName.keys.intersect(WRITE_TOOLS)).containsExactlyElementsIn(WRITE_TOOLS)
        assertThat(byName.keys.intersect(EXPORT_TOOLS)).containsExactlyElementsIn(EXPORT_TOOLS)
        assertThat(READ_TOOLS + WRITE_TOOLS + EXPORT_TOOLS).containsExactlyElementsIn(byName.keys)
      }

      test("binds the authenticated actor when the submission omits one") {
        // The actor is derived from the environment's grant token and is advertised nowhere in
        // tools/list, so requiring the caller to restate it made the first mutation unauthorable.
        // It is
        // now optional, and omitting it means "whoever this connection authenticated as".
        val submission =
          json.encodeToJsonElement(DesignSubmissionV1.serializer(), command).jsonObject.filterKeys {
            it != "actorId"
          }

        val result =
          requireNotNull(
            adapter.handle(
              "apply_design_operations",
              buildJsonObject { put("submission", JsonObject(submission)) },
            ),
          )

        assertThat(result.isError).isNull()
        assertThat(requests.single().request).isEqualTo(ApplyOperationRequestV1(command))
      }

      test("binds the authenticated actor over a blank one rather than failing the call") {
        val submission =
          json
            .encodeToJsonElement(DesignSubmissionV1.serializer(), command)
            .jsonObject
            .toMutableMap()
        submission["actorId"] = JsonPrimitive("   ")

        val result =
          requireNotNull(
            adapter.handle(
              "apply_design_operations",
              buildJsonObject { put("submission", JsonObject(submission)) },
            ),
          )

        assertThat(result.isError).isNull()
        assertThat(requests.single().request).isEqualTo(ApplyOperationRequestV1(command))
      }

      test("apply_design_operations says the actor is bound rather than caller-supplied") {
        val apply = adapter.toolDefs().single { it.name == "apply_design_operations" }

        // The description is the only place the wire shape is written down — the schema is an
        // opaque
        // object — so it pins the discriminator, the required clientId, and the bound actorId.
        assertThat(apply.description).contains("Omit `actorId`")
        assertThat(apply.description).contains("\"type\":\"batch\"")
        assertThat(apply.description).contains("`clientId` is required")
      }

      test("rejects nested requester actor spoofing before transport") {
        val spoofed = command.copy(actorId = "agent:someone-else")

        val result =
          requireNotNull(
            adapter.handle(
              "apply_design_operations",
              buildJsonObject {
                put(
                  "submission",
                  json.encodeToJsonElement(DesignSubmissionV1.serializer(), spoofed),
                )
              },
            ),
          )

        assertThat(result.isError).isTrue()
        assertThat(requests).isEmpty()
        assertThat(result.content.single().toString()).contains("must match authenticated actor")
      }

      for ((name, arguments) in
        listOf(
          "open_design" to "{}",
          "render_design" to """{"designId":"design-1"}""",
          "export_svg" to """{"designId":"design-1"}""",
          "export_compose" to """{"designId":"design-1"}""",
          "render_design" to """{"designId":"design-1","revision":-1}""",
          "get_revision_diff" to """{"designId":"design-1","afterSequence":-1}""",
          "get_revision_diff" to """{"designId":"design-1","afterSequence":0,"limit":1001}""",
        )) {
        test("$name rejects $arguments without transport") {
          val result = adapter.handle(name, Json.parseToJsonElement(arguments).jsonObject)
          assertThat(requireNotNull(result).isError).isTrue()
          assertThat(requests).isEmpty()
        }
      }

      test("rejects mismatched response correlation and hides HTTP response bodies") {
        val mismatch =
          UiBuilderMcpAdapter(
            UiBuilderDesignApiClient(
              ACTOR,
              UiBuilderHttpTransport {
                UiBuilderHttpResponse(
                  200,
                  json.encodeToString(
                    HttpResponseEnvelopeV1(
                      requestId = "different-call",
                      response = CatalogsResponseV1(emptyList()),
                    ),
                  ),
                )
              },
              requestId = { "expected-call" },
            ),
          )
        val mismatchResult =
          requireNotNull(mismatch.handle("list_components", JsonObject(emptyMap())))
        assertThat(mismatchResult.isError).isTrue()
        assertThat(mismatchResult.content.single().toString()).contains("did not match")

        val secret = "server-body-must-not-escape"
        val failed =
          UiBuilderMcpAdapter(
            UiBuilderDesignApiClient(
              ACTOR,
              UiBuilderHttpTransport {
                UiBuilderHttpResponse(
                  403,
                  json.encodeToString(
                    HttpResponseEnvelopeV1(
                      requestId = "failed-call",
                      response =
                        ErrorResponseV1(
                          ServiceErrorV1(ServiceErrorCodeV1.FORBIDDEN, message = secret),
                        ),
                    ),
                  ),
                )
              },
              requestId = { "failed-call" },
            ),
          )
        val failedResult = requireNotNull(failed.handle("list_components", JsonObject(emptyMap())))
        assertThat(failedResult.isError).isTrue()
        assertThat(failedResult.content.single().toString()).doesNotContain(secret)
      }

      test("default remote actor is the released grant fingerprint convention") {
        val token = "not-a-real-secret"
        val remote = UiBuilderDesignApiClient.remote("https://preview.example/", token)

        assertThat(remote.actorId).isEqualTo("agent:${AgentGrantProtocol.fingerprintOf(token)}")
      }
    }
}

private const val ACTOR = "agent:0123456789ab"

private val READ_TOOLS = setOf("open_design", "list_components", "get_revision_diff")

private val WRITE_TOOLS = setOf("create_design", "apply_design_operations")

private val EXPORT_TOOLS =
  setOf("render_design", "export_svg", "export_compose") +
    (if (McpBuildFeatures.remoteCompose) setOf("export_design") else emptySet()) +
    if (McpBuildFeatures.remoteCompose && ExportFormatV1.entries.any { it.name == "RC" })
      setOf("export_document")
    else emptySet()

private val json = Json {
  encodeDefaults = true
  explicitNulls = false
  ignoreUnknownKeys = false
}

private val document =
  DesignDocumentV1(
    schema = "compose-preview/ui-builder/v1",
    id = "design-1",
    title = "Test design",
    revision = 0,
    catalogPin = CatalogReferenceV1("m3-catalog", "rev-1", "digest-1", "runtime-1"),
    environment =
      DesignEnvironmentV1(
        widthDp = 360,
        heightDp = 800,
        density = 1.0,
        theme = ThemeV1.LIGHT,
        locale = "en-US",
        fontScale = 1.0,
        layoutDirection = LayoutDirectionV1.LTR,
      ),
    roots = emptyList(),
    nodes = emptyMap(),
  )

private val command =
  DesignCommandV1(
    designId = "design-1",
    operationId = "operation-1",
    actorId = ACTOR,
    clientId = "mcp-test",
    baseRevision = 0,
    operations = emptyList(),
  )

private val revisionArgs = buildJsonObject {
  put("designId", "design-1")
  put("revision", 7)
}

private val remoteComposeOnly =
  if (McpBuildFeatures.remoteCompose) TestConfig else TestConfig.disable()

private val standardBuildOnly =
  if (McpBuildFeatures.remoteCompose) TestConfig.disable() else TestConfig
