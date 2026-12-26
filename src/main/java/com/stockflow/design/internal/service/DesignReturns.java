package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.entity.DesignDecisionIssueJpaEntity;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionIssueJpaRepository;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * A design returned to its customer, by Sales ({@code SALES_RETURNED}) or by the coordinator ({@code RETURNED}): the
 * same note, the same structured issues and the same optional suggested print method at both steps (design-3d-print
 * plan §4.3, §10.1 V6, §11.2 rule 2, §11.3). Staff never change the print method themselves: the files were rendered by
 * the customer's studio under the method they chose, and only the studio can render them again - so a return suggests
 * another method, offered on the design's template, and the customer takes it with one click
 * ({@code POST /designs/{id}/print-choice}).
 *
 * <p>Each rule is checked here as {@code design_decision_issue}'s and {@code design_decision}'s CHECKs check it again
 * (data design c13, i3).</p>
 */
@Component
public class DesignReturns {

    /** The longest note, as the design keeps it ({@code design_draft.review_notes}). */
    static final int NOTE_MAX = 2000;
    /** The most issues a return names. */
    static final int ISSUES_MAX = 50;
    static final int ISSUE_NOTE_MAX = 500;
    static final int ELEMENT_MAX = 100;
    private static final Pattern RULE = Pattern.compile("[A-Z][A-Z0-9_]{1,39}");
    /** The print areas an issue may name ({@code ck_design_decision_issue_surface}). */
    static final Set<String> SURFACES = Set.of("BODY", "FRONT", "BACK", "LEFT", "RIGHT", "TOP", "BOTTOM");

    /**
     * One thing to fix: the rule broken ({@code COLOR_COUNT_EXCEEDED}, {@code ON_SEAM}, ..., {@code OTHER}), the print
     * area and the element it is about - none for the whole design, an element only on an area - and a note.
     */
    public record Issue(String rule, String surfaceCode, String elementId, String note) {
    }

    /** What a return says: its note, the issues, and another print method and layout to use, both or neither. */
    public record Note(String note, List<Issue> issues, String suggestedPrintMethodCode, String suggestedPrintLayout) {
        public Note {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    private final DesignDecisionJpaRepository decisions;
    private final DesignDecisionIssueJpaRepository issues;
    private final PrintRules printRules;

    DesignReturns(DesignDecisionJpaRepository decisions, DesignDecisionIssueJpaRepository issues,
                  PrintRules printRules) {
        this.decisions = decisions;
        this.issues = issues;
        this.printRules = printRules;
    }

    /**
     * {@code note} as stored, checked before anything is locked: a note of 1 to {@value #NOTE_MAX} characters; at most
     * {@value #ISSUES_MAX} issues, each with a rule in upper case, a known print area if any, an element only on an
     * area, a note of at most {@value #ISSUE_NOTE_MAX}; a suggested method with its layout.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} naming the field ({@code notes}, {@code issues[i].rule},
     *         {@code issues[i].surfaceCode}, {@code issues[i].elementId}, {@code issues[i].note},
     *         {@code suggestedPrintLayout})
     */
    static Note checked(Note asked) {
        String note = asked == null || asked.note() == null ? "" : asked.note().strip();
        if (note.isEmpty() || note.length() > NOTE_MAX) {
            throw invalid("notes", "A design is returned with a reason of 1 to " + NOTE_MAX + " characters");
        }
        List<Issue> given = asked.issues();
        if (given.size() > ISSUES_MAX) {
            throw invalid("issues", "A return names at most " + ISSUES_MAX + " issues");
        }
        List<Issue> kept = new ArrayList<>();
        for (int i = 0; i < given.size(); i++) {
            Issue issue = given.get(i);
            String at = "issues[" + i + "].";
            if (issue == null || issue.rule() == null || !RULE.matcher(issue.rule().strip()).matches()) {
                throw invalid(at + "rule", "A rule is a code in upper case, such as COLOR_COUNT_EXCEEDED or OTHER");
            }
            String surface = blankToNull(issue.surfaceCode());
            String element = blankToNull(issue.elementId());
            String issueNote = blankToNull(issue.note());
            if (surface != null && !SURFACES.contains(surface)) {
                throw invalid(at + "surfaceCode", "A print area is one of " + SURFACES);
            }
            if (element != null && (surface == null || element.length() > ELEMENT_MAX)) {
                throw invalid(at + "elementId", "An element is named on its print area, in at most " + ELEMENT_MAX
                        + " characters");
            }
            if (issueNote != null && issueNote.length() > ISSUE_NOTE_MAX) {
                throw invalid(at + "note", "A note on an issue is at most " + ISSUE_NOTE_MAX + " characters");
            }
            kept.add(new Issue(issue.rule().strip(), surface, element, issueNote));
        }
        String method = blankToNull(asked.suggestedPrintMethodCode());
        String layout = blankToNull(asked.suggestedPrintLayout());
        if ((method == null) != (layout == null)) {
            throw invalid("suggestedPrintLayout", "A suggested print method goes with its layout");
        }
        return new Note(note, kept, method, layout);
    }

    /**
     * The suggestion, if any, is offered on the design's template now: the customer can take it as it is.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} on {@code suggestedPrintMethodCode}
     */
    void requireSuggestionOffered(DesignDraftJpaEntity draft, Note note) {
        if (note.suggestedPrintMethodCode() != null && printRules.effective(draft.getTemplateId(),
                note.suggestedPrintMethodCode(), note.suggestedPrintLayout()).isEmpty()) {
            throw invalid("suggestedPrintMethodCode", "The print method " + note.suggestedPrintMethodCode() + " in "
                    + note.suggestedPrintLayout() + " is not offered for this design's template");
        }
    }

    /** The return in the design's history, with its suggestion, and each issue in order after it. */
    DesignDecisionJpaEntity record(DesignDraftJpaEntity draft, java.util.UUID actor, DesignDecisionType type,
                                   Note note) {
        DesignDecisionJpaEntity decision = decisions.saveAndFlush(new DesignDecisionJpaEntity(draft, actor, type.name(),
                note.note(), note.suggestedPrintMethodCode(), note.suggestedPrintLayout()));
        List<DesignDecisionIssueJpaEntity> rows = new ArrayList<>();
        for (int i = 0; i < note.issues().size(); i++) {
            Issue issue = note.issues().get(i);
            rows.add(new DesignDecisionIssueJpaEntity(decision.getId(), i, type, issue.rule(), issue.surfaceCode(),
                    issue.elementId(), issue.note()));
        }
        issues.saveAll(rows);
        return decision;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BusinessException invalid(String field, String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(new FieldError(field, message, "DesignReturn")));
    }
}
