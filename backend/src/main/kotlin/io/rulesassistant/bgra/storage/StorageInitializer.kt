package io.rulesassistant.bgra.storage

import io.rulesassistant.bgra.config.StorageProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.stereotype.Component
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.NoSuchBucketException
import software.amazon.awssdk.services.s3.model.S3Exception

/**
 * Local development only: creates the table and the bucket in DynamoDB Local
 * and MinIO on first start. On AWS, CloudFormation owns both.
 */
@Component
class StorageInitializer(
    private val table: DynamoTable,
    private val s3: S3Client,
    private val properties: StorageProperties,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        if (!properties.createIfMissing) return
        try {
            table.client.describeTable { it.tableName(table.name) }
        } catch (e: ResourceNotFoundException) {
            log.info("Creating table {}", table.name)
            table.client.createTable { request ->
                request.tableName(table.name)
                    .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build(),
                    )
                    .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build(),
                    )
                    .provisionedThroughput { it.readCapacityUnits(20).writeCapacityUnits(20) }
            }
        }
        try {
            s3.headBucket { it.bucket(properties.bucket) }
        } catch (e: NoSuchBucketException) {
            createBucket()
        } catch (e: S3Exception) {
            if (e.statusCode() == 404) createBucket() else throw e
        }
    }

    private fun createBucket() {
        log.info("Creating bucket {}", properties.bucket)
        s3.createBucket { it.bucket(properties.bucket) }
    }
}
