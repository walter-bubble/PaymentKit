CREATE TABLE IF NOT EXISTS payment_transactions (
    id UUID PRIMARY KEY,
    reference_id VARCHAR(100) NOT NULL UNIQUE,
    provider VARCHAR(20) NOT NULL,
    type VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    amount NUMERIC(19, 4) NOT NULL,
    currency VARCHAR(10) NOT NULL,
    account_reference VARCHAR(150),
    provider_checkout_id VARCHAR(150),
    provider_receipt_number VARCHAR(150),
    failure_reason VARCHAR(500),
    raw_payload TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_payment_ref_id ON payment_transactions(reference_id);
CREATE INDEX IF NOT EXISTS idx_provider_checkout_id ON payment_transactions(provider_checkout_id);
CREATE INDEX IF NOT EXISTS idx_provider_receipt ON payment_transactions(provider_receipt_number);
