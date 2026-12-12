package com.aglet.artifact;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.io.InputStream;
import java.util.List;

public final class GridFsArtifactStore implements AutoCloseable {
    private static final String DATABASE_NAME = "aglet_artifacts";
    private static final String BUCKET_NAME = "artifacts";

    private final MongoClient mongoClient;
    private final GridFSBucket bucket;

    public GridFsArtifactStore() {
        String username = requiredEnvironmentVariable("MONGO_ROOT_USERNAME");
        String password = requiredEnvironmentVariable("MONGO_ROOT_PASSWORD");

        MongoCredential credential = MongoCredential.createCredential(
            username,
            "admin",
            password.toCharArray()
        );
        MongoClientSettings settings = MongoClientSettings.builder()
            .credential(credential)
            .applyToClusterSettings(cluster ->
                cluster.hosts(List.of(new ServerAddress("127.0.0.1", 27017)))
            )
            .build();

        mongoClient = MongoClients.create(settings);
        MongoDatabase database = mongoClient.getDatabase(DATABASE_NAME)
            .withWriteConcern(WriteConcern.MAJORITY);
        bucket = GridFSBuckets.create(database, BUCKET_NAME);
    }

    public ObjectId upload(
        String filename,
        String contentType,
        InputStream content
    ) {
        GridFSUploadOptions options = new GridFSUploadOptions()
            .metadata(new Document("contentType", contentType));
        return bucket.uploadFromStream(filename, content, options);
    }

    @Override
    public void close() {
        mongoClient.close();
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                "Required environment variable is not set: " + name
            );
        }
        return value;
    }
}
