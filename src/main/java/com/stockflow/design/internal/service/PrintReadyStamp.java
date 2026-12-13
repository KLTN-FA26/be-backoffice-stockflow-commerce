package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintOption;
import java.awt.color.ColorSpace;
import java.awt.color.ICC_Profile;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.List;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentCatalog;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.color.PDOutputIntent;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.ResourceUtils;

/**
 * Stamps the design file a customer submitted (kltn-docs 12 §4.5; plan D3): each page is one print area, exactly
 * ({@link PrintFileGeometry}), so its TrimBox is the area, its BleedBox the area grown by the print method's bleed (the
 * area itself where the method has none; design-3d-print plan §10.0 N2), its CropBox the whole page, and it has no
 * ArtBox (PDF/X allows a page a TrimBox or an ArtBox, not both); the producer builds the press's file, die-line
 * included, from it (kltn-docs 01 §4.10, owner decision 2026-12-01). It also carries the PDF/X-4 identification -
 * {@code GTS_PDFXVersion} in the
 * document information and in the XMP metadata, and {@code Trapped} set to {@code False} - and the PDF/X output intent ({@code GTS_PDFX}) of {@link PrintOutputIntentProperties}, which
 * replaces any PDF/X output intent the file brought with it (PDF/X allows one).
 *
 * <p>The output intent is ISO Coated v2 (FOGRA39) by default, the profile bundled with the application and the one the
 * storefront embeds (FE request 2026-11-18 BE-3), until a printer names its own; the production instruction says which
 * intent is embedded. The content is never converted to the intent's colour space. Nothing here validates conformance
 * (there is no veraPDF in the build).</p>
 *
 * <p>Everything else the storefront wrote is kept: the XMP is its own with only the stamp's fields set again
 * ({@link PrintFileXmp}, BE-4), and the catalogue - the optional content groups of every element, the guide layer
 * off, a plastic cup's white underlay and its {@code White} separation - is saved as it was read (BE-5). No content
 * stream and no resource dictionary is touched: a page's Separation and DeviceN colour spaces, its spot inks and its
 * overprint reach the producer as the customer's file had them (task 4.1).</p>
 *
 * <p>The file is checked against the template first ({@link PrintFileGeometry}, as at submission): a file that does not
 * fit is refused rather than stamped with boxes that would cut it in the wrong place.</p>
 *
 * <p>Both files are on disk ({@link PrintFileCopy}): a print file runs to 50 MB, and neither it nor its stamped copy is
 * held in the heap.</p>
 */
@Component
class PrintReadyStamp {

    private static final COSName GTS_PDFX = COSName.getPDFName("GTS_PDFX");

    private final PrintOutputIntentProperties intent;
    /** The ICC profile's bytes, read and checked once: a profile that cannot be read stops startup, not an approval. */
    private final byte[] profile;

    PrintReadyStamp(PrintOutputIntentProperties intent) {
        this.intent = intent;
        this.profile = profileOf(intent);
    }

    private static byte[] profileOf(PrintOutputIntentProperties intent) {
        if (intent.interim()) {
            return ICC_Profile.getInstance(ColorSpace.CS_sRGB).getData();
        }
        try (InputStream in = resource(intent.profile()).getInputStream()) {
            byte[] bytes = in.readAllBytes();
            // getInstance refuses what is not an ICC profile, so a wrong file is found here rather than by the press.
            ICC_Profile.getInstance(bytes);
            return bytes;
        } catch (IOException | IllegalArgumentException ex) {
            throw new IllegalStateException("stockflow.design.print.output-intent.profile " + intent.profile()
                    + " is not a readable ICC profile", ex);
        }
    }

    /**
     * {@code location} as a Spring resource ({@code classpath:}, {@code file:}, a URL), or else as a path on disk. The
     * resource loader alone would read {@code /etc/stockflow/press.icc} as a classpath entry, and a plain path is what
     * an operator writes into {@code DESIGN_PRINT_ICC_PROFILE}.
     */
    static Resource resource(String location) {
        return ResourceUtils.isUrl(location) ? new DefaultResourceLoader().getResource(location)
                : new FileSystemResource(location);
    }

