package no.novari.flyt.conexus.gateway.instance

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import no.novari.flyt.gateway.metadata.model.InstanceMetadataContent
import no.novari.flyt.gateway.metadata.model.InstanceValueMetadata
import no.novari.flyt.gateway.metadata.model.InstanceValueMetadata.Type
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.server.ResponseStatusException

@Service
class ConexusInstanceMetadataValidator(
    @param:Qualifier("intgrConfRestClient")
    private val catalog: RestClient,
) {
    fun validate(
        sourceApplicationId: Long,
        instance: ConexusInstance,
    ): ValidatedConexusInstance {
        val dokumenttype = requireNotNull(instance.dokumenttype)
        val metadata = getLatestMetadata(sourceApplicationId, dokumenttype)
        if (instance.metadataVersion != metadata.version) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "metadataVersion må være ${metadata.version} for denne dokumenttypen",
            )
        }

        val typesByKey =
            metadata.instanceMetadata
                ?.valueFields()
                .orEmpty()
                .associate { it.key to it.type }
        val envelopeValues =
            buildMap {
                put("sourceApplicationInstanceId", requireNotNull(instance.sourceApplicationInstanceId))
                put("dokumenttype", dokumenttype)
                instance.hoveddokument?.let { document ->
                    put("hovedDokumentTittel", requireNotNull(document.tittel))
                    put("hovedDokumentDato", requireNotNull(document.dato))
                    put("hovedDokumentFilnavn", requireNotNull(document.filnavn))
                    put("hovedDokumentMediatype", requireNotNull(document.mediatype))
                }
            }
        val fieldErrors = mutableListOf<String>()
        val values =
            buildMap {
                requireNotNull(instance.felter).forEach { (key, value) ->
                    val error = fieldError(key, value, typesByKey[key])
                    if (error == null) {
                        put(key, requireNotNull(value).asText())
                    } else {
                        fieldErrors.add(error)
                    }
                }
                envelopeValues.forEach { (key, value) ->
                    val type = typesByKey[key] ?: return@forEach
                    if (type != Type.STRING) invalidFields("Metadatafeltet $key må ha typen String")
                    val submitted = put(key, value)
                    if (submitted != null && submitted != value) {
                        fieldErrors.add("felter.$key må samsvare med verdien i instansen")
                    }
                }
            }
        if (fieldErrors.isNotEmpty()) invalidFields(fieldErrors.joinToString(". "))

        val mainDocument =
            instance.hoveddokument?.let { document ->
                val fileKey = fileKey(document, typesByKey, "hoveddokument", defaultKey = "hovedDokumentFil")
                ValidatedConexusDocument(document, fileKey, "hoveddokument")
            }
        return ValidatedConexusInstance(instance, values, mainDocument, validateAttachments(instance, metadata))
    }

    private fun validateAttachments(
        instance: ConexusInstance,
        metadata: RegisteredMetadata,
    ): ValidatedConexusAttachments? {
        val attachments = instance.vedlegg.orEmpty()
        if (attachments.isEmpty()) return null

        val collection =
            metadata.instanceMetadata
                ?.instanceObjectCollectionMetadata
                ?.singleOrNull()
                ?: invalidFields("Vedlegg må være definert som en samling i siste metadataversjon")
        val types = collection.objectMetadata.valueFields().associate { it.key to it.type }
        val documents =
            attachments.mapIndexed { index, item ->
                val document = requireNotNull(item)
                val path = "vedlegg[$index]"
                val fileKey = fileKey(document, types, path)
                val values =
                    mapOf(
                        "tittel" to requireNotNull(document.tittel),
                        "dato" to requireNotNull(document.dato),
                        "filnavn" to requireNotNull(document.filnavn),
                        "mediatype" to requireNotNull(document.mediatype),
                    ).filterKeys { types[it] == Type.STRING }
                ValidatedConexusDocument(document, fileKey, path, values)
            }
        return ValidatedConexusAttachments(collection.key, documents)
    }

    private fun fileKey(
        document: ConexusDokument,
        types: Map<String, Type>,
        path: String,
        defaultKey: String? = null,
    ): String {
        val key =
            document.feltId
                ?: defaultKey?.takeIf { types[it] == Type.FILE }
                ?: types.entries.singleOrNull { it.value == Type.FILE }?.key
        if (key == null || types[key] != Type.FILE) {
            invalidFields("$path.feltId må vise til et entydig File-felt i siste metadataversjon")
        }
        return key
    }

    private fun getLatestMetadata(
        sourceApplicationId: Long,
        dokumenttype: String,
    ): RegisteredMetadata =
        try {
            catalog
                .get()
                .uri(
                    "/metadata?sourceApplicationId={id}&sourceApplicationIntegrationId={dokumenttype}",
                    sourceApplicationId,
                    dokumenttype,
                ).retrieve()
                .body(RegisteredMetadata::class.java)
                ?.takeIf { it.version > 0 }
                ?: throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Ugyldig metadataversjon i svaret fra Flyt")
        } catch (_: HttpClientErrorException.NotFound) {
            invalidFields("Det finnes ingen registrerte metadata for dokumenttypen")
        } catch (_: RestClientException) {
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Kunne ikke hente siste metadataversjon")
        }

    private fun InstanceMetadataContent.valueFields(): List<InstanceValueMetadata> =
        instanceValueMetadata + categories.flatMap { it.content.valueFields() }

    private fun fieldError(
        key: String,
        value: JsonNode?,
        type: Type?,
    ): String? =
        when (type) {
            Type.STRING -> if (value?.isTextual == true) null else "felter.$key må være en tekstverdi"
            // The shared catalog can return Boolean fields from metadata registered outside this gateway.
            Type.BOOLEAN -> "felter.$key har en felttype som Conexus-gatewayen ikke støtter"
            Type.FILE -> "felter.$key må sendes som dokument"
            null -> "felter.$key finnes ikke i siste metadataversjon"
        }

    private fun invalidFields(message: String): Nothing =
        throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RegisteredMetadata(
        val version: Long,
        val instanceMetadata: InstanceMetadataContent? = null,
    )
}

data class ValidatedConexusInstance(
    val request: ConexusInstance,
    val values: Map<String, String>,
    val mainDocument: ValidatedConexusDocument?,
    val attachments: ValidatedConexusAttachments?,
)

data class ValidatedConexusAttachments(
    val key: String,
    val documents: List<ValidatedConexusDocument>,
)

data class ValidatedConexusDocument(
    val document: ConexusDokument,
    val fileKey: String,
    val partName: String,
    val values: Map<String, String> = emptyMap(),
)
