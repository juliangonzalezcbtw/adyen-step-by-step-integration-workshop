package com.adyen.workshop.controllers;

import com.adyen.model.RequestOptions;
import com.adyen.model.checkout.*;
import com.adyen.service.checkout.ModificationsApi;
import com.adyen.service.checkout.PaymentsApi;
import com.adyen.service.exception.ApiException;
import com.adyen.workshop.configurations.ApplicationConfiguration;
import com.adyen.workshop.services.PreauthorisationStore;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

/**
 * REST controller for the pre-authorisation module (pre-authorise, adjust, capture, cancel, refund).
 * Modification results arrive asynchronously via webhooks, see WebhookController.
 */
@RestController
public class PreauthorisationController {
    private static final String CURRENCY = "EUR";

    private final Logger log = LoggerFactory.getLogger(PreauthorisationController.class);

    private final ApplicationConfiguration applicationConfiguration;
    private final PaymentsApi paymentsApi;
    private final ModificationsApi modificationsApi;
    private final PreauthorisationStore preauthorisationStore;

    public PreauthorisationController(ApplicationConfiguration applicationConfiguration, PaymentsApi paymentsApi, ModificationsApi modificationsApi, PreauthorisationStore preauthorisationStore) {
        this.applicationConfiguration = applicationConfiguration;
        this.paymentsApi = paymentsApi;
        this.modificationsApi = modificationsApi;
        this.preauthorisationStore = preauthorisationStore;
    }

    // Step 1 - Pre-authorise a payment (manual capture). The amount (e.g. 10) is provided by the caller.
    @PostMapping("/api/preauthorisation")
    public ResponseEntity<PaymentResponse> preauthorisation(@RequestBody PaymentRequest body, @RequestParam BigDecimal amount, HttpServletRequest request) throws IOException, ApiException {
        var amountMinorUnits = toMinorUnits(amount);
        var orderRef = PreauthorisationStore.REFERENCE_PREFIX + UUID.randomUUID();

        var paymentRequest = new PaymentRequest();
        paymentRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        paymentRequest.setAmount(new Amount().currency(CURRENCY).value(amountMinorUnits));
        paymentRequest.setReference(orderRef);
        paymentRequest.setChannel(PaymentRequest.ChannelEnum.WEB);
        paymentRequest.setPaymentMethod(body.getPaymentMethod());
        paymentRequest.setBrowserInfo(body.getBrowserInfo());
        paymentRequest.setOrigin(body.getOrigin());
        paymentRequest.setShopperIP(request.getRemoteAddr());
        paymentRequest.setShopperInteraction(PaymentRequest.ShopperInteractionEnum.ECOMMERCE);
        paymentRequest.setAuthenticationData(new AuthenticationData()
                .attemptAuthentication(AuthenticationData.AttemptAuthenticationEnum.ALWAYS));
        paymentRequest.setReturnUrl(request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort() + "/handleShopperRedirect?orderRef=" + orderRef);

        // Flags the payment as a pre-authorisation and requests manual capture for this payment only.
        paymentRequest.putAdditionalDataItem("authorisationType", "PreAuth");
        paymentRequest.putAdditionalDataItem("manualCapture", "true");

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Preauthorisation request {}", paymentRequest);
        var response = paymentsApi.payments(paymentRequest, requestOptions);
        log.info("Preauthorisation response {}", response);

        if (response.getResultCode() == PaymentResponse.ResultCodeEnum.AUTHORISED && response.getPspReference() != null) {
            preauthorisationStore.save(response.getPspReference(), amountMinorUnits, CURRENCY);
        }
        return ResponseEntity.ok().body(response);
    }

