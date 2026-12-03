package com.autoconsultancy.service;

import com.autoconsultancy.dto.request.BikeInventoryRequest;
import com.autoconsultancy.dto.response.BikeInventoryImageResponse;
import com.autoconsultancy.dto.response.BikeInventoryResponse;
import com.autoconsultancy.entity.BikeInventory;
import com.autoconsultancy.entity.BikeInventory.SaleStatus;
import com.autoconsultancy.entity.BikeInventoryImage;
import com.autoconsultancy.entity.BikeModel;
import com.autoconsultancy.exception.BadRequestException;
import com.autoconsultancy.exception.ResourceNotFoundException;
import com.autoconsultancy.repository.BikeInventoryImageRepository;
import com.autoconsultancy.repository.BikeInventoryRepository;
import com.autoconsultancy.repository.BikeModelRepository;
import com.autoconsultancy.util.InventoryImageBatchLoader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class BikeInventoryService {

    private final BikeInventoryRepository inventoryRepository;
    private final BikeInventoryImageRepository imageRepository;
    private final BikeModelRepository bikeModelRepository;
    private final MongoTemplate mongoTemplate;

    @Value("${file.upload-dir}")
    private String uploadDir;

    private static final List<String> ALLOWED_TYPES = Arrays.asList(
            "image/jpeg", "image/jpg", "image/png", "image/webp");
    private static final List<String> ALLOWED_EXTENSIONS = Arrays.asList(
            "jpg", "jpeg", "png", "webp");
    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024L; // 10 MB
    private final Tika tika = new Tika();

    // ─────────────────────────────────────────────────────────────────────────
    // CRUD
    // ─────────────────────────────────────────────────────────────────────────

    @Transactional
    public BikeInventoryResponse create(BikeInventoryRequest req) {
        BikeModel model = bikeModelRepository.findById(req.getBikeModelId())
                .orElseThrow(() -> new ResourceNotFoundException("Bike model not found: " + req.getBikeModelId()));

        BikeInventory inv = BikeInventory.builder()
                .bikeModel(model)
                .bikeCode(req.getBikeCode())
                .registrationNumber(req.getRegistrationNumber())
                .price(req.getPrice())
                .year(req.getYear())
                .color(req.getColor())
                .kmDriven(req.getKmDriven())
                .fuelType(req.getFuelType() != null ? req.getFuelType() : model.getFuelType())
                .conditionType(req.getConditionType())
                .description(req.getDescription())
                .saleStatus(SaleStatus.NOT_FOR_SALE)
                .active(true)
                .build();

        return mapToResponse(inventoryRepository.save(inv), false);
    }

    @Transactional
    public BikeInventoryResponse update(Long id, BikeInventoryRequest req) {
        BikeInventory inv = getActive(id);

        if (req.getBikeModelId() != null && !req.getBikeModelId().equals(inv.getBikeModel().getId())) {
            BikeModel model = bikeModelRepository.findById(req.getBikeModelId())
                    .orElseThrow(() -> new ResourceNotFoundException("Bike model not found"));
            inv.setBikeModel(model);
        }
        if (req.getBikeCode() != null)           inv.setBikeCode(req.getBikeCode());
        if (req.getRegistrationNumber() != null) inv.setRegistrationNumber(req.getRegistrationNumber());
        if (req.getPrice() != null)              inv.setPrice(req.getPrice());
        if (req.getYear() != null)               inv.setYear(req.getYear());
        if (req.getColor() != null)              inv.setColor(req.getColor());
        if (req.getKmDriven() != null)           inv.setKmDriven(req.getKmDriven());
        if (req.getFuelType() != null)           inv.setFuelType(req.getFuelType());
        if (req.getConditionType() != null)      inv.setConditionType(req.getConditionType());
        if (req.getDescription() != null)        inv.setDescription(req.getDescription());

        return mapToResponse(inventoryRepository.save(inv), false);
    }

    @Transactional
    public void delete(Long id) {
        BikeInventory inv = getActive(id);
        inv.setActive(false);
        inventoryRepository.save(inv);
    }

    @Transactional(readOnly = true)
    public BikeInventoryResponse getById(Long id) {
        BikeInventory inv = inventoryRepository.findById(id)
                .filter(BikeInventory::isActive)
                .orElseThrow(() -> new ResourceNotFoundException("Bike inventory not found: " + id));
        return mapToResponse(inv, true);
    }

    /** Admin: paginated list with filters — all filtering happens at DB level. */
    @Transactional(readOnly = true)
    public Page<BikeInventoryResponse> getAll(Long modelId, Long manufacturerId, String saleStatus, String search, Pageable pageable) {
        String trimmedSearch = null;
        if (search != null && !search.isBlank()) {
            String bounded = search.length() > 200 ? search.substring(0, 200) : search;
            String cleaned = bounded.replaceAll("[\\x00-\\x1F\\x7F]", "").trim();
            if (!cleaned.isEmpty()) trimmedSearch = cleaned;
        }

        // Fast path when no filters or search are applied
        if (trimmedSearch == null && modelId == null && manufacturerId == null && (saleStatus == null || saleStatus.isBlank())) {
            Page<BikeInventory> page = inventoryRepository.findByActiveTrue(pageable);
            return new PageImpl<>(mapListWithBatchImages(page.getContent()), pageable, page.getTotalElements());
        }

        List<Criteria> filters = new java.util.ArrayList<>();
        filters.add(Criteria.where("active").is(true));

        if (trimmedSearch != null) {
            String safeEscaped = trimmedSearch.replaceAll("([\\\\.*+?\\[\\]{}()^$|])", "\\\\$1");
            List<Long> matchingModelIds = bikeModelRepository
                    .findByModelNameContainingIgnoreCase(trimmedSearch)
                    .stream().map(BikeModel::getId).collect(Collectors.toList());

            Criteria bikeCodeCrit = Criteria.where("bikeCode").regex(safeEscaped, "i");
            Criteria regNumCrit = Criteria.where("registrationNumber").regex(safeEscaped, "i");
            Criteria searchCriteria = matchingModelIds.isEmpty()
                    ? new Criteria().orOperator(bikeCodeCrit, regNumCrit)
                    : new Criteria().orOperator(bikeCodeCrit, regNumCrit, Criteria.where("bikeModel.$id").in(matchingModelIds));
            filters.add(searchCriteria);
        }

        if (modelId != null) {
            filters.add(Criteria.where("bikeModel.$id").is(modelId));
        }
        if (manufacturerId != null) {
            List<Long> brandModelIds = getModelIdsByManufacturer(manufacturerId);
            if (brandModelIds.isEmpty()) {
                return Page.empty(pageable);
            }
            filters.add(Criteria.where("bikeModel.$id").in(brandModelIds));
        }
        if (saleStatus != null && !saleStatus.isBlank()) {
            filters.add(Criteria.where("saleStatus").is(saleStatus));
        }

        Query q = new Query(new Criteria().andOperator(filters.toArray(new Criteria[0])));
        long total = mongoTemplate.count(q, BikeInventory.class);
        q.with(pageable);
        List<BikeInventory> results = mongoTemplate.find(q, BikeInventory.class);
        return new PageImpl<>(mapListWithBatchImages(results), pageable, total);
    }

    /** Resolve BikeModel IDs for a manufacturer — handles both @DBRef manufacturer.$id and legacy embedded docs. */
    private List<Long> getModelIdsByManufacturer(Long manufacturerId) {
        Query mq = new Query(Criteria.where("manufacturer.$id").is(manufacturerId));
        List<Long> ids = mongoTemplate.find(mq, BikeModel.class).stream()
                .map(BikeModel::getId).collect(Collectors.toList());
        if (!ids.isEmpty()) return ids;
        return bikeModelRepository.findByManufacturerId(manufacturerId).stream()
                .map(BikeModel::getId).collect(Collectors.toList());
    }

    /** Customer: only AVAILABLE bikes with at least one image */
    @Transactional(readOnly = true)
    public List<BikeInventoryResponse> getAvailableForCustomers(Long manufacturerId, String search) {
        List<BikeInventory> list;
        if (manufacturerId != null) {
            List<Long> brandModelIds = getModelIdsByManufacturer(manufacturerId);
            if (brandModelIds.isEmpty()) {
                list = java.util.Collections.emptyList();
            } else {
                Query q = new Query(Criteria.where("saleStatus").is(SaleStatus.AVAILABLE)
                        .and("active").is(true)
                        .and("bikeModel.$id").in(brandModelIds));
                list = mongoTemplate.find(q, BikeInventory.class);
            }
        } else {
            list = inventoryRepository.findAvailableWithImages();
        }

        if (search != null && !search.isBlank()) {
            String q = search.toLowerCase();
            list = list.stream().filter(inv ->
                    inv.getBikeModel().getModelName().toLowerCase().contains(q) ||
                    inv.getBikeModel().getManufacturer().getName().toLowerCase().contains(q) ||
                    (inv.getBikeCode() != null && inv.getBikeCode().toLowerCase().contains(q)) ||
                    (inv.getColor() != null && inv.getColor().toLowerCase().contains(q))
            ).collect(Collectors.toList());
        }
        return mapListWithBatchImages(list);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SALE STATUS — with backend image validation
    // ─────────────────────────────────────────────────────────────────────────

    @Transactional
    public BikeInventoryResponse enableSale(Long id) {
        BikeInventory inv = getActive(id);

        // BACKEND VALIDATION: must have at least one image
        long imgCount = imageRepository.countByBikeInventoryId(id);
        if (imgCount == 0) {
            throw new BadRequestException(
                "Bike cannot be listed for sale. Please upload at least one bike image.");
        }

        inv.setSaleStatus(SaleStatus.AVAILABLE);
        return mapToResponse(inventoryRepository.save(inv), false);
    }

    @Transactional
    public BikeInventoryResponse disableSale(Long id) {
        BikeInventory inv = getActive(id);
        inv.setSaleStatus(SaleStatus.NOT_FOR_SALE);
        return mapToResponse(inventoryRepository.save(inv), false);
    }

    @Transactional
    public BikeInventoryResponse reserve(Long id) {
        BikeInventory inv = getActive(id);
        if (inv.getSaleStatus() == SaleStatus.SOLD) {
            throw new BadRequestException("Bike is already sold.");
        }
        inv.setSaleStatus(SaleStatus.RESERVED);
        return mapToResponse(inventoryRepository.save(inv), false);
    }

    @Transactional
    public BikeInventoryResponse markSold(Long id) {
        BikeInventory inv = getActive(id);
        inv.setSaleStatus(SaleStatus.SOLD);
        return mapToResponse(inventoryRepository.save(inv), false);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // IMAGE UPLOAD / MANAGEMENT
    // ─────────────────────────────────────────────────────────────────────────

    @Transactional
    public BikeInventoryImageResponse uploadImage(Long inventoryId, MultipartFile file, boolean setPrimary) {
        BikeInventory inv = getActive(inventoryId);

        // Validate
        if (file == null || file.isEmpty()) throw new BadRequestException("File is empty.");
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new BadRequestException("File too large. Max size is 10 MB.");
        }
        String ext = getExtension(file.getOriginalFilename());
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw new BadRequestException("Invalid file extension. Allowed: JPG, PNG, WEBP.");
        }

        try {
            // Detect actual MIME type via magic bytes (do not trust client Content-Type header)
            String detectedMime;
            try (InputStream is = file.getInputStream()) {
                detectedMime = tika.detect(is);
            }
            if (detectedMime == null || !ALLOWED_TYPES.contains(detectedMime.toLowerCase())) {
                throw new BadRequestException("Invalid image content. Allowed: JPG, PNG, WEBP.");
            }

            // Build storage path safely inside uploadDir
            String uuid = UUID.randomUUID().toString();
            String stored = uuid + "." + ext;

            Path baseDir = Paths.get(uploadDir).toAbsolutePath().normalize();
            Path dir = baseDir.resolve("bike-inventory").resolve(String.valueOf(inventoryId)).normalize();
            if (!dir.startsWith(baseDir)) throw new BadRequestException("Invalid upload path.");
            Files.createDirectories(dir);
            Path dest = dir.resolve(stored).normalize();
            if (!dest.startsWith(dir)) throw new BadRequestException("Invalid file path.");
            file.transferTo(dest.toFile());

            // If setPrimary, clear old primary
            if (setPrimary) {
                imageRepository.findByBikeInventoryIdAndPrimaryTrue(inventoryId)
                        .ifPresent(img -> { img.setPrimary(false); imageRepository.save(img); });
            }

            String safeOriginal = file.getOriginalFilename() != null
                    ? Paths.get(file.getOriginalFilename()).getFileName().toString() : stored;
            BikeInventoryImage img = BikeInventoryImage.builder()
                    .bikeInventory(inv)
                    .filePath(dest.toString())
                    .fileName(stored)
                    .originalFileName(safeOriginal)
                    .fileSize(file.getSize())
                    .mimeType(detectedMime)
                    .primary(setPrimary)
                    .build();

            BikeInventoryImage saved = imageRepository.save(img);
            return mapImageToResponse(saved, inventoryId);

        } catch (IOException e) {
            log.error("Failed to store bike inventory image", e);
            throw new RuntimeException("Failed to store image: " + e.getMessage());
        }
    }

    public List<BikeInventoryImageResponse> getImages(Long inventoryId) {
        getActive(inventoryId); // verify exists
        return imageRepository.findByBikeInventoryIdOrderByPrimaryDescCreatedAtAsc(inventoryId)
                .stream().map(img -> mapImageToResponse(img, inventoryId))
                .collect(Collectors.toList());
    }

    @Transactional
    public BikeInventoryImageResponse setPrimary(Long inventoryId, Long imageId) {
        getActive(inventoryId);
        // Clear old primary
        imageRepository.findByBikeInventoryIdAndPrimaryTrue(inventoryId)
                .ifPresent(img -> { img.setPrimary(false); imageRepository.save(img); });
        // Set new primary
        BikeInventoryImage img = imageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found: " + imageId));
        if (!img.getBikeInventory().getId().equals(inventoryId)) {
            throw new BadRequestException("Image does not belong to this bike.");
        }
        img.setPrimary(true);
        return mapImageToResponse(imageRepository.save(img), inventoryId);
    }

    @Transactional
    public void deleteImage(Long inventoryId, Long imageId) {
        BikeInventory inv = getActive(inventoryId);
        BikeInventoryImage img = imageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found: " + imageId));
        if (!img.getBikeInventory().getId().equals(inventoryId)) {
            throw new BadRequestException("Image does not belong to this bike.");
        }

        // Delete physical file
        try {
            Path p = Paths.get(img.getFilePath());
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.warn("Could not delete image file: {}", img.getFilePath());
        }

        boolean wasPrimary = img.isPrimary();
        imageRepository.delete(img);

        // If deleted image was primary, promote next image as primary
        if (wasPrimary) {
            imageRepository.findByBikeInventoryIdOrderByPrimaryDescCreatedAtAsc(inventoryId)
                    .stream().findFirst().ifPresent(next -> {
                        next.setPrimary(true);
                        imageRepository.save(next);
                    });
        }

        // If no images remain, auto-disable sale
        long remaining = imageRepository.countByBikeInventoryId(inventoryId);
        if (remaining == 0 && inv.getSaleStatus() == SaleStatus.AVAILABLE) {
            inv.setSaleStatus(SaleStatus.NOT_FOR_SALE);
            inventoryRepository.save(inv);
            log.info("Bike {} auto-disabled for sale: no images remain", inventoryId);
        }
    }

    /** Serve image file as Resource for download */
    public Resource serveImage(Long inventoryId, Long imageId) {
        BikeInventoryImage img = imageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found: " + imageId));
        if (!img.getBikeInventory().getId().equals(inventoryId)) {
            throw new BadRequestException("Image does not belong to this bike.");
        }
        try {
            Path p = Paths.get(img.getFilePath());
            Resource res = new UrlResource(p.toUri());
            if (res.exists() && res.isReadable()) return res;
            throw new ResourceNotFoundException("Image file not found on disk");
        } catch (MalformedURLException e) {
            throw new RuntimeException("Could not read image file", e);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MAPPING HELPERS
    // ─────────────────────────────────────────────────────────────────────────

    private List<BikeInventoryResponse> mapListWithBatchImages(List<BikeInventory> items) {
        if (items == null || items.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<Long> ids = items.stream().map(BikeInventory::getId).collect(Collectors.toList());
        java.util.Map<Long, List<Long>> imageIdsMap =
                InventoryImageBatchLoader.loadImageIdsByInventoryIds(mongoTemplate, ids);
        return items.stream()
                .map(inv -> mapToSummaryResponse(inv, imageIdsMap.getOrDefault(inv.getId(), java.util.Collections.emptyList())))
                .collect(Collectors.toList());
    }

    private BikeInventoryResponse mapToSummaryResponse(BikeInventory inv, List<Long> orderedImageIds) {
        String primaryUrl = InventoryImageBatchLoader.primaryImageUrl(inv.getId(), orderedImageIds);
        return buildInventoryDto(inv, orderedImageIds.size(), primaryUrl, null);
    }

    public BikeInventoryResponse mapToResponse(BikeInventory inv, boolean includeAllImages) {
        List<BikeInventoryImage> imgs = imageRepository
                .findByBikeInventoryIdOrderByPrimaryDescCreatedAtAsc(inv.getId());

        String primaryUrl = imgs.stream()
                .filter(BikeInventoryImage::isPrimary)
                .findFirst()
                .or(() -> imgs.stream().findFirst())
                .map(img -> "/api/bikes/" + inv.getId() + "/images/" + img.getId() + "/file")
                .orElse(null);

        List<BikeInventoryImageResponse> imageResponses = includeAllImages
                ? imgs.stream().map(img -> mapImageToResponse(img, inv.getId())).collect(Collectors.toList())
                : null;

        return buildInventoryDto(inv, imgs.size(), primaryUrl, imageResponses);
    }

    private BikeInventoryResponse buildInventoryDto(BikeInventory inv,
                                                    int imageCount,
                                                    String primaryUrl,
                                                    List<BikeInventoryImageResponse> imageResponses) {
        BikeModel model = inv.getBikeModel();
        return BikeInventoryResponse.builder()
                .id(inv.getId())
                .bikeCode(inv.getBikeCode())
                .registrationNumber(inv.getRegistrationNumber())
                .bikeModelId(model.getId())
                .modelName(model.getModelName())
                .category(model.getCategory())
                .manufacturerId(model.getManufacturer().getId())
                .manufacturerName(model.getManufacturer().getName())
                .price(inv.getPrice())
                .year(inv.getYear())
                .color(inv.getColor())
                .kmDriven(inv.getKmDriven())
                .fuelType(inv.getFuelType())
                .conditionType(inv.getConditionType())
                .description(inv.getDescription())
                .saleStatus(inv.getSaleStatus().name())
                .active(inv.isActive())
                .imageCount(imageCount)
                .primaryImageUrl(primaryUrl)
                .images(imageResponses)
                .createdAt(inv.getCreatedAt())
                .updatedAt(inv.getUpdatedAt())
                .build();
    }

    private BikeInventoryImageResponse mapImageToResponse(BikeInventoryImage img, Long inventoryId) {
        return BikeInventoryImageResponse.builder()
                .id(img.getId())
                .bikeInventoryId(inventoryId)
                .fileName(img.getFileName())
                .originalFileName(img.getOriginalFileName())
                .fileSize(img.getFileSize())
                .mimeType(img.getMimeType())
                .primary(img.isPrimary())
                .imageUrl("/api/bikes/" + inventoryId + "/images/" + img.getId() + "/file")
                .createdAt(img.getCreatedAt())
                .build();
    }

    private BikeInventory getActive(Long id) {
        return inventoryRepository.findById(id)
                .filter(BikeInventory::isActive)
                .orElseThrow(() -> new ResourceNotFoundException("Bike inventory not found: " + id));
    }

    private String getExtension(String fileName) {
        if (fileName == null || !fileName.contains(".")) return "jpg";
        return fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
    }
}
