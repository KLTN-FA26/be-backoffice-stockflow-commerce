package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.ContractAgreement;
import com.stockflow.order.internal.domain.ContractParty;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L14 / F7 (owner decision 2026-12-03): a contract is drawn up with the two legal representatives as its signers; Sales
 * change a signer by hand only when someone else signs, a signer is a name with a title, and what looks wrong - a title
 * that reads like a name, a seller's signer without an authorization - is a warning, never a refusal. L16: whether
 * signing is still pending.
 */
class ContractSignerDefaultsTest {

    private static final ContractParty SELLER = new ContractParty("CÔNG TY STOCKFLOW", "0312345678", "TP.HCM",
            "Trần Quốc An", "Giám đốc");
    private static final ContractParty BUYER = new ContractParty("CÔNG TY TRÀ SỮA HOÀNG MINH", "0398765432", "Hà Nội",
            "Võ Hoàng Minh", "Giám đốc");

    @Test
    @DisplayName("drawn up without signers: prefilled with the representatives; a signer named is kept")
    void prefilledWithTheRepresentatives() {
        ContractAgreement drawn = ContractAgreement.NONE.withRepresentatives(SELLER, BUYER);
        assertThat(drawn.seller()).isEqualTo(new ContractAgreement.SellerSigner("Trần Quốc An", "Giám đốc", null));
        assertThat(drawn.buyer()).isEqualTo(new ContractAgreement.BuyerSigner("Võ Hoàng Minh", "Giám đốc"));
        assertThat(drawn.signerWarnings(SELLER, BUYER)).isEmpty();

        ContractAgreement named = new ContractAgreement(null, null, null, null,
                new ContractAgreement.SellerSigner("Lê Văn Bình", "Phó Giám đốc", "UQ-01/2026"), null)
                .withRepresentatives(SELLER, BUYER);
        assertThat(named.seller().name()).isEqualTo("Lê Văn Bình");
        assertThat(named.buyer().name()).isEqualTo("Võ Hoàng Minh");
    }

    @Test
    @DisplayName("an edit: both blank goes back to the representative; one blank is a 400 on that field; a full signer "
            + "is kept as typed (the manual override)")
    void editedSigners() {
        ContractAgreement current = ContractAgreement.NONE.withRepresentatives(SELLER, BUYER);

        ContractAgreement reset = SalesContractService.merged(current, input(
                new SalesContracts.SellerSigner(" ", "", "UQ-1"), new SalesContracts.BuyerSigner("", null)),
                SELLER, BUYER);
        assertThat(reset.seller()).isEqualTo(new ContractAgreement.SellerSigner("Trần Quốc An", "Giám đốc", null));
        assertThat(reset.buyer()).isEqualTo(new ContractAgreement.BuyerSigner("Võ Hoàng Minh", "Giám đốc"));

        assertThat(fieldOf(() -> SalesContractService.merged(current, input(
                new SalesContracts.SellerSigner("Lê Văn Bình", " ", null), null), SELLER, BUYER)))
                .isEqualTo("sellerSigner.title");
        assertThat(fieldOf(() -> SalesContractService.merged(current, input(null,
                new SalesContracts.BuyerSigner(null, "Giám đốc")), SELLER, BUYER)))
                .isEqualTo("buyerSigner.name");

        ContractAgreement typed = SalesContractService.merged(current, input(
                new SalesContracts.SellerSigner("Lê Văn Bình", "Phó Giám đốc", "UQ-01/2026"), null), SELLER, BUYER);
        assertThat(typed.seller()).isEqualTo(new ContractAgreement.SellerSigner("Lê Văn Bình", "Phó Giám đốc",
                "UQ-01/2026"));
        assertThat(typed.signerWarnings(SELLER, BUYER)).isEmpty();
    }

