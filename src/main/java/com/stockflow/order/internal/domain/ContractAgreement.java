package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

/**
 * What a contract says beyond the parties, the goods, the schedule and the payment plan: the article "Thoả thuận khác"
 * (special terms), the three standing terms - penalty, tolerance of a printed run's quantity, warranty - when this
 * contract's differ from the configured ones, and who signs for each side. All of it is optional, and a blank text is no
 * text: {@code null} means "the configured default" for a number and "none" for the rest.
 *
 * <p>The caps are the database's too ({@code ck_sales_contract_penalty_percent} and its siblings): a penalty above 8%
 * would be struck down by a court (Luật Thương mại 2005 Điều 301), a tolerance above 10% is a typing mistake (as the
 * configured one is refused above it), and no warranty runs past three years.</p>
 *
 * @param specialTerms                at most 4000 characters
 * @param penaltyPercent              0 to 8; null = the configured default
 * @param quantityTolerancePercent    0 to 10; null = the configured default
 * @param warrantyMonths              0 to 36; null = the configured default
 * @param shortfallChoiceDays         P7b (14 BR-50, GT-19): the days the customer has to choose on a shortfall card above
 *                                    the threshold ({@code quantityTolerancePercent}, which is that threshold since
 *                                    impl-giao-p7-nguong-dung-sai), 1 to 30. Null only on a contract of before the rule
 *                                    (GT-27): a contract drawn up since is given the standard
 *                                    ({@link #withShortfallTerms}), so null never means "the default" here
 * @param failedDeliveryFeeClause     P7b (14 BR-50): the contract prints the clause charging a redelivery after the
 *                                    customer's failure; null only on a contract of before the rule, as above
 */
