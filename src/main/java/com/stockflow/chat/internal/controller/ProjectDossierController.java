package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.service.ProjectDossierService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * A design project's dossier beside its conversation (design §7.4), on both sides of the chat. It is a reading of the
 * project's documents with where each card is, so it is guarded as reading conversations: the customer their own
 * project's (scope OWN, the project resolved against the sign-in), the staff a project of a customer whose
 * conversations they may read (16 BR-16, checked in {@link ProjectDossierService}).
 */
@RestController
@RequestMapping("/api/v1/chat")
@Tag(name = "Sales chat - project dossier")
class ProjectDossierController {

    private final ProjectDossierService dossiers;

    ProjectDossierController(ProjectDossierService dossiers) {
        this.dossiers = dossiers;
    }

    @GetMapping("/me/projects/{projectId}/dossier")
    @Operation(summary = "The customer's own project: its quote requests, the quotes and contracts they were sent, its "
            + "orders and their amendments, each with where its chat card is. 404 CHAT_CONTEXT_NOT_FOUND for a project "
            + "not theirs")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<ProjectDossierService.Dossier> mine(@PathVariable UUID projectId,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(dossiers.forCustomer(user, projectId));
    }

    @GetMapping("/projects/{projectId}/dossier")
    @Operation(summary = "A project's dossier for the staff, drafts included. 404 CHAT_CONTEXT_NOT_FOUND for a project "
            + "of a customer the caller may not read (BR-16)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<ProjectDossierService.Dossier> staff(@PathVariable UUID projectId,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(dossiers.forStaff(user, projectId));
    }
}