    @Test
    @DisplayName("a signer named without a title is refused on revise, naming the field")
    void requireTitled() {
        ContractAgreement untitled = new ContractAgreement(null, null, null, null, null,
                new ContractAgreement.BuyerSigner("Văn Minh", null));
        assertThat(fieldOf(untitled::requireTitledSigners)).isEqualTo("buyerSigner.title");
        ContractAgreement.NONE.requireTitledSigners();
    }

    @Test
    @DisplayName("warnings, never refusals: the title typed in the name's box ('Văn Minh · Hoàng Minh'), and a seller's "
            + "signer who is not the representative with no authorization")
    void warnings() {
        ContractAgreement swapped = new ContractAgreement(null, null, null, null,
                new ContractAgreement.SellerSigner("Hoàng Minh", "Trần Quốc An", null),
                new ContractAgreement.BuyerSigner("Văn Minh", "Hoàng Minh"));

        assertThat(swapped.signerWarnings(SELLER, BUYER)).containsExactly(
                new ContractAgreement.SignerWarning("sellerSigner.title", "TITLE_LOOKS_LIKE_NAME"),
                new ContractAgreement.SignerWarning("buyerSigner.title", "TITLE_LOOKS_LIKE_NAME"),
                new ContractAgreement.SignerWarning("sellerSigner.authorizationRef",
                        "SELLER_SIGNER_WITHOUT_AUTHORIZATION"));
    }

    @Test
    @DisplayName("a title reads like a name: capitalised words with no word of a position, or a name on the contract")
    void looksLikeName() {
        java.util.List<String> names = java.util.List.of("Trần Quốc An");
        assertThat(ContractAgreement.looksLikeName("Hoàng Minh", names)).isTrue();
        assertThat(ContractAgreement.looksLikeName("trần  quốc AN", names)).isTrue();
        assertThat(ContractAgreement.looksLikeName("Giám đốc", names)).isFalse();
        assertThat(ContractAgreement.looksLikeName("Phó Tổng Giám Đốc", names)).isFalse();
        assertThat(ContractAgreement.looksLikeName("Kế toán trưởng", names)).isFalse();
        assertThat(ContractAgreement.looksLikeName("Director", names)).isFalse();
        assertThat(ContractAgreement.looksLikeName("Chủ Tịch HĐQT", names)).isFalse();
        assertThat(ContractAgreement.looksLikeName(null, names)).isFalse();
    }

    @Test
    @DisplayName("L16: signing is pending while a draft, sent, or signed by the customer only")
    void signingPending() {
        assertThat(SalesContracts.ContractView.signingPending("DRAFT")).isTrue();
        assertThat(SalesContracts.ContractView.signingPending("SENT")).isTrue();
        assertThat(SalesContracts.ContractView.signingPending("CUSTOMER_SIGNED")).isTrue();
        assertThat(SalesContracts.ContractView.signingPending("CHANGES_REQUESTED")).isTrue();
        assertThat(SalesContracts.ContractView.signingPending("SIGNED")).isFalse();
        assertThat(SalesContracts.ContractView.signingPending("COMPLETED")).isFalse();
        assertThat(SalesContracts.ContractView.signingPending("CANCELLED")).isFalse();
    }

    private static SalesContracts.AgreementInput input(SalesContracts.SellerSigner seller,
                                                       SalesContracts.BuyerSigner buyer) {
        return new SalesContracts.AgreementInput(null, null, null, null, seller, buyer);
    }

    private static String fieldOf(Runnable call) {
        try {
            call.run();
        } catch (BusinessException refusal) {
            assertThat(refusal.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            return refusal.fieldErrors().stream().map(FieldError::field).findFirst().orElse(null);
        }
        throw new AssertionError("not refused");
    }

    @Test
    @DisplayName("assertThatThrownBy reads the same refusal")
    void refusalShape() {
        assertThatThrownBy(() -> SalesContractService.merged(ContractAgreement.NONE, input(
                new SalesContracts.SellerSigner("Lê Văn Bình", null, null), null), SELLER, BUYER))
                .isInstanceOf(BusinessException.class);
    }
}
