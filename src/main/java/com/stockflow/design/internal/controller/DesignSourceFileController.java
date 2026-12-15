package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.controller.dto.ArtifactDownloadResponse;
import com.stockflow.design.internal.controller.dto.DesignSourceFileResponse;
import com.stockflow.design.internal.service.DesignSourceFileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The source files a customer attaches to their design (task 4.3): the vector original of the artwork, uploaded into a
 * draft and downloaded by whoever reads the design. No delete: the table is append-only, as the images' is. Handlers
 * are public so the permission proxy advises them; the resource is declared once, on {@code DesignController}.
 */
@RestController
@RequestMapping("/api/v1/designs/{designId}/source-files")
@Tag(name = "Design source files", description = "Vector originals (AI, PDF, EPS, SVG, CDR) attached to a design")
class DesignSourceFileController {

    private final DesignSourceFileService sourceFiles;

    private final DesignReaders readers;

    DesignSourceFileController(DesignSourceFileService sourceFiles, DesignReaders readers) {
        this.sourceFiles = sourceFiles;
        this.readers = readers;
    }

    /** Spooled, scanned and stored like an image, and never deleted: it shares the images' hourly upload budget. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Attach a source file to a draft (multipart part 'file', optional 'assetId'); retry with the "
            + "same Idempotency-Key")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.UPDATE)
    @RateLimit(limit = 120, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-uploads")
    public ApiResponse<DesignSourceFileResponse> upload(@PathVariable UUID designId,
            @AuthenticatedUser CurrentUser user, @RequestPart("file") MultipartFile file,
            @RequestParam(name = "assetId", required = false) UUID assetId,
            @RequestHeader(name = "Idempotency-Key", required = false) String requestKey) {
        try (var content = file.getInputStream()) {
            var upload = new FileUpload(file.getOriginalFilename(), file.getContentType(), file.getSize(), content);
            return ApiResponse.ok(toResponse(sourceFiles.upload(designId, actor(user), upload, assetId, requestKey)));
        } catch (IOException ex) {
            throw new StorageException("Could not read the multipart upload", ex);
        }
    }

    @GetMapping
    @Operation(summary = "The design's source files, newest first")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ApiResponse<List<DesignSourceFileResponse>> list(@PathVariable UUID designId,
                                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(sourceFiles.list(designId, actor(user), readers.of(user))
                .stream().map(DesignSourceFileController::toResponse).toList());
    }

    /** A signed link that saves the file under its uploaded name: never cached, never logged, never inline. */
    @GetMapping("/{sourceFileId}/download-url")
    @Operation(summary = "A short-lived link that downloads the source file as an attachment")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ResponseEntity<ApiResponse<ArtifactDownloadResponse>> download(@PathVariable UUID designId,
            @PathVariable UUID sourceFileId, @AuthenticatedUser CurrentUser user) {
        var link = sourceFiles.download(designId, sourceFileId, actor(user), readers.of(user));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new ArtifactDownloadResponse(link.url(), link.expiresAt())));
    }

    private static DesignSourceFileResponse toResponse(DesignSourceFileService.SourceFileView view) {
        return new DesignSourceFileResponse(view.sourceFileId(), view.designId(), view.assetId(), view.format().name(),
                view.originalName(), view.contentType(), view.sizeBytes(), view.checksum(), view.storedAt());
    }

    private static UUID actor(CurrentUser user) {
        return user == null ? null : user.userId();
    }
}
