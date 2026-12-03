ALTER TABLE merchant_otp_challenges
    ADD COLUMN purpose varchar(12) NOT NULL DEFAULT 'LEGACY'
        CHECK (purpose IN ('LEGACY', 'REGISTRATION', 'RESET'));

CREATE TABLE merchant_registration_drafts (
    email varchar(100) PRIMARY KEY,
    phone varchar(16) NOT NULL,
    password_hash varchar(72) NOT NULL,
    business jsonb NOT NULL,
    challenge_id uuid NOT NULL REFERENCES merchant_otp_challenges(id),
    expires_at timestamptz NOT NULL,
    failed_attempts integer NOT NULL DEFAULT 0,
    last_failed_at timestamptz
);
