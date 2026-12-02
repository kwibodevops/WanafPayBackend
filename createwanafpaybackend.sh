#!/usr/bin/env bash
set -euo pipefail

mkdir wanafpay-backend
cd wanafpay-backend

mkdir -p src/main/java/com/wanafpay/backend
mkdir -p src/main/resources/db/migration

cat > pom.xml <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>3.5.16</version>
        <relativePath/>
    </parent>

    <groupId>com.wanafpay</groupId>
    <artifactId>wanafpay-backend</artifactId>
    <version>0.1.0-SNAPSHOT</version>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-jdbc</artifactId>
        </dependency>
        <dependency>
            <groupId>org.flywaydb</groupId>
            <artifactId>flyway-core</artifactId>
        </dependency>
        <dependency>
            <groupId>org.flywaydb</groupId>
            <artifactId>flyway-database-postgresql</artifactId>
        </dependency>
        <dependency>
            <groupId>org.postgresql</groupId>
            <artifactId>postgresql</artifactId>
            <scope>runtime</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
EOF

cat > src/main/java/com/wanafpay/backend/WanafPayApplication.java <<'EOF'
package com.wanafpay.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class WanafPayApplication {

    public static void main(String[] args) {
        SpringApplication.run(WanafPayApplication.class, args);
    }
}
EOF

cat > src/main/resources/application.yml <<'EOF'
spring:
  application:
    name: wanafpay-backend
  datasource:
    url: ${WANAFPAY_DB_URL:jdbc:postgresql://localhost:5432/wanafpay}
    username: ${WANAFPAY_DB_USER:wanafpay}
    password: ${WANAFPAY_DB_PASSWORD}
  flyway:
    validate-on-migrate: true

management:
  endpoints:
    web:
      exposure:
        include: health
  endpoint:
    health:
      show-details: never
EOF

cat > compose.yaml <<'EOF'
services:
  postgres:
    image: postgres:17
    environment:
      POSTGRES_DB: wanafpay
      POSTGRES_USER: wanafpay
      POSTGRES_PASSWORD: ${WANAFPAY_DB_PASSWORD:?Set WANAFPAY_DB_PASSWORD}
    ports:
      - "127.0.0.1:5432:5432"
    volumes:
      - postgres-data:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U wanafpay -d wanafpay"]
      interval: 5s
      timeout: 3s
      retries: 12

volumes:
  postgres-data:
EOF

cat > src/main/resources/db/migration/V1__create_markets.sql <<'EOF'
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
EOF

cat > .gitignore <<'EOF'
target/
.env
.idea/
*.iml
EOF