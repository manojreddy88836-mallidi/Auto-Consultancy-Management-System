package com.autoconsultancy.service;

import com.autoconsultancy.dto.request.ManufacturerRequest;
import com.autoconsultancy.entity.Manufacturer;
import com.autoconsultancy.exception.ResourceNotFoundException;
import com.autoconsultancy.repository.ManufacturerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class ManufacturerService {

    private final ManufacturerRepository manufacturerRepository;

    private volatile List<Manufacturer> cachedActiveBrands;
    private volatile long cachedActiveAtMs = 0L;
    private static final long BRAND_CACHE_TTL_MS = 60_000L;

    public List<Manufacturer> getAllActive() {
        List<Manufacturer> snap = cachedActiveBrands;
        long now = System.currentTimeMillis();
        if (snap != null && (now - cachedActiveAtMs) < BRAND_CACHE_TTL_MS) {
            return snap;
        }
        synchronized (this) {
            now = System.currentTimeMillis();
            if (cachedActiveBrands != null && (now - cachedActiveAtMs) < BRAND_CACHE_TTL_MS) {
                return cachedActiveBrands;
            }
            List<Manufacturer> fresh = List.copyOf(manufacturerRepository.findByActiveTrue());
            cachedActiveBrands = fresh;
            cachedActiveAtMs = now;
            return fresh;
        }
    }

    private void evictBrandCache() {
        cachedActiveBrands = null;
        cachedActiveAtMs = 0L;
    }

    public Page<Manufacturer> getAll(Pageable pageable) {
        return manufacturerRepository.findAll(pageable);
    }

    public Manufacturer getById(Long id) {
        return manufacturerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found with id: " + id));
    }

    public Manufacturer create(ManufacturerRequest request) {
        Manufacturer manufacturer = Manufacturer.builder()
                .name(request.getName())
                .logoUrl(request.getLogoUrl())
                .country(request.getCountry())
                .active(request.isActive())
                .build();
        Manufacturer saved = manufacturerRepository.save(manufacturer);
        evictBrandCache();
        return saved;
    }

    public Manufacturer update(Long id, ManufacturerRequest request) {
        Manufacturer manufacturer = manufacturerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found"));
        
        manufacturer.setName(request.getName());
        manufacturer.setLogoUrl(request.getLogoUrl());
        manufacturer.setCountry(request.getCountry());
        manufacturer.setActive(request.isActive());
        
        Manufacturer saved = manufacturerRepository.save(manufacturer);
        evictBrandCache();
        return saved;
    }

    public void deactivate(Long id) {
        Manufacturer manufacturer = manufacturerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found"));
        manufacturer.setActive(false);
        manufacturerRepository.save(manufacturer);
        evictBrandCache();
    }

    public Manufacturer activate(Long id) {
        Manufacturer manufacturer = manufacturerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found"));
        manufacturer.setActive(true);
        Manufacturer saved = manufacturerRepository.save(manufacturer);
        evictBrandCache();
        return saved;
    }
}
