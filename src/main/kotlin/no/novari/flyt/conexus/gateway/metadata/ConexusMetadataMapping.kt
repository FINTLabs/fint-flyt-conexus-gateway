package no.novari.flyt.conexus.gateway.metadata

import no.novari.flyt.gateway.metadata.IntegrationMetadataMapper
import no.novari.flyt.gateway.metadata.IntegrationMetadataValidator
import no.novari.flyt.gateway.metadata.model.InstanceMetadataCategory
import no.novari.flyt.gateway.metadata.model.InstanceMetadataContent
import no.novari.flyt.gateway.metadata.model.InstanceObjectCollectionMetadata
import no.novari.flyt.gateway.metadata.model.InstanceValueMetadata
import no.novari.flyt.gateway.metadata.model.IntegrationMetadata
import org.springframework.stereotype.Service

private val MAIN_DOCUMENT_KEYS =
    setOf(
        "hovedDokumentTittel",
        "hovedDokumentDato",
        "hovedDokumentFilnavn",
        "hovedDokumentMediatype",
        "hovedDokumentFil",
    )

@Service
class ConexusMetadataMapper : IntegrationMetadataMapper<ConexusMetadata> {
    override fun toIntegrationMetadata(
        sourceApplicationId: Long,
        incomingMetadata: ConexusMetadata,
    ): IntegrationMetadata {
        val metadata = requireNotNull(incomingMetadata.metadata)
        val (mainDocument, other) =
            requireNotNull(incomingMetadata.elements)
                .map { toValueMetadata(requireNotNull(it)) }
                .partition { it.key in MAIN_DOCUMENT_KEYS }

        return IntegrationMetadata(
            sourceApplicationId = sourceApplicationId,
            sourceApplicationIntegrationId = requireNotNull(metadata.dokumenttype),
            sourceApplicationIntegrationUri = null,
            integrationDisplayName = requireNotNull(metadata.integrationDisplayName),
            version = requireNotNull(metadata.version),
            instanceMetadata =
                InstanceMetadataContent(
                    instanceValueMetadata = other,
                    instanceObjectCollectionMetadata =
                        listOfNotNull(incomingMetadata.vedlegg?.let(::toAttachmentMetadata)),
                    categories =
                        if (mainDocument.isEmpty()) {
                            emptyList()
                        } else {
                            listOf(
                                InstanceMetadataCategory(
                                    displayName = "Hoveddokument",
                                    content = InstanceMetadataContent(instanceValueMetadata = mainDocument),
                                ),
                            )
                        },
                ),
        )
    }

    private fun toAttachmentMetadata(collection: ConexusAttachmentMetadata): InstanceObjectCollectionMetadata {
        val elements = requireNotNull(collection.elements)
        return InstanceObjectCollectionMetadata(
            key = requireNotNull(collection.id),
            displayName = requireNotNull(collection.displayName),
            objectMetadata =
                InstanceMetadataContent(
                    instanceValueMetadata = elements.map { toValueMetadata(requireNotNull(it)) },
                ),
        )
    }

    private fun toValueMetadata(element: ConexusMetadataElement): InstanceValueMetadata =
        InstanceValueMetadata(
            key = requireNotNull(element.id),
            displayName = requireNotNull(element.displayName),
            type = if (element.type == "File") InstanceValueMetadata.Type.FILE else InstanceValueMetadata.Type.STRING,
        )
}

@Service
class ConexusMetadataValidator : IntegrationMetadataValidator<ConexusMetadata> {
    override fun validate(incomingMetadata: ConexusMetadata): List<String>? =
        buildList {
            val elements = incomingMetadata.elements.orEmpty()
            val attachments = incomingMetadata.vedlegg
            addAll(validateElements("elements", elements))
            if (attachments != null) {
                if (elements.any { it?.id == attachments.id }) add("vedlegg.id dupliserer en felt-ID i elements")
                addAll(validateElements("vedlegg.elements", attachments.elements.orEmpty()))
            }
        }.takeIf { it.isNotEmpty() }

    private fun validateElements(
        path: String,
        elements: List<ConexusMetadataElement?>,
    ): List<String> =
        buildList {
            val seen = mutableSetOf<String>()
            elements.forEachIndexed { index, element ->
                if (element == null) {
                    add("$path[$index] må være en feltdefinisjon")
                    return@forEachIndexed
                }
                val id = element.id
                if (id != null && !seen.add(id)) add("$path[$index].id dupliserer $id")
                if (element.type != "String" && element.type != "File") {
                    add("$path[$index].type må være String eller File")
                }
            }
        }
}
