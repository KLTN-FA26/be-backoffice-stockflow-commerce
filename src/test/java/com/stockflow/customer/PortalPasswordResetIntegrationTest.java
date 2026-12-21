package com.stockflow.customer;

import com.stockflow.common.id.Identifiers;
import com.stockflow.identity.api.ChangePasswordCommand;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.LoginCommand;
import com.stockflow.notification.internal.domain.Email;
import com.stockflow.notification.internal.service.RecordingEmailTransport;
import com.stockflow.support.Await;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Forgot password" end to end over HTTP against real migrations: the link read out of the recorded e-mail, the
 * digest-only storage, single use, the replacement of an older link, the cooldown, the sessions ended, the audit, and
 * the same 202 for an address that signs in to nothing, to staff, to a blocked customer or to a pending contact.
 * Every address is {@code @example.test} and the test profile records mail instead of sending it.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class})
class PortalPasswordResetIntegrationTest {

    private static final String OLD_PASSWORD = "OldReset2026Pass";
    private static final String NEW_PASSWORD = "NewReset2026Pass";
    private static final Pattern LINK =
            Pattern.compile("https://portal\\.example\\.test/reset-password#token=([A-Za-z0-9_-]{64})");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired IdentityService identities;
    @Autowired org.springframework.context.ApplicationContext context;
    private RecordingEmailTransport mail;

    @BeforeEach
    void clean() {
        mail = context.getBean(RecordingEmailTransport.class);
        mail.clear();
    }

