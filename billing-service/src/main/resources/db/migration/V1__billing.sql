CREATE TABLE subscriptions (
 id VARCHAR(36) PRIMARY KEY, customer_id VARCHAR(64) NOT NULL,
 customer_name VARCHAR(200) NOT NULL, customer_email VARCHAR(254) NOT NULL,
 status VARCHAR(16) NOT NULL, current_snapshot_id VARCHAR(36), anchor_date DATE NOT NULL,
 next_billing_date DATE NOT NULL, next_period_index INT NOT NULL DEFAULT 0, cancel_effective_date DATE,
 created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
 CONSTRAINT ck_subscription_status CHECK (status IN ('PENDING','ACTIVE','CANCELLED')),
 CONSTRAINT ck_period_index CHECK(next_period_index >= 0),
 INDEX idx_due(status,next_billing_date), INDEX idx_customer(customer_id)
);
CREATE TABLE price_snapshots (
 id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL, plan_id VARCHAR(64) NOT NULL,
 plan_name VARCHAR(200) NOT NULL, plan_version VARCHAR(64) NOT NULL, currency CHAR(3) NOT NULL,
 billing_period VARCHAR(16) NOT NULL, price DECIMAL(12,2) NOT NULL, setup_fee DECIMAL(12,2) NOT NULL,
 effective_date DATE NOT NULL, revision INT NOT NULL, created_at DATETIME(6) NOT NULL,
 FOREIGN KEY(subscription_id) REFERENCES subscriptions(id),
 CONSTRAINT ck_snapshot_price CHECK(price>=0 AND setup_fee>=0 AND currency='CNY' AND billing_period='MONTHLY'),
 UNIQUE(subscription_id,revision), INDEX idx_snapshot_effective(subscription_id,effective_date,revision)
);
ALTER TABLE subscriptions ADD CONSTRAINT fk_current_snapshot FOREIGN KEY(current_snapshot_id) REFERENCES price_snapshots(id);
CREATE TABLE subscription_events (
 id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL, event_type VARCHAR(32) NOT NULL,
 old_snapshot_id VARCHAR(36), new_snapshot_id VARCHAR(36), detail VARCHAR(500) NOT NULL,
 effective_date DATE NOT NULL, created_at DATETIME(6) NOT NULL,
 FOREIGN KEY(subscription_id) REFERENCES subscriptions(id),
 FOREIGN KEY(old_snapshot_id) REFERENCES price_snapshots(id), FOREIGN KEY(new_snapshot_id) REFERENCES price_snapshots(id),
 INDEX idx_events(subscription_id,created_at)
);
CREATE TABLE invoices (
 id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL, customer_id VARCHAR(64) NOT NULL,
 customer_name VARCHAR(200) NOT NULL, customer_email VARCHAR(254) NOT NULL,
 invoice_type VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL, currency CHAR(3) NOT NULL,
 period_start DATE NOT NULL, period_end DATE NOT NULL, total DECIMAL(14,2) NOT NULL,
 billing_key VARCHAR(80), original_invoice_id VARCHAR(36), void_reason VARCHAR(500),
 created_at DATETIME(6) NOT NULL, confirmed_at DATETIME(6), voided_at DATETIME(6),
 CONSTRAINT uq_billing_key UNIQUE(billing_key), FOREIGN KEY(subscription_id) REFERENCES subscriptions(id),
 FOREIGN KEY(original_invoice_id) REFERENCES invoices(id),
 CONSTRAINT ck_invoice_status CHECK(status IN ('DRAFT','CONFIRMED','VOID')),
 CONSTRAINT ck_invoice_type CHECK(invoice_type IN ('PERIODIC','ADJUSTMENT')),
 CONSTRAINT ck_invoice_period CHECK(period_end>period_start),
 CONSTRAINT ck_invoice_identity CHECK((invoice_type='PERIODIC' AND billing_key IS NOT NULL AND original_invoice_id IS NULL) OR (invoice_type='ADJUSTMENT' AND billing_key IS NULL AND original_invoice_id IS NOT NULL)),
 INDEX idx_invoice_subscription(subscription_id,period_start), INDEX idx_invoice_original(original_invoice_id)
);
CREATE TABLE invoice_items (
 id VARCHAR(36) PRIMARY KEY, invoice_id VARCHAR(36) NOT NULL, subscription_id VARCHAR(36) NOT NULL,
 snapshot_id VARCHAR(36), fee_type VARCHAR(32) NOT NULL, description VARCHAR(500) NOT NULL,
 period_start DATE NOT NULL, period_end DATE NOT NULL,
 unit_price DECIMAL(14,2) NOT NULL, quantity DECIMAL(28,18) NOT NULL, amount DECIMAL(14,2) NOT NULL,
 FOREIGN KEY(invoice_id) REFERENCES invoices(id), FOREIGN KEY(subscription_id) REFERENCES subscriptions(id),
 FOREIGN KEY(snapshot_id) REFERENCES price_snapshots(id), CONSTRAINT ck_item_period CHECK(period_end>period_start),
 INDEX idx_item_invoice(invoice_id)
);
CREATE TABLE invoice_adjustments (
 id VARCHAR(36) PRIMARY KEY, original_invoice_id VARCHAR(36) NOT NULL, adjustment_invoice_id VARCHAR(36) NOT NULL,
 reason VARCHAR(500) NOT NULL, adjustment_type VARCHAR(32) NOT NULL, amount DECIMAL(14,2) NOT NULL, created_at DATETIME(6) NOT NULL,
 FOREIGN KEY(original_invoice_id) REFERENCES invoices(id), FOREIGN KEY(adjustment_invoice_id) REFERENCES invoices(id),
 UNIQUE(adjustment_invoice_id), INDEX idx_adjustment_original(original_invoice_id)
);
CREATE TABLE billing_executions (
 id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL, invoice_id VARCHAR(36) NOT NULL,
 period_start DATE NOT NULL, period_end DATE NOT NULL, completed_at DATETIME(6) NOT NULL,
 FOREIGN KEY(subscription_id) REFERENCES subscriptions(id), FOREIGN KEY(invoice_id) REFERENCES invoices(id),
 CONSTRAINT uq_execution_period UNIQUE(subscription_id,period_start), UNIQUE(invoice_id)
);
CREATE TABLE idempotency_records (
 idempotency_key VARCHAR(128) COLLATE utf8mb4_bin PRIMARY KEY,
 request_hash CHAR(64) NOT NULL, resource_id VARCHAR(36), created_at DATETIME(6) NOT NULL
);
