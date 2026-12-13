package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.domain.ImageAnalyser;
import com.stockflow.design.internal.domain.ImageAnalysis;
import com.stockflow.design.internal.domain.ImageTone;
import com.stockflow.design.internal.entity.DesignAssetJpaEntity;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The service loads the stored bytes of the design's own image, bounded, and hands them to the analyser. */
class DesignImageAnalysisServiceTest {

    private static final UUID DRAFT = UUID.fromString("0190f3a1-0000-7000-8000-0000000000d1");
    private static final UUID ASSET = UUID.fromString("0190f3a1-0000-7000-8000-0000000000a1");

    private final DesignAssetJpaRepository assets = mock(DesignAssetJpaRepository.class);
    private final FileStorage storage = mock(FileStorage.class);
    private final DesignImageAnalysisService service = new DesignImageAnalysisService(assets, storage);

    private void stored(String key) {
        when(assets.findByDraftIdAndId(DRAFT, ASSET)).thenReturn(Optional.of(new DesignAssetJpaEntity(DRAFT, ASSET,
                key, "logo.svg", "image/png", 100, "0".repeat(64), 640, 480, null, Instant.EPOCH, "u")));
    }

    @Test
    void analysesTheStoredFile() {
        stored("design-assets/logo");
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect fill=\"#f00\"/><rect fill=\"#00f\"/></svg>"
                .getBytes(StandardCharsets.UTF_8);
        when(storage.download("design-assets/logo")).thenReturn(new ByteArrayInputStream(svg));

        ImageAnalysis analysis = service.analyse(DRAFT, ASSET);

        assertThat(analysis.analysed()).isTrue();
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(2);
    }

    @Test
    void anImageIsDownloadedAndMeasuredOnceButItsRowIsReadEveryTime() {
        stored("design-assets/logo");
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect fill=\"#f00\"/></svg>"
                .getBytes(StandardCharsets.UTF_8);
        when(storage.download("design-assets/logo")).thenReturn(new ByteArrayInputStream(svg));

        ImageAnalysis first = service.analyse(DRAFT, ASSET);
        ImageAnalysis second = service.analyse(DRAFT, ASSET);

        assertThat(second).isSameAs(first);
        verify(storage, org.mockito.Mockito.times(1)).download("design-assets/logo");
        verify(assets, org.mockito.Mockito.times(2)).findByDraftIdAndId(DRAFT, ASSET);
        // Asked through another design, the row is not found: the cache never answers before the access check.
        when(assets.findByDraftIdAndId(UUID.randomUUID(), ASSET)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.analyse(UUID.randomUUID(), ASSET)).isInstanceOf(BusinessException.class);
    }

    @Test
    void anImageNotOfTheDesignIsNotFound() {
        when(assets.findByDraftIdAndId(DRAFT, ASSET)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.analyse(DRAFT, ASSET))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(storage, never()).download(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void anObjectLargerThanTheLimitIsNotBufferedWhole() {
        stored("design-assets/huge");
        long[] served = {0};
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                served[0]++;
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                served[0] += len;
                return len;
            }
        };
        when(storage.download("design-assets/huge")).thenReturn(endless);

        ImageAnalysis analysis = service.analyse(DRAFT, ASSET);

        assertThat(analysis.reason()).isEqualTo(ImageAnalysis.UnsureReason.TOO_LARGE);
        assertThat(analysis.widthPx()).isEqualTo(640);
        assertThat(served[0]).isLessThanOrEqualTo(ImageAnalyser.MAX_BYTES + 1L);
    }

    @Test
    void aStoreThatCannotBeReadIsAStorageFault() {
        stored("design-assets/broken");
        when(storage.download("design-assets/broken")).thenReturn(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        });

        assertThatThrownBy(() -> service.analyse(DRAFT, ASSET)).isInstanceOf(StorageException.class);
    }
}
