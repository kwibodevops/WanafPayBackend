#!/usr/bin/env bash
set -euo pipefail

base=src/main/java/com/wanafpay/backend
contract=src/main/resources/static/openapi/wanafpay-v1.yaml

if [[ ! -f pom.xml || ! -f "$base/WanafPayApplication.java" ]]; then
  echo 'Run this from the wanafpay-backend directory containing pom.xml.' >&2
  exit 1
fi

for file in \
  "$base/market/Market.java" \
  "$base/market/MarketController.java" \
  "$base/api/ApiExceptionHandler.java" \
  "$contract"; do
  if [[ -e "$file" || -L "$file" ]]; then
    echo "File already exists: $file" >&2
    exit 1
  fi
done

mkdir -p "$base/market" "$base/api" "$(dirname "$contract")"
set -o noclobber

cat > "$base/market/Market.java" <<'EOF'
package com.wanafpay.backend.market;

public record Market(String countryCode, String currencyCode, String displayName) {
}
EOF

cat > "$base/market/MarketController.java" <<'EOF'
package com.wanafpay.backend.market;

import java.util.List;
import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/markets")
public class MarketController {

    private final JdbcClient jdbc;

    public MarketController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    public List<Market> listMarkets() {
        return jdbc.sql("""
                SELECT country_code, currency_code, display_name
                FROM markets
                ORDER BY country_code
                """)
                .query(Market.class)
                .list();
    }

    @GetMapping("/{countryCode}")
    public Market getMarket(@PathVariable("countryCode") String countryCode) {
        if (!countryCode.matches("[A-Za-z]{2}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_COUNTRY_CODE",
                    "Enter a two-letter country code, such as TZ or AE.");
        }

        return jdbc.sql("""
                SELECT country_code, currency_code, display_name
                FROM markets
                WHERE country_code = :countryCode
                """)
                .param("countryCode", countryCode.toUpperCase(Locale.ROOT))
                .query(Market.class)
                .optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MARKET_NOT_FOUND",
                        "WanafPay does not support the requested market."));
    }

    private ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }
}
EOF

cat > "$base/api/ApiExceptionHandler.java" <<'EOF'
package com.wanafpay.backend.api;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> createResponseEntity(
            Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            if (problem.getProperties() == null || !problem.getProperties().containsKey("code")) {
                problem.setProperty("code", "HTTP_" + status.value());
            }
            if (status.is5xxServerError()) {
                problem.setDetail("The server could not complete the request.");
            }
        }
        return super.createResponseEntity(body, headers, status, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(
            Exception exception, HttpServletRequest request) {
        log.error("Unhandled API error for {}", request.getMethod(), exception);

        ProblemDetail body = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "The server could not complete the request.");
        body.setProperty("code", "INTERNAL_ERROR");

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(body);
    }
}
EOF

cat > "$contract" <<'EOF'
openapi: 3.0.3
info:
  title: WanafPay API
  version: 1.0.0
servers:
  - url: /
paths:
  /v1/markets:
    get:
      operationId: listMarkets
      summary: List supported markets
      responses:
        '200':
          description: Markets ordered by country code
          content:
            application/json:
              schema:
                type: array
                items:
                  $ref: '#/components/schemas/Market'
        '500':
          $ref: '#/components/responses/InternalError'
  /v1/markets/{countryCode}:
    get:
      operationId: getMarket
      summary: Retrieve a supported market
      parameters:
        - name: countryCode
          in: path
          required: true
          schema:
            type: string
            pattern: '^[A-Za-z]{2}$'
          example: TZ
      responses:
        '200':
          description: Requested market
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Market'
        '400':
          description: Invalid country code format
          content:
            application/problem+json:
              schema:
                $ref: '#/components/schemas/Problem'
              example:
                title: Bad Request
                status: 400
                detail: Enter a two-letter country code, such as TZ or AE.
                code: INVALID_COUNTRY_CODE
        '404':
          description: Market is unsupported
          content:
            application/problem+json:
              schema:
                $ref: '#/components/schemas/Problem'
              example:
                title: Not Found
                status: 404
                detail: WanafPay does not support the requested market.
                code: MARKET_NOT_FOUND
        '500':
          $ref: '#/components/responses/InternalError'
components:
  responses:
    InternalError:
      description: The server could not complete the request
      content:
        application/problem+json:
          schema:
            $ref: '#/components/schemas/Problem'
  schemas:
    Market:
      type: object
      required: [countryCode, currencyCode, displayName]
      properties:
        countryCode:
          type: string
          example: TZ
        currencyCode:
          type: string
          example: TZS
        displayName:
          type: string
          example: Tanzania
    Problem:
      type: object
      required: [title, status, detail, code]
      properties:
        type:
          type: string
        title:
          type: string
        status:
          type: integer
        detail:
          type: string
        instance:
          type: string
        code:
          type: string
EOF

echo 'B1 Task 2 files created.'