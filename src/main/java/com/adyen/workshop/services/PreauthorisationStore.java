package com.adyen.workshop.services;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory store for the latest pre-authorised payment, so the modification endpoints
 * (modify-amount, capture, cancel, refund) can default to it. For demo purposes only.
 */
@Component
public class PreauthorisationStore {
    // Prefix of the merchant reference, used to tell pre-authorisations apart from other payments in the webhooks.
    public static final String REFERENCE_PREFIX = "preauth-";

    public record Preauthorisation(String pspReference, Long amountMinorUnits, String currency) {
    }

    private final AtomicReference<Preauthorisation> last = new AtomicReference<>();

    public void save(String pspReference, Long amountMinorUnits, String currency) {
        last.set(new Preauthorisation(pspReference, amountMinorUnits, currency));
    }

    public Optional<Preauthorisation> find() {
        return Optional.ofNullable(last.get());
    }
}
