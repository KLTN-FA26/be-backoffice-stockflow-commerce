package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.Outcome;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import com.stockflow.design.internal.domain.InkCheck.Cause;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A declaration against a measurement: only an under-declaration is suspect; what cannot be told is unsure. */
class InkCheckTest {

    private static ImageAnalysis measured(ImageTone tone, String... colours) {
        return new ImageAnalysis(Format.PNG, Outcome.ANALYSED, UnsureReason.NONE, 100, 100, colours.length,
                Arrays.asList(colours), tone, false, false);
    }

    @Test
    void aFlatImageDeclaredWithItsInksIsConsistent() {
        InkCheck check = InkCheck.judge(List.of("#D82C35", "#ffffff"), ImageTone.FLAT,
                measured(ImageTone.FLAT, "#FFFFFF", "#D82C35"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.CONSISTENT);
        assertThat(check.cause()).isEqualTo(Cause.MATCHES);
        assertThat(check.declaredInks()).isEqualTo(2);
        assertThat(check.measuredInks()).isEqualTo(2);
    }

    @Test
    void oneMeasuredInkMoreThanDeclaredIsWithinTolerance() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), ImageTone.FLAT,
                measured(ImageTone.FLAT, "#FFFFFF", "#D82C35"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.CONSISTENT);
    }

    @Test
    void fewerInksDeclaredBeyondToleranceIsSuspect() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), ImageTone.FLAT,
                measured(ImageTone.FLAT, "#FFFFFF", "#D82C35", "#1B2A6B"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.SUSPECT);
        assertThat(check.cause()).isEqualTo(Cause.FEWER_INKS_DECLARED);
    }

    @Test
    void repeatedNearAndMalformedDeclarationsDoNotInflateTheDeclaredCount() {
        InkCheck check = InkCheck.judge(Arrays.asList("#D82C35", "#d82c35", "#D92D36", "not-a-colour", null, ""),
                ImageTone.FLAT, measured(ImageTone.FLAT, "#FFFFFF", "#D82C35", "#1B2A6B"));

        assertThat(check.declaredInks()).isEqualTo(1);
        assertThat(check.verdict()).isEqualTo(InkVerdict.SUSPECT);
    }

    @Test
    void declaredFlatButMeasuredContinuousIsSuspect() {
        InkCheck check = InkCheck.judge(List.of("#D82C35", "#1B2A6B", "#FFFFFF"), ImageTone.FLAT,
                measured(ImageTone.CONTINUOUS, "#D82C35"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.SUSPECT);
        assertThat(check.cause()).isEqualTo(Cause.DECLARED_FLAT_MEASURED_CONTINUOUS);
    }

    @Test
    void declaredContinuousHidesNothing() {
        InkCheck check = InkCheck.judge(List.of(), ImageTone.CONTINUOUS,
                measured(ImageTone.FLAT, "#FFFFFF", "#D82C35", "#1B2A6B"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.CONSISTENT);
        assertThat(check.cause()).isEqualTo(Cause.DECLARED_CONTINUOUS);
    }

    @Test
    void anImageMeasuredAsNeitherIsUnsure() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), ImageTone.FLAT,
                measured(ImageTone.UNSURE, "#FFFFFF", "#D82C35", "#1B2A6B", "#000000"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.UNSURE);
        assertThat(check.cause()).isEqualTo(Cause.MEASURED_TONE_UNSURE);
    }

    @Test
    void aClientUnsureOfAContinuousImageIsUnsureNotSuspect() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), ImageTone.fromDeclared("unsure"),
                measured(ImageTone.CONTINUOUS, "#D82C35"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.UNSURE);
    }

    @Test
    void aClientUnsureOfAFlatImageIsStillCountChecked() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), null,
                measured(ImageTone.FLAT, "#FFFFFF", "#D82C35", "#1B2A6B"));

        assertThat(check.verdict()).isEqualTo(InkVerdict.SUSPECT);
        assertThat(check.cause()).isEqualTo(Cause.FEWER_INKS_DECLARED);
    }

    @Test
    void anImageNotMeasuredIsUnsure() {
        InkCheck check = InkCheck.judge(List.of("#D82C35"), ImageTone.FLAT,
                ImageAnalysis.unsure(Format.OTHER, UnsureReason.UNSUPPORTED_FORMAT));

        assertThat(check.verdict()).isEqualTo(InkVerdict.UNSURE);
        assertThat(check.cause()).isEqualTo(Cause.NOT_MEASURABLE);
        assertThat(check.measuredInks()).isZero();
    }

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
                List.of(), ImageTone.UNSURE, false, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ImageAnalysis(Format.PNG, Outcome.ANALYSED, UnsureReason.TOO_SMALL, 0, 0, 0,
                List.of(), ImageTone.FLAT, false, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ImageAnalysis(Format.PNG, Outcome.ANALYSED, UnsureReason.NONE, 0, 0, 1,
                List.of("#000000", "#FFFFFF"), ImageTone.FLAT, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageAnalysis.unsure(Format.PNG, UnsureReason.NONE))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
