package org.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeAction;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.AttributeValueUpdate;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/**
 * Reproduces a bug in DynamoDB Local v3.3.0 where UpdateItem with the {@code
 * attributeUpdates} parameter silently drops attributes when {@link AttributeValueUpdate} does not
 * include an explicit {@link AttributeAction}.
 *
 * <p>Per the DynamoDB API contract, omitting the action should default to {@link
 * AttributeAction#PUT}. DynamoDB Local v3.3.0 ignores the update entirely, creating the item with
 * only the key attributes. This works correctly against real DynamoDB and against DynamoDB Local
 * v2.x.
 */
@Testcontainers
@ParameterizedClass
@ValueSource(strings = {"1.25.1", "2.6.1", "3.0.0", "3.1.0", "3.2.0", "3.3.0"})
class DynamoDBLocalAttributeUpdateBugTest {

    private static final String TABLE = "test-table";
    private static final int DYNAMODB_PORT = 8000;

    @Parameter
    String dynamodbLocalVersion;

    GenericContainer<?> dynamodb;
    DynamoDbClient client;

    @BeforeEach
    void setUp() {

        dynamodb =
                new GenericContainer<>("amazon/dynamodb-local:" + dynamodbLocalVersion)
                        .withCommand("-jar", "DynamoDBLocal.jar", "-sharedDb", "-inMemory")
                        .withExposedPorts(DYNAMODB_PORT)
                        .waitingFor(Wait.forHttp("/").forPort(DYNAMODB_PORT).forStatusCode(400));

        dynamodb.start();

        client =
                DynamoDbClient.builder()
                        .endpointOverride(
                                URI.create(
                                        "http://"
                                                + dynamodb.getHost()
                                                + ":"
                                                + dynamodb.getMappedPort(DYNAMODB_PORT)))
                        .region(Region.US_EAST_1)
                        .credentialsProvider(
                                StaticCredentialsProvider.create(
                                        AwsBasicCredentials.create("dummy", "dummy")))
                        .build();

        client.createTable(
                b ->
                        b.tableName(TABLE)
                                .keySchema(
                                        KeySchemaElement.builder()
                                                .attributeName("id")
                                                .keyType(KeyType.HASH)
                                                .build())
                                .attributeDefinitions(
                                        AttributeDefinition.builder()
                                                .attributeName("id")
                                                .attributeType(ScalarAttributeType.S)
                                                .build())
                                .provisionedThroughput(
                                        ProvisionedThroughput.builder()
                                                .readCapacityUnits(1L)
                                                .writeCapacityUnits(1L)
                                                .build()));
    }

    @AfterEach
    void tearDown() {
        dynamodb.stop();
    }

    /**
     * BUG: attributeUpdates without explicit action are silently ignored.
     *
     * <p>Per the API contract, omitting {@link AttributeAction} should default to {@link
     * AttributeAction#PUT}. DynamoDB Local v3.3.0 creates the item (upsert) but writes only the key.
     */
    @Test
    void attributeUpdatesWithoutExplicitActionShouldPersist() {
        Map<String, AttributeValueUpdate> updates = new HashMap<>();
        updates.put(
                "enabled",
                AttributeValueUpdate.builder().value(AttributeValue.fromBool(false)).build());
        updates.put(
                "name",
                AttributeValueUpdate.builder().value(AttributeValue.fromS("test-value")).build());

        client.updateItem(
                UpdateItemRequest.builder()
                        .tableName(TABLE)
                        .key(Map.of("id", AttributeValue.fromS("no-action")))
                        .attributeUpdates(updates)
                        .build());

        var response =
                client.getItem(
                        GetItemRequest.builder()
                                .tableName(TABLE)
                                .key(Map.of("id", AttributeValue.fromS("no-action")))
                                .build());

        assertTrue(response.hasItem(), "Item should exist");
        assertNotNull(response.item().get("enabled"), "enabled attribute should be present"); // This fails on v3.0.0+
        assertEquals(false, response.item().get("enabled").bool());
        assertNotNull(response.item().get("name"), "name attribute should be present");
        assertEquals("test-value", response.item().get("name").s());
    }

    /**
     * WORKAROUND: attributeUpdates with explicit {@link AttributeAction#PUT} works correctly.
     */
    @Test
    void attributeUpdatesWithExplicitActionWorks() {
        Map<String, AttributeValueUpdate> updates = new HashMap<>();
        updates.put(
                "enabled",
                AttributeValueUpdate.builder()
                        .value(AttributeValue.fromBool(true))
                        .action(AttributeAction.PUT)
                        .build());
        updates.put(
                "name",
                AttributeValueUpdate.builder()
                        .value(AttributeValue.fromS("explicit"))
                        .action(AttributeAction.PUT)
                        .build());

        client.updateItem(
                UpdateItemRequest.builder()
                        .tableName(TABLE)
                        .key(Map.of("id", AttributeValue.fromS("explicit-action")))
                        .attributeUpdates(updates)
                        .build());

        var response =
                client.getItem(
                        GetItemRequest.builder()
                                .tableName(TABLE)
                                .key(Map.of("id", AttributeValue.fromS("explicit-action")))
                                .build());

        assertTrue(response.hasItem());
        assertEquals(true, response.item().get("enabled").bool());
        assertEquals("explicit", response.item().get("name").s());
    }
}
