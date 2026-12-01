package no.novari.flyt.conexus.gateway.instance

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import jakarta.servlet.http.HttpServletRequest
import no.novari.flyt.conexus.gateway.BEARER_AUTH
import no.novari.flyt.gateway.instance.HistoryClient
import no.novari.flyt.gateway.instance.MultipartInstanceProcessor
import no.novari.flyt.gateway.instance.error.ErrorResponse
import no.novari.flyt.webresourceserver.UrlPaths.EXTERNAL_API
import no.novari.flyt.webresourceserver.security.client.sourceapplication.SourceApplicationAuthorizationService
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClientException
import org.springframework.web.server.ResponseStatusException
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

@SecurityRequirement(name = BEARER_AUTH)
@RestController
@RequestMapping("$EXTERNAL_API/conexus/instances")
class ConexusInstanceController(
    private val instanceProcessor: MultipartInstanceProcessor<ValidatedConexusInstance>,
    private val metadataValidator: ConexusInstanceMetadataValidator,
    private val sourceApplicationAuthorizationService: SourceApplicationAuthorizationService,
    private val historyClient: HistoryClient,
    private val instanceReader: ConexusInstanceReader,
) {
    @Operation(
        summary = "Hent saksnummer for en instans",
        description = "Returnerer saksnummeret i arkivet når det er tilgjengelig for instansen.",
        responses = [
            ApiResponse(responseCode = "200", description = "Saksnummer funnet."),
            ApiResponse(responseCode = "401", description = "Mangler gyldig tilgangstoken.", content = [Content()]),
            ApiResponse(responseCode = "403", description = "Mangler kildetilgang.", content = [Content()]),
            ApiResponse(
                responseCode = "404",
                description = "Ingen saksreferanse er tilgjengelig for instansen.",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_JSON_VALUE,
                        schema = Schema(implementation = ErrorResponse::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "502",
                description = "Oppslag i historikktjenesten feilet.",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_JSON_VALUE,
                        schema = Schema(implementation = ErrorResponse::class),
                    ),
                ],
            ),
        ],
    )
    @GetMapping("/{sourceApplicationInstanceId}/status", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getCaseStatus(
        @Parameter(hidden = true) authentication: Authentication,
        @PathVariable sourceApplicationInstanceId: String,
    ): ConexusCaseStatus {
        val sourceApplicationId = sourceApplicationAuthorizationService.getSourceApplicationId(authentication)
        val archiveCaseId =
            try {
                historyClient.getArchiveInstanceId(sourceApplicationId, sourceApplicationInstanceId)
            } catch (_: RestClientException) {
                throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Kunne ikke slå opp saksnummer i Flyt")
            }
        return archiveCaseId
            ?.takeIf { it.isNotBlank() }
            ?.let(::ConexusCaseStatus)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Fant ikke saksnummer for instansen")
    }

    @Operation(
        summary = "Send inn en instans til arkivering",
        description =
            "Bruk felt-ID-er fra siste metadataversjon. Hoveddokument og vedlegg er valgfrie. " +
                "Hver fil kan være opptil 200 MiB, og hele JSON-forespørselen kan være opptil 500 MiB.",
        requestBody =
            OpenApiRequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_JSON_VALUE,
                        schema = Schema(implementation = ConexusInstance::class),
                        examples = [
                            ExampleObject(
                                name = "Kartlegging",
                                description = "Syntetiske testdata med forkortet filinnhold.",
                                value = INSTANCE_EXAMPLE,
                            ),
                        ],
                    ),
                ],
            ),
        responses = [
            ApiResponse(responseCode = "202", description = "Instansen er akseptert for behandling."),
            ApiResponse(responseCode = "400", description = "Ugyldig JSON eller feltverdi."),
            ApiResponse(responseCode = "401", description = "Mangler gyldig tilgangstoken."),
            ApiResponse(responseCode = "403", description = "Kildeapplikasjonen har ikke tilgang."),
            ApiResponse(responseCode = "409", description = "metadataVersion samsvarer ikke med siste versjon."),
            ApiResponse(responseCode = "413", description = "En fil eller hele forespørselen er for stor."),
            ApiResponse(
                responseCode = "422",
                description = "Ugyldige felt, manglende metadata eller inaktiv integrasjon.",
            ),
            ApiResponse(responseCode = "500", description = "Filopplasting eller videresending feilet."),
            ApiResponse(responseCode = "502", description = "Oppslag av siste metadataversjon feilet."),
        ],
    )
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun postInstance(
        request: HttpServletRequest,
        @Parameter(hidden = true) authentication: Authentication,
    ): ResponseEntity<Void> {
        val sourceApplicationId = sourceApplicationAuthorizationService.getSourceApplicationId(authentication)
        return instanceReader.withInstance(request) { instance ->
            val validatedInstance = metadataValidator.validate(sourceApplicationId, instance)
            val attachments = validatedInstance.attachments?.documents.orEmpty()
            val documents = listOfNotNull(validatedInstance.mainDocument) + attachments
            val files = documents.map(::ConexusMultipartFile)
            instanceProcessor.processInstance(sourceApplicationId, validatedInstance, files)
        }
    }

    private companion object {
        private const val INSTANCE_EXAMPLE = """
            {
              "sourceApplicationInstanceId": "5a0d2892-9a48-4bef-ae6a-ef8f90bfbe42",
              "dokumenttype": "kartlegging",
              "metadataVersion": 1,
              "felter": {
                "elevFnr": "test-identifikator",
                "elevNavn": "Test Elev",
                "elevId": "134",
                "skoleOrgnr": "901234567",
                "skoleNavn": "Testskolen",
                "sakNokkel": "assessment-901234567-134"
              },
              "hoveddokument": {
                "tittel": "Kartlegging",
                "dato": "2026-06-14",
                "filnavn": "kartlegging.pdf",
                "mediatype": "application/pdf",
                "filBase64": "JVBERi0="
              }
            }
        """
    }
}

data class ConexusCaseStatus(
    @field:Schema(example = "2026/456")
    val archiveCaseId: String,
)
