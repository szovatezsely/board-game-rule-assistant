package io.rulesassistant.bgra.storage

import io.rulesassistant.bgra.config.StorageProperties
import io.rulesassistant.bgra.config.TtsProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.lambda.LambdaClient
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration

/**
 * AWS SDK clients. On Lambda they pick up the region and the function's role
 * from the environment; locally the endpoint overrides point them at DynamoDB
 * Local and MinIO.
 */
@Configuration
class AwsConfig(private val storage: StorageProperties) {

    private fun region(): Region =
        storage.region.takeIf { it.isNotBlank() }?.let(Region::of)
            ?: runCatching { DefaultAwsRegionProviderChain().region }.getOrDefault(Region.EU_CENTRAL_1)

    private fun endpoint(value: String): URI? = value.takeIf { it.isNotBlank() }?.let(URI::create)

    @Bean(destroyMethod = "close")
    fun dynamoDbClient(): DynamoDbClient = DynamoDbClient.builder()
        .region(region())
        .httpClient(UrlConnectionHttpClient.create())
        .apply { endpoint(storage.dynamodbEndpoint)?.let(::endpointOverride) }
        .build()

    @Bean(destroyMethod = "close")
    fun s3Client(): S3Client = S3Client.builder()
        .region(region())
        .httpClient(UrlConnectionHttpClient.create())
        .apply {
            endpoint(storage.s3Endpoint)?.let {
                endpointOverride(it)
                // MinIO serves buckets as paths, not as subdomains.
                forcePathStyle(true)
            }
        }
        .build()

    /**
     * Signs narration links. Signing happens offline, so locally it can use the
     * address the browser reaches (localhost) even though the backend itself
     * talks to MinIO by its container name.
     */
    @Bean(destroyMethod = "close")
    fun s3Presigner(): S3Presigner = S3Presigner.builder()
        .region(region())
        .apply {
            val public = endpoint(storage.s3PublicEndpoint) ?: endpoint(storage.s3Endpoint)
            if (public != null) {
                endpointOverride(public)
                serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            }
        }
        .build()

    /**
     * Used to start background runs and, on AWS, to call the TTS function. A
     * synchronous TTS call waits for the whole recording, which can take
     * minutes, hence the long timeouts and a single retry at most.
     */
    @Bean(destroyMethod = "close")
    @Lazy
    fun lambdaClient(tts: TtsProperties): LambdaClient = LambdaClient.builder()
        .region(region())
        .httpClient(
            UrlConnectionHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(10))
                .socketTimeout(tts.timeout.plusMinutes(1))
                .build(),
        )
        .overrideConfiguration { config ->
            config.apiCallTimeout(tts.timeout.plusMinutes(1))
            config.retryStrategy { it.maxAttempts(2) }
        }
        .build()
}
