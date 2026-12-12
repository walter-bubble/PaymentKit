package com.PaymentKit.config.core;

import java.math.BigDecimal;

@FunctionalInterface
public interface C2bAccountValidator {
    /**
     @param billRefNumber The account number entered by the customer (e.g., invoice or phone number)
     @param amount        The amount the customer is attempting to pay
      @param msisdn        The customer's phone number
     @return true to accept the payment, false to reject it
     */
    boolean isValidAccount(String billRefNumber, BigDecimal amount, String msisdn);

}
