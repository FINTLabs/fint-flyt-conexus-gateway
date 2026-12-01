package no.novari.flyt.conexus.gateway.instance

import no.novari.flyt.gateway.instance.MultipartInstanceMapper
import no.novari.flyt.gateway.instance.model.MultipartFileReference
import no.novari.flyt.gateway.instance.model.instance.InstanceObject
import org.springframework.http.MediaType
import org.springframework.web.multipart.MultipartFile
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

class ConexusInstanceMapper : MultipartInstanceMapper<ValidatedConexusInstance> {
    override fun map(
        sourceApplicationId: Long,
        incomingInstance: ValidatedConexusInstance,
        persistFile: (MultipartFileReference) -> UUID,
    ): InstanceObject {
        val mainDocumentValues = incomingInstance.mainDocument?.let { mapDocument(it, persistFile) }.orEmpty()
        val attachments = mutableMapOf<String, Collection<InstanceObject>>()
        incomingInstance.attachments?.let { collection ->
            attachments[collection.key] =
                collection.documents.map { document ->
                    InstanceObject(valuePerKey = mapDocument(document, persistFile))
                }
        }

        return InstanceObject(
            valuePerKey = incomingInstance.values + mainDocumentValues,
            objectCollectionPerKey = attachments,
        )
    }

    private fun mapDocument(
        document: ValidatedConexusDocument,
        persistFile: (MultipartFileReference) -> UUID,
    ): Map<String, String> {
        val filnavn = requireNotNull(document.document.filnavn)
        val mediatype = requireNotNull(document.document.mediatype)
        val fileId =
            persistFile(
                MultipartFileReference(
                    partName = document.partName,
                    fileName = filnavn,
                    type = MediaType.parseMediaType(mediatype),
                    encoding = "UTF-8",
                ),
            )

        return document.values + (document.fileKey to fileId.toString())
    }
}

internal class ConexusMultipartFile(
    document: ValidatedConexusDocument,
) : MultipartFile {
    private val partName = document.partName
    private val path = requireNotNull(document.document.filBase64)
    private val filename = requireNotNull(document.document.filnavn)
    private val mediaType = requireNotNull(document.document.mediatype)

    override fun getName() = partName

    override fun getOriginalFilename() = filename

    override fun getContentType() = mediaType

    override fun isEmpty() = size == 0L

    override fun getSize() = Files.size(path)

    override fun getBytes() = Files.readAllBytes(path)

    override fun getInputStream() = Files.newInputStream(path)

    override fun transferTo(destination: File) {
        Files.copy(path, destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
