package com.adyen.workshop.controllers;

import com.adyen.model.RequestOptions;
import com.adyen.model.checkout.*;
import com.adyen.service.checkout.PaymentsApi;
import com.adyen.service.checkout.RecurringApi;
import com.adyen.service.exception.ApiException;
import com.adyen.workshop.configurations.ApplicationConfiguration;
import com.adyen.workshop.services.SubscriptionStore;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.UUID;

/**
 * REST controller for the tokenization (subscription) flow.
 */
@RestController
public class SubscriptionController {
    private final Logger log = LoggerFactory.getLogger(SubscriptionController.class);

    private final ApplicationConfiguration applicationConfiguration;
    private final PaymentsApi paymentsApi;
    private final RecurringApi recurringApi;
    private final SubscriptionStore subscriptionStore;

    public SubscriptionController(ApplicationConfiguration applicationConfiguration, PaymentsApi paymentsApi, RecurringApi recurringApi, SubscriptionStore subscriptionStore) {
        this.applicationConfiguration = applicationConfiguration;
        this.paymentsApi = paymentsApi;
        this.recurringApi = recurringApi;
        this.subscriptionStore = subscriptionStore;
    }

    // Step 1 - Zero-auth payment to tokenize the shopper's card. The token arrives in the AUTHORISATION webhook.
    @PostMapping("/api/subscription-create")
    public ResponseEntity<PaymentResponse> subscriptionCreate(@RequestBody PaymentRequest body, HttpServletRequest request) throws IOException, ApiException {
        var orderRef = UUID.randomUUID().toString();

        var paymentRequest = new PaymentRequest();
        paymentRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        paymentRequest.setAmount(new Amount().currency("EUR").value(0L));
        paymentRequest.setReference(orderRef);
        paymentRequest.setChannel(PaymentRequest.ChannelEnum.WEB);
        paymentRequest.setPaymentMethod(body.getPaymentMethod());
        paymentRequest.setBrowserInfo(body.getBrowserInfo());
        paymentRequest.setOrigin(body.getOrigin());
        paymentRequest.setShopperIP(request.getRemoteAddr());
        paymentRequest.setAuthenticationData(new AuthenticationData()
                .attemptAuthentication(AuthenticationData.AttemptAuthenticationEnum.ALWAYS));
        paymentRequest.setReturnUrl(request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort() + "/handleShopperRedirect?orderRef=" + orderRef);

        // Flags this payment as the first of a subscription and asks Adyen to store the card.
        paymentRequest.setShopperReference(SubscriptionStore.SHOPPER_REFERENCE);
        paymentRequest.setStorePaymentMethod(true);
        paymentRequest.setShopperInteraction(PaymentRequest.ShopperInteractionEnum.ECOMMERCE);
        paymentRequest.setRecurringProcessingModel(PaymentRequest.RecurringProcessingModelEnum.SUBSCRIPTION);

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Subscription create request {}", paymentRequest);
        var response = paymentsApi.payments(paymentRequest, requestOptions);
        log.info("Subscription create response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Step 3 - Charge the stored token. Pass `storedPaymentMethodId` to override the token received via webhook.
    @PostMapping("/api/subscription-payment")
    public ResponseEntity<PaymentResponse> subscriptionPayment(@RequestParam(required = false) String storedPaymentMethodId) throws IOException, ApiException {
        var token = resolveToken(storedPaymentMethodId);
        if (token == null) {
            log.warn("No stored token found, create a subscription first");
            return ResponseEntity.badRequest().build();
        }

        var paymentRequest = new PaymentRequest();
        paymentRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        paymentRequest.setAmount(new Amount().currency("EUR").value(500L));
        paymentRequest.setReference(UUID.randomUUID().toString());
        paymentRequest.setShopperReference(SubscriptionStore.SHOPPER_REFERENCE);
        paymentRequest.setPaymentMethod(new CheckoutPaymentMethod(new CardDetails()
                .type(CardDetails.TypeEnum.SCHEME)
                .storedPaymentMethodId(token)));

        // The shopper is not present: this is a merchant-initiated payment.
        paymentRequest.setShopperInteraction(PaymentRequest.ShopperInteractionEnum.CONTAUTH);
        paymentRequest.setRecurringProcessingModel(PaymentRequest.RecurringProcessingModelEnum.SUBSCRIPTION);

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Subscription payment request {}", paymentRequest);
        var response = paymentsApi.payments(paymentRequest, requestOptions);
        log.info("Subscription payment response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Step 4 - Cancel the subscription by deleting the stored token.
    @PostMapping("/api/subscriptions-cancel")
    public ResponseEntity<String> subscriptionCancel(@RequestParam(required = false) String storedPaymentMethodId) throws IOException, ApiException {
        var token = resolveToken(storedPaymentMethodId);
        if (token == null) {
            log.warn("No stored token found, nothing to cancel");
            return ResponseEntity.badRequest().body("No stored token found");
        }

        log.info("Deleting stored token {}", token);
        // Returns no body (HTTP 204) on success; failures throw an ApiException.
        recurringApi.deleteTokenForStoredPaymentDetails(token, SubscriptionStore.SHOPPER_REFERENCE, applicationConfiguration.getAdyenMerchantAccount());
        log.info("Adyen deleted stored token {} for shopper {}", token, SubscriptionStore.SHOPPER_REFERENCE);
        subscriptionStore.remove(SubscriptionStore.SHOPPER_REFERENCE);
        return ResponseEntity.ok().body("Subscription cancelled");
    }

    private String resolveToken(String storedPaymentMethodId) {
        if (storedPaymentMethodId != null && !storedPaymentMethodId.isBlank()) {
            return storedPaymentMethodId;
        }
        return subscriptionStore.find(SubscriptionStore.SHOPPER_REFERENCE).orElse(null);
    }
}
