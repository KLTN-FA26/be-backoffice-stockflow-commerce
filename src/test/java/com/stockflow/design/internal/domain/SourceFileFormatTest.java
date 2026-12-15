package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A design's source file is recognised by its extension and its first bytes together (task 4.3). */
class SourceFileFormatTest {

    private static final byte[] PDF = ascii("%PDF-1.7\n%âãÏÓ\n1 0 obj");
    private static final byte[] POSTSCRIPT = ascii("%!PS-Adobe-3.0\n%%Creator: Adobe Illustrator(R) 8.0");
    private static final byte[] EPS = ascii("%!PS-Adobe-3.0 EPSF-3.0\n%%BoundingBox: 0 0 100 100");
    private static final byte[] DOS_EPS = {(byte) 0xC5, (byte) 0xD0, (byte) 0xD3, (byte) 0xC6, 30, 0, 0, 0};
    private static final byte[] CDR_RIFF = ascii("RIFF\u0010\u0000\u0000\u0000CDRAvrsn");
    private static final byte[] CDR_ZIP = {0x50, 0x4B, 0x03, 0x04, 0x14, 0, 0, 0};
    private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    @Test
    void eachFormatIsRecognisedAndGivenItsOwnType() {
        assertThat(SourceFileFormat.of("logo.pdf", PDF)).isEqualTo(SourceFileFormat.PDF);
        assertThat(SourceFileFormat.of("logo.eps", EPS)).isEqualTo(SourceFileFormat.EPS);
        assertThat(SourceFileFormat.of("logo.eps", DOS_EPS)).isEqualTo(SourceFileFormat.EPS);
        assertThat(SourceFileFormat.of("logo.cdr", CDR_RIFF)).isEqualTo(SourceFileFormat.CDR);
        assertThat(SourceFileFormat.of("logo.cdr", CDR_ZIP)).isEqualTo(SourceFileFormat.CDR);
        assertThat(SourceFileFormat.of("logo.svg", ascii("<svg xmlns=\"http://www.w3.org/2000/svg\"/>")))
                .isEqualTo(SourceFileFormat.SVG);

        assertThat(SourceFileFormat.AI.contentType()).isEqualTo("application/illustrator");
        assertThat(SourceFileFormat.PDF.contentType()).isEqualTo("application/pdf");
        assertThat(SourceFileFormat.EPS.contentType()).isEqualTo("application/postscript");
        assertThat(SourceFileFormat.SVG.contentType()).isEqualTo("image/svg+xml");
        assertThat(SourceFileFormat.CDR.contentType()).isEqualTo("application/vnd.corel-draw");
    }

    @Test
    void anIllustratorFileIsAPdfOrPostScriptInsideAndKeepsItsOwnFormat() {
        assertThat(SourceFileFormat.of("Logo Quán A.AI", PDF)).isEqualTo(SourceFileFormat.AI);
        assertThat(SourceFileFormat.of("logo.ai", POSTSCRIPT)).isEqualTo(SourceFileFormat.AI);
    }

    @Test
    void anSvgMayOpenWithADeclarationACommentAndAByteOrderMark() {
        String svg = "﻿\n<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- Generator: Adobe Illustrator 27 -->\n"
                + "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"x\">\n<svg version=\"1.1\" viewBox=\"0 0 10 10\">";
        assertThat(SourceFileFormat.of("logo.svg", svg.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(SourceFileFormat.SVG);
    }

    @Test
    void bytesOfAnotherKindAreRefusedNotRelabelled() {
        refusedAsMismatch("logo.svg", ascii("<!DOCTYPE html><html><body>x</body></html>"));
        refusedAsMismatch("logo.svg", ascii("<svgx/>"));
        refusedAsMismatch("logo.svg", PNG);
        refusedAsMismatch("logo.cdr", PDF);
        refusedAsMismatch("logo.cdr", ascii("RIFF\u0010\u0000\u0000\u0000WEBPVP8 "));
        refusedAsMismatch("logo.eps", POSTSCRIPT);
        refusedAsMismatch("logo.eps", PDF);
        refusedAsMismatch("logo.pdf", POSTSCRIPT);
        refusedAsMismatch("logo.ai", PNG);
        refusedAsMismatch("logo.pdf", new byte[0]);
    }

    @Test
    void anExtensionThatIsNotASourceFilesIsRefused() {
        for (String name : new String[] {"logo.docx", "logo.png", "logo", "logo.", ".ai.exe"}) {
            assertThatThrownBy(() -> SourceFileFormat.of(name, PDF))
                    .isInstanceOfSatisfying(BusinessException.class, refused -> {
                        assertThat(refused.errorCode()).isEqualTo(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
                        assertThat(refused.getMessage()).contains(".ai, .pdf, .eps, .svg or .cdr");
                    });
        }
    }

    private static void refusedAsMismatch(String name, byte[] head) {
        assertThatThrownBy(() -> SourceFileFormat.of(name, head))
                .isInstanceOfSatisfying(BusinessException.class, refused -> {
                    assertThat(refused.errorCode()).isEqualTo(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
                    assertThat(refused.getMessage()).contains("its contents are not");
                });
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }
}
