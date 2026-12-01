package no.novari.flyt.conexus.gateway.instance

import io.micrometer.observation.ObservationRegistry
import no.novari.flyt.gateway.instance.FileClient
import no.novari.flyt.gateway.instance.InstanceProcessorFactoryService
import no.novari.flyt.gateway.instance.MultipartInstanceProcessor
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager
import org.springframework.web.client.RestClient
import java.time.Duration

@Configuration(proxyBeanMethods = false)
class ConexusInstanceProcessorConfiguration {
    @Bean
    fun conexusInstanceProcessor(
        factory: InstanceProcessorFactoryService,
    ): MultipartInstanceProcessor<ValidatedConexusInstance> =
        factory.createMultipartInstanceProcessor(
            sourceApplicationIntegrationIdFunction = { requireNotNull(it.request.dokumenttype) },
            sourceApplicationInstanceIdFunction = { requireNotNull(it.request.sourceApplicationInstanceId) },
            multipartInstanceMapper = ConexusInstanceMapper(),
        )

    @Bean
    @Primary
    fun conexusFileClient(
        requestFactoryBuilder: ClientHttpRequestFactoryBuilder<*>,
        requestFactorySettings: ClientHttpRequestFactorySettings,
        observationRegistry: ObservationRegistry,
        @Qualifier("internalClientAuthorizedClientManager") authorizedClientManager: OAuth2AuthorizedClientManager,
        @Value("\${novari.flyt.file-service-url}") fileServiceUrl: String,
    ): FileClient {
        val timeout = Duration.ofMinutes(5)
        // Spring wraps clients with request interceptors in a buffering request factory.
        val builder =
            RestClient
                .builder()
                .requestFactory(requestFactoryBuilder.build(requestFactorySettings.withTimeouts(timeout, timeout)))
                .observationRegistry(observationRegistry)
        return streamingFileClient(builder, authorizedClientManager, fileServiceUrl)
    }

    internal fun streamingFileClient(
        builder: RestClient.Builder,
        authorizedClientManager: OAuth2AuthorizedClientManager,
        fileServiceUrl: String,
    ): FileClient {
        val authorizeRequest =
            OAuth2AuthorizeRequest
                .withClientRegistrationId("file-service")
                .principal("anonymousUser")
                .build()

        val streamingRestClient =
            builder
                .requestInitializer { request ->
                    val client = checkNotNull(authorizedClientManager.authorize(authorizeRequest))
                    request.headers.setBearerAuth(client.accessToken.tokenValue)
                }.build()

        return FileClient(streamingRestClient, fileServiceUrl)
    }
}
