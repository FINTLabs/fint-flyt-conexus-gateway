package no.novari.flyt.conexus.gateway

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.time.Instant

/**
 * Starts the app with its own security configuration. Only the token decoding is mocked, so flyt-security-starter's
 * check of the Conexus client runs as in production, behind the context path the overlays set. An empty metadata body
 * fails validation (400), which shows that the request got past security without registering anything.
 */
@SpringBootTest(
    properties = [
        "fint.org-id=fintlabs.no",
        "novari.kafka.topic.org-id=fintlabs-no",
        "spring.kafka.admin.auto-create=false",
        "fint.flyt.authorization.sso.client-id=internal-client",
        "fint.flyt.authorization.sso.client-secret=test",
        "fint.sso.client-id=file-client",
        "fint.sso.client-secret=test",
        "fint.flyt.conexus.sso.client-id=$CONEXUS_CLIENT",
        "server.servlet.context-path=$CONTEXT_PATH",
    ],
)
@AutoConfigureMockMvc
class SourceApplicationAccessTest {
    @Autowired
    private lateinit var mvc: MockMvc

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @ParameterizedTest
    @CsvSource("$CONEXUS_CLIENT, 400", "internal-client, 401", "another-client, 401")
    fun `only the Conexus client reaches the Conexus routes`(
        client: String,
        expectedStatus: Int,
    ) {
        // NAM sets aud to the client that asked for a client_credentials token.
        whenever(jwtDecoder.decode(any())).thenReturn(
            Jwt
                .withTokenValue("token")
                .header("alg", "none")
                .subject(client)
                .audience(listOf(client))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build(),
        )

        val status =
            mvc
                .perform(
                    post("$CONTEXT_PATH/api/conexus/metadata")
                        .contextPath(CONTEXT_PATH)
                        .header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"),
                ).andReturn()
                .response.status

        assertThat(status).isEqualTo(expectedStatus)
    }

    @Test
    fun `the OpenAPI document needs a token, as before`() {
        val status =
            mvc
                .perform(get("$CONTEXT_PATH/api/conexus/v3/api-docs").contextPath(CONTEXT_PATH))
                .andReturn()
                .response.status

        assertThat(status).isEqualTo(401)
    }
}

private const val CONEXUS_CLIENT = "conexus-client"
private const val CONTEXT_PATH = "/beta/fintlabs-no"