    // Returns the latest pre-authorisation known by the server, to prefill the pspReference in the UI.
    @GetMapping("/api/preauthorisation/last")
    public ResponseEntity<Map<String, Object>> last() {
        return preauthorisationStore.find()
                .map(p -> ResponseEntity.ok(Map.<String, Object>of(
                        "pspReference", p.pspReference(),
                        "amount", BigDecimal.valueOf(p.amountMinorUnits(), 2),
                        "currency", p.currency())))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    // Step 2 - Adjust the pre-authorised amount (asynchronous flow, result in the AUTHORISATION_ADJUSTMENT webhook).
    @PostMapping("/api/modify-amount")
    public ResponseEntity<PaymentAmountUpdateResponse> modifyAmount(@RequestParam(required = false) String pspReference, @RequestParam BigDecimal amount) throws IOException, ApiException {
        var psp = resolvePspReference(pspReference);

        var updateRequest = new PaymentAmountUpdateRequest();
        updateRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        updateRequest.setAmount(new Amount().currency(CURRENCY).value(toMinorUnits(amount)));
        updateRequest.setReference(UUID.randomUUID().toString());

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Modify amount request for {}: {}", psp, updateRequest);
        var response = modificationsApi.updateAuthorisedAmount(psp, updateRequest, requestOptions);
        log.info("Modify amount response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Step 3 - Capture the (adjusted) amount, result in the CAPTURE / CAPTURE_FAILED webhooks.
    @PostMapping("/api/capture")
    public ResponseEntity<PaymentCaptureResponse> capture(@RequestParam(required = false) String pspReference, @RequestParam BigDecimal amount) throws IOException, ApiException {
        var psp = resolvePspReference(pspReference);

        var captureRequest = new PaymentCaptureRequest();
        captureRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        captureRequest.setAmount(new Amount().currency(CURRENCY).value(toMinorUnits(amount)));
        captureRequest.setReference(UUID.randomUUID().toString());

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Capture request for {}: {}", psp, captureRequest);
        var response = modificationsApi.captureAuthorisedPayment(psp, captureRequest, requestOptions);
        log.info("Capture response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Step 4 - Cancel a payment that has not been captured yet, result in the CANCELLATION / TECHNICAL_CANCEL webhooks.
    @PostMapping("/api/cancel")
    public ResponseEntity<PaymentCancelResponse> cancel(@RequestParam(required = false) String pspReference) throws IOException, ApiException {
        var psp = resolvePspReference(pspReference);

        var cancelRequest = new PaymentCancelRequest();
        cancelRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        cancelRequest.setReference(UUID.randomUUID().toString());

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Cancel request for {}: {}", psp, cancelRequest);
        var response = modificationsApi.cancelAuthorisedPaymentByPspReference(psp, cancelRequest, requestOptions);
        log.info("Cancel response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Step 5 - Refund a captured payment, result in the REFUND / REFUND_FAILED / REFUNDED_REVERSED webhooks.
    @PostMapping("/api/refund")
    public ResponseEntity<PaymentRefundResponse> refund(@RequestParam(required = false) String pspReference, @RequestParam BigDecimal amount) throws IOException, ApiException {
        var psp = resolvePspReference(pspReference);

        var refundRequest = new PaymentRefundRequest();
        refundRequest.setMerchantAccount(applicationConfiguration.getAdyenMerchantAccount());
        refundRequest.setAmount(new Amount().currency(CURRENCY).value(toMinorUnits(amount)));
        refundRequest.setReference(UUID.randomUUID().toString());

        var requestOptions = new RequestOptions().idempotencyKey(UUID.randomUUID().toString());

        log.info("Refund request for {}: {}", psp, refundRequest);
        var response = modificationsApi.refundCapturedPayment(psp, refundRequest, requestOptions);
        log.info("Refund response {}", response);
        return ResponseEntity.ok().body(response);
    }

    // Forwards Adyen API errors (e.g. capture after cancel) to the caller instead of a generic 500.
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<String> handleApiException(ApiException e) {
        log.error("Adyen API error {}: {}", e.getStatusCode(), e.getResponseBody());
        return ResponseEntity.status(e.getStatusCode() > 0 ? e.getStatusCode() : 500).body(e.getResponseBody());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> handleBadRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(e.getMessage());
    }

    private String resolvePspReference(String pspReference) {
        if (pspReference != null && !pspReference.isBlank()) {
            return pspReference.trim();
        }
        return preauthorisationStore.find()
                .map(PreauthorisationStore.Preauthorisation::pspReference)
                .orElseThrow(() -> new IllegalArgumentException("No pspReference provided and no pre-authorisation stored yet"));
    }

    private Long toMinorUnits(BigDecimal amount) {
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than 0");
        }
        return amount.movePointRight(2).longValueExact();
    }
}
