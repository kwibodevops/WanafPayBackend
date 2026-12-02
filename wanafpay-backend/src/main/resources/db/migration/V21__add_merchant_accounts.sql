ALTER TABLE merchant_staff DROP CONSTRAINT merchant_staff_role_check;
ALTER TABLE merchant_staff ADD CHECK (role IN ('OWNER','FINANCE','CASHIER','DEVELOPER','SUPPORT'));

CREATE TABLE merchant_accounts (
    email VARCHAR(100) PRIMARY KEY,
    phone VARCHAR(16) NOT NULL,
    password_hash VARCHAR(72) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE merchant_invitations (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    email VARCHAR(100) NOT NULL,
    role VARCHAR(10) NOT NULL CHECK (role IN ('FINANCE','DEVELOPER','SUPPORT')),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX merchant_open_invitation ON merchant_invitations(merchant_id,email) WHERE used_at IS NULL;
CREATE TABLE merchant_otp_challenges (
    id UUID PRIMARY KEY,
    email VARCHAR(100) NOT NULL,
    phone VARCHAR(16) NOT NULL,
    invitation_id UUID REFERENCES merchant_invitations(id) ON DELETE CASCADE,
    email_hash VARCHAR(72) NOT NULL,
    sms_hash VARCHAR(72) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    failures INTEGER NOT NULL DEFAULT 0,
    consumed BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX merchant_otp_email_created ON merchant_otp_challenges(email,created_at);
CREATE INDEX merchant_otp_phone_created ON merchant_otp_challenges(phone,created_at);
