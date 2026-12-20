package com.stockflow.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.CurrentUserProvider;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

class IdempotencyFilterTest {
    /**
     * Review of #195 (N3): a provider webhook carries its own idempotency and caps its body as it reads it, so this
     * filter neither buffers nor stores it - even with an Idempotency-Key - and the handler reads the stream itself.
     */
    @Test
    void aWebhookIsPassedThroughUnbufferedAndUnstored() throws Exception {
        var store = mock(IdempotencyStore.class);
        var users = mock(CurrentUserProvider.class);
        var request = new MockHttpServletRequest("POST", "/api/v1/notifications/webhooks/resend");
        request.addHeader("Idempotency-Key", "a-client-header-on-a-webhook");
        request.setContentType("application/json");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        var handled = new java.util.concurrent.atomic.AtomicReference<jakarta.servlet.ServletRequest>();
        new IdempotencyFilter(store, users, new ObjectMapper(), Clock.systemUTC())
                .doFilter(request, new MockHttpServletResponse(), (req, res) -> handled.set(req));
        assertThat(handled.get()).as("the request as it came, not a buffered copy").isSameAs(request);
        org.mockito.Mockito.verifyNoInteractions(store);
    }

    @Test
    void replayPreservesVietnameseJsonBytesAndDoesNotInvokeTheHandler() throws Exception {
        var store = mock(IdempotencyStore.class);
        var users = mock(CurrentUserProvider.class);
        when(users.current()).thenReturn(Optional.empty());
        var request = new MockHttpServletRequest("POST", "/api/v1/purchase-orders");
        request.addHeader("Idempotency-Key", "po-vietnamese-replay");
        request.setContentType("application/json");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        String body = "{\"name\":\"Nhà cung cấp\",\"description\":\"Ghế kiểm thử\"}";
        String fingerprint =
                IdempotencyKeys.fingerprint(
                        "POST", request.getRequestURI(), request.getContentAsByteArray());
        when(store.beginIfAbsent(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(
                        Optional.of(
                                new IdempotencyRecord(
                                        "po-vietnamese-replay",
                                        "anonymous",
                                        fingerprint,
                                        IdempotencyRecord.Status.COMPLETED,
                                        201,
                                        body,
                                        Instant.EPOCH,
                                        Instant.MAX)));
        var response = new MockHttpServletResponse();
        new IdempotencyFilter(store, users, new ObjectMapper(), Clock.systemUTC())
                .doFilter(
                        request,
                        response,
                        (req, res) -> {
                            throw new AssertionError("A replay must not execute the handler");
                        });
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getHeader("Idempotency-Replayed")).isEqualTo("true");
        assertThat(response.getCharacterEncoding()).isEqualTo("UTF-8");
        assertThat(response.getContentAsByteArray())
                .isEqualTo(body.getBytes(StandardCharsets.UTF_8));
        assertThat(
                        new ObjectMapper()
                                .readTree(response.getContentAsByteArray())
                                .get("name")
                                .asText())
                .isEqualTo("Nhà cung cấp");
    }

    /**
     * Live run 20/12: a load's document pack printed with an Idempotency-Key. The PDF holds NUL bytes PostgreSQL
     * refuses in a text column, so storing it failed after the file was sent and logged a 500. A body that is neither
     * empty nor JSON is not stored: the claim is released and the client gets the file byte for byte.
     */
    @Test
    void aPdfIsSentAsProducedAndItsClaimReleasedNotStored() throws Exception {
        var store = mock(IdempotencyStore.class);
        var users = mock(CurrentUserProvider.class);
        when(users.current()).thenReturn(Optional.empty());
        when(store.beginIfAbsent(anyString(), anyString(), anyString(), any(), any())).thenReturn(Optional.empty());
        var request = new MockHttpServletRequest("POST", "/api/v1/fulfillment/loads/abc/document-pack");
        request.addHeader("Idempotency-Key", "print-the-pack");
        byte[] pdf = {'%', 'P', 'D', 'F', '-', '1', '.', '6', 0x00, (byte) 0xE2, (byte) 0xE3, 0x00, '\n'};
        var response = new MockHttpServletResponse();

        new IdempotencyFilter(store, users, new ObjectMapper(), Clock.systemUTC())
                .doFilter(request, response, (req, res) -> {
                    res.setContentType("application/pdf");
                    res.getOutputStream().write(pdf);
                });

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).isEqualTo("application/pdf");
        assertThat(response.getContentAsByteArray()).isEqualTo(pdf);
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never())
                .complete(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt(), any(), any());
        org.mockito.Mockito.verify(store).abandon("print-the-pack", "anonymous");
    }

    /** The rule above keeps every JSON answer (any charset, a {@code +json} type) and an empty one stored as before. */
    @Test
    void jsonAndEmptyBodiesAreStillStored() throws Exception {
        for (String[] answer : new String[][] {
                {"application/json;charset=UTF-8", "{\"id\":\"x\"}"},
                {"application/problem+json", "{\"title\":\"t\"}"},
                {null, ""}}) {
            var store = mock(IdempotencyStore.class);
            var users = mock(CurrentUserProvider.class);
            when(users.current()).thenReturn(Optional.empty());
            when(store.beginIfAbsent(anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(Optional.empty());
            var request = new MockHttpServletRequest("POST", "/api/v1/orders");
            request.addHeader("Idempotency-Key", "a-json-write");
            request.setContentType("application/json");
            request.setContent("{}".getBytes(StandardCharsets.UTF_8));

            new IdempotencyFilter(store, users, new ObjectMapper(), Clock.systemUTC())
                    .doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                        ((jakarta.servlet.http.HttpServletResponse) res).setStatus(201);
                        if (answer[0] != null) {
                            res.setContentType(answer[0]);
                            res.getOutputStream().write(answer[1].getBytes(StandardCharsets.UTF_8));
                        }
                    });

            org.mockito.Mockito.verify(store)
                    .complete(org.mockito.ArgumentMatchers.eq("a-json-write"), anyString(),
                            org.mockito.ArgumentMatchers.eq(201), org.mockito.ArgumentMatchers.eq(answer[1]), any());
            org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).abandon(anyString(), anyString());
        }
    }

    /**
     * A route capped by RequestBodyLimitFilter (a design document): the body overflows while this filter buffers it to
     * fingerprint the request, and the answer is 413 before any claim is taken - not a 500, and not a stored outcome.
     */
    @Test
    void aCappedBodyOverflowingWhileBufferedIsTooLargeAndClaimsNothing() throws Exception {
        var store = mock(IdempotencyStore.class);
        var users = mock(CurrentUserProvider.class);
        when(users.current()).thenReturn(Optional.empty());
        var limits = new com.stockflow.common.web.RequestBodyLimitFilter(
                new com.stockflow.common.web.RequestBodyLimitProperties(java.util.List.of(
                        new com.stockflow.common.web.RequestBodyLimitProperties.Limit(
                                "PUT", "/api/v1/designs/{id}/document", 4))),
                new ObjectMapper().findAndRegisterModules(),
                new com.stockflow.common.i18n.Messages(new org.springframework.context.support.StaticMessageSource()));
        var request = new MockHttpServletRequest("PUT", "/api/v1/designs/abc/document") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }
        };
        request.addHeader("Idempotency-Key", "a-design-document-save");
        request.setContentType("application/json");
        request.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();

        new org.springframework.mock.web.MockFilterChain(
                new jakarta.servlet.http.HttpServlet() {
                    @Override
                    protected void service(jakarta.servlet.http.HttpServletRequest req,
                                           jakarta.servlet.http.HttpServletResponse res) {
                        throw new AssertionError("The handler must not run");
                    }
                },
                limits,
                new IdempotencyFilter(store, users, new ObjectMapper().findAndRegisterModules(), Clock.systemUTC()))
                .doFilter(request, response);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("REQUEST_BODY_TOO_LARGE");
        org.mockito.Mockito.verifyNoInteractions(store);
    }
}
