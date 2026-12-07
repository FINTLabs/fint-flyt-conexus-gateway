package no.novari.flyt.conexus.gateway.instance

import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.ConstraintViolation
import jakarta.validation.Validator
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.stereotype.Component
import org.springframework.util.unit.DataSize
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.Base64Variants
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.exc.JacksonIOException
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.deser.std.StdScalarDeserializer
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
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

    fun <T> withInstance(
        request: HttpServletRequest,
        process: (ConexusInstance) -> T,
    ): T =
        StagedConexusDocuments(fileLimit).use { documents ->
            val instance = read(request, documents)
            val errors = validator.validate(instance).map(::validationMessage).sorted()
            if (errors.isNotEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, errors.joinToString(". "))
            process(instance)
        }

    private fun validationMessage(error: ConstraintViolation<ConexusInstance>): String {
        val path = error.propertyPath.toString()
        if (path.startsWith("hoveddokument.") || path.startsWith("vedlegg[")) {
            val field = if (path.endsWith(".datoGyldig")) path.removeSuffix("Gyldig") else path
            return "$field ${error.message}"
        }
        return error.message
    }

    private fun read(
        request: HttpServletRequest,
        documents: StagedConexusDocuments,
    ): ConexusInstance {
        val input = ServletServerHttpRequest(request)
        return try {
            val body = BoundedRequestBody(input.body, requestLimit)
            reader
                .withAttribute(StagedConexusDocuments::class.java, documents)
                .readValue<ConexusInstance?>(body)
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Instansforespørselen må inneholde et JSON-objekt",
                )
        } catch (e: JacksonException) {
            // Jackson 3 wraps exceptions from deserializers and the bounded stream in unchecked JacksonExceptions.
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
        val field =
            parser
                .streamReadContext()
                .pathAsPointer()
                .toString()
                .removePrefix("/")
                .replace(attachmentIndex, "[$1]")
                .replace('/', '.')
        if (!parser.hasToken(JsonToken.VALUE_STRING)) throw invalidBase64(field)
        val documents = context.getAttribute(StagedConexusDocuments::class.java) as StagedConexusDocuments
        return try {
            documents.decode(parser, field)
        } catch (_: StreamReadException) {
            throw invalidBase64(field)
        } catch (_: IllegalArgumentException) {
            throw invalidBase64(field)
        }
    }

    private fun invalidBase64(field: String) =
        ResponseStatusException(HttpStatus.BAD_REQUEST, "$field må inneholde gyldig base64")

    private companion object {
        val attachmentIndex = Regex("/([0-9]+)(?=/)")
    }
}

private class StagedConexusDocuments(
    private val fileLimit: DataSize,
) : AutoCloseable {
    private val paths = mutableListOf<Path>()

    fun decode(
        parser: JsonParser,
        field: String,
    ): Path {
        val file =
            try {
                Files.createTempFile("conexus-", ".pdf")
            } catch (_: IOException) {
                throw stagingFailure()
            }
        paths.add(file)

        val bytes =
            try {
                Files.newOutputStream(file).use {
                    parser.readBinaryValue(
                        Base64Variants.MIME_NO_LINEFEEDS.withPaddingAllowed(),
                        BoundedDocument(it, fileLimit, field),
                    )
                }
            } catch (e: StreamReadException) {
                throw e
            } catch (_: JacksonIOException) {
                throw stagingFailure()
            } catch (_: IOException) {
                throw stagingFailure()
            }
        if (bytes == 0) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "$field kan ikke være tom")
        }
        return file
    }

    private fun stagingFailure() =
        ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Kunne ikke mellomlagre dokumentet")

    override fun close() {
        paths.forEach { path ->
            try {
                Files.deleteIfExists(path)
            } catch (e: IOException) {
                logger.warn("Kunne ikke slette midlertidig Conexus-fil", e)
            }
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(StagedConexusDocuments::class.java)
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
    private val field: String,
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
                "$field overskrider filgrensen",
            )
        }
    }
}
