package com.stockflow.design.internal.repository;

import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.StoredFileReferences;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The design files a draft revision or a confirmed snapshot names, the images and source files a customer uploaded into
 * a design, the files in a design project's library and those of the studio's library, for the orphaned-file sweep. Every
 * revision and every image row is kept, so only a file whose attaching transaction never committed is an orphan - or, in
 * the studio's library, one its item was given another file for.
 */
@Component
class DesignFileReferences implements StoredFileReferences {

    private final NamedParameterJdbcTemplate jdbc;

    DesignFileReferences(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Set<FileCategory> categories() {
        return Set.of(FileCategory.DESIGN_RENDER, FileCategory.DESIGN_ASSET, FileCategory.PRINT_MODEL,
                FileCategory.DESIGN_SOURCE, FileCategory.DESIGN_LIBRARY);
    }

    @Override
    public Set<String> referenced(FileCategory category, Collection<String> keys) {
        if (keys.isEmpty()) {
            return Set.of();
        }
        if (category == FileCategory.DESIGN_ASSET) {
            // A design project's library file is claimed while it is in the library; removed, the sweep takes it -
            // every design it was placed on holds its own copy (kltn-docs 12 BR-18).
            return new HashSet<>(jdbc.queryForList("""
                    SELECT storage_key FROM design.design_asset WHERE storage_key IN (:keys)
                    UNION
                    SELECT storage_key FROM design.design_project_asset WHERE storage_key IN (:keys)""",
                    Map.of("keys", keys), String.class));
        }
        if (category == FileCategory.DESIGN_SOURCE) {
            // A source file row is never removed, and a snapshot freezes only keys such rows name (task 4.3).
            return new HashSet<>(jdbc.queryForList(
                    "SELECT storage_key FROM design.design_source_file WHERE storage_key IN (:keys)",
                    Map.of("keys", keys), String.class));
        }
        if (category == FileCategory.DESIGN_LIBRARY) {
            // The file a library item was last read from; one it no longer names is nobody's (kltn-docs 12 BR-27).
            return new HashSet<>(jdbc.queryForList(
                    "SELECT source_key FROM design.design_library_item WHERE source_key IN (:keys)",
                    Map.of("keys", keys), String.class));
        }
        if (category == FileCategory.PRINT_MODEL) {
            // The template's 3D model an approved design was approved on, frozen in its snapshot (kltn-docs 12 BR-08):
            // the template may have been given a newer file since, and the approved design must still open on this one.
            return new HashSet<>(jdbc.queryForList("""
                    SELECT template -> 'model3d' ->> 'fileKey' FROM design.design_snapshot
                     WHERE template -> 'model3d' ->> 'fileKey' IN (:keys)""", Map.of("keys", keys), String.class));
        }
        if (category != FileCategory.DESIGN_RENDER) {
            return Set.of();
        }
        return new HashSet<>(jdbc.queryForList("""
                SELECT storage_key FROM design.design_artifact WHERE storage_key IN (:keys)
                UNION
                SELECT artifact_url FROM design.design_snapshot WHERE artifact_url IN (:keys)""", Map.of("keys", keys), String.class));
    }
}
