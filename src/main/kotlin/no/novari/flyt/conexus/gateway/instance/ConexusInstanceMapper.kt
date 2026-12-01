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

private const val MAIN_DOCUMENT_PART = "hoveddokument"

class ConexusInstanceMapper : MultipartInstanceMapper<ValidatedConexusInstance> {
    override fun map(
        sourceApplicationId: Long,
        incomingInstance: ValidatedConexusInstance,
        persistFile: (MultipartFileReference) -> UUID,
    ): InstanceObject {
        val hoveddokument = requireNotNull(incomingInstance.request.hoveddokument)
        val filnavn = requireNotNull(hoveddokument.filnavn)
        val mediatype = requireNotNull(hoveddokument.mediatype)
        val fileId =
            persistFile(
                MultipartFileReference(
                    partName = MAIN_DOCUMENT_PART,
                    fileName = filnavn,
                    type = MediaType.parseMediaType(mediatype),
                    encoding = "UTF-8",
                ),
            )

        return InstanceObject(
            valuePerKey = incomingInstance.values + (incomingInstance.fileKey to fileId.toString()),
        )
    }
}

internal class ConexusMultipartFile(
    document: ConexusHoveddokument,
) : MultipartFile {
    private val path = requireNotNull(document.filBase64)
    private val filename = requireNotNull(document.filnavn)
    private val mediaType = requireNotNull(document.mediatype)

    override fun getName() = MAIN_DOCUMENT_PART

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
