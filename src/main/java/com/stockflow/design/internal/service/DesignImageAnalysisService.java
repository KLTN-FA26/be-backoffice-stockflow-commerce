package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.domain.ImageAnalyser;
import com.stockflow.design.internal.domain.ImageAnalysis;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import com.stockflow.design.internal.entity.DesignAssetJpaEntity;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The server's own coarse reading of a design image (KE-HOACH §10.1 V5, task 2.5): loads the stored file of a
 * {@code design_asset} and measures it with {@link ImageAnalyser}, so its colours are counted from the file and not
 * from what a browser says of it ({@code LayoutInks}).
 *
 * <p>Deliberately not transactional: the asset row is read by the repository's own short transaction, and the file is
 * downloaded and analysed with no connection held - an analysis of a 50 MB image must not pin a database connection.
 * At most {@link ImageAnalyser#MAX_BYTES} bytes are read; a larger object is not buffered, it is
 * {@link UnsureReason#TOO_LARGE}.</p>
 *
 * <p>No access rule here: it is an internal step of the flows that already decided who may act on the design (the
 * submission that will raise the "Cần soát" flag). An asset not of that design is {@code NOT_FOUND}; a store that
 * cannot be read is a {@link StorageException}, an infrastructure fault rather than an odd image.</p>
 *
 * <p>Answers are kept per image in a small in-memory cache ({@value #CACHED} entries, least recently used out): a design
 * image is append-only - its row and its stored bytes never change - so the analysis of (asset id, checksum) is the
 * same for ever, and the studio's dry-run preflight, run again after every edit, does not download up to twelve images
 * of 50 MB each time. The asset's row is still read first on every call, so who may read which design's image is
 * decided as before; only the download and the measuring are skipped. Not the shared cache of {@code common}: that one
 * is transaction-aware and Redis-backed, and an analysis is neither part of a transaction nor worth a network trip.
 * The checksum is part of the key, so a row restored with other bytes would never be answered from another's
 * reading.</p>
 */
@Service
public class DesignImageAnalysisService {

    /** The images whose analysis is kept: a few studio sessions' worth, each entry a few hundred bytes. */
    static final int CACHED = 512;

    private final DesignAssetJpaRepository assets;
    private final FileStorage storage;
    private final Map<String, ImageAnalysis> analysed = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ImageAnalysis> eldest) {
                    return size() > CACHED;
                }
            });

    public DesignImageAnalysisService(DesignAssetJpaRepository assets, FileStorage storage) {
        this.assets = assets;
        this.storage = storage;
    }

    /** The analysis of one image of one design. */
    public ImageAnalysis analyse(UUID draftId, UUID assetId) {
        DesignAssetJpaEntity asset = assets.findByDraftIdAndId(draftId, assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        String key = assetId + ":" + asset.getChecksum();
        ImageAnalysis known = analysed.get(key);
        if (known != null) {
            return known;
        }
        ImageAnalysis measured = measure(asset);
        analysed.put(key, measured);
        return measured;
    }

    private ImageAnalysis measure(DesignAssetJpaEntity asset) {
        byte[] content;
        try (InputStream in = storage.download(asset.getStorageKey())) {
            content = in.readNBytes(ImageAnalyser.MAX_BYTES + 1);
        } catch (IOException ex) {
            throw new StorageException("Could not read the design image for analysis", ex);
        }
        if (content.length > ImageAnalyser.MAX_BYTES) {
            return ImageAnalysis.unsure(ImageAnalysis.Format.OTHER, UnsureReason.TOO_LARGE,
                    asset.getWidthPx(), asset.getHeightPx());
        }
        return ImageAnalyser.analyse(content);
    }
}
