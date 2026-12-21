package com.stockflow.common.security;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The lead's rule (2026-10-22): every access check calls the permission system; no role name decides who may do what.
 *
 * <p>Scans all production Java (comments stripped, string literals kept) and every {@code application*.yml} and fails on
 * anything that names a role: {@code @PreAuthorize} / {@code @Secured} / {@code @RolesAllowed}, {@code hasRole},
 * {@code hasAuthority}, a {@code "ROLE_"} or role-code string literal ({@code "WAREHOUSE_MANAGER".equals(...)}, a
 * {@code new SimpleGrantedAuthority("ROLE_...")}), {@code Role.X} / {@code Roles.X} / {@code Role.valueOf} /
 * {@code Role::}, a static import of either, a {@code case} on a role constant, or a {@code roles()} test.</p>
 *
 * <p>The places that legitimately name a role are allowed <b>line by line</b> in {@link #ALLOWED}, each with its reason;
 * none of them decides whether the caller may act. An entry that no longer matches anything fails the test too, so the
 * list cannot rot. The only whole files exempt are the two that define the role catalogue.</p>
 *
 * <p>Access goes through {@link RequiresPermission} on the endpoint, or {@link CurrentUser#can} /
 * {@link CurrentUser#require} in a service. Which rows (a portal customer's own customer, the caller's warehouses) is
 * {@link ScopeGuards} and {@link WarehouseScope}.</p>
 */
class NoRoleNameAccessTest {

    private static final Path JAVA = Paths.get("src/main/java/com/stockflow");
    private static final Path RESOURCES = Paths.get("src/main/resources");

    /** The role catalogue itself: the enum and the annotation-constant twin it is checked against (RoleConsistencyTest). */
    private static final Set<String> DEFINITIONS = Set.of("common/security/Role.java", "common/security/Roles.java");

    private record Allowed(String file, String fragment, String reason) {
    }

    private static final List<Allowed> ALLOWED = List.of(
            // D42 (owner decision 2026-11-28, kltn-docs 18 BR-13): a customer's Sales owner and a cover are, by
            // definition, accounts holding the Sales Staff role - a business role, not an access check; the database
            // triggers on customer.customer and identity.staff_cover state the same rule. Who may ACT is still read
            // from permissions (customer-sales-owners:UPDATE, requireMayActFor).
            new Allowed("identity/api/SalesStaff.java", "Set<String> SALES_ROLES = Set.of(",
                    "D42: an owner or a cover is a Sales Staff account (who is eligible, not who may act)"),
            new Allowed("identity/internal/service/SalesStaffDirectory.java",
                    "held.values().forEach(list -> list.sort(Comparator.comparing(StaffMember.Role::code)));",
                    "sorts the roles shown beside a name in the Sales pickers; no access decision"),
            new Allowed("identity/internal/service/SalesStaffDirectory.java", "return ids(Set.of(Roles.SALES_MANAGER));",
                    "D6: who is told when a customer has no active owner (recipients, not access)"),
            new Allowed("identity/internal/service/SalesStaffDirectory.java", "return ids(Set.of(Roles.SYSTEM_ADMIN));",
                    "plan case 25: the last fallback recipients when no Sales Manager is active (recipients, not access)"),
            // ---- the security layer: converting a token, and the one data-scope test that has to name CUSTOMER
            new Allowed("assistant/internal/controller/dto/NextStepsResponse.java",
                    "allowableValues = {\"CUSTOMER\", \"SALES\", \"ACCOUNTANT\", \"WAREHOUSE\",",
                    "who must act next on a stalled order, shown to the user as a label (contract 1.1): it addresses "
                            + "nobody and grants nothing; the endpoint is guarded by sales-orders:READ"),
            new Allowed("assistant/internal/controller/dto/NextStepsResponse.java",
                    "\"PRODUCTION\", \"CARRIER\", \"SALES_MANAGER\"})",
                    "the rest of the same who-acts-next label list as the line above"),
            new Allowed("order/internal/controller/dto/QuoteRequestProgressResponse.java",
                    "@Schema(description = \"SALES, PRODUCTION_COORDINATOR, ACCOUNTANT, SALES_MANAGER or CUSTOMER (on the \"",
                    "who holds a step of a quote request (QuoteRequestProgress.HolderRole), documented for the tracker "
                            + "Sales read: a label that addresses nobody and grants nothing"),
            new Allowed("order/internal/controller/dto/QuoteRequestProgressResponse.java",
                    "CustomerHolder(@Schema(description = \"SALES, PRODUCTION_COORDINATOR or CUSTOMER\") String role)",
                    "the same holder label on the customer's tracker: documentation of a value, no access"),
            new Allowed("order/internal/controller/dto/ShortfallCardResponse.java",
                    "allowableValues = {\"UNDER_THRESHOLD\", \"EXPIRED\", \"SALES\", \"CUSTOMER\"}",
                    "the shortfall card's choice source (who recorded the choice, GT-43), shown on the card: it is "
                            + "read from the card's row, grants nothing and is never compared with the user's roles"),
            new Allowed("fulfillment/internal/service/DispatchService.java", "case CUSTOMER -> \"chờ khách xác nhận\";",
                    "HoldReason.CUSTOMER (waiting for the customer to confirm a change) worded in the handover refusal; no role is read"),
            new Allowed("assistant/internal/service/OrderNextSteps.java", "case \"CUSTOMER\" -> WaitingOn.CUSTOMER;",
                    "HoldReason.CUSTOMER (the customer asked to hold) mapped to who must act; no role is read"),
            new Allowed("assistant/internal/service/OrderNextSteps.java",
                    "case \"CREDIT\", \"FRAUD\", \"INVENTORY\", \"CUSTOMER\", \"PAYMENT\", \"ADDRESS\", \"DELIVERY_FAILED\" -> holdReason;",
                    "hold reasons (HoldReason names), one of which is spelt like the CUSTOMER role; no role is read"),
            new Allowed("assistant/internal/controller/dto/FeatureUsageResponse.java",
                    "+ \"run time\", example = \"SALES_STAFF\") String role,",
                    "an example value of the usage report's role column (contract 5.2): documentation, no access"),
            new Allowed("assistant/internal/service/FeatureUse.java",
                    "if (user == null || user.roles() == null || user.roles().isEmpty()) {",
                    "the usage counter's role tag (contract 5.2): which roles use a feature, a statistic that decides nothing"),
            new Allowed("assistant/internal/service/FeatureUse.java",
                    "return user.roles().stream().sorted(Comparator.comparingInt(Role::ordinal)).map(Role::name)",
                    "the same usage counter's role tag"),
            new Allowed("common/security/CurrentUserProvider.java", ".map(Role::fromAuthority)",
                    "turns the token's role codes into Role constants for CurrentUser.roles(); decides nothing"),
            new Allowed("common/security/CurrentUser.java", "allMatch(role -> role == Role.CUSTOMER)",
                    "isPortalCustomer: which rows (the caller's own customer), not whether it may act"),
            new Allowed("common/security/ResourceServerSecurityConfig.java",
                    ".hasAuthority(ActuatorPermission.READ_AUTHORITY)",
                    "the actuator URL rule: the authority is the permission platform-actuator:READ"),
            new Allowed("common/security/ResourceServerSecurityConfig.java",
                    ".hasAuthority(ActuatorPermission.UPDATE_AUTHORITY)",
                    "the actuator URL rule: the authority is the permission platform-actuator:UPDATE"),
            // ---- role management: assigning, creating and protecting roles is about roles
            new Allowed("identity/internal/service/IdentityServiceImpl.java", "Roles.CUSTOMER",
                    "role management: CUSTOMER is never combined with, revoked from or edited like a staff role"),
            new Allowed("identity/internal/service/IdentityServiceImpl.java", "Roles.SYSTEM_ADMIN",
                    "role management: the last active SYSTEM_ADMIN is kept, SYSTEM_ADMIN is not a staff template"),
            new Allowed("identity/internal/service/PortalAccountServiceImpl.java", "roles.findByCode(Roles.CUSTOMER)",
                    "a portal account is created with the CUSTOMER role"),
            new Allowed("identity/internal/controller/dto/CreateRoleRequest.java", "example = \"WAREHOUSE_STAFF\"",
                    "OpenAPI example of a role code"),
            new Allowed("identity/internal/controller/dto/RoleResponse.java", "example = \"ACCOUNTANT\"",
                    "OpenAPI example of a role code"),
            // ---- who is told: the audience of a notification, not access
            new Allowed("application.yml", "heldOrders: ${ASSISTANT_WATCH_HELD_ORDERS_ROLES",
                    "assistant watch audience (whose list it is), not access: the tool's guard still decides"),
            new Allowed("notification/internal/service/WarehouseCapacityNotificationListener.java",
                    "staff.activeStaff(Role.WAREHOUSE_MANAGER, event.warehouseId())",
                    "who is told the projected free room turned negative: kltn-docs 00 §6 picks recipients by role "
                            + "and warehouse at send time, and C42 names only the receiving warehouse's Warehouse "
                            + "Manager - it addresses a message, it grants no access"),
            new Allowed("notification/internal/service/VehicleTransferNotificationListener.java",
                    "staff.activeStaff(Role.WAREHOUSE_MANAGER, event.toWarehouseId())",
                    "who is told a vehicle was moved to their warehouse: kltn-docs 09 BR-48 and the owner's one-step "
                            + "transfer decision (10/12/2026) tell the destination warehouse's Warehouse Manager - it "
                            + "addresses a message, it grants no access"),
            new Allowed("notification/internal/service/DriverTransferNotificationListener.java",
                    "staff.activeStaff(Role.WAREHOUSE_MANAGER, event.toWarehouseId())",
                    "who is told a driver profile was moved to their warehouse: kltn-docs 09 BR-48 and the owner's "
                            + "decision q5 (11/12/2026) tell the destination warehouse's Warehouse Manager, as for a "
                            + "vehicle - it addresses a message, it grants no access"),
            new Allowed("notification/internal/service/SalesNotices.java",
                    ".filter(member -> member.roles().stream().allMatch(role -> SalesStaff.SALES_ROLES.contains(",
                    "17 BR-30 (2026-11-28): a delay alert drops only the plain salespeople who do not look after the "
                            + "customer; one who also holds another role is told as that role - recipients, not access"),
            // ---- checks on the user an action is about, not on the caller
            new Allowed("fulfillment/internal/service/FulfillmentServiceImpl.java",
                    "Role.WAREHOUSE_STAFF.authority(), Role.WAREHOUSE_MANAGER.authority()",
                    "who a pick task can be assigned to (the assignee's eligibility), not the caller"),
            new Allowed("inventory/internal/service/CycleCountService.java",
                    "Set.of(Role.WAREHOUSE_STAFF.authority(), Role.WAREHOUSE_MANAGER.authority())",
                    "who a count can be assigned to (the assignee's eligibility), not the caller"),
            new Allowed("fulfillment/internal/service/DriverService.java",
                    "private static final String DRIVER_ROLE = Role.DRIVER.authority();",
                    "who may have a driver profile (the account's eligibility, kltn-docs 09 BR-48), not the caller"),
            new Allowed("fulfillment/internal/service/LoadAssignments.java",
                    "private static final String DRIVER_ROLE = Role.DRIVER.authority();",
                    "who may drive a trip (the assigned account's eligibility, kltn-docs 09 BR-49, XR-2), not the "
                            + "caller"),
            new Allowed("fulfillment/internal/service/DispatchService.java", "missing.add(\"DRIVER\");",
                    "what a LOADING trip of before lacks before its pack is printed (09 BR-37): the load's driver field, not "
                            + "the role"),
            new Allowed("identity/internal/controller/MeController.java", "!authority.startsWith(\"ROLE_\")",
                    "GET /me/permissions lists permissions: role-prefixed authorities are left out"),
            new Allowed("identity/internal/controller/dto/CreateUserRequest.java", "example = \"[\\\"WAREHOUSE_STAFF\\\"]\"",
                    "OpenAPI example of the roles a new staff user gets"),
            new Allowed("identity/internal/repository/UserJpaRepository.java", "c.code = 'CUSTOMER'",
                    "role management query: staff accounts are the ones without the CUSTOMER role"),
            new Allowed("identity/internal/repository/UserJpaRepository.java", "r.code = 'CUSTOMER')",
                    "the chat's staff directory (BE-11): staff accounts are the ones without the CUSTOMER role"),
            new Allowed("identity/internal/service/IdentityServiceImpl.java", "comparing(StaffMember.Role::code)",
                    "orders a staff member's roles for display in the chat's staff directory; decides nothing"),
            new Allowed("chat/internal/service/StaffChatService.java", "member.roles().stream()",
                    "lists a staff member's roles in the chat's staff directory; decides nothing"),
            new Allowed("identity/internal/service/IdentityServiceImpl.java", "\"Role CUSTOMER is not revoked from account \"",
                    "error message of the CUSTOMER role rule"),
            new Allowed("identity/internal/service/IdentityServiceImpl.java", "\"A staff account cannot hold CUSTOMER\"",
                    "error message of the CUSTOMER role rule"),
            new Allowed("identity/internal/service/PortalAccountServiceImpl.java", "\"The CUSTOMER role is seeded by migration",
                    "error message: a portal account is created with the CUSTOMER role"),
            new Allowed("identity/internal/service/CustomerPasswordResetService.java",
                    "roles.findByCode(Roles.CUSTOMER)",
                    "who is eligible for the self-service password reset (the account the e-mail names, not the "
                            + "caller, who is anonymous): a portal account, i.e. CUSTOMER and nothing else - a staff "
                            + "account never holds CUSTOMER and its resets stay with the administrator"),
            // ---- not a role at all: the same word used for something else
            new Allowed("order/", "CUSTOMER, FRAUD", "the hold reason CUSTOMER (HoldReason), not a role"),
            new Allowed("assistant/internal/service/ClaudeLanguageModel.java", "MessageParam.Role.",
                    "the model provider's message role (user or assistant), not a StockFlow role"),
            // ---- told, not checked: the assistant's model is given the asker's roles as context (ADR-0014)
            new Allowed("assistant/internal/service/AssistantService.java", "user.roles().stream().map(Enum::name)",
                    "the asker's roles told to the model as context; every tool decides access by permission"));

    private static final String CODES = Arrays.stream(Role.values()).map(Role::name).collect(Collectors.joining("|"));

    private static final List<Pattern> JAVA_RULES = List.of(
            Pattern.compile("@([\\w.]+\\.)?(PreAuthorize|PostAuthorize|Secured|RolesAllowed)\\b"),
            Pattern.compile("\\bhas(Any)?(Role|Authority)\\s*\\("),
            Pattern.compile("\\bRoles?\\s*\\.\\s*(valueOf\\b|[A-Z][A-Z0-9_]*\\b)"),
            Pattern.compile("\\bRole\\s*::"),
            Pattern.compile("import\\s+static\\s+com\\.stockflow\\.common\\.security\\.Roles?\\b"),
            Pattern.compile("\\bcase\\s+(" + CODES + ")\\b"),
            // A test on a role set (passing roles() along as data is fine): roles().contains(...), .stream(), ...
            Pattern.compile("\\.\\s*roles\\s*\\(\\s*\\)\\s*\\.\\s*\\w+"));

    /** Inside a string literal: a ROLE_ prefix or a role code as a whole word. */
    private static final Pattern ROLE_IN_LITERAL =
            Pattern.compile("ROLE_|(?<![A-Za-z0-9_])(" + CODES + ")(?![A-Za-z0-9_])");
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'");

    @Test
    void noAccessCheckNamesARole() throws IOException {
        assertThat(JAVA).as("run from the project root").isDirectory();
        List<String> problems = new ArrayList<>();
        Set<Allowed> used = new LinkedHashSet<>();
        try (Stream<Path> files = Files.walk(JAVA)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                String relative = JAVA.relativize(file).toString().replace('\\', '/');
                if (DEFINITIONS.contains(relative)) {
                    continue;
                }
                List<String> code = withoutComments(Files.readString(file));
                for (int i = 0; i < code.size(); i++) {
                    check(relative, i + 1, code.get(i), true, problems, used);
                }
            }
        }
        try (Stream<Path> files = Files.list(RESOURCES)) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches("application.*\\.ya?ml")).sorted()
                    .toList()) {
                String name = file.getFileName().toString();
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).replaceFirst("(^|\\s)#.*$", "");
                    check(name, i + 1, line, false, problems, used);
                }
            }
        }
        assertThat(problems).as("role names deciding access - use @RequiresPermission or CurrentUser.can/require, or "
                + "allow the line in ALLOWED with its reason").isEmpty();
        assertThat(ALLOWED.stream().filter(a -> !used.contains(a)).toList()).as("stale ALLOWED entries").isEmpty();
    }

    private static void check(String file, int number, String line, boolean java, List<String> problems,
                              Set<Allowed> used) {
        if (line.isBlank()) {
            return;
        }
        boolean hit = false;
        if (java) {
            for (Pattern rule : JAVA_RULES) {
                hit |= rule.matcher(line).find();
            }
            Matcher literal = STRING_LITERAL.matcher(line);
            while (literal.find()) {
                hit |= ROLE_IN_LITERAL.matcher(literal.group()).find();
            }
        } else {
            hit = ROLE_IN_LITERAL.matcher(line).find();
        }
        if (!hit) {
            return;
        }
        String trimmed = line.strip();
        for (Allowed allowed : ALLOWED) {
            if (file.startsWith(allowed.file()) && trimmed.contains(allowed.fragment())) {
                used.add(allowed);
                return;
            }
        }
        problems.add(file + ":" + number + " " + trimmed);
    }

    /**
     * The file's lines with comments blanked out and string literals (text blocks included) kept, so a role name in a
     * javadoc is ignored while one in code or in a string is not. A line starting with {@code *} is only a comment when
     * it is inside one.
     */
    static List<String> withoutComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (source.startsWith("//", i)) {
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (source.startsWith("/*", i)) {
                i += 2;
                while (i < n && !source.startsWith("*/", i)) {
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                i = Math.min(n, i + 2);
            } else if (source.startsWith("\"\"\"", i)) {
                int end = source.indexOf("\"\"\"", i + 3);
                end = end < 0 ? n : end + 3;
                out.append(source, i, end);
                i = end;
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && source.charAt(j) != c && source.charAt(j) != '\n') {
                    j += source.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(n, j + 1);
                out.append(source, i, j);
                i = j;
            } else {
                out.append(c);
                i++;
            }
        }
        return List.of(out.toString().split("\n", -1));
    }

    /** The scanner itself: what it must see and what it must not. */
    @Test
    void theScannerSeesCodeAndStringsButNotComments() {
        List<String> lines = withoutComments("""
                /** Role.CUSTOMER in a javadoc
                 * still a comment: hasRole('X') */
                int a = 1; // Role.SALES_STAFF in a trailing comment
                String s = "WAREHOUSE_MANAGER"; /* Roles.CUSTOMER */ boolean b = u.roles().isEmpty();
                """);
        assertThat(lines.get(0)).doesNotContain("Role.CUSTOMER");
        assertThat(lines.get(1)).doesNotContain("hasRole");
        assertThat(lines.get(2)).doesNotContain("SALES_STAFF");
        assertThat(lines.get(3)).contains("\"WAREHOUSE_MANAGER\"").doesNotContain("Roles.CUSTOMER")
                .contains("u.roles().isEmpty()");

        List<String> problems = new ArrayList<>();
        Set<Allowed> used = new LinkedHashSet<>();
        for (String bad : List.of("if (\"WAREHOUSE_MANAGER\".equals(code)) {", "new SimpleGrantedAuthority(\"ROLE_X\")",
                "import static com.stockflow.common.security.Role.CUSTOMER;", "case SYSTEM_ADMIN -> true;",
                "Role.valueOf(code)", "user.roles().contains(x)", "@org.springframework.security.access.prepost"
                        + ".PreAuthorize(\"x\")", "http.hasAnyAuthority(\"A\")", "roles.stream().map(Role::name)")) {
            check("x/X.java", 1, bad, true, problems, used);
        }
        check("application.yml", 1, "      roles: SALES_MANAGER", false, problems, used);
        assertThat(problems).hasSize(10);
    }
}
