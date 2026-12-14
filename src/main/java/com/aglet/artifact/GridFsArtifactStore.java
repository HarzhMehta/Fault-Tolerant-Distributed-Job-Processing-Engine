package com.aglet.artifact;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSFile;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
        String host = environmentOrDefault("MONGO_HOST", "127.0.0.1");
        int port = integerEnvironmentOrDefault("MONGO_PORT", 27017);
        MongoClientSettings settings = MongoClientSettings.builder()
            .credential(credential)
            .applyToClusterSettings(cluster ->
                cluster.hosts(List.of(new ServerAddress(host, port)))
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

    public ObjectId upload(Path file, String filename, String contentType)
        throws IOException {
        try (InputStream content = Files.newInputStream(file)) {
            return upload(filename, contentType, content);
        }
    }

    public void downloadTo(String artifactRef, Path destination) throws IOException {
        ObjectId objectId;
        try {
            objectId = new ObjectId(artifactRef);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid GridFS artifact reference.", e);
        }

        try (MongoCursor<GridFSFile> matches =
                 bucket.find(Filters.eq("_id", objectId)).iterator()) {
            if (!matches.hasNext()) {
                throw new IllegalArgumentException(
                    "GridFS artifact does not exist: " + artifactRef
                );
            }
        }

        try (OutputStream output = Files.newOutputStream(destination)) {
            bucket.downloadToStream(objectId, output);
        }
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

    private static String environmentOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int integerEnvironmentOrDefault(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65_535) {
                throw new IllegalStateException(
                    "Environment variable must be a valid port: " + name
                );
            }
            return port;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                "Environment variable must be an integer: " + name,
                e
            );
        }
    }
}
