package com.stockflow.fulfillment.internal.service;

import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * The manifest of a vehicle as files (kltn-docs 09 §3 Output, BR-39; decisions XUAT-MANIFEST-WEB, XUAT-EXCEL): the PDF
 * ({@link ManifestDocument}) and the workbook ({@link ManifestWorkbook}), both drawn from {@link Dispatching#manifest} so
 * they say exactly what the manifest screen says, under the same checks: 404 {@code LOAD_NOT_FOUND}, the caller's
 * warehouses only ({@code OUT_OF_DATA_SCOPE}).
 */
@Service
public class ManifestFiles {

    /** A file and the name it is offered under (ASCII: "bien-ban-ban-giao-" and the load code). */
    public record File(String fileName, byte[] content) {
    }

    private final Dispatching dispatching;
    private final ManifestDocument document;
    private final ManifestWorkbook workbook;

    ManifestFiles(Dispatching dispatching, ManifestDocument document, ManifestWorkbook workbook) {
        this.dispatching = dispatching;
        this.document = document;
        this.workbook = workbook;
    }

    public File pdf(UUID loadId) {
        Dispatching.Manifest manifest = dispatching.manifest(loadId);
        return new File("bien-ban-ban-giao-%s.pdf".formatted(manifest.loadCode()), document.render(manifest));
    }

    public File xlsx(UUID loadId) {
        Dispatching.Manifest manifest = dispatching.manifest(loadId);
        return new File("bien-ban-ban-giao-%s.xlsx".formatted(manifest.loadCode()), workbook.write(manifest));
    }
}
