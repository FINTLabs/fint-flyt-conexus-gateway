package no.novari.flyt.conexus.gateway

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get

/**
 * Loads Swagger UI as a browser does, without a token. Swagger UI lies under /api, where flyt-security-starter only
 * allows exact public paths, so this fails when a springdoc upgrade makes the UI load a file that is not listed in
 * `novari.flyt.security.public-paths`.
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
        "fint.flyt.conexus.sso.client-id=conexus-client",
        "server.servlet.context-path=$CONTEXT_PATH",
    ],
)
@AutoConfigureMockMvc
class SwaggerAccessTest {
    @Autowired
    private lateinit var mvc: MockMvc

    @MockitoBean
    private lateinit var jwtDecoder: JwtDecoder

    @Test
    fun `docs openapi json matches the generated OpenAPI document`() {
        assertOpenApiFileIsUpToDate(getWithoutToken("$API_BASE/v3/api-docs").contentAsString)
    }

    @Test
    fun `Swagger UI and everything it loads are public`() {
        val redirect = getWithoutToken("$API_BASE/swagger-ui")
        assertThat(redirect.status).isEqualTo(302)
        assertThat(redirect.redirectedUrl).endsWith("$CONTEXT_PATH$API_BASE/swagger-ui/index.html")

        val index = getWithoutToken("$API_BASE/swagger-ui/index.html")
        assertThat(index.status).isEqualTo(200)
        val files =
            Regex(
                """(?:src|href)="(?:\./)?([^"/:]+)"""",
            ).findAll(index.contentAsString).map { it.groupValues[1] }
        assertThat(files.toList()).contains("swagger-ui-bundle.js", "swagger-initializer.js")

        files.forEach { file ->
            assertThat(
                getWithoutToken("$API_BASE/swagger-ui/$file").status,
            ).`as`(file).isEqualTo(200)
        }

        val initializer = getWithoutToken("$API_BASE/swagger-ui/swagger-initializer.js").contentAsString
        assertThat(initializer).contains("$CONTEXT_PATH$API_BASE/v3/api-docs/swagger-config")
        val swaggerConfig = getWithoutToken("$API_BASE/v3/api-docs/swagger-config")
        assertThat(swaggerConfig.status).isEqualTo(200)
        assertThat(swaggerConfig.contentAsString).contains("$CONTEXT_PATH$API_BASE/v3/api-docs")
        assertThat(getWithoutToken("$API_BASE/v3/api-docs").status).isEqualTo(200)
        assertThat(getWithoutToken("$API_BASE/v3/api-docs.yaml").status).isEqualTo(200)
    }

    @Test
    fun `the API itself still needs a token`() {
        assertThat(getWithoutToken("$API_BASE/instances/instance-1/status").status).isEqualTo(401)
        assertThat(getWithoutToken("$API_BASE/swagger-ui/other.js").status).isEqualTo(401)
    }

    private fun getWithoutToken(path: String): MockHttpServletResponse =
        mvc.perform(get(CONTEXT_PATH + path).contextPath(CONTEXT_PATH)).andReturn().response
}

private const val CONTEXT_PATH = "/beta/fintlabs-no"
private const val API_BASE = "/api/conexus"
