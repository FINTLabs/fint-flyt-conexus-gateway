package no.novari.flyt.conexus.gateway

import tools.jackson.core.util.DefaultIndenter
import tools.jackson.core.util.DefaultPrettyPrinter
import tools.jackson.core.util.Separators
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

private val OPEN_API_FILE: Path = Path.of("docs/openapi.json")

private val prettyPrinter =
    DefaultPrettyPrinter(
        Separators
            .createDefaultInstance()
            .withObjectNameValueSpacing(Separators.Spacing.AFTER)
            .withObjectEmptySeparator("")
            .withArrayEmptySeparator(""),
    ).withArrayIndenter(DefaultIndenter("  ", "\n"))
        .withObjectIndenter(DefaultIndenter("  ", "\n"))

/**
 * Keeps docs/openapi.json, which fint-flyt-architecture builds the API documentation from, equal to the document the
 * app serves. `servers` comes from the request and context path, so it is left out to keep the file the same for
 * every tenant. When the file differs, it is rewritten and the test fails, so the new file gets committed.
 */
fun assertOpenApiFileIsUpToDate(apiDocs: String) {
    val mapper = JsonMapper.shared()
    val document = mapper.readTree(apiDocs) as ObjectNode
    document.remove("servers")
    val expected = mapper.writer().with(prettyPrinter).writeValueAsString(document) + "\n"

    if (Files.exists(OPEN_API_FILE) && Files.readString(OPEN_API_FILE) == expected) return
    Files.createDirectories(OPEN_API_FILE.parent)
    Files.writeString(OPEN_API_FILE, expected)
    throw AssertionError("$OPEN_API_FILE was out of date and has been updated. Commit it.")
}
