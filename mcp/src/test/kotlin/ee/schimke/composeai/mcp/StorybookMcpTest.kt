package ee.schimke.composeai.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.client.WorkspaceId
import ee.schimke.composeai.mcp.protocol.ResourceDescriptor

/** Unit coverage for the pure Storybook-MCP id / resolution adapter ([StorybookMcp]). */
val StorybookMcpTest by testSuite {
  testFixture {
    object {
      val ws = WorkspaceId("demo-1a2b3c4d")

      fun previewUri(module: String, fqn: String, config: String? = null): String =
        PreviewUri(workspaceId = ws, modulePath = module, previewFqn = fqn, config = config).toUri()

      fun resource(uri: String, name: String, description: String?): ResourceDescriptor =
        ResourceDescriptor(
          uri = uri,
          name = name,
          description = description,
          mimeType = "image/png",
        )
    }
  }
    .asContextForEach {
      test("sanitize and to id follow the CSF convention") {
        assertThat(StorybookMcp.sanitize("Red Box")).isEqualTo("red-box")
        assertThat(StorybookMcp.sanitize("com.example/PreviewsKt"))
          .isEqualTo("com-example-previewskt")
        assertThat(StorybookMcp.toId("samples/android/Previews", "Red Box"))
          .isEqualTo("samples-android-previews--red-box")
        // A blank side is dropped rather than leaving a dangling separator.
        assertThat(StorybookMcp.toId("", "Greeting")).isEqualTo("greeting")
      }

      test("stories mint module grouped titles from the uri") {
        val uri = previewUri(":samples:android", "com.example.PreviewsKt.RedBoxPreview")
        val stories = StorybookMcp.stories(listOf(resource(uri, "RedBoxPreview", "Red Box")))
        assertThat(stories).hasSize(1)
        val s = stories.single()
        assertThat(s.title).isEqualTo("samples/android/Previews")
        assertThat(s.name).isEqualTo("Red Box")
        assertThat(s.storyId).isEqualTo("samples-android-previews--red-box")
        assertThat(s.uri).isEqualTo(uri)
        assertThat(s.fqn).isEqualTo("com.example.PreviewsKt.RedBoxPreview")
      }

      test("name falls back to the function and folds in the config variant") {
        // No display name (description == fqn) → the function simple name; config qualifier
        // appended.
        val fqn = "com.example.MainKt.GreetingPreview"
        val uri = previewUri(":app", fqn, config = "Dark")
        val stories = StorybookMcp.stories(listOf(resource(uri, "GreetingPreview", fqn)))
        val s = stories.single()
        assertThat(s.title).isEqualTo("app/Main")
        assertThat(s.name).isEqualTo("GreetingPreview (Dark)")
        assertThat(s.storyId).isEqualTo("app-main--greetingpreview-dark")
      }

      test("colliding slugs get deterministic suffixes and stay one to one") {
        // Two previews in the same file with the same display name derive the same slug; the second
        // gets a deterministic suffix, and each id still round-trips to its own distinct uri.
        val primary = previewUri(":ui", "com.example.ButtonsKt.PrimaryPreview")
        val secondary = previewUri(":ui", "com.example.ButtonsKt.SecondaryPreview")
        val resources =
          listOf(
            resource(primary, "PrimaryPreview", "Button"),
            resource(secondary, "SecondaryPreview", "Button"),
          )
        val stories = StorybookMcp.stories(resources)
        assertThat(stories.map { it.storyId })
          .containsExactly("ui-buttons--button", "ui-buttons--button-2")
          .inOrder()
        assertThat(StorybookMcp.resolveUri("ui-buttons--button", resources)).isEqualTo(primary)
        assertThat(StorybookMcp.resolveUri("ui-buttons--button-2", resources)).isEqualTo(secondary)
      }

      test("resolve uri matches minted ids and the native uri escape hatch") {
        val uri = previewUri(":samples:android", "com.example.PreviewsKt.RedBoxPreview")
        val resources = listOf(resource(uri, "RedBoxPreview", "Red Box"))
        // Minted story id → native uri.
        assertThat(StorybookMcp.resolveUri("samples-android-previews--red-box", resources))
          .isEqualTo(uri)
        // Raw native uri accepted verbatim when it's in the catalog.
        assertThat(StorybookMcp.resolveUri(uri, resources)).isEqualTo(uri)
        // Unknown id / uri not in the catalog → null.
        assertThat(StorybookMcp.resolveUri("no--such", resources)).isNull()
        assertThat(StorybookMcp.resolveUri(previewUri(":other", "com.other.Foo"), resources))
          .isNull()
      }
    }
}
