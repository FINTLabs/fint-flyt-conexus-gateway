package no.novari.flyt.conexus.gateway

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.swagger.v3.oas.annotations.Operation
import no.novari.flyt.conexus.gateway.instance.ConexusInstanceController
import no.novari.flyt.conexus.gateway.instance.ConexusInstanceMetadataValidator
import no.novari.flyt.conexus.gateway.instance.ConexusInstanceProcessorConfiguration
import no.novari.flyt.conexus.gateway.instance.ConexusInstanceReader
import no.novari.flyt.conexus.gateway.metadata.ConexusMetadata
import no.novari.flyt.conexus.gateway.metadata.ConexusMetadataController
import no.novari.flyt.conexus.gateway.metadata.ConexusMetadataMapper
import no.novari.flyt.conexus.gateway.metadata.ConexusMetadataValidator
import no.novari.flyt.gateway.instance.HistoryClient
import no.novari.flyt.gateway.instance.InstanceProcessorFactoryService
import no.novari.flyt.gateway.instance.IntgrConfClient
import no.novari.flyt.gateway.instance.error.GlobalExceptionHandler
import no.novari.flyt.gateway.instance.kafka.InstanceErrorEventProducerService
import no.novari.flyt.gateway.instance.kafka.ReceivedInstanceEventProducerService
import no.novari.flyt.gateway.instance.model.instance.InstanceObject
import no.novari.flyt.gateway.instance.validation.InstanceValidationService
import no.novari.flyt.gateway.metadata.model.InstanceValueMetadata
import no.novari.flyt.gateway.metadata.model.IntegrationMetadata
import no.novari.flyt.kafka.instanceflow.headers.InstanceFlowHeaders
import no.novari.flyt.webresourceserver.security.client.sourceapplication.SourceApplicationAuthorizationService
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.http.client.MockClientHttpRequest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.ResponseCreator
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup
import org.springframework.util.unit.DataSize
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean
import org.springframework.web.client.RestClient
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class ConexusApiTest {
    private val objectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())
    private val validator = LocalValidatorFactoryBean().apply { afterPropertiesSet() }
    private val authentication =
        UsernamePasswordAuthenticationToken.authenticated(
            "conexus-test-client",
            null,
            emptyList(),
        )

    private var publishedHeaders: InstanceFlowHeaders? = null
    private var publishedInstance: InstanceObject? = null
    private var registeredMetadata: IntegrationMetadata? = null
    private val instanceProducer =
        mock(ReceivedInstanceEventProducerService::class.java) { invocation ->
            if (invocation.method.name == "publish") {
                publishedHeaders = invocation.getArgument(0)
                publishedInstance = invocation.getArgument(1)
            }
            null
        }
    private val authorizationService =
        mock(SourceApplicationAuthorizationService::class.java).also {
            `when`(it.getSourceApplicationId(authentication)).thenReturn(117L)
        }
    private val catalogBuilder = RestClient.builder().baseUrl("http://catalog/beta/innlandetfylke-no/api/intern-klient")
    private val catalog = MockRestServiceServer.bindTo(catalogBuilder).build()
    private val catalogClient = catalogBuilder.build()
    private val historyBuilder = RestClient.builder().baseUrl("http://history/api/intern-klient")
    private val history = MockRestServiceServer.bindTo(historyBuilder).build()
    private val fileBuilder = RestClient.builder()
    private val files = MockRestServiceServer.bindTo(fileBuilder).build()
    private val fileAuthorization =
        OAuth2AuthorizedClientManager { request ->
            assertEquals("file-service", request.clientRegistrationId)
            mock(OAuth2AuthorizedClient::class.java).also {
                `when`(it.accessToken).thenReturn(
                    OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "file-token", null, null),
                )
            }
        }
    private val instanceReader =
        ConexusInstanceReader(objectMapper, validator, DataSize.ofBytes(5), DataSize.ofKilobytes(2))
    private val processorConfiguration = ConexusInstanceProcessorConfiguration()
    private val instanceProcessor =
        processorConfiguration.conexusInstanceProcessor(
            InstanceProcessorFactoryService(
                IntgrConfClient(catalogClient),
                InstanceValidationService(validator),
                instanceProducer,
                mock(InstanceErrorEventProducerService::class.java),
                authorizationService,
                processorConfiguration.streamingFileClient(fileBuilder, fileAuthorization, "http://file-service"),
            ),
        )
    private val metadataController =
        ConexusMetadataController(
            catalogClient,
            authorizationService,
            ConexusMetadataMapper(),
            ConexusMetadataValidator(),
        )
    private val mvc =
        standaloneSetup(
            ConexusInstanceController(
                instanceProcessor,
                ConexusInstanceMetadataValidator(catalogClient),
                authorizationService,
                HistoryClient(historyBuilder.build()),
                instanceReader,
            ),
            metadataController,
        ).setControllerAdvice(GlobalExceptionHandler())
            .setMessageConverters(MappingJackson2HttpMessageConverter(objectMapper))
            .setValidator(validator)
            .build()

    @AfterEach
    fun closeValidator() = validator.close()

    @Test
    fun `returns the archive case ID for the authenticated source application and instance`() {
        expectCaseStatus(withSuccess("2026/456", MediaType.TEXT_PLAIN))

        mvc
            .perform(caseStatusRequest())
            .andExpect(status().isOk)
            .andExpect(content().json("""{"archiveCaseId":"2026/456"}"""))

        history.verify()
        verify(authorizationService).getSourceApplicationId(authentication)
    }

    @ParameterizedTest
    @CsvSource("404, 404", "204, 404", "503, 502")
    fun `distinguishes missing case status from a history service failure`(
        historyStatus: Int,
        gatewayStatus: Int,
    ) {
        expectCaseStatus(withStatus(HttpStatus.valueOf(historyStatus)))

        mvc.perform(caseStatusRequest()).andExpect(status().`is`(gatewayStatus))

        history.verify()
    }

    @Test
    fun `uploads the main document and sends the mapped instance with its source IDs`() {
        expectMetadataLookup()
        expectIntegration()
        expectUpload()

        mvc
            .perform(jsonPost(INSTANCES, INSTANCE))
            .andExpect(status().isAccepted)

        catalog.verify()
        files.verify()
        verify(authorizationService).getSourceApplicationId(authentication)
        val headers = requireNotNull(publishedHeaders)
        assertEquals(117L, headers.sourceApplicationId)
        assertEquals("kartlegging", headers.sourceApplicationIntegrationId)
        assertEquals(INSTANCE_ID, headers.sourceApplicationInstanceId)
        assertEquals(9L, headers.integrationId)
        assertEquals(listOf(FILE_ID), headers.fileIds)
        assertEquals(
            mapOf(
                "sourceApplicationInstanceId" to INSTANCE_ID,
                "dokumenttype" to "kartlegging",
                "elevFnr" to "CONEXUS-TEST-ID",
                "elevNavn" to "Test Elev",
                "elevId" to "134",
                "skoleOrgnr" to "012345678",
                "skoleNavn" to "Testskolen",
                "sakNokkel" to "test-012345678-134",
                "hovedDokumentTittel" to "Kartlegging",
                "hovedDokumentDato" to "2026-06-14",
                "hovedDokumentFilnavn" to "kartlegging.pdf",
                "hovedDokumentMediatype" to "application/pdf",
                "hovedDokumentFil" to FILE_ID.toString(),
            ),
            requireNotNull(publishedInstance).valuePerKey,
        )
    }

    @Test
    fun `accepts title suggestions when supplied`() {
        expectMetadataLookup()
        expectIntegration()
        expectUpload()
        val body = readInstance()
        (body["felter"] as ObjectNode)
            .put("forslagSakstittel", "Eksempel på sakstittel")
            .put("forslagOffentligSakstittel", "Offentlig sakstittel")
            .put("forslagJournalposttittel", "Eksempel på journalposttittel")
            .put("forslagOffentligJournalposttittel", "Kartlegging")

        mvc
            .perform(jsonPost(INSTANCES, body.toString()))
            .andExpect(status().isAccepted)

        val fields = requireNotNull(publishedInstance).valuePerKey
        assertEquals("Eksempel på sakstittel", fields["forslagSakstittel"])
        assertEquals("Offentlig sakstittel", fields["forslagOffentligSakstittel"])
        assertEquals("Eksempel på journalposttittel", fields["forslagJournalposttittel"])
        assertEquals("Kartlegging", fields["forslagOffentligJournalposttittel"])
    }

    @Test
    fun `registers the documented metadata example with its version and Flyt keys`() {
        val body = readMetadata()
        (body["metadata"] as ObjectNode).put("version", 2L)
        expectRegistration(2, withStatus(HttpStatus.CREATED))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isAccepted)

        catalog.verify()
        verify(authorizationService).getSourceApplicationId(authentication)
        val registered = requireNotNull(registeredMetadata)
        assertEquals(117L, registered.sourceApplicationId)
        assertEquals("kartlegging", registered.sourceApplicationIntegrationId)
        assertEquals("Arkivering av kartlegging", registered.integrationDisplayName)
        assertEquals(2L, registered.version)
        val fields = registered.instanceMetadata.instanceValueMetadata
        assertEquals(InstanceValueMetadata.Type.STRING, fields.single { it.key == "elevFnr" }.type)
        assertEquals("Forslag til sakstittel", fields.single { it.key == "forslagSakstittel" }.displayName)
        val document = registered.instanceMetadata.categories.single()
        assertEquals("Hoveddokument", document.displayName)
        assertEquals(
            InstanceValueMetadata.Type.FILE,
            document.content.instanceValueMetadata
                .single { it.key == "hovedDokumentFil" }
                .type,
        )
        assertEquals(5, document.content.instanceValueMetadata.size)
    }

    @Test
    fun `reports a duplicate version and accepts a new version`() {
        expectRegistration(1, withStatus(HttpStatus.CREATED))
        expectRegistration(1, withStatus(HttpStatus.CONFLICT))
        expectRegistration(2, withStatus(HttpStatus.CREATED))
        val body = readMetadata()

        mvc.perform(jsonPost(METADATA, body.toString())).andExpect(status().isAccepted)
        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.message").value("Metadataversjon 1 finnes allerede"))

        (body["metadata"] as ObjectNode).put("version", 2L)
        mvc.perform(jsonPost(METADATA, body.toString())).andExpect(status().isAccepted)
        catalog.verify()
    }

    @Test
    fun `does not accept metadata without confirmation of registration`() {
        expectRegistration(1, withStatus(HttpStatus.ACCEPTED))

        mvc
            .perform(jsonPost(METADATA, readMetadata().toString()))
            .andExpect(status().isBadGateway)

        catalog.verify()
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 503])
    fun `maps catalog HTTP errors to bad gateway without exposing the response body`(upstreamStatus: Int) {
        expectRegistration(1, withStatus(HttpStatus.valueOf(upstreamStatus)).body("synthetic-catalog-error"))

        mvc
            .perform(jsonPost(METADATA, readMetadata().toString()))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.message").value("Kunne ikke registrere metadataversjonen i Flyt"))
            .andExpect(content().string(not(containsString("synthetic-catalog-error"))))

        catalog.verify()
    }

    @Test
    fun `maps a catalog connection failure to bad gateway`() {
        expectRegistration(1) { throw IOException("Simulated connection failure") }

        mvc
            .perform(jsonPost(METADATA, readMetadata().toString()))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.message").value("Kunne ikke registrere metadataversjonen i Flyt"))

        catalog.verify()
    }

    @ParameterizedTest
    @ValueSource(strings = [INSTANCES, METADATA])
    fun `rejects malformed JSON without echoing request content`(path: String) {
        mvc
            .perform(jsonPost(path, """{"synthetic-private-value":"""))
            .andExpect(status().isBadRequest)
            .andExpect(content().string(not(containsString("synthetic-private-value"))))

        verifyNoInteractions(instanceProducer)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/sourceApplicationInstanceId", "/dokumenttype", "/metadataVersion",
            "/hoveddokument/tittel", "/hoveddokument/dato", "/hoveddokument/filnavn",
            "/hoveddokument/mediatype", "/hoveddokument/filBase64",
        ],
    )
    fun `rejects missing required instance fields`(pointer: String) {
        val instance = readInstance()
        (instance.at(pointer.substringBeforeLast('/')) as ObjectNode).remove(pointer.substringAfterLast('/'))

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString(pointer.drop(1).replace('/', '.'))))

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `explains how to submit field values when felter is missing`() {
        val instance = readInstance()
        instance.remove("felter")

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString("felter er påkrevd")))
            .andExpect(jsonPath("$.message").value(containsString("felt-ID-ene fra metadata som nøkler")))

        verifyNoInteractions(instanceProducer)
    }

    @ParameterizedTest
    @CsvSource(
        "/sourceApplicationInstanceId, private-not-a-uuid",
        "/dokumenttype, ' '",
        "/hoveddokument/dato, 2026-02-30",
        "/hoveddokument/dato, 2026-06-14T12:00:00",
        "/hoveddokument/mediatype, text/plain",
        "/hoveddokument/filBase64, private-not-base64",
        "/hoveddokument/filBase64, ''",
    )
    fun `rejects invalid instance formats with a field path and without echoing the value`(
        pointer: String,
        value: String,
    ) {
        val instance = readInstance()
        (instance.at(pointer.substringBeforeLast('/')) as ObjectNode).put(pointer.substringAfterLast('/'), value)

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString(pointer.drop(1).replace('/', '.'))))
            .andExpect(content().string(not(containsString("private-not"))))

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `rejects a decoded file above the file limit before uploading`() {
        val instance = readInstance()
        (instance["hoveddokument"] as ObjectNode).put("filBase64", "JVBERi0x")

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isPayloadTooLarge)

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `checks the size of each attachment separately`() {
        val body = readInstance()
        val document = body["hoveddokument"] as ObjectNode
        body.putArray("vedlegg").add(document.deepCopy().put("filBase64", "JVBERi0x"))

        mvc
            .perform(jsonPost(INSTANCES, body.toString()))
            .andExpect(status().isPayloadTooLarge)
            .andExpect(jsonPath("$.message").value(containsString("vedlegg[0].filBase64")))

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `reports the attachment path for invalid base64`() {
        val body = readInstance()
        val document = body["hoveddokument"] as ObjectNode
        body.putArray("vedlegg").add(document.deepCopy().put("filBase64", "private-not-base64"))

        mvc
            .perform(jsonPost(INSTANCES, body.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString("vedlegg[0].filBase64")))
            .andExpect(content().string(not(containsString("private-not-base64"))))

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `limits the JSON bytes read from the request`() {
        val body = INSTANCE + " ".repeat(2048)
        mvc
            .perform(jsonPost(INSTANCES, body))
            .andExpect(status().isPayloadTooLarge)

        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `removes staged files after processing fails`() {
        val body = readInstance()
        body.putArray("vedlegg").add(requireNotNull(body["hoveddokument"]))
        val request = MockHttpServletRequest().apply { setContent(body.toString().toByteArray()) }
        val stagedFiles = mutableListOf<Path>()

        assertThrows<IllegalStateException> {
            instanceReader.withInstance(request) { instance ->
                stagedFiles.add(requireNotNull(instance.hoveddokument?.filBase64))
                stagedFiles.add(requireNotNull(instance.vedlegg?.single()?.filBase64))
                assertEquals(2, stagedFiles.distinct().size)
                assertTrue(stagedFiles.all(Files::exists))
                error("Simulated processing failure")
            }
        }

        assertTrue(stagedFiles.none(Files::exists))
    }

    @Test
    fun `rejects Boolean metadata fields when used in an instance`() {
        val metadata = objectMapper.readTree(catalogMetadata(readMetadata()))
        val field = metadata["instanceMetadata"]["instanceValueMetadata"].single { it["key"].asText() == "elevNavn" }
        (field as ObjectNode).put("type", "BOOLEAN")
        expectMetadataLookup(withSuccess(metadata.toString(), MediaType.APPLICATION_JSON))
        val instance = readInstance()
        (instance["felter"] as ObjectNode).put("elevNavn", true)

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString("felter.elevNavn har en felttype")))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `rejects null as a String field value`() {
        val instance = readInstance()
        (instance["felter"] as ObjectNode).putNull("elevFnr")
        expectMetadataLookup()

        mvc
            .perform(jsonPost(INSTANCES, instance.toString()))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString("felter.elevFnr")))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `maps changed fields and the document reference to the latest metadata keys`() {
        val metadata = metadataVersionTwo()
        val elements = metadata["elements"] as ArrayNode
        elements.remove(elements.indexOfFirst { it["id"].asText() == "hovedDokumentDato" })
        val file = elements.single { it["id"].asText() == "hovedDokumentFil" } as ObjectNode
        file.put("id", "arkivfil")
        expectMetadataLookup(withSuccess(catalogMetadata(metadata), MediaType.APPLICATION_JSON))
        expectIntegration()
        expectUpload()

        val body = readInstance().put("metadataVersion", 2)
        val fields = body["felter"] as ObjectNode
        fields.remove("elevNavn")
        fields.put("elevFornavn", "Kari")
        fields.put("elevEtternavn", "Nordmann")

        mvc.perform(jsonPost(INSTANCES, body.toString())).andExpect(status().isAccepted)

        catalog.verify()
        files.verify()
        val mapped = requireNotNull(publishedInstance).valuePerKey
        assertEquals("Kari", mapped["elevFornavn"])
        assertEquals("Nordmann", mapped["elevEtternavn"])
        assertEquals(FILE_ID.toString(), mapped["arkivfil"])
        assertNull(mapped["elevNavn"])
        assertNull(mapped["hovedDokumentDato"])
        assertNull(mapped["hovedDokumentFil"])
    }

    @Test
    fun `reports removed fields and type errors together before uploading`() {
        expectMetadataLookup(withSuccess(catalogMetadata(metadataVersionTwo()), MediaType.APPLICATION_JSON))

        val body = readInstance().put("metadataVersion", 2)
        (body["felter"] as ObjectNode).put("skoleOrgnr", 123456789)
        mvc
            .perform(jsonPost(INSTANCES, body.toString()))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString("felter.elevNavn finnes ikke")))
            .andExpect(jsonPath("$.message").value(containsString("felter.skoleOrgnr må være en tekstverdi")))
            .andExpect(content().string(not(containsString("123456789"))))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `accepts an instance without documents with metadata containing no File fields`() {
        val metadata = readMetadata()
        val elements = metadata["elements"] as ArrayNode
        elements.remove(elements.indexOfFirst { it["type"].asText() == "File" })
        expectMetadataLookup(withSuccess(catalogMetadata(metadata), MediaType.APPLICATION_JSON))
        expectIntegration()
        val body = readInstance()
        body.remove("hoveddokument")

        mvc.perform(jsonPost(INSTANCES, body.toString())).andExpect(status().isAccepted)

        val instance = requireNotNull(publishedInstance)
        assertEquals("Test Elev", instance.valuePerKey["elevNavn"])
        assertTrue(instance.objectCollectionPerKey.isEmpty())
        assertTrue(requireNotNull(publishedHeaders).fileIds.isNullOrEmpty())
        catalog.verify()
    }

    @Test
    fun `rejects a submitted document when it has no File field in metadata`() {
        val metadata = readMetadata()
        val elements = metadata["elements"] as ArrayNode
        elements.remove(elements.indexOfFirst { it["type"].asText() == "File" })
        expectMetadataLookup(withSuccess(catalogMetadata(metadata), MediaType.APPLICATION_JSON))

        mvc
            .perform(jsonPost(INSTANCES, INSTANCE))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString("File-felt")))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `publishes a main document and multiple attachments under their metadata keys`() {
        val metadata = metadataWithAttachments()
        expectMetadataLookup(withSuccess(catalogMetadata(metadata), MediaType.APPLICATION_JSON))
        expectIntegration()
        expectUpload()
        val attachmentIds = listOf(UUID.randomUUID(), UUID.randomUUID())
        expectUpload(withSuccess("\"${attachmentIds[0]}\"", MediaType.APPLICATION_JSON), "underlag.pdf", "%PDF+")
        expectUpload(withSuccess("\"${attachmentIds[1]}\"", MediaType.APPLICATION_JSON), "underlag.pdf", "%PDF=")
        val body = readInstance()
        val document = body["hoveddokument"] as ObjectNode
        body
            .putArray("vedlegg")
            .add(
                document
                    .deepCopy()
                    .put("feltId", "vedleggsfil")
                    .put("tittel", "Første vedlegg")
                    .put("filnavn", "underlag.pdf")
                    .put("filBase64", "JVBERis="),
            ).add(
                document
                    .deepCopy()
                    .put("feltId", "tilleggsfil")
                    .put("tittel", "Andre vedlegg")
                    .put("filnavn", "underlag.pdf")
                    .put("filBase64", "JVBERj0="),
            )

        mvc.perform(jsonPost(INSTANCES, body.toString())).andExpect(status().isAccepted)

        val published = requireNotNull(publishedInstance)
        assertEquals(FILE_ID.toString(), published.valuePerKey["hovedDokumentFil"])
        val attachments = requireNotNull(published.objectCollectionPerKey["underlag"]).toList()
        assertEquals(
            listOf(
                mapOf("tittel" to "Første vedlegg", "vedleggsfil" to attachmentIds[0].toString()),
                mapOf("tittel" to "Andre vedlegg", "tilleggsfil" to attachmentIds[1].toString()),
            ),
            attachments.map { it.valuePerKey },
        )
        assertEquals(listOf(FILE_ID) + attachmentIds, requireNotNull(publishedHeaders).fileIds)
        catalog.verify()
        files.verify()
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 3])
    fun `rejects a metadata version other than the latest version before uploading`(version: Long) {
        expectMetadataLookup(withSuccess(catalogMetadata(metadataVersionTwo()), MediaType.APPLICATION_JSON))
        val body = readInstance().put("metadataVersion", version)

        mvc
            .perform(jsonPost(INSTANCES, body.toString()))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.message").value(containsString("metadataVersion må være 2")))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @ParameterizedTest
    @CsvSource("404, 422", "503, 502")
    fun `rejects the instance when the latest metadata cannot be retrieved`(
        catalogStatus: Int,
        gatewayStatus: Int,
    ) {
        expectMetadataLookup(withStatus(HttpStatus.valueOf(catalogStatus)))

        mvc.perform(jsonPost(INSTANCES, INSTANCE)).andExpect(status().`is`(gatewayStatus))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/metadata/dokumenttype",
            "/metadata/integrationDisplayName",
            "/metadata/version",
            "/elements",
            "/elements/0/type",
        ],
    )
    fun `rejects missing metadata properties`(pointer: String) {
        val body = readMetadata()
        (body.at(pointer.substringBeforeLast('/')) as ObjectNode).remove(pointer.substringAfterLast('/'))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString(pointer.substringAfterLast('/'))))

        assertNull(registeredMetadata)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.1", "null", "true", "\"2\""])
    fun `rejects values other than positive integer versions`(value: String) {
        val body = readMetadata()
        (body["metadata"] as ObjectNode).replace("version", objectMapper.readTree(value))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(containsString("version")))

        assertNull(registeredMetadata)
    }

    @ParameterizedTest
    @CsvSource(
        "id, elevNavn, dupliserer",
        "type, Boolean, må være String eller File",
    )
    fun `rejects duplicate field IDs and unsupported types`(
        name: String,
        value: String,
        error: String,
    ) {
        val body = readMetadata()
        val element = body["elements"].single { it["id"].asText() == "elevFnr" } as ObjectNode
        element.put(name, value)

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString(error)))

        assertNull(registeredMetadata)
    }

    @ParameterizedTest
    @CsvSource("hovedDokumentFil, String", "elevFnr, File")
    fun `registers metadata with zero or multiple File fields`(
        fieldId: String,
        updatedType: String,
    ) {
        val body = readMetadata()
        val element = body["elements"].single { it["id"].asText() == fieldId } as ObjectNode
        element.put("type", updatedType)
        expectRegistration(1, withStatus(HttpStatus.CREATED))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isAccepted)

        catalog.verify()
    }

    @Test
    fun `registers an attachment collection without top-level fields`() {
        val body = metadataWithAttachments()
        body.putArray("elements")
        expectRegistration(1, withStatus(HttpStatus.CREATED))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isAccepted)

        val collection = requireNotNull(registeredMetadata).instanceMetadata.instanceObjectCollectionMetadata.single()
        assertEquals("underlag", collection.key)
        assertEquals(
            mapOf(
                "vedleggsfil" to InstanceValueMetadata.Type.FILE,
                "tilleggsfil" to InstanceValueMetadata.Type.FILE,
                "tittel" to InstanceValueMetadata.Type.STRING,
            ),
            collection.objectMetadata.instanceValueMetadata.associate { it.key to it.type },
        )
        catalog.verify()
    }

    @Test
    fun `registers a new version with Conexus-defined fields replacing an existing field`() {
        val body = metadataVersionTwo()
        expectRegistration(2, withStatus(HttpStatus.CREATED))

        mvc
            .perform(jsonPost(METADATA, body.toString()))
            .andExpect(status().isAccepted)

        catalog.verify()
        val fields = requireNotNull(registeredMetadata).instanceMetadata.instanceValueMetadata
        assertNull(fields.find { it.key == "elevNavn" })
        assertEquals("Elevens fornavn", fields.single { it.key == "elevFornavn" }.displayName)
        assertEquals("Elevens etternavn", fields.single { it.key == "elevEtternavn" }.displayName)
    }

    private fun metadataVersionTwo(): ObjectNode {
        val body = readMetadata()
        (body["metadata"] as ObjectNode).put("version", 2L)
        val elements = body["elements"] as ArrayNode
        elements.remove(elements.indexOfFirst { it["id"].asText() == "elevNavn" })
        elements
            .addObject()
            .put("id", "elevFornavn")
            .put("displayName", "Elevens fornavn")
            .put("type", "String")
            .put("required", true)
        elements
            .addObject()
            .put("id", "elevEtternavn")
            .put("displayName", "Elevens etternavn")
            .put("type", "String")
            .put("required", true)
        val identifier = elements.single { it["id"].asText() == "elevFnr" } as ObjectNode
        identifier.put("required", false)
        return body
    }

    private fun metadataWithAttachments(): ObjectNode {
        val body = readMetadata()
        val elements =
            body
                .putObject("vedlegg")
                .put("id", "underlag")
                .put("displayName", "Underlag")
                .putArray("elements")
        elements
            .addObject()
            .put("id", "tittel")
            .put("displayName", "Tittel")
            .put("type", "String")
            .put("required", false)
        elements
            .addObject()
            .put("id", "vedleggsfil")
            .put("displayName", "Vedlegg")
            .put("type", "File")
            .put("required", false)
        elements
            .addObject()
            .put("id", "tilleggsfil")
            .put("displayName", "Tillegg")
            .put("type", "File")
            .put("required", false)
        return body
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `rejects missing or deactivated integrations before uploading the file`(missing: Boolean) {
        expectMetadataLookup()
        val response =
            if (missing) {
                withStatus(HttpStatus.NOT_FOUND)
            } else {
                withSuccess(integration("DEACTIVATED"), MediaType.APPLICATION_JSON)
            }
        expectIntegration(response)

        mvc
            .perform(jsonPost(INSTANCES, INSTANCE))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.message").value(containsString(if (missing) "find integration" else "deactivated")))

        catalog.verify()
        verifyNoInteractions(instanceProducer)
    }

    @Test
    fun `returns a safe error and forwards no instance when the file upload fails`() {
        expectMetadataLookup()
        expectIntegration()
        expectUpload(
            withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                .body("CONEXUS-TEST-ID, Test Elev, JVBERi0="),
        )

        mvc
            .perform(jsonPost(INSTANCES, INSTANCE))
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.message").value(containsString("503")))
            .andExpect(content().string(not(containsString("CONEXUS-TEST-ID"))))
            .andExpect(content().string(not(containsString("Test Elev"))))
            .andExpect(content().string(not(containsString("JVBERi0="))))

        catalog.verify()
        files.verify()
        verifyNoInteractions(instanceProducer)
    }

    private fun expectMetadataLookup(
        response: ResponseCreator = withSuccess(catalogMetadata(readMetadata()), MediaType.APPLICATION_JSON),
    ) {
        val url =
            "http://catalog/beta/innlandetfylke-no/api/intern-klient/metadata" +
                "?sourceApplicationId=117&sourceApplicationIntegrationId=kartlegging"
        catalog
            .expect(requestTo(url))
            .andExpect(method(HttpMethod.GET))
            .andRespond(response)
    }

    private fun catalogMetadata(body: ObjectNode): String {
        val request = objectMapper.treeToValue(body, ConexusMetadata::class.java)
        val metadata = ConexusMetadataMapper().toIntegrationMetadata(117, request)
        return objectMapper
            .valueToTree<ObjectNode>(metadata)
            .put("id", 81L)
            .put("createdAt", "2026-11-27T08:00:00Z")
            .toString()
    }

    private fun expectIntegration(
        response: ResponseCreator = withSuccess(integration("ACTIVE"), MediaType.APPLICATION_JSON),
    ) {
        val url =
            "http://catalog/beta/innlandetfylke-no/api/intern-klient/integrasjoner" +
                "?sourceApplicationId=117&sourceApplicationIntegrationId=kartlegging"
        catalog
            .expect(requestTo(url))
            .andExpect(method(HttpMethod.GET))
            .andRespond(response)
    }

    private fun integration(state: String) =
        """{"id":9,"sourceApplicationId":117,"sourceApplicationIntegrationId":"kartlegging","state":"$state"}"""

    private fun expectUpload(
        response: ResponseCreator = withSuccess("\"$FILE_ID\"", MediaType.APPLICATION_JSON),
        filename: String = "kartlegging.pdf",
        bytes: String = "%PDF-",
    ) {
        files
            .expect(requestTo("http://file-service/api/intern-klient/filer"))
            .andExpect(method(HttpMethod.POST))
            .andExpect { request ->
                val type = requireNotNull(request.headers.contentType)
                assertEquals("Bearer file-token", request.headers.getFirst(HttpHeaders.AUTHORIZATION))
                assertTrue(MediaType.MULTIPART_FORM_DATA.isCompatibleWith(type))
                val boundary = requireNotNull(type.getParameter("boundary"))
                val parts = (request as MockClientHttpRequest).bodyAsString.split("--$boundary")
                val metadata = parts.single { it.contains("name=\"metadata\"") }
                val uploaded = objectMapper.readTree(metadata.substringAfter("\r\n\r\n"))
                assertEquals(INSTANCE_ID, uploaded["sourceApplicationInstanceId"].asText())
                assertEquals(117L, uploaded["sourceApplicationId"].asLong())
                assertEquals(filename, uploaded["name"].asText())
                assertEquals("application/pdf", uploaded["type"].asText())
                val file = parts.single { it.contains("name=\"file\"") }
                assertEquals(bytes, file.substringAfter("\r\n\r\n").removeSuffix("\r\n"))
                catalog.verify()
            }.andRespond(response)
    }

    private fun expectRegistration(
        version: Long,
        response: ResponseCreator,
    ) {
        catalog
            .expect(requestTo("http://catalog/beta/innlandetfylke-no/api/intern-klient/metadata"))
            .andExpect(method(HttpMethod.POST))
            .andExpect { request ->
                val metadata =
                    objectMapper.readValue(
                        (request as MockClientHttpRequest).bodyAsString,
                        IntegrationMetadata::class.java,
                    )
                assertEquals(version, metadata.version)
                registeredMetadata = metadata
            }.andRespond(response)
    }

    private fun readMetadata(): ObjectNode {
        val operation =
            ConexusMetadataController::class.java.declaredMethods
                .single { it.name == "postMetadata" }
                .getAnnotation(Operation::class.java)
        return objectMapper.readTree(
            operation.requestBody.content
                .single()
                .examples
                .single()
                .value,
        ) as ObjectNode
    }

    private fun readInstance() = objectMapper.readTree(INSTANCE) as ObjectNode

    private fun expectCaseStatus(response: ResponseCreator) {
        val url =
            "http://history/api/intern-klient/archive-instance-id" +
                "?sourceApplicationId=117&sourceApplicationInstanceId=$INSTANCE_ID"
        history
            .expect(requestTo(url))
            .andExpect(method(HttpMethod.GET))
            .andRespond(response)
    }

    private fun caseStatusRequest() =
        get("$INSTANCES/{sourceApplicationInstanceId}/status", INSTANCE_ID)
            .principal(authentication)

    private fun jsonPost(
        path: String,
        body: String,
    ) = post(path)
        .principal(authentication)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body)

    private companion object {
        private const val INSTANCES = "/api/conexus/instances"
        private const val METADATA = "/api/conexus/metadata"
        private const val INSTANCE_ID = "5a0d2892-9a48-4bef-ae6a-ef8f90bfbe42"
        private val FILE_ID = UUID.fromString("c22b47ac-f002-45d7-9d47-e1901b725b35")
        private const val INSTANCE = """
            {
              "sourceApplicationInstanceId": "$INSTANCE_ID",
              "dokumenttype": "kartlegging",
              "metadataVersion": 1,
              "felter": {
                "elevFnr": "CONEXUS-TEST-ID",
                "elevNavn": "Test Elev",
                "elevId": "134",
                "skoleOrgnr": "012345678",
                "skoleNavn": "Testskolen",
                "sakNokkel": "test-012345678-134"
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
