package com.PaymentKit.config.paypal;
import com.PaymentKit.config.PaymentKitProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "payment-kit.paypal", name = "enabled", havingValue = "true")
public class PaypalTokenService {

    private final PaymentKitProperties properties;
    private final RestClient restClient;

    public PaypalTokenService(PaymentKitProperties properties, RestClient.Builder restClientBuilder) {
        this.properties = properties;
        this.restClient = restClientBuilder.build();
    }

    //Fetches and caches PayPal's OAuth 2.0 access token via Caffeine.
    @Cacheable(value = "paypalAccessToken", unless = "#result == null")
    public String getAccessToken() {
        var paypal = properties.getPaypal();
        String credentials = paypal.getClientId() + ":" + paypal.getClientSecret();
        String encodedAuth = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));

        String url = paypal.getBaseUrl() + "/v1/oauth2/token";
        log.debug("Requesting fresh PayPal OAuth access token from {}", url);

        PaypalOAuthResponse response = restClient.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Basic " + encodedAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body("grant_type=client_credentials")
                .retrieve()
                .body(PaypalOAuthResponse.class);

        if (response == null || response.access_token() == null) {
            throw new IllegalStateException("Failed to retrieve PayPal access token");
        }

        return response.access_token();
    }

    private record PaypalOAuthResponse(String access_token, String token_type, int expires_in) {}
}
