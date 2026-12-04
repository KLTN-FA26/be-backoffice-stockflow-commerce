package com.stockflow.support;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Grants a seeded permission to roles for a test, as an administrator would in the role matrix: the rows, the role
 * advanced in the same transaction, and after commit the role's version pointer in Redis moved to the new version, so
 * the cached grants of the role's holders are read again (ADR-0008).
 *
 * <p>For a permission the migrations grant to no role but SYSTEM_ADMIN on purpose, such as {@code assistant-mcp:CREATE}
 * (opt-in, AQ-17). The grant stays for the rest of the test context, like any other test data; a role that already
 * holds it is left as it is.</p>
 *
 * <p><b>Why the pointer is moved here.</b> {@code RoleAuthorizationCache} reads a role's version from a Redis hash
 * ({@code ...authz:role-versions}, 60-second TTL), not from {@code app_role}; the identity service moves it after
 * commit ({@code publishVersion}). Advancing {@code app_role.version} alone is therefore not seen while the pointer
 * lives: a test that ran less than a minute earlier in the same context and resolved the role leaves the pointer on
 * the old version, and the holders keep the grants cached under it - the new permission is refused with a 403. That
 * is what happened to the MCP tests once {@code RoleScreensPermissionsIntegrationTest} (which resolves SALES_STAFF)
 * started running just before them. The script is the cache's own compare-and-set: the pointer only moves forward.</p>
 */
public final class RoleGrants {

    /** {@code HSET field value} where the stored value is absent or lower, as {@code RoleAuthorizationCache} does. */
    private static final RedisScript<Long> ADVANCE_VERSION = RedisScript.of("""
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if (not current) or tonumber(current) < tonumber(ARGV[2]) then
              redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            end
            return 1
            """, Long.class);

    private RoleGrants() {
    }

    public static void grant(JdbcTemplate jdbc, TransactionTemplate tx, StringRedisTemplate redis,
                             String permissionCode, String... roleCodes) {
        Map<String, Long> advanced = new LinkedHashMap<>();
        tx.executeWithoutResult(status -> {
            for (String role : roleCodes) {
                int added = jdbc.update("""
                        INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
                        SELECT gen_random_uuid(), role.id, permission.id, 0, NOW(), 'test'
                        FROM identity.app_role role, identity.permission permission
                        WHERE role.code = ? AND permission.code = ?
                        ON CONFLICT (role_id, permission_id) DO NOTHING""", role, permissionCode);
                if (added > 0) {
                    advanced.put(role, jdbc.queryForObject(
                            "UPDATE identity.app_role SET version = version + 1 WHERE code = ? RETURNING version",
                            Long.class, role));
                }
            }
        });
        // After commit, as the identity service publishes a grant change. No pointer yet means the next lookup reads
        // every version from the database, which already holds the new one.
        for (String pointer : redis.keys("*authz:role-versions")) {
            advanced.forEach((role, version) ->
                    redis.execute(ADVANCE_VERSION, List.of(pointer), role, String.valueOf(version)));
        }
    }
}
