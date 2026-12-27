package com.stockflow.design.internal.repository;

import com.stockflow.design.internal.entity.DesignLibrarySampleDrawingJpaEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/** The drawings the finished samples keep: added from a library item, read, never changed. */
public interface DesignLibrarySampleDrawingJpaRepository
        extends Repository<DesignLibrarySampleDrawingJpaEntity, String> {

    Optional<DesignLibrarySampleDrawingJpaEntity> findById(String key);

    /** A drawing without its outlines. */
    interface Frame {
        String getKey();

        double getWidth();

        double getHeight();

        int getColourCount();
    }

    @Query("""
            select d.key as key, d.width as width, d.height as height, d.colourCount as colourCount
              from DesignLibrarySampleDrawingJpaEntity d where d.key in :keys
            """)
    List<Frame> frames(@Param("keys") Collection<String> keys);

    /** Keeps what the item draws now; nothing happens when a sample keeps it already. */
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO design.design_library_sample_drawing (drawing_key, width, height, shapes, colour_count, created_at)
            SELECT i.drawing_key, i.width, i.height, i.shapes, i.colour_count, NOW()
              FROM design.design_library_item i WHERE i.id = :itemId
                ON CONFLICT (drawing_key) DO NOTHING
            """)
    void keepDrawingOf(@Param("itemId") UUID itemId);
}