    @Test
    void anActiveCustomerResetsOnceFromTheMailedLinkAndEverySessionEnds() throws Exception {
        String email = unique("reset");
        UUID userId = customerAccount(email, "ACTIVE", "ACTIVE", "CUSTOMER", true);
        identities.login(new LoginCommand(email, OLD_PASSWORD, "10.9.0.1", "reset-test"));
        assertThat(liveSessions(userId)).isEqualTo(1);

        requestLink(email.toUpperCase()).andExpect(status().isAccepted());
        String token = onlyLinkSentTo(email);
        assertThat(jdbc.queryForObject("""
                SELECT token_digest FROM identity.password_reset_link
                WHERE user_id = ? AND consumed_at IS NULL AND revoked_at IS NULL""", String.class, userId))
                .isEqualTo(sha256(token)).isNotEqualTo(token);

        reset(token, "weakpassword1").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        reset(token, NEW_PASSWORD).andExpect(status().isOk());
        reset(token, NEW_PASSWORD + "x").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));

        assertThat(liveSessions(userId)).isZero();
        assertThat(passwordEncoder.matches(NEW_PASSWORD, jdbc.queryForObject(
                "SELECT password_hash FROM identity.app_user WHERE id = ?", String.class, userId))).isTrue();
        assertThat(jdbc.queryForObject("SELECT must_change_password FROM identity.app_user WHERE id = ?",
                Boolean.class, userId)).isFalse();
        identities.login(new LoginCommand(email, NEW_PASSWORD, "10.9.0.1", "reset-test"));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM platform.audit_log
                WHERE resource_type = 'user-password-reset' AND resource_id = ? AND outcome = 'SUCCESS'""",
                Long.class, userId.toString())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE details LIKE ? OR resource_id LIKE ?",
                Long.class, "%" + token + "%", "%" + token + "%")).isZero();
    }

    @Test
    void anAddressThatMayNotResetIsAnsweredAlikeAndGetsNoLink() throws Exception {
        String unknown = unique("nobody");
        String staff = unique("staff");
        customerAccount(staff, "ACTIVE", null, "SALES_STAFF", true);
        String blocked = unique("blocked");
        customerAccount(blocked, "DISABLED", "BLOCKED", "CUSTOMER", true);
        String pending = unique("pending");
        customerAccount(pending, "ACTIVE", "PENDING_ACTIVATION", "CUSTOMER", false);
        String closed = unique("closed");
        UUID closedUser = customerAccount(closed, "ACTIVE", "INACTIVE", "CUSTOMER", true);

        String expected = withoutTimestamp(requestLink(unique("control")).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        for (String address : List.of(unknown, staff, blocked, pending, closed)) {
            assertThat(withoutTimestamp(requestLink(address).andExpect(status().isAccepted())
                    .andReturn().getResponse().getContentAsString())).isEqualTo(expected);
        }
        Thread.sleep(300);
        assertThat(mail.sent()).noneMatch(sent -> sent.subject().contains("mật khẩu"));
        // A customer that is not ACTIVE leaves no live link behind either.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity.password_reset_link WHERE user_id = ?",
                Long.class, closedUser)).isZero();
    }

    @Test
    void askingAgainWithinTheCooldownSendsNothingAndANewerLinkKillsTheOlder() throws Exception {
        String email = unique("again");
        UUID userId = customerAccount(email, "ACTIVE", "ACTIVE", "CUSTOMER", true);
        requestLink(email).andExpect(status().isAccepted());
        String first = onlyLinkSentTo(email);

        requestLink(email).andExpect(status().isAccepted());
        Thread.sleep(300);
        assertThat(linksSentTo(email)).containsExactly(first);

        // Past the cooldown, a new link replaces the open one.
        write("""
                UPDATE identity.password_reset_link SET issued_at = issued_at - interval '5 minutes'
                WHERE user_id = ? AND consumed_at IS NULL AND revoked_at IS NULL""", userId);
        requestLink(email).andExpect(status().isAccepted());
        Await.until("the second reset mail", Duration.ofSeconds(10), () -> linksSentTo(email).size() == 2);
        String second = linksSentTo(email).get(1);
        reset(first, NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));
        reset(second, NEW_PASSWORD).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM identity.password_reset_link WHERE user_id = ? AND revoked_at IS NOT NULL""",
                Long.class, userId)).isEqualTo(1);
    }

    @Test
    void aPasswordChangedWhileSignedInEndsTheLinkMailedBeforeIt() throws Exception {
        String email = unique("changed");
        UUID userId = customerAccount(email, "ACTIVE", "ACTIVE", "CUSTOMER", true);
        requestLink(email).andExpect(status().isAccepted());
        String token = onlyLinkSentTo(email);

        identities.changePassword(new ChangePasswordCommand(userId, null, OLD_PASSWORD, NEW_PASSWORD, false));

        reset(token, NEW_PASSWORD + "x").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));
        assertThat(passwordEncoder.matches(NEW_PASSWORD, jdbc.queryForObject(
                "SELECT password_hash FROM identity.app_user WHERE id = ?", String.class, userId))).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM identity.password_reset_link WHERE user_id = ? AND revoked_at IS NOT NULL""",
                Long.class, userId)).isEqualTo(1);
    }

    @Test
    void anExpiredOrForgedLinkIsRefusedAlike() throws Exception {
        String email = unique("expired");
        UUID userId = customerAccount(email, "ACTIVE", "ACTIVE", "CUSTOMER", true);
        requestLink(email).andExpect(status().isAccepted());
        String token = onlyLinkSentTo(email);
        write("""
                UPDATE identity.password_reset_link
                SET issued_at = issued_at - interval '2 hours', expires_at = expires_at - interval '2 hours'
                WHERE user_id = ?""", userId);
        reset(token, NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));
        reset("A".repeat(64), NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));
        reset("not-a-token", NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PASSWORD_RESET_INVALID"));
        requestLink("not an address").andExpect(status().isBadRequest());
    }

    private ResultActions requestLink(String email) throws Exception {
        return mvc.perform(post("/api/v1/customers/password-reset-requests").with(request -> {
            request.setRemoteAddr("10.77." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250));
            return request;
        }).contentType("application/json").content("{\"email\":\"" + email + "\"}"));
    }

    private ResultActions reset(String token, String password) throws Exception {
        return mvc.perform(post("/api/v1/customers/password-reset").with(request -> {
            request.setRemoteAddr("10.78." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250));
            return request;
        }).contentType("application/json")
                .content("{\"token\":\"" + token + "\",\"password\":\"" + password + "\"}"));
    }

    /** An account with the given role and status, and (for a customer role) its customer row. */
    private UUID customerAccount(String email, String userStatus, String customerStatus, String role,
                                 boolean hasPassword) {
        UUID userId = Identifiers.newId();
        write("""
                INSERT INTO identity.app_user(id, username, email, password_hash, full_name, status, version, created_at)
                VALUES (?, ?, ?, ?, 'Reset Contact', ?, 0, now())""",
                userId, email, email, hasPassword ? passwordEncoder.encode(OLD_PASSWORD) : null, userStatus);
        write("""
                INSERT INTO identity.user_role(id, user_id, role_id, version, created_at)
                SELECT ?, ?, id, 0, now() FROM identity.app_role WHERE code = ?""", Identifiers.newId(), userId, role);
        if (customerStatus != null) {
            write("""
                    INSERT INTO customer.customer(id, user_id, full_name, email, status, version, created_at)
                    VALUES (?, ?, 'Reset Co', ?, ?, 0, now())""", Identifiers.newId(), userId, email, customerStatus);
        }
        return userId;
    }

    private long liveSessions(UUID userId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM identity.user_session
                WHERE user_id = ? AND revoked_at IS NULL AND expires_at > now()""", Long.class, userId);
    }

    private String onlyLinkSentTo(String email) {
        Await.until("the reset mail to " + email, Duration.ofSeconds(10), () -> !linksSentTo(email).isEmpty());
        List<String> links = linksSentTo(email);
        assertThat(links).hasSize(1);
        return links.get(0);
    }

    private List<String> linksSentTo(String email) {
        return mail.sentTo(email).stream().map(Email::text).map(LINK::matcher).filter(Matcher::find)
                .map(found -> found.group(1)).toList();
    }

    /** The envelope's own clock reading is the one part of the answer that differs by design. */
    private static String withoutTimestamp(String body) {
        return body.replaceAll("\"timestamp\":\"[^\"]*\"", "\"timestamp\":\"\"");
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }

    private static String sha256(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    /** The test's own rows, committed: outside a transaction the connection (auto-commit off) would discard them. */
    private void write(String sql, Object... args) {
        tx.executeWithoutResult(status -> jdbc.update(sql, args));
    }
}