public record ContractAgreement(String specialTerms, Integer penaltyPercent, Integer quantityTolerancePercent,
                                Integer warrantyMonths, SellerSigner seller, BuyerSigner buyer,
                                Integer shortfallChoiceDays, Boolean failedDeliveryFeeClause) {

    /** The standard days to choose on a shortfall card (GT-19), and the clause printed unless Sales take it out. */
    public static final int STANDARD_SHORTFALL_CHOICE_DAYS = 7;

    /** Nothing agreed beyond the standard terms. */
    public static final ContractAgreement NONE = new ContractAgreement(null, null, null, null, SellerSigner.NONE,
            BuyerSigner.NONE);

    /** Of before the shortfall terms (GT-27), or an agreement that says nothing of them. */
    public ContractAgreement(String specialTerms, Integer penaltyPercent, Integer quantityTolerancePercent,
                             Integer warrantyMonths, SellerSigner seller, BuyerSigner buyer) {
        this(specialTerms, penaltyPercent, quantityTolerancePercent, warrantyMonths, seller, buyer, null, null);
    }

    /**
     * P7b: the shortfall terms a draft carries - those it has, else the standard ones: 7 days to choose, the fee clause
     * printed. Called when a contract is drawn up or a draft saved, so every contract signed from now on carries them
     * (GT-27 leaves only the contracts of before the rule without).
     */
    public ContractAgreement withShortfallTerms() {
        return new ContractAgreement(specialTerms, penaltyPercent, quantityTolerancePercent, warrantyMonths, seller,
                buyer, shortfallChoiceDays == null ? STANDARD_SHORTFALL_CHOICE_DAYS : shortfallChoiceDays,
                failedDeliveryFeeClause == null ? Boolean.TRUE : failedDeliveryFeeClause);
    }

    /** Whether it is of before the shortfall terms (GT-27): no threshold applied, nothing reduced by itself. */
    public boolean beforeShortfallTerms() {
        return shortfallChoiceDays == null;
    }

    /** The seller's signer: their name and title, and the authorization they sign under when they are not the legal representative. */
    public record SellerSigner(String name, String title, String authorizationRef) {

        public static final SellerSigner NONE = new SellerSigner(null, null, null);

        public SellerSigner {
            name = text(name, 200, "refusal.contract.signer", "Signer name");
            title = text(title, 200, "refusal.contract.signer", "Signer title");
            authorizationRef = text(authorizationRef, 100, "refusal.contract.signerAuthorization",
                    "Authorization reference");
            if (name == null && (title != null || authorizationRef != null)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A signer's title or authorization is "
                        + "recorded with the signer's name").localized("refusal.contract.signerName");
            }
        }

        public boolean isNone() {
            return name == null;
        }
    }

    /** The buyer's signer: their name and title. */
    public record BuyerSigner(String name, String title) {

        public static final BuyerSigner NONE = new BuyerSigner(null, null);

        public BuyerSigner {
            name = text(name, 200, "refusal.contract.signer", "Signer name");
            title = text(title, 200, "refusal.contract.signer", "Signer title");
            if (name == null && title != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A signer's title is recorded with the "
                        + "signer's name").localized("refusal.contract.signerName");
            }
        }

        public boolean isNone() {
            return name == null;
        }
    }

    /** The configured terms a contract starts from, which an override is measured against. */
    public record Standard(int penaltyPercent, int quantityTolerancePercent, int warrantyMonths) { }

    /**
     * L14 / F7 (owner decision 2026-12-03): a signer not named signs as the party's legal representative - the contract
     * is drawn up with them named, and Sales change a signer only when someone else signs under an authorization.
     * A signer already named is kept.
     */
    public ContractAgreement withRepresentatives(ContractParty sellerParty, ContractParty buyerParty) {
        SellerSigner s = seller.isNone() && sellerParty != null
                ? new SellerSigner(sellerParty.representative(), sellerParty.representativeTitle(), null) : seller;
        BuyerSigner b = buyer.isNone() && buyerParty != null
                ? new BuyerSigner(buyerParty.representative(), buyerParty.representativeTitle()) : buyer;
        return new ContractAgreement(specialTerms, penaltyPercent, quantityTolerancePercent, warrantyMonths, s, b,
                shortfallChoiceDays, failedDeliveryFeeClause);
    }

    /**
     * F7: a signer named on a draft has a name and a title - neither is left blank. Stated here for an edit and as
     * {@code ck_sales_contract_signer_titled} on a DRAFT row; a contract sent before the rule keeps what it printed.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} naming the field left blank
     */
    public void requireTitledSigners() {
        if (!seller.isNone() && seller.title() == null) {
            throw untitled("sellerSigner.title");
        }
        if (!buyer.isNone() && buyer.title() == null) {
            throw untitled("buyerSigner.title");
        }
    }

    static BusinessException untitled(String field) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "A signer is named with a name and a title",
                java.util.List.of(com.stockflow.common.api.FieldError.localized(field, "must not be blank", "NotBlank",
                        "refusal.contract.signerTitled"))).localized("refusal.contract.signerTitled");
    }

    /** F7: something on the signers worth a second look; a warning, never a refusal. */
    public record SignerWarning(String field, String code) {
        public static final String TITLE_LOOKS_LIKE_NAME = "TITLE_LOOKS_LIKE_NAME";
        public static final String SELLER_SIGNER_WITHOUT_AUTHORIZATION = "SELLER_SIGNER_WITHOUT_AUTHORIZATION";
    }

    /**
     * F7 / L14: what Sales are warned of - a title that reads like a person's name (the name and the title typed in each
     * other's box: "Văn Minh · Hoàng Minh"), and a seller's signer who is not the legal representative and names no
     * authorization. Read against the parties the contract prints.
     */
    public java.util.List<SignerWarning> signerWarnings(ContractParty sellerParty, ContractParty buyerParty) {
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.stream.Stream.of(seller.name(), buyer.name(),
                        sellerParty == null ? null : sellerParty.representative(),
                        buyerParty == null ? null : buyerParty.representative())
                .filter(java.util.Objects::nonNull).forEach(names::add);
        java.util.List<SignerWarning> warnings = new java.util.ArrayList<>();
        if (looksLikeName(seller.title(), names)) {
            warnings.add(new SignerWarning("sellerSigner.title", SignerWarning.TITLE_LOOKS_LIKE_NAME));
        }
        if (looksLikeName(buyer.title(), names)) {
            warnings.add(new SignerWarning("buyerSigner.title", SignerWarning.TITLE_LOOKS_LIKE_NAME));
        }
        if (!seller.isNone() && seller.authorizationRef() == null && sellerParty != null
                && !sameName(seller.name(), sellerParty.representative())) {
            warnings.add(new SignerWarning("sellerSigner.authorizationRef",
                    SignerWarning.SELLER_SIGNER_WITHOUT_AUTHORIZATION));
        }
        return java.util.List.copyOf(warnings);
    }

    /** Words of a position, without accents, that a title has and a name does not. */
    private static final java.util.List<String> POSITION_WORDS = java.util.List.of("giam doc", "tong", "pho", "truong",
            "chu tich", "ke toan", "quan ly", "dai dien", "uy quyen", "thanh vien", "chu nhiem", "chu doanh nghiep",
            "chu so huu", "chu cua hang", "chu ho", "can bo", "nhan vien", "thu ky", "giam sat", "dieu hanh", "gd",
            "tgd", "pgd", "director", "manager", "ceo", "cfo", "coo", "cto", "president", "chairman", "head",
            "officer", "owner", "representative", "lead", "partner", "secretary", "chief", "executive");

    /**
     * Whether a title reads like a person's name: the same as a name on the contract, or two to five capitalised words
     * of letters with no word of a position in them. A heuristic for a warning: "Giám đốc", "Phó Tổng Giám đốc" and
     * "Director" pass; "Hoàng Minh" does not.
     */
    public static boolean looksLikeName(String title, java.util.List<String> names) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String stripped = title.strip();
        if (names.stream().anyMatch(name -> sameName(name, stripped))) {
            return true;
        }
        String plain = " " + plain(stripped) + " ";
        if (POSITION_WORDS.stream().anyMatch(word -> plain.contains(" " + word + " "))) {
            return false;
        }
        String[] words = stripped.split("\\s+");
        if (words.length < 2 || words.length > 5) {
            return false;
        }
        for (String word : words) {
            if (!Character.isUpperCase(word.codePointAt(0)) || !word.codePoints().allMatch(Character::isLetter)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameName(String a, String b) {
        return a != null && b != null && plain(a).equals(plain(b));
    }

    /** Lower case, accents and đ dropped, spaces single: "Giám  Đốc" reads "giam doc". */
    private static String plain(String text) {
        String lower = text.strip().toLowerCase(java.util.Locale.ROOT).replace('đ', 'd');
        String decomposed = java.text.Normalizer.normalize(lower, java.text.Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{M}+", "").replaceAll("[^a-z0-9]+", " ").strip();
    }

    public ContractAgreement {
        specialTerms = text(specialTerms, 4000, "refusal.contract.specialTerms", "Special terms");
        penaltyPercent = within(penaltyPercent, 0, 8, "refusal.contract.penaltyPercent", "Penalty");
        quantityTolerancePercent = within(quantityTolerancePercent, 0, 10, "refusal.contract.tolerancePercent",
                "Quantity tolerance");
        warrantyMonths = within(warrantyMonths, 0, 36, "refusal.contract.warrantyMonths", "Warranty");
        shortfallChoiceDays = within(shortfallChoiceDays, 1, 30, "refusal.contract.shortfallChoiceDays",
                "Days to choose on a shortfall");
        seller = seller == null ? SellerSigner.NONE : seller;
        buyer = buyer == null ? BuyerSigner.NONE : buyer;
    }

    /**
     * Whether it deviates from the standard terms (QĐ-4): special terms always do, an override only when it differs from
     * the configured default - writing the default down changes nothing. P7b (14 BR-50): so do days to choose on a
     * shortfall other than 7, and a contract that takes the failed-delivery fee clause out - the customer's position
     * changes in both, and a Sales Manager approves it as they approve another tolerance.
     */
    public boolean deviates(Standard standard) {
        return specialTerms != null
                || (penaltyPercent != null && penaltyPercent != standard.penaltyPercent())
                || (quantityTolerancePercent != null
                && quantityTolerancePercent != standard.quantityTolerancePercent())
                || (warrantyMonths != null && warrantyMonths != standard.warrantyMonths())
                || (shortfallChoiceDays != null && shortfallChoiceDays != STANDARD_SHORTFALL_CHOICE_DAYS)
                || Boolean.FALSE.equals(failedDeliveryFeeClause);
    }

    /** The text stripped; null when blank. @throws BusinessException {@code VALIDATION_FAILED} past {@code max} */
    static String text(String value, int max, String key, String what) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > max) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "%s: at most %d characters".formatted(what, max))
                    .localized(key, max);
        }
        return stripped;
    }

    private static Integer within(Integer value, int min, int max, String key, String what) {
        if (value != null && (value < min || value > max)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "%s: a whole number, %d to %d".formatted(what, min,
                    max)).localized(key, min, max);
        }
        return value;
    }
}
