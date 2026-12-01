package com.autoconsultancy.config;

import com.autoconsultancy.service.SequenceGeneratorService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.event.BeforeConvertEvent;
import org.springframework.data.mongodb.core.mapping.event.AbstractMongoEventListener;
import org.springframework.stereotype.Component;

import java.lang.reflect.Field;
import java.time.LocalDateTime;

@Component
@RequiredArgsConstructor
public class MongoEntityCallback extends AbstractMongoEventListener<Object> {

    private final SequenceGeneratorService sequenceGenerator;

    @Override
    public void onBeforeConvert(BeforeConvertEvent<Object> event) {
        Object source = event.getSource();
        Class<?> clazz = source.getClass();

        if (clazz.isAnnotationPresent(Document.class)) {
            Document documentAnnotation = clazz.getAnnotation(Document.class);
            String collectionName = documentAnnotation.collection();

            if (collectionName == null || collectionName.isEmpty()) {
                collectionName = clazz.getSimpleName().toLowerCase();
            }

            try {
                Field idField = findIdField(clazz);
                boolean isNew = false;
                if (idField != null) {
                    idField.setAccessible(true);
                    Object idValue = idField.get(source);
                    if (idValue == null && idField.getType().equals(Long.class)) {
                        long nextId = sequenceGenerator.generateSequence(collectionName);
                        idField.set(source, nextId);
                        isNew = true;
                    }
                }
                // Populate @CreatedDate / @LastModifiedDate if pre-assigned ID bypassed Spring Data IsNew auditing
                LocalDateTime now = LocalDateTime.now();
                for (Field f : getAllFields(clazz)) {
                    if (f.getType().equals(LocalDateTime.class)) {
                        f.setAccessible(true);
                        if (isNew && f.isAnnotationPresent(CreatedDate.class) && f.get(source) == null) {
                            f.set(source, now);
                        }
                        if (f.isAnnotationPresent(LastModifiedDate.class)) {
                            f.set(source, now);
                        }
                    }
                }
            } catch (Exception e) {
                // Ignore reflection exceptions if any
            }
        }
    }

    private java.util.List<Field> getAllFields(Class<?> clazz) {
        java.util.List<Field> fields = new java.util.ArrayList<>();
        while (clazz != null && clazz != Object.class) {
            fields.addAll(java.util.Arrays.asList(clazz.getDeclaredFields()));
            clazz = clazz.getSuperclass();
        }
        return fields;
    }

    private Field findIdField(Class<?> clazz) {
        while (clazz != null && clazz != Object.class) {
            for (Field field : clazz.getDeclaredFields()) {
                if (field.isAnnotationPresent(org.springframework.data.annotation.Id.class)) {
                    return field;
                }
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }
}
