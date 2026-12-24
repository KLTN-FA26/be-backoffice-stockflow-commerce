package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.Outcome;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What an image reading may say, and how a tone the studio wrote is read. */
class ImageAnalysisTest {

    @Test
    void aDeclaredToneIsReadLeniently() {
        assertThat(ImageTone.fromDeclared(" Flat ")).isEqualTo(ImageTone.FLAT);
        assertThat(ImageTone.fromDeclared("CONTINUOUS")).isEqualTo(ImageTone.CONTINUOUS);
        assertThat(ImageTone.fromDeclared("photo")).isEqualTo(ImageTone.UNSURE);
        assertThat(ImageTone.fromDeclared(null)).isEqualTo(ImageTone.UNSURE);
    }

    @Test
    void anAnalysisKeepsItsOwnInvariants() {
        assertThatThrownBy(() -> new ImageAnalysis(Format.PNG, Outcome.UNSURE, UnsureReason.TOO_SMALL, 0, 0, 2,
                List.of(), ImageTone.UNSURE, false, false, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ImageAnalysis(Format.PNG, Outcome.ANALYSED, UnsureReason.TOO_SMALL, 0, 0, 0,
                List.of(), ImageTone.FLAT, false, false, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ImageAnalysis(Format.PNG, Outcome.ANALYSED, UnsureReason.NONE, 0, 0, 1,
                List.of("#000000", "#FFFFFF"), ImageTone.FLAT, false, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageAnalysis.unsure(Format.PNG, UnsureReason.NONE))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
