package com.stockflow.order.internal.service;

import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.SignatureStamps;
import com.stockflow.order.internal.domain.ContractSignatures.Method;
import com.stockflow.order.internal.domain.ContractSignatures.Signature;
import com.stockflow.order.internal.service.signing.CertificatePage;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;

/**
 * The copy of a signed contract made to be read and printed (owner decision of 2026-12-05, option A): the paper as it
 * was sent, with a "ĐÃ KÝ" stamp in the signature room of each party that signed electronically, then the certificate
 * page exactly as the signed file carries it. The signed file itself - PAdES-signed, the legal original - is never
 * touched; this copy is a new file beside it. Since the copy carries the certificate page and its QR code, the public
 * file check accepts the copy's SHA-256 as well, and says it is the copy ({@link ContractSigning#check}).
 *
 * <p>Who gets a stamp, from the evidence of each party ({@link Signature#method()}):</p>
 * <ul>
 *   <li>the customer by a one-time code (OTP): a stamp that says so - "ĐÃ KÝ BẰNG OTP", who, the day and time, and
 *       the masked address the code went to (the evidence records the e-mail address; the code is mailed);</li>
 *   <li>the company with the system's certificate (SYSTEM): "ĐÃ KÝ", who, the day and time;</li>
 *   <li>a party that signed by sending a file (UPLOAD) or whose paper staff recorded (STAFF_RECORDED): none. Their
 *       signature is in that file, drawn or scanned by hand or made by their own tool, and a stamp over the sent paper
 *       would stand in for a signature this copy does not show. A contract recorded by staff (both sides
 *       STAFF_RECORDED) therefore has no copy: its signed file is the paper both signed, shown as it is.</li>
 * </ul>
 * <p>The certificate page appended is the company's evidence's own ({@link Signature#certificatePageKey()}), added the
 * way the signed file got it ({@link CertificatePage#append}).</p>
 */
@Component
class ContractStamps {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(VIETNAM);

    private final SignatureStamps stamps;
    private final CertificatePage certificatePage;

    ContractStamps(SignatureStamps stamps, CertificatePage certificatePage) {
        this.stamps = stamps;
        this.certificatePage = certificatePage;
    }

    /** Whether either party gets a stamp: without one, the signed file is what is shown. */
    static boolean applies(Signature customer, Signature company) {
        return !of(DocumentParts.bundle(), customer, company).isEmpty();
    }

    /**
     * The copy: {@code sent} stamped, then {@code page}; empty when no party gets a stamp, or the paper has no marked
     * signature rooms (sent before they were marked) - the signed file is then shown as it is.
     */
    Optional<byte[]> copy(byte[] sent, byte[] page, Signature customer, Signature company) {
        Map<Integer, SignatureStamps.Stamp> byBlock = of(DocumentParts.bundle(), customer, company);
        if (byBlock.isEmpty()) {
            return Optional.empty();
        }
        return stamps.stamp(sent, byBlock).map(stamped -> certificatePage.append(stamped, page));
    }

    /** The stamps of the two signature blocks, by the block's index ({@link SalesContractDocument#SELLER_BLOCK}). */
    static Map<Integer, SignatureStamps.Stamp> of(ResourceBundle t, Signature customer, Signature company) {
        Map<Integer, SignatureStamps.Stamp> byBlock = new LinkedHashMap<>();
        if (company != null && company.method() == Method.SYSTEM) {
            byBlock.put(SalesContractDocument.SELLER_BLOCK, new SignatureStamps.Stamp(
                    t.getString("contract.stamp.signed"), lines(t, company, null)));
        }
        if (customer != null && customer.method() == Method.OTP) {
            byBlock.put(SalesContractDocument.BUYER_BLOCK, new SignatureStamps.Stamp(
                    t.getString("contract.stamp.signedOtp"), lines(t, customer, masked(customer.email()))));
        }
        return byBlock;
    }

    private static List<SignatureStamps.Line> lines(ResourceBundle t, Signature signature, String codeTo) {
        List<SignatureStamps.Line> lines = new ArrayList<>();
        lines.add(new SignatureStamps.Line(t.getString("contract.stamp.by"), signature.signerName()));
        lines.add(new SignatureStamps.Line(t.getString("contract.stamp.on"), WHEN.format(signature.signedAt())));
        if (codeTo != null) {
            lines.add(new SignatureStamps.Line(t.getString("contract.stamp.codeTo"), codeTo));
        }
        return lines;
    }

    /**
     * An e-mail address with all of its name but the first letter hidden, as a page any reader of the copy holds may
     * show it: "p•••@example.com". Null for none.
     */
    static String masked(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String address = email.strip();
        int at = address.indexOf('@');
        if (at <= 0) {
            return address.charAt(0) + "•••";
        }
        return address.charAt(0) + "•••" + address.substring(at);
    }
}
