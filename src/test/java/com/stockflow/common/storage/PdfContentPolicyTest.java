package com.stockflow.common.storage;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDJavascriptNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionLaunch;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

/** PDFs that can do something when opened are refused; ordinary ones pass. */
class PdfContentPolicyTest {

    @TempDir Path directory;

    private Path pdf(String name, Consumer<PDDocument> change) throws Exception {
        Path file = directory.resolve(name);
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(PDRectangle.A4));
            change.accept(document);
            document.save(file.toFile());
        }
        return file;
    }

    private static void refused(FileCategory category, Path file, String reason) {
        assertThatThrownBy(() -> PdfContentPolicy.check(category, "application/pdf", file))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(ex.getMessage()).contains(reason);
                    assertThat(ex.messageKey()).as("a key the handler translates").startsWith("refusal.pdf.");
                });
    }

    @Test
    void anOrdinaryPdfPassesAndOtherTypesAreNotOpened() throws Exception {
        Path plain = pdf("plain.pdf", document -> { });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DESIGN_RENDER, "application/pdf", plain))
                .doesNotThrowAnyException();
        Path notAPdf = Files.writeString(directory.resolve("x.png"), "not parsed");
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DESIGN_RENDER, "image/png", notAPdf))
                .doesNotThrowAnyException();
    }

    @Test
    void javaScriptAnywhereIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("open.pdf", document -> document.getDocumentCatalog()
                .setOpenAction(new PDActionJavaScript("app.alert('x')"))), "JavaScript");
        refused(FileCategory.DOCUMENT, pdf("named.pdf", document -> {
            var scripts = new PDJavascriptNameTreeNode();
            scripts.setNames(Map.of("init", new PDActionJavaScript("app.alert('x')")));
            var names = new PDDocumentNameDictionary(document.getDocumentCatalog());
            names.setJavascript(scripts);
            document.getDocumentCatalog().setNames(names);
        }), "JavaScript");
        refused(FileCategory.DESIGN_RENDER, pdf("link.pdf", document -> {
            var link = new PDAnnotationLink();
            link.setRectangle(new PDRectangle(10, 10, 50, 50));
            link.setAction(new PDActionJavaScript("app.launchURL('http://evil')"));
            try {
                document.getPage(0).getAnnotations().add(link);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
        }), "JavaScript");
    }

    @Test
    void javaScriptChainedAfterAnInnocentActionIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("chained.pdf", document -> {
            var go = new org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo();
            var destination = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination();
            destination.setPage(document.getPage(0));
            go.setDestination(destination);
            var script = new PDActionJavaScript("app.alert('chained')");
            go.setNext(java.util.List.of(script));
            document.getDocumentCatalog().setOpenAction(go);
        }), "JavaScript");
    }

    @Test
    void aSelfReferencingChainIsReadNotLoopedOver() throws Exception {
        Path loop = pdf("loop.pdf", document -> {
            var go = new org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo();
            var destination = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination();
            destination.setPage(document.getPage(0));
            go.setDestination(destination);
            go.getCOSObject().setItem(org.apache.pdfbox.cos.COSName.getPDFName("Next"), go.getCOSObject());
            document.getDocumentCatalog().setOpenAction(go);
        });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", loop))
                .doesNotThrowAnyException();
    }

    @Test
    void aFormFieldsCalculateScriptIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("field.pdf", document -> {
            var form = new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(document);
            document.getDocumentCatalog().setAcroForm(form);
            var field = new org.apache.pdfbox.pdmodel.interactive.form.PDTextField(form);
            field.setPartialName("total");
            var triggers = new org.apache.pdfbox.cos.COSDictionary();
            triggers.setItem(org.apache.pdfbox.cos.COSName.getPDFName("C"),
                    new PDActionJavaScript("event.value = 1").getCOSObject());
            field.getCOSObject().setItem(org.apache.pdfbox.cos.COSName.AA, triggers);
            form.getFields().add(field);
        }), "JavaScript");
    }

    @Test
    void aFileAttachmentAnnotationIsRefusedInAPrintFile() throws Exception {
        Path attachment = pdf("annotation.pdf", document -> {
            var annotation = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFileAttachment();
            annotation.setRectangle(new PDRectangle(10, 10, 20, 20));
            try {
                document.getPage(0).getAnnotations().add(annotation);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        refused(FileCategory.DESIGN_RENDER, attachment, "attached files");
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", attachment))
                .doesNotThrowAnyException();
    }

    @Test
    void aLaunchActionIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("launch.pdf", document -> {
            var launch = new PDActionLaunch();
            launch.setFile(new org.apache.pdfbox.pdmodel.common.filespecification.PDSimpleFileSpecification(
                    new org.apache.pdfbox.cos.COSString("cmd.exe")));
            document.getDocumentCatalog().setOpenAction(launch);
        }), "launches");
    }

    @Test
    void anAttachedFileIsRefusedInAPrintFileButNotInAnInvoice() throws Exception {
        Path attached = pdf("attached.pdf", document -> {
            try {
                var spec = new PDComplexFileSpecification();
                spec.setFile("einvoice.xml");
                spec.setEmbeddedFile(new PDEmbeddedFile(document, new ByteArrayInputStream("<hd/>".getBytes())));
                var files = new PDEmbeddedFilesNameTreeNode();
                files.setNames(Map.of("einvoice.xml", spec));
                var names = new PDDocumentNameDictionary(document.getDocumentCatalog());
                names.setEmbeddedFiles(files);
                document.getDocumentCatalog().setNames(names);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        refused(FileCategory.DESIGN_RENDER, attached, "attached files");
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", attached))
                .doesNotThrowAnyException();
    }

    @Test
    void encryptionIsRefusedInAPrintFileAndAPasswordEverywhere() throws Exception {
        Path permissionsOnly = pdf("protected.pdf", document -> protect(document, ""));
        refused(FileCategory.DESIGN_RENDER, permissionsOnly, "encrypted");
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", permissionsOnly))
                .doesNotThrowAnyException();
        refused(FileCategory.DOCUMENT, pdf("locked.pdf", document -> protect(document, "secret")), "password");
    }

    @Test
    void anUnreadablePdfIsRefused() throws Exception {
        Path broken = Files.write(directory.resolve("broken.pdf"), "%PDF-1.7\nnot really".getBytes());
        refused(FileCategory.DOCUMENT, broken, "cannot be read");
    }

    /** An action dictionary of type {@code type}, as a hostile file writes it, without PDFBox's typed wrappers. */
    private static org.apache.pdfbox.cos.COSDictionary action(String type) {
        var action = new org.apache.pdfbox.cos.COSDictionary();
        action.setItem(org.apache.pdfbox.cos.COSName.TYPE, org.apache.pdfbox.cos.COSName.getPDFName("Action"));
        action.setItem(org.apache.pdfbox.cos.COSName.S, org.apache.pdfbox.cos.COSName.getPDFName(type));
        return action;
    }

    private static void onPageOpen(PDDocument document, org.apache.pdfbox.cos.COSDictionary action) {
        var triggers = new org.apache.pdfbox.cos.COSDictionary();
        triggers.setItem(org.apache.pdfbox.cos.COSName.getPDFName("O"), action);
        document.getPage(0).getCOSObject().setItem(org.apache.pdfbox.cos.COSName.AA, triggers);
    }

    @Test
    void anActionThatOpensSendsOrLoadsSomethingIsRefused() throws Exception {
        // Naming a file is refused whatever the action's type.
        for (String type : java.util.List.of("GoToE", "GoToR", "SubmitForm")) {
            refused(FileCategory.DOCUMENT, pdf(type + ".pdf", document -> {
                var action = action(type);
                action.setString(org.apache.pdfbox.cos.COSName.F, "\\\\attacker\\share\\x.pdf");
                onPageOpen(document, action);
            }), "opens another file");
        }
        // Without one, by type: everything that is not navigation.
        for (String type : java.util.List.of("GoToR", "SubmitForm", "ImportData", "Rendition")) {
            refused(FileCategory.DOCUMENT, pdf(type + "-bare.pdf", document -> onPageOpen(document, action(type))),
                    "a " + type + " action");
        }
        // A name the file made up is refused, and not repeated back as it was written.
        refused(FileCategory.DOCUMENT, pdf("made-up.pdf", document -> onPageOpen(document, action("Made-Up<b>"))),
                "an unknown action");
    }

    @Test
    void aChainLongerThanAnyDocumentBuildsIsRefusedNotCutShort() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("deep.pdf", document -> {
            var head = action("GoTo");
            var tail = head;
            for (int i = 0; i < 70; i++) {
                var next = action("GoTo");
                tail.setItem(org.apache.pdfbox.cos.COSName.getPDFName("Next"), next);
                tail = next;
            }
            tail.setItem(org.apache.pdfbox.cos.COSName.getPDFName("Next"), new PDActionJavaScript("app.alert(1)")
                    .getCOSObject());
            document.getDocumentCatalog().getCOSObject().setItem(org.apache.pdfbox.cos.COSName.getPDFName("OpenAction"),
                    head);
        }), "chains more actions");
    }

    @Test
    void aBookmarksScriptIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("outline.pdf", document -> {
            var outline = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline();
            var first = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem();
            first.setTitle("Trang 1");
            var second = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem();
            second.setTitle("Mục lục");
            second.setAction(new PDActionJavaScript("app.alert('bookmark')"));
            outline.addLast(first);
            first.addLast(second);
            document.getDocumentCatalog().setDocumentOutline(outline);
        }), "JavaScript");
    }

    @Test
    void aClickedWebLinkPassesButOneThatOpensByItselfIsRefused() throws Exception {
        Path clicked = pdf("link-uri.pdf", document -> {
            var link = new PDAnnotationLink();
            link.setRectangle(new PDRectangle(10, 10, 50, 50));
            var uri = new org.apache.pdfbox.pdmodel.interactive.action.PDActionURI();
            uri.setURI("https://hoadondientu.gdt.gov.vn");
            link.setAction(uri);
            try {
                document.getPage(0).getAnnotations().add(link);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", clicked))
                .doesNotThrowAnyException();
        refused(FileCategory.DOCUMENT, pdf("open-uri.pdf", document -> {
            var uri = new org.apache.pdfbox.pdmodel.interactive.action.PDActionURI();
            uri.setURI("https://tracker.example/opened");
            document.getDocumentCatalog().setOpenAction(uri);
        }), "URI action");
    }

    @Test
    void anAllowedActionThatNamesAFileOrAMenuItemIsRefused() throws Exception {
        refused(FileCategory.DOCUMENT, pdf("thread.pdf", document -> {
            var thread = action("Thread");
            thread.setString(org.apache.pdfbox.cos.COSName.F, "\\\\attacker\\share\\x.pdf");
            thread.setInt(org.apache.pdfbox.cos.COSName.D, 0);
            document.getDocumentCatalog().getCOSObject().setItem(org.apache.pdfbox.cos.COSName.getPDFName("OpenAction"),
                    thread);
        }), "opens another file");
        refused(FileCategory.DOCUMENT, pdf("print.pdf", document -> {
            var print = action("Named");
            print.setName(org.apache.pdfbox.cos.COSName.N, "Print");
            onPageOpen(document, print);
        }), "Named action");
        refused(FileCategory.DOCUMENT, pdf("file-link.pdf", document -> {
            var link = new PDAnnotationLink();
            link.setRectangle(new PDRectangle(10, 10, 50, 50));
            var uri = new org.apache.pdfbox.pdmodel.interactive.action.PDActionURI();
            uri.setURI("file://attacker/share/x.pdf");
            link.setAction(uri);
            try {
                document.getPage(0).getAnnotations().add(link);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
        }), "URI action");
    }

    @Test
    void pageTurnsFormResetsAndAButtonsMouseUpLinkPass() throws Exception {
        Path ordinary = pdf("ordinary.pdf", document -> {
            var next = action("Named");
            next.setName(org.apache.pdfbox.cos.COSName.N, "NextPage");
            next.setItem(org.apache.pdfbox.cos.COSName.getPDFName("Next"), action("ResetForm"));
            var link = new PDAnnotationLink();
            link.setRectangle(new PDRectangle(10, 10, 50, 50));
            link.setAction(new org.apache.pdfbox.pdmodel.interactive.action.PDActionURI());
            ((org.apache.pdfbox.pdmodel.interactive.action.PDActionURI) link.getAction()).setURI("https://example.vn/tra-cuu");
            var mouseUp = new org.apache.pdfbox.cos.COSDictionary();
            var lookup = action("URI");
            lookup.setString(org.apache.pdfbox.cos.COSName.getPDFName("URI"), "https://hoadondientu.gdt.gov.vn");
            mouseUp.setItem(org.apache.pdfbox.cos.COSName.getPDFName("U"), lookup);
            link.getCOSObject().setItem(org.apache.pdfbox.cos.COSName.AA, mouseUp);
            try {
                document.getPage(0).getAnnotations().add(link);
            } catch (java.io.IOException ex) {
                throw new RuntimeException(ex);
            }
            document.getDocumentCatalog().getCOSObject().setItem(org.apache.pdfbox.cos.COSName.getPDFName("OpenAction"),
                    next);
        });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", ordinary))
                .doesNotThrowAnyException();
    }

    @Test
    void anAnnotationWithoutASubtypeIsReadNotAServerFault() throws Exception {
        Path odd = pdf("no-subtype.pdf", document -> {
            var annotation = new org.apache.pdfbox.cos.COSDictionary();
            var box = new org.apache.pdfbox.cos.COSArray();
            for (int corner : new int[] {0, 0, 1, 1}) {
                box.add(org.apache.pdfbox.cos.COSInteger.get(corner));
            }
            annotation.setItem(org.apache.pdfbox.cos.COSName.RECT, box);
            var annotations = new org.apache.pdfbox.cos.COSArray();
            annotations.add(annotation);
            document.getPage(0).getCOSObject().setItem(org.apache.pdfbox.cos.COSName.ANNOTS, annotations);
        });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DOCUMENT, "application/pdf", odd))
                .doesNotThrowAnyException();
    }

    @Test
    void anIllustratorFileThatIsAPdfIsCheckedAsAPdf() throws Exception {
        // Task 4.3: stored under its own type, an .ai whose bytes are a PDF meets the same checks as a .pdf.
        Path scripted = pdf("art.ai", document -> document.getDocumentCatalog()
                .setOpenAction(new PDActionJavaScript("app.alert('x')")));
        assertThatThrownBy(() -> PdfContentPolicy.check(FileCategory.DESIGN_SOURCE, "application/illustrator",
                scripted)).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getMessage()).contains("JavaScript"));
        Path launching = pdf("launch.ai", document -> {
            var launch = new PDActionLaunch();
            launch.setFile(new org.apache.pdfbox.pdmodel.common.filespecification.PDSimpleFileSpecification(
                    new org.apache.pdfbox.cos.COSString("cmd.exe")));
            document.getDocumentCatalog().setOpenAction(launch);
        });
        assertThatThrownBy(() -> PdfContentPolicy.check(FileCategory.DESIGN_SOURCE, "application/illustrator",
                launching)).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getMessage()).contains("launches"));
        Path plain = pdf("plain.ai", document -> { });
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DESIGN_SOURCE, "application/illustrator", plain))
                .doesNotThrowAnyException();
    }

    @Test
    void aPostScriptIllustratorFileIsNotOpenedAsAPdf() throws Exception {
        Path postscript = Files.writeString(directory.resolve("old.ai"), "%!PS-Adobe-3.0\n%%Creator: Adobe Illustrator 10\n");
        assertThatCode(() -> PdfContentPolicy.check(FileCategory.DESIGN_SOURCE, "application/illustrator",
                postscript)).doesNotThrowAnyException();
    }

    private static void protect(PDDocument document, String userPassword) {
        try {
            var policy = new StandardProtectionPolicy("owner-secret", userPassword, new AccessPermission());
            policy.setEncryptionKeyLength(128);
            document.protect(policy);
        } catch (java.io.IOException ex) {
            throw new RuntimeException(ex);
        }
    }
}
