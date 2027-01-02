package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.PermissionDeniedException;
import com.stockflow.common.security.StockflowJwtAuthenticationConverter;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ResolvedAuthorization;
import com.stockflow.common.security.Role;
import com.stockflow.common.security.RoleAuthorizationLookup;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The security decision table, built from the code that enforces it rather than from a list that can go stale.
 *
 * <p>Every request handler is found through {@code RequestMappingHandlerMapping}; the guard on it is read from its
 * real {@code @RequiresPermission} / {@code @PreAuthorize}; the permissions of every role are read from the seeded
 * role matrix. Three questions are asked of that table:</p>
 * <ol>
 *   <li><b>Does every guard refuse a role that lacks the permission?</b> ({@link #everyGuardRefusesEveryRoleThatLacksIt})
 *       The handler is invoked through its Spring proxy with the role's real authorities, so a request body that
 *       would fail validation (400) cannot hide a missing guard.</li>
 *   <li><b>Can a CUSTOMER reach another customer's data?</b> ({@link #aCustomerCannotReachAnotherCustomersData})
 *       The CUSTOMER role holds a handful of staff-looking permissions (orders, designs, customers, installments) and
 *       its data scope is ALL, so the permission aspect filters nothing: each handler must do its own owner check.
 *       Every such handler is called with a CUSTOMER token and the ids of a <em>different</em> customer's real rows and
 *       must answer 403 or 404 - or be on {@link #OWN_DATA_ONLY} with a reason, in which case its answer must not
 *       contain the other customer's ids.</li>
 *   <li><b>Is every handler without a guard declared?</b> ({@link #everyUnguardedHandlerIsDeclared})</li>
 * </ol>
 *
 * <p><b>Adding an endpoint:</b> if the CUSTOMER role holds its permission and it is not a leak, the first test fails
 * until you either add an owner check or add the handler to {@link #OWN_DATA_ONLY} with a one-line reason. If it has
 * no guard at all, add it to {@link #UNGUARDED}. Reviewers: those two maps are the decision.</p>
 */
@SecuredIntegrationTest
class PermissionMatrixTest {

    /**
     * Handlers a CUSTOMER may call and get a 2xx from, because they answer only about the caller. The test still
     * checks that the answer contains none of another customer's ids.
     */
    private static final Map<String, String> OWN_DATA_ONLY = Map.ofEntries(
            Map.entry("GET /api/v1/installments/me/bank-transactions", "Customer comes from the token; SQL restricts both transfers and named installments to that customer"),
            // P8 (15 §5.6): the caller's own customer credits, the customer resolved from the token, no id taken.
            Map.entry("GET /api/v1/customer-credits/me", "the caller's own customer credits (the customer resolved from "
                    + "the token; no id taken from the request)"),
            Map.entry("GET /api/v1/customer-credits/me/summary", "what is left of the caller's own customer credits "
                    + "(the customer resolved from the token; no id taken from the request)"),
            Map.entry("GET /api/v1/geo/address-suggestions", "kltn-docs 18 BR-13: Goong's suggestions for the text the "
                    + "caller typed - no customer data, no id taken from the request"),
            Map.entry("GET /api/v1/geo/address-suggestions/place", "18 BR-13: the address and point of a Goong place "
                    + "the caller picked - no customer data, no id of ours taken from the request"),
            Map.entry("GET /api/v1/customers/me", "the caller's own profile (resolved from the token, no id taken from the request)"),
            Map.entry("PUT /api/v1/customers/me", "edits the caller's own profile (resolved from the token)"),
            Map.entry("GET /api/v1/customers/me/contacts", "the caller's own company's contact people (customer "
                    + "resolved from the token, no id taken from the request)"),
            Map.entry("GET /api/v1/customers/me/addresses", "the caller's own addresses (customer resolved from the "
                    + "token, no id taken from the request)"),
            Map.entry("GET /api/v1/customers/me/legal-profile", "R5-10: the caller's own legal profile, read-only (the "
                    + "customer resolved from the token; no id is taken from the request)"),
            Map.entry("GET /api/v1/customers/me/sales-owner", "sales-owner plan 10.5: the caller's own salesperson, a "
                    + "name only (the customer resolved from the token; no id is taken from the request)"),
            Map.entry("GET /api/v1/customers/me/sales-options", "sales-owner plan 10.5 / D11: the names of the active "
                    + "salespeople the caller may ask for, its own owner left out (no customer data, no id taken)"),
            Map.entry("POST /api/v1/customers/me/sales-owner-change-requests", "sales-owner plan 10.5: a request for "
                    + "the caller's own customer, resolved from the token; the body names no customer"),
            Map.entry("GET /api/v1/customers/me/sales-owner-change-requests", "sales-owner plan 10.5: the caller's own "
                    + "customer's requests, selected by the customer profile of the token"),
            Map.entry("GET /api/v1/designs", "list filtered to designs the caller owns (owner predicate in the query)"),
            Map.entry("POST /api/v1/designs/mine", "starts a design for the caller's own customer (resolved from the "
                    + "token; no customer id is taken from the request)"),
            Map.entry("GET /api/v1/design-projects", "list filtered to projects the caller owns (owner predicate in the "
                    + "query)"),
            Map.entry("POST /api/v1/design-projects", "starts a project for the caller's own customer (resolved from "
                    + "the token; no customer id is taken from the request)"),
            Map.entry("GET /api/v1/design-fonts", "the fonts the design studio offers (BE-18): a fixed system list, no "
                    + "customer's data at all"),
            Map.entry("GET /api/v1/design-library-items/studio", "the backgrounds and elements the design studio offers "
                    + "(kltn-docs 12 §4.13): the same for everybody, no customer's data at all"),
            Map.entry("GET /api/v1/design-library-texts/studio", "the text templates the design studio offers "
                    + "(kltn-docs 12 §4.13): the same for everybody, no customer's data at all"),
            Map.entry("GET /api/v1/design-library-samples/studio", "the finished samples the design studio offers "
                    + "customers; the same guard as the designs they are laid on"),
            Map.entry("GET /api/v1/design-library-samples/studio/drawings/{key}", "the outlines of one of their "
                    + "drawings; no person and no file in it"),
            Map.entry("GET /api/v1/orders/me", "the caller's own orders, selected by the customer profile of the token"),
            Map.entry("GET /api/v1/orders/me/contracts", "visible contracts of the customer profile resolved from the token"),
            Map.entry("GET /api/v1/returns/me", "the caller's own returns, selected by the customer profile of the token"),
            Map.entry("GET /api/v1/orders/credit-position/me", "the caller's own credit, selected by the customer profile of "
                    + "the token (4B-10: replaces GET /orders/payment-terms)"),
            Map.entry("GET /api/v1/installments/me/debt-reconciliation", "the record reconciling the caller's own debt, "
                    + "drawn from the books of the customer profile of the token; it takes a period, no customer id"),
            Map.entry("GET /api/v1/installments/me", "the caller's own installments, selected by the customer profile of the "
                    + "token (4B-6)"),
            Map.entry("GET /api/v1/einvoices/me", "the e-invoices issued to the caller's own customer, selected by the "
                    + "customer profile of the token (WF-05 E5)"),
            Map.entry("GET /api/v1/customer/production-samples", "the caller's own print samples waiting for them, "
                    + "selected by the customer profile of the token (4A-4)"),
            Map.entry("GET /api/v1/customer/production-samples/rounds", "every print sample round of the caller's own "
                    + "production orders, selected by the customer profile of the token (D137)"),
            Map.entry("GET /api/v1/notifications/me", "the caller's own inbox: every query is recipient_id = the token's subject"),
            Map.entry("GET /api/v1/notifications/me/unread-count", "the caller's own unread count (recipient_id = the token's subject)"),
            Map.entry("POST /api/v1/notifications/me/read-all", "marks only the caller's own inbox read (recipient_id = the token's subject)"),
            Map.entry("GET /api/v1/quotes", "portal list: the caller's own customer's quotes, sent ones only (SCRUM-448)"),
            Map.entry("GET /api/v1/quotes/status-counts",
                    "counts of that same list: the caller's own customer's quotes, whatever customerId is sent"),
            Map.entry("GET /api/v1/catalog/products/availability",
                    "stock indicator of the caller's own ACTIVE customer's own SKUs, the customer taken from the token "
                            + "(SCRUM-429, 5-3)"),
            Map.entry("GET /api/v1/chat/me/conversations", "the caller's own conversations (F-13), selected by the "
                    + "customer profile of the token; a document filter only narrows them"),
            Map.entry("GET /api/v1/chat/me/conversations/unread-count", "the caller's own chat badge (F-13): counts "
                    + "over the conversations of the token's customer profile, read by the token's subject"),
            Map.entry("POST /api/v1/chat/socket-tickets", "a socket ticket for the caller's own token (BE-12): it "
                    + "carries that token's claims and nothing taken from the request"),
            Map.entry("POST /api/v1/credit-requests", "QĐ-A: a credit request for the caller's own customer, resolved "
                    + "from the token; a customerId in the body is ignored for a portal account"),
            Map.entry("GET /api/v1/credit-requests/mine", "QĐ-A: the caller's own credit requests, selected by the "
                    + "customer profile of the token"));

    /**
     * Handlers with neither {@code @RequiresPermission} nor {@code @PreAuthorize}. They are open to anyone signed in
     * (or to anyone at all where the filter chain says permitAll); none of them takes another user's id.
     */
    private static final Map<String, String> UNGUARDED = Map.ofEntries(
            Map.entry("POST /api/v1/identity/auth/login", "public: this is what mints a token"),
            Map.entry("POST /api/v1/customers/portal-activation",
                    "public: a Sales-invited contact sets a password; the one-time token is the authorisation (permitAll for POST, SCRUM-450)"),
            Map.entry("POST /api/v1/customers/password-reset-requests",
                    "public: a customer who forgot the password asks for a reset link; answers alike for every address (permitAll for POST)"),
            Map.entry("POST /api/v1/customers/password-reset",
                    "public: the one-time reset link is the authorisation (permitAll for POST)"),
            Map.entry("GET /oauth2/jwks", "public: the signing keys the resource server validates tokens with (permitAll)"),
            Map.entry("POST /api/v1/notifications/webhooks/resend",
                    "public: Resend's delivery reports; the Svix signature is the authorisation (permitAll for POST, SCRUM-352)"),
            Map.entry("POST /api/v1/bank-transactions/webhooks/{provider}",
                    "public: the bank feed's webhook (SePay); its HMAC signature or API key is the authorisation (permitAll for POST, credit plan part C)"),
            Map.entry("GET /api/v1/public/products/{productId}/gallery", "public: published product images (permitAll)"),
            Map.entry("GET /api/v1/public/seller", "public: the seller's legal identity, no bank account (permitAll)"),
            Map.entry("GET /api/v1/public/print-facts", "public: active print methods' facts, no cost (permitAll)"),
            Map.entry("POST /api/v1/public/leads", "public: the open-a-business-account form (sales-owner plan 10.7); "
                    + "rate-limited per address, a honeypot, one answer for every outcome; it reads nobody's data "
                    + "(permitAll for POST)"),
            Map.entry("GET /api/v1/public/contract-verifications/{code}", "public: the page behind the QR code on a "
                    + "signed contract's certificate page; the unguessable verification code is the authorisation, the "
                    + "answer carries no amount and no person, rate-limited per address (permitAll for GET)"),
            Map.entry("POST /api/v1/public/contract-verifications/{code}/check", "public: whether a file is the signed "
                    + "contract behind the code; the code is the authorisation, rate-limited per address (permitAll "
                    + "for POST)"),
            Map.entry("GET /api/v1/catalog/variants", "public: the storefront's variant pages, no price and no stock (permitAll for GET, 13 BR-19)"),
            Map.entry("GET /api/v1/catalog/designable-products",
                    "any signed-in user: products with the variants a design may start on (13 §4.5)"),
            Map.entry("GET /api/v1/catalog/variants/{slug}", "public: one variant page on the storefront (permitAll for GET)"),
            Map.entry("GET /api/v1/catalog/variants/{slug}/gallery", "public: published images of one variant (permitAll for GET)"),
            Map.entry("GET /api/v1/catalog/variants/{slug}/alternatives",
                    "public: the other variants on the storefront of a slug no longer there (permitAll for GET, 13 Q8)"),
            Map.entry("GET /api/v1/catalog/variants/{slug}/print-options",
                    "public: how one variant may be printed, no template and no file (permitAll for GET)"),
            Map.entry("GET /api/v1/catalog/variants/{slug}/customization",
                    "any signed-in user: the templates a customer may design on, of one variant"),
            Map.entry("GET /api/v1/identity/me", "any signed-in user: reads the caller's own account from the token"),
            Map.entry("GET /api/v1/identity/me/permissions", "any signed-in user: the caller's own roles and permissions"),
            Map.entry("GET /api/v1/identity/auth/sessions", "any signed-in user: the caller's own sessions"),
            Map.entry("POST /api/v1/identity/auth/logout", "any signed-in user: ends the caller's own session"),
            Map.entry("POST /api/v1/identity/auth/logout-others", "any signed-in user: ends the caller's other sessions"),
            Map.entry("PUT /api/v1/identity/auth/password", "any signed-in user: changes the caller's own password (current password required)"));

    /**
     * Deprecated routes kept for existing clients, and the canonical route each one stands for. The old one must carry
     * exactly the guard of the new one: a deprecated alias is the classic place for a permission to drift. (A
     * variant's logistics and inventory-control routes, old and new, are gone: both are edited on the inventory item,
     * {@code /api/v1/inventory/items/{id}}. The base-price routes went with the base price, 5-3, leaving none for now;
     * the rule stays for the next alias.)
     */
    private static final Map<String, String> DEPRECATED_ALIASES = Map.of();

    /**
     * The endpoints that were guarded by a role list (a {@code @PreAuthorize} or a role check in the code) until the
     * lead's rule of 2026-10-22, and the permission each needs now (V20261022000200). Endpoints whose permission was
     * already held by exactly the listed roles kept it.
     */
    private static final Map<String, String> FORMER_ROLE_GATES = Map.ofEntries(
            Map.entry("POST /api/v1/fulfillment/tasks", "fulfillment-task-assignment:CREATE"),
            Map.entry("GET /api/v1/fulfillment/assignees", "fulfillment-task-assignment:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/tasks/{taskId}/assignment", "fulfillment-task-assignment:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/tasks", "fulfillment-pick-lists:READ"),
            Map.entry("GET /api/v1/fulfillment/tasks/{taskId}/pick-lines", "fulfillment-pick-lists:READ"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/picking-start", "fulfillment-picking:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/picking-completion", "fulfillment-picking:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/pick-lines/{lineId}/confirmation", "fulfillment-picking:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/pick-lines/{lineId}/put-back", "fulfillment-picking:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/put-backs", "fulfillment-picking:READ"),
            Map.entry("GET /api/v1/fulfillment/packing-queue", "fulfillment-packages:READ"),
            Map.entry("GET /api/v1/fulfillment/tasks/{taskId}/packing-session", "fulfillment-packages:READ"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/packing-start", "fulfillment-packing:UPDATE"),
            // 08 BR-12: the warehouse manager hands an in-progress check to another worker
            Map.entry("PUT /api/v1/fulfillment/tasks/{taskId}/packing-assignment", "fulfillment-packing-assignment:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/packing-completion", "fulfillment-packing:UPDATE"),
            // 4C-6: the carton check and labelling station - the packing station's resources, five new endpoints; 4C-7
            // removed the repack station's (open / kit / scan / seal / reopen / void a parcel, the label of a parcel)
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/carton-checks", "fulfillment-packing:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/carton-labels", "fulfillment-packing:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/cartons/{lpn}/label-reprint", "fulfillment-packing:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/cartons/{lpn}/removal", "fulfillment-packing:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/shipping-labels", "fulfillment-packing:READ"),
            // XUAT3-KT (V20270222000100): the whole set printed as one PDF, and the test scan that writes nothing
            Map.entry("POST /api/v1/fulfillment/tasks/{taskId}/print-set", "fulfillment-packing:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/tasks/{taskId}/scan-preview", "fulfillment-packages:READ"),
            // SCRUM-287 PR B (V20261022000700): born permission-guarded; listed so the guards cannot drift.
            Map.entry("GET /api/v1/fulfillment/vehicle-types", "fulfillment-vehicle-types:READ"),
            Map.entry("GET /api/v1/fulfillment/vehicle-types/{vehicleTypeId}", "fulfillment-vehicle-types:READ"),
            Map.entry("POST /api/v1/fulfillment/vehicle-types", "fulfillment-vehicle-types:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/vehicle-types/{vehicleTypeId}", "fulfillment-vehicle-types:UPDATE"),
            // XR-1 (V20270327000200): the company's vehicles by warehouse, born permission-guarded.
            Map.entry("GET /api/v1/fulfillment/vehicles", "fulfillment-vehicles:READ"),
            Map.entry("GET /api/v1/fulfillment/vehicles/fleet", "fulfillment-vehicles:READ"),
            Map.entry("GET /api/v1/fulfillment/vehicles/{vehicleId}", "fulfillment-vehicles:READ"),
            Map.entry("GET /api/v1/fulfillment/vehicles/{vehicleId}/changes", "fulfillment-vehicles:READ"),
            Map.entry("POST /api/v1/fulfillment/vehicles", "fulfillment-vehicles:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/vehicles/{vehicleId}", "fulfillment-vehicles:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/vehicles/{vehicleId}/status", "fulfillment-vehicles:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/vehicles/{vehicleId}/transfer", "fulfillment-vehicles:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/drivers", "fulfillment-drivers:READ"),
            Map.entry("GET /api/v1/fulfillment/drivers/{driverId}", "fulfillment-drivers:READ"),
            Map.entry("GET /api/v1/fulfillment/drivers/{driverId}/changes", "fulfillment-drivers:READ"),
            Map.entry("GET /api/v1/fulfillment/drivers/candidates", "fulfillment-drivers:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/drivers", "fulfillment-drivers:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/drivers/{driverId}", "fulfillment-drivers:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/drivers/{driverId}/status", "fulfillment-drivers:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/drivers/{driverId}/transfer", "fulfillment-drivers:UPDATE"),
            // SCRUM-287 PR D (V20261022001300): born permission-guarded; listed so the guards cannot drift.
            Map.entry("GET /api/v1/fulfillment/load-plan-candidates", "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans", "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans/{loadPlanId}", "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans/{loadPlanId}/layouts", "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans/{loadPlanId}/vehicles/{seq}/layout", "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans/{loadPlanId}/vehicles/{seq}/loading-sheet.pdf",
                    "fulfillment-load-plans:READ"),
            Map.entry("GET /api/v1/fulfillment/load-plans/{loadPlanId}/reconciliation", "fulfillment-load-plans:READ"),
            Map.entry("POST /api/v1/fulfillment/load-plans", "fulfillment-load-plans:CREATE"),
            Map.entry("PUT /api/v1/fulfillment/load-plans/{loadPlanId}/inputs", "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/calculation", "fulfillment-load-plans:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/load-plans/{loadPlanId}/placements", "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/vehicles/{seq}/recalculation",
                    "fulfillment-load-plans:UPDATE"),
            // XEP-THU (V20270222000700): a calculation shown before it is stored; the plan's own permission.
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/previews", "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/vehicles/{seq}/previews",
                    "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/previews/{previewId}/acceptance",
                    "fulfillment-load-plans:UPDATE"),
            Map.entry("DELETE /api/v1/fulfillment/load-plans/{loadPlanId}/previews/{previewId}",
                    "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/unplaced-acknowledgement",
                    "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/confirmation", "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/reopening", "fulfillment-load-plans:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/cancellation", "fulfillment-load-plans:UPDATE"),
            // SCRUM-287 PR EST (V20261022001200): born permission-guarded; listed so the guards cannot drift.
            Map.entry("POST /api/v1/fulfillment/load-estimates", "fulfillment-load-estimates:CREATE"),
            Map.entry("POST /api/v1/fulfillment/load-estimates/trial", "fulfillment-load-estimates:CREATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/tracking-milestones",
                    "fulfillment-tracking-milestones:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/load-estimates/{estimateId}", "fulfillment-load-estimates:READ"),
            Map.entry("GET /api/v1/fulfillment/load-estimates", "fulfillment-load-estimates:READ"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/scans", "fulfillment-dispatch:UPDATE"),
            Map.entry("DELETE /api/v1/fulfillment/loads/{loadId}/scans/{packageId}", "fulfillment-dispatch:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/handover", "fulfillment-dispatch:UPDATE"),
            // 04/12/2026 (V20270222000200): a vehicle is handed over by its printed documents; no new permission code.
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/document-pack", "fulfillment-dispatch:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/shipment-removals", "fulfillment-dispatch:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/manifest.pdf", "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/manifest.xlsx", "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/orders/{orderId}/issue-voucher",
                    "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/scan-preview", "fulfillment-shipments:READ"),
            // 3-2 (V20261108001400): the waybill files of trips of before, read only since XR-2 (V20270329000100: the
            // attaching calls, the booking, its cancellation and the driver typed by hand are gone).
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/waybill-files", "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/waybill-files/{fileId}/download-url",
                    "fulfillment-shipments:READ"),
            // XR-2 (V20270329000100, contract P2): a trip is given the company's vehicle and driver with the dispatch
            // permission the booking had - no new code; its history is read as the trip is. The bulk import of bookings
            // went with its permission (V20270329000400).
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/assignment-options", "fulfillment-dispatch:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/assignment", "fulfillment-dispatch:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/unassignment", "fulfillment-dispatch:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/assignments", "fulfillment-shipments:READ"),
            // Delivery round P4 (V20270330000300, contract P4): the driver's own trips on the app, driver-trips - the
            // role DRIVER's alone; every call answers about the caller's trips only (another's is 404).
            Map.entry("GET /api/v1/driver/trips", "driver-trips:READ"),
            Map.entry("GET /api/v1/driver/trips/{loadId}", "driver-trips:READ"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/departed", "driver-trips:UPDATE"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/shipments/{shipmentId}/arrived", "driver-trips:UPDATE"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/returned", "driver-trips:UPDATE"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/uploads", "driver-trips:UPDATE"),
            Map.entry("GET /api/v1/driver/trips/{loadId}/shipments/{shipmentId}/cartons", "driver-trips:READ"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/shipments/{shipmentId}/delivery", "driver-trips:UPDATE"),
            Map.entry("POST /api/v1/driver/trips/{loadId}/incidents", "driver-trips:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/cartons", "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/files/{fileId}/download-url",
                    "fulfillment-shipments:READ"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/incidents", "fulfillment-tracking-milestones:UPDATE"),
            // P6 (09 BR-53): the warehouse manager cancels an incident or replaces its cartons, as a result is corrected.
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/incidents/{incidentId}/cancellation",
                    "fulfillment-delivery-outcomes:UPDATE"),
            Map.entry("PUT /api/v1/fulfillment/loads/{loadId}/incidents/{incidentId}/packages",
                    "fulfillment-delivery-outcomes:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/loads/{loadId}/files/{fileId}/download-url",
                    "fulfillment-shipments:READ"),
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome-correction",
                    "fulfillment-delivery-corrections:UPDATE"),
            // 09B G12 (09 edge "hoàn hàng khi còn Handed Over"): the warehouse manager corrects the failure reason.
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/failure-reason-correction",
                    "fulfillment-delivery-corrections:UPDATE"),
            // RTM-RTDCANCEL (V20261207010600, 09 §5.1): the warehouse manager cancels a shipment waiting for dispatch.
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/cancellation",
                    "fulfillment-shipment-cancellations:UPDATE"),
            // 09B G13 (V20261207010100): Sales read an order's POD and waybill files to send the customer.
            Map.entry("GET /api/v1/fulfillment/orders/{orderId}/delivery-documents",
                    "fulfillment-delivery-documents:READ"),
            Map.entry("GET /api/v1/fulfillment/orders/{orderId}/delivery-documents/pod-files/{fileId}/download-url",
                    "fulfillment-delivery-documents:READ"),
            Map.entry("GET /api/v1/fulfillment/orders/{orderId}/delivery-documents/waybill-files/{fileId}/download-url",
                    "fulfillment-delivery-documents:READ"),
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/pod-files", "fulfillment-delivery-outcomes:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/pod-files/uploads",
                    "fulfillment-delivery-outcomes:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/pod-files", "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/pod-files/{fileId}/download-url",
                    "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/orders/me/{orderId}/vehicles", "sales-orders:READ"),
            // B4.2 (quote rework k.6): an order's progress by batch - Sales follow it with the order's permission,
            // never a fulfillment-* one; the customer reads their own.
            Map.entry("GET /api/v1/fulfillment/orders/{orderId}/progress", "sales-orders:READ"),
            Map.entry("GET /api/v1/fulfillment/orders/me/{orderId}/progress", "sales-orders:READ"),
            // SCRUM-474 UNLOAD-DESIGN (V20261102020100): the controlled cancel after loading started, and the override.
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/controlled-cancellation",
                    "fulfillment-controlled-cancellations:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/plan-removal",
                    "fulfillment-controlled-cancellations:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/loads/{loadId}/unload-overrides",
                    "fulfillment-controlled-cancellations:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/load-plans/{loadPlanId}/controlled-cancellation",
                    "fulfillment-controlled-cancellations:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome", "fulfillment-delivery-outcomes:UPDATE"),
            // Decision 2026-12-04 (V20270311000100): every outcome set by hand comes with its evidence, uploaded first.
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome/uploads",
                    "fulfillment-delivery-outcomes:UPDATE"),
            Map.entry("POST /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome-correction/uploads",
                    "fulfillment-delivery-corrections:UPDATE"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome-corrections",
                    "fulfillment-shipments:READ"),
            Map.entry("GET /api/v1/fulfillment/shipments/{shipmentId}/delivery-outcome-corrections/{correctionId}/files/"
                    + "{fileId}/download-url", "fulfillment-shipments:READ"),
            Map.entry("POST /api/v1/customers/{customerId}/status", "customer-status:APPROVE"),
            Map.entry("GET /api/v1/catalog/products/availability", "catalog-storefront:READ"),
            // Owner item 5 (2026-12-14): a customer withdraws their design from Sales.
            Map.entry("POST /api/v1/designs/{id}/withdrawal", "design-designs:UPDATE"),
            // QĐ-A (V20270102000100): born permission-guarded; listed so the guards cannot drift.
            Map.entry("POST /api/v1/credit-requests/{id}/recommendation", "customer-credit-requests:UPDATE"),
            Map.entry("POST /api/v1/credit-requests/{id}/approval", "customer-credit-requests:APPROVE"),
            Map.entry("POST /api/v1/credit-requests/{id}/rejection", "customer-credit-requests:APPROVE"),
            Map.entry("POST /api/v1/credit-requests/{id}/withdrawal", "customer-credit-requests:CREATE"),
            // Was sales-orders:READ + back office; its own code so ACCREAD does not open the queue.
            Map.entry("GET /api/v1/orders/cancellation-requests", "sales-order-cancellations:READ"),
            // Contract §4.1, §5 (V20270120001300): born permission-guarded; listed so the guards cannot drift. The
            // explanation of an error code reveals no data, so the panel's permission is enough; the review of other
            // people's answers and the usage counts have resources of their own.
            Map.entry("GET /api/v1/assistant/error-explanations/{errorCode}", "assistant-conversations:READ"),
            Map.entry("GET /api/v1/assistant/feedback", "assistant-feedback:READ"),
            Map.entry("GET /api/v1/assistant/usage", "assistant-usage:READ"));

    /**
     * Who holds each permission that replaced a role list, as seeded: exactly the roles the list let through, which
     * always included SYSTEM_ADMIN. Plus the one deliberate change of the same migration (ACCREAD, 2026-10-21).
     */
    private static final Map<String, Set<Role>> SEEDED_HOLDERS = Map.ofEntries(
            Map.entry("fulfillment-task-assignment:CREATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-task-assignment:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-task-oversight:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-pick-lists:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-picking:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-picking:UPDATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-packages:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-packing:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-packing:UPDATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-packing:APPROVE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicle-types:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicle-types:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicle-types:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicles:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicles:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-vehicles:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-drivers:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-drivers:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-drivers:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270330000300 (delivery round P4): the driver's own trips - the role DRIVER only.
            Map.entry("driver-trips:VIEW_PAGE", Set.of(Role.DRIVER, Role.SYSTEM_ADMIN)),
            Map.entry("driver-trips:READ", Set.of(Role.DRIVER, Role.SYSTEM_ADMIN)),
            Map.entry("driver-trips:UPDATE", Set.of(Role.DRIVER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-load-plans:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-load-plans:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-load-plans:CREATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-load-plans:UPDATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270130000100 (role screens §B2): the warehouse estimates its trucks; Sales no longer do.
            Map.entry("fulfillment-load-estimates:CREATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-load-estimates:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-dispatch:UPDATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // SCRUM-474 UNLOAD-DESIGN point 6: only the warehouse manager (and the admin) calls off after loading started.
            Map.entry("fulfillment-controlled-cancellations:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 3-2, kltn-docs 09 BR-24: after the vehicle left, only the warehouse manager (and the admin) corrects it.
            // Decision 2026-12-02 (no carrier integration): the warehouse manager types the milestones a carrier
            // tells them about by phone or message.
            Map.entry("fulfillment-tracking-milestones:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 3-6, kltn-docs 09 §4.3 step 5: the warehouse manager corrects an outcome the carrier reported wrongly.
            Map.entry("fulfillment-delivery-corrections:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // RTM-RTDCANCEL, kltn-docs 09 §5.1 "Cancelled": the warehouse manager cancels a shipment before dispatch.
            // SCRUM-716 (V20261227000100; kltn-docs 12 BR-03, 01 §5.2): every Sales Staff member, the Sales Manager and
            // the coordinator look a customer's own SKUs up; only the Sales Manager unblocks or retires. Since
            // V20270316000100 (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới) only the Sales Manager and the admin
            // write products and variants, blocking a customer's SKU included: Sales Staff only read the catalogue.
            Map.entry("product-variants:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("product-variants:CREATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-variants:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-products:CREATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-products:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-products:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-variants:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270410000300 (design-3d-print plan §3.5, owner answer Q2): the Sales Manager keeps the print
            // configuration; Sales Staff read it. V20270416000100 (owner decision 2026-12-14): the coordinator edits it.
            Map.entry("product-print-methods:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("product-print-methods:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("product-print-methods:CREATE", Set.of(Role.SALES_MANAGER, Role.PRODUCTION_COORDINATOR,
                    Role.SYSTEM_ADMIN)),
            Map.entry("product-print-methods:UPDATE", Set.of(Role.SALES_MANAGER, Role.PRODUCTION_COORDINATOR,
                    Role.SYSTEM_ADMIN)),
            // V20270422000610 (kltn-docs 12 §4.13): the studio's library; customers read it under design-designs:READ.
            Map.entry("design-library:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("design-library:READ", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("design-library:CREATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("design-library:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("design-library:DELETE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-shipment-cancellations:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 09B G13, kltn-docs 09 §2: Sales send the customer the POD / waybill file; never the customer (BR-05).
            Map.entry("fulfillment-delivery-documents:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // kltn-docs 09 BR-38 (owner 05/12/2026): the price on the stock-issue voucher 02 - VT.
            Map.entry("fulfillment-issue-voucher-prices:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 4B-1, kltn-docs 18 BR-03: Sales sets the default payment schedule; an instalment after delivery is
            // accounting's. The Sales Manager reads it and no longer sets it (V20270130000100, KE-HOACH §0 Q4).
            Map.entry("customer-payment-schedules:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("customer-payment-schedules:UPDATE", Set.of(Role.SALES_STAFF, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("customer-payment-schedules:APPROVE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // 4B-4, kltn-docs 14 §4.3: Sales draws up, sends and records the contract signed; accounting and the Sales
            // Manager read it.
            // Not the Production Coordinator (V20270203000300, 00 §2.1): the production order services read the
            // contract themselves, and the schedule is sales-order-delivery-batches:READ.
            Map.entry("sales-contracts:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("sales-contracts:CREATE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("sales-contracts:UPDATE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("sales-contracts:APPROVE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            // 4B-8 (V20261116000300, kltn-docs 17 BR-03): the warehouse manager of the warehouse released to.
            Map.entry("sales-order-releases:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // WF4 BE-13 (V20261124000650, 17 §4.2, §4.5): the schedule is read by everyone who read it with the contract
            // (sales-contracts:READ) and by whoever releases - the warehouse manager, who does not read the contract.
            Map.entry("sales-order-delivery-batches:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.PRODUCTION_COORDINATOR, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 4B-6, kltn-docs 15 §2: the accountant records and voids receipts; Sales, the coordinator and the customer
            // (scope OWN) read the installments.
            Map.entry("payment-installments:READ", Set.of(Role.ACCOUNTANT, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            Map.entry("payment-receipts:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("payment-receipts:UPDATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // 4B-9, kltn-docs 15 §4.5 step 16: the accountant records and voids refunds; Sales and the customer (scope
            // OWN) follow what is to refund.
            Map.entry("payment-refunds:READ", Set.of(Role.ACCOUNTANT, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            Map.entry("payment-refunds:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("payment-refunds:UPDATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // Owner decision 18/12/2026 (V20270421006100, V20270421006200): the two fees of the customer's fault are
            // the Accountant's to enter - a redelivery's and an address change's after signing - and to list.
            Map.entry("sales-redelivery-fees:READ", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-redelivery-fees:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-address-change-fees:READ", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-address-change-fees:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // 2026-11-14 plan, BE2 (V20261126000100): the receipts' Excel file, for the accounting software (15 BR-06), is
            // the accountant's, as recording and voiding them are.
            Map.entry("payment-receipts:EXPORT", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // QĐ-A (V20270102000100): the customer (OWN) and Sales ask for credit; Sales give their opinion; only the
            // accountant decides; the back office opens the screens. The Sales Manager follows them and no longer asks
            // or gives the opinion (V20270130000100).
            Map.entry("customer-credit-requests:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("customer-credit-requests:READ", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("customer-credit-requests:CREATE", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("customer-credit-requests:UPDATE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("customer-credit-requests:APPROVE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // BE2-B (15 §2, §4.3): receivables are read by the accountant, Sales and the Sales Manager; exported - every
            // customer's debt at once - by the accountant and the Sales Manager.
            Map.entry("reporting-receivables:VIEW_PAGE", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER,
                    Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-receivables:READ", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SALES_STAFF,
                    Role.SYSTEM_ADMIN)),
            Map.entry("reporting-receivables:EXPORT", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // The finance overview (V20270318004100) is the accountant's; the Sales Manager reads it too
            // (V20270325000400, owner decision 2026-12-05, option A). Sales staff do not.
            Map.entry("reporting-finance:VIEW_PAGE", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-finance:READ", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // BE2-C (20 §4.7): the stock summary is read by the warehouse manager (their warehouses), the Sales Manager
            // and the accountant; exported by the warehouse manager and the accountant.
            Map.entry("reporting-stock-summary:VIEW_PAGE", Set.of(Role.WAREHOUSE_MANAGER, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-stock-summary:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-stock-summary:EXPORT", Set.of(Role.WAREHOUSE_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            // The warehouse floor dashboard (V20270202000900): the floor's first screen, its sections each behind their
            // own screen's permissions.
            Map.entry("reporting-warehouse-floor:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("reporting-warehouse-floor:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // 4B-7, kltn-docs 17 §4.2 step 2; since V20270421003000 (quote rework 18/12) the coordinator chooses by hand,
            // only for an order without a pricing request; those who follow the order read it.
            Map.entry("sales-order-shipping-warehouses:UPDATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // WF04 G2 (V20261204006100; kltn-docs 17 §2, §3 "Khách / Sale ... đổi địa chỉ"): Sales change the address.
            Map.entry("sales-order-addresses:UPDATE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("sales-order-shipping-warehouses:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.WAREHOUSE_MANAGER, Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // 4A-2, kltn-docs 17 §4.3: the coordinator draws production orders up and sends them; since V20261213000200
            // nobody approves one (production-orders:APPROVE is gone) and the Sales Manager is told of each one sent.
            Map.entry("production-orders:CREATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("production-orders:UPDATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("production-order-sends:READ", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20261213000200 (kltn-docs 12 §4.4, §4.10): the Production Coordinator reviews the customers' designs,
            // and reads what they review; the Sales Manager no longer does.
            Map.entry("design-designs:APPROVE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("design-designs:READ", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("design-designs:VIEW_PAGE", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // Only the customer designs (V20270131000100; KE-HOACH §0 Q11, design on behalf dropped): Sales lost the two
            // dead writes, the Sales Manager in V20270130000100; both read designs, and Sales close the quote requests.
            Map.entry("design-designs:CREATE", Set.of(Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            Map.entry("design-designs:UPDATE", Set.of(Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            Map.entry("design-quote-requests:UPDATE", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            // 4A-4, kltn-docs 13 BR-13: the customer sees and answers their own print samples on the storefront.
            Map.entry("production-samples:READ", Set.of(Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            Map.entry("production-samples:APPROVE", Set.of(Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            // V20270131000800 (owner, 2026-12-01): staff receive against a production order, so they read those
            // coming to their own warehouses (the reads filter by assigned warehouse); dispatch stays out of reach.
            Map.entry("production-orders:READ", Set.of(Role.PRODUCTION_COORDINATOR, Role.SALES_MANAGER,
                    Role.SALES_STAFF, Role.WAREHOUSE_MANAGER, Role.WAREHOUSE_STAFF, Role.SYSTEM_ADMIN)),
            // V20270130000100 (B6, QUYET-DINH F4): a production order's slip and acceptance note - every reader
            // of production orders but Sales.
            Map.entry("production-dispatch:READ", Set.of(Role.PRODUCTION_COORDINATOR, Role.SALES_MANAGER,
                    Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // 4A-7, kltn-docs 17 §4.12, BR-30: the schedule is read by those who follow production and the warehouse
            // manager (their warehouses); the order's delay flags by those who deliver, not the coordinator.
            Map.entry("production-schedule:READ", Set.of(Role.PRODUCTION_COORDINATOR, Role.SALES_MANAGER,
                    Role.SALES_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("production-schedule:VIEW_PAGE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SALES_MANAGER,
                    Role.SALES_STAFF, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("delay-alerts:READ", Set.of(Role.SALES_MANAGER, Role.SALES_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // V20261209000400 (17 §3, BR-30): DELIVERY_LATE is listed to, and told to, those who follow delivery.
            Map.entry("delivery-delay-alerts:READ", Set.of(Role.SALES_MANAGER, Role.SALES_STAFF,
                    Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270422000400 (owner 22/12): the workshops and what each prints, kept by the Production Coordinator.
            Map.entry("workshops:CREATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("workshops:UPDATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("workshops:READ", Set.of(Role.PRODUCTION_COORDINATOR, Role.SALES_MANAGER,
                    Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-delivery-outcomes:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("fulfillment-delivery-outcomes:APPROVE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("customer-status:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20261230000100 (kltn-docs 13 BR-04, 2026-11-26): the Sales Manager keeps the variants' standard prices; Sales
            // read them to quote. No customer: a price is seen only on a quote, order or contract.
            Map.entry("catalog-standard-prices:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.SALES_STAFF,
                    Role.SYSTEM_ADMIN)),
            Map.entry("catalog-standard-prices:READ", Set.of(Role.SALES_MANAGER, Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("catalog-standard-prices:CREATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("catalog-standard-prices:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("catalog-standard-prices:DELETE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20261230000200 (kltn-docs 14 BR-10, 2026-11-26): the prices of a quote held for approval are the Sales
            // Manager's to approve or reject - not Sales', who sent it, nor the customer's.
            Map.entry("sales-quote-price-approvals:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270129000110 (contract e-signing plan, 2026-11-28, QĐ-4 and QĐ-2): a Sales Manager approves the terms of
            // a contract that deviates from the standard ones, and signs for the company - Sales, who draw it up, do not.
            Map.entry("sales-contract-terms:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("sales-contract-signatures:APPROVE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("catalog-storefront:READ", Set.of(Role.CUSTOMER, Role.SYSTEM_ADMIN)),
            // V20261209000100 (permission review 2026-11-20, A1; kltn-docs 00 §2.1): running the system is the System
            // Admin's; the Sales Manager kept the actuator only because it reached it before the permission existed.
            Map.entry("platform-actuator:READ", Set.of(Role.SYSTEM_ADMIN)),
            Map.entry("platform-actuator:UPDATE", Set.of(Role.SYSTEM_ADMIN)),
            // V20261209000200 (permission review 2026-11-20, A3; kltn-docs 20 §3): the Accountant reads the stock
            // adjustments too; deciding one stays with the warehouse manager.
            Map.entry("inventory-stock-adjustments:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("inventory-stock-adjustments:APPROVE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // V20261222000100 (owner, 2026-11-23): the Accountant views and prints the 01-VT voucher of a return
            // receipt - the chief accountant signs it and accounting books returned goods from it - but never writes
            // a receipt: counting, confirming and cancelling stay the warehouse's.
            Map.entry("procurement-goods-receipts:VIEW_PAGE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("procurement-goods-receipts:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("procurement-goods-receipts:CREATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("procurement-goods-receipts:UPDATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // V20270422000510: the coordinator hands finished cartons over; the warehouse counts them.
            Map.entry("production-handovers:CREATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("procurement-return-receipt-approvals:APPROVE", Set.of(Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // WF-05 audit round 2 M4 (V20261223000330; Q-11, docs 03 §4.2 step 10): the warehouse records goods kept in
            // custody for the customer on a return - the dock's write; Sales kept it. No customer.
            Map.entry("sales-rma-custody:CREATE", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            // WF-05 audit round 3 RAD-3 (V20261224000310; Q-11, TH-6): the list of goods kept on custody notes is the
            // warehouse's and Sales'; recording that the goods left as chosen is the warehouse manager's.
            Map.entry("sales-rma-custody:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            Map.entry("sales-rma-custody:UPDATE", Set.of(Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // WF-05 demo D-8 (V20261224000350; Q-21, HĐ-7): a product's VAT group, in any status - the accountant, who
            // meets a product without one on an invoice draft, and the Sales Manager, who owns the catalogue.
            Map.entry("product-tax-class:UPDATE", Set.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20261209000300 (permission review 2026-11-20, A2; kltn-docs 20 §3): the lot trace report is the
            // warehouse's, Sales' (customer care) and the coordinator's; the ledger itself stays the warehouse's.
            Map.entry("inventory-lot-traces:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SALES_STAFF, Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("inventory-stock-movements:READ", Set.of(Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("sales-order-cancellations:READ", Set.of(Role.SALES_STAFF, Role.SYSTEM_ADMIN)),
            // F-13 (V20261124000300, kltn-docs 16 §2): the customer (its own, scope OWN) and Sales chat; the Sales
            // Manager supervises - assigns from the queue, takes escalations.
            Map.entry("chat-conversations:UPDATE", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("chat-supervision:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("chat-canned-responses:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // CHAT-HOP-DONG D4 (V20270210000300): an internal question is asked of, and answered by, Sales, the Sales
            // Manager, the administrator, the accountant, the warehouse manager and production coordination - on the
            // question's own page, reading no conversation. No customer, no warehouse staff.
            Map.entry("chat-internal-requests:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN, Role.ACCOUNTANT, Role.WAREHOUSE_MANAGER, Role.PRODUCTION_COORDINATOR)),
            Map.entry("chat-internal-requests:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN, Role.ACCOUNTANT, Role.WAREHOUSE_MANAGER, Role.PRODUCTION_COORDINATOR)),
            Map.entry("chat-internal-requests:UPDATE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN, Role.ACCOUNTANT, Role.WAREHOUSE_MANAGER, Role.PRODUCTION_COORDINATOR)),
            // The warehouse manager reads the orders of their warehouses only (V20261115000200, 5-7 review M1).
            // The Sales Manager reads orders and quotes, never writes them (V20261227000100, WF-02 QĐ14).
            Map.entry("sales-orders:READ", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("sales-orders:VIEW_PAGE", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.ACCOUNTANT, Role.PRODUCTION_COORDINATOR, Role.WAREHOUSE_MANAGER, Role.SYSTEM_ADMIN)),
            // WH-READ-COORD (V20261023000500): the release dialog needs a warehouse to pick.
            // SCRUM-474 5b (V20261029004000): the user-management screen picks warehouses too.
            Map.entry("warehouse-warehouses:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.WAREHOUSE_STAFF,
                    Role.SALES_STAFF,
                    Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // BE1 (V20261125000100, kltn-docs 06 §2): the capacity board - the warehouse manager, the coordinator drawing
            // up and the Sales Manager approving a production order. Sales choosing a shipping warehouse see only the
            // chooser's one warning, not the board (V20270130000100, role screens B3).
            Map.entry("warehouse-capacity:VIEW_PAGE", Set.of(Role.WAREHOUSE_MANAGER, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("warehouse-capacity:READ", Set.of(Role.WAREHOUSE_MANAGER, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // BE3-B (V20261127000100, kltn-docs 00 §2.5): the audit trail names people - the System Admin alone reads it.
            Map.entry("platform-audit-logs:READ", Set.of(Role.SYSTEM_ADMIN)),
            Map.entry("platform-audit-logs:VIEW_PAGE", Set.of(Role.SYSTEM_ADMIN)),
            // AQ-16, contract §5 (V20270120001300): other people's questions are the System Admin's alone; the usage
            // counts, which name nobody, the Sales Manager's too.
            Map.entry("assistant-feedback:READ", Set.of(Role.SYSTEM_ADMIN)),
            Map.entry("assistant-usage:READ", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // V20270130000100 (role screens §B2): new codes copied from the holders of the code each splits, never to
            // Sales or the customer (QUYET-DINH F3).
            Map.entry("product-taxonomy:CREATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("product-taxonomy:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("catalog-listings:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("einvoices-all-customers:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("einvoice-provider-calls:READ", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // F1: resending an invoice e-mail stays with everyone who resent it; the accountant stops correcting the
            // legal profile (kltn-docs 18 §2, 21) and keeps resending.
            Map.entry("einvoice-mails:UPDATE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("customer-legal-profiles:UPDATE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // F5: Sales read their customers' e-invoices (the read scope of §C-I narrows them to those customers).
            Map.entry("einvoices:READ", Set.of(Role.CUSTOMER, Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("einvoices:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            // sales-quote-shipping-estimates:* went with the quote's shipping estimate (V20270421002000, quote rework
            // 18/12 D8): the unit cost carries the freight.
            // V20270411000400 (design-3d-print plan §11): Sales see and decide the designs of their customers before
            // the coordinator; the Sales Manager also those of customers with no salesperson. Endpoints: task 2.14.
            Map.entry("design-sales-reviews:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN)),
            Map.entry("design-sales-reviews:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("design-sales-reviews:APPROVE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.SYSTEM_ADMIN)),
            // V20270420000400 (quote rework 2026-12-15, ADR-0021): costs and percents are never Sales Staff's - a floor
            // and its percent give the cost away - nor the customer's. The Accountant enters costs, the Sales Manager
            // sets the margins, the coordinator keeps the plate sets; Sales ask for a cost and cancel their asks.
            Map.entry("sales-cost-sheets:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("sales-cost-sheets:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("sales-cost-sheets:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-margin-policies:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("sales-margin-policies:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("sales-margin-policies:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("production-plate-sets:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("production-plate-sets:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("production-plate-sets:UPDATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            // V20270422000550 (owner 23/12/2026): the price of one plate is the Sales Manager's, a plate set's cost
            // corrected by hand with it; whoever sells, prints or costs reads the list. Never the customer.
            Map.entry("sales-plate-prices:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-plate-prices:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-plate-prices:UPDATE", Set.of(Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            // sales-cost-requests:* went with the per-SKU cost requests (V20270421002100).
            // V20270421000700 (quote rework 18/12, owner 20/12): Sales confirm pricing requests; the coordinator
            // confirms the delivery schedule can be met (code kept: production-pricing-routes); the Accountant costs
            // them, reading the warehouses able to print. No Sales role reads that page.
            Map.entry("sales-pricing-requests:VIEW_PAGE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-pricing-requests:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER,
                    Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-pricing-requests:CREATE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("sales-pricing-requests:UPDATE", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)),
            Map.entry("production-pricing-routes:VIEW_PAGE", Set.of(Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("production-pricing-routes:READ", Set.of(Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("production-pricing-routes:UPDATE", Set.of(Role.PRODUCTION_COORDINATOR, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-margins:VIEW_PAGE", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("reporting-margins:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            // V20270420002410 (review SOAT-LUONG-A A1, owner decision 16/12/2026): the customer history is Sales', the
            // Sales Manager's and the Accountant's, its margins the Sales Manager's and the Accountant's; never the
            // coordinator's, who reads unit costs, nor the customer's.
            Map.entry("sales-customer-history:READ", Set.of(Role.SALES_STAFF, Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            Map.entry("sales-customer-history-margins:READ", Set.of(Role.SALES_MANAGER, Role.ACCOUNTANT,
                    Role.SYSTEM_ADMIN)),
            // V20270421009800 (owner 21/12/2026): the VAT rate periods are the Accountant's to keep, and the
            // administrator's; others read rates through the quote and invoice services.
            Map.entry("sales-tax-rate-periods:VIEW_PAGE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-tax-rate-periods:READ", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-tax-rate-periods:CREATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-tax-rate-periods:UPDATE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)),
            Map.entry("sales-tax-rate-periods:DELETE", Set.of(Role.ACCOUNTANT, Role.SYSTEM_ADMIN)));

    /** A valid body for the customer-reachable write handlers, so validation (400) cannot hide a missing owner check. */
    private Map<String, String> attackBodies() {
        String address = """
                {"type":"SHIPPING","recipientName":"Mallory","phone":"0901234567","line1":"1 Evil St","wardCode":"26734",
                 "wardName":"Ward","provinceCode":"79","provinceName":"Province","countryCode":"VN","defaultAddress":false,"version":0}""";
        String uploadSlot = """
                {"fileName":"a.png","contentType":"image/png","sizeBytes":1,
                 "sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}""";
        return Map.ofEntries(
                Map.entry("POST /api/v1/customers/{customerId}/addresses", address),
                // Contract e-signing plan: a well-formed change request, so only the owner check refuses another's contract.
                Map.entry("POST /api/v1/orders/me/{orderId}/contract/change-request",
                        "{\"version\":0,\"reason\":\"Please split the goods in two deliveries\"}"),
                // P8: a well-formed refund-or-credit choice, so only the owner check refuses another customer's order.
                Map.entry("POST /api/v1/orders/me/{orderId}/payables/{payableId}/choice",
                        "{\"choice\":\"CREDIT\",\"version\":0}"),
                // Likewise a well-formed signature: another customer's contract is refused by the owner check, not the body.
                Map.entry("POST /api/v1/orders/me/{orderId}/contract/sign",
                        "{\"version\":0,\"otp\":\"123456\",\"signerName\":\"Mallory\",\"signerTitle\":\"Director\","
                                + "\"consent\":true}"),
                Map.entry("PUT /api/v1/customers/{customerId}/addresses/{addressId}", address),
                Map.entry("PUT /api/v1/customers/{customerId}", "{\"fullName\":\"Mallory\",\"version\":0}"),
                // Pricing plan 2026-12-03 section 1: a well-formed price check (of a pricing request since the quote
                // rework 18/12), so the staff-only guard refuses it, not the body.
                Map.entry("POST /api/v1/quotes/price-check", "{\"pricingRequestId\":\"" + UUID.randomUUID()
                        + "\",\"lines\":[{\"lineId\":\"" + UUID.randomUUID() + "\",\"cartonPrice\":1000}]}"),
                Map.entry("PUT /api/v1/customers/me", "{\"fullName\":\"Attacker renamed\",\"version\":0}"),
                // Customer contacts: well-formed writes, so the back-office-only guard refuses them, not the body.
                Map.entry("POST /api/v1/customers/{customerId}/contacts",
                        "{\"fullName\":\"Mallory\",\"phone\":\"0901234567\",\"primary\":true}"),
                Map.entry("PUT /api/v1/customers/{customerId}/contacts/{contactId}",
                        "{\"fullName\":\"Mallory\",\"phone\":\"0901234567\",\"primary\":true,\"version\":0}"),
                // Customer designs (2F-3): well-formed writes, so only the owner check can refuse the victim's design;
                // a design is started in the victim's project (BR-23.2), which only the project's owner check refuses.
                Map.entry("POST /api/v1/designs/mine", "{\"productId\":\"" + DemoData.PRODUCT_CUP
                        + "\",\"sku\":\"LY-GIAY-DEMO-12OZ\",\"templateCode\":\"BODY\",\"name\":\"stolen\","
                        + "\"projectId\":\"" + victimProject + "\"}"),
                Map.entry("PUT /api/v1/designs/{id}/name", "{\"version\":0,\"name\":\"stolen\"}"),
                Map.entry("POST /api/v1/designs/{id}/archive", "{\"version\":0}"),
                // Owner item 5: a well-formed withdrawal, so only the owner check refuses the victim's design.
                Map.entry("POST /api/v1/designs/{id}/withdrawal", "{\"version\":0}"),
                Map.entry("POST /api/v1/designs/{id}/print-choice",
                        "{\"version\":0,\"printMethodCode\":\"SCREEN\",\"printLayout\":\"ONE_SIDE\"}"),
                // A-3: a well-formed report, so only the owner check can refuse a history row on the victim's design.
                Map.entry("POST /api/v1/designs/{id}/preflight-failures",
                        "{\"version\":0,\"issues\":[{\"rule\":\"OUTSIDE_PRINT_AREA\"}]}"),
                // 2F-9: well-formed writes on the victim's project and design, so only the owner check can refuse them.
                Map.entry("POST /api/v1/design-projects", "{\"name\":\"stolen\"}"),
                Map.entry("PUT /api/v1/design-projects/{id}", "{\"version\":0,\"name\":\"stolen\"}"),
                Map.entry("POST /api/v1/design-projects/{id}/designs", "{\"designId\":\"" + victimDesign + "\"}"),
                Map.entry("POST /api/v1/design-projects/{id}/quote-requests", "{\"lines\":[{\"designId\":\""
                        + victimDesign + "\",\"cartons\":1}]}"),
                Map.entry("POST /api/v1/design-projects/{id}/quote-request-lines", "{\"lines\":[{\"designId\":\""
                        + victimDesign + "\",\"cartons\":1}]}"),
                // Flow audit 2026-12-03 §4.5: a well-formed withdrawal, so only the owner check refuses another's ask.
                Map.entry("POST /api/v1/design-project-quote-requests/{requestId}/merge-withdrawal",
                        "{\"mode\":\"CLOSE\"}"),
                Map.entry("POST /api/v1/design-projects/{id}/review-rounds", "{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + victimDesign
                        + "\",\"version\":0},{\"id\":\"" + UUID.randomUUID() + "\",\"version\":0}]}"),
                Map.entry("POST /api/v1/designs/{designId}/assets/library", "{\"assetId\":\"" + UUID.randomUUID()
                        + "\"}"),
                // FE request 2026-11-13 E-1..E-4: well-formed writes on the victim's project and design.
                Map.entry("POST /api/v1/design-projects/{id}/assets/from-design", "{\"designId\":\"" + victimDesign
                        + "\",\"assetId\":\"" + UUID.randomUUID() + "\"}"),
                Map.entry("POST /api/v1/design-projects/{id}/texts", "{\"text\":\"stolen\",\"style\":{\"fontCode\":"
                        + "\"inter\",\"sizePt\":24,\"color\":\"#1F2937\",\"align\":\"center\",\"lineHeight\":1.2}}"),
                Map.entry("POST /api/v1/design-projects/{id}/preflight-failures", "{\"items\":[{\"designId\":\""
                        + victimDesign + "\",\"issues\":[{\"rule\":\"ON_SEAM\"}]}]}"),
                Map.entry("POST /api/v1/designs/{id}/clones", "{\"variantSku\":\"LY-GIAY-DEMO-12OZ-CLONE\",\"document\":{"
                        + "\"schemaVersion\":1,\"templateCode\":\"BODY\",\"sku\":\"LY-GIAY-DEMO-12OZ-CLONE\",\"surfaces\":{}}}"),
                Map.entry("PUT /api/v1/designs/{id}/document", "{\"version\":0,\"document\":{\"schemaVersion\":1,"
                        + "\"templateCode\":\"BODY\",\"sku\":\"LY-GIAY-DEMO-12OZ\",\"surfaces\":{}}}"),
                // SCRUM-448 / R1: valid bodies, so only the owner check can refuse the victim's quote and order.
                Map.entry("POST /api/v1/quotes/{quoteId}/acceptance", "{\"version\":0}"),
                Map.entry("POST /api/v1/quotes/{quoteId}/change-request", "{\"version\":0,\"feedback\":\"stolen\"}"),
                // SCRUM-243: a well-formed claim on the victim's order, so only the owner check can refuse it.
                Map.entry("POST /api/v1/orders/{orderId}/returns", "{\"requestId\":\"" + UUID.randomUUID()
                        + "\",\"reasonCode\":\"PRINT_DEFECT\",\"requestedResolution\":\"REFUND\",\"lines\":[{\"orderLineId\":\""
                        + UUID.randomUUID() + "\",\"quantity\":1}]}"),
                // Direct uploads: a well-formed slot request and attach, so only the owner check can refuse the victim's
                // design and return. The JSON attach shares its key with the multipart upload, which takes no body.
                Map.entry("POST /api/v1/designs/{designId}/artifacts/uploads", uploadSlot),
                Map.entry("POST /api/v1/designs/{designId}/artifacts", "{\"uploadId\":\"" + UUID.randomUUID() + "\"}"),
                Map.entry("POST /api/v1/designs/{designId}/assets/uploads", uploadSlot),
                Map.entry("POST /api/v1/designs/{designId}/assets", "{\"uploadId\":\"" + UUID.randomUUID() + "\"}"),
                Map.entry("POST /api/v1/returns/{returnId}/evidence/uploads", uploadSlot),
                Map.entry("POST /api/v1/returns/{returnId}/evidence", "{\"uploadId\":\"" + UUID.randomUUID() + "\"}"),
                // WF-05 Q-11: custody notes are the back office's; a valid body, so the guard - not validation - answers.
                Map.entry("POST /api/v1/returns/{returnId}/custody/uploads", uploadSlot),
                Map.entry("POST /api/v1/returns/{returnId}/custody", "{\"uploadId\":\"" + UUID.randomUUID()
                        + "\",\"sku\":\"SKU-X\",\"quantity\":1}"),
                // WF-05 Q-4: the customer's choice for goods held for them is recorded by Sales; a valid body, so the
                // back-office guard - not validation - answers the customer who holds sales-rmas:UPDATE.
                Map.entry("POST /api/v1/returns/{returnId}/custody-choice", "{\"choice\":\"SEND_BACK\",\"version\":0}"),
                // Audit r3 RAD-3: the customer's choice for a custody note's goods is Sales' to record, never theirs.
                Map.entry("POST /api/v1/returns/{returnId}/custody/{evidenceId}/choice", "{\"choice\":\"SEND_BACK\"}"),
                // 4A-4: a well-formed reprint request, so only the owner check can refuse another customer's round.
                Map.entry("POST /api/v1/customer/production-samples/{roundId}/reprint-request",
                        "{\"note\":\"stolen\"}"),
                // D137: a well-formed per-SKU answer, so only the owner check can refuse another customer's round.
                Map.entry("POST /api/v1/customer/production-samples/{roundId}/answers", "{\"answers\":[{"
                        + "\"productionOrderLineId\":\"" + UUID.randomUUID() + "\",\"answer\":\"APPROVED\"}]}"),
                // F-13 (kltn-docs 16 BR-02): a conversation of the attacker's own, about the victim's order - only the
                // owner check of the context can refuse it.
                Map.entry("POST /api/v1/chat/me/conversations", "{\"contextKind\":\"ORDER\",\"contextId\":\""
                        + victimOrder + "\",\"text\":\"stolen\"}"),
                // QĐ-A (V20270102000100): a well-formed credit request naming the victim - filed for the attacker's
                // own customer whatever the body names, so the answer must not carry the victim's id; and valid
                // bodies on someone else's request, so only the owner check can refuse them.
                Map.entry("POST /api/v1/credit-requests", "{\"customerId\":\"" + victimCustomer
                        + "\",\"requestedLimit\":1000,\"requestedTermDays\":30,\"salesNote\":\"stolen\"}"),
                Map.entry("POST /api/v1/credit-requests/{id}/withdrawal", "{\"version\":0}"),
                Map.entry("POST /api/v1/credit-requests/{id}/files/uploads", uploadSlot),
                Map.entry("POST /api/v1/credit-requests/{id}/files", "{\"uploadId\":\"" + UUID.randomUUID() + "\"}"));
    }


    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @Autowired RoleAuthorizationLookup roles;
    @Autowired StockflowJwtAuthenticationConverter converter;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    UUID attackerUser, victimUser, victimCustomer, victimAddress, victimOrder, victimDesign, victimQuote,
            victimProject;

    @BeforeEach
    void victim() {
        attackerUser = tx.execute(s -> ReferenceRows.user(entityManager));
        victimUser = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID attackerCustomer = Identifiers.newId();
        victimCustomer = Identifiers.newId();
        victimAddress = Identifiers.newId();
        victimOrder = Identifiers.newId();
        victimDesign = Identifiers.newId();
        victimQuote = Identifiers.newId();
        victimProject = Identifiers.newId();
        UUID snapshot = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at) VALUES (?, ?, 'Attacker', ?, 'ACTIVE', 0, NOW())",
                    attackerCustomer, attackerUser, "pm-" + attackerCustomer + "@example.com");
            jdbc.update("INSERT INTO customer.customer (id, user_id, full_name, email, status, version, created_at) VALUES (?, ?, 'Victim', ?, 'ACTIVE', 0, NOW())",
                    victimCustomer, victimUser, "pm-" + victimCustomer + "@example.com");
            jdbc.update("""
                    INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, ward_code, province, province_code, country, is_default, version, created_at)
                    VALUES (?, ?, 'SHIPPING', 'Victim', '0900000000', '1 Victim St', 'Ward', '26734', 'Province', '79', 'VN', TRUE, 0, NOW())""",
                    victimAddress, victimCustomer);
            // The victim's design project (2F-9), holding their design: every design is in one (BR-23.1).
            jdbc.update("""
                    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                    VALUES (?, ?, ?, 'Victim project', 'ACTIVE', NOW())""", victimProject, victimCustomer, victimUser);
            jdbc.update("""
                    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts, project_id)
                    VALUES (?, ?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?)""", victimDesign, victimCustomer, DemoData.PRODUCT_CUP, victimUser, victimProject);
            jdbc.update("""
                    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency, placed_at, version, created_at, hold_reason)
                    VALUES (?, ?, ?, ?, 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), 'CREDIT')""",
                    victimOrder, "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)), victimCustomer, UUID.randomUUID());
            jdbc.update("INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency) VALUES (?, ?, 'LY-GIAY-DEMO-12OZ-XANH', 1, 1000, 'VND')",
                    Identifiers.newId(), victimOrder);
            // The victim's own quote, sent to them (SCRUM-448).
            int n = ThreadLocalRandom.current().nextInt(1_000_000);
            jdbc.update("""
                    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until,
                        sent_at, sent_by, version, created_at, legacy_no_project)
                    VALUES (?, ?, ?, ?, 'SENT', NOW() + INTERVAL '7 days', NOW(), ?, 0, NOW(), true)""",
                    victimQuote, "QT-20991231-%06d".formatted(n), UUID.randomUUID(), victimCustomer, victimUser);
            jdbc.update("""
                    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest%s)
                    VALUES (?, ?, ?, 'https://example.com/victim.pdf', NOW(), NOW(), '[]'::jsonb%s)"""
                    .formatted(ApprovedPrint.COLUMNS, ApprovedPrint.VALUES),
                    snapshot, victimDesign, "c".repeat(64));
            // A quote without a line is not a quote (Quote.Offer refuses to restore it, 400 before any owner check):
            // one line of the victim's design with one price tier, so only the owner check can refuse it.
            UUID victimQuoteLine = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO ordering.quote_line (id, quote_id, line_no, blank_sku, design_snapshot_id, quantity)
                    VALUES (?, ?, 1, ?, ?, 1)""", victimQuoteLine, victimQuote, DemoData.BLANK_CUP, snapshot);
            jdbc.update("INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price) VALUES (?, 1, 1000)",
                    victimQuoteLine);
        });
    }

    record Handler(String method, String template, HandlerMethod hm, RequiresPermission rp, boolean preAuthorize) {
        String key() { return method + " " + template; }
    }

    List<Handler> handlers() {
        List<Handler> list = new ArrayList<>();
        for (var e : mappings.getHandlerMethods().entrySet()) {
            HandlerMethod hm = e.getValue();
            if (!hm.getBeanType().getName().startsWith("com.stockflow")) continue;
            RequestMappingInfo info = e.getKey();
            RequiresPermission rp = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), RequiresPermission.class);
            boolean pre = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), PreAuthorize.class) != null;
            Set<RequestMethod> ms = info.getMethodsCondition().getMethods();
            for (String p : info.getPathPatternsCondition().getPatternValues()) {
                list.add(new Handler(ms.isEmpty() ? "GET" : ms.iterator().next().name(), p, hm, rp, pre));
            }
        }
        list.sort(Comparator.comparing(Handler::key));
        return list;
    }

    Object value(Class<?> type, String name, Handler h) {
        // A batched read over many customers (GET /orders/sales-contacts) binds its ids before any guard runs: "x" would
        // be a 400 from binding and prove nothing, so it is asked about the victim, as a single customerId is.
        if (java.util.Collection.class.isAssignableFrom(type) && name.equals("customerIds")) {
            return victimCustomer.toString();
        }
        if (type == UUID.class || type == String.class) {
            UUID v = switch (name) {
                case "customerId" -> victimCustomer;
                case "addressId" -> victimAddress;
                case "orderId" -> victimOrder;
                case "designId" -> victimDesign;
                case "quoteId" -> victimQuote;
                case "id" -> h.template().startsWith("/api/v1/designs") ? victimDesign
                        : h.template().startsWith("/api/v1/design-projects") ? victimProject
                        : h.template().startsWith("/api/v1/orders") ? victimOrder : UUID.randomUUID();
                default -> UUID.randomUUID();
            };
            return v.toString();
        }
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class) return 1;
        if (type == boolean.class || type == Boolean.class) return true;
        if (type == java.time.LocalDate.class) return "2026-01-01";
        if (type.isEnum()) return type.getEnumConstants()[0].toString();
        return "x";
    }

    MockHttpServletRequestBuilder request(Handler h) {
        String path = h.template();
        var names = new org.springframework.core.DefaultParameterNameDiscoverer();
        for (MethodParameter p : h.hm().getMethodParameters()) {
            p.initParameterNameDiscovery(names);
            PathVariable pv = p.getParameterAnnotation(PathVariable.class);
            if (pv != null) {
                String name = pv.name().isEmpty() ? pv.value() : pv.name();
                if (name.isEmpty()) name = p.getParameterName();
                path = path.replace("{" + name + "}", String.valueOf(value(p.getParameterType(), name, h)));
            }
        }
        path = path.replaceAll("\\{[^}/]+}", UUID.randomUUID().toString());
        boolean multipart = Arrays.stream(h.hm().getMethodParameters()).anyMatch(p -> MultipartFile.class.isAssignableFrom(p.getParameterType()));
        MockHttpServletRequestBuilder b;
        if (multipart) {
            var mb = MockMvcRequestBuilders.multipart(HttpMethod.valueOf(h.method()), path);
            for (MethodParameter p : h.hm().getMethodParameters()) {
                p.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
                if (MultipartFile.class.isAssignableFrom(p.getParameterType())) {
                    mb.file(new MockMultipartFile(p.getParameterName() == null ? "file" : p.getParameterName(), "a.png", "image/png", new byte[] {1}));
                }
            }
            b = mb;
        } else {
            b = MockMvcRequestBuilders.request(HttpMethod.valueOf(h.method()), path);
        }
        for (MethodParameter p : h.hm().getMethodParameters()) {
            p.initParameterNameDiscovery(names);
            RequestParam rq = p.getParameterAnnotation(RequestParam.class);
            if (rq != null && rq.required() && rq.defaultValue().equals("\n\t\t\n\t\t\n\uE000\uE001\uE002\n\t\t\t\t\n") && !MultipartFile.class.isAssignableFrom(p.getParameterType())) {
                String name = rq.name().isEmpty() ? rq.value() : rq.name();
                if (name.isEmpty()) name = p.getParameterName();
                b.param(name, String.valueOf(value(p.getParameterType(), name, h)));
            }
            if (p.hasParameterAnnotation(RequestBody.class)) {
                b.contentType(MediaType.APPLICATION_JSON).content(attackBodies().getOrDefault(h.key(), "{}"));
            }
        }
        return b;
    }

    private String send(Handler h) throws Exception {
        var response = new SecuredMvc(mvc, decoder).asCustomer(attackerUser, request(h)).andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString();
    }

    @Test
    void aCustomerCannotReachAnotherCustomersData() throws Exception {
        ResolvedAuthorization customer = roles.resolve(List.of(Role.CUSTOMER.authority()));
        assertThat(customer.scope()).as("the premise of this test: a CUSTOMER's data scope filters nothing").isEqualTo(DataScope.ALL);
        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (Handler h : handlers()) {
            if (h.rp() == null || !customer.permissions().contains(PermissionCode.of(h.rp().resource(), h.rp().action()))) {
                continue;
            }
            checked++;
            String answer = send(h);
            int status = Integer.parseInt(answer.substring(0, 3));
            if (OWN_DATA_ONLY.containsKey(h.key())) {
                if (status >= 500) problems.add(h.key() + " answered " + status);
                for (UUID other : List.of(victimCustomer, victimAddress, victimOrder, victimDesign,
                        victimQuote, victimProject)) {
                    if (answer.contains(other.toString())) problems.add(h.key() + " (own-data-only) exposed another customer's id " + other);
                }
            } else if (status != 403 && status != 404) {
                problems.add(h.key() + " answered " + status + " to a CUSTOMER using another customer's ids; expected 403 or 404"
                        + " (add an owner check, or list it in OWN_DATA_ONLY with a reason)");
            }
        }
        assertThat(checked).as("handlers the CUSTOMER role holds a permission for").isGreaterThan(20);
        assertThat(problems).isEmpty();
        // The own-profile edit must not have touched the other customer.
        assertThat(jdbc.queryForObject("SELECT full_name FROM customer.customer WHERE id = ?", String.class, victimCustomer))
                .isEqualTo("Victim");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer.address WHERE customer_id = ?", Long.class, victimCustomer))
                .isEqualTo(1L);
    }

    /**
     * The positive control for the test above: the same rows answer 200 to their owner, so the 404s a CUSTOMER
     * gets are the owner check at work and not a seed row the handlers cannot see.
     */
    @Test
    void theOwnerOfTheSameRowsIsServed() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        // The victim's quote is a valid row its owner reads (B-6a): the 404 the attacker gets is the owner check, not a
        // broken fixture. So is its PDF, drawn from the same read (a quote drafted before cartons, QD-16).
        for (String path : List.of("/api/v1/orders/" + victimOrder, "/api/v1/orders/me/" + victimOrder,
                "/api/v1/orders/me/" + victimOrder + "/delivery-batches",
                "/api/v1/designs/" + victimDesign, "/api/v1/customers/" + victimCustomer + "/addresses",
                "/api/v1/quotes/" + victimQuote, "/api/v1/quotes/" + victimQuote + "/document")) {
            assertThat(http.asCustomer(victimUser, MockMvcRequestBuilders.get(path)).andReturn().getResponse().getStatus())
                    .as("the owner reading " + path).isEqualTo(200);
        }
    }

    /**
     * Team plan 5-2 (kltn-docs 13 BR-08, 14 BR-01, BR-02): the customer does not place orders. Its role holds no
     * right to create one, nor the cart's permission; the two handlers that did are gone, so the "own data" allow-list
     * above cannot be hiding a customer-reachable way to order; and staff, who draw an order up from a quote, still
     * hold the permission.
     */
    @Test
    void aCustomerHoldsNoRightToPlaceAnOrder() {
        ResolvedAuthorization customer = roles.resolve(List.of(Role.CUSTOMER.authority()));
        assertThat(customer.permissions()).as("a customer follows its orders")
                .contains(PermissionCode.of("sales-orders", com.stockflow.common.security.Action.READ))
                .doesNotContain(PermissionCode.of("sales-orders", com.stockflow.common.security.Action.CREATE));
        assertThat(customer.permissions()).extracting(PermissionCode::resource).doesNotContain("sales-carts");
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.of("sales-orders", com.stockflow.common.security.Action.CREATE));

        Set<String> keys = handlers().stream().map(Handler::key).collect(java.util.stream.Collectors.toSet());
        assertThat(keys).doesNotContain("POST /api/v1/orders", "POST /api/v1/orders/{orderId}/reorder");
    }

    @Test
    void theAllowListsHaveNoStaleEntries() {
        ResolvedAuthorization customer = roles.resolve(List.of(Role.CUSTOMER.authority()));
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        OWN_DATA_ONLY.keySet().forEach(key -> {
            assertThat(byKey).as("OWN_DATA_ONLY entry " + key + " no longer exists").containsKey(key);
            Handler h = byKey.get(key);
            assertThat(h.rp()).as(key + " has no @RequiresPermission").isNotNull();
            assertThat(customer.permissions()).as(key + ": the CUSTOMER role no longer holds its permission")
                    .contains(PermissionCode.of(h.rp().resource(), h.rp().action()));
        });
        UNGUARDED.keySet().forEach(key -> {
            assertThat(byKey).as("UNGUARDED entry " + key + " no longer exists").containsKey(key);
            assertThat(byKey.get(key).rp()).as(key + " is guarded now").isNull();
            assertThat(byKey.get(key).preAuthorize()).as(key + " is guarded now").isFalse();
        });
        attackBodies().keySet().forEach(key -> assertThat(byKey).as("attack body for " + key).containsKey(key));
    }

    @Test
    void aDeprecatedRouteKeepsTheGuardOfItsCanonicalRoute() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        DEPRECATED_ALIASES.forEach((old, canonical) -> {
            assertThat(byKey).as(old).containsKey(old);
            assertThat(byKey).as(canonical).containsKey(canonical);
            RequiresPermission was = byKey.get(old).rp();
            RequiresPermission is = byKey.get(canonical).rp();
            assertThat(was).as(old + " is guarded").isNotNull();
            assertThat(is).as(canonical + " is guarded").isNotNull();
            assertThat(PermissionCode.of(was.resource(), was.action())).as(old + " vs " + canonical)
                    .isEqualTo(PermissionCode.of(is.resource(), is.action()));
        });
    }

    /**
     * The create-task dialog's order list answers to the permission that opens the task, warehouse-scoped - not to the
     * sales order list's {@code sales-orders:READ} (which the warehouse manager holds since 5-7 review M1, limited to
     * their warehouses' orders, but which is not what opens a task). Granting
     * task creation to another role opens the list to it with no code change.
     */
    @Test
    void theTaskCandidateListNeedsWhatOpeningATaskNeeds() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        RequiresPermission candidates = byKey.get("GET /api/v1/fulfillment/task-candidates").rp();
        RequiresPermission create = byKey.get("POST /api/v1/fulfillment/tasks").rp();
        assertThat(candidates).as("GET /api/v1/fulfillment/task-candidates is guarded").isNotNull();
        assertThat(PermissionCode.of(candidates.resource(), candidates.action()))
                .isEqualTo(PermissionCode.of(create.resource(), create.action()))
                .isEqualTo(PermissionCode.parse("fulfillment-task-assignment:CREATE"));
        assertThat(candidates.scope()).isEqualTo(DataScope.WAREHOUSE);
        ResolvedAuthorization manager = roles.resolve(List.of(Role.WAREHOUSE_MANAGER.authority()));
        assertThat(manager.permissions()).contains(PermissionCode.parse("fulfillment-task-assignment:CREATE"));
    }

    /**
     * 4B-8 (kltn-docs 17 BR-03, BR-28, BR-29): releasing a delivery batch is the warehouse manager's
     * ({@code sales-order-releases:UPDATE}, narrowed to the warehouse released to); moving a window, and the upload of
     * its evidence, are Sales' contract work ({@code sales-contracts:UPDATE}); the staff read the schedule as they read
     * the contract, the customer reads only their own ({@code sales-orders:READ} OWN, the owner check in the service).
     */
    @Test
    void theDeliveryBatchEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.of(
                "POST /api/v1/orders/{orderId}/release", "sales-order-releases:UPDATE",
                // WF4-OVERDUE-WARN: what the release dialog shows when it opens - behind the release permission itself.
                "GET /api/v1/orders/{orderId}/release-warnings", "sales-order-releases:UPDATE",
                "GET /api/v1/orders/{orderId}/delivery-batches", "sales-order-delivery-batches:READ",
                "GET /api/v1/orders/me/{orderId}/delivery-batches", "sales-orders:READ",
                "POST /api/v1/orders/{orderId}/delivery-batches/{batchId}/window-change", "sales-contracts:UPDATE",
                "POST /api/v1/orders/{orderId}/delivery-batches/{batchId}/window-change/evidence/uploads",
                "sales-contracts:UPDATE",
                // The picker of "the customer's chat message" as consent: whoever may move the window.
                "GET /api/v1/orders/{orderId}/delivery-batches/{batchId}/window-change/evidence/messages",
                "sales-contracts:UPDATE");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
        assertThat(byKey.get("GET /api/v1/orders/me/{orderId}/delivery-batches").rp().scope()).isEqualTo(DataScope.OWN);
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions())
                .doesNotContain(PermissionCode.parse("sales-contracts:READ"), PermissionCode.parse("sales-contracts:UPDATE"),
                        PermissionCode.parse("sales-order-delivery-batches:READ"));
        // BE-13: whoever releases reads the schedule (the grant follows the release permission) without the contract.
        assertThat(roles.resolve(List.of(Role.WAREHOUSE_MANAGER.authority())).permissions())
                .contains(PermissionCode.parse("sales-order-releases:UPDATE"),
                        PermissionCode.parse("sales-order-delivery-batches:READ"))
                .doesNotContain(PermissionCode.parse("sales-contracts:READ"), PermissionCode.parse("sales-contracts:UPDATE"));
    }

    /**
     * Contract e-signing plan (2026-11-28), the contract's content and negotiation: Sales put a draft in front of a
     * manager, take it back and move the signing deadline ({@code sales-contracts:UPDATE}); only the Sales Manager
     * decides the terms ({@code sales-contract-terms:APPROVE}), which Sales do not hold; the revisions and the contract
     * page read as the contract does; the customer asks for changes to their own order's contract
     * ({@code sales-orders:UPDATE} OWN, as they cancel it) and reads its revisions ({@code sales-orders:READ} OWN).
     */
    @Test
    void theContractNegotiationEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("POST /api/v1/orders/{orderId}/contract/terms-review", "sales-contracts:UPDATE");
        expected.put("POST /api/v1/orders/{orderId}/contract/terms-review/approval", "sales-contract-terms:APPROVE");
        expected.put("POST /api/v1/orders/{orderId}/contract/terms-review/rejection", "sales-contract-terms:APPROVE");
        expected.put("POST /api/v1/orders/{orderId}/contract/terms-review/withdrawal", "sales-contracts:UPDATE");
        expected.put("PUT /api/v1/orders/{orderId}/contract/sign-by", "sales-contracts:UPDATE");
        expected.put("GET /api/v1/orders/{orderId}/contract/revisions", "sales-contracts:READ");
        expected.put("GET /api/v1/orders/{orderId}/contract/revisions/{revision}/document", "sales-contracts:READ");
        expected.put("GET /api/v1/sales-contracts", "sales-contracts:READ");
        expected.put("GET /api/v1/orders/me/contracts", "sales-orders:READ");
        expected.put("GET /api/v1/sales-contracts/summary", "sales-contracts:READ");
        expected.put("POST /api/v1/orders/me/{orderId}/contract/change-request", "sales-orders:UPDATE");
        expected.put("GET /api/v1/orders/me/{orderId}/contract/revisions", "sales-orders:READ");
        expected.put("GET /api/v1/orders/me/{orderId}/contract/revisions/{revision}/document", "sales-orders:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
        assertThat(byKey.get("POST /api/v1/orders/me/{orderId}/contract/change-request").rp().scope())
                .isEqualTo(DataScope.OWN);
        assertThat(byKey.get("GET /api/v1/orders/me/contracts").rp().scope()).isEqualTo(DataScope.OWN);
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.parse("sales-contracts:UPDATE"))
                .doesNotContain(PermissionCode.parse("sales-contract-terms:APPROVE"),
                        PermissionCode.parse("sales-contract-signatures:APPROVE"));
        assertThat(roles.resolve(List.of(Role.SALES_MANAGER.authority())).permissions())
                .contains(PermissionCode.parse("sales-contract-terms:APPROVE"),
                        PermissionCode.parse("sales-contract-signatures:APPROVE"),
                        PermissionCode.parse("sales-contracts:READ"))
                .doesNotContain(PermissionCode.parse("sales-contracts:UPDATE"));
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions())
                .doesNotContain(PermissionCode.parse("sales-contract-terms:APPROVE"),
                        PermissionCode.parse("sales-contracts:READ"));
    }

    /**
     * WF-05 fix plan, section 2 (kltn-docs 09 §4.3, 17 §4.8): a delivery failure case is Sales' to decide. Delivering
     * again lifts the order's hold ({@code sales-order-holds:UPDATE}); cancelling what was not delivered is the closure
     * of the rest with its fee ({@code sales-order-cancellations:UPDATE}, as {@code /remainder-closure}); the cases are
     * read as orders are. Sales hold all three; the warehouse manager, who releases the redelivery, decides neither;
     * the customer holds {@code sales-orders:READ} for their own orders and is refused by the back-office check.
     */
    @Test
    void theDeliveryFailureEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.ofEntries(
                Map.entry("GET /api/v1/orders/delivery-failures", "sales-orders:READ"),
                Map.entry("GET /api/v1/orders/{orderId}/delivery-failures", "sales-orders:READ"),
                // P7a: Sales decide a case (every direction, termination included) and withdraw a decision under the
                // permission that delivering again had; the D58 redelivery / cancellation endpoints are gone.
                Map.entry("POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/decisions",
                        "sales-order-holds:UPDATE"),
                Map.entry("POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/decisions/{decisionId}/withdrawal",
                        "sales-order-holds:UPDATE"),
                // Round 3/4: Accounting's worklist and record of redelivery fees paid and dropped, as every refund.
                Map.entry("GET /api/v1/orders/delivery-failures/refunds-owed", "payment-refunds:READ"),
                // Owner decision 18/12/2026: the redelivery fee and the address-change surcharge are entered by the
                // Accountant, who lists what waits for them.
                Map.entry("POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/decisions/{decisionId}/fee",
                        "sales-redelivery-fees:CREATE"),
                Map.entry("GET /api/v1/orders/delivery-failures/fees-pending", "sales-redelivery-fees:READ"),
                Map.entry("POST /api/v1/orders/{orderId}/address-changes/{changeId}/surcharge",
                        "sales-address-change-fees:CREATE"),
                Map.entry("GET /api/v1/orders/address-changes/surcharges-pending", "sales-address-change-fees:READ"),
                // P7b, GT-43: shortfall cards - read with the order, chosen and carried out in one step under the
                // permission deciding a delivery failure; the customer only reads their own (no choice, no reversal).
                Map.entry("GET /api/v1/orders/{orderId}/shortfall-cards", "sales-orders:READ"),
                Map.entry("GET /api/v1/orders/shortfall-cards", "sales-orders:READ"),
                Map.entry("POST /api/v1/orders/{orderId}/shortfall-cards/{cardId}/execution",
                        "sales-order-holds:UPDATE"),
                Map.entry("GET /api/v1/orders/me/{orderId}/shortfall-cards", "sales-orders:READ"),
                Map.entry("POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds",
                        "payment-refunds:CREATE"),
                // Round 5 m5-3: the refunds recorded for a case, and voiding one recorded by mistake.
                Map.entry("GET /api/v1/orders/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds",
                        "payment-refunds:READ"),
                Map.entry("POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/redelivery-fee-refunds/{refundId}/void",
                        "payment-refunds:UPDATE"));
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
            // The customer's own endpoints (/me) are OWN like every other /me handler; their owner check is in the
            // service (aCustomerCannotReachAnotherCustomersData).
            assertThat(rp.scope()).as(key).isEqualTo(key.contains("/me/") ? DataScope.OWN : DataScope.ALL);
        });
        // GT-43 (14/12/2026): the customer no longer chooses on a shortfall card, and a reduction is final.
        assertThat(byKey).doesNotContainKeys("POST /api/v1/orders/me/{orderId}/shortfall-cards/{cardId}/choice",
                "POST /api/v1/orders/{orderId}/reductions/{reductionId}/reversal");
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.parse("sales-order-holds:UPDATE"),
                        PermissionCode.parse("sales-order-cancellations:UPDATE"), PermissionCode.parse("sales-orders:READ"));
        assertThat(roles.resolve(List.of(Role.WAREHOUSE_MANAGER.authority())).permissions())
                .doesNotContain(PermissionCode.parse("sales-order-holds:UPDATE"),
                        PermissionCode.parse("sales-order-cancellations:UPDATE"));
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions())
                .doesNotContain(PermissionCode.parse("sales-order-holds:UPDATE"),
                        PermissionCode.parse("sales-order-cancellations:UPDATE"));
    }

    /**
     * P8 (kltn-docs 15 §4.2 step 6c, §4.5, §5.6; TT-11): no permission of its own. What the system owes a customer and
     * the credits they kept are read as refunds are ({@code payment-refunds:READ}; staff ALL behind the back-office
     * check, the customer OWN); Sales record the customer's choice and a change of mind as they carry out a shortfall
     * card ({@code sales-order-holds:UPDATE}); the customer chooses refund or credit on the portal
     * ({@code sales-orders:UPDATE}, OWN). An offset receipt is a receipt ({@code payment-receipts:CREATE}).
     */
    @Test
    void theCustomerPayableAndCreditEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.ofEntries(
                Map.entry("GET /api/v1/orders/{orderId}/payables", "payment-refunds:READ"),
                Map.entry("GET /api/v1/orders/me/{orderId}/payables", "payment-refunds:READ"),
                Map.entry("POST /api/v1/orders/{orderId}/payables/{payableId}/choice", "sales-order-holds:UPDATE"),
                Map.entry("POST /api/v1/orders/me/{orderId}/payables/{payableId}/choice", "sales-orders:UPDATE"),
                Map.entry("GET /api/v1/customer-credits", "payment-refunds:READ"),
                Map.entry("GET /api/v1/customer-credits/summary", "payment-refunds:READ"),
                Map.entry("GET /api/v1/customer-credits/{creditId}", "payment-refunds:READ"),
                Map.entry("POST /api/v1/customer-credits/{creditId}/refund-conversion", "sales-order-holds:UPDATE"),
                Map.entry("GET /api/v1/customer-credits/me", "payment-refunds:READ"),
                Map.entry("GET /api/v1/customer-credits/me/summary", "payment-refunds:READ"),
                Map.entry("GET /api/v1/customer-credits/me/{creditId}", "payment-refunds:READ"),
                Map.entry("POST /api/v1/payment-receipts", "payment-receipts:CREATE"));
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
            assertThat(rp.scope()).as(key).isEqualTo(key.contains("/me") ? DataScope.OWN : DataScope.ALL);
        });
        assertThat(roles.resolve(List.of(Role.ACCOUNTANT.authority())).permissions())
                .contains(PermissionCode.parse("payment-refunds:READ"), PermissionCode.parse("payment-receipts:CREATE"))
                .doesNotContain(PermissionCode.parse("sales-order-holds:UPDATE"));
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions())
                .doesNotContain(PermissionCode.parse("sales-order-holds:UPDATE"),
                        PermissionCode.parse("payment-receipts:CREATE"));
    }

    /**
     * BE1 (kltn-docs 06 §2, §4.6): both capacity-board reads need {@code warehouse-capacity:READ} with scope ALL - so the
     * warehouse manager, whose own scope is WAREHOUSE, is narrowed to their warehouses in the service - and warehouse
     * staff, Sales (since V20270130000100: the shipping-warehouse chooser gives them its one warning instead), the
     * accountant and the customer hold no part of it. Editing the utilization factor is the warehouse's own
     * {@code PUT /warehouses/{id}}, {@code warehouse-warehouses:UPDATE}.
     */
    @Test
    void theWarehouseCapacityEndpointsNeedTheirPermission() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.of(
                "GET /api/v1/warehouse-capacity", "warehouse-capacity:READ",
                "GET /api/v1/warehouse-capacity/{warehouseId}", "warehouse-capacity:READ",
                "PUT /api/v1/warehouses/{warehouseId}", "warehouse-warehouses:UPDATE");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
            assertThat(rp.scope()).as(key).isEqualTo(DataScope.ALL);
        });
        for (Role role : List.of(Role.WAREHOUSE_STAFF, Role.SALES_STAFF, Role.ACCOUNTANT, Role.CUSTOMER)) {
            assertThat(roles.resolve(List.of(role.authority())).permissions()).as(role.name())
                    .doesNotContain(PermissionCode.parse("warehouse-capacity:READ"),
                            PermissionCode.parse("warehouse-capacity:VIEW_PAGE"));
        }
    }

    /**
     * The finance overview and the lists behind it read with {@code reporting-finance:READ}, scope ALL: the accountant's,
     * the administrator's and, by owner decision 2026-12-05 (V20270325000400), the Sales Manager's; never Sales staff's
     * or the warehouse's.
     */
    @Test
    void theFinanceOverviewIsTheAccountantsAndTheSalesManagers() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        for (String path : List.of("overview", "installments", "vehicle-costs", "contracts")) {
            String key = "GET /api/v1/reports/finance/" + path;
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key)
                    .isEqualTo(PermissionCode.parse("reporting-finance:READ"));
            assertThat(rp.scope()).as(key).isEqualTo(DataScope.ALL);
        }
        PermissionCode read = PermissionCode.parse("reporting-finance:READ");
        for (Role role : List.of(Role.ACCOUNTANT, Role.SALES_MANAGER, Role.SYSTEM_ADMIN)) {
            assertThat(roles.resolve(List.of(role.authority())).permissions()).as(role.name()).contains(read);
        }
        for (Role role : List.of(Role.SALES_STAFF, Role.WAREHOUSE_STAFF, Role.WAREHOUSE_MANAGER, Role.CUSTOMER)) {
            assertThat(roles.resolve(List.of(role.authority())).permissions()).as(role.name()).doesNotContain(read);
        }
        assertThat(roles.resolve(List.of(Role.SALES_MANAGER.authority())).permissions()).as("the bank ledger stays "
                + "the accountant's").doesNotContain(PermissionCode.parse("payment-bank-ledger:READ"));
    }

    /**
     * 2026-11-14 plan, BE2: each report reads with its own resource's READ and exports with its EXPORT; the receipts'
     * total reads as the list does and their file is {@code payment-receipts:EXPORT}. The stock summary keeps the
     * default scope (ALL), which is what narrows a WAREHOUSE-scoped manager to their warehouses. The customer holds
     * none of them; a salesperson reads receivables but does not export them; the warehouse manager reads stock, not debts.
     */
    @Test
    void theReportEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.of(
                "GET /api/v1/reports/receivables", "reporting-receivables:READ",
                "GET /api/v1/reports/receivables/export", "reporting-receivables:EXPORT",
                "GET /api/v1/reports/stock-summary", "reporting-stock-summary:READ",
                "GET /api/v1/reports/stock-summary/export", "reporting-stock-summary:EXPORT",
                "GET /api/v1/payment-receipts", "payment-receipts:READ",
                "GET /api/v1/payment-receipts/summary", "payment-receipts:READ",
                "GET /api/v1/payment-receipts/export", "payment-receipts:EXPORT");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
            assertThat(rp.scope()).as(key).isEqualTo(DataScope.ALL);
        });
        List<PermissionCode> all = expected.values().stream().distinct().map(PermissionCode::parse).toList();
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions()).doesNotContainAnyElementsOf(all);
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.parse("reporting-receivables:READ"))
                .doesNotContain(PermissionCode.parse("reporting-receivables:EXPORT"),
                        PermissionCode.parse("reporting-stock-summary:READ"),
                        PermissionCode.parse("payment-receipts:EXPORT"));
        assertThat(roles.resolve(List.of(Role.WAREHOUSE_MANAGER.authority())).permissions())
                .contains(PermissionCode.parse("reporting-stock-summary:READ"),
                        PermissionCode.parse("reporting-stock-summary:EXPORT"))
                .doesNotContain(PermissionCode.parse("reporting-receivables:READ"),
                        PermissionCode.parse("payment-receipts:EXPORT"));
    }

    /**
     * Owner decision 2026-12-05: the quote's vehicle budget went, and with it the contingency setting and the freight
     * P&L (the period report and one order's freight margin), which read that budget. No handler is left for them and
     * no role holds {@code reporting-freight-pnl} any more; Sales keep {@code sales-freight-budget-settings:READ},
     * which now guards the distance policy and the departure points they price with.
     */
    @Test
    void removedFreightEndpointsAreNotExposed() {
        assertThat(handlers().stream().map(Handler::key).toList()).doesNotContain(
                "GET /api/v1/reports/freight-pnl", "GET /api/v1/orders/{orderId}/freight-margin",
                "GET /api/v1/freight-settings/budget", "PUT /api/v1/freight-settings/budget",
                "GET /api/v1/freight-settings/budget/changes");
        PermissionCode pnl = PermissionCode.parse("reporting-freight-pnl:READ");
        for (Role role : Role.values()) {
            assertThat(roles.resolve(List.of(role.authority())).permissions()).as(role.name()).doesNotContain(pnl);
        }
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.parse("sales-freight-budget-settings:READ"));
    }

    /**
     * BE3: the printed documents are reads of what they print - a quote's PDF needs what reading the quote needs (the
     * customer reaches it too, refused another's by the owner check {@link #aCustomerCannotReachAnotherCustomersData}
     * exercises), a shipment's delivery note what reading the shipment needs (and its warehouse) - and the audit trail
     * is a resource of its own that only the System Admin holds (kltn-docs 00 §2.5).
     */
    @Test
    void theDocumentAndAuditLogEndpointsNeedTheirPermissions() {
        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        Map<String, String> expected = Map.of(
                "GET /api/v1/quotes/{quoteId}/document", "sales-quotes:READ",
                "GET /api/v1/fulfillment/shipments/{shipmentId}/delivery-note", "fulfillment-shipments:READ",
                "GET /api/v1/audit-logs", "platform-audit-logs:READ",
                "GET /api/v1/audit-logs/{auditLogId}", "platform-audit-logs:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
            assertThat(rp.scope()).as(key).isEqualTo(DataScope.ALL);
        });
        assertThat(roles.resolve(List.of(Role.CUSTOMER.authority())).permissions())
                .contains(PermissionCode.parse("sales-quotes:READ"))
                .doesNotContain(PermissionCode.parse("fulfillment-shipments:READ"),
                        PermissionCode.parse("platform-audit-logs:READ"));
    }

    /**
     * kltn-docs 01 §5 (chốt lại 2026-12-04, vòng đời mới): publishing, unpublishing and discontinuing a product are
     * the Sales Manager's (and the admin's), under {@code product-products:APPROVE}; {@code product-lifecycle} is
     * retired, and the old suspension and resumption endpoints are gone.
     */
    @Test
    void theSalesManagerPublishesUnpublishesAndDiscontinuesAProduct() {
        PermissionCode approve = PermissionCode.of("product-products", com.stockflow.common.security.Action.APPROVE);
        Map<String, PermissionCode> guards = new TreeMap<>();
        for (Handler h : handlers()) {
            if (h.key().matches("POST /api/v1/products/\\{productId}/[a-z-]+")
                    && h.key().matches(".*/(publication|unpublication|discontinuation|suspension|resumption)")) {
                guards.put(h.key(), h.rp() == null ? null : PermissionCode.of(h.rp().resource(), h.rp().action()));
            }
        }
        assertThat(guards.keySet()).containsExactlyInAnyOrder(
                "POST /api/v1/products/{productId}/publication",
                "POST /api/v1/products/{productId}/unpublication",
                "POST /api/v1/products/{productId}/discontinuation");
        assertThat(guards).allSatisfy((key, guard) -> assertThat(guard).as(key).isEqualTo(approve));
        List<Role> holders = Arrays.stream(Role.values())
                .filter(role -> roles.resolve(List.of(role.authority())).permissions().contains(approve))
                .toList();
        assertThat(holders).containsExactlyInAnyOrder(Role.SALES_MANAGER, Role.SYSTEM_ADMIN);
        assertThat(Arrays.stream(Role.values()).flatMap(role -> roles.resolve(List.of(role.authority()))
                .permissions().stream()).map(PermissionCode::toString))
                .as("product-lifecycle is retired").noneMatch(code -> code.startsWith("product-lifecycle"));
    }

    /**
     * The approved design on a customer SKU's page (kltn-docs 01 §4.8, V20270428000100): everybody who reads the SKUs
     * sees it - the Sales Manager and the coordinator beside Sales - and only reads it.
     */
    @Test
    void whoeverReadsCustomerSkusSeesTheirApprovedDesign() {
        PermissionCode skus = PermissionCode.of("product-variants", com.stockflow.common.security.Action.READ);
        PermissionCode designs = PermissionCode.of("design-snapshots", com.stockflow.common.security.Action.READ);
        assertThat(Arrays.stream(Role.values())
                .filter(role -> roles.resolve(List.of(role.authority())).permissions().contains(skus)).toList())
                .isNotEmpty()
                .allSatisfy(role -> assertThat(roles.resolve(List.of(role.authority())).permissions())
                        .as(role.name()).contains(designs));
    }

    /**
     * The lead's rule (2026-10-22): access is a permission, never a role name. No handler carries a
     * {@code @PreAuthorize} (role lists lived there); every former role gate needs the permission listed in
     * {@link #FORMER_ROLE_GATES}; and that permission is seeded to exactly the roles the list let through. Granting it
     * to another role is then all it takes to open the endpoint to that role - no code change.
     */
    @Test
    void accessIsAPermissionNeverARoleList() {
        List<String> roleExpressions = handlers().stream().filter(Handler::preAuthorize).map(Handler::key).toList();
        assertThat(roleExpressions).as("handlers guarded by @PreAuthorize - use @RequiresPermission").isEmpty();

        Map<String, Handler> byKey = new HashMap<>();
        handlers().forEach(h -> byKey.put(h.key(), h));
        FORMER_ROLE_GATES.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key).rp();
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });

        SEEDED_HOLDERS.forEach((code, expected) -> {
            PermissionCode permission = PermissionCode.parse(code);
            Set<Role> holders = EnumSet.noneOf(Role.class);
            for (Role role : Role.values()) {
                if (roles.resolve(List.of(role.authority())).permissions().contains(permission)) holders.add(role);
            }
            assertThat(holders).as("roles holding " + code).isEqualTo(expected);
        });
    }

    /**
     * A role created at run time (ADR-0008) is no {@link Role} constant, so it never shows in {@code CurrentUser.roles()}.
     * It must still be served by exactly what its permissions allow: the back-office customer screens (whose "which
     * rows" check is ScopeGuards.isBackOffice, "not a portal customer"), and nothing it was not granted.
     */
    @Test
    void aRoleCreatedAtRunTimeIsServedByItsPermissionsAlone() throws Exception {
        String code = "FIELD_SALES_" + ThreadLocalRandom.current().nextInt(1_000_000);
        UUID role = Identifiers.newId();
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.app_role (id, code, name, version, created_at, is_system, data_scope)
                    VALUES (?, ?, 'Field sales', 0, NOW(), FALSE, 'ALL')""", role, code);
            jdbc.update("""
                    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.permission
                     WHERE code IN ('customer-customers:READ', 'customer-addresses:READ')""", role);
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, role);
        });
        String token = UUID.randomUUID().toString();
        org.mockito.Mockito.when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(code)).build());
        java.util.function.Function<MockHttpServletRequestBuilder, Integer> as = request -> {
            try {
                return mvc.perform(request.header("Authorization", "Bearer " + token)).andReturn().getResponse()
                        .getStatus();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        assertThat(as.apply(MockMvcRequestBuilders.get("/api/v1/customers"))).as("customer list").isEqualTo(200);
        assertThat(as.apply(MockMvcRequestBuilders.get("/api/v1/customers/" + victimCustomer))).as("a customer")
                .isEqualTo(200);
        assertThat(as.apply(MockMvcRequestBuilders.get("/api/v1/customers/" + victimCustomer + "/addresses")))
                .as("any customer's addresses (back office)").isEqualTo(200);
        assertThat(as.apply(MockMvcRequestBuilders.post("/api/v1/customers/" + victimCustomer + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"INACTIVE\"}")))
                .as("customer-status:APPROVE was not granted").isEqualTo(403);
        assertThat(as.apply(MockMvcRequestBuilders.get("/api/v1/orders"))).as("sales-orders:READ was not granted")
                .isEqualTo(403);
    }

    /**
     * WH-READ-COORD (V20261023000500, carried to Sales when the order coordinator was retired by V20261115000200):
     * Sales picks a shipping warehouse, so the list must answer 200 to that role - READ only, so the screen and the
     * writes stay refused.
     */
    @Test
    void salesListsWarehouses() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        UUID sales = tx.execute(s -> ReferenceRows.user(entityManager));
        assertThat(http.asRole(Role.SALES_STAFF, sales, MockMvcRequestBuilders.get("/api/v1/warehouses"))
                .andReturn().getResponse().getStatus()).as("GET /api/v1/warehouses as SALES_STAFF").isEqualTo(200);
        // Spring validates a body before the guard runs (400), so the refused writes are read from the grants.
        assertThat(roles.resolve(List.of(Role.SALES_STAFF.authority())).permissions())
                .contains(PermissionCode.parse("warehouse-warehouses:READ"))
                .doesNotContain(PermissionCode.parse("warehouse-warehouses:VIEW_PAGE"),
                        PermissionCode.parse("warehouse-warehouses:CREATE"),
                        PermissionCode.parse("warehouse-warehouses:UPDATE"));
    }

    /**
     * WF-02 QĐ14, QĐ15 (V20261227000100): the Sales Manager opens the quotes and orders a chat card links to, and the
     * Accountant the customer whose credit limit they set - READ only, so drawing up a quote, changing an order and
     * changing a customer stay refused.
     */
    @Test
    void salesManagerReadsQuotesAndOrdersAndTheAccountantReadsCustomers() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        UUID manager = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        // A customer of its own: the lists are read for the guard, not for the seed's quotes (the WF-05 seed has
        // quotes below their first price break, which the staff list answers 409 for).
        String ofOne = "?customerId=" + tx.execute(s -> ReferenceRows.customer(entityManager));
        assertThat(http.asRole(Role.SALES_MANAGER, manager, MockMvcRequestBuilders.get("/api/v1/quotes" + ofOne))
                .andReturn().getResponse().getStatus()).as("quotes as SALES_MANAGER").isEqualTo(200);
        assertThat(http.asRole(Role.SALES_MANAGER, manager, MockMvcRequestBuilders.get("/api/v1/orders" + ofOne))
                .andReturn().getResponse().getStatus()).as("orders as SALES_MANAGER").isEqualTo(200);
        assertThat(http.asRole(Role.ACCOUNTANT, accountant, MockMvcRequestBuilders.get("/api/v1/customers/"
                + victimCustomer)).andReturn().getResponse().getStatus()).as("a customer as ACCOUNTANT").isEqualTo(200);
        assertThat(roles.resolve(List.of(Role.SALES_MANAGER.authority())).permissions())
                .contains(PermissionCode.parse("sales-quotes:VIEW_PAGE"), PermissionCode.parse("sales-orders:VIEW_PAGE"))
                .doesNotContain(PermissionCode.parse("sales-quotes:CREATE"), PermissionCode.parse("sales-quotes:UPDATE"),
                        PermissionCode.parse("sales-orders:CREATE"), PermissionCode.parse("sales-orders:UPDATE"));
        assertThat(roles.resolve(List.of(Role.ACCOUNTANT.authority())).permissions())
                .contains(PermissionCode.parse("customer-customers:VIEW_PAGE"))
                .doesNotContain(PermissionCode.parse("customer-customers:UPDATE"),
                        PermissionCode.parse("customer-customers:CREATE"));
    }

    /**
     * SCRUM-474 5b (V20261029004000): the staff user-management screen picks roles and warehouses, so every role that
     * can read users also reads roles and warehouses - READ only. Since V20261129000100 that is SYSTEM_ADMIN alone:
     * staff accounts, roles and permissions are the administrator's (kltn-docs 00 §2.5.3 item 7, decided 2026-11-07).
     */
    @Test
    void everyRoleThatReadsUsersAlsoReadsRolesAndWarehouses() {
        PermissionCode users = PermissionCode.parse("identity-users:READ");
        List<Role> holders = Arrays.stream(Role.values())
                .filter(role -> roles.resolve(List.of(role.authority())).permissions().contains(users))
                .toList();
        assertThat(holders).containsExactly(Role.SYSTEM_ADMIN);
        for (Role role : holders) {
            assertThat(roles.resolve(List.of(role.authority())).permissions()).as(role.name())
                    .contains(PermissionCode.parse("identity-roles:READ"),
                            PermissionCode.parse("warehouse-warehouses:READ"));
        }
    }

    /**
     * V20261129000100: only SYSTEM_ADMIN manages staff accounts, roles and permissions (kltn-docs 00 §2.5.3 item 7),
     * and every staff role reads its own inbox - the Production Coordinator was left without it. DRIVER
     * (V20270328000100, owner decision 11/12/2026) holds exactly its own trips on the app, driver-trips:*
     * (V20270330000300, delivery round P4) - no account, no inbox, nothing of the warehouse: the later delivery rounds
     * grant it what they need.
     */
    @Test
    void onlyTheAdministratorManagesAccountsAndEveryStaffRoleReadsItsInbox() {
        for (Role role : Role.values()) {
            Set<PermissionCode> granted = roles.resolve(List.of(role.authority())).permissions();
            if (role == Role.DRIVER) {
                assertThat(granted).as("DRIVER holds exactly its own trips").containsExactlyInAnyOrder(
                        PermissionCode.parse("driver-trips:VIEW_PAGE"), PermissionCode.parse("driver-trips:READ"),
                        PermissionCode.parse("driver-trips:UPDATE"));
                continue;
            }
            boolean identityGrant = granted.stream().anyMatch(code -> code.toString().startsWith("identity-users:")
                    || code.toString().startsWith("identity-roles:") || code.toString().startsWith("identity-rbac:"));
            assertThat(identityGrant).as(role.name() + " manages accounts").isEqualTo(role == Role.SYSTEM_ADMIN);
            assertThat(granted).as(role.name() + " reads its inbox").contains(
                    PermissionCode.parse("notification-notifications:VIEW_PAGE"),
                    PermissionCode.parse("notification-notifications:READ"),
                    PermissionCode.parse("notification-notifications:UPDATE"));
        }
    }

    @Test
    void everyUnguardedHandlerIsDeclared() {
        List<String> undeclared = handlers().stream()
                .filter(h -> h.rp() == null && !h.preAuthorize())
                .map(Handler::key)
                .filter(key -> !UNGUARDED.containsKey(key))
                .toList();
        assertThat(undeclared).as("handlers with no @RequiresPermission and no @PreAuthorize that are not in UNGUARDED").isEmpty();
    }

    /**
     * Invoked through the Spring proxy with the real authorities of each role, not over HTTP: Spring validates a
     * request body before the permission aspect runs, so an empty body yields 400 on every write handler whether or
     * not it is guarded.
     */
    @Test
    void everyGuardRefusesEveryRoleThatLacksIt() throws Exception {
        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (Handler h : handlers()) {
            if (h.rp() == null) continue;
            PermissionCode need = PermissionCode.of(h.rp().resource(), h.rp().action());
            for (Role role : Role.values()) {
                if (roles.resolve(List.of(role.authority())).permissions().contains(need)) continue;
                checked++;
                Throwable outcome = invokeAs(role, h);
                if (!(outcome instanceof PermissionDeniedException) && !(outcome instanceof AccessDeniedException)) {
                    problems.add("%s as %s (lacks %s) was not refused: %s".formatted(h.key(), role, need, outcome));
                }
            }
        }
        assertThat(checked).isGreaterThan(500);
        assertThat(problems).isEmpty();
    }

    /** @return what the call threw, or null when it returned */
    private Throwable invokeAs(Role role, Handler h) throws Exception {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").subject(UUID.randomUUID().toString())
                .claim("roles", List.of(role.authority())).build();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(converter.convert(jwt));
        SecurityContextHolder.setContext(context);
        try {
            Method method = h.hm().getMethod();
            method.setAccessible(true);
            Object[] args = Arrays.stream(method.getParameterTypes()).map(PermissionMatrixTest::defaultOf).toArray();
            method.invoke(h.hm().createWithResolvedBean().getBean(), args);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static Object defaultOf(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return (char) 0;
        return Array.get(Array.newInstance(type, 1), 0);
    }
}
