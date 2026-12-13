package com.stockflow.design.internal.repository;

import com.stockflow.product.spi.PrintMethodDesigns;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The design module's answer to {@link PrintMethodDesigns} (design-3d-print plan §3.5, §10.1 V11): one grouped count
 * over the designs by the method code they chose. An archived design no longer uses anything; "waiting for review" is
 * both steps, Sales and the coordinator (plan §11.2 rule 7: an edit of the rule outdates the files of either).
 */
@Component
class PrintMethodDesignsAdapter implements PrintMethodDesigns {

    private final DesignDraftJpaRepository drafts;

    PrintMethodDesignsAdapter(DesignDraftJpaRepository drafts) {
        this.drafts = drafts;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, Usage> countByMethod(Collection<String> methodCodes) {
        if (methodCodes == null || methodCodes.isEmpty()) {
            return Map.of();
        }
        return drafts.printMethodUsage(methodCodes).stream().collect(Collectors.toMap(
                DesignDraftJpaRepository.MethodUsage::getMethodCode,
                usage -> new Usage(usage.getDesigns(), usage.getPending())));
    }
}
