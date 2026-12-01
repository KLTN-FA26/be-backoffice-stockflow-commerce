package com.stockflow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The deployed environment gets what the application needs to do its core flows. {@code deploy/docker-compose.yml}
 * lists the application's variables one by one, so a variable the application reads but the compose file does not pass
 * is silently empty on the server (audit of #109: B2B onboarding answered 503 on the VPS). The same goes for the
 * proxy in front of it: an nginx timeout shorter than an answer cuts it off with nothing in the application's log.
 */
class DeployConfigurationTest {

    @Test
    @DisplayName("the deploy compose file requires PORTAL_ACTIVATION_URL: without it no customer can be created")
    void theActivationAddressIsRequiredOnTheServer() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);

        assertThat(application).as("the application reads it").contains("${PORTAL_ACTIVATION_URL:");
        assertThat(compose).as("compose passes it, refusing a missing or empty value")
                .contains("PORTAL_ACTIVATION_URL: ${PORTAL_ACTIVATION_URL:?");
    }

    @Test
    @DisplayName("the server records with Flight Recorder into /tmp: a path the JVM cannot write stops it from starting")
    void flightRecorderWritesWhereTheJvmCanAlwaysWrite() throws Exception {
        // A JFR file or repository the JVM cannot write fails the VM at startup ("Failure when starting JFR"), and a
        // rollback inherits the same JAVA_OPTS. /tmp is writable by the image's unprivileged user in every image.
        String compose = read("deploy/docker-compose.yml");
        Matcher flags = Pattern.compile("(?m)^\\s*-XX:StartFlightRecording=(\\S+)$").matcher(compose);
        assertThat(flags.find()).as("deploy/docker-compose.yml starts a recording").isTrue();
        assertThat(flags.group(1)).as("bounded, dumped on exit, under /tmp")
                .contains("disk=true", "maxage=", "maxsize=", "dumponexit=true", "filename=/tmp/")
                .doesNotContain("repository=");
        assertThat(compose).as("no repository moved out of /tmp").doesNotContain("FlightRecorderOptions");
    }

    @Test
    @DisplayName("the assistant's settings reach the server, each with application.yml's own default: the compose file "
            + "listed none of them, so a key set in .env never reached the application (02/12)")
    void theAssistantSettingsReachTheServer() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        String example = Files.readString(Path.of("deploy/.env.example"), StandardCharsets.UTF_8);

        for (String variable : java.util.List.of("ASSISTANT_ENABLED", "ASSISTANT_PROVIDER", "ASSISTANT_MODEL",
                "ANTHROPIC_API_KEY", "ASSISTANT_DAILY_LIMIT", "ASSISTANT_PSEUDONYMISE_CUSTOMERS",
                "ASSISTANT_DIGEST_ENABLED", "ASSISTANT_DIGEST_CRON", "ASSISTANT_WATCH_ENABLED")) {
            java.util.regex.Matcher read = java.util.regex.Pattern
                    .compile("\\$\\{" + variable + ":([^}]*)}").matcher(application);
            assertThat(read.find()).as("the application reads %s", variable).isTrue();
            // An unset variable reaches Spring as "" through compose: the fallback must be the application's own.
            assertThat(compose).as("compose passes %s with application.yml's default", variable)
                    .contains(variable + ": ${" + variable + ":-" + read.group(1) + "}");
        }
        for (String variable : java.util.List.of("ASSISTANT_ENABLED", "ANTHROPIC_API_KEY", "ASSISTANT_MODEL")) {
            assertThat(example).as(".env.example names %s for whoever sets the server up", variable)
                    .contains("\n" + variable + "=");
        }
    }

    @Test
    @DisplayName("SCRUM-352: the server gets the Resend settings and sends through Resend; a local dev run stays on SMTP")
    void theResendSettingsReachTheServer() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        String dev = Files.readString(Path.of("src/main/resources/application-dev.yml"), StandardCharsets.UTF_8);

        for (String variable : java.util.List.of("RESEND_API_KEY", "RESEND_FROM", "RESEND_REPLY_TO",
                "RESEND_WEBHOOK_SECRET", "CUSTOMER_EMAIL_ENABLED")) {
            assertThat(compose).as("compose passes %s", variable).contains(variable + ": ${" + variable + ":");
            assertThat(application + dev).as("the application reads %s", variable).contains("${" + variable);
        }
        assertThat(application + dev).as("the application reads EMAIL_PROVIDER").contains("${EMAIL_PROVIDER");
        // A local dev run keeps its SMTP default (Mailpit in the root compose file).
        assertThat(dev).as("dev stays on SMTP unless told to use Resend").contains("provider: ${EMAIL_PROVIDER:smtp}")
                .contains("from: ${RESEND_FROM:${MAIL_FROM:}}");
        // The dev server's stack has no SMTP relay any more (Mailpit removed, PR #363): it sends through Resend only,
        // and the mail health check, which would probe the missing relay, is off.
        assertThat(compose).as("the deployed server sends through Resend").contains("EMAIL_PROVIDER: resend")
                .contains("MAIL_HEALTH_ENABLED: \"false\"");
    }

    @Test
    @DisplayName("nginx lets an assistant answer run for its whole lease, unbuffered; every other location keeps its "
            + "timeouts")
    void theProxyDoesNotCutAnAnswer() throws Exception {
        // nginx refuses a directive given twice in one context, and an include is the same context: a timeout in the
        // shared snippet would make `nginx -t` fail in every location that sets its own.
        assertThat(read("deploy/nginx/snippets/proxy-headers.conf"))
                .doesNotContain("proxy_read_timeout", "proxy_send_timeout", "proxy_connect_timeout");
        assertThat(read("deploy/nginx/snippets/proxy-timeouts.conf")).contains("proxy_read_timeout    60s;");
        for (String template : List.of("deploy/nginx/templates/stockflow.conf.template",
                "deploy/nginx/templates/salesradar.conf.template")) {
            Matcher location = Pattern.compile("location ([^{]+)\\{([^}]*)}").matcher(read(template));
            while (location.find()) {
                if (location.group(2).contains("proxy-headers.conf")) {
                    assertThat(location.group(2)).as("%s, location %s, sets its timeouts", template,
                            location.group(1).strip()).containsAnyOf("proxy-timeouts.conf", "proxy_read_timeout");
                }
            }
        }

        Matcher assistant = Pattern.compile("location /api/v1/assistant/ \\{([^}]*)}")
                .matcher(read("deploy/nginx/templates/stockflow.conf.template"));
        assertThat(assistant.find()).as("the assistant has a location of its own").isTrue();
        assertThat(assistant.group(1)).contains("proxy_read_timeout    900s;", "proxy_buffering off;",
                "proxy_cache off;");
        assertThat(read("src/main/resources/application.yml")).as("900 s is the assistant's answer lease")
                .contains("answer-lease: PT15M");
    }

    @Test
    @DisplayName("requests do not run on virtual threads: on Java 21 a pinned carrier deadlocked the server (28/11)")
    void requestsRunOnPlatformThreads() throws Exception {
        // On Java 21 a virtual thread inside a synchronized block pins its carrier; the VPS has 2 cores. Three
        // requests building Jackson serializers at once (synchronized SerializerCache, then a Kotlin reflection lock
        // held by an unmounted virtual thread) hung the API for two hours. Turn this back on only on JDK 24 or later
        // (JEP 491), where synchronized no longer pins.
        String application = read("src/main/resources/application.yml");
        Matcher virtual = Pattern.compile("(?m)^  threads:\\n    virtual:\\n      enabled: (\\w+)").matcher(application);
        assertThat(virtual.find()).as("application.yml sets spring.threads.virtual.enabled").isTrue();
        assertThat(virtual.group(1)).as("spring.threads.virtual.enabled").isEqualTo("false");
        for (String profile : List.of("application-dev.yml", "application-prod.yml")) {
            assertThat(read("src/main/resources/" + profile)).as("%s does not turn it back on", profile)
                    .doesNotContainPattern("(?m)^\\s*virtual:\\s*\\n\\s*enabled:\\s*true");
        }
    }

    private static String read(String path) throws IOException {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("WF-05 E1: the five SELLER_* variables reach the server, with a fallback that keeps a dev server working")
    void theSellerReachesTheServer() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String example = Files.readString(Path.of("deploy/.env.example"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);

        for (String variable : java.util.List.of("SELLER_NAME", "SELLER_TAX_CODE", "SELLER_ADDRESS",
                "SELLER_REPRESENTATIVE", "SELLER_REPRESENTATIVE_TITLE")) {
            assertThat(application).as("the application reads %s, blank by default", variable)
                    .contains("${" + variable + ":}");
            // ":-" and a value: a blank in the server's .env must not reach the application as an empty seller.
            assertThat(compose).as("compose passes %s", variable).containsPattern(variable + ": \\$\\{" + variable
                    + ":-[^}]+}");
            assertThat(example).as(".env.example lists %s", variable).contains("\n" + variable + "=");
        }
    }

    @Test
    @DisplayName("Contract e-signing: the server must have CONTRACT_SIGNING_SECRET (the VPS runs dev, which refuses to "
            + "start without it); the other variables stay optional; all are listed for the operator")
    void contractSigningVariablesReachTheServer() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String example = Files.readString(Path.of("deploy/.env.example"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);

        for (String variable : java.util.List.of("CONTRACT_SIGNING_KEYSTORE", "CONTRACT_SIGNING_KEYSTORE_PASSWORD",
                "CONTRACT_SIGNING_SECRET", "CONTRACT_VERIFICATION_BASE_URL")) {
            // Blank in the application: local and test run on a development default (SigningSecrets refuses elsewhere).
            assertThat(application).as("the application reads %s, blank by default", variable)
                    .contains("${" + variable + ":}");
            assertThat(example).as(".env.example lists %s", variable).contains("\n" + variable + "=");
        }
        for (String optional : java.util.List.of("CONTRACT_SIGNING_KEYSTORE", "CONTRACT_SIGNING_KEYSTORE_PASSWORD",
                "CONTRACT_VERIFICATION_BASE_URL")) {
            assertThat(compose).as("compose passes %s", optional).contains(optional + ": ${" + optional + ":-}");
        }
        assertThat(compose).as("compose refuses a missing or empty secret")
                .contains("CONTRACT_SIGNING_SECRET: ${CONTRACT_SIGNING_SECRET:?");
        assertThat(example + read("deploy/README.md")).as("the operator is told how to make one")
                .contains("openssl rand -base64 48");
        assertThat(read("src/main/resources/application-dev.yml")).as("dev sets no default secret of its own")
                .doesNotContain("CONTRACT_SIGNING_SECRET");
    }

    @Test
    @DisplayName("BE-3: approved print files get the FOGRA39 intent out of the box, on a laptop and on the server alike")
    void theBundledPrintProfileIsTheDefaultEverywhere() throws Exception {
        String compose = Files.readString(Path.of("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String example = Files.readString(Path.of("deploy/.env.example"), StandardCharsets.UTF_8);
        String application = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        String bundled = "classpath:print/icc/ISOcoated_v2_eci.icc";

        assertThat(application).as("a run with no variable set stamps the bundled profile")
                .contains("profile: ${DESIGN_PRINT_ICC_PROFILE:" + bundled + "}");
        // ":-": a blank left in the server's .env must not reach the application, where it means the interim sRGB.
        assertThat(compose).as("compose falls back to the bundled profile")
                .contains("DESIGN_PRINT_ICC_PROFILE: ${DESIGN_PRINT_ICC_PROFILE:-" + bundled + "}");
        for (String variable : java.util.List.of("DESIGN_PRINT_OUTPUT_CONDITION", "DESIGN_PRINT_OUTPUT_INFO")) {
            assertThat(application).as("the application reads %s", variable).contains("${" + variable + ":}");
            assertThat(compose).as("compose passes %s", variable).contains(variable + ": ${" + variable + ":-}");
        }
        for (String variable : java.util.List.of("DESIGN_PRINT_ICC_PROFILE", "DESIGN_PRINT_OUTPUT_CONDITION",
                "DESIGN_PRINT_OUTPUT_INFO")) {
            assertThat(example).as(".env.example lists %s as optional", variable).contains("\n# " + variable + "=");
        }
        assertThat(Files.size(Path.of("src/main/resources/print/icc/ISOcoated_v2_eci.icc")))
                .as("the profile is in the jar, as ECI published it").isEqualTo(1_829_077L);
    }
}
