-- Plan prices set by an admin (Users page → Plan prices); they apply at once, without a restart or a code change.
-- list_price_per_month above price_per_month shows a discount; equal means no discount.
CREATE TABLE plan_price (
    plan                 VARCHAR(20)              PRIMARY KEY,
    price_per_month      INTEGER                  NOT NULL,
    list_price_per_month INTEGER                  NOT NULL,
    updated_at           TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    updated_by           VARCHAR(100)
);

-- 2026-12-06: every paid plan up by ₹500 a month, no discount.
INSERT INTO plan_price (plan, price_per_month, list_price_per_month, updated_at, updated_by) VALUES
    ('GOLD',         1999, 1999, CURRENT_TIMESTAMP, 'migration'),
    ('PREMIUM',      2999, 2999, CURRENT_TIMESTAMP, 'migration'),
    ('PREMIUM_PLUS', 4999, 4999, CURRENT_TIMESTAMP, 'migration'),
    ('PREMIUM_PRO',  8499, 8499, CURRENT_TIMESTAMP, 'migration');
