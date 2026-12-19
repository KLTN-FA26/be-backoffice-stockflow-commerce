package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** 4A-1 (kltn-docs 17 §4.3): a producer of the catalogue - its code, its channel, its standard lead time. */
class ProducerTest {

    private static Producer.Details details(Producer.Channel channel, String email, Integer days) {
        return new Producer.Details("  Xuong in Minh Phat  ", " Chi Lan ", "0901234567", email, channel, days, null);
    }

    private static ErrorCode code(Throwable thrown) {
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("registered ACTIVE, the code upper-cased, the lead time 14 days by default (B44)")
    void registered() {
        Producer producer = Producer.register(" in-minhphat ", details(Producer.Channel.EMAIL, "don@minhphat.vn", null));
        assertThat(producer.code()).isEqualTo("IN-MINHPHAT");
        assertThat(producer.name()).isEqualTo("Xuong in Minh Phat");
        assertThat(producer.contactName()).isEqualTo("Chi Lan");
        assertThat(producer.standardLeadDays()).isEqualTo(Producer.DEFAULT_LEAD_DAYS);
        assertThat(producer.status()).isEqualTo(Producer.Status.ACTIVE);
        assertThat(producer.takesOrders()).isTrue();
    }

    @Test
    @DisplayName("refused: a code that is not one, no name, e-mail orders with no address, a lead time out of 1-365")
    void refused() {
        assertThatThrownBy(() -> Producer.register("X", details(Producer.Channel.PDF, null, 10)))
                .extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN 1", details(Producer.Channel.PDF, null, 10)))
                .extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN1", new Producer.Details(" ", null, null, null,
                Producer.Channel.PDF, null, null))).extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN1", details(Producer.Channel.EMAIL, null, 10)))
                .as("an order by e-mail needs an address").extracting(ProducerTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN1", details(Producer.Channel.EMAIL, "not-an-address", 10)))
                .extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN1", details(Producer.Channel.PDF, null, 0)))
                .extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Producer.register("IN1", details(Producer.Channel.PDF, null, 366)))
                .extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a PDF producer needs no address; out of use, it takes no new order")
    void pdfAndInactive() {
        Producer producer = Producer.register("XUONG-01", details(Producer.Channel.PDF, null, 21));
        assertThat(producer.email()).isNull();
        assertThat(producer.standardLeadDays()).isEqualTo(21);
        producer.changeStatus(Producer.Status.INACTIVE);
        assertThat(producer.takesOrders()).isFalse();
    }

    @Test
    @DisplayName("the e-mail check accepts and refuses exactly what the regular expression it replaced did")
    void emailShapeAsBefore() {
        Pattern before = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
        String[] fixed = {"don@minhphat.vn", "a@b.c", "a@.b", "a@b.", "@b.c", "a@b", "a@@b.c", "a@b@c.d", "a b@c.d",
                "a@b.c\n", "a@b..c", "a@.b.c", "a.b@c", "a@b.c.d", "\u000Ba@b.c", "a@b\u00A0.c"};
        for (String value : fixed) {
            assertThat(Producer.isEmail(value)).as(value).isEqualTo(before.matcher(value).matches());
        }
        char[] alphabet = {'a', '@', '.', ' ', '\t', '\n', '\u000B', '\f', '\r'};
        Random random = new Random(42);
        for (int n = 0; n < 20_000; n++) {
            StringBuilder value = new StringBuilder();
            for (int i = random.nextInt(10); i > 0; i--) {
                value.append(alphabet[random.nextInt(alphabet.length)]);
            }
            assertThat(Producer.isEmail(value.toString())).as("[%s]", value)
                    .isEqualTo(before.matcher(value).matches());
        }
    }

    @Test
    @DisplayName("a long address of many dots is judged at once (CodeQL java/polynomial-redos)")
    void emailCheckIsLinear() {
        String refused = "!@!." + "!.".repeat(500_000) + "@";
        String accepted = "!@!." + "!.".repeat(500_000) + "!";
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThat(Producer.isEmail(refused)).isFalse();
            assertThat(Producer.isEmail(accepted)).isTrue();
        });
    }

    @Test
    @DisplayName("task 3.5: declaring no print method prints every one; once declared, only those")
    void printMethods() {
        Producer producer = Producer.register("IN1", details(Producer.Channel.PDF, null, 10));
        UUID screen = UUID.randomUUID();
        UUID offset = UUID.randomUUID();
        assertThat(producer.printMethodIds()).isEmpty();
        assertThat(producer.prints(screen)).as("none declared: every method").isTrue();

        producer.declarePrintMethods(Set.of(screen));
        assertThat(producer.printMethodIds()).containsExactly(screen);
        assertThat(producer.prints(screen)).isTrue();
        assertThat(producer.prints(offset)).isFalse();

        producer.declarePrintMethods(Set.of());
        assertThat(producer.prints(offset)).as("declaring none again takes every method").isTrue();

        Set<UUID> withNull = new HashSet<>();
        withNull.add(null);
        assertThatThrownBy(() -> producer.declarePrintMethods(withNull)).extracting(ProducerTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("a producer's own minimum and lead time per method: kept by an ids-only declaration, replaced whole "
            + "by one with figures, its own else the method's in force")
    void printTerms() {
        Producer producer = Producer.register("IN2", details(Producer.Channel.PDF, null, 10));
        UUID screen = UUID.randomUUID();
        UUID offset = UUID.randomUUID();
        Map<UUID, ProducerPrintTerms> stated = new LinkedHashMap<>();
        stated.put(screen, new ProducerPrintTerms(500, null));
        stated.put(offset, null);
        producer.declarePrintMethods(stated);
        assertThat(producer.printMethodIds()).containsExactlyInAnyOrder(screen, offset);
        assertThat(producer.printTermsOf(screen)).isEqualTo(new ProducerPrintTerms(500, null));
        assertThat(producer.printTermsOf(offset)).as("null terms: nothing stated").isEqualTo(ProducerPrintTerms.NONE);
        assertThat(producer.printTermsOf(UUID.randomUUID())).isEqualTo(ProducerPrintTerms.NONE);

        producer.declarePrintMethods(Set.of(screen));
        assertThat(producer.printTermsOf(screen)).as("an ids-only declaration keeps what it states")
                .isEqualTo(new ProducerPrintTerms(500, null));
        assertThat(producer.prints(offset)).isFalse();

        producer.declarePrintMethods(Map.of(screen, new ProducerPrintTerms(null, 3)));
        assertThat(producer.printTermsOf(screen)).isEqualTo(new ProducerPrintTerms(null, 3));

        ProducerPrintTerms effective = producer.printTermsOf(screen).effective(1000, 5);
        assertThat(effective.minOrderQuantity()).as("the method's, it states none").isEqualTo(1000);
        assertThat(effective.leadTimeDays()).as("its own").isEqualTo(3);
        assertThat(ProducerPrintTerms.NONE.effective(null, null)).isEqualTo(ProducerPrintTerms.NONE);
    }

    @Test
    @DisplayName("ck_producer_coordinates_*: an address's point is both coordinates or neither, in range, at 6 places; "
            + "a new address replaces it")
    void addressPoint() {
        Producer producer = Producer.register("IN3", details(Producer.Channel.PDF, null, 10));
        producer.changeAddress(" Lo C5, KCN Amata ", new BigDecimal("10.9570004"), new BigDecimal("106.874"));
        assertThat(producer.address()).isEqualTo("Lo C5, KCN Amata");
        assertThat(producer.latitude()).isEqualTo(new BigDecimal("10.957000"));
        assertThat(producer.longitude()).isEqualTo(new BigDecimal("106.874000"));
        assertThat(producer.routable()).isTrue();

        for (Runnable refused : List.<Runnable>of(
                () -> producer.changeAddress("X", new BigDecimal("10"), null),
                () -> producer.changeAddress("X", null, new BigDecimal("106")),
                () -> producer.changeAddress("X", new BigDecimal("90.000001"), new BigDecimal("0")),
                () -> producer.changeAddress("X", new BigDecimal("-90.5"), new BigDecimal("0")),
                () -> producer.changeAddress("X", new BigDecimal("0"), new BigDecimal("180.1")),
                () -> producer.changeAddress("X", new BigDecimal("0"), new BigDecimal("-181")),
                () -> producer.changeAddress(" ", new BigDecimal("10"), new BigDecimal("106")))) {
            assertThatThrownBy(refused::run).extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThat(producer.address()).as("a refused change changes nothing").isEqualTo("Lo C5, KCN Amata");
        assertThat(producer.latitude()).isEqualTo(new BigDecimal("10.957000"));

        producer.changeAddress("Bien gioi", new BigDecimal("-90"), new BigDecimal("180"));
        assertThat(producer.latitude()).isEqualByComparingTo("-90");
        producer.changeAddress("No point", null, null);
        assertThat(producer.latitude()).as("a new address replaces the point").isNull();
        assertThat(producer.longitude()).isNull();
    }

    @Test
    @DisplayName("ck_producer_print_method_*: a minimum of at least 1 piece, a lead time of 1 to 365 days")
    void printTermsRange() {
        for (Runnable refused : List.<Runnable>of(() -> new ProducerPrintTerms(0, null),
                () -> new ProducerPrintTerms(-3, null), () -> new ProducerPrintTerms(null, 0),
                () -> new ProducerPrintTerms(null, 366))) {
            assertThatThrownBy(refused::run).extracting(ProducerTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThat(new ProducerPrintTerms(1, 365).leadTimeDays()).isEqualTo(365);
    }
}
