CREATE TABLE catalog_plan (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    version VARCHAR(64) NOT NULL,
    currency CHAR(3) NOT NULL,
    price DECIMAL(19,2) NOT NULL,
    setup_fee DECIMAL(19,2) NOT NULL,
    billing_period VARCHAR(16) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT ck_catalog_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_catalog_period CHECK (billing_period = 'MONTHLY'),
    CONSTRAINT ck_catalog_price CHECK (price >= 0 AND setup_fee >= 0)
);
