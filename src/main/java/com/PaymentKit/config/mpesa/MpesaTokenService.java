package com.PaymentKit.config.mpesa;

import com.PaymentKit.config.PaymentKitProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.annotation.Cacheable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "payment-kit.mpesa", name = "enabled", havingValue = "true")
public class MpesaTokenService {

    private final PaymentKitProperties properties;
    private final RestClient restClient;

    public MpesaTokenService(PaymentKitProperties properties, RestClient.Builder restClientBuilder) {
        this.properties = properties;
        this.restClient = restClientBuilder.build();
    }

    /**
     Fetches and caches the Daraja OAuth 2.0 access token.
     Configured via Caffeine in PaymentKitAutoConfiguration to expire after 50 minutes.
     */
    @Cacheable(value = "mpesaAccessToken", unless = "#result == null")
    public String getAccessToken() {
        var mpesa = properties.getMpesa();

        String key = mpesa.getConsumerKey() != null ? mpesa.getConsumerKey().trim() : "";
        String secret = mpesa.getConsumerSecret() != null ? mpesa.getConsumerSecret().trim() : "";
        String credentials = key + ":" + secret;
        String encodedAuth = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));

        String url = mpesa.getBaseUrl() + "/oauth/v1/generate?grant_type=client_credentials";
        log.info("Requesting fresh M-Pesa OAuth access token from {}", url);

        try {
            OAuthTokenResponse response = restClient.get()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + encodedAuth)
                    .retrieve()
                    .body(OAuthTokenResponse.class);

            if (response == null || response.access_token() == null) {
                throw new IllegalStateException("Failed to retrieve M-Pesa access token: empty response from Daraja");
            }
            return response.access_token();
        } catch (RestClientResponseException ex) {
            log.error("Daraja OAuth HTTP {} error at {}: {}", ex.getStatusCode(), url, ex.getResponseBodyAsString());
            throw new IllegalStateException("M-Pesa OAuth rejected (" + ex.getStatusCode().value() + ")", ex);
        } catch (RestClientException ex) {
            log.error("Daraja OAuth network error at {}: {}", url, ex.getMessage());
            throw new IllegalStateException("Unable to reach M-Pesa OAuth service", ex);
        }
    }

    private record OAuthTokenResponse(String access_token, String expires_in) {}
}
