package com.stockflow.design.internal.controller;

import com.stockflow.common.storage.DownloadLink;
import com.stockflow.design.internal.controller.dto.ArtifactDownloadResponse;
import com.stockflow.design.internal.controller.dto.DesignArtifactResponse;
import com.stockflow.design.internal.domain.DesignArtifact;
import org.springframework.stereotype.Component;

@Component
class DesignArtifactWebMapper {
    DesignArtifactResponse toResponse(DesignArtifact artifact) {
        return toResponse(artifact, null);
    }

    /** {@code outdated}: see {@link DesignArtifactResponse}; null when no review is about the file. */
    DesignArtifactResponse toResponse(DesignArtifact artifact, Boolean outdated) {
        var file = artifact.file();
        return new DesignArtifactResponse(artifact.id(), artifact.designId(), artifact.role(), file.originalName(),
                file.contentType(), file.sizeBytes(), file.storedAt(), artifact.checksum(), artifact.documentChecksum(),
                outdated);
    }

    ArtifactDownloadResponse toResponse(DownloadLink link) {
        return new ArtifactDownloadResponse(link.url(), link.expiresAt());
    }
}
