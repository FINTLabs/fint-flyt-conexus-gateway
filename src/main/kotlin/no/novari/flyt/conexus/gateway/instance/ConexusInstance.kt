package no.novari.flyt.conexus.gateway.instance

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import no.novari.flyt.conexus.gateway.JsonText
import no.novari.flyt.conexus.gateway.metadata.MetadataVersionDeserializer
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeParseException

data class ConexusInstance(
    @field:JsonText
    @field:NotNull(message = "sourceApplicationInstanceId er påkrevd")
    @field:Pattern(
        regexp = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
        message = "sourceApplicationInstanceId må være en GUID",
    )
    @field:Schema(format = "uuid")
    val sourceApplicationInstanceId: String? = null,
    @field:JsonText
    @field:NotBlank(message = "dokumenttype er påkrevd og må ha en verdi")
    val dokumenttype: String? = null,
    @field:JsonDeserialize(using = MetadataVersionDeserializer::class)
    @field:NotNull(message = "metadataVersion er påkrevd")
    @field:Positive(message = "metadataVersion må være et positivt heltall")
    val metadataVersion: Long? = null,
    @field:NotNull(
        message = "felter er påkrevd. Send feltverdiene i et JSON-objekt med felt-ID-ene fra metadata som nøkler.",
    )
    @field:Schema(description = "Feltverdier med ID-er fra siste metadataversjon.")
    val felter: Map<String, JsonNode?>? = null,
    @field:Valid
    val hoveddokument: ConexusDokument? = null,
    @field:Valid
    val vedlegg: List<ConexusDokument?>? = null,
) {
    @JsonIgnore
    @AssertTrue(message = "vedlegg må inneholde dokumentobjekter")
    fun isVedleggGyldig(): Boolean = vedlegg.orEmpty().none { it == null }
}

data class ConexusDokument(
    @field:JsonText
    @field:Schema(description = "ID for filfeltet i metadata. Kan utelates ved entydig filfelt.")
    val feltId: String? = null,
    @field:JsonText
    @field:NotNull(message = "er påkrevd")
    val tittel: String? = null,
    @field:JsonText
    @field:NotNull(message = "er påkrevd")
    @field:Schema(format = "date")
    val dato: String? = null,
    @field:JsonText
    @field:NotNull(message = "er påkrevd")
    val filnavn: String? = null,
    @field:JsonText
    @field:NotNull(message = "er påkrevd")
    @field:Pattern(regexp = "application/pdf", message = "må være application/pdf")
    val mediatype: String? = null,
    @field:JsonDeserialize(using = ConexusBase64Deserializer::class)
    @field:NotNull(message = "er påkrevd")
    @field:Schema(type = "string", format = "byte", description = "Dokumentet som base64-kodet PDF/A.")
    val filBase64: Path? = null,
) {
    @JsonIgnore
    @AssertTrue(message = "må være en gyldig ISO 8601-dato")
    fun isDatoGyldig(): Boolean {
        val verdi = dato ?: return true
        return try {
            LocalDate.parse(verdi)
            true
        } catch (_: DateTimeParseException) {
            false
        }
    }
}
