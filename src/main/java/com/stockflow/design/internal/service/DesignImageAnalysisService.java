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
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The server's own coarse reading of a design image (KE-HOACH §10.1 V5, task 2.5): loads the stored file of a
 * {@code design_asset} and measures it with {@link ImageAnalyser}, so the studio's declared inks and tone can be
 * checked ({@code InkCheck}) rather than believed.
 *
 * <p>Deliberately not transactional: the asset row is read by the repository's own short transaction, and the file is
 * downloaded and analysed with no connection held - an analysis of a 50 MB image must not pin a database connection.
 * At most {@link ImageAnalyser#MAX_BYTES} bytes are read; a larger object is not buffered, it is
 * {@link UnsureReason#TOO_LARGE}.</p>
 *
 * <p>No access rule here: it is an internal step of the flows that already decided who may act on the design (the
 * submission that will raise the "Cần soát" flag). An asset not of that design is {@code NOT_FOUND}; a store that
 * cannot be read is a {@link StorageException}, an infrastructure fault rather than an odd image.</p>
 */
@Service
public class DesignImageAnalysisService {

    private final DesignAssetJpaRepository assets;
    private final FileStorage storage;

    public DesignImageAnalysisService(DesignAssetJpaRepository assets, FileStorage storage) {
        this.assets = assets;
        this.storage = storage;
    }

    /** The analysis of one image of one design. */
    public ImageAnalysis analyse(UUID draftId, UUID assetId) {
        DesignAssetJpaEntity asset = assets.findByDraftIdAndId(draftId, assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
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
