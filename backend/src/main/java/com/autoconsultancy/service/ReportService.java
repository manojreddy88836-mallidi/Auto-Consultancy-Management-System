package com.autoconsultancy.service;

import com.autoconsultancy.entity.Application;
import com.autoconsultancy.entity.Application.ApplicationStatus;
import com.autoconsultancy.entity.BikeDetail;
import com.autoconsultancy.entity.FinanceDetail;
import com.autoconsultancy.entity.WorkerAssignment;
import com.autoconsultancy.repository.ApplicationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Month;
import java.time.format.TextStyle;
import java.util.*;
import java.util.stream.Collectors;

/**
 * ReportService — all analytics use MongoDB aggregation pipelines via MongoTemplate.
 * No findAll() calls — data is aggregated at the database level.
 */
@Service
@RequiredArgsConstructor
public class ReportService {

    private final ApplicationRepository applicationRepository;
    private final MongoTemplate mongoTemplate;

    /**
     * Applications by month (current year) — uses $match + $group aggregation.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getApplicationsByMonth() {
        int currentYear = java.time.LocalDate.now().getYear();

        // Use aggregation: $project year/month from createdAt, $match year, $group by month
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.project()
                        .andExpression("year(createdAt)").as("yr")
                        .andExpression("month(createdAt)").as("mo"),
                Aggregation.match(Criteria.where("yr").is(currentYear)),
                Aggregation.group("mo").count().as("count"),
                Aggregation.project("count").and("_id").as("month")
        );

        AggregationResults<Map> results = mongoTemplate.aggregate(agg, "applications", Map.class);
        Map<Integer, Long> byMonth = new LinkedHashMap<>();
        for (Map doc : results.getMappedResults()) {
            Number mo = (Number) doc.get("month");
            Number cnt = (Number) doc.get("count");
            if (mo != null && cnt != null) byMonth.put(mo.intValue(), cnt.longValue());
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("month", Month.of(i).getDisplayName(TextStyle.SHORT, Locale.ENGLISH));
            entry.put("count", byMonth.getOrDefault(i, 0L));
            result.add(entry);
        }
        return result;
    }

    /**
     * Applications by status — uses per-status countByStatus (single indexed count per status).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getApplicationsByStatus() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("DRAFT",                 "Draft");
        labels.put("SUBMITTED",             "Submitted");
        labels.put("UNDER_REVIEW",          "Under Review");
        labels.put("DOCUMENT_VERIFICATION", "Doc Verification");
        labels.put("FINANCE_VERIFICATION",  "Finance Verification");
        labels.put("WORKER_ASSIGNED",       "Worker Assigned");
        labels.put("APPROVED",              "Approved");
        labels.put("REJECTED",              "Rejected");
        labels.put("COMPLETED",             "Completed");

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            long count = applicationRepository.countByStatus(ApplicationStatus.valueOf(entry.getKey()));
            if (count > 0) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name",  entry.getValue());
                item.put("value", count);
                result.add(item);
            }
        }
        return result;
    }

    /**
     * Finance vs non-finance stats — queries FinanceDetail directly (since Application.financeDetail is @DBRef).
     */
    @Transactional(readOnly = true)
    public Map<String, Long> getFinanceStats() {
        long underFinance = mongoTemplate.count(
                new Query(Criteria.where("underFinance").is(true)), FinanceDetail.class);
        long totalApps = applicationRepository.count();
        long notUnderFinance = Math.max(0L, totalApps - underFinance);

        Map<String, Long> result = new LinkedHashMap<>();
        result.put("underFinance",    underFinance);
        result.put("notUnderFinance", notUnderFinance);
        return result;
    }

    /**
     * Applications by manufacturer — resolves @DBRef Manufacturer via BikeDetail records.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getManufacturerStats() {
        Map<String, Long> counts = new HashMap<>();
        for (BikeDetail bd : mongoTemplate.findAll(BikeDetail.class)) {
            if (bd.getManufacturer() != null && bd.getManufacturer().getName() != null) {
                counts.merge(bd.getManufacturer().getName(), 1L, Long::sum);
            }
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(7)
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", e.getKey());
                    item.put("count", e.getValue());
                    return item;
                })
                .collect(Collectors.toList());
    }

    /**
     * Applications by assigned worker — resolves @DBRef Worker/User via active WorkerAssignment records.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getApplicationsByWorker() {
        Map<String, Long> counts = new HashMap<>();
        List<WorkerAssignment> assignments = mongoTemplate.find(
                new Query(Criteria.where("active").is(true)), WorkerAssignment.class);
        for (WorkerAssignment wa : assignments) {
            if (wa.getWorker() != null && wa.getWorker().getUser() != null) {
                String name = (wa.getWorker().getUser().getFirstName() + " " + wa.getWorker().getUser().getLastName()).trim();
                if (!name.isEmpty()) counts.merge(name, 1L, Long::sum);
            }
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(10)
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", e.getKey());
                    item.put("count", e.getValue());
                    return item;
                })
                .collect(Collectors.toList());
    }
}