    /**
     * {@code pdf} stamped for {@code template} under the print method {@code rule}, written to {@code out};
     * {@code title} names it in its metadata.
     *
     * @throws BusinessException {@code DESIGN_PRINT_FILE_INVALID} when the file does not fit the template or cannot be
     *         read - PDFBox fails on a damaged file with runtime exceptions too, and with a stack overflow on a cyclic one
     * @return the pages the stamped file has: one per print area
     */
    int stamp(PrintFileCopy pdf, PrintConfig template, PrintOption rule, String title, PrintFileCopy out) {
        try (PDDocument document = pdf.open()) {
            String problem = PrintFileGeometry.problem(document, template, rule);
            if (problem != null) {
                throw invalid(problem);
            }
            List<PrintArtwork.Page> artwork = PrintArtwork.pages(template, rule);
            for (int i = 0; i < artwork.size(); i++) {
                PDPage page = document.getPage(i);
                // The trim is the print area (PrintFileGeometry); the bleed is the file's own BleedBox where the
                // method has one, checked above to reach exactly that far, else the trim. The whole page, margin and
                // guides included, is what a viewer shows.
                PDRectangle media = page.getMediaBox();
                PDRectangle trim = PrintFileGeometry.trimOf(page);
                boolean bleeds = artwork.get(i).bleedMm() > 0 && page.getCOSObject().containsKey(COSName.BLEED_BOX);
                PDRectangle bleed = bleeds ? page.getBleedBox() : trim;
                page.setCropBox(new PDRectangle(media.getLowerLeftX(), media.getLowerLeftY(), media.getWidth(),
                        media.getHeight()));
                page.setTrimBox(new PDRectangle(trim.getLowerLeftX(), trim.getLowerLeftY(), trim.getWidth(),
                        trim.getHeight()));
                page.setBleedBox(new PDRectangle(bleed.getLowerLeftX(), bleed.getLowerLeftY(), bleed.getWidth(),
                        bleed.getHeight()));
                page.getCOSObject().removeItem(COSName.ART_BOX);
            }
            Instant stampedAt = Instant.now();
            var info = document.getDocumentInformation();
            info.setTitle(title);
            info.setTrapped("False");
            info.setCustomMetadataValue("GTS_PDFXVersion", "PDF/X-4");
            // The same moment as xmp:ModifyDate: PDF/X wants the information dictionary to agree with the XMP.
            info.setModificationDate(GregorianCalendar.from(stampedAt.atZone(ZoneOffset.UTC)));
            PDMetadata metadata = new PDMetadata(document);
            metadata.importXMPMetadata(PrintFileXmp.stamped(document, title, stampedAt));
            document.getDocumentCatalog().setMetadata(metadata);
            embedOutputIntent(document);
            document.save(out.path().toFile());
            return document.getNumberOfPages();
        } catch (BusinessException refused) {
            throw refused;
        } catch (IOException | RuntimeException | StackOverflowError unreadable) {
            throw invalid("The print file is not a readable PDF");
        }
    }

    /** The configured PDF/X output intent, in place of any the file had; other standards' intents (PDF/A) stay. */
    private void embedOutputIntent(PDDocument document) throws IOException {
        PDOutputIntent outputIntent = new PDOutputIntent(document, new ByteArrayInputStream(profile));
        // PDFBox embeds the JDK's copy of the profile, which pads it to four bytes and rewrites its size - and so no
        // longer matches the profile ID (an MD5 over the header, size included) in ECI's file. The file as shipped
        // goes in instead, byte for byte the one the storefront embeds.
        try (OutputStream raw = outputIntent.getDestOutputIntent().createOutputStream(COSName.FLATE_DECODE)) {
            raw.write(profile);
        }
        outputIntent.getCOSObject().setItem(COSName.S, GTS_PDFX);
        outputIntent.setOutputConditionIdentifier(intent.outputConditionIdentifier());
        outputIntent.setInfo(intent.info());
        outputIntent.setRegistryName(intent.registryName());
        PDDocumentCatalog catalog = document.getDocumentCatalog();
        List<PDOutputIntent> intents = new ArrayList<>();
        for (PDOutputIntent existing : catalog.getOutputIntents()) {
            if (!GTS_PDFX.equals(existing.getCOSObject().getCOSName(COSName.S))) {
                intents.add(existing);
            }
        }
        intents.add(outputIntent);
        catalog.setOutputIntents(intents);
    }

    private static BusinessException invalid(String reason) {
        return new BusinessException(ErrorCode.DESIGN_PRINT_FILE_INVALID, reason);
    }
}
