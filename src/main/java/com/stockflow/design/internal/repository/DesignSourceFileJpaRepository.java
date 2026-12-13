package com.stockflow.design.internal.repository;

import com.stockflow.design.internal.entity.DesignSourceFileJpaEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignSourceFileJpaEntity}: the source files attached to a design. */
public interface DesignSourceFileJpaRepository
        extends JpaRepository<DesignSourceFileJpaEntity, DesignSourceFileJpaEntity.Key> {

    /** A design's source files, newest first, as its images are listed. */
    List<DesignSourceFileJpaEntity> findByDraftIdOrderByCreatedAtDescIdDesc(UUID draftId);

    Optional<DesignSourceFileJpaEntity> findByDraftIdAndId(UUID draftId, UUID id);

    /** The file an upload with this key already made in this design: what a retry of it is answered with. */
    Optional<DesignSourceFileJpaEntity> findByDraftIdAndUploadKey(UUID draftId, String uploadKey);

    long countByDraftId(UUID draftId);

    /**
     * A revision or a clone gets its source's files as it gets its images ({@code DesignAssetJpaRepository.copyAssets},
     * which must run first: a file names its image in the same design) - same ids, same stored files, never removed.
     * The upload keys stay behind: they answer retries of uploads into the source.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO design.design_source_file (draft_id, id, asset_id, format, storage_key, original_name,
                                                   content_type, size_bytes, checksum, upload_key, created_at,
                                                   created_by)
            SELECT :target, f.id, f.asset_id, f.format, f.storage_key, f.original_name, f.content_type, f.size_bytes,
                   f.checksum, NULL, f.created_at, f.created_by
            FROM design.design_source_file f WHERE f.draft_id = :source""", nativeQuery = true)
    int copySourceFiles(@Param("source") UUID source, @Param("target") UUID target);
}
