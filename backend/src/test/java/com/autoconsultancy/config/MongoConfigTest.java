package com.autoconsultancy.config;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MongoConfigTest {

    @Test
    void buildSettingsSupportsAtlasSrvUriWithoutHostConflict() {
        MongoConfig cfg = new MongoConfig();
        MongoClientSettings settings = cfg.buildSettings(
                "mongodb+srv://user:pass@cluster0.example.mongodb.net/shop_management?retryWrites=true&w=majority"
        );
        assertEquals("cluster0.example.mongodb.net", settings.getClusterSettings().getSrvHost());
        assertEquals(10, settings.getConnectionPoolSettings().getMaxSize());
        assertEquals(2, settings.getConnectionPoolSettings().getMinSize());
        try (MongoClient client = com.mongodb.client.MongoClients.create(settings)) {
            assertNotNull(client);
        }
    }

    @Test
    void mongoClientBeanCreatesCleanlyForLocalUri() throws Exception {
        MongoConfig cfg = new MongoConfig();
        var f = MongoConfig.class.getDeclaredField("mongoUri");
        f.setAccessible(true);
        f.set(cfg, "mongodb://localhost:27017/shop_management_qa_audit");

        try (MongoClient client = cfg.mongoClient()) {
            assertNotNull(client);
        }
    }
}
