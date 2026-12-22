package com.stockflow.customer.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.internal.controller.dto.CustomerContactResponse;
import com.stockflow.customer.internal.controller.dto.SaveCustomerContactRequest;
import com.stockflow.customer.internal.domain.CustomerContact;
import com.stockflow.customer.internal.service.CustomerContactService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * A customer company's contact people. Guarded by the customer record's own permissions - a contact is part of the
 * customer's record: {@code customer-customers:READ} to read, {@code :UPDATE} to change. The back office reads and
 * changes any customer's; a portal customer, who holds READ and UPDATE for its own record, reads its own list
 * ({@code /me/contacts}, or its own id) and changes none of it.
 */
@RestController
@RequestMapping("/api/v1/customers")
class CustomerContactController {

    private final CustomerContactService contacts;

    CustomerContactController(CustomerContactService contacts) {
        this.contacts = contacts;
    }

    @GetMapping("/{customerId}/contacts")
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.READ)
    public ApiResponse<List<CustomerContactResponse>> list(@PathVariable UUID customerId,
                                                           @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(contacts.list(customerId, user.userId(), ScopeGuards.isBackOffice(user)).stream()
                .map(CustomerContactController::toResponse).toList());
    }

    @GetMapping("/me/contacts")
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.READ)
    public ApiResponse<List<CustomerContactResponse>> mine(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(contacts.mine(user.userId()).stream()
                .map(CustomerContactController::toResponse).toList());
    }

    @PostMapping("/{customerId}/contacts")
    @ResponseStatus(HttpStatus.CREATED)
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.UPDATE)
    public ApiResponse<CustomerContactResponse> add(@PathVariable UUID customerId, @AuthenticatedUser CurrentUser user,
                                                    @Valid @RequestBody SaveCustomerContactRequest request) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponse(contacts.add(customerId, details(request))));
    }

    @PutMapping("/{customerId}/contacts/{contactId}")
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.UPDATE)
    public ApiResponse<CustomerContactResponse> update(@PathVariable UUID customerId, @PathVariable UUID contactId,
                                                       @AuthenticatedUser CurrentUser user,
                                                       @Valid @RequestBody SaveCustomerContactRequest request) {
        ScopeGuards.requireBackOffice(user);
        if (request.version() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "version is required to change a contact");
        }
        return ApiResponse.ok(toResponse(contacts.update(customerId, contactId, details(request), request.version())));
    }

    @PostMapping("/{customerId}/contacts/{contactId}/primary")
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.UPDATE)
    public ApiResponse<CustomerContactResponse> makePrimary(@PathVariable UUID customerId,
                                                            @PathVariable UUID contactId,
                                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(toResponse(contacts.makePrimary(customerId, contactId)));
    }

    @DeleteMapping("/{customerId}/contacts/{contactId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RequiresPermission(resource = CustomerResources.CUSTOMERS, action = Action.UPDATE)
    public void remove(@PathVariable UUID customerId, @PathVariable UUID contactId,
                       @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        contacts.remove(customerId, contactId);
    }

    private static CustomerContactService.ContactDetails details(SaveCustomerContactRequest request) {
        return new CustomerContactService.ContactDetails(request.fullName(), request.jobTitle(), request.phone(),
                request.email(), request.note(), request.primary());
    }

    private static CustomerContactResponse toResponse(CustomerContact contact) {
        return new CustomerContactResponse(contact.id(), contact.customerId(), contact.fullName(), contact.jobTitle(),
                contact.phone(), contact.email(), contact.note(), contact.primary(), contact.version());
    }
}
