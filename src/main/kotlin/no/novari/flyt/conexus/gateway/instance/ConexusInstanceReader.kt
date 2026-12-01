package no.novari.flyt.conexus.gateway.instance

import com.fasterxml.jackson.core.Base64Variants
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Validator
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.stereotype.Component
import org.springframework.util.unit.DataSize
import org.springframework.web.server.ResponseStatusException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

@Component
class ConexusInstanceReader(
    objectMapper: ObjectMapper,
    private val validator: Validator,
    @Value("\${novari.flyt.conexus.max-file-size:200MB}") private val fileLimit: DataSize,
    @Value("\${novari.flyt.gateway-starter.max-request-size}") private val requestLimit: DataSize,
) {
    private val reader =
        objectMapper
            .readerFor(ConexusInstance::class.java)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun <T> withInstance(
        request: HttpServletRequest,
        process: (ConexusInstance) -> T,
    ): T =
        StagedConexusDocument(fileLimit).use { document ->
            val instance = read(request, document)
            val errors = validator.validate(instance).map { it.message }.sorted()
            if (errors.isNotEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, errors.joinToString(". "))
            process(instance)
        }

    private fun read(
        request: HttpServletRequest,
        document: StagedConexusDocument,
    ): ConexusInstance {
        val input = ServletServerHttpRequest(request)
        return try {
            val body = BoundedRequestBody(input.body, requestLimit)
            reader
                .withAttribute(StagedConexusDocument::class.java, document)
                .readValue<ConexusInstance?>(body)
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Instansforespørselen må inneholde et JSON-objekt",
                )
        } catch (e: IOException) {
            val statusException =
                generateSequence<Throwable>(e) { it.cause }
                    .filterIsInstance<ResponseStatusException>()
                    .firstOrNull()
            if (statusException != null) throw statusException
            throw HttpMessageNotReadableException("Ugyldig instansforespørsel", e, input)
        }
    }
}

internal class ConexusBase64Deserializer : StdScalarDeserializer<Path>(Path::class.java) {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): Path {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            throw invalidBase64()
        }
        val document = context.getAttribute(StagedConexusDocument::class.java) as StagedConexusDocument
        return try {
            document.decode(parser)
        } catch (_: JsonParseException) {
            throw invalidBase64()
        } catch (_: IllegalArgumentException) {
            throw invalidBase64()
        }
    }

    private fun invalidBase64() =
        ResponseStatusException(HttpStatus.BAD_REQUEST, "hoveddokument.filBase64 må inneholde gyldig base64")
}

private class StagedConexusDocument(
    private val fileLimit: DataSize,
) : AutoCloseable {
    private var path: Path? = null

    fun decode(parser: JsonParser): Path {
        if (path != null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "hoveddokument.filBase64 kan bare oppgis én gang")
        }
        val file =
            try {
                Files.createTempFile("conexus-", ".pdf")
            } catch (_: IOException) {
                throw stagingFailure()
            }
        path = file

        val bytes =
            try {
                Files.newOutputStream(file).use {
                    parser.readBinaryValue(
                        Base64Variants.MIME_NO_LINEFEEDS.withPaddingAllowed(),
                        BoundedDocument(it, fileLimit),
                    )
                }
            } catch (e: JsonParseException) {
                throw e
            } catch (_: IOException) {
                throw stagingFailure()
            }
        if (bytes == 0) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "hoveddokument.filBase64 kan ikke være tom")
        }
        return file
    }

    private fun stagingFailure() =
        ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Kunne ikke mellomlagre hoveddokumentet")

    override fun close() {
        try {
            path?.let { Files.deleteIfExists(it) }
        } catch (e: IOException) {
            logger.warn("Kunne ikke slette midlertidig Conexus-fil", e)
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(StagedConexusDocument::class.java)
    }
}

private class BoundedRequestBody(
    input: InputStream,
    private val limit: DataSize,
) : FilterInputStream(input) {
    private var remaining = limit.toBytes()

    override fun read(): Int = super.read().also { if (it >= 0) countBytes(1) }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = super.read(buffer, offset, length).also { if (it > 0) countBytes(it) }

    private fun countBytes(bytes: Int) {
        remaining -= bytes
        if (remaining < 0) {
            throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Instansforespørselen er for stor")
        }
    }
}

private class BoundedDocument(
    private val output: OutputStream,
    private val limit: DataSize,
) : OutputStream() {
    private var remaining = limit.toBytes()

    override fun write(value: Int) {
        countBytes(1)
        output.write(value)
    }

    override fun write(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        countBytes(length)
        output.write(buffer, offset, length)
    }

    private fun countBytes(bytes: Int) {
        remaining -= bytes
        if (remaining < 0) {
            throw ResponseStatusException(
                HttpStatus.PAYLOAD_TOO_LARGE,
                "Hoveddokumentet overskrider filgrensen",
            )
        }
    }
}
