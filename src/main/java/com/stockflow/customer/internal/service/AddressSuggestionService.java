package com.stockflow.customer.internal.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Address suggestions while someone types an address (kltn-docs 18 BR-13): a helper, never a gate.
 *
 * <p>Whatever goes wrong - no key, Goong down, slow, refusing, answering nonsense - the answer is "no suggestion",
 * logged at WARN, and the person types the address by hand as before: no error reaches them (the users include elderly
 * staff and customers; a red toast while typing an address helps nobody). Nothing here turns text into a point: a
 * point comes only from a suggestion the person picked, because a blind lookup of an ambiguous address answers a wrong
 * place silently ("Lô CN3 KCN Quang Minh" lands in Hưng Yên, not Mê Linh).</p>
 *
 * <p>Calls go through {@link GoongClient}, a separate bean, so that its cache applies (a call to oneself bypasses the
 * proxy) and so that a failure, thrown there, is never cached.</p>
 */
@Service
public class AddressSuggestionService {

    /** 18 BR-13: suggestions from the third character typed. */
    public static final int MIN_QUERY_LENGTH = 3;
    public static final int MAX_QUERY_LENGTH = 200;

    private static final Logger log = LoggerFactory.getLogger(AddressSuggestionService.class);
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Locale VIETNAMESE = Locale.forLanguageTag("vi");

    private final GoongClient goong;
    private final GoongProperties properties;

    AddressSuggestionService(GoongClient goong, GoongProperties properties) {
        this.goong = goong;
        this.properties = properties;
    }

    /** At most five suggestions; none for fewer than three characters, without a key, or when Goong fails. */
    public List<AddressSuggestion> suggest(String typed) {
        String query = tidy(typed);
        if (query == null || query.length() < MIN_QUERY_LENGTH || !properties.enabled()) {
            return List.of();
        }
        try {
            return goong.autocomplete(query.toLowerCase(VIETNAMESE), query).items();
        } catch (RuntimeException unavailable) {
            log.warn("Goong address suggestions unavailable: {}", describe(unavailable));
            return List.of();
        }
    }

    /** The picked suggestion's address and point; empty when there is none to give (the person types by hand). */
    public Optional<AddressSuggestionPlace> place(String placeId) {
        String id = placeId == null ? null : placeId.strip();
        if (id == null || id.isEmpty() || id.length() > MAX_QUERY_LENGTH || !properties.enabled()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(goong.detail(id)).map(GoongClient.Place::place);
        } catch (RuntimeException unavailable) {
            log.warn("Goong place detail unavailable: {}", describe(unavailable));
            return Optional.empty();
        }
    }

    /**
     * What Goong is asked: trimmed, inner spaces collapsed, NFC (a Vietnamese letter typed as base + combining mark is
     * the same letter), at most 200 characters. Its lower case is the cache key, so "KCN  Quang Minh" and
     * "kcn quang minh" share an entry.
     */
    static String tidy(String typed) {
        if (typed == null) {
            return null;
        }
        String text = SPACES.matcher(Normalizer.normalize(typed, Normalizer.Form.NFC).strip()).replaceAll(" ");
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > MAX_QUERY_LENGTH) {
            text = text.substring(0, MAX_QUERY_LENGTH);
        }
        return text;
    }

    /** Never the exception's message: a client exception's quotes the request URL, the key with it. */
    private static String describe(RuntimeException failure) {
        return failure instanceof GoongClient.GoongUnavailable ? failure.getMessage()
                : failure.getClass().getSimpleName();
    }
}
