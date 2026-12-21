package com.adyen.workshop.controllers;

import com.adyen.model.notification.NotificationRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.adyen.model.notification.NotificationRequestItem;
import com.adyen.util.HMACValidator;
import com.adyen.workshop.configurations.ApplicationConfiguration;
import com.adyen.workshop.services.PreauthorisationStore;
import com.adyen.workshop.services.SubscriptionStore;
import org.apache.coyote.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.security.SignatureException;

/**
 * REST controller for receiving Adyen webhook notifications
 */
@RestController
public class WebhookController {
    private final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final ApplicationConfiguration applicationConfiguration;

    private final HMACValidator hmacValidator;

    private final SubscriptionStore subscriptionStore;

    private final PreauthorisationStore preauthorisationStore;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public WebhookController(ApplicationConfiguration applicationConfiguration, HMACValidator hmacValidator, SubscriptionStore subscriptionStore, PreauthorisationStore preauthorisationStore) {
        this.applicationConfiguration = applicationConfiguration;
        this.hmacValidator = hmacValidator;
        this.subscriptionStore = subscriptionStore;
        this.preauthorisationStore = preauthorisationStore;
    }

    // Step 16 - Validate the HMAC signature using the ADYEN_HMAC_KEY
    @PostMapping("/webhooks")
    public ResponseEntity<String> webhooks(@RequestBody String json, @RequestHeader(value = "hmacsignature", required = false) String hmacSignature) throws Exception {
        log.info("Received: {}", json);

        // Token lifecycle events (recurring.token.*) use a different payload; the HMAC signature comes in a header.
        if (isTokenLifecycleEvent(json)) {
            return handleTokenLifecycleEvent(json, hmacSignature);
        }

        var notificationRequest = NotificationRequest.fromJson(json);
        var notificationRequestItem = notificationRequest.getNotificationItems().stream().findFirst();

        try {
            NotificationRequestItem item = notificationRequestItem.get();

            // Step 16 - Validate the HMAC signature using the ADYEN_HMAC_KEY
            if (!hmacValidator.validateHMAC(item, this.applicationConfiguration.getAdyenHmacKey())) {
                log.warn("Could not validate HMAC signature for incoming webhook message: {}", item);
                return ResponseEntity.unprocessableEntity().build();
            }

            // Success, log it for now
            log.info("Received webhook with event {}", item.toString());

            // Tokenization - the AUTHORISATION webhook of the zero-auth payment carries the token.
            if ("AUTHORISATION".equals(item.getEventCode()) && item.isSuccess() && item.getAdditionalData() != null) {
                var additionalData = item.getAdditionalData();
                var token = additionalData.getOrDefault("tokenization.storedPaymentMethodId", additionalData.get("recurring.recurringDetailReference"));
                if (token != null) {
                    var shopperReference = additionalData.getOrDefault("tokenization.shopperReference", SubscriptionStore.SHOPPER_REFERENCE);
                    subscriptionStore.save(shopperReference, token);
                    log.info("Stored token {} for shopper {}", token, shopperReference);
                }
            }

            // Pre-authorisation - remember the pspReference and amount of the pre-authorised payment.
            if ("AUTHORISATION".equals(item.getEventCode()) && item.isSuccess()
                    && item.getMerchantReference() != null && item.getMerchantReference().startsWith(PreauthorisationStore.REFERENCE_PREFIX)
                    && item.getAmount() != null) {
                preauthorisationStore.save(item.getPspReference(), item.getAmount().getValue(), item.getAmount().getCurrency());
                log.info("Pre-authorisation {} authorised for {} {}", item.getPspReference(), item.getAmount().getDecimalValue(), item.getAmount().getCurrency());
            }

            handleModificationEvent(item);

            return ResponseEntity.accepted().build();
        } catch (SignatureException e) {
            // Handle invalid signature
            log.error("Invalid HMAC signature", e);
            return ResponseEntity.unprocessableEntity().build();
        } catch (Exception e) {
            // Handle all other errors
            log.error("Error processing webhook", e);
            return ResponseEntity.status(500).build();
        }
    }

    private void handleModificationEvent(NotificationRequestItem item) {
        var summary = "{} (success={}) pspReference={} originalReference={} reason={}";
        switch (item.getEventCode()) {
            case "AUTHORISATION_ADJUSTMENT", "CAPTURE", "REFUND", "CANCELLATION" ->
                    log.info(summary, item.getEventCode(), item.isSuccess(), item.getPspReference(), item.getOriginalReference(), item.getReason());
            // Failures or Adyen-initiated changes: TECHNICAL_CANCEL is a cancel Adyen did on its own,
            // REFUNDED_REVERSED means a refund that was paid out was returned to Adyen by the bank.
            case "CAPTURE_FAILED", "REFUND_FAILED", "TECHNICAL_CANCEL", "REFUNDED_REVERSED" ->
                    log.warn(summary, item.getEventCode(), item.isSuccess(), item.getPspReference(), item.getOriginalReference(), item.getReason());
            default -> {
            }
        }
    }

    private boolean isTokenLifecycleEvent(String json) {
        try {
            var type = objectMapper.readTree(json).path("type").asText("");
            return type.startsWith("recurring.token.");
        } catch (Exception e) {
            return false;
        }
    }

    private ResponseEntity<String> handleTokenLifecycleEvent(String json, String hmacSignature) {
        try {
            if (hmacSignature == null || !hmacValidator.validateHMAC(json, this.applicationConfiguration.getAdyenHmacKey(), hmacSignature)) {
                log.warn("Could not validate HMAC signature for incoming token webhook message: {}", json);
                return ResponseEntity.unprocessableEntity().build();
            }

            var event = objectMapper.readTree(json);
            var eventType = event.path("type").asText();
            var data = event.path("data");
            var token = data.path("storedPaymentMethodId").asText(null);
            var shopperReference = data.path("shopperReference").asText(SubscriptionStore.SHOPPER_REFERENCE);

            switch (eventType) {
                case "recurring.token.created" -> {
                    if (token != null) {
                        subscriptionStore.save(shopperReference, token);
                        log.info("Token created, stored {} for shopper {}", token, shopperReference);
                    }
                }
                case "recurring.token.disabled" -> {
                    subscriptionStore.find(shopperReference)
                            .filter(stored -> stored.equals(token))
                            .ifPresent(stored -> subscriptionStore.remove(shopperReference));
                    log.info("Token disabled {} for shopper {}", token, shopperReference);
                }
                default -> log.info("Unhandled token event {}", eventType);
            }

            return ResponseEntity.accepted().build();
        } catch (Exception e) {
            log.error("Error processing token webhook", e);
            return ResponseEntity.status(500).build();
        }
    }
}