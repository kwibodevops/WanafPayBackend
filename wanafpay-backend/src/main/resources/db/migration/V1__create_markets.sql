CREATE TABLE markets (
    country_code VARCHAR(2) PRIMARY KEY,
    currency_code VARCHAR(3) NOT NULL,
    display_name TEXT NOT NULL,
    CONSTRAINT markets_country_code_format CHECK (country_code ~ '^[A-Z]{2}$'),
    CONSTRAINT markets_currency_code_format CHECK (currency_code ~ '^[A-Z]{3}$')
);

INSERT INTO markets (country_code, currency_code, display_name)
VALUES
    ('TZ', 'TZS', 'Tanzania'),
    ('AE', 'AED', 'United Arab Emirates');
