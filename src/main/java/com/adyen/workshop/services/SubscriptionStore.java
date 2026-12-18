package com.adyen.workshop.services;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory store for the tokens (storedPaymentMethodId) received via the AUTHORISATION webhook.
 * For demo purposes only: use a database in production.
 */
@Component
public class SubscriptionStore {
    // The workshop has no user accounts, so every subscription belongs to this shopper.
    public static final String SHOPPER_REFERENCE = "workshop-shopper";

    private final Map<String, String> tokens = new ConcurrentHashMap<>();

    public void save(String shopperReference, String token) {
        tokens.put(shopperReference, token);
    }

    public Optional<String> find(String shopperReference) {
        return Optional.ofNullable(tokens.get(shopperReference));
    }

    public void remove(String shopperReference) {
        tokens.remove(shopperReference);
    }
}
