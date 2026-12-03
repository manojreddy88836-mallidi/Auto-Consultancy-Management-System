package com.autoconsultancy.service;

import com.autoconsultancy.dto.request.BikeModelRequest;
import com.autoconsultancy.dto.request.BikeVariantRequest;
import com.autoconsultancy.dto.request.ManufacturingYearRequest;
import com.autoconsultancy.dto.response.BikeImageResponse;
import com.autoconsultancy.dto.response.BikeModelResponse;
import com.autoconsultancy.dto.response.BikeVariantResponse;
import com.autoconsultancy.entity.*;
import com.autoconsultancy.exception.BadRequestException;
import com.autoconsultancy.exception.ResourceNotFoundException;
import com.autoconsultancy.repository.*;
import lombok.RequiredArgsConstructor;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BikeModelService {

    private final BikeModelRepository bikeModelRepository;
    private final ManufacturerRepository manufacturerRepository;
    private final BikeVariantRepository bikeVariantRepository;
    private final ManufacturingYearRepository manufacturingYearRepository;
    private final BikeImageRepository bikeImageRepository;
    private final MongoTemplate mongoTemplate;

    @Value("${file.upload-dir:./uploads}")
    private String uploadDir;

    private static final long CATALOG_CACHE_TTL_MS = 60_000L;

    private static final class CatalogCache {
        final List<BikeModelResponse> allModels;
        final List<BikeModelResponse> activeModels;
        final long loadedAtMs;

        CatalogCache(List<BikeModelResponse> allModels, List<BikeModelResponse> activeModels, long loadedAtMs) {
            this.allModels = allModels;
            this.activeModels = activeModels;
            this.loadedAtMs = loadedAtMs;
        }
    }

    private volatile CatalogCache catalogCache;

    private void evictCatalogCache() {
        catalogCache = null;
    }

    private CatalogCache getCatalogCache() {
        CatalogCache snap = catalogCache;
        long now = System.currentTimeMillis();
        if (snap != null && (now - snap.loadedAtMs) < CATALOG_CACHE_TTL_MS) {
            return snap;
        }
        synchronized (this) {
            now = System.currentTimeMillis();
            if (catalogCache != null && (now - catalogCache.loadedAtMs) < CATALOG_CACHE_TTL_MS) {
                return catalogCache;
            }
            List<BikeModel> rawAll = bikeModelRepository.findAll();
            List<BikeModelResponse> allDtos = new ArrayList<>(rawAll.size());
            List<BikeModelResponse> activeDtos = new ArrayList<>(rawAll.size());
            for (BikeModel model : rawAll) {
                BikeModelResponse base = mapToResponse(model, 0L);
                allDtos.add(base);
                if (model.isActive()) {
                    activeDtos.add(base);
                }
            }
            CatalogCache built = new CatalogCache(
                    Collections.unmodifiableList(allDtos),
                    Collections.unmodifiableList(activeDtos),
                    now
            );
            catalogCache = built;
            return built;
        }
    }

    private BikeModelResponse withInventoryCount(BikeModelResponse base, long invCount) {
        return base.toBuilder()
                .availableInventoryCount(invCount)
                .active(invCount > 0)
                .build();
    }

    // ── Allowed image types ──────────────────────────────────────────────
    private static final Set<String> ALLOWED_MIME_TYPES =
            Set.of("image/jpeg", "image/jpg", "image/png", "image/webp");
    private static final Set<String> ALLOWED_EXTENSIONS =
            Set.of(".jpg", ".jpeg", ".png", ".webp");
    private static final long MAX_IMAGE_SIZE = 10 * 1024 * 1024L; // 10 MB

    // ── URL builder ─────────────────────────────────────────────────────
    private String buildImageUrl(Long imageId) {
        return "/api/bike-models/images/" + imageId + "/file";
    }

    // ── Inventory-count helper ───────────────────────────────────────────
    /**
     * Build a modelId -> availableCount map from a single MongoDB $group aggregation.
     * Avoids N+1 per-model count queries and keeps availableInventoryCount live.
     */
    private Map<Long, Long> buildInventoryCountMap() {
        Map<Long, Long> map = new HashMap<>();
        List<org.bson.Document> pipeline = Arrays.asList(
                new org.bson.Document("$match",
                        new org.bson.Document("active", true).append("saleStatus", "AVAILABLE")),
                new org.bson.Document("$group",
                        new org.bson.Document("_id", "$bikeModel.$id")
                                .append("count", new org.bson.Document("$sum", 1L)))
        );
        for (org.bson.Document doc : mongoTemplate.getCollection("bike_inventory").aggregate(pipeline)) {
            Object idObj = doc.get("_id");
            Object cntObj = doc.get("count");
            if (idObj instanceof Number idNum && cntObj instanceof Number cntNum) {
                map.put(idNum.longValue(), cntNum.longValue());
            }
        }
        return map;
    }

    // ── Mapper ──────────────────────────────────────────────────────────
    private BikeImageResponse mapImage(BikeImage img) {
        return BikeImageResponse.builder()
                .id(img.getId())
                .bikeModelId(img.getBikeModel().getId())
                .fileName(img.getFileName())
                .originalFileName(img.getOriginalFileName())
                .primary(img.isPrimary())
                .fileSize(img.getFileSize())
                .mimeType(img.getMimeType())
                .imageUrl(buildImageUrl(img.getId()))
                .createdAt(img.getCreatedAt())
                .build();
    }

    /**
     * Map a BikeModel to a response.
     * availableInventoryCount: pass the pre-fetched count from the batch map.
     *   - Null means "not yet looked up" -> will be fetched individually.
     *   - 0L  means "looked up, none available".
     */
    private BikeModelResponse mapToResponse(BikeModel model, Long availableInventoryCount) {
        List<BikeImage> imgs = model.getImages() != null ? model.getImages() : List.of();
        String primaryUrl = imgs.stream()
                .filter(BikeImage::isPrimary)
                .findFirst()
                .or(() -> imgs.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(imgs.get(0)))
                .map(i -> buildImageUrl(i.getId()))
                .orElse(null);

        // ── Derived active status from inventory ──────────────────────────
        // If count not passed in, fetch it now (single-model scenario)
        long invCount = (availableInventoryCount != null)
                ? availableInventoryCount
                : bikeModelRepository.countAvailableInventoryForModel(model.getId());
        boolean derivedActive = invCount > 0;

        BikeModel.SaleStatus status = model.getSaleStatus() != null ? model.getSaleStatus() : BikeModel.SaleStatus.NOT_FOR_SALE;
        boolean forSale = model.getAvailableForSale() != null ? model.getAvailableForSale() : false;

        Manufacturer mfr = model.getManufacturer();
        Long mfrId = mfr != null ? mfr.getId() : null;
        String mfrName = mfr != null ? mfr.getName() : "Unknown";

        return BikeModelResponse.builder()
                .id(model.getId())
                .manufacturerId(mfrId)
                .manufacturerName(mfrName)
                .modelName(model.getModelName())
                .category(model.getCategory())
                .fuelType(model.getFuelType())
                .active(derivedActive)
                .availableInventoryCount(invCount)
                .availableForSale(forSale)
                .saleStatus(status.name())
                .price(model.getPrice())
                .images(imgs.stream().map(this::mapImage).collect(Collectors.toList()))
                .primaryImageUrl(primaryUrl)
                .variants(model.getVariants() != null ? model.getVariants().stream()
                        .map(v -> BikeVariantResponse.builder()
                                .id(v.getId())
                                .variantName(v.getVariantName())
                                .engineCC(v.getEngineCC())
                                .active(v.isActive())
                                .build())
                        .collect(Collectors.toList()) : List.of())
                .years(model.getManufacturingYears() != null ? model.getManufacturingYears().stream()
                        .map(ManufacturingYear::getYear)
                        .collect(Collectors.toList()) : List.of())
                .createdAt(model.getCreatedAt())
                .build();
    }

    /** Convenience overload: fetch count individually */
    private BikeModelResponse mapToResponse(BikeModel model) {
        return mapToResponse(model, null);
    }

    // ── Public: models by manufacturer ──────────────────────────────────
    @Transactional(readOnly = true)
    public List<BikeModelResponse> getByManufacturerId(Long manufacturerId) {
        CatalogCache cache = getCatalogCache();
        Map<Long, Long> countMap = buildInventoryCountMap();
        return cache.activeModels.stream()
                .filter(m -> manufacturerId != null && manufacturerId.equals(m.getManufacturerId()))
                .map(m -> withInventoryCount(m, countMap.getOrDefault(m.getId(), 0L)))
                .collect(Collectors.toList());
    }

    // ── Public: all active bike models ──────────────────────────────────
    @Transactional(readOnly = true)
    public List<BikeModelResponse> getAllActive() {
        CatalogCache cache = getCatalogCache();
        Map<Long, Long> countMap = buildInventoryCountMap();
        return cache.activeModels.stream()
                .map(m -> withInventoryCount(m, countMap.getOrDefault(m.getId(), 0L)))
                .collect(Collectors.toList());
    }

    // ── Public: AVAILABLE bikes for sale ───────────────────────────────
    @Transactional(readOnly = true)
    public List<BikeModelResponse> getAvailableForSale(String search, Long manufacturerId) {
        List<BikeModel> all = bikeModelRepository.findBySaleStatusAndActiveTrueAndAvailableForSaleTrue(
                BikeModel.SaleStatus.AVAILABLE);

        // Optional in-memory filter
        if (manufacturerId != null) {
            all = all.stream().filter(m -> m.getManufacturer().getId().equals(manufacturerId)).collect(Collectors.toList());
        }
        if (search != null && !search.isBlank()) {
            String q = search.toLowerCase();
            all = all.stream().filter(m ->
                    m.getModelName().toLowerCase().contains(q) ||
                    m.getManufacturer().getName().toLowerCase().contains(q) ||
                    (m.getCategory() != null && m.getCategory().toLowerCase().contains(q))
            ).collect(Collectors.toList());
        }
        Map<Long, Long> countMap = buildInventoryCountMap();
        return all.stream()
                .map(m -> mapToResponse(m, countMap.getOrDefault(m.getId(), 0L)))
                .collect(Collectors.toList());
    }

    // ── Public: single bike detail ─────────────────────────────────────
    @Transactional(readOnly = true)
    public BikeModelResponse getPublicDetail(Long id) {
        BikeModel model = bikeModelRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Bike not found"));
        long invCount = mongoTemplate.count(
                org.springframework.data.mongodb.core.query.Query.query(
                        org.springframework.data.mongodb.core.query.Criteria.where("active").is(true)
                                .and("saleStatus").is("AVAILABLE")
                                .and("bikeModel.$id").is(id)),
                "bike_inventory");
        return mapToResponse(model, invCount);
    }

    // ── Admin: variants ─────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public List<BikeVariantResponse> getVariants(Long modelId) {
        return bikeVariantRepository.findByBikeModelIdAndActiveTrue(modelId).stream()
                .map(v -> BikeVariantResponse.builder()
                        .id(v.getId())
                        .variantName(v.getVariantName())
                        .engineCC(v.getEngineCC())
                        .active(v.isActive())
                        .build())
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<Integer> getYears(Long modelId) {
        return manufacturingYearRepository.findByBikeModelIdAndActiveTrue(modelId).stream()
                .map(ManufacturingYear::getYear)
                .collect(Collectors.toList());
    }

    // ── Admin: all models (paginated + filtered from cache) ─────────────
    @Transactional(readOnly = true)
    public Page<BikeModelResponse> getAll(Long manufacturerId, String search, Pageable pageable) {
        CatalogCache cache = getCatalogCache();
        String q = (search != null && !search.isBlank()) ? search.trim().toLowerCase() : null;

        List<BikeModelResponse> filtered = cache.allModels.stream()
                .filter(m -> manufacturerId == null || manufacturerId.equals(m.getManufacturerId()))
                .filter(m -> q == null
                        || (m.getModelName() != null && m.getModelName().toLowerCase().contains(q))
                        || (m.getManufacturerName() != null && m.getManufacturerName().toLowerCase().contains(q))
                        || (m.getCategory() != null && m.getCategory().toLowerCase().contains(q)))
                .collect(Collectors.toList());

        long total = filtered.size();
        int start = (int) Math.min(pageable.getOffset(), total);
        int end = (int) Math.min((long) start + pageable.getPageSize(), total);
        Map<Long, Long> countMap = buildInventoryCountMap();
        List<BikeModelResponse> pageContent = filtered.subList(start, end).stream()
                .map(m -> withInventoryCount(m, countMap.getOrDefault(m.getId(), 0L)))
                .collect(Collectors.toList());

        return new PageImpl<>(pageContent, pageable, total);
    }

    // ── Admin: create ───────────────────────────────────────────────────
    @Transactional
    public BikeModelResponse create(BikeModelRequest request) {
        Manufacturer manufacturer = manufacturerRepository.findById(request.getManufacturerId())
                .orElseThrow(() -> new ResourceNotFoundException("Manufacturer not found"));

        BikeModel.SaleStatus status = resolveSaleStatus(request.getSaleStatus(), request.getAvailableForSale());

        BikeModel model = BikeModel.builder()
                .manufacturer(manufacturer)
                .modelName(request.getModelName())
                .category(request.getCategory())
                .fuelType(request.getFuelType())
                .active(request.getActive() != null ? request.getActive() : true)
                .availableForSale(request.getAvailableForSale() != null ? request.getAvailableForSale() : false)
                .saleStatus(status)
                .price(request.getPrice())
                .build();

        BikeModelResponse saved = mapToResponse(bikeModelRepository.save(model));
        evictCatalogCache();
        return saved;
    }

    // ── Admin: update ───────────────────────────────────────────────────
    @Transactional
    public BikeModelResponse update(Long id, BikeModelRequest request) {
        BikeModel model = bikeModelRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));

        Manufacturer manufacturer = manufacturerRepository.findById(request.getManufacturerId())
                .orElseThrow(() -> new ResourceNotFoundException("Manufacturer not found"));

        model.setManufacturer(manufacturer);
        model.setModelName(request.getModelName());
        model.setCategory(request.getCategory());
        model.setFuelType(request.getFuelType());
        if (request.getActive() != null) model.setActive(request.getActive());
        if (request.getPrice() != null) model.setPrice(request.getPrice());

        if (request.getAvailableForSale() != null) {
            model.setAvailableForSale(request.getAvailableForSale());
        }
        if (request.getSaleStatus() != null) {
            Boolean avail = model.getAvailableForSale();
            model.setSaleStatus(resolveSaleStatus(request.getSaleStatus(), avail != null ? avail : false));
        }

        BikeModelResponse saved = mapToResponse(bikeModelRepository.save(model));
        evictCatalogCache();
        return saved;
    }

    // ── Admin: update sale status ────────────────────────────────────────
    @Transactional
    public BikeModelResponse updateSaleStatus(Long id, String statusStr) {
        BikeModel model = bikeModelRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));

        try {
            BikeModel.SaleStatus status = BikeModel.SaleStatus.valueOf(statusStr.toUpperCase());
            model.setSaleStatus(status);
            model.setAvailableForSale(status == BikeModel.SaleStatus.AVAILABLE);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid sale status: " + statusStr);
        }

        BikeModelResponse saved = mapToResponse(bikeModelRepository.save(model));
        evictCatalogCache();
        return saved;
    }

    // ── Admin: deactivate ────────────────────────────────────────────────
    @Transactional
    public void deactivate(Long id) {
        BikeModel model = bikeModelRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));
        model.setActive(false);
        bikeModelRepository.save(model);
        evictCatalogCache();
    }

    // ── Image: upload ────────────────────────────────────────────────────
    @Transactional
    public BikeImageResponse uploadImage(Long modelId, MultipartFile file, boolean setPrimary) {
        BikeModel model = bikeModelRepository.findById(modelId)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));

        validateImageFile(file);

        try {
            String detectedMime;
            try (java.io.InputStream is = file.getInputStream()) {
                detectedMime = new Tika().detect(is);
            }
            if (detectedMime == null || !ALLOWED_MIME_TYPES.contains(detectedMime.toLowerCase())) {
                throw new BadRequestException("Invalid image content. Allowed: JPG, JPEG, PNG, WEBP");
            }

            String originalFileName = file.getOriginalFilename();
            String ext = getExtension(originalFileName);
            String fileName = UUID.randomUUID().toString() + ext;

            Path baseDir = Paths.get(uploadDir).toAbsolutePath().normalize();
            Path uploadPath = baseDir.resolve("bike-images").resolve(String.valueOf(modelId)).normalize();
            if (!uploadPath.startsWith(baseDir)) throw new BadRequestException("Invalid upload path");
            Files.createDirectories(uploadPath);
            Path filePath = uploadPath.resolve(fileName).normalize();
            if (!filePath.startsWith(uploadPath)) throw new BadRequestException("Invalid file path");
            file.transferTo(filePath.toFile());

            // If this is the first image or setPrimary requested, unset any existing primary
            boolean isFirstImage = bikeImageRepository.countByBikeModelId(modelId) == 0;
            if (setPrimary || isFirstImage) {
                // Unset existing primary
                bikeImageRepository.findByBikeModelIdAndPrimaryTrue(modelId)
                        .ifPresent(img -> { img.setPrimary(false); bikeImageRepository.save(img); });
            }

            BikeImage img = BikeImage.builder()
                    .bikeModel(model)
                    .fileName(fileName)
                    .originalFileName(originalFileName)
                    .filePath(filePath.toString())
                    .fileSize(file.getSize())
                    .mimeType(detectedMime)
                    .primary(setPrimary || isFirstImage)
                    .build();

            BikeImageResponse saved = mapImage(bikeImageRepository.save(img));
            evictCatalogCache();
            return saved;
        } catch (IOException e) {
            throw new BadRequestException("Failed to store image: " + e.getMessage());
        }
    }

    // ── Image: list ──────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public List<BikeImageResponse> getImages(Long modelId) {
        return bikeImageRepository.findByBikeModelIdOrderByPrimaryDescCreatedAtAsc(modelId)
                .stream().map(this::mapImage).collect(Collectors.toList());
    }

    // ── Image: serve file ────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Resource getImageFile(Long imageId) {
        BikeImage img = bikeImageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found"));
        File file = new File(img.getFilePath());
        if (!file.exists()) throw new ResourceNotFoundException("Image file not found on disk");
        return new FileSystemResource(file);
    }

    // ── Image: set primary ───────────────────────────────────────────────
    @Transactional
    public BikeImageResponse setPrimaryImage(Long modelId, Long imageId) {
        BikeImage img = bikeImageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found"));
        if (!img.getBikeModel().getId().equals(modelId))
            throw new BadRequestException("Image does not belong to this bike model");

        // Unset existing primary
        bikeImageRepository.findByBikeModelIdAndPrimaryTrue(modelId)
                .ifPresent(p -> { p.setPrimary(false); bikeImageRepository.save(p); });

        img.setPrimary(true);
        BikeImageResponse saved = mapImage(bikeImageRepository.save(img));
        evictCatalogCache();
        return saved;
    }

    // ── Image: delete ────────────────────────────────────────────────────
    @Transactional
    public void deleteImage(Long modelId, Long imageId) {
        BikeImage img = bikeImageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found"));
        if (!img.getBikeModel().getId().equals(modelId))
            throw new BadRequestException("Image does not belong to this bike model");

        File file = new File(img.getFilePath());
        if (file.exists()) file.delete();

        boolean wasPrimary = img.isPrimary();
        bikeImageRepository.delete(img);

        // If deleted image was primary, auto-assign the next available as primary
        if (wasPrimary) {
            bikeImageRepository.findByBikeModelIdOrderByPrimaryDescCreatedAtAsc(modelId)
                    .stream().findFirst().ifPresent(next -> {
                        next.setPrimary(true);
                        bikeImageRepository.save(next);
                    });
        }
        evictCatalogCache();
    }

    // ── Variant helpers ──────────────────────────────────────────────────
    @Transactional
    public BikeVariantResponse addVariant(Long modelId, BikeVariantRequest request) {
        BikeModel model = bikeModelRepository.findById(modelId)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));

        BikeVariant variant = BikeVariant.builder()
                .bikeModel(model)
                .variantName(request.getVariantName())
                .engineCC(request.getEngineCC())
                .active(request.getActive() != null ? request.getActive() : true)
                .build();

        variant = bikeVariantRepository.save(variant);
        evictCatalogCache();
        return BikeVariantResponse.builder()
                .id(variant.getId())
                .variantName(variant.getVariantName())
                .engineCC(variant.getEngineCC())
                .active(variant.isActive())
                .build();
    }

    @Transactional
    public BikeVariantResponse updateVariant(Long variantId, BikeVariantRequest request) {
        BikeVariant variant = bikeVariantRepository.findById(variantId)
                .orElseThrow(() -> new ResourceNotFoundException("Variant not found"));
        variant.setVariantName(request.getVariantName());
        variant.setEngineCC(request.getEngineCC());
        if (request.getActive() != null) variant.setActive(request.getActive());
        variant = bikeVariantRepository.save(variant);
        evictCatalogCache();
        return BikeVariantResponse.builder()
                .id(variant.getId())
                .variantName(variant.getVariantName())
                .engineCC(variant.getEngineCC())
                .active(variant.isActive())
                .build();
    }

    @Transactional
    public void deleteVariant(Long variantId) {
        bikeVariantRepository.deleteById(variantId);
        evictCatalogCache();
    }

    @Transactional
    public void addYear(Long modelId, ManufacturingYearRequest request) {
        BikeModel model = bikeModelRepository.findById(modelId)
                .orElseThrow(() -> new ResourceNotFoundException("Bike Model not found"));
        ManufacturingYear year = ManufacturingYear.builder()
                .bikeModel(model)
                .year(request.getYear())
                .active(request.getActive() != null ? request.getActive() : true)
                .build();
        manufacturingYearRepository.save(year);
        evictCatalogCache();
    }

    @Transactional
    public void deleteYear(Long yearId) {
        manufacturingYearRepository.deleteById(yearId);
        evictCatalogCache();
    }

    // ── Private helpers ──────────────────────────────────────────────────
    private BikeModel.SaleStatus resolveSaleStatus(String statusStr, Boolean availableForSale) {
        if (statusStr != null && !statusStr.isBlank()) {
            try { return BikeModel.SaleStatus.valueOf(statusStr.toUpperCase()); }
            catch (IllegalArgumentException ignored) {}
        }
        if (Boolean.TRUE.equals(availableForSale)) return BikeModel.SaleStatus.AVAILABLE;
        return BikeModel.SaleStatus.NOT_FOR_SALE;
    }

    private void validateImageFile(MultipartFile file) {
        if (file == null || file.isEmpty())
            throw new BadRequestException("Image file is empty");
        if (file.getSize() > MAX_IMAGE_SIZE)
            throw new BadRequestException("Image exceeds 10 MB limit");

        String mime = file.getContentType();
        if (mime == null || !ALLOWED_MIME_TYPES.contains(mime.toLowerCase()))
            throw new BadRequestException("Invalid file type. Allowed: JPG, JPEG, PNG, WEBP");

        String name = file.getOriginalFilename();
        if (name == null) throw new BadRequestException("Invalid file name");
        String ext = getExtension(name).toLowerCase();
        if (!ALLOWED_EXTENSIONS.contains(ext))
            throw new BadRequestException("Invalid file extension. Allowed: .jpg, .jpeg, .png, .webp");
    }

    private String getExtension(String fileName) {
        if (fileName == null || !fileName.contains(".")) return "";
        return fileName.substring(fileName.lastIndexOf("."));
    }
}
