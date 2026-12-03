package com.autoconsultancy.util;

import com.mongodb.DBRef;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.*;

/**
 * Loads bike inventory image IDs in a single projected MongoDB query without
 * triggering Spring Data @DBRef hydration back to BikeInventory / BikeModel.
 */
public final class InventoryImageBatchLoader {

    private InventoryImageBatchLoader() {
    }

    /**
     * Returns inventoryId -> ordered list of image IDs (primary image first, then oldest first).
     */
    public static Map<Long, List<Long>> loadImageIdsByInventoryIds(MongoTemplate mongoTemplate,
                                                                   Collection<Long> inventoryIds) {
        if (inventoryIds == null || inventoryIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Long> uniqueIds = inventoryIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<Long, List<Long>> grouped = new HashMap<>();
        Document filter = new Document("bikeInventory.$id", new Document("$in", uniqueIds));
        Document projection = new Document("_id", 1)
                .append("bikeInventory", 1)
                .append("primary", 1)
                .append("createdAt", 1);
        Document sort = new Document("primary", -1)
                .append("createdAt", 1)
                .append("_id", 1);

        for (Document doc : mongoTemplate.getCollection("bike_inventory_images")
                .find(filter)
                .projection(projection)
                .sort(sort)) {
            Long invId = extractInventoryId(doc.get("bikeInventory"));
            Object imgIdObj = doc.get("_id");
            if (invId != null && imgIdObj instanceof Number imgNum) {
                grouped.computeIfAbsent(invId, k -> new ArrayList<>()).add(imgNum.longValue());
            }
        }
        return grouped;
    }

    public static String primaryImageUrl(Long inventoryId, List<Long> orderedImageIds) {
        if (inventoryId == null || orderedImageIds == null || orderedImageIds.isEmpty()) {
            return null;
        }
        return "/api/bikes/" + inventoryId + "/images/" + orderedImageIds.get(0) + "/file";
    }

    private static Long extractInventoryId(Object ref) {
        if (ref instanceof DBRef dbRef && dbRef.getId() instanceof Number n) {
            return n.longValue();
        }
        if (ref instanceof Document doc && doc.get("$id") instanceof Number n) {
            return n.longValue();
        }
        if (ref instanceof Number n) {
            return n.longValue();
        }
        return null;
    }
}
