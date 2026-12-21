package com.stockflow.chat.internal.service;

import com.stockflow.contracts.PricingRequestCreated;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * A pricing request confirmed from a customer's design request: the request's cards show it
 * ({@link PricingRequestCardAnswers}). After the request's transaction committed, in its own, redelivered until it
 * completes - the request stands whether or not its card could be updated.
 */
@Component
class PricingRequestCardAnswersListener {

    private final PricingRequestCardAnswers answers;

    PricingRequestCardAnswersListener(PricingRequestCardAnswers answers) {
        this.answers = answers;
    }

    @ApplicationModuleListener
    public void on(PricingRequestCreated event) {
        for (QuoteRequestAnswers.RequestCard card : answers.cardsOf(event)) {
            answers.answerCard(event, card);
        }
    }
}
