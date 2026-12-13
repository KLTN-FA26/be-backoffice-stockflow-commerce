package com.stockflow.common.storage;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Task 4.3: a ZIP-shaped .cdr must hold a CorelDRAW drawing stream; a renamed plain ZIP is refused. */
class CorelDrawContainerPolicyTest {

    private static final String CDR = "application/vnd.corel-draw";

    @TempDir Path directory;

    private Path zip(String name, String... entries) throws IOException {
        Path file = directory.resolve(name);
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write(("data of " + entry).getBytes(StandardCharsets.US_ASCII));
                zip.closeEntry();
            }
        }
        return file;
    }

    private static void refused(Path file) {
        assertThatThrownBy(() -> CorelDrawContainerPolicy.check(CDR, file))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
                    assertThat(ex.messageKey()).isEqualTo("refusal.upload.contentMismatch");
                });
    }

    @Test
    void aZipWithTheDrawingStreamPasses() throws Exception {
        assertThatCode(() -> CorelDrawContainerPolicy.check(CDR,
                zip("x4.cdr", "META-INF/container.xml", "content/riffData.cdr"))).doesNotThrowAnyException();
        assertThatCode(() -> CorelDrawContainerPolicy.check(CDR,
                zip("x7.cdr", "content/root.dat", "content/data/page1.dat", "previews/thumbnail.png")))
                .doesNotThrowAnyException();
    }

    @Test
    void aPlainZipRenamedCdrIsRefused() throws Exception {
        refused(zip("photos.cdr", "holiday/1.jpg", "readme.txt"));
        // A name that only resembles the stream is not it.
        refused(zip("near.cdr", "content/riffData.cdr.txt", "Content/Root.dat"));
    }

    @Test
    void aBrokenArchiveIsRefused() throws Exception {
        Path broken = directory.resolve("broken.cdr");
        Files.write(broken, new byte[] {0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4, 5, 6, 7, 8});
        refused(broken);
    }

    @Test
    void aRiffDrawingAndOtherTypesAreNotOpened() throws Exception {
        Path riff = Files.write(directory.resolve("x3.cdr"),
                "RIFF\u0010\u0000\u0000\u0000CDRAvrsn".getBytes(StandardCharsets.ISO_8859_1));
        assertThatCode(() -> CorelDrawContainerPolicy.check(CDR, riff)).doesNotThrowAnyException();
        Path plainZip = zip("ok.zip", "a.txt");
        assertThatCode(() -> CorelDrawContainerPolicy.check("application/pdf", plainZip)).doesNotThrowAnyException();
    }
}
