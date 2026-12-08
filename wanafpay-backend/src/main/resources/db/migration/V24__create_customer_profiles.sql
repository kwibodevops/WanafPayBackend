-- The details a customer gives during KYC ("Check your details" in the app):
-- name, email, date of birth, ID document and number, region and occupation.
-- One row per customer. Filled by the KYC flow (or a local dev seed).
CREATE TABLE customer_profiles (
    customer_id UUID PRIMARY KEY REFERENCES customers(id),
    full_name VARCHAR(120) NOT NULL CHECK (btrim(full_name) <> ''),
    email VARCHAR(254) CHECK (email IS NULL OR email ~ '^[^@[:space:]]+@[^@[:space:]]+[.][^@[:space:]]+$'),
    date_of_birth DATE CHECK (date_of_birth IS NULL OR date_of_birth > DATE '1900-01-01'),
    gender VARCHAR(8) CHECK (gender IS NULL OR gender IN ('FEMALE', 'MALE')),
    id_document_type VARCHAR(24) CHECK (id_document_type IS NULL OR id_document_type IN
        ('NIDA', 'PASSPORT', 'EMIRATES_ID', 'DRIVING_LICENCE', 'VOTER_ID')),
    id_number VARCHAR(40),
    region VARCHAR(60),
    occupation VARCHAR(40),
    kyc_verified_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE UNIQUE INDEX customer_profile_email ON customer_profiles (lower(email)) WHERE email IS NOT NULL;
